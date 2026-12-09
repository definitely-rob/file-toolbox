package local.filetoolbox.edit

import android.graphics.Bitmap
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.KeyboardType
import java.io.IOException
import java.io.OutputStream
import kotlin.math.sqrt
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import local.filetoolbox.convert.ChipPicker
import local.filetoolbox.convert.DEFAULT_QUALITY
import local.filetoolbox.convert.ImageFormat
import local.filetoolbox.convert.MetadataNote
import local.filetoolbox.convert.OptionsPage
import local.filetoolbox.convert.QualitySlider
import local.filetoolbox.convert.decodeImage
import local.filetoolbox.convert.encodeTo
import local.filetoolbox.convert.fitWithin
import local.filetoolbox.convert.flattenedFor
import local.filetoolbox.convert.imageCount
import local.filetoolbox.convert.saveImage
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.JobStep
import local.filetoolbox.ui.Tool
import local.filetoolbox.ui.ToolAction

private const val MIN_QUALITY = 40
private const val MAX_QUALITY = 95
private const val MIN_SIDE = 16

object ResizeImages : ToolAction {
    override val tool = Tool.EDIT
    override val title = "Resize images"
    override val summary = "Shrink to a set width or height"

    override val types = listOf("image/*")

    override fun accepts(file: InputFile) = file.isImage

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        var sideText by rememberSaveable { mutableStateOf("1920") }
        var format by rememberSaveable { mutableStateOf<ImageFormat?>(null) }
        var quality by rememberSaveable { mutableIntStateOf(DEFAULT_QUALITY) }
        val side = sideText.toIntOrNull()?.takeIf { it > 0 }

        OptionsPage {
            NumberField("Longest side", sideText) { sideText = it }
            Text("Images already smaller than this exported as-is but idk why you would do that.")
            SaveAsPicker(format) { format = it }
            if (format?.hasQuality != false) QualitySlider(quality) { quality = it }
            MetadataNote()
            Button(
                enabled = side != null,
                onClick = { if (side != null) run(job(files, side, format, quality)) },
            ) { Text("Resize ${imageCount(files)}") }
        }
    }

    private fun job(files: List<InputFile>, side: Int, format: ImageFormat?, quality: Int) = JobSpec(
        title = "Resize ${imageCount(files)}",
        inputs = files.map { it.uri },
        steps = files.map { file ->
            JobStep(file.name) {
                val bitmap = decodeImage(context, file.uri) { it.fitWithin(side) }
                saveImage(bitmap, file.baseName, format ?: ImageFormat.of(file), quality)
            }
        },
    )
}

object CompressImages : ToolAction {
    override val tool = Tool.EDIT
    override val title = "Compress to a file size"
    override val summary = "Get images under a size limit"

    override val types = listOf("image/*")

    override fun accepts(file: InputFile) = file.isImage

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        var limitText by rememberSaveable { mutableStateOf("1000") }
        var format by rememberSaveable { mutableStateOf(ImageFormat.JPG) }
        val limitKb = limitText.toIntOrNull()?.takeIf { it > 0 }

        OptionsPage {
            NumberField("Size limit in KB", limitText) { limitText = it }
            Text("Lowers quality first then dimensions, works good but isn't magic")
            ChipPicker("Save as", listOf(ImageFormat.JPG, ImageFormat.WEBP), format, { it.label }) {
                format = it
            }
            MetadataNote()
            Button(
                enabled = limitKb != null,
                onClick = { if (limitKb != null) run(job(files, limitKb, format)) },
            ) { Text("Compress ${imageCount(files)}") }
        }
    }

    private fun job(files: List<InputFile>, limitKb: Int, format: ImageFormat) = JobSpec(
        title = "Compress ${imageCount(files)} to $limitKb KB",
        inputs = files.map { it.uri },
        steps = files.map { file ->
            JobStep(file.name) {
                val limit = limitKb * 1000L
                val original = decodeImage(context, file.uri).flattenedFor(format)
                val bitmap = shrinkToLimit(original, format, limit)
                    ?: throw IOException("Can't be made as small as $limitKb KB")
                progress(0.4f)
                saveImage(bitmap, file.baseName, format, bestQuality(bitmap, format, limit))
            }
        },
    )
}

@Composable
private fun NumberField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = { text -> onChange(text.filter { it in '0'..'9' }) },
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
}

@Composable
internal fun SaveAsPicker(format: ImageFormat?, onSelect: (ImageFormat?) -> Unit) {
    val options = listOf<ImageFormat?>(null) + ImageFormat.available
    ChipPicker("Save as", options, format, { it?.label ?: "Same" }, onSelect)
}

private suspend fun shrinkToLimit(original: Bitmap, format: ImageFormat, limit: Long): Bitmap? {
    var bitmap = original
    var scale = 1.0
    while (true) {
        currentCoroutineContext().ensureActive()
        val size = encodedSize(bitmap, format, MIN_QUALITY)
        if (size <= limit) return bitmap
        scale *= minOf(0.9, sqrt(limit.toDouble() / size) * 0.95)
        val width = (original.width * scale).toInt()
        val height = (original.height * scale).toInt()
        if (width < MIN_SIDE || height < MIN_SIDE) return null
        bitmap = Bitmap.createScaledBitmap(original, width, height, true)
    }
}

private suspend fun bestQuality(bitmap: Bitmap, format: ImageFormat, limit: Long): Int {
    var low = MIN_QUALITY
    var high = MAX_QUALITY
    while (low < high) {
        currentCoroutineContext().ensureActive()
        val middle = (low + high + 1) / 2
        if (encodedSize(bitmap, format, middle) <= limit) low = middle else high = middle - 1
    }
    return low
}

private fun encodedSize(bitmap: Bitmap, format: ImageFormat, quality: Int): Long {
    val counter = CountingStream()
    bitmap.encodeTo(counter, format, quality)
    return counter.count
}

private class CountingStream : OutputStream() {
    var count = 0L
        private set

    override fun write(b: Int) {
        count++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        count += len
    }
}
