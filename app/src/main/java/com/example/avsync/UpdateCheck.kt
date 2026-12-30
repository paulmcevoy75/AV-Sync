package com.example.avsync

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * Asks GitHub, at most once a day, whether there's a newer AV Sync. It only ever shows a note with a
 * link; nothing is downloaded or installed. Don't include this in a Google Play (or other store) version.
 */
class UpdateCheck(
    private val prefs: SharedPreferences,
    private val current: String,
    private val fetch: () -> String = ::askGitHub
) {
    var enabled: Boolean
        get() = prefs.getBoolean("update_check", true)
        set(on) = prefs.edit().putBoolean("update_check", on).apply()

    /** The newer version to mention, or null. */
    val available: String?
        get() = prefs.getString("update_latest", null)
            ?.takeIf { enabled && it != prefs.getString("update_dismissed", null) && isNewer(it, current) }

    /** "Not now": stay quiet about this version; the next one is mentioned again. */
    fun dismiss() = prefs.edit().putString("update_dismissed", prefs.getString("update_latest", null)).apply()

    /** Uses the network, so call it in the background. Problems (offline, GitHub errors) are ignored. */
    fun check(nowMs: Long) {
        val last = prefs.getLong("update_checked", 0)
        if (!enabled || nowMs in last until last + DAY_MS) return
        prefs.edit().putLong("update_checked", nowMs).apply()
        val latest = runCatching { androidVersion(fetch()) }.getOrNull() ?: return
        prefs.edit().putString("update_latest", latest).apply()
    }

    companion object {
        const val PAGE = "https://github.com/paulmcevoy75/AV-Sync/releases/latest"
        const val DAY_MS = 86_400_000L
        private const val API = "https://api.github.com/repos/paulmcevoy75/AV-Sync/releases/latest"
        private val APK = Regex("""AVSync-(\d{1,6}(?:\.\d{1,6}){0,3})\.apk""")

        /** From the APK's file name, because one release also holds the computer versions, numbered separately. */
        fun androidVersion(json: String): String? {
            val assets = JSONObject(json).getJSONArray("assets")
            return (0 until assets.length())
                .firstNotNullOfOrNull { APK.matchEntire(assets.getJSONObject(it).getString("name"))?.groupValues?.get(1) }
        }

        /** Compares as numbers, so 2.10 is newer than 2.9. */
        fun isNewer(a: String, b: String): Boolean {
            val x = a.split("."); val y = b.split(".")
            for (i in 0 until maxOf(x.size, y.size)) {
                val d = (x.getOrNull(i)?.toIntOrNull() ?: 0) - (y.getOrNull(i)?.toIntOrNull() ?: 0)
                if (d != 0) return d > 0
            }
            return false
        }

        private fun askGitHub(): String {
            val c = URL(API).openConnection() as HttpURLConnection
            try {
                c.connectTimeout = 10_000
                c.readTimeout = 10_000
                // Replaces Android's default, which names the phone model.
                c.setRequestProperty("User-Agent", "AV-Sync")
                c.setRequestProperty("Accept", "application/vnd.github+json")
                check(c.responseCode == 200)
                return c.inputStream.bufferedReader().use { it.readText() }
            } finally {
                c.disconnect()
            }
        }
    }
}

@Composable
fun UpdateNote(version: String, onDismiss: () -> Unit) {
    val context = LocalContext.current
    OutlinedCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(start = 12.dp, top = 8.dp, end = 12.dp)) {
            Text("Version $version is available", style = MaterialTheme.typography.bodyMedium)
            Row {
                TextButton(onClick = {
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(UpdateCheck.PAGE)))
                    } catch (_: ActivityNotFoundException) {
                        Toast.makeText(context, "No web browser found. The address is ${UpdateCheck.PAGE}", Toast.LENGTH_LONG).show()
                    }
                }) { Text("Open download page") }
                TextButton(onClick = onDismiss) { Text("Not now") }
            }
        }
    }
}
