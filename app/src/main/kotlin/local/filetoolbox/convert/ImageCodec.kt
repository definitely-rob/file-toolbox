package local.filetoolbox.convert

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.media.MediaCodecList
import android.media.MediaFormat
import android.net.Uri
import android.util.Size
import androidx.heifwriter.HeifWriter
import java.io.File
import java.io.IOException
import java.io.OutputStream
import kotlin.math.roundToInt
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobScope
import local.filetoolbox.core.copyToCancellable

private const val HEIC_TIMEOUT_US = 60_000_000L

enum class ImageFormat(
    val label: String,
    val extension: String,
    val mimeType: String,
    val hasQuality: Boolean,
) {
    JPG("JPG", "jpg", "image/jpeg", true),
    PNG("PNG", "png", "image/png", false),
    WEBP("WebP", "webp", "image/webp", true),
    HEIC("HEIC", "heic", "image/heic", true);

    companion object {
        val available: List<ImageFormat> by lazy {
            val canSaveHeic = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { codec ->
                codec.isEncoder && codec.supportedTypes.any {
                    it.equals(MediaFormat.MIMETYPE_IMAGE_ANDROID_HEIC, ignoreCase = true) ||
                        it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, ignoreCase = true)
                }
            }
            entries.filter { it != HEIC || canSaveHeic }
        }

        fun of(file: InputFile): ImageFormat = when (file.mimeType) {
            "image/png" -> PNG
            "image/webp" -> WEBP
            "image/heic", "image/heif" -> if (HEIC in available) HEIC else JPG
            else -> JPG
        }
    }
}

fun decodeImage(context: Context, uri: Uri, resize: (Size) -> Size = { it }): Bitmap {
    val source = ImageDecoder.createSource(context.contentResolver, uri)
    val bitmap = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        val target = resize(info.size)
        if (target != info.size) decoder.setTargetSize(target.width, target.height)
    }
    return if (bitmap.config == Bitmap.Config.ARGB_8888) {
        bitmap
    } else {
        bitmap.copy(Bitmap.Config.ARGB_8888, false)
    }
}

fun Size.fitWithin(longestSide: Int): Size {
    val longest = maxOf(width, height)
    if (longest <= longestSide) return this
    val scale = longestSide.toDouble() / longest
    return Size(
        (width * scale).roundToInt().coerceAtLeast(1),
        (height * scale).roundToInt().coerceAtLeast(1),
    )
}

fun Bitmap.flattenedFor(format: ImageFormat): Bitmap {
    if (!hasAlpha() || format == ImageFormat.PNG || format == ImageFormat.WEBP) return this
    val flat = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    Canvas(flat).apply {
        drawColor(Color.WHITE)
        drawBitmap(this@flattenedFor, 0f, 0f, null)
    }
    flat.setHasAlpha(false)
    return flat
}

fun Bitmap.encodeTo(output: OutputStream, format: ImageFormat, quality: Int) {
    val compressFormat = when (format) {
        ImageFormat.JPG -> Bitmap.CompressFormat.JPEG
        ImageFormat.PNG -> Bitmap.CompressFormat.PNG
        ImageFormat.WEBP -> Bitmap.CompressFormat.WEBP_LOSSY
        ImageFormat.HEIC -> throw IllegalArgumentException("HEIC needs a file")
    }
    if (!compress(compressFormat, quality, output)) {
        throw IOException("Couldn't save the image as ${format.label}")
    }
}

suspend fun JobScope.saveImage(bitmap: Bitmap, baseName: String, format: ImageFormat, quality: Int) {
    val file = tempFile(".${format.extension}")
    val flat = bitmap.flattenedFor(format)
    if (format == ImageFormat.HEIC) {
        writeHeic(flat, file, quality)
    } else {
        file.outputStream().use { flat.encodeTo(it, format, quality) }
    }
    save("$baseName.${format.extension}", format.mimeType) { output ->
        file.inputStream().use { it.copyToCancellable(output) }
    }
}

private fun writeHeic(bitmap: Bitmap, file: File, quality: Int) {
    try {
        val width = bitmap.width and 1.inv()
        val height = bitmap.height and 1.inv()
        val even = Bitmap.createBitmap(bitmap, 0, 0, width, height)
        HeifWriter.Builder(file.path, width, height, HeifWriter.INPUT_MODE_BITMAP)
            .setQuality(quality)
            .build()
            .use { writer ->
                writer.start()
                writer.addBitmap(even)
                writer.stop(HEIC_TIMEOUT_US)
            }
    } catch (e: Exception) {
        throw IOException("This phone couldn't save the image as HEIC", e)
    }
}
