package com.example.avsync

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TipPromptTest {
    private val prefs = InstrumentationRegistry.getInstrumentation().targetContext
        .getSharedPreferences("tip_test", Context.MODE_PRIVATE).apply { edit().clear().commit() }
    private val tip = TipPrompt(prefs)
    private val now = 1_800_000_000_000L

    @Test fun waitsForFiveDifferentDays() {
        repeat(20) { tip.countUse(100) }
        assertFalse("many uses on one day are one day", tip.isDue(now))
        (101L..103L).forEach { tip.countUse(it) }
        assertFalse("four days", tip.isDue(now))
        tip.countUse(110)
        assertTrue("fifth day", tip.isDue(now))
    }

    @Test fun laterWaitsTwoMonthsAndStopIsForGood() {
        (1L..5L).forEach { tip.countUse(it) }
        tip.later(now)
        assertFalse(tip.isDue(now + 59L * 86_400_000))
        assertTrue(tip.isDue(now + 60L * 86_400_000))
        tip.stop()
        assertFalse(tip.isDue(now + 5000L * 86_400_000))
    }

    @Test fun daysChangeAtLocalMidnight() {
        val zone = java.util.TimeZone.getDefault()
        try {
            java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("GMT-05:00"))
            val midnight = 5 * 3_600_000L + 86_400_000L * 20_000
            assertEquals(TipPrompt.today(midnight - 1) + 1, TipPrompt.today(midnight))
        } finally {
            java.util.TimeZone.setDefault(zone)
        }
    }
}
