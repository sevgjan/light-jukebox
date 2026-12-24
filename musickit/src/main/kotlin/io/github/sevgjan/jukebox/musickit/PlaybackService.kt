package io.github.sevgjan.jukebox.musickit

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.database.Cursor
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.net.Uri
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * Media foreground service: keeps the process (and so MusicKit's player) alive with the screen
 * off, publishes a platform MediaSession (headset and Bluetooth buttons), and runs the controls
 * under LightOS's clock. Lets go after 15 minutes paused, like the Light SDK's own detached
 * player; the player keeps its place, so play carries on from there.
 */
class PlaybackService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var session: MediaSession
    private var idleStop: Job? = null

    /** What the session was last told, so a seek (a jump the session can't predict) can be spotted. */
    private var toldPosition = 0L
    private var toldAt = 0L
    private var toldPlaying = false

    // Headphones pulled out or Bluetooth gone: pause instead of playing out of the speaker.
    private val noisy = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (i.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) AppleMusicPlayer.pause()
        }
    }

    override fun onCreate() {
        super.onCreate()
        running = true
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, "Playback", NotificationManager.IMPORTANCE_LOW),
        )
        session = MediaSession(this, "AppleMusic").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() { AppleMusicPlayer.play() }
                override fun onPause() { AppleMusicPlayer.pause() }
                override fun onSkipToNext() { AppleMusicPlayer.next() }
                override fun onSkipToPrevious() { AppleMusicPlayer.previous() }
                override fun onSeekTo(pos: Long) { AppleMusicPlayer.seekTo(pos) }
                override fun onStop() { AppleMusicPlayer.stop() }
            })
            isActive = true
        }
        // The volume keys, screen on or off, come to [volumeKeys] instead of the music stream while
        // this session plays, so Jukebox can tell a press (volume) from a hold (skip a song).
        scope.launch {
            AppleMusicPlayer.holdToSkip.collect { on ->
                if (on) {
                    session.setPlaybackToRemote(volumeKeys)
                } else {
                    session.setPlaybackToLocal(
                        android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build(),
                    )
                }
            }
        }
        registerReceiver(noisy, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), RECEIVER_NOT_EXPORTED)

        scope.launch {
            AppleMusicPlayer.nowPlaying.collect { np ->
                session.setMetadata(
                    MediaMetadata.Builder()
                        .putString(MediaMetadata.METADATA_KEY_TITLE, np?.title)
                        .putString(MediaMetadata.METADATA_KEY_ARTIST, np?.artist)
                        .putString(MediaMetadata.METADATA_KEY_ALBUM, np?.album)
                        .putLong(MediaMetadata.METADATA_KEY_DURATION, np?.durationMs ?: 0)
                        .build(),
                )
            }
        }
        // The session extrapolates the position from state + speed, so it only needs telling about
        // play/pause, a new song or a seek, not every tick (each update wakes LightOS and Bluetooth).
        scope.launch {
            combine(AppleMusicPlayer.isPlaying, AppleMusicPlayer.nowPlaying) { playing, np -> playing to np }
                .distinctUntilChanged()
                .collect { (playing, _) ->
                    tell(playing, AppleMusicPlayer.positionMs.value)
                    if (playing) {
                        idleStop?.cancel(); idleStop = null
                    } else if (idleStop == null) {
                        idleStop = scope.launch { delay(IDLE_STOP_MS); stopSelf() }
                    }
                }
        }
        scope.launch {
            AppleMusicPlayer.positionMs.collect { pos ->
                val expected = toldPosition + if (toldPlaying) SystemClock.elapsedRealtime() - toldAt else 0
                if (abs(pos - expected) > SEEK_SLACK_MS) tell(toldPlaying, pos)
            }
        }
    }

    /**
     * The session's volume, reported as the music volume. Android calls [onAdjustVolume] for each key
     * down (and its repeats while held) with +1 / -1, and 0 when it's let go.
     */
    private val volumeKeys by lazy {
        val (level, max) = AppleMusicPlayer.musicVolume()
        object : VolumeProvider(VOLUME_CONTROL_RELATIVE, max, level) {
            override fun onAdjustVolume(direction: Int) {
                when {
                    direction > 0 -> AppleMusicPlayer.volumeKeyDown(up = true)
                    direction < 0 -> AppleMusicPlayer.volumeKeyDown(up = false)
                    else -> AppleMusicPlayer.volumeKeyUp()
                }
                currentVolume = AppleMusicPlayer.musicVolume().first
            }
        }
    }

    private fun tell(playing: Boolean, position: Long) {
        toldPlaying = playing
        toldPosition = position
        toldAt = SystemClock.elapsedRealtime()
        session.setPlaybackState(
            PlaybackState.Builder()
                .setState(if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED, position, if (playing) 1f else 0f, toldAt)
                .setActions(
                    PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
                        PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                        PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_STOP,
                )
                .build(),
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(NOTIFICATION_ID, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
        } catch (e: Exception) {
            // Started from somewhere Android doesn't allow a foreground service: give up quietly.
            Log.w("AppleMusicPlayer", "not allowed to run in the foreground", e)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    // LightOS shows no notification shade; Android still requires one for a foreground service.
    private fun notification(): Notification = Notification.Builder(this, CHANNEL)
        .setSmallIcon(android.R.drawable.ic_media_play)
        .setContentTitle("Jukebox")
        .setStyle(Notification.MediaStyle().setMediaSession(session.sessionToken))
        .setOngoing(true)
        .build()

    override fun onDestroy() {
        running = false
        runCatching { unregisterReceiver(noisy) }
        scope.cancel()
        session.isActive = false
        session.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        /** Whether the service is up; starting it again from the background isn't always allowed. */
        @Volatile
        internal var running = false

        private const val CHANNEL = "playback"
        private const val NOTIFICATION_ID = 1
        private const val IDLE_STOP_MS = 15 * 60 * 1000L
        private const val SEEK_SLACK_MS = 2_500L
    }
}

/** Gives [AppleMusicPlayer] the application context at process start, before any screen. */
class MusicKitInit : ContentProvider() {
    override fun onCreate(): Boolean {
        AppleMusicPlayer.attach(requireNotNull(context))
        return true
    }
    override fun query(uri: Uri, p: Array<out String>?, s: String?, a: Array<out String>?, o: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, s: String?, a: Array<out String>?): Int = 0
    override fun update(uri: Uri, v: ContentValues?, s: String?, a: Array<out String>?): Int = 0
}
