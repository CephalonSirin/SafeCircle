package app.safecircle

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager

/**
 * Discreet mode: the home screen and Recents show "Jotter" with a notepad icon instead of SafeCircle. Two launcher
 * aliases in the manifest, exactly one enabled. Notification headers and Android's own settings still say SafeCircle:
 * Android takes those from the app, not from a launcher entry.
 */
object Discreet {
    private const val PLAIN = "app.safecircle.LauncherDefault"
    private const val JOTTER = "app.safecircle.LauncherJotter"

    fun on(prefs: SharedPreferences) = prefs.getBoolean("discreet", false)

    /** Enables the new entry first so the launcher never has none. The icon can take a few seconds to change. */
    fun apply(context: Context, on: Boolean) {
        val pm = context.packageManager
        val set = { name: String, enable: Boolean ->
            pm.setComponentEnabledSetting(
                ComponentName(context, name),
                if (enable) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP,
            )
        }
        if (on) {
            set(JOTTER, true)
            set(PLAIN, false)
        } else {
            set(PLAIN, true)
            set(JOTTER, false)
        }
    }
}

