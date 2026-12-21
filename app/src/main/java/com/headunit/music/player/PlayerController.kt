@file:OptIn(UnstableApi::class)

package com.headunit.music.player

import android.content.Context
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.MediaMetadata
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import androidx.annotation.OptIn
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import com.headunit.music.data.Downloads
import com.headunit.music.data.Track
import com.headunit.music.data.toJson
import com.headunit.music.data.toTracks
import org.json.JSONArray
import org.json.JSONObject
import com.headunit.music.data.youtube.AudioStreams
import com.headunit.music.data.youtube.AudioUnavailableException
import com.headunit.music.data.youtube.YouTubeMix
import com.headunit.music.data.youtube.NewPipeDownloader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Plays songs as audio only (no video is downloaded) and keeps a simple queue.
 *
 * Each song's audio stream is found with NewPipeExtractor ([AudioStreams]) and
 * played with Media3 ExoPlayer. A song played from search is followed by its
 * YouTube Mix ([YouTubeMix]), like YouTube's autoplay.
 *
 * For dead zones, the song playing buffers up to 5 minutes ahead, and once
 * it has, the next song's first 5 minutes download into the disk cache.
 *
 * Liked songs are saved on the device ([Downloads]); those play from the saved
 * file, with no internet needed. Offline, a song that isn't saved is skipped
 * for the next one that is.
 *
 * There's one for the whole app ([get]); [PlaybackService] keeps it playing in
 * the background and exposes it ([sessionPlayer]) to the steering wheel,
 * Bluetooth and the headunit's media controls.
 *
 * All state is Compose state, so the screens update on their own.
 */
class PlayerController private constructor(context: Context) {

    companion object {
        @Volatile private var instance: PlayerController? = null

        /**
         * The one player for the whole app. It outlives the screen: the playback
         * service ([PlaybackService]) keeps it (and the music) going in the
         * background, and the screen picks it back up when it reopens.
         */
        fun get(context: Context): PlayerController =
            instance ?: synchronized(this) {
                instance ?: PlayerController(context.applicationContext).also { instance = it }
            }
    }

    // ---- Queue ----
    var queue by mutableStateOf<List<Track>>(emptyList())
        private set
    var index by mutableIntStateOf(-1)
        private set
    /**
     * Name of the library or playlist being played, shown as "Road trip — 3 of 20".
     * Null when playing from search results: those aren't a collection, so no position is shown.
     */
    var queueName by mutableStateOf<String?>(null)
        private set
    val current: Track? by derivedStateOf { queue.getOrNull(index) }
    /** Libraries loop both ways: back from the first song goes to the last. */
    val hasPrevious: Boolean by derivedStateOf { index > 0 || (wrapQueue && queue.size > 1) }
    val hasNext: Boolean by derivedStateOf {
        index in 0 until queue.size - 1 || (wrapQueue && queue.isNotEmpty()) || autoMix
    }

    /** The queue in its original order, so turning shuffle off puts it back. */
    private var originalOrder: List<Track> = emptyList()

    var shuffle by mutableStateOf(false)
        private set
    /** Loop button: replay the current song when it ends. */
    var loopSong by mutableStateOf(false)
        private set

    /**
     * Go back to the first song after the last one. Libraries and playlists
     * will play this way; search results don't.
     */
    var wrapQueue by mutableStateOf(false)
        private set

    /**
     * Playing a song from search: the queue is that song's YouTube Mix (like
     * YouTube's autoplay), topped up as it runs low so it never ends.
     */
    var autoMix by mutableStateOf(false)
        private set
    private var mixJob: Job? = null
    /** Songs already in this mix queue, so top-ups don't repeat them. */
    private val mixSeen = HashSet<String>()
    /** Reached the end while a top-up was still loading: play on once it arrives. */
    private var advanceWhenMixArrives = false

    /** Songs added with a hold that haven't played yet; they line up right after the current song. */
    private val heldQueued = HashSet<String>()

    // ---- Playback ----
    var isPlaying by mutableStateOf(false)
        private set
    var isBuffering by mutableStateOf(false)
        private set
    var positionSeconds by mutableFloatStateOf(0f)
        private set
    var durationSeconds by mutableFloatStateOf(0f)
        private set
    /** Set when a song can't be played; cleared on the next song. */
    var error by mutableStateOf<PlayerError?>(null)
        private set

    /** Now Playing screen open (true) or minimized to the dock (false). */
    var expanded by mutableStateOf(false)

