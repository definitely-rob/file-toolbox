package local.filetoolbox.edit

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RangeSlider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Crop
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import local.filetoolbox.convert.ChipPicker
import local.filetoolbox.convert.OptionsPage
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobScope
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.JobStep
import local.filetoolbox.metadata.blank
import local.filetoolbox.metadata.blankMovieDetails
import local.filetoolbox.metadata.boxes
import local.filetoolbox.metadata.saveTemp
import local.filetoolbox.ui.Tool
import local.filetoolbox.ui.ToolAction

private const val FRAME_SIDE = 960
private const val THUMBNAIL_SIDE = 160
private const val THUMBNAIL_COUNT = 8
private const val MIN_CLIP_MS = 100L

private enum class CutMode(val label: String) {
    FAST("Fast (no quality loss)"),
    EXACT("Exact"),
}

private enum class VideoQuality(val label: String, val factor: Double) {
    ORIGINAL("Like the original", 1.0),
    SMALLER("Smaller file", 0.5),
}

private class VideoChanges(
    val startMs: Long,
    val endMs: Long?,
    val crop: Rect?,
    val fast: Boolean,
    val mute: Boolean,
    val bitrate: Int?,
)

object VideoEdit : ToolAction {
    override val tool = Tool.EDIT
    override val title = "Crop and trim video"
    override val summary = "Saved as MP4"
    override val types = listOf("video/*")
    override val multiple = false

    override fun accepts(file: InputFile) = file.isVideo

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        OptionsPage {
            WithVideo(files.first()) { video -> VideoForm(files.first(), video, run) }
        }
    }
}

@Composable
private fun VideoForm(file: InputFile, video: VideoReader, run: (JobSpec) -> Unit) {
    val context = LocalContext.current
    val clip = remember(video) { ClipState(video.durationMs) }
    var mode by remember(video) { mutableStateOf(CutMode.FAST) }
    var quality by remember(video) { mutableStateOf(VideoQuality.ORIGINAL) }
    var mute by remember(video) { mutableStateOf(false) }
    var keyFrame by remember(video) { mutableStateOf<Long?>(null) }
    val fast = mode == CutMode.FAST && !clip.isCropped

    LaunchedEffect(video, clip.start, fast) {
        keyFrame = null
        if (fast && clip.start > 0) {
            delay(200)
            keyFrame = withContext(Dispatchers.IO) {
                runCatching { keyFrameBefore(context, file.uri, clip.start * 1000) / 1000 }.getOrNull()
            }
        }
    }

    ClipEditor(file, video, clip, playFrom = keyFrame ?: clip.start, mute = mute)
    if (clip.isCropped) {
        Text("Cropping re-encodes the video, so the cut is exact.")
    } else {
        ChipPicker("Cut", CutMode.entries, mode, { it.label }) { mode = it }
        keyFrame?.let {
            Text("Fast cut uses keyframes Starts at ${formatTime(it)}.")
        }
    }
    if (!fast) {
        ChipPicker("Quality", VideoQuality.entries, quality, { it.label }) { quality = it }
        Text("You can do long/4k vids but expect to wait")
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = mute, onCheckedChange = { mute = it })
        Text("Remove sound")
    }
    Text("Excludes date / location.")

    Button(
        enabled = clip.isCropped || clip.isTrimmed || mute,
        onClick = {
            clip.playing = false
            val area = clip.crop.width * clip.crop.height
            val changes = VideoChanges(
                startMs = clip.start,
                endMs = clip.endIfTrimmed,
                crop = clip.crop.takeIf { clip.isCropped },
                fast = fast,
                mute = mute,
                bitrate = video.bitrate?.let {
                    (it * area * quality.factor).toInt().coerceIn(500_000, 100_000_000)
                },
            )
            run(videoJob(file, changes))
        },
    ) { Text("Save as a new copy") }
}

@Composable
internal fun WithVideo(file: InputFile, content: @Composable (VideoReader) -> Unit) {
    val context = LocalContext.current
    var video by remember(file) { mutableStateOf<Result<VideoReader>?>(null) }

    LaunchedEffect(file) {
        video = withContext(Dispatchers.IO) { runCatching { VideoReader(context, file.uri) } }
    }
    DisposableEffect(file) {
        onDispose {
            val reader = video?.getOrNull()
            thread { reader?.close() }
        }
    }
    if (video?.isFailure == true) Text("This phone can't play this format. Convert it to MP4 first.")
    video?.getOrNull()?.let { content(it) }
}

