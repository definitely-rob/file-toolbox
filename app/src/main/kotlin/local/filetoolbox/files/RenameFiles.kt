package local.filetoolbox.files

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.filetoolbox.convert.ChipPicker
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.JobStep
import local.filetoolbox.ui.ANY_TYPE
import local.filetoolbox.ui.Tool
import local.filetoolbox.ui.ToolAction

private const val FORBIDDEN = "\\/:*?\"<>|"
private const val MAX_NAME_BYTES = 250
private val placeholders = Regex("""\{name\}|\{n\}""")
private val digits = Regex("""\d+""")

private enum class RenameMode(val label: String) {
    PATTERN("Pattern"),
    REPLACE("Find and replace"),
}

private enum class SortBy(val label: String) {
    NAME("By name"),
    DATE("By date"),
    SIZE("By size"),
}

private class Rename(val uri: Uri, val from: String, val to: String)

private class NamePlan(val file: InputFile, val newName: String, val problem: String?)

object RenameFiles : ToolAction {
    override val tool = Tool.FILES
    override val title = "Rename files"
    override val summary = "Number files by pattern or string replace"
    override val types = ANY_TYPE

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        val context = LocalContext.current
        var mode by remember { mutableStateOf(RenameMode.PATTERN) }
        var sortBy by remember { mutableStateOf(SortBy.NAME) }
        var pattern by remember { mutableStateOf("{name} {n}") }
        var find by remember { mutableStateOf("") }
        var replacement by remember { mutableStateOf("") }

        val locked by produceState<Set<Uri>?>(null, files) {
            value = withContext(Dispatchers.IO) {
                files.map { it.uri }.filterNot { canRename(context, it) }.toSet()
            }
        }
        val lockedFiles = locked
        if (lockedFiles == null) {
            Text("Checking files…", Modifier.padding(16.dp))
            return
        }

        val rows = remember(files, lockedFiles, mode, sortBy, pattern, find, replacement) {
            val makeName: (InputFile, String) -> String = { file, number ->
                when (mode) {
                    RenameMode.PATTERN -> placeholders.replace(pattern) {
                        if (it.value == "{n}") number else file.baseName
                    }
                    RenameMode.REPLACE ->
                        if (find.isEmpty()) file.baseName else file.baseName.replace(find, replacement)
                }
            }
            planNames(files.sortedWith(orderFor(sortBy)), lockedFiles, makeName)
        }
        val problems = rows.count { it.problem != null }
        val changes = rows.filter { it.problem == null && it.newName != it.file.name }
            .map { Rename(it.file.uri, it.file.name, it.newName) }

        Column(Modifier.fillMaxSize().imePadding()) {
            Column(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                ChipPicker("", RenameMode.entries, mode, { it.label }) { mode = it }
                if (mode == RenameMode.PATTERN) {
                    NameField("{name} = current name, {n} = number", pattern, Modifier.fillMaxWidth()) { pattern = it }
                    ChipPicker("", SortBy.entries, sortBy, { "Number " + it.label.lowercase() }) { sortBy = it }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        NameField("Find", find, Modifier.weight(1f)) { find = it }
                        NameField("Replace with", replacement, Modifier.weight(1f)) { replacement = it }
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    val problemText = if (problems == 0) "" else ", $problems can't"
                    Text("${files.size} files, ${changes.size} will change$problemText", Modifier.weight(1f))
                    Button(enabled = changes.isNotEmpty(), onClick = { run(renameJob(changes)) }) { Text("Rename") }
                }
            }
            HorizontalDivider()
            LazyColumn(Modifier.fillMaxWidth().weight(1f)) {
                items(rows.sortedBy { it.problem == null }) { NameRow(it) }
            }
        }
    }
}

