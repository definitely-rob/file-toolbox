package local.filetoolbox.convert

import android.content.Context
import android.net.Uri
import android.util.JsonReader
import android.util.JsonToken
import android.util.JsonWriter
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import java.io.FileNotFoundException
import java.io.IOException
import java.io.OutputStream
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.JobStep
import local.filetoolbox.ui.DATA_CONVERSION
import local.filetoolbox.ui.Tool
import local.filetoolbox.ui.ToolAction

object CsvToJson : ToolAction {
    override val tool = Tool.CONVERT
    override val group = DATA_CONVERSION
    override val title = "CSV to JSON"
    override val summary = "Each row becomes an object named by the header row"

    override val types = listOf("text/csv", "text/comma-separated-values", "text/tab-separated-values")

    override fun accepts(file: InputFile) = file.extension in setOf("csv", "tsv") || file.mimeType in types

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        OptionsPage {
            Text("The first row is used as the names.")
            Button(onClick = { run(job(files)) }) { Text("Convert to JSON") }
        }
    }

    private fun job(files: List<InputFile>) = JobSpec(
        title = title,
        inputs = files.map { it.uri },
        steps = files.map { file ->
            JobStep(file.name) {
                val text = readText(context, file.uri)
                val rows = parseCsv(text, detectDelimiter(text))
                if (rows.isEmpty()) throw IOException("The file is empty")
                save("${file.baseName}.json", "application/json") { writeJson(rows, it) }
            }
        },
    )
}

object JsonToCsv : ToolAction {
    override val tool = Tool.CONVERT
    override val group = DATA_CONVERSION
    override val title = "JSON to CSV"
    override val summary = "Each object in the list becomes a row"

    override val types = listOf("application/json")

    override fun accepts(file: InputFile) = file.extension == "json" || file.mimeType in types

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        OptionsPage {
            Text("Nested values get their own columns")
            Button(onClick = { run(job(files)) }) { Text("Convert to CSV") }
        }
    }

    private fun job(files: List<InputFile>) = JobSpec(
        title = title,
        inputs = files.map { it.uri },
        steps = files.map { file ->
            JobStep(file.name) {
                val rows = parseJson(readText(context, file.uri))
                if (rows.isEmpty()) throw IOException("The list is empty")
                save("${file.baseName}.csv", "text/csv") { writeCsv(rows, it) }
            }
        },
    )
}

