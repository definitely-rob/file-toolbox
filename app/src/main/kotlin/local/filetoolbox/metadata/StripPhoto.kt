package local.filetoolbox.metadata

import android.graphics.ImageDecoder
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.zip.CRC32

private const val CHECK_SIDE = 256

internal fun stripPhotoChecked(file: File) {
    stripPhoto(file)
    checkOpens(file)
}

private fun checkOpens(file: File) {
    try {
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val scale = minOf(1.0, CHECK_SIDE.toDouble() / maxOf(info.size.width, info.size.height))
            decoder.setTargetSize(
                (info.size.width * scale).toInt().coerceAtLeast(1),
                (info.size.height * scale).toInt().coerceAtLeast(1),
            )
        }
    } catch (e: IOException) {
        throw IOException("Copy didn't open. not saved", e)
    }
}

internal fun stripPhoto(file: File) {
    val start = ByteArray(12)
    RandomAccessFile(file, "r").use { if (it.length() >= start.size) it.readFully(start) }

    when {
        start.u16(0) == 0xFFD8 -> file.writeBytes(stripJpeg(file.readBytes(), orientationOf(file)))
        start.u16(0) == 0x8950 && start.text(1, 3) == "PNG" ->
            file.writeBytes(stripPng(file.readBytes(), orientationOf(file)))
        start.text(0, 4) == "RIFF" && start.text(8, 4) == "WEBP" ->
            file.writeBytes(stripWebp(file.readBytes(), orientationOf(file)))
        start.text(4, 4) == "ftyp" -> stripHeif(file)
        else -> throw IOException("Format not supported. Converting it to JPG or PNG also removes its details.")
    }
}

private fun orientationOf(file: File): Int =
    runCatching { ExifInterface(file).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1) }.getOrDefault(1)

private fun orientationBlock(orientation: Int): ByteArray? {
    if (orientation !in 2..8) return null
    return byteArrayOf(
        0x4D, 0x4D, 0, 0x2A, 0, 0, 0, 8,
        0, 1,
        0x01, 0x12, 0, 3, 0, 0, 0, 1, 0, orientation.toByte(), 0, 0,
        0, 0, 0, 0,
    )
}

private fun stripJpeg(data: ByteArray, orientation: Int): ByteArray {
    val out = ByteArrayOutputStream(data.size)
    out.write(data, 0, 2)
    orientationBlock(orientation)?.let { block ->
        val body = "Exif\u0000\u0000".toByteArray(Charsets.ISO_8859_1) + block
        out.write(byteArrayOf(0xFF.toByte(), 0xE1.toByte(), 0, (body.size + 2).toByte()))
        out.write(body)
    }

    var pos = 2
    var hasPicture = false
    while (pos + 1 < data.size) {
        if (data.u8(pos) != 0xFF) throw damaged()
        val marker = data.u8(pos + 1)
        if (marker == 0xFF) {
            pos++
            continue
        }
        if (marker == 0xD9) break

        if (pos + 4 > data.size) throw damaged()
        val end = pos + 2 + data.u16(pos + 2)
        if (end < pos + 4 || end > data.size) throw damaged()
        if (keepsJpegSegment(data, marker, pos + 4)) out.write(data, pos, end - pos)
        pos = end

        if (marker == 0xDA) {
            hasPicture = true
            while (pos < data.size && !isJpegMarker(data, pos)) pos++
            out.write(data, end, pos - end)
        }
    }
    if (!hasPicture) throw damaged()
    out.write(byteArrayOf(0xFF.toByte(), 0xD9.toByte()))
    return out.toByteArray()
}

private fun keepsJpegSegment(data: ByteArray, marker: Int, body: Int): Boolean = when (marker) {
    0xE0 -> data.text(body, 4) == "JFIF"
    0xE2 -> data.text(body, 11) == "ICC_PROFILE"
    0xEE -> data.text(body, 5) == "Adobe"
    in 0xE1..0xEF, 0xFE -> false
    else -> true
}

private fun isJpegMarker(data: ByteArray, pos: Int): Boolean {
    if (data.u8(pos) != 0xFF || pos + 1 >= data.size) return false
    val next = data.u8(pos + 1)
    return next != 0 && next != 0xFF && next !in 0xD0..0xD7
}

private val pngExtrasToKeep = setOf(
    "tRNS", "gAMA", "cHRM", "sRGB", "iCCP", "cICP", "mDCV", "cLLI", "sBIT", "bKGD", "pHYs",
    "acTL", "fcTL", "fdAT",
)

private fun stripPng(data: ByteArray, orientation: Int): ByteArray {
    val out = ByteArrayOutputStream(data.size)
    out.write(data, 0, 8)
    var pos = 8
    while (pos + 12 <= data.size) {
        val length = data.u32(pos)
        if (length > data.size - pos - 12) throw damaged()
        val size = length.toInt() + 12
        val type = data.text(pos + 4, 4)
        if (type[0].isUpperCase() || type in pngExtrasToKeep) out.write(data, pos, size)
        if (type == "IHDR") {
            orientationBlock(orientation)?.let { block ->
                val body = "eXIf".toByteArray(Charsets.ISO_8859_1) + block
                val check = CRC32().apply { update(body) }.value
                out.write(bigEndian(block.size.toLong()) + body + bigEndian(check))
            }
        }
        if (type == "IEND") return out.toByteArray()
        pos += size
    }
    throw damaged()
}

private val webpChunksToKeep = setOf("VP8 ", "VP8L", "VP8X", "ALPH", "ANIM", "ANMF", "ICCP")

