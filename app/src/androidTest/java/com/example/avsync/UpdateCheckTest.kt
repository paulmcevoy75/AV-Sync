package com.example.avsync

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class UpdateCheckTest {
    private val prefs = InstrumentationRegistry.getInstrumentation().targetContext
        .getSharedPreferences("update_test", Context.MODE_PRIVATE).apply { edit().clear().commit() }
    private val now = 1_800_000_000_000L
    private var calls = 0
    private var reply: () -> String = { release("AVSync-2.10.apk", "AVSync-Windows-9.9.zip") }
    private fun release(vararg names: String) =
        """{"tag_name":"v9.9","assets":[${names.joinToString { """{"name":"$it"}""" }}]}"""
    private fun app(current: String) = UpdateCheck(prefs, current) { calls++; reply() }

    @Test fun comparesAsNumbers() {
        assertTrue(UpdateCheck.isNewer("2.10", "2.9"))
        assertTrue(UpdateCheck.isNewer("3", "2.9.1"))
        assertFalse(UpdateCheck.isNewer("2.5", "2.5"))
        assertFalse(UpdateCheck.isNewer("2.5.0", "2.5"))
        assertFalse(UpdateCheck.isNewer("2.4", "2.5"))
    }

    @Test fun usesTheApkNotTheTagOrComputerVersions() {
        val u = app("2.9"); u.check(now)
        assertEquals("2.10", u.available)
        assertNull("already updated", app("2.10").available)
        assertNull(UpdateCheck.androidVersion(release("AVSync-Windows-9.9.zip", "AVSync-Mac-9.9.zip")))
    }

    @Test fun asksOnceADayAndNotWhenOff() {
        val u = app("2.9")
        u.check(now); u.check(now + UpdateCheck.DAY_MS - 1)
        assertEquals(1, calls)
        u.check(now + UpdateCheck.DAY_MS)
        assertEquals(2, calls)
        u.enabled = false
        u.check(now + 9 * UpdateCheck.DAY_MS)
        assertEquals(2, calls)
        assertNull(u.available)
    }

    @Test fun staysQuietOnProblems() {
        for (bad in listOf<() -> String>({ throw java.io.IOException("offline") }, { "not json" }, { "{}" }, { release() })) {
            prefs.edit().clear().commit()
            reply = bad
            val u = app("2.9"); u.check(now)
            assertNull(u.available)
        }
    }

    @Test fun notNowIsForThatVersionOnly() {
        val u = app("2.9"); u.check(now); u.dismiss()
        assertNull(u.available)
        reply = { release("AVSync-2.11.apk") }
        u.check(now + 2 * UpdateCheck.DAY_MS)
        assertEquals("2.11", u.available)
    }
}