    /**
     * Called once per play when a song has actually played for [COUNTS_AS_PLAYED_MS]
     * (paused time doesn't count). History listens to this.
     */
    var onPlayedLongEnough: ((Track) -> Unit)? = null
    private var playedMs = 0L
    private var reportedPlay = false

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** Where the last song and queue are kept, so they're still there after the app closes. */
    private val saved = context.applicationContext.getSharedPreferences("player", Context.MODE_PRIVATE)
    /**
     * Restored from last time but not loaded yet: the first Play loads the song
     * and starts from here (ms) instead of the beginning.
     */
    private var restoredAtMs: Long? = null
    private var sinceSaveMs = 0L
    private var loadJob: Job? = null
    private var skipJob: Job? = null
    /** One fresh-link retry per song (links expire after a few hours). */
    private var retriedVideoId: String? = null

    /** How long the song really is (ms), from YouTube, to check the audio file's own length against. */
    private var expectedMs: Long? = null
    /**
     * Set when the audio file says it's far longer than the song really is. Some of
     * YouTube's files do: a 2-minute song claims 4 minutes, and after the music ends
     * ExoPlayer plays 2 minutes of nothing. The song is treated as finished here (ms).
     */
    private var realEndMs: Long? = null

    // Load timing for the log: tap → audio link found → first sound. Filter Logcat by "MuZ".
    private var tapAt = 0L
    private var linkMs = 0L

