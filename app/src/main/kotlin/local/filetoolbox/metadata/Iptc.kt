package local.filetoolbox.metadata

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

internal const val IPTC_GROUP = "iptc"

private const val IPTC_RESOURCE = 0x0404
private const val IPTC_DIGEST = 0x0425
private const val MAX_PART = 65_000
private const val CHARSET = 90

private val photoshopHeader = "Photoshop 3.0\u0000".toByteArray(Charsets.ISO_8859_1)
private val multiPictureHeader = "MPF\u0000".toByteArray(Charsets.ISO_8859_1)
private val resourceSignatures = setOf("8BIM", "MeSa", "AgHg", "PHUT", "DCSR")
private val utf8Marker = byteArrayOf(0x1B, 0x25, 0x47)
private val binaryFields = setOf(0, 125, 200, 201, 202)
private val placeFields = setOf(90, 92, 95, 100, 101)

private class IptcKnown(
    val number: Int,
    val label: String,
    val isList: Boolean = false,
    val pattern: Regex? = null,
    val example: String = "",
)

private val knownIptc = listOf(
    IptcKnown(5, "Title"),
    IptcKnown(105, "Headline"),
    IptcKnown(120, "Caption"),
    IptcKnown(25, "Keywords", isList = true),
    IptcKnown(80, "Creator", isList = true),
    IptcKnown(85, "Creator's job title", isList = true),
    IptcKnown(116, "Copyright"),
    IptcKnown(110, "Credit"),
    IptcKnown(115, "Source"),
    IptcKnown(118, "Contact", isList = true),
    IptcKnown(122, "Caption writer", isList = true),
    IptcKnown(40, "Instructions"),
    IptcKnown(55, "Date created", pattern = Regex("""\d{8}"""), example = "20261208"),
    IptcKnown(60, "Time created", pattern = Regex("""\d{6}([+-]\d{4})?"""), example = "143000+0000"),
    IptcKnown(62, "Date digitized", pattern = Regex("""\d{8}"""), example = "20261208"),
    IptcKnown(63, "Time digitized", pattern = Regex("""\d{6}([+-]\d{4})?"""), example = "143000+0000"),
    IptcKnown(92, "Place"),
    IptcKnown(90, "City"),
    IptcKnown(95, "State or region"),
    IptcKnown(101, "Country"),
    IptcKnown(100, "Country code", pattern = Regex("[A-Za-z]{2,3}"), example = "GBR"),
    IptcKnown(10, "Urgency", pattern = Regex("[0-9]"), example = "5"),
    IptcKnown(15, "Category"),
    IptcKnown(20, "Other categories", isList = true),
    IptcKnown(103, "Job reference"),
    IptcKnown(65, "Made with"),
    IptcKnown(70, "Program version"),
)

private class Segment(val marker: Int, val body: ByteArray) {
    val isPhotoshop: Boolean get() = marker == 0xED && body.startsWith(photoshopHeader)
    val isMultiPicture: Boolean get() = marker == 0xE2 && body.startsWith(multiPictureHeader)
}

private class Resource(val header: ByteArray, val id: Int, val data: ByteArray)

private class IptcEntry(val record: Int, val number: Int, val data: ByteArray)

private fun ByteArray.startsWith(start: ByteArray): Boolean =
    size >= start.size && start.indices.all { this[it] == start[it] }

private fun damaged() = IOException("The IPTC data looks damaged")

internal class Iptc private constructor(segments: List<Segment>) {
    private val resources = readResources(segments)
    private val entries = resources.filter { it.id == IPTC_RESOURCE }.flatMap { readEntries(it.data) }.toMutableList()

