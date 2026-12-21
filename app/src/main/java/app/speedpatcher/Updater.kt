package app.speedpatcher

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** Self-update: reads update.json from the repo's main branch, downloads the APK, installs it over this app. */
object Updater {
    private const val BASE = "https://raw.githubusercontent.com/ClemEsBot1/speed-patcher/main/"

    data class Info(val code: Int, val name: String, val apk: String, val sha256: String, val notes: String)

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("updater", Context.MODE_PRIVATE)
    fun token(ctx: Context): String = prefs(ctx).getString("token", "") ?: ""
    fun setToken(ctx: Context, t: String) = prefs(ctx).edit().putString("token", t.trim()).apply()

    private fun open(ctx: Context, pathOrUrl: String): HttpURLConnection {
        val abs = pathOrUrl.startsWith("http")         // release assets are absolute URLs; update.json is a repo path
        val c = URL(if (abs) pathOrUrl else BASE + pathOrUrl).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000; c.readTimeout = 30_000
        if (!abs) token(ctx).takeIf { it.isNotBlank() }?.let { c.setRequestProperty("Authorization", "token $it") }
        if (c.responseCode == 404 || c.responseCode == 401)
            error("Update server not reachable (404/401). If the repo is private, add a read-only GitHub token in settings.")
        if (c.responseCode != 200) error("Update server answered ${c.responseCode}")
        return c
    }

    /** Newer release than the installed one, or null. Throws with a readable message on network/auth problems. */
    fun check(ctx: Context): Info? {
        val j = JSONObject(open(ctx, "update.json").inputStream.bufferedReader().use { it.readText() })
        val info = Info(j.getInt("versionCode"), j.getString("versionName"), j.getString("apk"), j.getString("sha256"), j.optString("notes"))
        val have = ctx.packageManager.getPackageInfo(ctx.packageName, 0).let { if (android.os.Build.VERSION.SDK_INT >= 28) it.longVersionCode.toInt() else @Suppress("DEPRECATION") it.versionCode }
        return info.takeIf { it.code > have }
    }

    fun download(ctx: Context, info: Info, progress: (Float) -> Unit): File {
        val out = File(ctx.cacheDir, "update-${info.code}.apk")
        val md = MessageDigest.getInstance("SHA-256")
        val c = open(ctx, info.apk); val total = c.contentLengthLong.coerceAtLeast(1)
        c.inputStream.use { i -> out.outputStream().use { o ->
            val buf = ByteArray(64 * 1024); var done = 0L
            while (true) { val n = i.read(buf); if (n < 0) break; o.write(buf, 0, n); md.update(buf, 0, n); done += n; progress(done.toFloat() / total) }
        } }
        val got = md.digest().joinToString("") { "%02x".format(it) }
        if (!got.equals(info.sha256, true)) { out.delete(); error("Download corrupted (checksum mismatch). Try again.") }
        return out
    }

    fun install(ctx: Context, apk: File) {
        val pi = ctx.packageManager.packageInstaller
        val id = pi.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(ctx.packageName) })
        pi.openSession(id).use { s ->
            apk.inputStream().use { i -> s.openWrite("update.apk", 0, apk.length()).use { o -> i.copyTo(o); s.fsync(o) } }
            s.commit(PendingIntent.getBroadcast(ctx, id, Intent(ctx, InstallReceiver::class.java).setPackage(ctx.packageName),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT).intentSender)
        }
    }
}