@Composable
private fun NameRow(row: NamePlan) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        val unchanged = row.newName == row.file.name
        Text(
            text = if (unchanged) "${row.file.name} (no change)" else "${row.file.name} → ${row.newName}",
            style = MaterialTheme.typography.bodySmall,
        )
        if (row.problem != null) {
            Text(row.problem, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun NameField(label: String, value: String, modifier: Modifier, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        modifier = modifier,
    )
}

private fun orderFor(sortBy: SortBy): Comparator<InputFile> {
    val byName = compareBy<InputFile> { file ->
        digits.replace(file.name.lowercase()) { it.value.padStart(20, '0') }
    }
    return when (sortBy) {
        SortBy.NAME -> byName
        SortBy.DATE -> compareBy<InputFile> { it.modified ?: 0L }.then(byName)
        SortBy.SIZE -> compareBy<InputFile> { it.size ?: 0L }.then(byName)
    }
}

private fun planNames(
    sorted: List<InputFile>,
    locked: Set<Uri>,
    makeName: (file: InputFile, number: String) -> String,
): List<NamePlan> {
    val usable = sorted.filter { it.uri !in locked }
    val width = "${usable.size}".length
    val names = usable.mapIndexed { index, file ->
        val number = "${index + 1}".padStart(width, '0')
        file.uri to makeName(file, number).trim() + file.name.substring(file.baseName.length)
    }.toMap()
    val uses = names.values.groupingBy { it.lowercase() }.eachCount()

    return sorted.map { file ->
        val name = names[file.uri]
        val problem = when {
            name == null -> "Android doesn't allow renaming it from where it was picked. Browse to its folder instead."
            name == file.name -> null
            name.substringBeforeLast('.', name).isBlank() -> "The new name would be empty"
            name.any { it in FORBIDDEN || it.isISOControl() } -> "Names can't include $FORBIDDEN"
            name.toByteArray().size > MAX_NAME_BYTES -> "The new name would be too long"
            (uses[name.lowercase()] ?: 0) > 1 -> "Another file would get the same name"
            else -> null
        }
        NamePlan(file, name ?: file.name, problem)
    }
}

private fun renameJob(changes: List<Rename>): JobSpec {
    val reversed = mutableListOf<Rename>()
    return JobSpec(
        title = "Rename files",
        inputs = changes.map { it.uri },
        changesOriginals = true,
        steps = safeOrder(changes).map { change ->
            JobStep(change.from) {
                val (uri, name) = rename(context, change)
                reversed.add(0, Rename(uri, name, change.from))
                checkName(change, name)
            }
        },
        undo = { if (reversed.isEmpty()) null else undoJob(reversed.toList()) },
    )
}

private fun undoJob(changes: List<Rename>) = JobSpec(
    title = "Undo rename",
    inputs = changes.map { it.uri },
    changesOriginals = true,
    steps = changes.map { change ->
        JobStep(change.from) { checkName(change, rename(context, change).second) }
    },
)

private fun safeOrder(changes: List<Rename>): List<Rename> {
    val waiting = changes.toMutableList()
    val ordered = mutableListOf<Rename>()
    while (waiting.isNotEmpty()) {
        val taken = waiting.map { it.from.lowercase() }.toSet()
        val free = waiting.filter { it.to.lowercase() !in taken }
        val next = free.ifEmpty { listOf(waiting.first()) }
        ordered += next
        waiting.removeAll(next.toSet())
    }
    return ordered
}

private fun canRename(context: Context, uri: Uri): Boolean = runCatching {
    val column = arrayOf(DocumentsContract.Document.COLUMN_FLAGS)
    val flags = context.contentResolver.query(uri, column, null, null, null)?.use {
        if (it.moveToFirst()) it.getInt(0) else 0
    } ?: 0
    (flags and DocumentsContract.Document.FLAG_SUPPORTS_RENAME) != 0
}.getOrDefault(false)

private fun rename(context: Context, change: Rename): Pair<Uri, String> {
    val resolver = context.contentResolver
    val uri = DocumentsContract.renameDocument(resolver, change.uri, change.to) ?: change.uri
    val name = runCatching {
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()
    return uri to (name ?: change.to)
}

private fun checkName(change: Rename, name: String) {
    if (name != change.to) throw IOException("\"${change.to}\" was taken, so it was renamed to \"$name\"")
}
