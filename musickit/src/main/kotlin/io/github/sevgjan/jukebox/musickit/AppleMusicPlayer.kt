package io.github.sevgjan.jukebox.musickit

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.HandlerThread
import android.util.Log
import com.apple.android.music.playback.controller.MediaPlayerController
import com.apple.android.music.playback.controller.MediaPlayerControllerFactory
import com.apple.android.music.playback.model.AudioQuality
import com.apple.android.music.playback.model.MediaContainerType
import com.apple.android.music.playback.model.MediaItemType
import com.apple.android.music.playback.model.MediaPlayerException
import com.apple.android.music.playback.model.PlaybackQueueMoveTargetType
import com.apple.android.music.playback.model.PlaybackRepeatMode
import com.apple.android.music.playback.model.PlaybackShuffleMode
import com.apple.android.music.playback.model.PlaybackState
import com.apple.android.music.playback.model.PlayerQueueItem
import com.apple.android.music.playback.player.MediaPlayerContextFactory
import com.apple.android.music.playback.preferences.MediaPlaybackPreferences
import com.apple.android.music.playback.queue.CatalogPlaybackQueueItemProvider
import com.apple.android.music.playback.queue.PlaybackModeContainer
import com.apple.android.music.playback.queue.PlaybackQueueInsertionType
import com.apple.android.music.playback.queue.PlaybackQueueItemsAdded
import com.apple.android.music.playback.queue.StationPlaybackQueueItemProvider
import com.apple.android.sdk.authentication.TokenProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/** What the tool needs to call the Apple Music API on the user's behalf. */
data class Credentials(val developerToken: String, val musicUserToken: String, val storefront: String)

/** The track the player is on. [catalogId] is its Apple Music catalog ID, when MusicKit knows it. */
data class NowPlaying(
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val catalogId: String? = null,
    /** Apple's cover picture, as a URL template with {w} and {h} in it. */
    val artworkUrl: String? = null,
)

/** A song waiting after the current one. [id] is MusicKit's queue ID, used to jump to, move or remove it. */
data class QueueEntry(val id: Long, val title: String, val artist: String)

enum class Repeat { OFF, ALL, ONE }

/** Where queued songs go: straight after the current song, or at the end of the queue. */
enum class Insert { NEXT, LATER }

/** The sleep timer: pauses at [endsAt] (wall-clock ms), or at the end of the song when [minutes] is 0. */
data class SleepTimer(val minutes: Int, val endsAt: Long)

/**
 * The one Apple Music player for the process, wrapping MusicKit's MediaPlayerController.
 *
 * Plain Kotlin types only, so the Light tool module can use it without touching Android APIs.
 * Commands run on MusicKit's own handler thread; state is published through StateFlows.
 */
object AppleMusicPlayer {
    private const val TAG = "AppleMusicPlayer"
    private const val PREFS = "jukebox-credentials"
    private const val SETTINGS = "jukebox-settings"
    private const val MAX_RECOVERIES = 3
    private const val CACHE_DAYS = 30
    /** How long a volume key is held before it skips instead (the first repeat comes at ~0.5 s). */
    private const val HOLD_MS = 600L
    /** Longer than this between key events is a new press, in case the let-go never arrives. */
    private const val PRESS_GAP_MS = 700L
    /** Clears a "Loading…" that MusicKit never ended, e.g. a song that failed without an error. */
    private const val LOADING_TIMEOUT_MS = 30_000L

    internal lateinit var appContext: Context
    private val thread by lazy { HandlerThread("AppleMusicPlayer").apply { start() } }
    private val handler by lazy { Handler(thread.looper) }
    private var controller: MediaPlayerController? = null

    private val _credentials = MutableStateFlow<Credentials?>(null)
    val credentials: StateFlow<Credentials?> = _credentials.asStateFlow()

