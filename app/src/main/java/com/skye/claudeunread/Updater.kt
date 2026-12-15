package com.skye.claudeunread

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import androidx.glance.appwidget.updateAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Self-updater: reads the public "latest" GitHub release, and if its build number is newer than this
 * install, downloads ClaudeUnread.apk and installs it through PackageInstaller.
 *
 * The first update needs your confirmation; after that this app is the installer of record and Android
 * (12+) lets it update itself without a prompt.
 */
object Updater {
    private const val RELEASE_API =
        "https://api.github.com/repos/uberjewber/claude-unread-widget/releases/tags/latest"
    private const val MIN_INTERVAL_MS = 60_000L

    val status = MutableStateFlow("Not checked yet")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var lastCheck = 0L
    @Volatile private var busy = false

    fun currentBuild(ctx: Context): Long =
        PackageInfoCompat.getLongVersionCode(ctx.packageManager.getPackageInfo(ctx.packageName, 0))

    /** Call from the foreground (app open), so the system install prompt is allowed to appear. */
    fun checkAndInstall(ctx: Context, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (busy || (!force && now - lastCheck < MIN_INTERVAL_MS)) return
        lastCheck = now
        busy = true
        val app = ctx.applicationContext
        scope.launch {
            try {
                run(app)
            } catch (e: Exception) {
                status.value = "Update check failed: ${e.message ?: e.javaClass.simpleName}"
            } finally {
                busy = false
            }
        }
    }

    private fun run(ctx: Context) {
        val mine = currentBuild(ctx)
        status.value = "Checking… (installed #$mine)"
        val conn = (URL(RELEASE_API).openConnection() as HttpURLConnection).apply {
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "ClaudeUnread")
            connectTimeout = 15_000; readTimeout = 15_000
        }
        val code = conn.responseCode
        if (code != 200) {
            status.value = "Update check failed: HTTP $code" +
                if (code == 404) " (is the repo public?)" else ""
            return
        }
        val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        val latest = Regex("#(\\d+)").find(json.optString("name"))?.groupValues?.get(1)?.toLongOrNull()
        if (latest == null) { status.value = "Couldn't read the latest build number"; return }
        if (latest <= mine) { status.value = "Up to date (#$mine)"; return }

        val assets = json.getJSONArray("assets")
        val url = (0 until assets.length()).map { assets.getJSONObject(it) }
            .firstOrNull { it.optString("name").endsWith(".apk") }
            ?.optString("browser_download_url")
        if (url.isNullOrBlank()) { status.value = "Build #$latest has no APK"; return }

        status.value = "Downloading #$latest…"
        val apk = File(ctx.cacheDir, "update.apk")
        (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "ClaudeUnread")
            connectTimeout = 15_000; readTimeout = 60_000
        }.inputStream.use { input -> apk.outputStream().use { input.copyTo(it) } }

        status.value = "Installing #$latest…"
        install(ctx, apk)
    }

    private fun install(ctx: Context, apk: File) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(ctx.packageName)
            if (Build.VERSION.SDK_INT >= 31) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val id = installer.createSession(params)
        installer.openSession(id).use { session ->
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                apk.inputStream().use { it.copyTo(out) }
                session.fsync(out)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val pi = PendingIntent.getBroadcast(
                ctx, id, Intent(ctx, InstallResultReceiver::class.java), flags
            )
            session.commit(pi.intentSender)
        }
    }
}

/** Receives PackageInstaller results; shows the system confirm screen when Android requires it. */
class InstallResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                Updater.status.value = "Waiting for you to confirm the update…"
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                confirm?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)?.let { runCatching { context.startActivity(it) } }
            }
            PackageInstaller.STATUS_SUCCESS -> Updater.status.value = "Updated"
            else -> Updater.status.value =
                "Install failed: " + (intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "unknown")
        }
    }
}

/** After any update: reconnect the notification listener and redraw the widget. */
class PackageReplacedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        ClaudeNotificationListener.forceRebind(context)
        val pending = goAsync()
        CoroutineScope(Dispatchers.Default).launch {
            runCatching { ClaudeUnreadWidget().updateAll(context.applicationContext) }
            pending.finish()
        }
    }
}
