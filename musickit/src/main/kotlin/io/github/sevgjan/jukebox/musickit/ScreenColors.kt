package io.github.sevgjan.jukebox.musickit

import android.Manifest
import android.content.pm.PackageManager
import android.provider.Settings

/**
 * Shows one picture in colour on a phone that's otherwise grayscale: lifts Android's grayscale display
 * filter (the accessibility "daltonizer" set to monochromacy) while the viewer asks for it, and always puts
 * it back. Needs WRITE_SECURE_SETTINGS, granted over adb.
 */
object ScreenColors {
    private const val ENABLED = "accessibility_display_daltonizer_enabled"
    private const val MODE = "accessibility_display_daltonizer"
    private const val MONOCHROMACY = 0

    /** True while we've lifted the filter and owe a restore. Persisted, in case the process dies meanwhile. */
    private val prefs get() = AppleMusicPlayer.appContext.getSharedPreferences("jukebox_colors", android.content.Context.MODE_PRIVATE)
    private var lifted: Boolean
        get() = prefs.getBoolean("lifted", false)
        set(value) { prefs.edit().putBoolean("lifted", value).commit() }

    /** At start: if a previous run lifted the filter and never put it back, put it back now. */
    internal fun restoreIfStale() = restore()

    /** Settings › Colors: the whole of Jukebox in colour while it's on screen (off by default). */
    val always = kotlinx.coroutines.flow.MutableStateFlow(false)
    @Volatile private var foreground = false
    /** Jukebox is on screen (with a short grace while moving between its own activities). */
    val inFront: Boolean get() = foreground
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    private val leave = Runnable { foreground = false; settle() }

    internal fun attach(app: android.app.Application) {
        always.value = prefs.getBoolean("always", false)
        app.registerActivityLifecycleCallbacks(object : android.app.Application.ActivityLifecycleCallbacks {
            override fun onActivityResumed(a: android.app.Activity) { main.removeCallbacks(leave); foreground = true; settle() }
            // A short grace, so moving between our own activities doesn't flash grayscale.
            override fun onActivityPaused(a: android.app.Activity) { main.removeCallbacks(leave); main.postDelayed(leave, 400) }
            override fun onActivityCreated(a: android.app.Activity, b: android.os.Bundle?) {}
            override fun onActivityStarted(a: android.app.Activity) {}
            override fun onActivityStopped(a: android.app.Activity) {}
            override fun onActivitySaveInstanceState(a: android.app.Activity, b: android.os.Bundle) {}
            override fun onActivityDestroyed(a: android.app.Activity) {}
        })
    }

    /** Turns the Colors setting on or off. Null when done; otherwise why it can't, for the screen. */
    fun setAlways(on: Boolean): String? {
        if (on) unavailableReason()?.let { return it }
        prefs.edit().putBoolean("always", on).apply()
        always.value = on
        settle()
        return null
    }

    /** Screens that want colour for now whatever the setting says (a video call with COLOR ON). */
    private val holds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** Asks for colour while [on] for [key], or gives it back. */
    fun hold(key: String, on: Boolean) {
        if (on) holds.add(key) else holds.remove(key)
        settle()
    }

    /** Colour if the Colors setting is on (or a screen holds it) and Jukebox is in front, else back to grayscale. */
    fun settle() {
        if ((always.value || holds.isNotEmpty()) && foreground) setColor(true) else restore()
    }

    private fun canWrite() =
        AppleMusicPlayer.appContext.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    /** Whether the screen is grayscale through the filter this can lift. */
    fun grayscale(): Boolean = runCatching {
        val r = AppleMusicPlayer.appContext.contentResolver
        Settings.Secure.getInt(r, ENABLED, 0) == 1 && Settings.Secure.getInt(r, MODE, MONOCHROMACY) == MONOCHROMACY
    }.getOrDefault(false)

    /** Null when colours can be switched; otherwise why not, for the screen. */
    fun unavailableReason(): String? = when {
        !canWrite() -> "Needs permission once, from a computer: adb shell pm grant io.github.sevgjan.jukebox android.permission.WRITE_SECURE_SETTINGS"
        !grayscale() && !lifted -> "The screen isn't grayscale through a setting Jukebox can change."
        else -> null
    }

    /** Colour on (true) or back to grayscale (false). Returns whether it took effect. */
    fun setColor(on: Boolean): Boolean {
        if (!canWrite()) return false
        return runCatching {
            val r = AppleMusicPlayer.appContext.contentResolver
            if (on) {
                if (!grayscale()) return lifted
                Settings.Secure.putInt(r, ENABLED, 0)
                lifted = true
            } else if (lifted) {
                Settings.Secure.putInt(r, MODE, MONOCHROMACY)
                Settings.Secure.putInt(r, ENABLED, 1)
                lifted = false
            }
            true
        }.getOrDefault(false)
    }

    /** Back to how LightOS had it, if we changed anything. */
    fun restore() {
        if (lifted) setColor(false)
    }
}
