package local.filetoolbox.metadata

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.kyant.taglib.TagLib
import java.io.File
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.filetoolbox.core.FFmpeg
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobScope
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.JobStep
import local.filetoolbox.core.copyToCancellable

internal const val TAG_GROUP = "tags"

private val audioFields = linkedMapOf(
    "TITLE" to "Title",
    "ARTIST" to "Artist",
    "ALBUM" to "Album",
    "ALBUMARTIST" to "Album artist",
    "DATE" to "Year or date",
    "TRACKNUMBER" to "Track number",
    "DISCNUMBER" to "Disc number",
    "GENRE" to "Genre",
    "COMPOSER" to "Composer",
    "COMMENT" to "Comment",
)

private val moreAudioFields = linkedMapOf(
    "SUBTITLE" to "Subtitle",
    "LYRICS" to "Lyrics",
    "LYRICIST" to "Lyricist",
    "PERFORMER" to "Performer",
    "CONDUCTOR" to "Conductor",
    "REMIXER" to "Remixer",
    "PRODUCER" to "Producer",
    "GROUPING" to "Grouping",
    "BPM" to "Beats per minute",
    "INITIALKEY" to "Musical key",
    "MOOD" to "Mood",
    "LANGUAGE" to "Language",
    "ORIGINALDATE" to "Original date",
    "COMPILATION" to "Compilation (1 for yes)",
    "COPYRIGHT" to "Copyright",
    "LABEL" to "Record label",
    "CATALOGNUMBER" to "Catalog number",
    "BARCODE" to "Barcode",
    "ISRC" to "ISRC",
    "MEDIA" to "Media type",
    "ENCODEDBY" to "Encoded by",
    "TITLESORT" to "Title for sorting",
    "ARTISTSORT" to "Artist for sorting",
    "ALBUMSORT" to "Album for sorting",
    "ALBUMARTISTSORT" to "Album artist for sorting",
    "COMPOSERSORT" to "Composer for sorting",
)

private val tagName = Regex("[ -<>-~]+")
private val longTextTags = listOf("LYRICS", "UNSYNCEDLYRICS", "COMMENT", "DESCRIPTION")

@Composable
internal fun AudioDetailsSection(file: InputFile, run: (JobSpec) -> Unit) {
    val context = LocalContext.current
    var result by remember(file) { mutableStateOf<Result<MetaGroup>?>(null) }
    var media by remember(file) { mutableStateOf(emptyList<Pair<String, String>>()) }

    LaunchedEffect(file) {
        result = withContext(Dispatchers.IO) {
            runCatching { tagGroup(readTags(context, file.uri), alwaysShowMain = true) }
        }
        media = withContext(Dispatchers.IO) {
            runCatching { FFmpeg.probe(context, file.uri) }.getOrNull()?.let(::mediaRows).orEmpty()
        }
    }

    DetailRows("Sound", media)
    if (result?.isFailure == true) Text("Couldn't read this file's tags")
    result?.getOrNull()?.let { group ->
        val groups = remember(group) { listOf(group) }
        MetadataEditor(groups) { edits -> run(editTagsJob(file, edits.of(TAG_GROUP))) }
    }
}

internal fun tagGroup(tags: Map<String, Array<String>>, alwaysShowMain: Boolean): MetaGroup {
    val labels = audioFields + moreAudioFields
    val (views, editable) = tags.keys.partition { key ->
        val values = tags.getValue(key)
        values.size > 1 && (isLongText(key, values) || values.any { '\n' in it })
    }
    val main = audioFields.keys.filter { it !in views && (alwaysShowMain || it in editable) }
    val keys = (main + editable.sorted()).distinct()
    return MetaGroup(
        id = TAG_GROUP,
        title = "Tags",
        fields = keys.map { tagField(it, labels[it] ?: it, tags[it]) },
        readOnly = views.map { key -> key to tags.getValue(key).joinToString("; ").take(MAX_VALUE_LENGTH) },
        addable = labels.filterKeys { it !in keys && it !in views }.map { (key, label) -> tagField(key, label, null) },
        custom = { name ->
            val key = name.uppercase(Locale.ROOT)
            if (tagName.matches(key) && key !in views) tagField(key, labels[key] ?: key, null) else null
        },
    )
}

private fun tagField(key: String, label: String, values: Array<String>?): MetaField {
    val isLong = isLongText(key, values)
    return MetaField(
        key = key,
        label = label,
        value = values.orEmpty().joinToString("\n"),
        multiline = true,
        hint = if (isLong) "" else "One per line if there are several",
    )
}

