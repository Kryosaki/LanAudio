package com.lanaudio.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import com.lanaudio.BuildConfig
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Updates from the latest GitHub release of [BuildConfig.UPDATE_REPO].
 *
 * Only accepts an .apk attached to that repo's release, over HTTPS. Android won't install it
 * unless it's signed with the same key anyway. The first update needs the user to allow
 * "install unknown apps"; on Android 12+ later ones can go through without a prompt.
 */
object Updater {

    sealed interface State {
        data object Idle : State
        data object Checking : State
        data object UpToDate : State
        data class Available(val version: String, val apkUrl: String, val sizeBytes: Long) : State
        data class Downloading(val version: String, val percent: Int) : State
        data object Installing : State
        data class Failed(val message: String) : State
    }

    private const val TAG = "LanAudioUpdater"
    private const val PREFS = "updater"
    private const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state

    val configured get() = BuildConfig.UPDATE_REPO.matches(Regex("[\\w.-]+/[\\w.-]+")) &&
        !BuildConfig.UPDATE_REPO.startsWith("OWNER/")

    val currentVersion: String get() = BuildConfig.VERSION_NAME

    /**
     * Release notes for the version now running, if it was just updated (not freshly installed)
     * and they haven't been shown yet. Returns null otherwise. Only says yes once per version.
     */
    suspend fun whatsNew(context: Context): String? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val seen = prefs.getInt("seenVersionCode", 0)
        if (seen == BuildConfig.VERSION_CODE) return null
        prefs.edit().putInt("seenVersionCode", BuildConfig.VERSION_CODE).apply()
        if (!configured) return null
        // Versions before this feature didn't record anything, so fall back to the install times.
        val updated = if (seen != 0) seen < BuildConfig.VERSION_CODE else runCatching {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            info.lastUpdateTime > info.firstInstallTime
        }.getOrDefault(false)
        if (!updated) return null
        return withContext(Dispatchers.IO) {
            runCatching {
                val url = URL("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/tags/v$currentVersion")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "LanAudio-Updater")
                    connectTimeout = 10_000
                    readTimeout = 10_000
                }
                try {
                    if (conn.responseCode != 200) return@runCatching null
                    plainNotes(JSONObject(conn.inputStream.bufferedReader().readText()).optString("body"))
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
        }
    }

    /** GitHub release notes are Markdown; keep it readable as plain text. */
    private fun plainNotes(md: String): String? {
        val lines = md.replace("\r", "").lines().map { line ->
            line.trim()
                .replace(Regex("^#+\\s*"), "")
                .replace(Regex("^[-*]\\s+"), "• ")
                .replace("**", "")
                .replace("`", "")
        }
        return lines.joinToString("\n").trim().ifEmpty { null }
    }

    /** At most every 6 hours unless [force]. */
    suspend fun check(context: Context, force: Boolean = false): State {
        if (!configured) return State.Failed("Updates aren't set up (no GitHub repository configured).")
            .also { if (force) _state.value = it }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val now = System.currentTimeMillis()
        if (!force && now - prefs.getLong("lastCheck", 0) < CHECK_INTERVAL_MS) return _state.value
        val busy = _state.value
        if (busy is State.Downloading || busy is State.Installing || busy is State.Checking) return busy

        _state.value = State.Checking
        val result = withContext(Dispatchers.IO) {
            runCatching {
                val conn = (URL("https://api.github.com/repos/${BuildConfig.UPDATE_REPO}/releases/latest")
                    .openConnection() as HttpURLConnection).apply {
                    setRequestProperty("Accept", "application/vnd.github+json")
                    setRequestProperty("User-Agent", "LanAudio-Updater")
                    connectTimeout = 10_000
                    readTimeout = 10_000
                }
                try {
                    if (conn.responseCode == 404) return@runCatching State.UpToDate // no releases
                    if (conn.responseCode != 200) error("GitHub answered ${conn.responseCode}")
                    val json = JSONObject(conn.inputStream.bufferedReader().readText())
                    val tag = json.optString("tag_name").removePrefix("v")
                    val assets = json.optJSONArray("assets")
                    var apkUrl: String? = null
                    var size = 0L
                    for (i in 0 until (assets?.length() ?: 0)) {
                        val a = assets!!.getJSONObject(i)
                        val url = a.optString("browser_download_url")
                        if (a.optString("name").endsWith(".apk") && isTrustedUrl(url)) {
                            apkUrl = url
                            size = a.optLong("size")
                            break
                        }
                    }
                    when {
                        versionCodeOf(tag) <= BuildConfig.VERSION_CODE -> State.UpToDate
                        apkUrl == null -> State.UpToDate // APK still building
                        else -> State.Available(tag, apkUrl, size)
                    }
                } finally {
                    conn.disconnect()
                }
            }.getOrElse {
                Log.w(TAG, "Update check failed", it)
                State.Failed("Couldn't check for updates (${it.message ?: "network error"}).")
            }
        }
        if (result !is State.Failed) prefs.edit().putLong("lastCheck", now).apply()
        _state.value = result
        return result
    }

    suspend fun downloadAndInstall(context: Context) {
        val available = _state.value as? State.Available ?: return
        val app = context.applicationContext
        if (!app.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(app, "Allow LAN Audio to install updates, then try again.", Toast.LENGTH_LONG).show()
            runCatching {
                app.startActivity(
                    Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
            return
        }

        _state.value = State.Downloading(available.version, 0)
        val apk = withContext(Dispatchers.IO) {
            runCatching { download(app, available) }.getOrElse {
                Log.w(TAG, "Download failed", it)
                null
            }
        }
        if (apk == null) {
            _state.value = State.Failed("Download failed. Check the connection and try again.")
            return
        }

        _state.value = State.Installing
        val ok = withContext(Dispatchers.IO) { runCatching { install(app, apk) }.isSuccess }
        if (!ok) _state.value = State.Failed("Android couldn't start the install.")
    }

    private fun download(context: Context, a: State.Available): File {
        val dir = File(context.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val out = File(dir, "LanAudio-${a.version}.apk")
        var url = URL(a.apkUrl)
        // GitHub redirects to its CDN; follow it manually so we can insist on https.
        repeat(5) {
            val conn = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "LanAudio-Updater")
                connectTimeout = 15_000
                readTimeout = 30_000
            }
            try {
                when (conn.responseCode) {
                    in 300..399 -> {
                        val next = URL(url, conn.getHeaderField("Location"))
                        require(next.protocol == "https") { "Insecure redirect" }
                        url = next
                    }
                    200 -> {
                        val total = conn.contentLengthLong.takeIf { it > 0 } ?: a.sizeBytes
                        conn.inputStream.use { input ->
                            out.outputStream().use { output ->
                                val buf = ByteArray(64 * 1024)
                                var done = 0L
                                var lastPct = -1
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    output.write(buf, 0, n)
                                    done += n
                                    val pct = if (total > 0) (done * 100 / total).toInt() else 0
                                    if (pct != lastPct) {
                                        lastPct = pct
                                        _state.value = State.Downloading(a.version, pct)
                                    }
                                }
                            }
                        }
                        return out
                    }
                    else -> error("HTTP ${conn.responseCode}")
                }
            } finally {
                conn.disconnect()
            }
        }
        error("Too many redirects")
    }

    private fun install(context: Context, apk: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            if (Build.VERSION.SDK_INT >= 31) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            session.openWrite("LanAudio.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val callback = PendingIntent.getBroadcast(
                context, sessionId, Intent(context, InstallResultReceiver::class.java), flags
            )
            session.commit(callback.intentSender)
        }
    }

    internal fun onInstallFailed(message: String) {
        _state.value = State.Failed(message)
    }

    private fun isTrustedUrl(url: String) = url.startsWith("https://github.com/${BuildConfig.UPDATE_REPO}/releases/download/")

    /** "2.4.1" -> 20401, must match app/build.gradle.kts */
    fun versionCodeOf(version: String): Int {
        val p = version.split(".").map { it.toIntOrNull() ?: 0 }
        return p.getOrElse(0) { 0 } * 10000 + p.getOrElse(1) { 0 } * 100 + p.getOrElse(2) { 0 }
    }
}

class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let { runCatching { context.startActivity(it) } }
            }
            PackageInstaller.STATUS_SUCCESS -> Unit
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "Install failed"
                Log.w("LanAudioUpdater", "Install failed: $msg")
                Updater.onInstallFailed("Update didn't install: $msg")
            }
        }
    }
}