    /**
     * Reads audio through the on-disk cache: pre-buffered starts come from disk,
     * the rest streams from YouTube (and is cached as it plays).
     */
    private val dataSource: CacheDataSource.Factory = CacheDataSource.Factory()
        .setCache(AudioCache.get(context))
        .setUpstreamDataSourceFactory(
            DefaultHttpDataSource.Factory().setUserAgent(NewPipeDownloader.USER_AGENT),
        )
        .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)

    /** Liked songs saved on the device: played from there, no internet needed. */
    private val downloads = Downloads.get(context)
    /** Plays saved files straight from storage (not through the streaming cache). */
    private val localSources = ProgressiveMediaSource.Factory(DefaultDataSource.Factory(context.applicationContext))

    /** Downloading the next song's first seconds (cancelled if you move on). */
    private var preloadJob: Job? = null
    @Volatile private var preloadWriter: CacheWriter? = null

    private val exo: ExoPlayer = ExoPlayer.Builder(context.applicationContext)
        .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource))
        // Keep what's already played in memory too (up to 5 minutes: a whole song for most),
        // so rewinds are instant. Anything older comes back from the disk cache, never
        // re-downloaded. (ExoPlayer fixes this when the player is made, so it can't vary per song.)
        //
        // Ahead: keep loading up to 5 minutes ahead (the whole song for most), so it plays on
        // through tunnels and dead zones instead of stopping 50 seconds later.
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBackBuffer(BACK_BUFFER_MS, /* retainBackBufferFromKeyframe = */ true)
                // Fills to 5 minutes ahead, then waits until it's down to 4 before topping up,
                // so it loads in bursts and the next songs' downloads get the gaps in between.
                .setBufferDurationsMs(
                    /* minBufferMs = */ AHEAD_BUFFER_MS - TOP_UP_GAP_MS,
                    /* maxBufferMs = */ AHEAD_BUFFER_MS,
                    /* bufferForPlaybackMs = */ 2_500,
                    /* bufferForPlaybackAfterRebufferMs = */ 5_000,
                )
                .setTargetBufferBytes(TARGET_BUFFER_BYTES)
                .setPrioritizeTimeOverSizeThresholds(true)
                .build(),
        )
        // Keep the CPU and Wi-Fi awake while playing with the screen off.
        .setWakeMode(C.WAKE_MODE_NETWORK)
        // Pause for navigation prompts / calls, and when headphones or Bluetooth drop.
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
                .build(),
            /* handleAudioFocus = */ true,
        )
        .setHandleAudioBecomingNoisy(true)
        .build()
        .apply { addListener(Listener()) }

    /**
     * What the media session talks to (steering-wheel buttons, Bluetooth, the
     * headunit's own media controls, voice assistants): ExoPlayer, but with
     * next / previous going through our queue, and Play loading the song first
     * when it isn't loaded yet (e.g. last time's song after a restart).
     */
    val sessionPlayer: Player by lazy { SessionPlayer() }

    private inner class SessionPlayer : ForwardingPlayer(exo) {
        override fun getAvailableCommands(): Player.Commands =
            super.getAvailableCommands().buildUpon()
                .addAll(
                    Player.COMMAND_PLAY_PAUSE,
                    Player.COMMAND_SEEK_TO_NEXT,
                    Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                    Player.COMMAND_SEEK_TO_PREVIOUS,
                    Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                )
                .build()

        override fun isCommandAvailable(command: Int): Boolean = getAvailableCommands().contains(command)

        // ExoPlayer only ever holds the one song playing, so when it tells the media session
        // which commands work, it never includes next / previous: the car's display and the
        // system then grey those buttons out. Listeners hear our list instead.
        private val wrapped = HashMap<Player.Listener, Player.Listener>()

        override fun addListener(listener: Player.Listener) {
            val w = wrapped.getOrPut(listener) { WithOurCommands(listener) }
            super.addListener(w)
        }

        override fun removeListener(listener: Player.Listener) {
            wrapped.remove(listener)?.let { super.removeListener(it) }
        }

        private inner class WithOurCommands(private val inner: Player.Listener) : Player.Listener by inner {
            override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
                inner.onAvailableCommandsChanged(getAvailableCommands())
            }
        }

        override fun play() {
            if (needsLoad()) loadAndPlay() else super.play()
        }

        // The song's real length for the car's display, when the file claims more (see realEndMs).
        override fun getDuration(): Long = fixedDurationMs() ?: super.getDuration()
        override fun getContentDuration(): Long = fixedDurationMs() ?: super.getContentDuration()

        override fun seekToNext() { this@PlayerController.next() }
        override fun seekToNextMediaItem() { this@PlayerController.next() }
        override fun seekToPrevious() { this@PlayerController.previous() }
        override fun seekToPreviousMediaItem() { this@PlayerController.previous() }
        override fun hasNextMediaItem(): Boolean = this@PlayerController.hasNext
        override fun hasPreviousMediaItem(): Boolean = this@PlayerController.current != null
    }

    private fun fixedDurationMs(): Long? = if (realEndMs != null) expectedMs else null

    /** There's a song, but ExoPlayer doesn't have it loaded (restored from last time, or it failed). */
    private fun needsLoad(): Boolean = current != null && (restoredAtMs != null || exo.mediaItemCount == 0)

    private fun loadAndPlay() {
        val at = restoredAtMs
        if (at != null) playAt(index, resumeAtMs = at) else playAt(index)
    }

    init {
        restoreState()
        // Liked-song downloads wait while the song playing is loading, so they never make it stutter.
        downloads.shouldYield = { exo.isLoading }
        // Seek bar / timer: read the position a few times a second while playing.
        scope.launch {
            while (isActive) {
                if (exo.isPlaying) {
                    val at = exo.currentPosition
                    positionSeconds = (at / 1000f).coerceAtMost(durationSeconds.takeIf { it > 0f } ?: Float.MAX_VALUE)
                    realEndMs?.let { end -> if (at >= end) reachedRealEnd() }
                    playedMs += POLL_MS
                    sinceSaveMs += POLL_MS
                    if (sinceSaveMs >= SAVE_EVERY_MS) saveState()
                    if (!reportedPlay && playedMs >= COUNTS_AS_PLAYED_MS) {
                        reportedPlay = true
                        current?.let { onPlayedLongEnough?.invoke(it) }
                    }
                }
                delay(POLL_MS)
            }
        }
    }

    // ---- Controls ----

    /**
     * Plays [tracks] starting at [startIndex]; the rest become the queue.
     * [wrap]: start over after the last song (libraries / playlists pass true).
     */
    fun playQueue(tracks: List<Track>, startIndex: Int, name: String? = null, wrap: Boolean = false) {
        if (startIndex !in tracks.indices) return
        stopMix()
        heldQueued.clear()
        originalOrder = tracks
        queueName = name
        wrapQueue = wrap
        if (shuffle) {
            // Keep the tapped song first, shuffle the rest after it.
            val first = tracks[startIndex]
            queue = listOf(first) + (tracks - first).shuffled()
            playAt(0)
        } else {
            queue = tracks
            playAt(startIndex)
        }
        expanded = true
    }

    /**
     * Plays [track] (tapped in search results), followed by YouTube's Mix for it
     * rather than the other search results.
     */
    fun playWithMix(track: Track) {
        stopMix()
        heldQueued.clear()
        autoMix = true
        mixSeen += track.videoId
        originalOrder = listOf(track)
        queueName = null
        wrapQueue = false
        queue = listOf(track)
        playAt(0) // also starts loading the mix
        expanded = true
    }

    /**
     * Hold-to-queue: [track] plays after the current song (and after anything
     * queued before it), ahead of the rest of the list or mix. If nothing is
     * playing it just starts playing. Returns true if it was queued.
     */
    fun addToQueue(track: Track): Boolean {
        val now = current
        if (now == null) {
            playWithMix(track)
            return false
        }
        // Already coming up later? Move it forward rather than playing it twice.
        val behind = queue.take(index + 1)
        val ahead = queue.drop(index + 1).filter { it.videoId != track.videoId }
        val queuedFirst = ahead.takeWhile { it.videoId in heldQueued }.size
        queue = behind + ahead.take(queuedFirst) + track + ahead.drop(queuedFirst)

        // Same spot in the unshuffled order, so turning shuffle off keeps it.
        val base = originalOrder.filter { it.videoId != track.videoId || it == now }
        val at = (base.indexOf(now) + 1).coerceAtLeast(0)
        val afterNow = base.drop(at)
        val q = afterNow.takeWhile { it.videoId in heldQueued }.size
        originalOrder = base.take(at) + afterNow.take(q) + track + afterNow.drop(q)

        heldQueued += track.videoId
        mixSeen += track.videoId
        if (queuedFirst == 0) preloadNext() // it's the very next song now
        return true
    }

    /** True if [track] was added with a hold and hasn't played yet. */
    fun isHeldQueued(track: Track): Boolean = track.videoId in heldQueued

    /** Queue list: jump straight to the song at [i]. Held songs passed over stay where they are. */
    fun skipTo(i: Int) {
        if (i !in queue.indices || i == index) return
        playAt(i)
    }

    /** Queue page drag: move the upcoming song at [from] to [to] (both after the current song). */
    fun moveInQueue(from: Int, to: Int) {
        if (from == to || from <= index || to <= index || from !in queue.indices || to !in queue.indices) return
        queue = queue.toMutableList().apply { add(to, removeAt(from)) }
        keepOrderInSync()
        if (from == index + 1 || to == index + 1) preloadNext()
    }

    /**
     * Queue page double-tap: the song at [i] joins the songs you've queued, at
     * the end of them (like hold-to-queue), ahead of the rest of the list or mix.
     * Double-tapping a song that's already one of them moves it to the very front.
     */
    fun playNext(i: Int) {
        if (i !in queue.indices || i == index) return
        val track = queue[i]
        val list = queue.toMutableList()
        list.removeAt(i)
        val now = if (i < index) index - 1 else index
        val alreadyQueued = i > index && track.videoId in heldQueued
        val queuedAhead = if (alreadyQueued) 0
            else list.drop(now + 1).takeWhile { it.videoId in heldQueued }.size
        val at = now + 1 + queuedAhead
        list.add(at, track)
        queue = list
        index = now
        heldQueued += track.videoId
        keepOrderInSync()
        if (at == now + 1 || i == now + 1) preloadNext()
    }

    /** Hand-arranged queue: unshuffled, the "original" order is simply what's shown. */
    private fun keepOrderInSync() {
        if (!shuffle) originalOrder = queue
    }

    /** Queue list: take the upcoming song at [i] out. */
    fun removeFromQueue(i: Int) {
        if (i <= index || i !in queue.indices) return
        val track = queue[i]
        queue = queue.toMutableList().apply { removeAt(i) }
        val o = originalOrder.indexOfLast { it.videoId == track.videoId }
        if (o >= 0) originalOrder = originalOrder.toMutableList().apply { removeAt(o) }
        heldQueued -= track.videoId
        if (i == index + 1) preloadNext()
        current?.let { if (autoMix && index >= queue.size - 3) extendMix(it) }
    }

    private fun stopMix() {
        mixJob?.cancel()
        mixJob = null
        autoMix = false
        advanceWhenMixArrives = false
        mixSeen.clear()
    }

    /** Append [seed]'s Mix to the queue (only new songs). */
    private fun extendMix(seed: Track) {
        if (mixJob?.isActive == true) return
        mixJob = scope.launch {
            val more = YouTubeMix.upNext(seed).filter { mixSeen.add(it.videoId) }
            if (!autoMix || more.isEmpty()) return@launch
            val hadNext = index < queue.size - 1
            originalOrder = originalOrder + more
            queue = queue + if (shuffle) more.shuffled() else more
            if (!hadNext) preloadNext()
            if (advanceWhenMixArrives) {
                advanceWhenMixArrives = false
                next()
            }
        }
    }

    /** The library being played was renamed: show the new name ("Road trip — 3 of 20"). */
    fun renameQueue(from: String, to: String) {
        if (queueName == from) {
            queueName = to
            saveState()
        }
    }

    /** Shuffle the songs after the current one; turning it off restores the original order. */
    fun toggleShuffle() {
        val now = current
        shuffle = !shuffle
        if (now == null) return
        if (autoMix) {
            // A mix keeps what's been played behind you; only the songs ahead move.
            val played = queue.take(index + 1)
            val ahead = originalOrder.filter { it !in played }
            queue = played + if (shuffle) ahead.shuffled() else ahead
            preloadNext()
            return
        }
        if (shuffle) {
            queue = listOf(now) + (originalOrder - now).shuffled()
            index = 0
        } else {
            queue = originalOrder
            index = originalOrder.indexOf(now).coerceAtLeast(0)
        }
        preloadNext()
    }

    fun toggleLoop() {
        loopSong = !loopSong
        exo.repeatMode = if (loopSong) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
    }

    fun togglePlay() {
        if (current == null) return
        // First Play after reopening the app: load last time's song where it was left.
        if (needsLoad()) {
            loadAndPlay()
            return
        }
        if (exo.isPlaying) exo.pause() else exo.play()
    }

    fun next() {
        when {
            index < queue.size - 1 -> playAt(index + 1)
            wrapQueue && queue.isNotEmpty() -> playAt(0) // back to the start
            autoMix -> current?.let { // more songs on the way (or try again if the last top-up failed)
                advanceWhenMixArrives = true
                extendMix(it)
            }
        }
    }

    /**
     * Like most players: restarts the song if you're past 2.5 seconds, else goes back one.
     * In a library (which loops), back from the first song goes to the last.
     */
    fun previous() {
        when {
            positionSeconds > 2.5f || !hasPrevious -> seekTo(0f)
            index > 0 -> playAt(index - 1)
            else -> playAt(queue.size - 1) // first song of a looping library → the last
        }
    }

    fun seekTo(seconds: Float) {
        positionSeconds = seconds.coerceIn(0f, durationSeconds.coerceAtLeast(0f))
        // Not loaded yet (restored from last time): Play will start from here.
        if (restoredAtMs != null) restoredAtMs = (positionSeconds * 1000).toLong()
        else exo.seekTo((positionSeconds * 1000).toLong())
    }

    // ---- Remembering the last song across app restarts ----

    /** Saves the queue, the song and where it's at. Called as it plays, on pause, and when the app goes away. */
    fun saveState() {
        sinceSaveMs = 0L
        val now = current
        if (now == null) {
            saved.edit().clear().apply()
            return
        }
        // Keep the file small: at most a few hundred songs around the current one.
        val from = (index - KEEP_BEHIND).coerceAtLeast(0)
        val to = (index + KEEP_AHEAD).coerceAtMost(queue.size)
        val kept = queue.subList(from, to)
        val keptIds = kept.mapTo(HashSet()) { it.videoId }
        val positionMs = restoredAtMs
            ?: if (exo.mediaItemCount > 0) exo.currentPosition else (positionSeconds * 1000).toLong()
        val state = JSONObject()
            .put("queue", kept.toJson())
            .put("original", originalOrder.filter { it.videoId in keptIds }.toJson())
            .put("index", index - from)
            .put("positionMs", positionMs)
            .put("durationSeconds", durationSeconds.toDouble())
            .put("wrap", wrapQueue)
            .put("autoMix", autoMix)
            .put("shuffle", shuffle)
            .put("loop", loopSong)
            .put("held", JSONArray(heldQueued.filter { it in keptIds }))
            .apply { queueName?.let { put("name", it) } }
        saved.edit().putString(KEY_STATE, state.toString()).apply()
    }

    /** Puts last time's song back in the dock, paused where it was left. Nothing loads until Play. */
    private fun restoreState() {
        val json = saved.getString(KEY_STATE, null) ?: return
        runCatching {
            val o = JSONObject(json)
            val q = o.getJSONArray("queue").toTracks()
            val i = o.getInt("index")
            if (i !in q.indices) return
            queue = q
            originalOrder = o.optJSONArray("original")?.toTracks()?.takeIf { it.isNotEmpty() } ?: q
            index = i
            queueName = if (o.has("name")) o.getString("name") else null
            wrapQueue = o.optBoolean("wrap")
            autoMix = o.optBoolean("autoMix")
            if (autoMix) q.mapTo(mixSeen) { it.videoId }
            shuffle = o.optBoolean("shuffle")
            loopSong = o.optBoolean("loop")
            exo.repeatMode = if (loopSong) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
            o.optJSONArray("held")?.let { arr -> for (k in 0 until arr.length()) heldQueued += arr.getString(k) }
            val at = o.optLong("positionMs")
            restoredAtMs = at
            positionSeconds = at / 1000f
            durationSeconds = o.optDouble("durationSeconds", 0.0).toFloat()
                .takeIf { it > 0f } ?: (q[i].durationSeconds ?: 0).toFloat()
            // A whole new play only counts for History once it's played a while.
            reportedPlay = true
        }.onFailure { Log.w(TAG, "Couldn't restore last song: ${it.message}") }
    }

    /** The music has ended in a file that claims to be longer (see [realEndMs]): loop or move on. */
    private fun reachedRealEnd() {
        if (loopSong) {
            exo.seekTo(0)
            return
        }
        exo.pause() // not the silence while the next song loads
        positionSeconds = durationSeconds
        next()
    }

    fun release() {
        saveState()
        preloadWriter?.cancel()
        scope.cancel()
        exo.release()
    }

    private fun playAt(i: Int, resumeAtMs: Long = 0L) {
        val track = queue.getOrNull(i) ?: return
        if (track.videoId != retriedVideoId) retriedVideoId = null
        skipJob?.cancel()
        loadJob?.cancel()
        restoredAtMs = null // loading for real now
        index = i
        error = null
        heldQueued -= track.videoId
        advanceWhenMixArrives = false
        // Mix running low: fetch more, seeded by this song so it keeps drifting naturally.
        if (autoMix && i >= queue.size - 3) extendMix(track)
        // A fresh play (not a resume after a link refresh) starts the 3-second count again.
        if (resumeAtMs == 0L) {
            playedMs = 0L
            reportedPlay = false
        }
        positionSeconds = resumeAtMs / 1000f
        durationSeconds = (track.durationSeconds ?: 0).toFloat()
        expectedMs = track.durationSeconds?.takeIf { it > 0 }?.let { it * 1000L }
        realEndMs = null
        isBuffering = true
        exo.stop()
        tapAt = SystemClock.elapsedRealtime()

        loadJob = scope.launch {
            // Saved on the device (liked): play the file. Instant, and works offline.
            downloads.audioFile(track.videoId)?.let { file ->
                linkMs = 0L
                exo.setMediaSource(
                    localSources.createMediaSource(mediaItem(track, Uri.fromFile(file).toString(), cacheKey = null)),
                    resumeAtMs,
                )
                exo.prepare()
                exo.play()
                preloadNext()
                return@launch
            }
            try {
                val url = AudioStreams.urlFor(track.videoId)
                linkMs = SystemClock.elapsedRealtime() - tapAt
                if (current?.videoId != track.videoId) return@launch // moved on meanwhile
                // The link says the audio's length to the millisecond; use it unless it's longer
                // than the video (rounded down to whole seconds, so allow up to 1 s more).
                DUR.find(url)?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it > 0 }?.let { dur ->
                    val fromLink = (dur * 1000).toLong()
                    expectedMs = expectedMs?.let { minOf(fromLink, it + 1_000) } ?: fromLink
                }
                exo.setMediaItem(mediaItem(track, url, cacheKey(track.videoId, url)), resumeAtMs)
                exo.prepare()
                exo.play()
                preloadNext()
            } catch (e: AudioUnavailableException) {
                fail(PlayerError.from(e.reason))
            }
        }
    }

    /**
     * While this song plays, get the next one ready: once this one has finished
     * loading, download the next song's first 5 minutes (the whole song for
     * most) into the disk cache, so it starts instantly and plays through dead
     * zones too; then the first ~5 seconds of the song after that, so even a
     * double skip starts straight away. (Skipping it wastes that
     * download; a cached song costs nothing to play again.)
     */
    private fun preloadNext() {
        preloadJob?.cancel()
        preloadWriter?.cancel()
        val next = queuedAhead(1) ?: return
        val after = queuedAhead(2)?.takeIf { it.videoId != next.videoId }
        // Strictly in order, one at a time, so nothing competes for a weak signal:
        //   1. the song playing (ExoPlayer buffers it 5 minutes ahead) always comes first;
        //   2. then the next song's first 5 minutes;
        //   3. then the first ~5 seconds of the one after.
        // Whenever the song playing needs more, the download in progress pauses for it.
        preloadJob = scope.launch {
            delay(1_500) // let the song that's playing get going
            cacheStart(next) { url -> firstMinutesBytes(url) }
            if (after != null) cacheStart(after) { SONG_START_BYTES }
        }
    }

    /** Waits while the song that's playing is loading (it always goes first). */
    private suspend fun waitForPlayingSong() {
        while (exo.isLoading) delay(500)
    }

    /** The song [steps] places after the current one (libraries wrap round), if any. */
    private fun queuedAhead(steps: Int): Track? {
        if (queue.isEmpty() || index < 0) return null
        val i = index + steps
        return when {
            i < queue.size -> queue[i]
            wrapQueue -> queue[i % queue.size].takeIf { it.videoId != current?.videoId }
            else -> null
        }
    }

    /**
     * Downloads the start of [track] (the first [bytes] of its audio) into the disk
     * cache, under the same key playback uses. Already cached (e.g. played recently)
     * costs nothing; failures just mean no head start.
     */
    private suspend fun cacheStart(track: Track, bytes: (url: String) -> Long) {
        if (downloads.isDownloaded(track.videoId)) return // saved on the device: nothing to fetch
        waitForPlayingSong()
        val url = runCatching { AudioStreams.urlFor(track.videoId) }.getOrNull() ?: return
        while (true) {
            waitForPlayingSong()
            val writer = CacheWriter(
                dataSource.createDataSource(),
                DataSpec.Builder()
                    .setUri(url)
                    .setKey(cacheKey(track.videoId, url))
                    .setPosition(0)
                    .setLength(bytes(url))
                    .build(),
                /* temporaryBuffer = */ null,
                /* progressListener = */ null,
            )
            preloadWriter = writer
            val finished = coroutineScope {
                // The song playing needs data: pause this download (it resumes where it stopped).
                val yieldToPlaying = launch {
                    while (true) {
                        delay(300)
                        if (exo.isLoading) { writer.cancel(); break }
                    }
                }
                val ok = withContext(Dispatchers.IO) { runCatching { writer.cache() }.isSuccess }
                yieldToPlaying.cancel()
                ok
            }
            if (preloadWriter === writer) preloadWriter = null
            if (finished) return
            // Paused for the song playing: carry on once it's done. Any other failure: give up
            // (it just means no head start).
            if (!exo.isLoading) return
        }
    }

    /**
     * The song for ExoPlayer, with its title / artist / artwork for the car's media display.
     * [cacheKey]: streamed songs go through the disk cache under it; saved ones (null) don't.
     */
    private fun mediaItem(track: Track, url: String, cacheKey: String?): MediaItem =
        MediaItem.Builder()
            .setMediaId(track.videoId)
            .setUri(url)
            .apply { if (cacheKey != null) setCustomCacheKey(cacheKey) }
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.title)
                    .setArtist(track.artist)
                    // Saved artwork if the song is downloaded, so the car's display has it offline too.
                    .setArtworkUri(
                        downloads.localImage(track.artworkUrl)?.let { Uri.fromFile(it) } ?: Uri.parse(track.artworkUrl)
                    )
                    .setAlbumTitle(queueName)
                    .build(),
            )
            .build()

    /**
     * Cache entries are keyed by video + audio format (YouTube's "itag"), not by
     * the stream link, which expires and changes on every lookup. The format is
     * part of the key so bytes from one format are never mixed with another.
     */
    /**
     * How many bytes the first [NEXT_SONG_MS] of a stream take. YouTube's stream
     * links say the file's size ("clen") and length in seconds ("dur"); without
     * them, assume 160 kbps. Includes a little extra for the file's header.
     */
    private fun firstMinutesBytes(url: String): Long {
        val size = CLEN.find(url)?.groupValues?.get(1)?.toLongOrNull()
        val seconds = DUR.find(url)?.groupValues?.get(1)?.toDoubleOrNull()
        val wanted = NEXT_SONG_MS / 1000.0
        return if (size != null && seconds != null && seconds > 0) {
            if (seconds <= wanted) C.LENGTH_UNSET.toLong() // shorter than that: the whole song
            else (size * (wanted / seconds)).toLong() + HEADER_BYTES
        } else {
            (wanted * 160_000 / 8).toLong() + HEADER_BYTES
        }
    }

    private fun cacheKey(videoId: String, url: String): String =
        "$videoId:" + (ITAG.find(url)?.groupValues?.get(1) ?: "audio")

    private fun fail(e: PlayerError) {
        // No internet: carry on with the next song that's saved on the device, if there is one.
        if (e == PlayerError.Offline) nextDownloaded()?.let { j ->
            error = PlayerError.OfflineSkipping
            isPlaying = false
            isBuffering = false
            skipJob = scope.launch {
                delay(2500)
                playAt(j)
            }
            return
        }
        error = e
        isPlaying = false
        isBuffering = false
        // Songs that can't be played move on by themselves.
        if (e.skippable && hasNext) {
            skipJob = scope.launch {
                delay(2500)
                next()
            }
        }
    }

    /** The next song in the queue (looping round in a library) that's saved on the device. */
    private fun nextDownloaded(): Int? {
        if (queue.isEmpty() || index < 0) return null
        for (k in 1 until queue.size) {
            val j = index + k
            val at = when {
                j < queue.size -> j
                wrapQueue -> j % queue.size
                else -> return null
            }
            if (downloads.isDownloaded(queue[at].videoId)) return at
        }
        return null
    }

    private inner class Listener : Player.Listener {
        override fun onIsPlayingChanged(playing: Boolean) {
            isPlaying = playing
            // Paused: remember exactly where. (Not while switching songs, when the old one stops.)
            if (!playing && !isBuffering) saveState()
            if (playing && tapAt > 0) {
                val total = SystemClock.elapsedRealtime() - tapAt
                Log.d(TAG, "Load \"${current?.title}\": find audio ${linkMs} ms + buffer ${total - linkMs} ms = ${total} ms")
                tapAt = 0
            }
        }

        override fun onPlaybackStateChanged(state: Int) {
            isBuffering = state == Player.STATE_BUFFERING
            if (state == Player.STATE_READY) {
                val d = exo.duration
                val expected = expectedMs
                if (expected != null && d != C.TIME_UNSET && d > expected + LENGTH_SLACK_MS && d > expected * 1.15) {
                    // The file claims to be much longer than the song (silence after the music):
                    // show the real length and move on when the music ends.
                    Log.w(TAG, "\"${current?.title}\": file says ${d / 1000} s, song is ${expected / 1000} s")
                    realEndMs = expected + END_GRACE_MS
                    durationSeconds = expected / 1000f
                } else if (d != C.TIME_UNSET && d > 0) {
                    realEndMs = null
                    durationSeconds = d / 1000f
                }
            }
            if (state == Player.STATE_ENDED) {
                // (Loop-this-song is handled by ExoPlayer's repeat mode, so ENDED means move on.)
                positionSeconds = durationSeconds
                next()
            }
        }

        override fun onPlayerError(e: PlaybackException) {
            val track = current ?: return
            if (downloads.isDownloaded(track.videoId) && retriedVideoId != track.videoId) {
                // The saved copy won't play (damaged): stream it instead, and save it again.
                retriedVideoId = track.videoId
                val at = exo.currentPosition
                downloads.redownload(track)
                playAt(index, resumeAtMs = at)
                return
            }
            if (retriedVideoId != track.videoId) {
                // Most often an expired link: fetch a fresh one and carry on from here.
                retriedVideoId = track.videoId
                AudioStreams.forget(track.videoId)
                playAt(index, resumeAtMs = exo.currentPosition)
            } else {
                fail(PlayerError.Other)
            }
        }
    }
}

