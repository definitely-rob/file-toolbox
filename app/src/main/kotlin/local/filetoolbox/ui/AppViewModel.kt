package local.filetoolbox.ui

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import local.filetoolbox.ToolboxApp
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.readInputFile

sealed interface Screen {
    data object Home : Screen
    data class ToolPage(val tool: Tool, val group: String? = null) : Screen
    data class ActionPage(val action: ToolAction) : Screen
    data object Settings : Screen
}

class AppViewModel(application: Application) : AndroidViewModel(application) {
    private val app = application as ToolboxApp
    val runner = app.runner
    val settings = app.settings

    var files by mutableStateOf(emptyList<InputFile>())
        private set
    var message by mutableStateOf<String?>(null)
        private set
    private var stack by mutableStateOf(listOf<Screen>(Screen.Home))

    val screen: Screen get() = stack.last()
    val canGoBack: Boolean get() = stack.size > 1

    fun open(screen: Screen) {
        files = emptyList()
        stack = stack + screen
    }

    fun back() {
        if (canGoBack) {
            files = emptyList()
            stack = stack.dropLast(1)
        }
    }

    fun chooseFiles(uris: List<Uri>) {
        val page = screen as? Screen.ActionPage ?: return
        viewModelScope.launch {
            val chosen = uris.distinct()
            val usable = withContext(Dispatchers.IO) {
                chosen.mapNotNull { readInputFile(app, it) }.filter { page.action.accepts(it) }
            }
            if (screen != page) return@launch
            files = usable
            val rejected = chosen.size - usable.size
            if (rejected > 0) {
                message = if (rejected == 1) "1 file can't be used here" else "$rejected files can't be used here"
            }
        }
    }

    fun run(spec: JobSpec) {
        runner.start(spec)
        if (spec.changesOriginals) files = emptyList()
    }

    fun finish() {
        runner.dismiss()
        files = emptyList()
        stack = listOf(Screen.Home)
    }

    fun setOutputFolder(folder: Uri?) {
        try {
            settings.setOutputFolder(folder)
        } catch (e: SecurityException) {
            message = "Android didn't allow access"
        }
    }

    fun messageShown() {
        message = null
    }
}