private fun stripWebp(data: ByteArray, orientation: Int): ByteArray {
    val block = orientationBlock(orientation)
    val out = ByteArrayOutputStream(data.size)
    out.write(data, 0, 12)
    val riffEnd = minOf(data.size.toLong(), data.u32LittleEndian(4) + 8).toInt()
    var extended = false
    var pos = 12
    while (pos + 8 <= riffEnd) {
        val length = data.u32LittleEndian(pos + 4)
        if (length > riffEnd - pos - 8) throw damaged()
        val end = minOf(riffEnd, pos + 8 + length.toInt() + (length and 1).toInt())
        val type = data.text(pos, 4)
        if (type == "VP8X") {
            extended = true
            val flags = data.u8(pos + 8) and 0x0C.inv()
            data[pos + 8] = (if (block != null) flags or 0x08 else flags).toByte()
        }
        if (type in webpChunksToKeep) out.write(data, pos, end - pos)
        pos = end
    }
    if (block != null && extended) {
        out.write("EXIF".toByteArray(Charsets.ISO_8859_1))
        out.write(littleEndian(block.size.toLong()))
        out.write(block)
    }
    val result = out.toByteArray()
    littleEndian(result.size - 8L).copyInto(result, 4)
    return result
}

private val heifBoxesToKeep = setOf("ftyp", "meta", "mdat", "moov")

private fun stripHeif(file: File) {
    RandomAccessFile(file, "rw").use { data ->
        val top = data.boxes(0, data.length(), strict = false)
        val meta = top.firstOrNull { it.type == "meta" }
            ?: throw IOException("This format isn't supported")

        for ((type, start, length) in heifDetails(data, meta)) {
            if (start < 0 || length <= 0 || start + length > data.length()) throw damaged()
            data.fill(start, start + length, if (type == "Exif") 0 else ' '.code)
            if (type == "Exif" && length >= EMPTY_HEIF_EXIF.size) {
                data.seek(start)
                data.write(EMPTY_HEIF_EXIF)
            }
        }

        top.filter { it.type == "moov" }.forEach { data.blankMovieDetails(it) }
        top.filter { it.type !in heifBoxesToKeep }.forEach { data.blank(it) }
        data.setLength(top.last { it.type in heifBoxesToKeep }.end)
    }
}

private val EMPTY_HEIF_EXIF = byteArrayOf(0, 0, 0, 0, 0x4D, 0x4D, 0, 0x2A, 0, 0, 0, 8, 0, 0, 0, 0, 0, 0)

private data class HeifDetail(val type: String, val start: Long, val length: Long)

private fun heifDetails(data: RandomAccessFile, meta: Box): List<HeifDetail> {
    val children = data.boxes(meta.body + 4, meta.end, strict = true)
    val info = children.firstOrNull { it.type == "iinf" } ?: return emptyList()
    val locations = children.firstOrNull { it.type == "iloc" } ?: return emptyList()
    val embedded = children.firstOrNull { it.type == "idat" }

    val types = mutableMapOf<Long, String>()
    data.seek(info.body)
    val countSize = if (data.read() == 0) 2 else 4
    for (entry in data.boxes(info.body + 4 + countSize, info.end, strict = true)) {
        data.seek(entry.body)
        val version = data.read()
        if (entry.type != "infe" || version < 2) continue
        data.skipBytes(3)
        val id = data.unsigned(if (version == 2) 2 else 4)
        data.skipBytes(2)
        val type = data.unsigned(4)
        if (type == 0x45786966L) types[id] = "Exif"
        if (type == 0x6D696D65L) types[id] = "XMP"
    }

    val found = mutableListOf<HeifDetail>()
    data.seek(locations.body)
    val version = data.read()
    data.skipBytes(3)
    val sizes = data.unsigned(2).toInt()
    val offsetSize = sizes shr 12
    val lengthSize = sizes shr 8 and 0xF
    val baseSize = sizes shr 4 and 0xF
    val indexSize = if (version == 0) 0 else sizes and 0xF
    val idSize = if (version < 2) 2 else 4
    repeat(data.unsigned(idSize).toInt()) {
        val type = types[data.unsigned(idSize)]
        val method = if (version == 0) 0 else data.unsigned(2).toInt() and 0xF
        data.skipBytes(2)
        val base = data.unsigned(baseSize)
        repeat(data.unsigned(2).toInt()) {
            data.unsigned(indexSize)
            val offset = data.unsigned(offsetSize)
            val length = data.unsigned(lengthSize)
            if (type != null) {
                val origin = when {
                    method == 0 -> 0L
                    method == 1 && embedded != null -> embedded.body
                    else -> throw IOException("Bro idfk how this file is storing details")
                }
                found += HeifDetail(type, origin + base + offset, length)
            }
        }
    }
    return found
}

private fun damaged() = IOException("File might be damaged")

private fun RandomAccessFile.unsigned(bytes: Int): Long {
    var value = 0L
    repeat(bytes) { value = (value shl 8) or readUnsignedByte().toLong() }
    return value
}

private fun ByteArray.u8(pos: Int): Int = this[pos].toInt() and 0xFF
private fun ByteArray.u16(pos: Int): Int = (u8(pos) shl 8) or u8(pos + 1)
private fun ByteArray.u32(pos: Int): Long = (u16(pos).toLong() shl 16) or u16(pos + 2).toLong()
private fun ByteArray.u32LittleEndian(pos: Int): Long =
    (0..3).fold(0L) { value, i -> value or (u8(pos + i).toLong() shl (8 * i)) }

private fun ByteArray.text(pos: Int, length: Int): String =
    if (pos + length > size) "" else String(this, pos, length, Charsets.ISO_8859_1)

private fun bigEndian(value: Long) = ByteArray(4) { (value shr (24 - 8 * it)).toByte() }
private fun littleEndian(value: Long) = ByteArray(4) { (value shr (8 * it)).toByte() }
