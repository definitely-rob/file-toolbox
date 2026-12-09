package local.filetoolbox.ui

import android.net.Uri
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.JobStatus
import local.filetoolbox.core.ToolJob
import local.filetoolbox.core.folderLabel

private const val MAX_LISTED = 20
private val pagePadding = PaddingValues(16.dp)
private val itemSpacing = Arrangement.spacedBy(12.dp)

@Composable
fun HomePage(onOpen: (Tool) -> Unit) {
    LazyColumn(Modifier.fillMaxSize(), contentPadding = pagePadding, verticalArrangement = itemSpacing) {
        items(Tool.entries) { tool -> LinkCard(tool.title, tool.summary) { onOpen(tool) } }
    }
}

@Composable
fun ToolPage(tool: Tool, group: String?, onOpenGroup: (String) -> Unit, onOpen: (ToolAction) -> Unit) {
    val actions = toolActions.filter { it.tool == tool }
    val submenus = if (group == null) actions.mapNotNull { it.group }.distinct() else emptyList()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = pagePadding, verticalArrangement = itemSpacing) {
        items(actions.filter { it.group == group }) { action ->
            LinkCard(action.title, action.summary) { onOpen(action) }
        }
        items(submenus) { name ->
            LinkCard(name, actions.filter { it.group == name }.joinToString { it.title }) { onOpenGroup(name) }
        }
    }
}

@Composable
private fun LinkCard(title: String, summary: String, onClick: () -> Unit) {
    Card(onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                text = summary,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
fun ActionPage(action: ToolAction, files: List<InputFile>, onChoose: () -> Unit, run: (JobSpec) -> Unit) {
    Column(Modifier.fillMaxSize()) {
        if (action.types.isNotEmpty()) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = describeFiles(files),
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
                if (files.isEmpty()) {
                    Button(onClick = onChoose) { Text(if (action.multiple) "Choose files" else "Choose a file") }
                } else {
                    TextButton(onClick = onChoose) { Text("Change") }
                }
            }
        }
        if (files.isNotEmpty() || action.types.isEmpty()) {
            Box(Modifier.fillMaxWidth().weight(1f)) { action.Content(files, run) }
        }
    }
}

@Composable
private fun describeFiles(files: List<InputFile>): String {
    val size = Formatter.formatShortFileSize(LocalContext.current, files.sumOf { it.size ?: 0L })
    return when (files.size) {
        0 -> "Nothing chosen"
        1 -> files[0].name
        else -> "${files.size} files, $size"
    }
}

@Composable
fun JobPage(
    job: ToolJob,
    savedTo: String,
    onCancel: () -> Unit,
    onUndo: (JobSpec) -> Unit,
    onReturn: (() -> Unit)?,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.safeDrawingPadding().verticalScroll(rememberScrollState()).padding(pagePadding),
            verticalArrangement = itemSpacing,
        ) {
            Text(job.title, style = MaterialTheme.typography.headlineSmall)
            if (job.isRunning) {
                Text(if (job.totalSteps > 1) "${job.stepIndex + 1} of ${job.totalSteps}: ${job.stepLabel}" else "Working…")
                LinearProgressIndicator(progress = { job.progress }, modifier = Modifier.fillMaxWidth())
                OutlinedButton(onClick = onCancel) { Text("Cancel") }
            } else {
                Text(statusText(job), style = MaterialTheme.typography.titleMedium)
                if (job.outputs.isNotEmpty()) {
                    Text("Saved to $savedTo")
                    Column {
                        job.outputs.take(MAX_LISTED).forEach { output ->
                            val size = output.size?.let { ", " + Formatter.formatShortFileSize(context, it) }.orEmpty()
                            Text(output.name + size)
                        }
                        if (job.outputs.size > MAX_LISTED) Text("And ${job.outputs.size - MAX_LISTED} more")
                    }
                }
                job.errors.take(MAX_LISTED).forEach { Text(it, color = MaterialTheme.colorScheme.error) }
                if (job.errors.size > MAX_LISTED) {
                    Text("And ${job.errors.size - MAX_LISTED} more", color = MaterialTheme.colorScheme.error)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = onDone) { Text("Done") }
                    if (onReturn != null) OutlinedButton(onClick = onReturn) { Text("Back to options") }
                    job.undo?.let { undo -> OutlinedButton(onClick = { onUndo(undo) }) { Text("Undo") } }
                }
            }
        }
    }
}

private fun statusText(job: ToolJob): String = when (job.status) {
    JobStatus.RUNNING -> ""
    JobStatus.DONE -> if (job.errors.isEmpty()) "Done" else "Done, with ${job.errors.size} problems"
    JobStatus.FAILED -> "Didn't work"
    JobStatus.CANCELLED -> "Cancelled"
}

@Composable
fun SettingsPage(outputFolder: Uri?, onChoose: () -> Unit, onReset: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(pagePadding), verticalArrangement = itemSpacing) {
        Text("Save results to", style = MaterialTheme.typography.titleMedium)
        Text(folderLabel(outputFolder))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onChoose) { Text("Choose folder") }
            if (outputFolder != null) {
                TextButton(onClick = onReset) { Text("Use Downloads") }
            }
        }
    }
}
