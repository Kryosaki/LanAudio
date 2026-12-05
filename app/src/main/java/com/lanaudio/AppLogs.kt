package com.lanaudio

import android.os.Process
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Reads this app's own logcat. No permission needed for our own process. */
object AppLogs {
    private const val MAX_CHARS = 400_000

    fun read(title: String): String {
        val log = runCatching {
            val p = ProcessBuilder("logcat", "-d", "-t", "3000", "--pid=${Process.myPid()}")
                .redirectErrorStream(true)
                .start()
            p.inputStream.bufferedReader().use { it.readText() }.also { p.waitFor() }
        }.getOrElse { "Couldn't read the log: ${it.message}" }
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val body = if (log.length > MAX_CHARS) log.takeLast(MAX_CHARS) else log
        return "===== $title, LAN Audio ${BuildConfig.VERSION_NAME}, $time =====\n$body\n"
    }
}
