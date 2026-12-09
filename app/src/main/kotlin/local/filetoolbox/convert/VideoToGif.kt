package local.filetoolbox.convert

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalContext
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import local.filetoolbox.core.FFmpeg
import local.filetoolbox.core.FFmpegOutput
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.JobStep
import local.filetoolbox.core.measureFFmpeg
import local.filetoolbox.core.runFFmpeg
import local.filetoolbox.core.withToneMapping
import local.filetoolbox.edit.ClipEditor
import local.filetoolbox.edit.ClipState
import local.filetoolbox.edit.VideoReader
import local.filetoolbox.edit.WithVideo
import local.filetoolbox.metadata.saveTemp
import local.filetoolbox.ui.Tool
import local.filetoolbox.ui.ToolAction

private const val ORIGINAL_WIDTH = 0
private const val SAMPLE_MS = 500L
private const val DRAW = "paletteuse=dither=bayer:bayer_scale=5:diff_mode=rectangle"

private data class GifOptions(
    val startMs: Long,
    val lengthMs: Long,
    val crop: Rect?,
    val width: Int,
    val framesPerSecond: Int,
    val loop: Boolean,
)

object VideoToGif : ToolAction {
    override val tool = Tool.CONVERT
    override val title = "Video to GIF"
    override val summary = "Trim, crop and pick a size"
    override val types = listOf("video/*")
    override val multiple = false

    override fun accepts(file: InputFile) = file.isVideo

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        OptionsPage {
            WithVideo(files.first()) { video -> GifForm(files.first(), video, run) }
        }
    }
}

@Composable
private fun GifForm(file: InputFile, video: VideoReader, run: (JobSpec) -> Unit) {
    val clip = remember(video) { ClipState(video.durationMs) }
    var width by remember(video) { mutableStateOf(480) }
    var framesPerSecond by remember(video) { mutableStateOf(15) }
    var loop by remember(video) { mutableStateOf(true) }

    ClipEditor(file, video, clip, playFrom = clip.start, mute = true)
    ChipPicker(
        "Width",
        listOf(320, 480, 640, ORIGINAL_WIDTH),
        width,
        { if (it == ORIGINAL_WIDTH) "Original" else "$it" },
    ) { width = it }
    ChipPicker("Frames per second", listOf(10, 15, 25), framesPerSecond, { "$it" }) { framesPerSecond = it }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = loop, onCheckedChange = { loop = it })
        Text("Loop forever")
    }

    val options = GifOptions(
        startMs = clip.start,
        lengthMs = clip.end - clip.start,
        crop = clip.crop.takeIf { clip.isCropped },
        width = width,
        framesPerSecond = framesPerSecond,
        loop = loop,
    )
    val context = LocalContext.current
    var estimate by remember(video) { mutableStateOf("") }
    var estimating by remember(video) { mutableStateOf<Job?>(null) }

    LaunchedEffect(video, options.copy(loop = true)) {
        estimating = currentCoroutineContext()[Job]
        estimate = "Estimating size…"
        delay(500)
        val bytes = withContext(Dispatchers.IO) { estimateSize(context, file, options) }
        estimate = if (bytes == null) {
            "Couldn't estimate the size"
        } else {
            "About ${Formatter.formatShortFileSize(context, bytes)}"
        }
        estimating = null
    }

    Text(estimate, style = MaterialTheme.typography.titleMedium)
    Button(
        onClick = {
            clip.playing = false
            estimating?.let {
                it.cancel()
                estimating = null
                estimate = ""
            }
            run(gifJob(file, options))
        }
    ) { Text("Make GIF") }
}