private const val TAG = "MuZ"

private const val POLL_MS = 250L
/** A file is only taken to be wrong about its length if it claims at least this much more. */
private const val LENGTH_SLACK_MS = 10_000L
/** Played on this long past the song's real length, in case its last notes run a little over. */
private const val END_GRACE_MS = 1_000L
/** Already-played audio kept in memory for instant rewinds: about 5 MB at 128 kbps. */
private const val BACK_BUFFER_MS = 5 * 60_000
/** While playing, save where we are this often (so a sudden power-off loses little). */
private const val SAVE_EVERY_MS = 5_000L
private const val KEY_STATE = "state"
private const val KEEP_BEHIND = 50
private const val KEEP_AHEAD = 250
/** A song goes into History once it has played this long. */
private const val COUNTS_AS_PLAYED_MS = 3_000L

/** Load the song that's playing this far ahead (the whole song for most). */
private const val AHEAD_BUFFER_MS = 5 * 60_000
/** ...topping it up only once it's this much below that. */
private const val TOP_UP_GAP_MS = 60_000
/** Memory allowed for that (5 min at 128 kbps is ~5 MB; some streams run higher). */
private const val TARGET_BUFFER_BYTES = 16 * 1024 * 1024
/**
 * The song after next: ~5 seconds of audio (~100 KB at 160 kbps) plus room for
 * the file's header, enough to start straight away.
 */