    fun group(): MetaGroup {
        val present = entries.filter { it.record == 2 && it.number !in binaryFields }.groupBy { it.number }
        val (shown, missing) = knownIptc.partition { it.number in present }
        return MetaGroup(
            id = IPTC_GROUP,
            title = "IPTC",
            fields = shown.map { it.toField(value(it.number.toString())) },
            readOnly = present.filterKeys { number -> knownIptc.none { it.number == number } }
                .map { (number, _) -> "Field $number" to value(number.toString()).take(MAX_VALUE_LENGTH) },
            addable = missing.map { it.toField("") },
        )
    }

    private fun IptcKnown.toField(value: String) = MetaField(
        key = number.toString(),
        label = label,
        value = value,
        multiline = isList || number == 120 || number == 40,
        hint = if (isList) "One per line" else example,
        problem = { text -> if (pattern == null || pattern.matches(text)) null else "Example: $example" },
    )

    fun value(key: String): String = entries
        .filter { it.record == 2 && it.number.toString() == key }
        .joinToString("\n") { decode(it.data).replace("\r\n", "\n").replace('\r', '\n').trim('\u0000', ' ') }

    fun set(key: String, value: String) {
        val number = key.toInt()
        entries.removeAll { it.record == 2 && it.number == number }
        val isList = knownIptc.any { it.number == number && it.isList }
        val values = if (isList) valueLines(value) else listOf(value).filter { it.isNotBlank() }
        values.forEach { entries += IptcEntry(2, number, it.toByteArray()) }
    }

    fun removePlaceNames(): Boolean = entries.removeAll { it.record == 2 && it.number in placeFields }

    fun writeTo(source: File, target: File) {
        source.inputStream().buffered().use { stream ->
            val input = DataInputStream(stream)
            val segments = readSegments(input) ?: throw IOException("This isn't a JPG")
            val multiPicture = segments.indexOfFirst { it.isMultiPicture }
            if (multiPicture >= 0 && segments.indexOfLast { it.isPhotoshop } > multiPicture) {
                throw IOException("Changing this photo's IPTC would break its HDR or depth data. Nothing was saved.")
            }

            val first = segments.indexOfFirst { it.isPhotoshop }
            val position = if (first >= 0) first else segments.takeWhile { it.marker == 0xE0 || it.marker == 0xE1 }.size
            val result = segments.take(position) + toSegments() + segments.drop(position).filterNot { it.isPhotoshop }

            target.outputStream().buffered().use { stream2 ->
                val output = DataOutputStream(stream2)
                output.writeShort(0xFFD8)
                result.forEach { segment ->
                    output.writeShort(0xFF00 or segment.marker)
                    output.writeShort(segment.body.size + 2)
                    output.write(segment.body)
                }
                output.writeShort(0xFFDA)
                input.copyTo(output)
                output.flush()
            }
        }
    }

    private fun toSegments(): List<Segment> {
        val bytes = ByteArrayOutputStream()
        val output = DataOutputStream(bytes)
        val iptc = entryBytes()
        if (iptc.isNotEmpty()) {
            output.write("8BIM".toByteArray())
            output.writeShort(IPTC_RESOURCE)
            output.writeShort(0)
            output.writePadded(iptc)
        }
        resources.filter { it.id != IPTC_RESOURCE && it.id != IPTC_DIGEST }.forEach {
            output.write(it.header)
            output.writePadded(it.data)
        }
        val all = bytes.toByteArray()
        return (all.indices step MAX_PART).map { start ->
            Segment(0xED, photoshopHeader + all.copyOfRange(start, minOf(start + MAX_PART, all.size)))
        }
    }

    private fun DataOutputStream.writePadded(data: ByteArray) {
        writeInt(data.size)
        write(data)
        if (data.size % 2 == 1) write(0)
    }

