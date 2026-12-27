package com.example.avsync

import android.app.Application
import android.content.Context
import android.os.Build
import java.io.File

/** Saves the last crash so the app can show it on the next launch. */
object CrashLog {
    private fun file(context: Context) = File(context.filesDir, "last_crash.txt")

    fun save(context: Context, t: Throwable, where: String) {
        try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            @Suppress("DEPRECATION")
            val text = buildString {
                appendLine("AV Sync ${info.versionName} — $where")
                appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                appendLine("ABIs: ${Build.SUPPORTED_ABIS.joinToString()}")
                appendLine()
                append(t.stackTraceToString())
            }
            file(context).writeText(text)
        } catch (_: Throwable) {}
    }

    fun read(context: Context): String? = try {
        file(context).takeIf { it.exists() }?.readText()
    } catch (_: Throwable) { null }

    fun clear(context: Context) { file(context).delete() }
}

class AVSyncApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e ->
            CrashLog.save(this, e, "crash on thread ${thread.name}")
            previous?.uncaughtException(thread, e)
        }
    }
}