private const val SONG_START_BYTES = 160L * 1024
/** How much of the next song to download ahead of time. */
private const val NEXT_SONG_MS = 5 * 60_000
/** Room for the file's header / index at the start. */
private const val HEADER_BYTES = 64L * 1024
private val CLEN = Regex("[?&]clen=(\\d+)")
private val DUR = Regex("[?&]dur=([\\d.]+)")

private val ITAG = Regex("[?&]itag=(\\d+)")

/** Why a song couldn't be played, in words for the screen. */
enum class PlayerError(val message: String, val skippable: Boolean) {
    Unavailable("This song isn't available", skippable = true),
    AgeRestricted("This song is age-restricted on YouTube", skippable = true),
    Offline("No internet connection", skippable = false),
    /** No internet, but a liked (saved) song is coming up: the player skips to it. */
    OfflineSkipping("No internet: playing your downloaded songs", skippable = true),
    RateLimited("YouTube is limiting requests; try again shortly", skippable = false),
    ExtractorOutdated("YouTube changed something; the app needs an update", skippable = false),
    Other("Couldn't play this song", skippable = true);

    companion object {
        fun from(reason: AudioUnavailableException.Reason) = when (reason) {
            AudioUnavailableException.Reason.Unavailable -> Unavailable
            AudioUnavailableException.Reason.AgeRestricted -> AgeRestricted
            AudioUnavailableException.Reason.Offline -> Offline
            AudioUnavailableException.Reason.RateLimited -> RateLimited
            AudioUnavailableException.Reason.ExtractorOutdated -> ExtractorOutdated
        }
    }
}