    private fun entryBytes(): ByteArray {
        if (entries.none { it.record > 2 || (it.record == 2 && it.number != 0) }) return ByteArray(0)
        val all = entries.filterNot { it.record == 1 && it.number == CHARSET }.map {
            if (it.record == 2 && it.number !in binaryFields) {
                IptcEntry(2, it.number, decode(it.data).toByteArray())
            } else {
                it
            }
        }.toMutableList()
        all += IptcEntry(1, CHARSET, utf8Marker)
        if (all.none { it.record == 2 && it.number == 0 }) all += IptcEntry(2, 0, byteArrayOf(0, 4))

        val bytes = ByteArrayOutputStream()
        val output = DataOutputStream(bytes)
        all.sortedWith(compareBy({ it.record }, { it.number })).forEach { entry ->
            output.write(0x1C)
            output.write(entry.record)
            output.write(entry.number)
            if (entry.data.size < 0x8000) {
                output.writeShort(entry.data.size)
            } else {
                output.writeShort(0x8004)
                output.writeInt(entry.data.size)
            }
            output.write(entry.data)
        }
        return bytes.toByteArray()
    }

    companion object {
        fun read(input: InputStream): Iptc? =
            readSegments(DataInputStream(input.buffered()))?.let { Iptc(it) }
    }
}

private fun readSegments(input: DataInputStream): List<Segment>? {
    if (input.readUnsignedShort() != 0xFFD8) return null
    val segments = mutableListOf<Segment>()
    while (true) {
        if (input.readUnsignedByte() != 0xFF) throw damaged()
        var marker = input.readUnsignedByte()
        while (marker == 0xFF) marker = input.readUnsignedByte()
        if (marker == 0xDA) return segments
        val size = if (marker == 0xD9) 0 else input.readUnsignedShort()
        if (size < 2) throw damaged()
        val body = ByteArray(size - 2)
        input.readFully(body)
        segments += Segment(marker, body)
    }
}

private fun readResources(segments: List<Segment>): List<Resource> {
    val data = ByteArrayOutputStream().also { joined ->
        segments.filter { it.isPhotoshop }.forEach {
            joined.write(it.body, photoshopHeader.size, it.body.size - photoshopHeader.size)
        }
    }.toByteArray()

    val found = mutableListOf<Resource>()
    var pos = 0
    while (pos + 12 <= data.size) {
        if (String(data, pos, 4, Charsets.ISO_8859_1) !in resourceSignatures) break
        val id = data.number(pos + 4, 2)
        val nameSize = (data.number(pos + 6, 1) + 2) and 1.inv()
        val sizeAt = pos + 6 + nameSize
        if (sizeAt + 4 > data.size) throw damaged()
        val size = data.number(sizeAt, 4)
        val start = sizeAt + 4
        if (size < 0 || size > data.size - start) throw damaged()
        found += Resource(data.copyOfRange(pos, sizeAt), id, data.copyOfRange(start, start + size))
        pos = start + size + size % 2
    }
    if ((pos until data.size).any { data[it] != 0.toByte() }) throw damaged()
    return found
}

private fun readEntries(data: ByteArray): List<IptcEntry> {
    val found = mutableListOf<IptcEntry>()
    var pos = 0
    while (pos + 5 <= data.size && data[pos] == 0x1C.toByte()) {
        val record = data.number(pos + 1, 1)
        val number = data.number(pos + 2, 1)
        var size = data.number(pos + 3, 2)
        pos += 5
        if (size >= 0x8000) {
            val count = size and 0x7FFF
            if (count !in 1..4 || pos + count > data.size) throw damaged()
            size = data.number(pos, count)
            pos += count
        }
        if (size < 0 || size > data.size - pos) throw damaged()
        found += IptcEntry(record, number, data.copyOfRange(pos, pos + size))
        pos += size
    }
    if ((pos until data.size).any { data[it] != 0.toByte() }) throw damaged()
    return found
}

private fun ByteArray.number(pos: Int, bytes: Int): Int =
    (pos until pos + bytes).fold(0) { value, i -> (value shl 8) or (this[i].toInt() and 0xFF) }

private fun decode(data: ByteArray): String =
    runCatching { data.decodeToString(throwOnInvalidSequence = true) }
        .getOrElse { String(data, charset("windows-1252")) }