private suspend fun estimateSize(context: Context, file: InputFile, options: GifOptions): Long? = try {
    val isHdr = FFmpeg.probe(context, file.uri)?.video?.isHdr == true
    val measurableMs = if (options.width == ORIGINAL_WIDTH) SAMPLE_MS else SAMPLE_MS * 3

    if (options.lengthMs <= measurableMs) {
        measureClip(context, file, options, isHdr).bytes
    } else {
        val lastStart = options.startMs + options.lengthMs - SAMPLE_MS
        val starts = listOf(options.startMs, (options.startMs + lastStart) / 2, lastStart)
        var opening: FFmpegOutput? = null
        var addedBytes = 0L
        var addedFrames = 0
        for (start in starts) {
            val oneFrameMs = 1000L / options.framesPerSecond
            val first = measureClip(context, file, options.copy(startMs = start, lengthMs = oneFrameMs), isHdr)
            val sample = measureClip(context, file, options.copy(startMs = start, lengthMs = SAMPLE_MS), isHdr)
            if (opening == null) opening = first
            addedBytes += maxOf(0L, sample.bytes - first.bytes)
            addedFrames += sample.frames - first.frames
        }
        val totalFrames = options.lengthMs * options.framesPerSecond / 1000
        if (opening == null || addedFrames <= 0) {
            null
        } else {
            opening.bytes + (totalFrames - opening.frames) * addedBytes / addedFrames
        }
    }
} catch (e: Exception) {
    currentCoroutineContext().ensureActive()
    null
}

private suspend fun measureClip(
    context: Context,
    file: InputFile,
    options: GifOptions,
    isHdr: Boolean,
): FFmpegOutput {
    var output = FFmpegOutput(0, 0)
    withToneMapping(isHdr) { toneMap ->
        val graph = "[0:V:0]${gifFilters(options, toneMap)},split[look][draw];" +
            "[look]palettegen=stats_mode=diff[colors];[draw][colors]$DRAW"
        output = measureFFmpeg(clipInput(context, file, options) + listOf("-lavfi", graph), "gif")
    }
    return output
}

private fun clipInput(context: Context, file: InputFile, options: GifOptions) = listOf(
    "-ss", seconds(options.startMs), "-t", seconds(options.lengthMs), "-i", FFmpeg.input(context, file.uri),
)

private fun gifFilters(options: GifOptions, toneMap: String?): String = listOfNotNull(
    options.crop?.let(::cropFilter),
    "fps=${options.framesPerSecond}",
    if (options.width == ORIGINAL_WIDTH) null else "scale='min(${options.width},iw)':-1:flags=lanczos",
    toneMap,
).joinToString(",")

private fun gifJob(file: InputFile, options: GifOptions) = JobSpec(
    title = "Make a GIF",
    inputs = listOf(file.uri),
    steps = listOf(
        JobStep(file.name) {
            val palette = tempFile(".png")
            val output = tempFile(".gif")
            val isHdr = FFmpeg.probe(context, file.uri)?.video?.isHdr == true

            withToneMapping(isHdr) { toneMap ->
                val filters = gifFilters(options, toneMap)
                runFFmpeg(
                    clipInput(context, file, options) + listOf(
                        "-map", "0:V:0", "-vf", "$filters,palettegen=stats_mode=diff",
                        "-frames:v", "1", "-update", "1", palette.path,
                    ),
                    options.lengthMs, from = 0f, to = 0.4f,
                )
                runFFmpeg(
                    clipInput(context, file, options) + listOf(
                        "-i", palette.path,
                        "-lavfi", "[0:V:0]${filters}[clip];[clip][1:v]$DRAW",
                        "-loop", if (options.loop) "0" else "-1", "-map_metadata", "-1", output.path,
                    ),
                    options.lengthMs, from = 0.4f, to = 1f,
                )
            }
            saveTemp(output, "${file.baseName}.gif", "image/gif")
        }
    ),
)

private fun seconds(ms: Long) = String.format(Locale.ROOT, "%.3f", ms / 1000.0)

private fun cropFilter(crop: Rect) = String.format(
    Locale.ROOT, "crop=iw*%.5f:ih*%.5f:iw*%.5f:ih*%.5f", crop.width, crop.height, crop.left, crop.top,
)