    private val _nowPlaying = MutableStateFlow<NowPlaying?>(null)
    val nowPlaying: StateFlow<NowPlaying?> = _nowPlaying.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _isBuffering = MutableStateFlow(false)
    val isBuffering: StateFlow<Boolean> = _isBuffering.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    /** Position in the queue and its length, e.g. 3 of 12. */
    private val _queuePosition = MutableStateFlow(0 to 0)
    val queuePosition: StateFlow<Pair<Int, Int>> = _queuePosition.asStateFlow()

    /** What plays after the current song (MusicKit hands out a bounded list). */
    private val _upNext = MutableStateFlow<List<QueueEntry>>(emptyList())
    val upNext: StateFlow<List<QueueEntry>> = _upNext.asStateFlow()

    private val _repeat = MutableStateFlow(Repeat.OFF)
    val repeat: StateFlow<Repeat> = _repeat.asStateFlow()

    private val _shuffle = MutableStateFlow(false)
    val shuffle: StateFlow<Boolean> = _shuffle.asStateFlow()

    private val _sleep = MutableStateFlow<SleepTimer?>(null)
    val sleep: StateFlow<SleepTimer?> = _sleep.asStateFlow()

    /** Catalog ID of the song just tapped, until it starts playing (MusicKit takes ~2 s to start a song). */
    private val _loading = MutableStateFlow<String?>(null)
    val loading: StateFlow<String?> = _loading.asStateFlow()

    /** The last playback problem, in words, until the next play. */
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()


    /** Where the tool keeps copies of Apple Music API answers, to show lists at once and offline. */
    val cacheDir: File get() = File(appContext.cacheDir, "api")

    /** Cover art copies, next to [cacheDir]. */
    internal val artDir: File get() = File(appContext.cacheDir, "art")

    /**
     * Copies of Apple's data are a short-lived cache, not a store: anything not refreshed within
     * [CACHE_DAYS] is deleted, and everything goes on sign-out.
     */
    private fun pruneCache() {
        val cutoff = System.currentTimeMillis() - CACHE_DAYS * 24L * 60 * 60 * 1000
        listOf(cacheDir, artDir).forEach { dir ->
            dir.listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
        }
    }