internal fun readText(context: Context, uri: Uri): String {
    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        ?: throw FileNotFoundException()

    if (bytes.size >= 2) {
        val mark = (bytes[0].toInt() and 0xFF shl 8) or (bytes[1].toInt() and 0xFF)
        if (mark == 0xFFFE || mark == 0xFEFF) return String(bytes, Charsets.UTF_16)
    }
    val text = try {
        Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (e: CharacterCodingException) {
        String(bytes, charset("windows-1252"))
    }
    return text.removePrefix("﻿")
}

private fun detectDelimiter(text: String): Char {
    val counts = mutableMapOf(',' to 0, ';' to 0, '\t' to 0)
    var quoted = false
    for (c in text) {
        if (c == '"') quoted = !quoted
        if (quoted) continue
        if (c == '\n' || c == '\r') break
        counts[c]?.let { counts[c] = it + 1 }
    }
    return counts.entries.maxByOrNull { it.value }?.key ?: ','
}

private fun parseCsv(text: String, delimiter: Char): List<List<String>> {
    val rows = mutableListOf<List<String>>()
    var row = mutableListOf<String>()
    val cell = StringBuilder()
    var quoted = false

    fun endCell() {
        row.add(cell.toString())
        cell.setLength(0)
    }

    fun endRow() {
        endCell()
        val blankLine = row.size == 1 && row[0].isEmpty()
        if (!blankLine) rows.add(row)
        row = mutableListOf()
    }

    var i = 0
    while (i < text.length) {
        val c = text[i]
        val next = text.getOrNull(i + 1)
        if (quoted) {
            if (c != '"') {
                cell.append(c)
            } else if (next == '"') {
                cell.append('"')
                i++
            } else {
                quoted = false
            }
        } else if (c == '"' && cell.isEmpty()) {
            quoted = true
        } else if (c == delimiter) {
            endCell()
        } else if (c == '\n' || (c == '\r' && next != '\n')) {
            endRow()
        } else if (c != '\r') {
            cell.append(c)
        }
        i++
    }
    if (quoted) throw IOException("A quoted value is never closed")
    if (cell.isNotEmpty() || row.isNotEmpty()) endRow()
    return rows
}

private fun writeJson(rows: List<List<String>>, output: OutputStream) {
    val names = columnNames(rows)
    val json = JsonWriter(output.bufferedWriter())
    json.setIndent("  ")
    json.beginArray()
    for (row in rows.drop(1)) {
        json.beginObject()
        names.forEachIndexed { index, name -> json.name(name).value(row.getOrElse(index) { "" }) }
        json.endObject()
    }
    json.endArray()
    json.flush()
}

private fun columnNames(rows: List<List<String>>): List<String> {
    val names = linkedSetOf<String>()
    repeat(rows.maxOf { it.size }) { index ->
        val name = rows[0].getOrElse(index) { "" }.ifBlank { "column${index + 1}" }
        names.add(unusedName(name, names))
    }
    return names.toList()
}

private fun unusedName(name: String, used: Set<String>): String {
    if (name !in used) return name
    var number = 2
    while ("${name}_$number" in used) number++
    return "${name}_$number"
}

private fun parseJson(text: String): List<Map<String, String>> = try {
    val rows = mutableListOf<Map<String, String>>()
    val reader = JsonReader(StringReader(text))
    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
        reader.beginArray()
        while (reader.hasNext()) rows.add(linkedMapOf<String, String>().also { reader.flattenInto(it, "") })
        reader.endArray()
    } else {
        rows.add(linkedMapOf<String, String>().also { reader.flattenInto(it, "") })
    }
    if (reader.peek() != JsonToken.END_DOCUMENT) throw IOException("Unexpected text after the data")
    rows
} catch (e: Exception) {
    throw IOException("This isn't valid JSON", e)
}

private fun JsonReader.flattenInto(row: MutableMap<String, String>, path: String) {
    fun put(value: String) {
        row[unusedName(path.ifEmpty { "value" }, row.keys)] = value
    }

    fun child(name: String) = if (path.isEmpty()) name else "$path.$name"

    when (peek()) {
        JsonToken.BEGIN_OBJECT -> {
            beginObject()
            if (!hasNext()) put("")
            while (hasNext()) flattenInto(row, child(nextName()))
            endObject()
        }

        JsonToken.BEGIN_ARRAY -> {
            beginArray()
            if (!hasNext()) put("")
            var index = 0
            while (hasNext()) flattenInto(row, child("${index++}"))
            endArray()
        }

        JsonToken.NULL -> {
            nextNull()
            put("")
        }

        JsonToken.BOOLEAN -> put(nextBoolean().toString())
        else -> put(nextString())
    }
}

private fun writeCsv(rows: List<Map<String, String>>, output: OutputStream) {
    val columns = linkedSetOf<String>()
    rows.forEach { columns.addAll(it.keys) }

    val writer = output.bufferedWriter()
    writer.write(columns.joinToString(",") { csvCell(it) } + "\r\n")
    for (row in rows) {
        writer.write(columns.joinToString(",") { csvCell(row[it].orEmpty()) } + "\r\n")
    }
    writer.flush()
}

private fun csvCell(value: String): String {
    val needsQuotes = value.any { it == ',' || it == '"' || it == '\n' || it == '\r' } ||
        value != value.trim()
    return if (needsQuotes) "\"" + value.replace("\"", "\"\"") + "\"" else value
}
