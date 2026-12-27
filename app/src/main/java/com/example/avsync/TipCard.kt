package com.example.avsync

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/**
 * When to show the small "leave a tip" card: just after a video is saved, once the app has been
 * used on [DAYS_BEFORE_ASKING] different days. Everything is remembered on the phone only.
 */
class TipPrompt(private val prefs: SharedPreferences) {
    /** Call when a sync or save finishes well. [localDay] is any number that changes once a day. */
    fun countUse(localDay: Long) {
        if (prefs.getLong("tip_last_day", Long.MIN_VALUE) == localDay) return
        prefs.edit().putLong("tip_last_day", localDay).putInt("tip_days", prefs.getInt("tip_days", 0) + 1).apply()
    }

    fun isDue(nowMs: Long): Boolean = !prefs.getBoolean("tip_stop", false) &&
        prefs.getInt("tip_days", 0) >= DAYS_BEFORE_ASKING && nowMs >= prefs.getLong("tip_not_before", 0)

    /** Also used as soon as the card appears, so ignoring it counts as "Maybe later". */
    fun later(nowMs: Long) = prefs.edit().putLong("tip_not_before", nowMs + LATER_MS).apply()
    fun stop() = prefs.edit().putBoolean("tip_stop", true).apply()

    companion object {
        const val DAYS_BEFORE_ASKING = 5
        const val LATER_MS = 60L * 24 * 60 * 60 * 1000
        const val LINK = "https://paypal.me/paulmcevoyguitars"
        fun today(nowMs: Long): Long = (nowMs + java.util.TimeZone.getDefault().getOffset(nowMs)).floorDiv(86_400_000L)
    }
}

/** Opens PayPal's page in the browser. The app never handles money itself. */
fun openTipPage(context: Context, dollars: Int? = null) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(TipPrompt.LINK + (dollars?.let { "/${it}USD" } ?: ""))))
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "No web browser found. The address is ${TipPrompt.LINK}", Toast.LENGTH_LONG).show()
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun TipCard(onLater: () -> Unit, onStop: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var amount by remember { mutableStateOf<Int?>(null) }
    ElevatedCard(modifier.widthIn(max = 320.dp), elevation = CardDefaults.elevatedCardElevation(6.dp)) {
        Column(Modifier.padding(12.dp)) {
            Text(
                "AV Sync is free, and made by one guitar maker. If it's helping your videos, you can leave a tip.",
                style = MaterialTheme.typography.bodyMedium
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(5, 10, 20).forEach { d ->
                    FilterChip(selected = amount == d, onClick = { amount = if (amount == d) null else d }, label = { Text("$$d") })
                }
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Button(onClick = { openTipPage(context, amount); onStop() }) { Text("Leave a tip") }
                TextButton(onClick = onLater) { Text("Maybe later") }
                TextButton(onClick = onStop) { Text("Don't ask again") }
            }
        }
    }
}
