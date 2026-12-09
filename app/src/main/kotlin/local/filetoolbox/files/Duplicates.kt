package local.filetoolbox.files

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.FileNotFoundException
import java.io.IOException
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.JobStep
import local.filetoolbox.core.UNKNOWN_TYPE
import local.filetoolbox.core.copyToCancellable
import local.filetoolbox.core.folderOf
import local.filetoolbox.core.readInputFile
import local.filetoolbox.core.realPath
import local.filetoolbox.metadata.formatDate
import local.filetoolbox.ui.FilePreview
import local.filetoolbox.ui.Tool
import local.filetoolbox.ui.ToolAction

private class Candidate(val uri: Uri, val size: Long, val mimeType: String, val modified: Long?)

private class FoundFile(val source: Candidate, val path: String, val hash: String)

private class ScanResult(val groups: List<List<FoundFile>>, val skipped: Int)

private class Scan(val folder: Uri?, val files: List<Uri>)

object Duplicates : ToolAction {
    override val tool = Tool.FILES
    override val title = "Find duplicates"
    override val summary = "Choose which copies to delete"

    override val types = emptyList<String>()

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        val context = LocalContext.current
        var scan by remember { mutableStateOf<Scan?>(null) }
        var result by remember { mutableStateOf<ScanResult?>(null) }
        var selected by remember { mutableStateOf(emptySet<FoundFile>()) }
        var confirming by remember { mutableStateOf(false) }