private fun isLongText(key: String, values: Array<String>?): Boolean =
    key.substringBefore(':') in longTextTags || (values?.size == 1 && '\n' in values[0])

internal fun readTags(context: Context, uri: Uri): Map<String, Array<String>> {
    val descriptor = context.contentResolver.openFileDescriptor(uri, "r") ?: throw FileNotFoundException()
    return TagLib.getMetadata(descriptor.detachFd(), false)?.propertyMap ?: throw IOException("No readable tags")
}

private fun File.openForTagLib(): Int =
    ParcelFileDescriptor.open(this, ParcelFileDescriptor.MODE_READ_WRITE).detachFd()

private fun editTagsJob(file: InputFile, edits: Map<String, String>) = JobSpec(
    title = "Edit tags of ${file.name}",
    inputs = listOf(file.uri),
    steps = listOf(
        JobStep(file.name) {
            val copy = tempCopy(file)
            editTags(copy, edits)
            saveTemp(copy, file.name, file.mimeType)
        }
    ),
)

internal fun editTags(file: File, edits: Map<String, String>) {
    val tags = TagLib.getMetadata(file.openForTagLib(), false)?.propertyMap
        ?: throw IOException("This format isn't supported")
    edits.forEach { (key, value) ->
        when {
            value.isBlank() -> tags.remove(key)
            isLongText(key, tags[key]) -> tags[key] = arrayOf(value.trim())
            else -> tags[key] = valueLines(value).toTypedArray()
        }
    }
    if (!TagLib.savePropertyMap(file.openForTagLib(), tags)) throw IOException("Couldn't write the tags")

    val saved = TagLib.getMetadata(file.openForTagLib(), false)?.propertyMap
        ?: throw IOException("Copy didn't open. Nothing was saved.")
    requireKept(
        edits.filter { (key, value) -> value.isBlank() == (key in saved) }
            .map { (key, _) -> audioFields[key] ?: moreAudioFields[key] ?: key }
    )
}

internal suspend fun JobScope.stripAudio(file: File): File {
    val (start, type) = RandomAccessFile(file, "r").use { data ->
        val audioStart = data.endOfLeadingTags()
        audioStart to data.textAt(audioStart, 12)
    }
    return when {
        type.startsWith("fLaC") -> stripFlac(file, start)
        type.drop(4).startsWith("ftyp") -> file.also { stripM4a(it) }
        type.startsWith("OggS") || type.startsWith("RIFF") -> file.also { stripWithTagLib(it) }
        type.length >= 2 && type[0].code == 0xFF && type[1].code and 0xE0 == 0xE0 -> stripMp3(file, start)
        else -> throw IOException("This format isn't supported")
    }
}

private fun stripWithTagLib(file: File) {
    val tags = TagLib.getMetadata(file.openForTagLib(), false)?.propertyMap
        ?: throw IOException("This format isn't supported")
    tags.clear()
    val stripped = TagLib.savePictures(file.openForTagLib(), emptyArray()) &&
        TagLib.savePropertyMap(file.openForTagLib(), tags)
    val left = TagLib.getMetadata(file.openForTagLib(), true)
    if (!stripped || left == null || left.propertyMap.isNotEmpty() || left.pictures.isNotEmpty()) {
        throw IOException("Couldn't remove all the tags")
    }
}

private suspend fun JobScope.stripMp3(file: File, start: Long): File {
    val end = RandomAccessFile(file, "r").use { it.startOfTrailingTags(start) }
    return tempFile(".mp3").also { copyRange(file, start, end, it) }
}

private fun RandomAccessFile.endOfLeadingTags(): Long {
    var pos = 0L
    while (textAt(pos, 3) == "ID3" && pos + 10 <= length()) {
        seek(pos + 5)
        val hasFooter = read() and 0x10 != 0
        var size = 0L
        repeat(4) { size = (size shl 7) or (read() and 0x7F).toLong() }
        pos += 10 + size + if (hasFooter) 10 else 0
    }
    if (pos > 0) {
        while (pos < length()) {
            seek(pos)
            if (read() != 0) break
            pos++
        }
    }
    return pos
}