    internal fun attach(context: Context) {
        appContext = context.applicationContext
        val prefs = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val dt = prefs.getString("dt", null)
        val mut = prefs.getString("mut", null)
        val sf = prefs.getString("sf", null)
        if (dt != null && mut != null && sf != null) _credentials.value = Credentials(dt, mut, sf)
        _holdToSkip.value = settings().getBoolean("hold_to_skip", true)
        // Colour while the tool is on screen (Settings › Colors), and grayscale back after a crash.
        (appContext as? Application)?.let { ScreenColors.attach(it) }
        ScreenColors.restoreIfStale()
        Thread({ runCatching { pruneCache() } }, "jukebox-prune").start()
        // Remembers the tool's screen so [quit] can close it before the process goes.
        (appContext as? Application)?.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(a: Activity, b: Bundle?) { activity = a }
            override fun onActivityDestroyed(a: Activity) { if (activity === a) activity = null }
            override fun onActivityStarted(a: Activity) {}
            override fun onActivityResumed(a: Activity) {}
            override fun onActivityPaused(a: Activity) {}
            override fun onActivityStopped(a: Activity) {}
            override fun onActivitySaveInstanceState(a: Activity, b: Bundle) {}
        })
    }

    @Volatile private var activity: Activity? = null

    /**
     * Quits completely, like a force stop: stops playback, lets go of MusicKit's player, ends the
     * playback service and the clock controls, closes the tool and ends the process. Nothing comes
     * back on its own; the next start is a fresh one.
     */
    fun quit() = handler.post {
        ScreenColors.restore()
        runCatching { controller?.stop() }
        runCatching { controller?.release() }
        controller = null
        setRestoreNow(false)
        appContext.stopService(Intent(appContext, PlaybackService::class.java))
        Handler(Looper.getMainLooper()).post {
            runCatching { activity?.finishAndRemoveTask() }
            // Let the service and the window go before the process does.
            Handler(Looper.getMainLooper()).postDelayed({ android.os.Process.killProcess(android.os.Process.myPid()) }, 300)
        }
    }

    private fun settings() = appContext.getSharedPreferences(SETTINGS, Context.MODE_PRIVATE)

    // The tool's own switches and short lists (its screens can't reach Android's preferences themselves).
    fun flag(name: String, default: Boolean): Boolean = settings().getBoolean(name, default)
    fun setFlag(name: String, on: Boolean) = settings().edit().putBoolean(name, on).apply()
    fun text(name: String): String? = settings().getString(name, null)
    fun setText(name: String, value: String?) = settings().edit().putString(name, value).apply()

    private val vibrator by lazy {
        runCatching { appContext.getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator }.getOrNull()
    }

    private val _volume = MutableStateFlow<Pair<Int, Int>?>(null)
    /** The media volume just set, as (level, max), while it's worth showing; null once it fades. */
    val volume: StateFlow<Pair<Int, Int>?> = _volume.asStateFlow()
    private val hideVolume = Runnable { _volume.value = null }

    /** One step of the music volume; whether it moved (not already at the top or bottom). */
    private fun stepVolume(up: Boolean): Boolean {
        val am = appContext.getSystemService(android.media.AudioManager::class.java) ?: return false
        val stream = android.media.AudioManager.STREAM_MUSIC
        val before = am.getStreamVolume(stream)
        am.adjustStreamVolume(stream, if (up) android.media.AudioManager.ADJUST_RAISE else android.media.AudioManager.ADJUST_LOWER, 0)
        val after = am.getStreamVolume(stream)
        _volume.value = after to am.getStreamMaxVolume(stream)
        val main = Handler(Looper.getMainLooper())
        main.removeCallbacks(hideVolume)
        main.postDelayed(hideVolume, 1_500)
        return after != before
    }

    /** The music volume now, for the media session's volume (see [PlaybackService]). */
    internal fun musicVolume(): Pair<Int, Int> {
        val am = appContext.getSystemService(android.media.AudioManager::class.java) ?: return 0 to 0
        return am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) to am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
    }

    // --- Volume keys: a press sets the music volume, a hold skips a song ---
    private var holdDir = 0
    private var holdLast = 0L
    private var holdStepped = false
    private val volumeMain = Handler(Looper.getMainLooper())
    /** Fires if the key is still down after [HOLD_MS]: the press was a hold. */
    private val holdFired = Runnable {
        val dir = holdDir
        if (dir == 0 || _nowPlaying.value == null || !_holdToSkip.value) return@Runnable
        holdDir = 2 * dir // done: ignore the rest of this hold
        if (holdStepped) stepVolume(dir < 0)
        if (dir > 0) next() else previousSong()
        keyClick()
    }

    private val _holdToSkip = MutableStateFlow(true)
    /** Settings › "Hold volume to skip". */
    val holdToSkip: StateFlow<Boolean> = _holdToSkip.asStateFlow()

    fun setHoldToSkip(on: Boolean) {
        _holdToSkip.value = on
        setFlag("hold_to_skip", on)
    }

    /**
     * A volume key going down (and, in the tool, again on each repeat while it's held). LightOS sends
     * the keys to the ringer (its silent / vibrate screen), so the tool takes them and sets the music
     * volume instead. Still down after a moment while something is loaded, up skips to the next song
     * and down to the previous one (with a tick to feel it with the screen off), and the volume step
     * goes back. With the screen off Android sends no repeats, only down and up, hence the timer.
     */
    fun volumeKeyDown(up: Boolean) {
        val dir = if (up) 1 else -1
        val now = android.os.SystemClock.uptimeMillis()
        val held = (holdDir == dir || holdDir == 2 * dir) && now - holdLast <= PRESS_GAP_MS
        holdLast = now
        if (held) {
            // A repeat. Skipping is the timer's job; without skipping, a hold keeps changing the volume.
            if (holdDir == dir && (!_holdToSkip.value || _nowPlaying.value == null)) stepVolume(up)
            return
        }
        holdDir = dir
        holdStepped = stepVolume(up)
        volumeMain.removeCallbacks(holdFired)
        volumeMain.postDelayed(holdFired, HOLD_MS)
    }

    /** The volume key let go. */
    fun volumeKeyUp() {
        holdDir = 0
        volumeMain.removeCallbacks(holdFired)
    }

    /** A short tick for a key press (lighter than LightOS's button click, for typing fast). */
    fun keyClick() {
        runCatching { vibrator?.vibrate(android.os.VibrationEffect.createOneShot(18, android.os.VibrationEffect.DEFAULT_AMPLITUDE)) }
    }

    /**
     * Builds MusicKit's player ahead of the first tap (native libraries, storefront, lease) and brings
     * back the last session if the process went away mid-song. Called when the tool opens, not at
     * process start: LightOS starts the process at boot too, and an idle player holds ~100 MB.
     */
    fun warmUp() {
        if (_credentials.value != null) handler.post { controller() }
    }

    private val tokens = object : TokenProvider {
        override fun getDeveloperToken(): String? = _credentials.value?.developerToken
        override fun getUserToken(): String? = _credentials.value?.musicUserToken
        override fun getAppleMusicStoreFrontId(): String? = _credentials.value?.storefront
    }

    fun signIn(credentials: Credentials) {
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("dt", credentials.developerToken)
            .putString("mut", credentials.musicUserToken)
            .putString("sf", credentials.storefront)
            .apply()
        _credentials.value = credentials
        _error.value = null
        handler.post { controller?.playbackStoreConfiguration?.notifyTokenChanged(appContext, tokens) }
        warmUp()
    }

    /** Opens [url] in Chromium (the LP3's browser), else whatever browser there is. */
    fun openBrowser(url: String) {
        val from = activity ?: return
        val view = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))
        runCatching { from.startActivity(Intent(view).setPackage("org.chromium.chrome")) }
            .recoverCatching { from.startActivity(view) }
            .onFailure { Log.w(TAG, "no browser for sign-in", it) }
    }

    fun signOut() {
        appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
        _credentials.value = null
        cacheDir.deleteRecursively()
        artDir.deleteRecursively()
        Artwork.clear()
        stop()
        handler.post {
            controller?.playbackStoreConfiguration?.notifyTokenChanged(appContext, tokens)
            // MusicKit's saved queue and playback state belong to the account that just left.
            runCatching { MediaPlayerContextFactory.createPlayerContext(appContext).clearData() }
        }
    }

    /** Replaces the queue with these catalog songs and starts at [startIndex]. */
    fun playSongs(catalogIds: List<String>, startIndex: Int = 0, shuffle: Boolean = false) = playSongs(catalogIds, startIndex, shuffle, retry = false)

    private fun playSongs(catalogIds: List<String>, startIndex: Int, shuffle: Boolean, retry: Boolean) {
        if (catalogIds.isEmpty()) return
        val start = startIndex.coerceIn(0, catalogIds.lastIndex)
        if (!retry) { recoveries = 0; failedId = null }
        lastStation = null
        lastSongs = catalogIds
        lastStart = start
        _error.value = null
        _loading.value = if (shuffle) null else catalogIds[start]
        handler.removeCallbacks(clearLoading)
        handler.postDelayed(clearLoading, LOADING_TIMEOUT_MS)
        startService()
        handler.post {
            val c = controller() ?: return@post
            val provider = CatalogPlaybackQueueItemProvider.Builder()
                .items(MediaItemType.SONG, *catalogIds.toTypedArray())
                .startItemIndex(start)
                .shuffleMode(if (shuffle) PlaybackShuffleMode.SHUFFLE_MODE_SONGS else PlaybackShuffleMode.SHUFFLE_MODE_OFF)
                .build()
            // Silence the old song at once; otherwise it plays on while the new one loads.
            if (c.playbackState == PlaybackState.PLAYING) c.pause()
            c.prepare(provider, true)
            setRestore(true)
        }
    }

    /** Replaces the queue with an Apple Music radio station ("ra.…"): songs like a song or artist, without end. */
    fun playStation(stationId: String) = playStation(stationId, retry = false)

    private fun playStation(stationId: String, retry: Boolean) {
        if (!retry) { recoveries = 0; failedId = null }
        lastStation = stationId
        _error.value = null
        _loading.value = null
        startService()
        handler.post {
            val c = controller() ?: return@post
            val provider = StationPlaybackQueueItemProvider.Builder()
                .containers(MediaContainerType.RADIO_STATION, stationId)
                .build()
            if (c.playbackState == PlaybackState.PLAYING) c.pause()
            c.prepare(provider, true)
            setRestore(true)
        }
    }

    /**
     * Adds songs to the queue: right after the current one ([Insert.NEXT]) or at the end ([Insert.LATER]).
     * With nothing loaded there's no queue to add to, so they start playing instead; returns true then.
     */
    fun enqueue(catalogIds: List<String>, where: Insert): Boolean {
        if (catalogIds.isEmpty()) return false
        if (_nowPlaying.value == null) {
            playSongs(catalogIds)
            return true
        }
        handler.post {
            val c = controller() ?: return@post
            val provider = CatalogPlaybackQueueItemProvider.Builder().items(MediaItemType.SONG, *catalogIds.toTypedArray()).build()
            val type = when (where) {
                Insert.NEXT -> PlaybackQueueInsertionType.INSERTION_TYPE_AFTER_CURRENT_ITEM
                Insert.LATER -> PlaybackQueueInsertionType.INSERTION_TYPE_AT_END
            }
            c.addQueueItems(provider, type)
        }
        return false
    }

    fun skipTo(entry: QueueEntry) = handler.post {
        val c = controller ?: return@post
        if (c.canSkipToQueueItem()) { startService(); c.skipToQueueItemWithId(entry.id) }
    }

    fun remove(entry: QueueEntry) = handler.post {
        val c = controller ?: return@post
        if (c.canEditPlaybackQueue()) c.removeQueueItemWithId(entry.id)
    }

    /** Moves a queued song to straight after the current one. */
    fun moveNext(entry: QueueEntry) = handler.post {
        val c = controller ?: return@post
        val current = c.currentItem?.playbackQueueId ?: return@post
        if (c.canEditPlaybackQueue()) c.moveQueueItemWithId(entry.id, current, PlaybackQueueMoveTargetType.MOVE_AFTER_TARGET)
    }

    fun togglePlayPause() = handler.post {
        val c = controller ?: return@post
        if (c.playbackState == PlaybackState.PLAYING) c.pause() else { startService(); c.play() }
    }

    fun play() = handler.post { controller?.let { startService(); it.play() } }
    fun pause() = handler.post { controller?.pause() }
    fun next() = handler.post { controller?.takeIf { it.canSkipToNextItem() }?.skipToNextItem() }
    fun previous() = handler.post {
        val c = controller ?: return@post
        // Like most players: restart the track unless it has only just begun.
        if (c.currentPosition > 3_000 || !c.canSkipToPreviousItem()) c.seekToPosition(0) else c.skipToPreviousItem()
    }
    /** Straight to the previous song, even mid-song (holding volume down). */
    fun previousSong() = handler.post {
        val c = controller ?: return@post
        if (c.canSkipToPreviousItem()) c.skipToPreviousItem() else c.seekToPosition(0)
    }
    fun seekTo(positionMs: Long) = handler.post { controller?.takeIf { it.canSeek() }?.seekToPosition(positionMs) }

    fun toggleShuffle() = handler.post {
        val c = controller ?: return@post
        if (!c.canSetShuffleMode()) return@post
        c.shuffleMode = if (c.shuffleMode == PlaybackShuffleMode.SHUFFLE_MODE_OFF) PlaybackShuffleMode.SHUFFLE_MODE_SONGS else PlaybackShuffleMode.SHUFFLE_MODE_OFF
    }

    /** Off, then the whole queue, then this song, then off again. */
    fun cycleRepeat() = handler.post {
        val c = controller ?: return@post
        if (!c.canSetRepeatMode()) return@post
        c.repeatMode = when (c.repeatMode) {
            PlaybackRepeatMode.REPEAT_MODE_OFF -> PlaybackRepeatMode.REPEAT_MODE_ALL
            PlaybackRepeatMode.REPEAT_MODE_ALL -> PlaybackRepeatMode.REPEAT_MODE_ONE
            else -> PlaybackRepeatMode.REPEAT_MODE_OFF
        }
    }

    private val sleepChoices = listOf(15, 30, 45, 60, 0)
    private val sleepNow = Runnable {
        _sleep.value = null
        controller?.pause()
    }

    /** Off, 15, 30, 45 or 60 minutes, the end of this song, then off again. */
    fun cycleSleep() = handler.post {
        val i = _sleep.value?.let { sleepChoices.indexOf(it.minutes) } ?: -1
        val minutes = sleepChoices.getOrNull(i + 1)
        handler.removeCallbacks(sleepNow)
        _sleep.value = minutes?.let { SleepTimer(it, if (it == 0) 0 else System.currentTimeMillis() + it * 60_000L) }
        if (minutes != null && minutes > 0) handler.postDelayed(sleepNow, minutes * 60_000L)
    }

    /** Ends playback and lets the service go; the tool won't bring this session back. */
    fun stop() = handler.post {
        controller?.stop()
        handler.removeCallbacks(sleepNow)
        _sleep.value = null
        _loading.value = null
        _nowPlaying.value = null
        _isPlaying.value = false
        _upNext.value = emptyList()
        _queuePosition.value = 0 to 0
        setRestore(false)
        appContext.stopService(Intent(appContext, PlaybackService::class.java))
    }

    /** Whether to bring the session back when the process starts again (it died, or was updated, mid-session). */
    private fun setRestore(on: Boolean) = settings().edit().putBoolean("restore", on).apply()

    /** The same, written before returning: the process is about to end. */
    private fun setRestoreNow(on: Boolean) = settings().edit().putBoolean("restore", on).commit()

    private fun startService() {
        if (PlaybackService.running) return
        // Not allowed from the background on Android 14 unless something (a visible screen, the clock
        // controls' overlay) exempts us; never worth a crash.
        runCatching { appContext.startForegroundService(Intent(appContext, PlaybackService::class.java)) }
            .onFailure { Log.w(TAG, "playback service not started", it) }
    }

    private fun controller(): MediaPlayerController? {
        controller?.let { return it }
        return try {
            // MusicKit doesn't load its own native code; Apple's sample app does this before creating the player.
            System.loadLibrary("c++_shared")
            System.loadLibrary("appleMusicSDK")
            // AAC 256 kbps. The lowest quality starts no faster: the ~2 s is MusicKit's per-song setup.
            MediaPlaybackPreferences.with(appContext).apply {
                setWifiAudioQuality(AudioQuality.HIGH_QUALITY)
                setCellularAudioQuality(AudioQuality.HIGH_QUALITY)
            }
            MediaPlayerControllerFactory.createLocalController(appContext, handler, tokens).also {
                it.addListener(listener)
                controller = it
                if (settings().getBoolean("restore", false)) it.restoreState(false, false)
            }
        } catch (e: Throwable) {
            Log.e(TAG, "MusicKit player not created", e)
            _error.value = "Apple's player didn't start. Close the tool and open it again."
            null
        }
    }

    /** MusicKit's own position callbacks are sparse, so read the position every half second while playing. */
    private val ticker: Runnable = object : Runnable {
        override fun run() {
            val c = controller ?: return
            if (c.playbackState != PlaybackState.PLAYING) return
            _positionMs.value = c.currentPosition.coerceAtLeast(0)
            handler.postDelayed(this, 500)
        }
    }

    private val clearLoading = Runnable { _loading.value = null }

    // --- Getting over Apple's player's bad moments ---
    /** The songs last asked for, to start again from when the player has to be rebuilt. */
    @Volatile private var lastSongs: List<String> = emptyList()
    @Volatile private var lastStart = 0
    /** The station last asked for, if the queue is a station: rebuilding starts it again. */
    @Volatile private var lastStation: String? = null
    /** Rebuilds since the last song that really played. */
    private var recoveries = 0
    /** The song that failed last, so a second failure on it skips it instead of trying forever. */
    private var failedId: String? = null

    /**
     * Apple's player sometimes loses a song's decryption key moving to the next one (DRM -27, "no
     * context found"), and after that refuses every queue until the process restarts. So: throw that
     * player away, make a new one, and carry on from the same song; if that same song fails again, go on
     * from the one after it. Gives up (and says so) after a few tries without anything playing.
     */
    private fun recover(c: MediaPlayerController, e: MediaPlayerException): Boolean {
        if (e.type != MediaPlayerException.TYPE_DRM && e.type != MediaPlayerException.TYPE_PLAYBACK_QUEUE &&
            e.type != MediaPlayerException.TYPE_UNKNOWN) return false
        if (recoveries >= MAX_RECOVERIES) return false
        lastStation?.let { station ->
            recoveries++
            Log.w(TAG, "player stuck on a station (type ${e.type}), rebuilding it and starting the station again")
            handler.post {
                runCatching { c.removeListener(listener) }
                runCatching { c.release() }
                if (controller === c) controller = null
                setRestore(false)
                handler.postDelayed({ playStation(station, retry = true) }, 400)
            }
            return true
        }
        fun id(q: PlayerQueueItem?) = q?.item?.subscriptionStoreId?.takeIf { it.isNotBlank() && it != "0" }
        val current = id(c.currentItem)
        // The player's own queue knows about songs added with NEXT / LAST; the last request doesn't.
        val queue = runCatching { c.queueItems.mapNotNull(::id) }.getOrDefault(emptyList())
        val (songs, from) = when {
            current != null && current in queue -> queue to queue.indexOf(current)
            current != null && current in lastSongs -> lastSongs to lastSongs.indexOf(current)
            current != null -> (listOf(current) + queue) to 0
            else -> lastSongs to lastStart // nothing loaded: the songs just tapped
        }
        if (songs.isEmpty()) return false
        var index = from
        if (current != null && current == failedId) index++ // the same song twice: skip it
        if (index > songs.lastIndex) return false
        recoveries++
        failedId = current
        Log.w(TAG, "player stuck (type ${e.type}), rebuilding it and going on from song ${index + 1} of ${songs.size}")
        handler.post {
            runCatching { c.removeListener(listener) }
            runCatching { c.release() }
            if (controller === c) controller = null
            setRestore(false) // a fresh player, not the broken one's saved state
            handler.postDelayed({ playSongs(songs, index, shuffle = false, retry = true) }, 400)
        }
        return true
    }

    private fun publish(c: MediaPlayerController, item: PlayerQueueItem? = c.currentItem) {
        val playing = c.playbackState == PlaybackState.PLAYING
        if (playing != _isPlaying.value) {
            handler.removeCallbacks(ticker)
            if (playing) handler.post(ticker)
        }
        _isPlaying.value = playing
        _isBuffering.value = c.isBuffering
        if (playing && !c.isBuffering) { _loading.value = null; recoveries = 0 }
        _positionMs.value = c.currentPosition.coerceAtLeast(0)
        _queuePosition.value = (c.playbackQueueIndex + 1) to c.playbackQueueItemCount
        _repeat.value = when (c.repeatMode) {
            PlaybackRepeatMode.REPEAT_MODE_ALL -> Repeat.ALL
            PlaybackRepeatMode.REPEAT_MODE_ONE -> Repeat.ONE
            else -> Repeat.OFF
        }
        _shuffle.value = c.shuffleMode != PlaybackShuffleMode.SHUFFLE_MODE_OFF
        _nowPlaying.value = item?.item?.let { media ->
            NowPlaying(
                title = media.title.orEmpty(),
                artist = media.artistName.orEmpty(),
                album = media.albumTitle.orEmpty(),
                durationMs = media.duration.takeIf { it > 0 } ?: c.duration.coerceAtLeast(0),
                catalogId = media.subscriptionStoreId?.takeIf { it.isNotBlank() && it != "0" },
                artworkUrl = runCatching { media.getArtworkUrl(600, 600) }.getOrNull()?.takeIf { it.startsWith("http") },
            )
        }
        publishQueue(c)
    }

    private fun publishQueue(c: MediaPlayerController) {
        _upNext.value = runCatching { c.queueItems }.getOrDefault(emptyList()).mapNotNull { q ->
            val media = q.item ?: return@mapNotNull null
            QueueEntry(q.playbackQueueId, media.title.orEmpty(), media.artistName.orEmpty())
        }
    }

    private val listener = object : MediaPlayerController.Listener {
        override fun onPlayerStateRestored(c: MediaPlayerController) = publish(c)
        override fun onPlaybackStateChanged(c: MediaPlayerController, previous: Int, current: Int) = publish(c)
        override fun onPlaybackStateUpdated(c: MediaPlayerController) = publish(c)
        override fun onBufferingStateChanged(c: MediaPlayerController, buffering: Boolean) {
            _isBuffering.value = buffering
            if (!buffering && c.playbackState == PlaybackState.PLAYING) _loading.value = null
        }
        override fun onCurrentItemChanged(c: MediaPlayerController, previous: PlayerQueueItem?, current: PlayerQueueItem?) =
            publish(c, current)
        override fun onItemEnded(c: MediaPlayerController, item: PlayerQueueItem, position: Long) {
            // Sleep timer set to the end of the song.
            if (_sleep.value?.minutes == 0) {
                _sleep.value = null
                c.pause()
            }
        }
        override fun onMetadataUpdated(c: MediaPlayerController, item: PlayerQueueItem) = publish(c, item)
        override fun onPlaybackQueueChanged(c: MediaPlayerController, items: MutableList<PlayerQueueItem>) = publish(c)
        override fun onPlaybackQueueItemsAdded(c: MediaPlayerController, added: PlaybackQueueItemsAdded) = publish(c)
        override fun onPlaybackModeChanged(c: MediaPlayerController, mode: PlaybackModeContainer) = publish(c)
        override fun onPlaybackRepeatModeChanged(c: MediaPlayerController, mode: Int) = publish(c)
        override fun onPlaybackShuffleModeChanged(c: MediaPlayerController, mode: Int) = publish(c)

        override fun onPlaybackError(c: MediaPlayerController, e: MediaPlayerException) {
            Log.w(TAG, "playback error type=${e.type}", e)
            if (recover(c, e)) return
            _loading.value = null
            _error.value = when (e.type) {
                // MusicKit retries these by itself.
                MediaPlayerException.TYPE_IO, MediaPlayerException.TYPE_FAILED_CONNECTION -> "No connection. Check Wi-Fi or data."
                MediaPlayerException.TYPE_USER_SUBSCRIPTION_INVALID -> "No active Apple Music subscription."
                MediaPlayerException.TYPE_MUSIC_USER_TOKEN_ERROR -> "Sign-in expired. Sign in again from Settings."
                MediaPlayerException.TYPE_PLAYBACK_LEASE -> "Apple Music started playing on another device."
                MediaPlayerException.TYPE_EXPLICIT_VERIFY_AGE -> "This song needs age verification."
                MediaPlayerException.TYPE_PLAYBACK_QUEUE -> "Couldn't load these songs."
                MediaPlayerException.TYPE_DRM -> "Apple's protection refused this song."
                else -> "Playback failed (${e.type})."
            }
            publish(c)
        }
    }
}
