package local.filetoolbox.edit

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.filetoolbox.convert.ChipPicker
import local.filetoolbox.convert.ImageFormat
import local.filetoolbox.convert.MetadataNote
import local.filetoolbox.convert.decodeImage
import local.filetoolbox.convert.fitWithin
import local.filetoolbox.convert.saveImage
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.JobStep
import local.filetoolbox.ui.Tool
import local.filetoolbox.ui.ToolAction

private const val PREVIEW_SIDE = 1600
private const val CROP_QUALITY = 95

internal val FullFrame = Rect(0f, 0f, 1f, 1f)

internal enum class CropShape(val label: String, val ratio: Float?) {
    FREE("Free", null),
    SQUARE("1:1", 1f),
    FOUR_THREE("4:3", 4f / 3f),
    THREE_FOUR("3:4", 3f / 4f),
    FOUR_FIVE("4:5", 4f / 5f),
    WIDE("16:9", 16f / 9f),
    TALL("9:16", 9f / 16f),
}

object CropImage : ToolAction {
    override val tool = Tool.EDIT
    override val title = "Crop image"
    override val summary = "Freeform or a set shape"

    override val types = listOf("image/*")
    override val multiple = false

    override fun accepts(file: InputFile) = file.isImage

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        val file = files.first()
        val context = LocalContext.current
        var preview by remember(file) { mutableStateOf<Result<ImageBitmap>?>(null) }
        var crop by remember(file) { mutableStateOf(FullFrame) }
        var shape by remember(file) { mutableStateOf(CropShape.FREE) }
        var format by remember(file) { mutableStateOf<ImageFormat?>(null) }

        LaunchedEffect(file) {
            preview = withContext(Dispatchers.IO) {
                runCatching {
                    decodeImage(context, file.uri) { it.fitWithin(PREVIEW_SIDE) }.asImageBitmap()
                }
            }
        }

        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (preview?.isFailure == true) Text("Couldn't open ${file.name}")
            val image = preview?.getOrNull()
            if (image != null) {
                val imageRatio = image.width.toFloat() / image.height
                Box(
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    CropBox(image, crop, shape.ratio) { crop = it }
                }
                ChipPicker("Shape", CropShape.entries, shape, { it.label }) { picked ->
                    shape = picked
                    picked.ratio?.let { crop = centeredCrop(it, imageRatio) }
                }
                SaveAsPicker(format) { format = it }
                MetadataNote()
                Button(onClick = { run(job(file, crop, format ?: ImageFormat.of(file))) }) {
                    Text("Crop")
                }
            }
        }
    }

    private fun job(file: InputFile, crop: Rect, format: ImageFormat) = JobSpec(
        title = "Crop ${file.name}",
        inputs = listOf(file.uri),
        steps = listOf(
            JobStep(file.name) {
                val bitmap = decodeImage(context, file.uri)
                val left = (crop.left * bitmap.width).roundToInt().coerceIn(0, bitmap.width - 1)
                val top = (crop.top * bitmap.height).roundToInt().coerceIn(0, bitmap.height - 1)
                val width = (crop.width * bitmap.width).roundToInt().coerceIn(1, bitmap.width - left)
                val height = (crop.height * bitmap.height).roundToInt().coerceIn(1, bitmap.height - top)
                val cropped = Bitmap.createBitmap(bitmap, left, top, width, height)
                saveImage(cropped, file.baseName, format, CROP_QUALITY)
            }
        ),
    )
}

internal fun centeredCrop(ratio: Float, imageRatio: Float): Rect {
    val width = if (ratio > imageRatio) 1f else ratio / imageRatio
    val height = if (ratio > imageRatio) imageRatio / ratio else 1f
    val left = (1f - width) / 2
    val top = (1f - height) / 2
    return Rect(left, top, left + width, top + height)
}

