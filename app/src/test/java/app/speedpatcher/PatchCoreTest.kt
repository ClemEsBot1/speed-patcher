package app.speedpatcher

import org.junit.Assume.assumeNotNull
import org.junit.Test
import java.io.File
import java.util.zip.ZipFile

/** Run: TEST_APK=/path/in.apk TEST_OUT=/path/outdir gradle :app:testDebugUnitTest */
class PatchCoreTest {
    @Test fun patchesAndSigns() {
        val inp = System.getenv("TEST_APK"); val out = System.getenv("TEST_OUT")
        assumeNotNull(inp, out)
        val assets = File("src/main/assets")
        val agent = PatchCore.Agent(File(assets, "agent/classes.dex").readBytes(),
            PatchCore.SHIPPED_ABIS.associateWith { File(assets, "agent/$it/libspeedhack.so").readBytes() })
        val key = PatchCore.loadKey(File(assets, "sign.pk8").inputStream(), File(assets, "sign.der").inputStream())
        val src = File(inp); File(out).mkdirs()
        val un = File(out, "unsigned.apk"); val signed = File(out, "signed.apk")
        val prof = File(assets, "profiles/idle_miner_tycoon.json").readBytes()
        PatchCore.patchBase(src, un, "app.speedpatcher", PatchCore.abisOf(listOf(src)), agent, null, prof)
        PatchCore.sign(un, signed, key, 24)
        // 2) re-patch the already-patched apk: must stay a single agent (in-place update)
        val un2 = File(out, "unsigned2.apk"); val signed2 = File(out, "signed2.apk")
        PatchCore.patchBase(signed, un2, "app.speedpatcher", PatchCore.abisOf(listOf(signed)), agent)
        PatchCore.sign(un2, signed2, key, 24)
        ZipFile(signed2).use { z ->
            val names = z.entries().asSequence().map { it.name }.toList()
            check(names.count { it.endsWith("lib/arm64-v8a/libspeedhack.so") } == 1)
            check(names.count { it.matches(Regex("classes\\d*\\.dex")) } == ZipFile(signed).use { z1 -> z1.entries().asSequence().count { it.name.matches(Regex("classes\\d*\\.dex")) } }) { names.filter { it.endsWith(".dex") }.toString() }
        }
        // 3) separate copy under a new package name
        val un3 = File(out, "unsigned3.apk"); val copy = File(out, "copy.apk")
        PatchCore.patchBase(src, un3, "app.speedpatcher", PatchCore.abisOf(listOf(src)), agent, "app.speedpatcher.sh")
        PatchCore.sign(un3, copy, key, 24)
        ZipFile(signed).use { z ->
            val names = z.entries().asSequence().map { it.name }.toList()
            check(names.any { it.endsWith("libspeedhack.so") }) { names.toString() }
            check(names.count { it == "assets/sh_profile.json" } == 1) { "profile missing" }
            check(names.count { it.matches(Regex("classes\\d*\\.dex")) } >= 2) { names.toString() }
        }
    }
}
