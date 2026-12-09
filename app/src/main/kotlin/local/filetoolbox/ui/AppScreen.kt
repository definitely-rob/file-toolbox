package local.filetoolbox.ui

import android.app.Activity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import local.filetoolbox.R
import local.filetoolbox.core.folderLabel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppScreen(model: AppViewModel) {
    val context = LocalContext.current
    val job by model.runner.job.collectAsState()
    val outputFolder by model.settings.outputFolder.collectAsState()
    val snackbar = remember { SnackbarHostState() }

    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> if (uri != null) model.chooseFiles(listOf(uri)) }

    val filesPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris -> if (uris.isNotEmpty()) model.chooseFiles(uris) }

    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { folder -> if (folder != null) model.setOutputFolder(folder) }

    val chooseFor: (ToolAction) -> Unit = { action ->
        val types = action.types.toTypedArray()
        if (action.multiple) filesPicker.launch(types) else filePicker.launch(types)
    }

    BackHandler(enabled = model.canGoBack) { model.back() }

    val message = model.message
    LaunchedEffect(message) {
        if (message != null) {
            snackbar.showSnackbar(message)
            model.messageShown()
        }
    }

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text(titleOf(model.screen)) },
                    navigationIcon = {
                        if (model.canGoBack) {
                            IconButton(onClick = { model.back() }) {
                                Icon(painterResource(R.drawable.ic_back), contentDescription = "Back")
                            }
                        }
                    },
                    actions = {
                        if (model.screen == Screen.Home) {
                            TextButton(onClick = { model.open(Screen.Settings) }) { Text("Settings") }
                        }
                    },
                )
            },
            snackbarHost = { SnackbarHost(snackbar) },
        ) { padding ->
            Box(Modifier.fillMaxSize().padding(padding)) {
                when (val screen = model.screen) {
                    Screen.Home -> HomePage { model.open(Screen.ToolPage(it)) }

                    is Screen.ToolPage -> ToolPage(
                        tool = screen.tool,
                        group = screen.group,
                        onOpenGroup = { model.open(Screen.ToolPage(screen.tool, it)) },
                        onOpen = { action ->
                            model.open(Screen.ActionPage(action))
                            if (action.types.isNotEmpty()) chooseFor(action)
                        },
                    )

                    is Screen.ActionPage -> ActionPage(
                        action = screen.action,
                        files = model.files,
                        onChoose = { chooseFor(screen.action) },
                        run = model::run,
                    )

                    Screen.Settings -> SettingsPage(
                        outputFolder = outputFolder,
                        onChoose = { folderPicker.launch(null) },
                        onReset = { model.setOutputFolder(null) },
                    )
                }
            }
        }

        job?.let { current ->
            val canReturn = !current.isRunning && !current.changesOriginals && model.canGoBack
            BackHandler {
                when {
                    current.isRunning -> (context as? Activity)?.moveTaskToBack(true)
                    canReturn -> model.runner.dismiss()
                    else -> model.finish()
                }
            }
            JobPage(
                job = current,
                savedTo = folderLabel(outputFolder),
                onCancel = { model.runner.cancel() },
                onUndo = { model.run(it) },
                onReturn = if (canReturn) ({ model.runner.dismiss() }) else null,
                onDone = { model.finish() },
            )
        }
    }
}

private fun titleOf(screen: Screen): String = when (screen) {
    Screen.Home -> "Local File Toolbox"
    is Screen.ToolPage -> screen.group ?: screen.tool.title
    is Screen.ActionPage -> screen.action.title
    Screen.Settings -> "Settings"
}
