package local.filetoolbox.convert

import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import java.io.File
import java.io.IOException
import local.filetoolbox.core.FFmpeg
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobScope
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.JobStep
import local.filetoolbox.core.MediaInfo
import local.filetoolbox.core.mimeTypeOf
import local.filetoolbox.core.runFFmpeg
import local.filetoolbox.core.withToneMapping
import local.filetoolbox.metadata.saveTemp
import local.filetoolbox.ui.Tool
import local.filetoolbox.ui.ToolAction

private enum class VideoFormat(
    val label: String,
    val extension: String,
    val copyableVideo: Set<String>,
    val copyableAudio: Set<String>,
) {
    MP4("MP4", "mp4", setOf("h264", "hevc", "av1", "mpeg4"), setOf("aac", "mp3")),
    MKV(
        "MKV", "mkv",
        setOf("h264", "hevc", "av1", "vp8", "vp9", "mpeg4", "mpeg2video", "mpeg1video"),
        setOf("aac", "mp3", "opus", "vorbis", "flac", "ac3", "eac3", "dts", "pcm_s16le"),
    ),
    MOV("MOV", "mov", setOf("h264", "hevc", "mpeg4"), setOf("aac", "mp3", "pcm_s16le")),
    WEBM("WebM", "webm", setOf("vp8", "vp9", "av1"), setOf("opus", "vorbis")),
    AVI("AVI", "avi", setOf("mpeg4"), setOf("mp3")),
}

private enum class MediaQuality(val label: String, val x264: Int, val vp9: Int, val mpeg4: Int) {
    HIGH("High", 18, 24, 2),
    MEDIUM("Medium", 23, 32, 4),
    SMALL("Small file", 28, 40, 7),
}

private enum class Resolution(val label: String, val shortSide: Int?) {
    ORIGINAL("Original", null),
    P1080("1080p", 1080),
    P720("720p", 720),
    P480("480p", 480),
}

private class VideoOptions(
    val format: VideoFormat,
    val quality: MediaQuality,
    val resolution: Resolution,
    val copyWhenPossible: Boolean,
)

object ConvertVideo : ToolAction {
    override val tool = Tool.CONVERT
    override val title = "Convert video"
    override val summary = "To MP4, MKV, MOV, WebM or AVI"
    override val types = listOf("video/*", "image/gif")

    override fun accepts(file: InputFile) = file.isVideo || file.mimeType == "image/gif"

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        var format by remember { mutableStateOf(VideoFormat.MP4) }
        var quality by remember { mutableStateOf(MediaQuality.MEDIUM) }
        var resolution by remember { mutableStateOf(Resolution.ORIGINAL) }
        var copy by remember { mutableStateOf(true) }

        OptionsPage {
            ChipPicker("Convert to", VideoFormat.entries, format, { it.label }) { format = it }
            ChipPicker("Resolution", Resolution.entries, resolution, { it.label }) { resolution = it }
            if (resolution == Resolution.ORIGINAL) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = copy, onCheckedChange = { copy = it })
                    Text("Try to not re-encode")
                }
            }
            ChipPicker("Quality when re-encoding", MediaQuality.entries, quality, { it.label }) { quality = it }
            Text("Slow for 4k // slowest for WebM")
            Text("Keeps one picture & sound track")
            Button(
                onClick = {
                    val options = VideoOptions(format, quality, resolution, copy && resolution == Resolution.ORIGINAL)
                    run(videoJob(files, options))
                }
            ) { Text(if (files.size == 1) "Convert" else "Convert ${files.size} videos") }
        }
    }

    private fun videoJob(files: List<InputFile>, options: VideoOptions) = JobSpec(
        title = "Convert to ${options.format.label}",
        inputs = files.map { it.uri },
        steps = files.map { file ->
            JobStep(file.name) {
                val info = FFmpeg.probe(context, file.uri)
                if (info?.video == null) throw IOException("No video found in this file")
                val output = tempFile(".${options.format.extension}")
                if (options.copyWhenPossible) {
                    try {
                        convertVideo(file, info, options, output, allowCopy = true)
                    } catch (e: IOException) {
                        convertVideo(file, info, options, output, allowCopy = false)
                    }
                } else {
                    convertVideo(file, info, options, output, allowCopy = false)
                }
                val name = "${file.baseName}.${options.format.extension}"
                saveTemp(output, name, mimeTypeOf(name))
            }
        },
    )
}