@Composable
internal fun CropBox(image: ImageBitmap, crop: Rect, ratio: Float?, onChange: (Rect) -> Unit) {
    val currentCrop by rememberUpdatedState(crop)
    val currentRatio by rememberUpdatedState(ratio)
    val currentOnChange by rememberUpdatedState(onChange)

    Canvas(
        Modifier
            .aspectRatio(image.width.toFloat() / image.height)
            .systemGestureExclusion()
            .pointerInput(image) {
                val area = Size(size.width.toFloat(), size.height.toFloat())
                val reach = 36.dp.toPx()
                val minSide = 24.dp.toPx()
                var box = Rect.Zero
                var corner: Corner? = null
                var moving = false
                var grabOffset = Offset.Zero

                detectDragGestures(
                    onDragStart = { touch ->
                        box = currentCrop.scaledTo(area)
                        val nearest = Corner.entries.minBy { (it.of(box) - touch).getDistance() }
                        grabOffset = nearest.of(box) - touch
                        corner = nearest.takeIf { grabOffset.getDistance() <= reach }
                        moving = corner == null && box.contains(touch)
                    },
                    onDrag = { change, amount ->
                        change.consume()
                        val dragged = corner
                        if (dragged != null) {
                            box = resize(box, dragged, change.position + grabOffset, area, currentRatio, minSide)
                        } else if (moving) {
                            box = move(box, amount, area)
                        }
                        if (dragged != null || moving) {
                            currentOnChange(
                                Rect(
                                    box.left / area.width,
                                    box.top / area.height,
                                    box.right / area.width,
                                    box.bottom / area.height,
                                )
                            )
                        }
                    },
                )
            }
    ) {
        drawImage(image, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()))

        val box = crop.scaledTo(size)
        val shade = Color.Black.copy(alpha = 0.6f)
        drawRect(shade, Offset.Zero, Size(size.width, box.top))
        drawRect(shade, Offset(0f, box.bottom), Size(size.width, size.height - box.bottom))
        drawRect(shade, Offset(0f, box.top), Size(box.left, box.height))
        drawRect(shade, Offset(box.right, box.top), Size(size.width - box.right, box.height))

        drawRect(Color.White, box.topLeft, box.size, style = Stroke(2.dp.toPx()))
        Corner.entries.forEach { drawCircle(Color.White, 8.dp.toPx(), it.of(box)) }
    }
}

private enum class Corner(val isRight: Boolean, val isBottom: Boolean) {
    TOP_LEFT(false, false),
    TOP_RIGHT(true, false),
    BOTTOM_LEFT(false, true),
    BOTTOM_RIGHT(true, true);

    fun of(box: Rect) = Offset(
        if (isRight) box.right else box.left,
        if (isBottom) box.bottom else box.top,
    )
}

private fun Rect.scaledTo(area: Size) =
    Rect(left * area.width, top * area.height, right * area.width, bottom * area.height)

private fun move(box: Rect, amount: Offset, area: Size): Rect {
    val left = (box.left + amount.x).coerceIn(0f, maxOf(0f, area.width - box.width))
    val top = (box.top + amount.y).coerceIn(0f, maxOf(0f, area.height - box.height))
    return Rect(Offset(left, top), box.size)
}

private fun resize(
    box: Rect,
    corner: Corner,
    target: Offset,
    area: Size,
    ratio: Float?,
    minSide: Float,
): Rect {
    val fixedX = if (corner.isRight) box.left else box.right
    val fixedY = if (corner.isBottom) box.top else box.bottom
    val maxWidth = if (corner.isRight) area.width - fixedX else fixedX
    val maxHeight = if (corner.isBottom) area.height - fixedY else fixedY

    var width = maxOf(minSide, if (corner.isRight) target.x - fixedX else fixedX - target.x)
    var height = maxOf(minSide, if (corner.isBottom) target.y - fixedY else fixedY - target.y)
    if (ratio == null) {
        width = minOf(width, maxWidth)
        height = minOf(height, maxHeight)
    } else {
        width = minOf(maxOf(width, height * ratio), maxWidth, maxHeight * ratio)
        height = width / ratio
    }

    val left = if (corner.isRight) fixedX else fixedX - width
    val top = if (corner.isBottom) fixedY else fixedY - height
    return Rect(left, top, left + width, top + height)
}