        val folderPicker = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocumentTree()
        ) { folder -> if (folder != null) scan = Scan(folder, emptyList()) }

        val filesPicker = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenMultipleDocuments()
        ) { uris -> if (uris.isNotEmpty()) scan = Scan(null, uris) }

        LaunchedEffect(scan) {
            val current = scan ?: return@LaunchedEffect
            result = null
            selected = emptySet()
            result = withContext(Dispatchers.IO) { findDuplicates(context, current) }
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { folderPicker.launch(null) }) { Text("Scan a folder") }
                    OutlinedButton(onClick = { filesPicker.launch(arrayOf("*/*")) }) { Text("Choose files") }
                }
            }
            item { Text("Google doesn't think you can be trusted to select downloads as a folder on adrnoid but you can select all the files in it.") }

            val found = result
            if (found == null) {
                if (scan != null) item { Text("Scanning…") }
                return@LazyColumn
            }
            if (found.skipped > 0) {
                item { Text("${found.skipped} files couldn't be checked // skipped.") }
            }
            if (found.groups.isEmpty()) {
                item { Text("No duplicates found.") }
                return@LazyColumn
            }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { selected = found.groups.flatMap { it.drop(1) }.toSet() }) {
                        Text("Select extras")
                    }
                    Button(enabled = selected.isNotEmpty(), onClick = { confirming = true }) {
                        Text("Delete ${selected.size}")
                    }
                }
            }
            found.groups.forEach { group ->
                item {
                    val first = group[0].source
                    Column(Modifier.padding(top = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        HorizontalDivider()
                        FilePreview(first.uri, first.mimeType)
                        Text(
                            "${group.size} copies, ${Formatter.formatShortFileSize(context, first.size)} each",
                            style = MaterialTheme.typography.titleMedium,
                        )
                    }
                }
                items(group) { file ->
                    val isSelected = file in selected
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = isSelected,
                            enabled = isSelected || group.count { it !in selected } > 1,
                            onCheckedChange = { selected = if (it) selected + file else selected - file },
                        )
                        Column {
                            Text(file.path.substringAfterLast('/'))
                            Text(
                                "${folderOf(file.path)}\n${formatDate(file.source.modified)}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        val groups = result?.groups
        if (confirming && groups != null) {
            AlertDialog(
                onDismissRequest = { confirming = false },
                title = { Text(if (selected.size == 1) "Delete 1 file?" else "Delete ${selected.size} files?") },
                text = { Text("This can't be undone. One copy of each file is kept.") },
                confirmButton = {
                    TextButton(
                        onClick = {
                            confirming = false
                            run(deleteJob(groups, selected))
                        }
                    ) { Text("Delete") }
                },
                dismissButton = { TextButton(onClick = { confirming = false }) { Text("Cancel") } },
            )
        }
    }

    private fun deleteJob(groups: List<List<FoundFile>>, selected: Set<FoundFile>) = JobSpec(
        title = if (selected.size == 1) "Delete 1 duplicate" else "Delete ${selected.size} duplicates",
        inputs = emptyList(),
        changesOriginals = true,
        steps = groups.flatMap { group ->
            val kept = group.first { it !in selected }
            group.filter { it in selected }.map { extra ->
                JobStep(extra.path.removePrefix("0/")) {
                    val keptNow = inspect(context, kept.source)
                    val extraNow = inspect(context, extra.source)
                    val stillDuplicates = keptNow != null && extraNow != null &&
                        keptNow.hash == extraNow.hash && keptNow.path != extraNow.path
                    if (!stillDuplicates) throw IOException("Not deleted, file changed. ????")
                    if (!DocumentsContract.deleteDocument(context.contentResolver, extra.source.uri)) {
                        throw IOException("Deletion was blocked or something I didn't account for")
                    }
                }
            }
        },
    )
}

private suspend fun findDuplicates(context: Context, scan: Scan): ScanResult {
    var skipped = 0
    val candidates = if (scan.folder != null) {
        listFolder(context, scan.folder)
    } else {
        val files = scan.files.distinct().mapNotNull { readInputFile(context, it) }
        skipped += scan.files.distinct().size - files.size
        files.map { Candidate(it.uri, it.size ?: 0, it.mimeType, it.modified) }
    }

    val found = mutableListOf<FoundFile>()
    for (sameSize in candidates.filter { it.size > 0 }.groupBy { it.size }.values) {
        if (sameSize.size < 2) continue
        for (candidate in sameSize) {
            val file = inspect(context, candidate)
            if (file == null) skipped++ else found += file
        }
    }
    val groups = found.distinctBy { it.path.lowercase() }
        .groupBy { it.hash }.values
        .filter { it.size > 1 }
        .map { group -> group.sortedWith(compareBy({ it.path.length }, { it.path })) }
        .sortedByDescending { it[0].source.size * (it.size - 1) }
    return ScanResult(groups, skipped)
}

private suspend fun listFolder(context: Context, tree: Uri): List<Candidate> {
    val found = mutableListOf<Candidate>()
    val folders = ArrayDeque(listOf(DocumentsContract.getTreeDocumentId(tree)))
    val columns = arrayOf(
        Document.COLUMN_DOCUMENT_ID,
        Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE,
        Document.COLUMN_LAST_MODIFIED,
    )
    while (folders.isNotEmpty()) {
        currentCoroutineContext().ensureActive()
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, folders.removeFirst())
        runCatching {
            context.contentResolver.query(children, columns, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getString(0)
                    val type = cursor.getString(1) ?: UNKNOWN_TYPE
                    if (type == Document.MIME_TYPE_DIR) {
                        folders.add(id)
                    } else {
                        val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                        found += Candidate(uri, cursor.getLong(2), type, cursor.getLong(3).takeIf { it > 0 })
                    }
                }
            }
        }
    }
    return found
}

private suspend fun inspect(context: Context, candidate: Candidate): FoundFile? = try {
    val descriptor = context.contentResolver.openFileDescriptor(candidate.uri, "r")
        ?: throw FileNotFoundException()
    ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { input ->
        realPath(descriptor.fd)?.let { path ->
            val digest = MessageDigest.getInstance("SHA-256")
            input.copyToCancellable(DigestStream(listOf(digest)))
            FoundFile(candidate, path, digest.digest().toHex())
        }
    }
} catch (e: Exception) {
    currentCoroutineContext().ensureActive()
    null
}