private fun RandomAccessFile.startOfTrailingTags(audioStart: Long): Long {
    var end = length()
    while (true) {
        val before = end
        if (textAt(end - 128, 3) == "TAG") end -= 128
        if (textAt(end - 32, 8) == "APETAGEX") {
            seek(end - 32 + 12)
            val size = Integer.reverseBytes(readInt()).toLong() and 0xFFFFFFFFL
            seek(end - 32 + 20)
            val hasHeader = Integer.reverseBytes(readInt()) < 0
            end -= size + if (hasHeader) 32 else 0
        }
        if (textAt(end - 9, 9) == "LYRICS200") {
            val size = textAt(end - 15, 6).toLongOrNull() ?: throw IOException("The file looks damaged")
            end -= size + 15
        }
        if (end <= audioStart) throw IOException("The file looks damaged")
        if (end == before) return end
    }
}

private suspend fun JobScope.stripFlac(file: File, start: Long): File {
    val kept = mutableListOf<ByteArray>()
    var audioStart = start + 4
    RandomAccessFile(file, "r").use { data ->
        var last = false
        while (!last) {
            data.seek(audioStart)
            val header = data.readInt()
            last = header < 0
            val type = header shr 24 and 0x7F
            val size = header and 0xFFFFFF
            if (audioStart + 4 + size > data.length()) throw IOException("The file looks damaged")
            if (type == 0 || type == 3) {
                val block = ByteArray(4 + size)
                data.seek(audioStart)
                data.readFully(block)
                block[0] = type.toByte()
                kept += block
            }
            audioStart += 4 + size
        }
    }
    if (kept.isEmpty()) throw IOException("The file looks damaged")
    kept.last().let { it[0] = (it[0].toInt() or 0x80).toByte() }

    val result = tempFile(".flac")
    result.outputStream().use { output ->
        output.write("fLaC".toByteArray())
        kept.forEach { output.write(it) }
    }
    copyRange(file, audioStart, file.length(), result)
    return result
}

private suspend fun copyRange(from: File, start: Long, end: Long, to: File) {
    from.inputStream().use { input ->
        input.channel.position(start)
        FileOutputStream(to, true).use { output ->
            input.copyToCancellable(output)
            output.channel.truncate(output.channel.size() - (from.length() - end))
        }
    }
}

private fun stripM4a(file: File) {
    RandomAccessFile(file, "rw").use { data ->
        val top = data.boxes(0, data.length(), strict = false)
        val movie = top.firstOrNull { it.type == "moov" } ?: throw IOException("This format isn't supported")
        data.blankMovieDetails(movie)
        top.filter { it.type in detailBoxes }.forEach { data.blank(it) }
        data.setLength(top.last().end)
    }
}

internal class Box(val type: String, val start: Long, val body: Long, val end: Long)

private val detailBoxes = setOf("udta", "meta", "uuid")

internal fun RandomAccessFile.boxes(from: Long, to: Long, strict: Boolean): List<Box> {
    val found = mutableListOf<Box>()
    var pos = from
    while (pos + 8 <= to) {
        seek(pos)
        var size = readInt().toLong() and 0xFFFFFFFFL
        val type = textAt(pos + 4, 4)
        var body = pos + 8
        if (size == 1L && pos + 16 <= to) {
            seek(body)
            size = readLong()
            body += 8
        } else if (size == 0L) {
            size = to - pos
        }
        if (size < body - pos || size > to - pos) {
            if (strict) throw IOException("The file looks damaged")
            break
        }
        found += Box(type, pos, body, pos + size)
        pos += size
    }
    return found
}

internal fun RandomAccessFile.blank(box: Box) {
    seek(box.start + 4)
    write("free".toByteArray())
    fill(box.body, box.end, 0)
}

internal fun RandomAccessFile.fill(from: Long, to: Long, value: Int) {
    val buffer = ByteArray(64 * 1024) { value.toByte() }
    seek(from)
    var left = to - from
    while (left > 0) {
        val count = minOf(left, buffer.size.toLong()).toInt()
        write(buffer, 0, count)
        left -= count
    }
}

internal fun RandomAccessFile.blankMovieDetails(parent: Box) {
    for (box in boxes(parent.body, parent.end, strict = true)) {
        when (box.type) {
            in detailBoxes -> blank(box)
            "trak", "mdia" -> blankMovieDetails(box)
            "mvhd", "tkhd", "mdhd" -> {
                seek(box.body)
                val datesSize = if (read() == 1) 16 else 8
                fill(box.body + 4, box.body + 4 + datesSize, 0)
            }
        }
    }
}

private fun RandomAccessFile.textAt(pos: Long, count: Int): String {
    if (pos < 0 || pos + count > length()) return ""
    val bytes = ByteArray(count)
    seek(pos)
    readFully(bytes)
    return String(bytes, Charsets.ISO_8859_1)
}
