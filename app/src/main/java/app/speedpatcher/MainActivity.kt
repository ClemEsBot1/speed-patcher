package app.speedpatcher

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val Bg = Color(0xFF0D0E12)
private val Card = Color(0xFF16181F)
private val Edge = Color(0x22FFFFFF)
private val Accent = Color(0xFFB6FF3B)
private val Dim = Color(0xFF8A8F9C)
private val Warn = Color(0xFFFFB84D)
private val Bad = Color(0xFFFF6B6B)

class MainActivity : ComponentActivity() {
    private val vm: Vm by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Accent, onPrimary = Color(0xFF11120A), background = Bg, surface = Card, onSurface = Color(0xFFF2F4F8))) {
                Surface(Modifier.fillMaxSize(), color = Bg) { Root() }
            }
        }
    }

    override fun onResume() { super.onResume(); vm.refreshInstalled() }

    @Composable
    private fun Root() {
        val sel by vm.selected.collectAsState()
        BackHandler(sel != null) { vm.select(null) }
        AnimatedContent(
            targetState = sel, label = "nav",
            transitionSpec = {
                if (targetState != null) (slideInHorizontally { it / 4 } + fadeIn()) togetherWith (fadeOut())
                else fadeIn() togetherWith (slideOutHorizontally { it / 4 } + fadeOut())
            },
        ) { s -> if (s == null) ListScreen() else DetailScreen(s) }
    }

    // ---------------- list ----------------
    @Composable
    private fun ListScreen() {
        val apps by vm.apps.collectAsState()
        var q by remember { mutableStateOf("") }
        Column(Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = 20.dp)) {
            Spacer(Modifier.height(28.dp))
            var settings by remember { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Cheat Patcher", fontSize = 30.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Text("⚙", fontSize = 22.sp, color = Dim, modifier = Modifier.clip(CircleShape).clickable { settings = true }.padding(10.dp))
            }
            if (settings) SettingsDialog { settings = false }
            UpdateBanner()
            Spacer(Modifier.height(4.dp))
            Text("Pick a game. Get a copy with Speedhack and a memory editor.", color = Dim, fontSize = 14.sp)
            Spacer(Modifier.height(18.dp))
            Search(q) { q = it }
            Spacer(Modifier.height(12.dp))
            val list = apps
            when {
                list == null -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator(color = Accent, strokeWidth = 3.dp) }
                else -> {
                    val shown = list.filter { it.label.contains(q, true) || it.pkg.contains(q, true) }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 24.dp)) {
                        items(shown, key = { it.pkg }) { a -> AppRow(a) }
                        if (shown.isEmpty()) item { Text("No apps match.", color = Dim, modifier = Modifier.padding(24.dp)) }
                    }
                }
            }
        }
    }

    @Composable
    private fun UpdateBanner() {
        val info by vm.update.collectAsState(); val prog by vm.updateProgress.collectAsState()
        val msg by vm.updateMsg.collectAsState()
        info?.let { u ->
            Row(Modifier.padding(top = 12.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Accent.copy(alpha = 0.12f)).border(1.dp, Accent.copy(alpha = 0.5f), RoundedCornerShape(16.dp)).padding(14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Update ${u.name} available", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    if (u.notes.isNotBlank()) Text(u.notes, color = Dim, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    prog?.let { LinearProgressIndicator({ it }, Modifier.padding(top = 8.dp).fillMaxWidth().height(5.dp).clip(CircleShape), color = Accent, trackColor = Color(0x22FFFFFF)) }
                }
                Spacer(Modifier.width(12.dp))
                Button({ vm.applyUpdate() }, enabled = prog == null, shape = RoundedCornerShape(12.dp)) { Text(if (prog == null) "Update" else "…", fontWeight = FontWeight.Bold) }
            }
        }
        msg?.let { Note(it, if (it.startsWith("You're") || it == "Checking…") Dim else Bad) }
    }

    @Composable
    private fun SettingsDialog(close: () -> Unit) {
        var tok by remember { mutableStateOf(Updater.token(this)) }
        val msg by vm.updateMsg.collectAsState()
        AlertDialog(
            onDismissRequest = close, containerColor = Card,
            title = { Text("Updates", fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Text("GitHub token (only if the repo is private). Read-only access to contents is enough.", color = Dim, fontSize = 12.sp)
                    Spacer(Modifier.height(10.dp))
                    BasicTextField(tok, { tok = it }, singleLine = true, cursorBrush = SolidColor(Accent),
                        textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 14.sp),
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0x1FFFFFFF)).padding(12.dp),
                        decorationBox = { inner -> if (tok.isEmpty()) Text("ghp_… (optional)", color = Dim, fontSize = 14.sp); inner() })
                    msg?.let { Text(it, color = Dim, fontSize = 12.sp, modifier = Modifier.padding(top = 10.dp)) }
                }
            },
            confirmButton = { TextButton({ Updater.setToken(this@MainActivity, tok); vm.checkUpdate(true) }) { Text("Save & check", color = Accent) } },
            dismissButton = { TextButton(close) { Text("Close", color = Dim) } },
        )
    }

    @Composable
    private fun Search(v: String, set: (String) -> Unit) {
        BasicTextField(
            v, set, singleLine = true,
            textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 15.sp),
            cursorBrush = SolidColor(Accent),
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card).border(1.dp, Edge, RoundedCornerShape(14.dp)).padding(horizontal = 16.dp, vertical = 14.dp),
            decorationBox = { inner -> if (v.isEmpty()) Text("Search apps", color = Dim, fontSize = 15.sp); inner() },
        )
    }

    @Composable
    private fun AppRow(a: AppItem) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Card).border(1.dp, Edge, RoundedCornerShape(16.dp))
                .clickable { vm.select(a) }.padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Image(a.icon, null, Modifier.size(46.dp).clip(RoundedCornerShape(12.dp)))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(a.label, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(a.pkg, color = Dim, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Spacer(Modifier.width(10.dp))
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Pill(a.engine, if (a.engine == "Java") Warn else Accent)
                if (a.patched) Pill("Patched", Color.White)
            }
        }
    }

    @Composable
    private fun Pill(t: String, c: Color) {
        Text(t, color = c, fontSize = 11.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.clip(CircleShape).background(c.copy(alpha = 0.14f)).padding(horizontal = 10.dp, vertical = 5.dp))
    }

    // ---------------- detail ----------------
    @Composable
    private fun DetailScreen(a: AppItem) {
        val job by vm.job.collectAsState()
        val uninstall = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { vm.refreshInstalled() }
        Column(Modifier.fillMaxSize().statusBarsPadding().padding(horizontal = 20.dp)) {
            Text("← Back", color = Dim, modifier = Modifier.padding(top = 20.dp, bottom = 8.dp).clip(RoundedCornerShape(8.dp)).clickable { vm.select(null) }.padding(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Image(a.icon, null, Modifier.size(64.dp).clip(RoundedCornerShape(16.dp)))
                Spacer(Modifier.width(16.dp))
                Column {
                    Text(a.label, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Pill(a.engine, if (a.engine == "Java") Warn else Accent)
                        Pill("${a.sizeMb} MB", Dim)
                        if (a.abis.isNotEmpty()) Pill(a.abis.first().substringBefore('-'), Dim)
                    }
                }
            }
            a.profile?.let { Note("Custom patch for $it: the in-game MONEY FINDER is set up for this game.", Accent) }
            if (a.engine == "Java") Note("Pure Java game: after install, switch on \"Java time\" in the in-game panel.", Warn)
            Spacer(Modifier.height(20.dp))

            val patched = job.files != null
            val stale = a.patched && a.stale             // patched by an older app version: different signing key
            val update = a.patched && !stale && !job.sigMismatch   // same key: installs straight over
            val copyMode = !update && job.copy
            val needUninstall = job.sigMismatch || (!update && !copyMode)
            val oldCopy = a.patched || job.sigMismatch   // what step 2 removes
            if (!update) ModeSwitch(job.copy, enabled = !job.busy && !patched) { vm.setCopy(it) }
            if (update) Note("Already patched. Updating installs straight over it: no uninstall, data kept.", Accent)
            if (stale && !job.sigMismatch) Note("This game was patched by an older version of the app (different signing key). Re-patching needs a one-time uninstall of the old patched copy. After that, updates install straight over it.", Warn)
            if (job.sigMismatch) Note("The installed copy is signed with a different key, so Android refused the update. Uninstall it, then tap Install again. The new patched copy is already built.", Warn)
            if (copyMode) Note("Installs as a separate app (${a.pkg}.sh). Your original and its data stay untouched. The copy starts fresh: log in again. Games that need OBB files or Google sign-in may not work.", Warn)
            Spacer(Modifier.height(16.dp))

            var n = 1
            Step(n++, if (update) "Update" else "Patch", if (patched) "Speed engine added and signed" else "Adds the speed engine to a copy of the game",
                done = patched, active = !patched, busy = job.busy, progress = job.progress, hint = job.stepText,
                label = if (job.busy) "Working…" else if (update) "Update" else "Patch", onClick = { vm.patch() })
            if (needUninstall) {
                Spacer(Modifier.height(10.dp))
                Step(n++, if (oldCopy) "Remove old patched copy" else "Remove original", if (job.originalInstalled) "Android blocks a different signature. Needed once; later updates install over. Local game data is removed." else "Removed",
                    done = patched && !job.originalInstalled, active = patched && job.originalInstalled, label = "Uninstall",
                    onClick = { uninstall.launch(Patcher.uninstallIntent(Patcher.targetPkg(a.pkg, copyMode))) })
            }
            Spacer(Modifier.height(10.dp))
            val canInstall = patched && (!needUninstall || !job.originalInstalled)
            Step(n, if (update) "Install update" else "Install patched copy", if (job.installed) "Installed" else "Installs the speed-enabled game",
                done = job.installed, active = canInstall && !job.installed, label = "Install", onClick = { vm.install() })
            if (job.installed) {
                Spacer(Modifier.height(14.dp))
                val launchPkg = Patcher.targetPkg(a.pkg, copyMode)
                Button({ packageManager.getLaunchIntentForPackage(launchPkg)?.let { startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } },
                    Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(14.dp)) { Text("Open game", fontWeight = FontWeight.Bold) }
                Note("Tap the ⚡ bubble in the game to set the speed.", Accent)
            }
            job.error?.let { Note(it, Bad) }
            Spacer(Modifier.weight(1f))
            Text("Uninstalling removes local game data. Use games with cloud save or offline play. Online games with anti-cheat can ban you.",
                color = Dim, fontSize = 12.sp, modifier = Modifier.padding(bottom = 20.dp).navigationBarsPadding())
        }
    }

    @Composable
    private fun ModeSwitch(copy: Boolean, enabled: Boolean, set: (Boolean) -> Unit) {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card).border(1.dp, Edge, RoundedCornerShape(14.dp)).padding(4.dp)) {
            listOf(false to "Replace original", true to "Keep original (copy)").forEach { (v, label) ->
                val on = copy == v
                Text(label, Modifier.weight(1f).clip(RoundedCornerShape(11.dp)).background(if (on) Accent else Color.Transparent)
                    .clickable(enabled = enabled) { set(v) }.padding(vertical = 11.dp),
                    color = if (on) Color(0xFF11120A) else if (enabled) Color.White else Dim, fontWeight = FontWeight.Bold, fontSize = 13.sp,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
        }
    }

    @Composable
    private fun Note(t: String, c: Color) {
        Text(t, color = c, fontSize = 13.sp, modifier = Modifier.padding(top = 14.dp).fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(c.copy(alpha = 0.10f)).padding(12.dp))
    }

    @Composable
    private fun Step(n: Int, title: String, sub: String, done: Boolean, active: Boolean, label: String, onClick: () -> Unit,
                     busy: Boolean = false, progress: Float = 0f, hint: String = "") {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Card).border(1.dp, if (active) Accent.copy(alpha = 0.5f) else Edge, RoundedCornerShape(18.dp)).padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(30.dp).clip(CircleShape).background(if (done) Accent else Color(0x22FFFFFF)), Alignment.Center) {
                    Text(if (done) "✓" else "$n", color = if (done) Color(0xFF11120A) else Dim, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(title, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    Text(sub, color = Dim, fontSize = 12.sp)
                }
                if (!done) Button(onClick, enabled = active && !busy, shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Accent, disabledContainerColor = Color(0x22FFFFFF), disabledContentColor = Dim)) { Text(label, fontWeight = FontWeight.Bold) }
            }
            if (busy) {
                Spacer(Modifier.height(14.dp))
                LinearProgressIndicator({ progress }, Modifier.fillMaxWidth().height(6.dp).clip(CircleShape), color = Accent, trackColor = Color(0x22FFFFFF))
                Text(hint, color = Dim, fontSize = 12.sp, modifier = Modifier.padding(top = 6.dp))
            }
        }
    }
}
