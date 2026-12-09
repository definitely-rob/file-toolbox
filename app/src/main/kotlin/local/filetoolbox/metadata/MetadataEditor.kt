package local.filetoolbox.metadata

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.IOException

internal const val MAX_VALUE_LENGTH = 300

internal class MetaField(
    val key: String,
    val label: String,
    val value: String = "",
    val multiline: Boolean = false,
    val hint: String = "",
    val problem: (String) -> String? = { null },
)

internal class MetaGroup(
    val id: String,
    val title: String,
    val fields: List<MetaField>,
    val readOnly: List<Pair<String, String>> = emptyList(),
    val addable: List<MetaField> = emptyList(),
    val custom: ((String) -> MetaField?)? = null,
)

internal typealias MetaEdits = Map<String, Map<String, String>>

internal fun MetaEdits.of(group: String): Map<String, String> = this[group].orEmpty()

internal fun valueLines(value: String): List<String> =
    value.lines().map { it.trim() }.filter { it.isNotEmpty() }

internal fun sameText(first: String, second: String): Boolean = valueLines(first) == valueLines(second)

internal fun requireKept(refused: List<String>) {
    if (refused.isNotEmpty()) {
        throw IOException("This file can't keep the change to: ${refused.joinToString()}. Nothing was saved.")
    }
}

private val wordStart = Regex("(?<=[a-z0-9])(?=[A-Z])|[-_]")

internal fun readableName(name: String): String =
    name.replace(wordStart, " ").lowercase().replaceFirstChar { it.uppercase() }

@Composable
internal fun MetadataEditor(groups: List<MetaGroup>, onSave: (MetaEdits) -> Unit) {
    val values = remember(groups) { mutableStateMapOf<Pair<String, String>, String>() }
    val added = remember(groups) { mutableStateListOf<Pair<String, MetaField>>() }
    var addingTo by remember(groups) { mutableStateOf<MetaGroup?>(null) }

    fun fieldsOf(group: MetaGroup): List<MetaField> =
        group.fields + added.filter { it.first == group.id }.map { it.second }

    val changes = groups.flatMap { group ->
        fieldsOf(group).mapNotNull { field ->
            val value = values[group.id to field.key]?.trim()
            if (value == null || value == field.value.trim()) null else Triple(group.id, field, value)
        }
    }
    val valid = changes.all { (_, field, value) -> problemWith(field, value) == null }
    val save = {
        onSave(changes.groupBy({ it.first }, { it.second.key to it.third }).mapValues { it.value.toMap() })
    }

    Text("Tap a detail to change it")
    SaveButton(changes.size, valid, save)
    groups.forEach { group ->
        if (group.fields.isNotEmpty() || group.addable.isNotEmpty() || group.custom != null) {
            Text(group.title, style = MaterialTheme.typography.titleMedium)
            Column(Modifier.fillMaxWidth()) {
                fieldsOf(group).forEach { field ->
                    val id = group.id to field.key
                    FieldRow(field, values[id]) { value ->
                        if (value == null) values.remove(id) else values[id] = value
                    }
                }
            }
        }
        if (group.addable.isNotEmpty() || group.custom != null) {
            OutlinedButton(onClick = { addingTo = group }) { Text("Add a detail") }
        }
        DetailRows("${group.title} (view only)", group.readOnly)
    }
    SaveButton(changes.size, valid, save)

    addingTo?.let { group ->
        val present = fieldsOf(group)
        AddDialog(
            group = group,
            present = present.map { it.key }.toSet(),
            onAdd = { field ->
                val existing = present.firstOrNull { it.key == field.key }
                if (existing == null) added.add(group.id to field)
                values.putIfAbsent(group.id to field.key, existing?.value.orEmpty())
                addingTo = null
            },
            onClose = { addingTo = null },
        )
    }
}

private fun problemWith(field: MetaField, value: String): String? =
    if (value.isBlank()) null else field.problem(value.trim())

@Composable
private fun SaveButton(changes: Int, valid: Boolean, onClick: () -> Unit) {
    Button(enabled = changes > 0 && valid, onClick = onClick) {
        Text(
            when (changes) {
                0 -> "Save as a new copy"
                1 -> "Save 1 change as a new copy"
                else -> "Save $changes changes as a new copy"
            }
        )
    }
}

@Composable
private fun FieldRow(field: MetaField, value: String?, onChange: (String?) -> Unit) {
    if (value == null) {
        Column(Modifier.fillMaxWidth().clickable { onChange(field.value) }.padding(vertical = 6.dp)) {
            Text(
                text = field.label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(field.value.ifEmpty { "Empty" }.take(MAX_VALUE_LENGTH))
        }
    } else {
        val changed = value.trim() != field.value.trim()
        val problem = if (changed) problemWith(field, value) else null
        OutlinedTextField(
            value = value,
            onValueChange = onChange,
            label = { Text(field.label) },
            isError = problem != null,
            supportingText = {
                Text(problem ?: if (changed && value.isBlank()) "Will be removed" else field.hint)
            },
            singleLine = !field.multiline,
            modifier = Modifier.fillMaxWidth(),
        )
        Row {
            if (value.isNotEmpty()) TextButton(onClick = { onChange("") }) { Text("Remove") }
            TextButton(onClick = { onChange(null) }) { Text(if (changed) "Undo" else "Close") }
        }
    }
}

@Composable
private fun AddDialog(
    group: MetaGroup,
    present: Set<String>,
    onAdd: (MetaField) -> Unit,
    onClose: () -> Unit,
) {
    var name by remember { mutableStateOf("") }
    val typed = name.trim()
    val known = group.addable.filter { it.key !in present && it.label.contains(typed, ignoreCase = true) }
    val custom = if (typed.isEmpty()) null else group.custom?.invoke(typed)

    AlertDialog(
        onDismissRequest = onClose,
        confirmButton = { TextButton(onClick = onClose) { Text("Cancel") } },
        title = { Text("Add to ${group.title}") },
        text = {
            Column {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(if (group.custom == null) "Search" else "Search or type a new name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                LazyColumn(Modifier.fillMaxWidth().heightIn(max = 320.dp)) {
                    if (custom != null) {
                        item {
                            TextButton(onClick = { onAdd(custom) }) { Text("Use \"${custom.label}\"") }
                        }
                    }
                    items(known) { field ->
                        TextButton(onClick = { onAdd(field) }) { Text(field.label) }
                    }
                }
            }
        },
    )
}
