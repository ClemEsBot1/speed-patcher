package app.speedpatcher

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class Job(
    val files: List<File>? = null,
    val progress: Float = 0f,
    val stepText: String = "",
    val busy: Boolean = false,
    val originalInstalled: Boolean = true,
    val sigMismatch: Boolean = false,        // install failed because the installed copy is signed with another key
    val copy: Boolean = false,
    val installed: Boolean = false,
    val error: String? = null,
)

class Vm(app: Application) : AndroidViewModel(app) {
    val apps = MutableStateFlow<List<AppItem>?>(null)
    val selected = MutableStateFlow<AppItem?>(null)
    val job = MutableStateFlow(Job())

    // ---- self-update ----
    val update = MutableStateFlow<Updater.Info?>(null)
    val updateMsg = MutableStateFlow<String?>(null)     // status / error line
    val updateProgress = MutableStateFlow<Float?>(null) // non-null while downloading

    fun checkUpdate(manual: Boolean) = viewModelScope.launch {
        if (manual) updateMsg.value = "Checking…"
        runCatching { withContext(Dispatchers.IO) { Updater.check(getApplication()) } }
            .onSuccess { update.value = it; if (manual) updateMsg.value = if (it == null) "You're up to date." else null }
            .onFailure { if (manual) updateMsg.value = it.message ?: "Update check failed" }
    }

    fun applyUpdate() {
        val info = update.value ?: return
        updateProgress.value = 0f; updateMsg.value = null
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) { Updater.install(getApplication(), Updater.download(getApplication(), info) { updateProgress.value = it }) }
            }.onFailure { updateMsg.value = it.message ?: "Update failed" }
            updateProgress.value = null
        }
    }

    init {
        reload(); checkUpdate(false)
        viewModelScope.launch {                       // one collector for all install results
            InstallReceiver.status.collect { st ->
                val a = selected.value ?: return@collect
                if (st == "ok") job.value = job.value.copy(installed = true, originalInstalled = false, error = null)
                else if (st != null) {
                    val clash = st.contains("INCOMPATIBLE") || st.contains("signatures do not match")
                    job.value = job.value.copy(error = st, sigMismatch = clash,
                        originalInstalled = Patcher.isInstalled(getApplication(), Patcher.targetPkg(a.pkg, job.value.copy)))
                }
            }
        }
    }

    fun reload() = viewModelScope.launch {
        apps.value = withContext(Dispatchers.IO) { Patcher.loadApps(getApplication()) }
    }

    fun select(a: AppItem?) { selected.value = a; job.value = Job(originalInstalled = true); InstallReceiver.status.value = null }

    fun setCopy(on: Boolean) { job.value = job.value.copy(copy = on) }

    fun refreshInstalled() {
        val a = selected.value ?: return
        job.value = job.value.copy(originalInstalled = Patcher.isInstalled(getApplication(), Patcher.targetPkg(a.pkg, job.value.copy)))
    }

    fun patch() {
        val a = selected.value ?: return
        job.value = job.value.copy(busy = true, error = null, progress = 0f, stepText = "Starting")
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    Patcher.patch(getApplication(), a.pkg, job.value.copy) { t, p -> job.value = job.value.copy(stepText = t, progress = p) }
                }
            }.onSuccess { job.value = job.value.copy(files = it, busy = false) }
             .onFailure { job.value = job.value.copy(busy = false, error = it.message ?: it.toString()) }
        }
    }

    fun install() {
        val a = selected.value ?: return
        val f = job.value.files ?: return
        InstallReceiver.status.value = null
        job.value = job.value.copy(error = null, sigMismatch = false)
        viewModelScope.launch {
            runCatching { withContext(Dispatchers.IO) { Patcher.install(getApplication(), Patcher.targetPkg(a.pkg, job.value.copy), f) } }
                .onFailure { job.value = job.value.copy(error = it.message) }
        }
    }
}