private suspend fun JobScope.convertVideo(
    file: InputFile,
    info: MediaInfo,
    options: VideoOptions,
    output: File,
    allowCopy: Boolean,
) {
    val video = info.video ?: return
    val copyVideo = allowCopy && video.codec in options.format.copyableVideo
    val copyAudio = allowCopy && info.audio?.codec in options.format.copyableAudio

    withToneMapping(video.isHdr && !copyVideo) { toneMap ->
        val arguments = buildList {
            addAll(listOf("-i", FFmpeg.input(context, file.uri)))
            addAll(listOf("-map", "0:V:0", "-map", "0:a:0?", "-map_metadata", "-1"))
            if (copyVideo) {
                addAll(listOf("-c:v", "copy"))
                if (video.codec == "hevc" && options.format != VideoFormat.MKV) addAll(listOf("-tag:v", "hvc1"))
            } else {
                val filters = listOfNotNull(scaleFilter(options.resolution.shortSide), toneMap)
                addAll(listOf("-vf", filters.joinToString(","), "-pix_fmt", "yuv420p"))
                addAll(videoEncoder(options.format, options.quality))
            }
            if (copyAudio) {
                addAll(listOf("-c:a", "copy"))
            } else {
                addAll(
                    when (options.format) {
                        VideoFormat.WEBM -> listOf("-c:a", "libopus", "-b:a", "160k", "-ac", "2")
                        VideoFormat.AVI -> listOf("-c:a", "libmp3lame", "-b:a", "192k", "-ac", "2")
                        else -> listOf("-c:a", "aac", "-b:a", "192k")
                    }
                )
            }
            if (options.format == VideoFormat.MP4 || options.format == VideoFormat.MOV) {
                addAll(listOf("-movflags", "+faststart"))
            }
            addAll(listOf("-fflags", "+bitexact", output.path))
        }
        runFFmpeg(arguments, info.durationMs)
    }
}

private fun videoEncoder(format: VideoFormat, quality: MediaQuality): List<String> = when (format) {
    VideoFormat.WEBM -> listOf(
        "-c:v", "libvpx-vp9", "-crf", "${quality.vp9}", "-b:v", "0",
        "-deadline", "realtime", "-cpu-used", "6", "-row-mt", "1",
    )
    VideoFormat.AVI -> listOf("-c:v", "mpeg4", "-q:v", "${quality.mpeg4}", "-fpsmax", "60")
    else -> listOf("-c:v", "libx264", "-preset", "veryfast", "-crf", "${quality.x264}")
}

private fun scaleFilter(shortSide: Int?): String {
    if (shortSide == null) return "scale=trunc(iw/2)*2:trunc(ih/2)*2"
    return "scale='if(gt(iw,ih),-2,trunc(min($shortSide,iw)/2)*2)':'if(gt(iw,ih),trunc(min($shortSide,ih)/2)*2,-2)'"
}

private enum class AudioFormat(val label: String, val extension: String, val encoder: String, val hasBitrate: Boolean) {
    MP3("MP3", "mp3", "libmp3lame", true),
    M4A("M4A", "m4a", "aac", true),
    OPUS("Opus", "opus", "libopus", true),
    OGG("Ogg", "ogg", "libvorbis", true),
    FLAC("FLAC", "flac", "flac", false),
    WAV("WAV", "wav", "pcm_s16le", false),
}

object ConvertAudio : ToolAction {
    override val tool = Tool.CONVERT
    override val title = "Convert audio"
    override val summary = "To MP3, M4A, Opus, Ogg, FLAC or WAV, from audio or video"
    override val types = listOf("audio/*", "application/ogg", "video/*")

    override fun accepts(file: InputFile) = file.isAudio || file.isVideo

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        var format by remember { mutableStateOf(AudioFormat.MP3) }
        var bitrate by remember { mutableStateOf(192) }

        OptionsPage {
            ChipPicker("Convert to", AudioFormat.entries, format, { it.label }) { format = it }
            if (format.hasBitrate) {
                ChipPicker("Quality", listOf(128, 192, 256, 320), bitrate, { "$it kb/s" }) { bitrate = it }
            }
            Text("Can't retain cover art")
            Button(onClick = { run(audioJob(files, format, bitrate)) }) {
                Text(if (files.size == 1) "Convert" else "Convert ${files.size} files")
            }
        }
    }

    private fun audioJob(files: List<InputFile>, format: AudioFormat, bitrate: Int) = JobSpec(
        title = "Convert to ${format.label}",
        inputs = files.map { it.uri },
        steps = files.map { file ->
            JobStep(file.name) {
                val info = FFmpeg.probe(context, file.uri)
                val audio = info?.audio ?: throw IOException("No sound found")
                val output = tempFile(".${format.extension}")
                val arguments = buildList {
                    addAll(listOf("-i", FFmpeg.input(context, file.uri), "-map", "0:a:0", "-c:a", format.encoder))
                    if (format.hasBitrate) {
                        val highest = if (format == AudioFormat.OPUS) 256 else 320
                        addAll(listOf("-b:a", "${minOf(bitrate, highest)}k"))
                        if (audio.channels > 2) addAll(listOf("-ac", "2"))
                    }
                    when {
                        file.isVideo -> addAll(listOf("-map_metadata", "-1"))
                        file.extension in setOf("ogg", "oga", "opus") -> addAll(listOf("-map_metadata", "0:s:a:0"))
                    }
                    addAll(listOf("-fflags", "+bitexact", output.path))
                }
                runFFmpeg(arguments, info.durationMs)
                val name = "${file.baseName}.${format.extension}"
                saveTemp(output, name, mimeTypeOf(name))
            }
        },
    )
}