internal class ClipState(val durationMs: Long) {
    var start by mutableLongStateOf(0L)
    var end by mutableLongStateOf(durationMs)
    var shownTime by mutableLongStateOf(0L)
    var playing by mutableStateOf(false)
    var crop by mutableStateOf(FullFrame)
    var shape by mutableStateOf(CropShape.FREE)

    val isCropped: Boolean get() = crop != FullFrame
    val isTrimmed: Boolean get() = start > 0 || end < durationMs
    val endIfTrimmed: Long? get() = end.takeIf { it < durationMs }
}

@Composable
internal fun ClipEditor(file: InputFile, video: VideoReader, clip: ClipState, playFrom: Long, mute: Boolean) {
    var frame by remember(video) { mutableStateOf<ImageBitmap?>(null) }
    var failed by remember(video) { mutableStateOf(false) }

    LaunchedEffect(video, clip.shownTime) {
        delay(80)
        val loaded = withContext(Dispatchers.IO) { video.frame(clip.shownTime, FRAME_SIDE) }
        if (loaded != null) frame = loaded else failed = true
    }

    val image = frame
    if (image == null) {
        Text(if (failed) "This phone can't show this video. Convert it to MP4 first." else "Loading…")
        return
    }
    val imageRatio = image.width.toFloat() / image.height
    Box(
        modifier = Modifier.fillMaxWidth().height(340.dp).padding(16.dp),
        contentAlignment = Alignment.Center,
    ) {
        if (clip.playing) {
            ClipPlayer(file.uri, playFrom, clip.end, mute, Modifier.aspectRatio(imageRatio))
        } else {
            CropBox(image, clip.crop, clip.shape.ratio) { clip.crop = it }
        }
    }
    OutlinedButton(onClick = { clip.playing = !clip.playing }) {
        Text(if (clip.playing) "Stop" else "Play the clip")
    }

    Thumbnails(video)
    RangeSlider(
        value = clip.start.toFloat()..clip.end.toFloat(),
        onValueChange = { range ->
            val newStart = range.start.toLong()
            val newEnd = range.endInclusive.toLong()
            if (newEnd - newStart >= MIN_CLIP_MS) {
                clip.shownTime = if (newStart != clip.start) newStart else newEnd
                clip.start = newStart
                clip.end = newEnd
            }
        },
        valueRange = 0f..clip.durationMs.toFloat(),
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TimeField("Start", clip.start, 0L..(clip.end - MIN_CLIP_MS), Modifier.weight(1f)) {
            clip.start = it
            clip.shownTime = it
        }
        TimeField("End", clip.end, (clip.start + MIN_CLIP_MS)..clip.durationMs, Modifier.weight(1f)) {
            clip.end = it
            clip.shownTime = it
        }
    }
    ChipPicker("Crop shape", CropShape.entries, clip.shape, { it.label }) { picked ->
        clip.shape = picked
        clip.crop = picked.ratio?.let { centeredCrop(it, imageRatio) } ?: FullFrame
    }
}

private fun videoJob(file: InputFile, changes: VideoChanges) = JobSpec(
    title = "Edit ${file.name}",
    inputs = listOf(file.uri),
    steps = listOf(
        JobStep(file.name) {
            val output = tempFile(".mp4")
            if (changes.fast) {
                copyTracks(
                    uri = file.uri,
                    output = output,
                    startMs = changes.startMs,
                    endMs = changes.endMs,
                    keepVideo = true,
                    keepAudio = !changes.mute,
                )
            } else {
                transcode(
                    uri = file.uri,
                    output = output,
                    startMs = changes.startMs,
                    endMs = changes.endMs,
                    crop = changes.crop,
                    removeAudio = changes.mute,
                    videoBitrate = changes.bitrate,
                )
            }
            removeMovieDetails(output)
            saveTemp(output, "${file.baseName}.mp4", "video/mp4")
        }
    ),
)

