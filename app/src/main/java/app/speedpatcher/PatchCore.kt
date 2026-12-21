package app.speedpatcher

import com.android.apksig.ApkSigner
import com.reandroid.apk.ApkModule
import com.reandroid.archive.ByteInputSource
import com.reandroid.arsc.chunk.xml.ResXmlElement
import java.io.File
import java.io.InputStream
import java.security.KeyFactory
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.util.zip.ZipFile

/** Pure-JVM patch logic (no Android classes) so it can be unit-tested on a PC. */
object PatchCore {
    val SHIPPED_ABIS = listOf("arm64-v8a", "armeabi-v7a", "x86_64")
    private const val ID_NAME = 0x01010003
    private const val ID_EXPORTED = 0x01010010
    private const val ID_AUTHORITIES = 0x01010018
    private const val ID_HAS_CODE = 0x0101000c

    class Agent(val dex: ByteArray, val libs: Map<String, ByteArray>)
    class Key(val key: PrivateKey, val chain: List<X509Certificate>)

    fun loadKey(pk8: InputStream, der: InputStream): Key {
        val k = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pk8.readBytes()))
        val c = CertificateFactory.getInstance("X.509").generateCertificate(der) as X509Certificate
        return Key(k, listOf(c))
    }

    /** ABIs that have native libs in any of these apks (base + config splits). */
    fun abisOf(apks: List<File>): Set<String> = apks.flatMap { f ->
        ZipFile(f).use { z -> z.entries().asSequence().map { it.name }.filter { it.startsWith("lib/") && it.endsWith(".so") }.map { it.split('/')[1] }.toList() }
    }.toSet()

    const val AGENT_LIB = "libspeedhack.so"
    private val MARKER = "Lsh/agent/Boot;".toByteArray()

    fun nativeNames(apks: List<File>): List<String> = apks.flatMap { f ->
        ZipFile(f).use { z -> z.entries().asSequence().map { it.name.substringAfterLast('/') }.filter { it.endsWith(".so") }.toList() }
    }

    fun engineOf(libs: List<String>): String? = when {
        libs.any { it == "libunity.so" } -> "Unity"
        libs.any { it.startsWith("libUE4") || it.startsWith("libUnreal") } -> "Unreal"
        libs.any { it.startsWith("libcocos") } -> "Cocos"
        libs.any { it == "libgodot_android.so" } -> "Godot"
        libs.any { it == "libgdx.so" } -> "libGDX"
        libs.isEmpty() -> "Java"
        else -> "Native"
    }

    /** Inject agent dex + native lib + provider into the base apk. Result is unsigned. */
    fun patchBase(src: File, dst: File, pkg: String, abis: Set<String>, agent: Agent, newPkg: String? = null, profile: ByteArray? = null) {
        val m = ApkModule.loadApkFile(src)
        try {
            m.setApkSignatureBlock(null)
            m.listInputSources().map { it.name }
                .filter { it.startsWith("META-INF/") && (it.endsWith(".RSA") || it.endsWith(".DSA") || it.endsWith(".EC") || it.endsWith(".SF") || it.endsWith(".MF")) }
                .forEach { m.removeInputSource(it) }

            // already patched by us? drop the old agent first so this is an in-place update
            m.listInputSources().map { it.name }.filter { it.startsWith("lib/") && it.endsWith("/$AGENT_LIB") }.forEach { m.removeInputSource(it) }
            m.listDexFiles().filter { it.length < 1_000_000 && it.openStream().use { s -> s.readBytes() }.containsSeq(MARKER) }
                .map { it.name }.forEach { m.removeInputSource(it) }

            val targets = (if (abis.isEmpty()) SHIPPED_ABIS else abis.filter { it in SHIPPED_ABIS })
            check(targets.isNotEmpty()) { "Unsupported CPU: ${abis.joinToString()}" }
            for (abi in targets) m.add(ByteInputSource(agent.libs.getValue(abi), "lib/$abi/libspeedhack.so"))

            m.removeInputSource("assets/sh_profile.json")                       // per-game settings for the in-game money finder
            if (profile != null) m.add(ByteInputSource(profile, "assets/sh_profile.json"))

            val n = m.listDexFiles().size
            m.add(ByteInputSource(agent.dex, if (n == 0) "classes.dex" else "classes${n + 1}.dex"))

            val app = m.androidManifest.applicationElement
            app.getOrCreateAndroidAttribute("hasCode", ID_HAS_CODE).setValueAsBoolean(true)
            if (app.elements("provider").none { it.attr("name") == "sh.agent.Boot" }) app.newElement("provider").apply {
                getOrCreateAndroidAttribute("name", ID_NAME).setValueAsString("sh.agent.Boot")
                getOrCreateAndroidAttribute("authorities", ID_AUTHORITIES).setValueAsString("$pkg.shagent")
                getOrCreateAndroidAttribute("exported", ID_EXPORTED).setValueAsBoolean(false)
            }
            if (newPkg != null) rename(m, newPkg)
            m.setExtractNativeLibs(true)   // installer unpacks libs, no page-alignment needed
            m.writeApk(dst)
        } finally { m.close() }
    }

    private fun ByteArray.containsSeq(p: ByteArray): Boolean {
        outer@ for (i in 0..size - p.size) { for (j in p.indices) if (this[i + j] != p[j]) continue@outer; return true }
        return false
    }
    @Suppress("UNCHECKED_CAST")
    private fun ResXmlElement.elements(name: String): List<ResXmlElement> = listElements(name) as List<ResXmlElement>
    private fun ResXmlElement.attr(name: String): String? = getAttributes { it.name == name }.asSequence().firstOrNull()?.valueAsString
    private fun ResXmlElement.setAttr(name: String, v: String) { getAttributes { it.name == name }.asSequence().firstOrNull()?.setValueAsString(v) }

    /** Rename the package so the patched game installs next to the original. */
    private fun rename(m: ApkModule, newPkg: String) {
        val mf = m.androidManifest; val old = mf.packageName
        val root = mf.manifestElement
        check(root.attr("sharedUserId") == null) { "Game uses sharedUserId; separate copy is impossible" }
        @Suppress("UNCHECKED_CAST") val all = (root.recursiveElements() as Iterator<ResXmlElement>).asSequence().toList()
        val classAttrs = listOf("name", "targetActivity", "parentActivityName", "backupAgent", "appComponentFactory", "manageSpaceActivity")
        val comps = setOf("application", "activity", "activity-alias", "service", "receiver", "provider")
        fun swap(v: String) = if (v == old || v.startsWith("$old.")) newPkg + v.removePrefix(old) else v
        for (e in all) {
            val tag = e.name
            if (tag in comps) {                      // relative class names must keep pointing at the old package
                for (a in classAttrs) e.attr(a)?.let { v ->
                    if (v.startsWith(".")) e.setAttr(a, old + v) else if (!v.contains('.')) e.setAttr(a, "$old.$v")
                }
                for (a in listOf("permission", "readPermission", "writePermission", "process", "taskAffinity")) e.attr(a)?.let { e.setAttr(a, swap(it)) }
            }
            when (tag) {
                "provider" -> e.attr("authorities")?.let { au ->
                    e.setAttr("authorities", au.split(';').joinToString(";") { if (it.startsWith(old)) swap(it) else "$it.sh" })
                }
                "permission", "permission-group", "permission-tree" -> e.attr("name")?.let { e.setAttr("name", if (it.startsWith(old)) swap(it) else "$it.sh") }
                "uses-permission", "uses-permission-sdk-23" -> e.attr("name")?.let { if (it.startsWith("$old.")) e.setAttr("name", swap(it)) }
            }
        }
        m.setPackageName(newPkg)
    }

    /** Splits only need their `package` attribute to follow the base. */
    fun renameSplit(src: File, dst: File, newPkg: String) {
        val m = ApkModule.loadApkFile(src)
        try {
            m.setApkSignatureBlock(null)
            m.listInputSources().map { it.name }.filter { it.startsWith("META-INF/") }.forEach { m.removeInputSource(it) }
            m.setPackageName(newPkg); m.writeApk(dst)
        } finally { m.close() }
    }

    fun sign(src: File, dst: File, k: Key, minSdk: Int) {
        val cfg = ApkSigner.SignerConfig.Builder("speedpatcher", k.key, k.chain).build()
        ApkSigner.Builder(listOf(cfg)).setInputApk(src).setOutputApk(dst).setMinSdkVersion(minSdk)
            .setV1SigningEnabled(minSdk < 24).setV2SigningEnabled(true).setV3SigningEnabled(true).build().sign()
    }
}
