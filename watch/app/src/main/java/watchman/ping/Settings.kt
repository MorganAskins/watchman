package watchman.ping

import android.content.Context
import android.net.Uri
import android.util.Log
import com.google.android.gms.wearable.DataMap
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Wearable

// Server URLs and token the phone app pushes over the Wearable Data Layer (path matches the phone app).
// Copied to prefs so they hold while the phone is away; unset or blank → the build's defaults.
private const val SETTINGS_PATH = "/watch-settings"

private fun prefs(c: Context) = c.getSharedPreferences("settings", Context.MODE_PRIVATE)

internal fun serverUrl(c: Context) = prefs(c).getString("server_url", null) ?: BuildConfig.SERVER_URL
internal fun homeUrl(c: Context) = prefs(c).getString("home_url", null) ?: BuildConfig.HOME_URL
internal fun watchToken(c: Context) = prefs(c).getString("token", null).orEmpty()

// True the first time only: the notification permission is asked once, after the first answer or after a missed push,
// never cold at launch.
internal fun firstNotificationAsk(c: Context): Boolean {
    if (prefs(c).getBoolean("asked_notifications", false)) return false
    prefs(c).edit().putBoolean("asked_notifications", true).apply()
    return true
}

// A push arrived without the notification permission, so it was dropped: ask on the next open.
internal fun notePushMissed(c: Context) = prefs(c).edit().putBoolean("missed_push", true).apply()
internal fun pushMissed(c: Context) = prefs(c).getBoolean("missed_push", false)

// Fetches the phone's latest settings into prefs, then runs done (on the main thread), whether or not that worked.
// shortcut: read when the app comes forward, not live; a WearableListenerService if changes must apply while open.
internal fun syncSettings(c: Context, done: () -> Unit) {
    val uri = Uri.Builder().scheme("wear").path(SETTINGS_PATH).build()
    Wearable.getDataClient(c).getDataItems(uri).addOnCompleteListener { t ->
        if (t.isSuccessful) {
            val items = t.result
            try {
                items.lastOrNull()?.let { save(c, DataMapItem.fromDataItem(it).dataMap) }
            } finally {
                items.release()
            }
        } else Log.w(TAG, "settings: sync failed: ${t.exception}")
        done()
    }
}

private fun save(c: Context, m: DataMap) {
    // The phone checks these too; a bad URL here would break every request, so recheck.
    fun url(key: String) = m.getString(key)?.trim()?.trimEnd('/')?.takeIf { it.startsWith("http://") || it.startsWith("https://") }
    prefs(c).edit()
        .putString("server_url", url("server_url"))
        .putString("home_url", url("home_url"))
        .putString("token", m.getString("token")?.trim())
        .apply()
    Log.i(TAG, "settings: from phone: ${serverUrl(c)} ${homeUrl(c)}")
}