@Composable
private fun Thumbnails(video: VideoReader) {
    val images = remember(video) { mutableStateListOf<ImageBitmap>() }
    LaunchedEffect(video) {
        images.clear()
        repeat(THUMBNAIL_COUNT) { index ->
            val time = video.durationMs * (2 * index + 1) / (2 * THUMBNAIL_COUNT)
            withContext(Dispatchers.IO) { video.frame(time, THUMBNAIL_SIDE) }?.let { images.add(it) }
        }
    }
    Row(Modifier.fillMaxWidth().height(48.dp)) {
        images.forEach {
            Image(
                bitmap = it,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
        }
    }
}

@Composable
private fun TimeField(
    label: String,
    value: Long,
    allowed: LongRange,
    modifier: Modifier,
    onChange: (Long) -> Unit,
) {
    var text by remember { mutableStateOf(formatTime(value)) }
    LaunchedEffect(value) {
        if (parseTime(text) != value) text = formatTime(value)
    }
    OutlinedTextField(
        value = text,
        onValueChange = { typed ->
            text = typed
            parseTime(typed)?.takeIf { it in allowed }?.let(onChange)
        },
        label = { Text(label) },
        isError = parseTime(text) != value,
        singleLine = true,
        modifier = modifier,
    )
}

@OptIn(UnstableApi::class)
@Composable
private fun ClipPlayer(uri: Uri, startMs: Long, endMs: Long, mute: Boolean, modifier: Modifier) {
    val context = LocalContext.current
    val player = remember {
        ExoPlayer.Builder(context).setUsePlatformDiagnostics(false).build().apply { repeatMode = Player.REPEAT_MODE_ONE }
    }
    LaunchedEffect(uri, startMs, endMs) {
        player.setMediaItem(clip(uri, startMs, endMs))
        player.prepare()
        player.play()
    }
    LaunchedEffect(mute) { player.volume = if (mute) 0f else 1f }
    DisposableEffect(Unit) { onDispose { player.release() } }
    AndroidView(
        factory = { TextureView(it).also { view -> player.setVideoTextureView(view) } },
        modifier = modifier,
    )
}

internal class VideoReader(context: Context, uri: Uri) : AutoCloseable {
    private val retriever = MediaMetadataRetriever().apply { setDataSource(context, uri) }
    private var closed = false

    val durationMs: Long = number(MediaMetadataRetriever.METADATA_KEY_DURATION)?.takeIf { it > MIN_CLIP_MS }
        ?: throw IOException("Unknown length")
    val bitrate: Long? = number(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.takeIf { it > 0 }

    private fun number(key: Int): Long? = retriever.extractMetadata(key)?.toLongOrNull()

    @Synchronized
    fun frame(timeMs: Long, side: Int): ImageBitmap? {
        if (closed) return null
        return runCatching {
            retriever.getScaledFrameAtTime(
                timeMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST, side, side,
            )?.asImageBitmap()
        }.getOrNull()
    }

    @Synchronized
    override fun close() {
        closed = true
        runCatching { retriever.release() }
    }
}

internal fun formatTime(ms: Long): String {
    val hours = ms / 3_600_000
    val minutes = ms / 60_000 % 60
    val seconds = String.format(Locale.ROOT, "%02d.%03d", ms / 1000 % 60, ms % 1000)
    return if (hours > 0) {
        String.format(Locale.ROOT, "%d:%02d:%s", hours, minutes, seconds)
    } else {
        "$minutes:$seconds"
    }
}

internal fun parseTime(text: String): Long? {
    val parts = text.trim().split(':')
    if (parts.size > 3) return null
    if (parts.any { part -> part.isEmpty() || part.any { it !in '0'..'9' && it != '.' } }) return null
    val seconds = parts.last().toDoubleOrNull() ?: return null
    val larger = parts.dropLast(1).map { it.toIntOrNull() ?: return null }
    val minutes = larger.fold(0L) { total, part -> total * 60 + part }
    return minutes * 60_000 + (seconds * 1000).roundToLong()
}

internal inline fun <T> withExtractor(context: Context, uri: Uri, block: (MediaExtractor) -> T): T {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(context, uri, null)
        return block(extractor)
    } finally {
        extractor.release()
    }
}

internal fun MediaExtractor.findTrack(prefix: String): Int? = (0 until trackCount).firstOrNull {
    getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith(prefix)
}

private fun keyFrameBefore(context: Context, uri: Uri, timeUs: Long): Long =
    withExtractor(context, uri) { extractor ->
        extractor.selectTrack(extractor.findTrack("video/") ?: throw IOException("No video found"))
        extractor.seekTo(timeUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        extractor.sampleTime.coerceAtLeast(0)
    }

internal suspend fun JobScope.copyTracks(
    uri: Uri,
    output: File,
    startMs: Long,
    endMs: Long?,
    keepVideo: Boolean,
    keepAudio: Boolean,
) {
    val startUs = if (keepVideo && startMs > 0) keyFrameBefore(context, uri, startMs * 1000) else startMs * 1000
    val endUs = endMs?.let { it * 1000 } ?: Long.MAX_VALUE

    withExtractor(context, uri) { extractor ->
        val tracks = listOfNotNull(
            if (keepVideo) extractor.findTrack("video/") else null,
            if (keepAudio) extractor.findTrack("audio/") else null,
        )
        val muxer = MediaMuxer(output.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            var lengthUs = 1L
            val muxerTracks = tracks.associateWith { track ->
                val format = extractor.getTrackFormat(track)
                if (format.containsKey(MediaFormat.KEY_ROTATION)) {
                    muxer.setOrientationHint(format.getInteger(MediaFormat.KEY_ROTATION))
                }
                if (format.containsKey(MediaFormat.KEY_DURATION)) {
                    lengthUs = maxOf(lengthUs, minOf(endUs, format.getLong(MediaFormat.KEY_DURATION)) - startUs)
                }
                extractor.selectTrack(track)
                muxer.addTrack(format)
            }
            muxer.start()
            if (startUs > 0) extractor.seekTo(startUs + 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            var buffer = ByteBuffer.allocateDirect(1024 * 1024)
            val info = MediaCodec.BufferInfo()
            val finished = mutableSetOf<Int>()
            while (finished.size < tracks.size) {
                currentCoroutineContext().ensureActive()
                val track = extractor.sampleTrackIndex
                if (track < 0) break
                val time = extractor.sampleTime
                if (time >= endUs) finished += track
                if (track !in finished && time >= startUs) {
                    if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0) {
                        throw IOException("This file is copy-protected")
                    }
                    if (extractor.sampleSize > buffer.capacity()) {
                        buffer = ByteBuffer.allocateDirect(extractor.sampleSize.toInt())
                    }
                    val size = extractor.readSampleData(buffer, 0)
                    val isKeyFrame = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                    info.set(0, size, time - startUs, if (isKeyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    muxer.writeSampleData(muxerTracks.getValue(track), buffer, info)
                    progress((time - startUs).toFloat() / lengthUs)
                }
                extractor.advance()
            }
            muxer.stop()
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalStateException) {
            throw cannotCopy(e)
        } catch (e: IllegalArgumentException) {
            throw cannotCopy(e)
        } finally {
            runCatching { muxer.release() }
        }
    }
}

private fun cannotCopy(cause: Exception) =
    IOException("Fail, try exact cut", cause)

@OptIn(UnstableApi::class)
internal suspend fun JobScope.transcode(
    uri: Uri,
    output: File,
    startMs: Long,
    endMs: Long?,
    crop: Rect? = null,
    removeVideo: Boolean = false,
    removeAudio: Boolean = false,
    videoBitrate: Int? = null,
) = withContext(Dispatchers.Main) {
    val effects: List<Effect> = listOfNotNull(
        crop?.let { Crop(it.left * 2 - 1, it.right * 2 - 1, 1 - it.bottom * 2, 1 - it.top * 2) }
    )
    val item = EditedMediaItem.Builder(clip(uri, startMs, endMs))
        .setRemoveVideo(removeVideo)
        .setRemoveAudio(removeAudio)
        .setEffects(Effects(emptyList(), effects))
        .build()

    val encoders = DefaultEncoderFactory.Builder(context)
    if (videoBitrate != null) {
        encoders.setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(videoBitrate).build())
    }
    val builder = Transformer.Builder(context)
        .setUsePlatformDiagnostics(false)
        .setEncoderFactory(encoders.build())
    if (removeVideo) builder.setAudioMimeType(MimeTypes.AUDIO_AAC)
    val transformer = builder.build()

    val ticker = launch {
        val holder = ProgressHolder()
        while (true) {
            delay(500)
            if (transformer.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                progress(holder.progress / 100f)
            }
        }
    }
    try {
        suspendCancellableCoroutine<Unit> { continuation ->
            transformer.addListener(
                object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                        if (continuation.isActive) continuation.resume(Unit)
                    }

                    override fun onError(
                        composition: Composition,
                        exportResult: ExportResult,
                        exportException: ExportException,
                    ) {
                        val message = "This phone couldn't process it (${exportException.errorCodeName})"
                        if (continuation.isActive) {
                            continuation.resumeWithException(IOException(message, exportException))
                        }
                    }
                }
            )
            transformer.start(item, output.path)
        }
    } catch (e: CancellationException) {
        transformer.cancel()
        throw e
    } finally {
        ticker.cancel()
    }
}

@OptIn(UnstableApi::class)
private fun clip(uri: Uri, startMs: Long, endMs: Long?): MediaItem {
    val range = MediaItem.ClippingConfiguration.Builder().setStartPositionMs(startMs)
    if (endMs != null) range.setEndPositionMs(endMs)
    return MediaItem.Builder().setUri(uri).setClippingConfiguration(range.build()).build()
}

internal fun removeMovieDetails(file: File) {
    RandomAccessFile(file, "rw").use { data ->
        for (box in data.boxes(0, data.length(), strict = false)) {
            when (box.type) {
                "moov" -> data.blankMovieDetails(box)
                "meta", "udta", "uuid" -> data.blank(box)
            }
        }
    }
}
