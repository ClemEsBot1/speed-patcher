package app.speedpatcher

import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.app.PendingIntent
import android.graphics.Bitmap
import androidx.core.graphics.drawable.toBitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import org.json.JSONObject
import java.io.File

/** Bundled per-game settings (json files in assets/profiles), matched by package name. */
class Profile(val name: String, val json: ByteArray)

data class AppItem(
    val pkg: String, val label: String, val icon: ImageBitmap,
    val engine: String, val abis: List<String>, val splits: Int, val sizeMb: Long, val patched: Boolean, val profile: String? = null, val stale: Boolean = false,
)

object Patcher {
    fun apkFiles(ai: ApplicationInfo): List<File> =
        (listOf(ai.sourceDir) + (ai.splitSourceDirs?.toList() ?: emptyList())).map(::File)

    /** A game we patched earlier with a different key (older app version) can't be updated in place. */
    @Suppress("DEPRECATION")
    fun signedByUs(ctx: Context, pkg: String): Boolean = runCatching {
        fun sha(b: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(b).toList()
        val ours = sha(ctx.assets.open("sign.der").readBytes())
        val pm = ctx.packageManager
        val sigs = if (android.os.Build.VERSION.SDK_INT >= 28)
            pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo?.apkContentsSigners
        else pm.getPackageInfo(pkg, PackageManager.GET_SIGNATURES).signatures
        sigs?.any { sha(it.toByteArray()) == ours } ?: true
    }.getOrDefault(true)

    fun isInstalled(ctx: Context, pkg: String) =
        runCatching { ctx.packageManager.getApplicationInfo(pkg, 0); true }.getOrDefault(false)

    fun loadApps(ctx: Context): List<AppItem> {
        val pm = ctx.packageManager
        return pm.getInstalledApplications(0)
            .filter { it.packageName != ctx.packageName && pm.getLaunchIntentForPackage(it.packageName) != null &&
                    (it.flags and ApplicationInfo.FLAG_SYSTEM == 0 || it.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP != 0) }
            .map { ai ->
                val files = apkFiles(ai)
                val libs = runCatching { PatchCore.nativeNames(files) }.getOrDefault(emptyList())
                AppItem(
                    ai.packageName, pm.getApplicationLabel(ai).toString(),
                    ai.loadIcon(pm).toBitmap(96, 96, Bitmap.Config.ARGB_8888).asImageBitmap(),
                    PatchCore.engineOf(libs.filter { it != PatchCore.AGENT_LIB }) ?: "Native",
                    runCatching { PatchCore.abisOf(files).toList() }.getOrDefault(emptyList()),
                    files.size - 1, files.sumOf { it.length() } shr 20, PatchCore.AGENT_LIB in libs, profileFor(ctx, ai.packageName)?.name,
                    stale = PatchCore.AGENT_LIB in libs && !signedByUs(ctx, ai.packageName),
                )
            }.sortedBy { it.label.lowercase() }
    }

    /** copies ("pkg.sh") use the profile of the original package */
    fun profileFor(ctx: Context, pkg: String): Profile? {
        val base = pkg.removeSuffix(".sh")
        for (f in ctx.assets.list("profiles").orEmpty()) {
            val bytes = ctx.assets.open("profiles/$f").readBytes()
            val j = runCatching { JSONObject(String(bytes)) }.getOrNull() ?: continue
            val pk = j.optJSONArray("packages") ?: continue
            if ((0 until pk.length()).any { pk.getString(it) == base || pk.getString(it) == pkg }) return Profile(j.optString("name", f), bytes)
        }
        return null
    }

    private fun agent(ctx: Context): PatchCore.Agent {
        val a = ctx.assets
        return PatchCore.Agent(
            a.open("agent/classes.dex").readBytes(),
            PatchCore.SHIPPED_ABIS.associateWith { a.open("agent/$it/libspeedhack.so").readBytes() },
        )
    }

    /** Patch + sign every apk of [pkg]. Returns the signed files, ready to install. */
    fun targetPkg(pkg: String, copy: Boolean) = if (copy) "$pkg.sh" else pkg

    fun patch(ctx: Context, pkg: String, copy: Boolean, step: (String, Float) -> Unit): List<File> {
        val ai = ctx.packageManager.getApplicationInfo(pkg, 0)
        val src = apkFiles(ai)
        val work = File(ctx.filesDir, "patched/$pkg").apply { deleteRecursively(); mkdirs() }
        val key = PatchCore.loadKey(ctx.assets.open("sign.pk8"), ctx.assets.open("sign.der"))
        val out = mutableListOf<File>()

        step("Injecting speed engine", 0.1f)
        val patched = File(work, "base.unsigned.apk")
        PatchCore.patchBase(src[0], patched, pkg, PatchCore.abisOf(src), agent(ctx), if (copy) targetPkg(pkg, true) else null, profileFor(ctx, pkg)?.json)
        step("Signing base", 0.5f)
        File(work, "base.apk").also { PatchCore.sign(patched, it, key, ai.minSdkVersion); out += it }
        patched.delete()

        src.drop(1).forEachIndexed { i, f ->       // splits must carry the same signature
            step("Signing ${f.name}", 0.5f + 0.5f * (i + 1) / src.size)
            val inp = if (copy) File(work, "split$i.un.apk").also { PatchCore.renameSplit(f, it, targetPkg(pkg, true)) } else f
            File(work, "split$i.apk").also { PatchCore.sign(inp, it, key, ai.minSdkVersion); out += it }
            if (copy) inp.delete()
        }
        step("Ready", 1f)
        return out
    }

    fun uninstallIntent(pkg: String) = Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg"))

    fun install(ctx: Context, pkg: String, files: List<File>) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply { setAppPackageName(pkg) }  // pkg = package being installed
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            files.forEach { f ->
                f.inputStream().use { i -> s.openWrite(f.name, 0, f.length()).use { o -> i.copyTo(o); s.fsync(o) } }
            }
            val pending = PendingIntent.getBroadcast(
                ctx, id, Intent(ctx, InstallReceiver::class.java).setPackage(ctx.packageName),
                PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            s.commit(pending.intentSender)
        }
    }
}
