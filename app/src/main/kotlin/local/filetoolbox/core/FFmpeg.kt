package local.filetoolbox.core

import android.content.Context
import android.net.Uri
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.Level
import com.arthenica.ffmpegkit.LogRedirectionStrategy
import com.arthenica.ffmpegkit.ReturnCode
import java.io.IOException
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

class MediaStream(
    val type: String,
    val codec: String,
    val width: Int,
    val height: Int,
    val framesPerSecond: Double?,
    val sampleRate: Int?,
    val channels: Int,
    val isHdr: Boolean,
)

class MediaInfo(
    val container: String,
    val durationMs: Long,
    val bitrate: Long?,
    val streams: List<MediaStream>,
    val tags: Map<String, String>,
    val streamTags: Map<String, String>,
) {
    val video: MediaStream? get() = streams.firstOrNull { it.type == "video" }
    val audio: MediaStream? get() = streams.firstOrNull { it.type == "audio" }
}

private const val TONE_MAP = "zscale=t=linear:npl=100,format=gbrpf32le,zscale=p=bt709," +
    "tonemap=hable:desat=0,zscale=t=bt709:m=bt709:r=tv,format=yuv420p"

object FFmpeg {
    init {
        FFmpegKitConfig.setLogLevel(Level.AV_LOG_QUIET)
        FFmpegKitConfig.setLogRedirectionStrategy(LogRedirectionStrategy.NEVER_PRINT_LOGS)
    }

    fun input(context: Context, uri: Uri): String = FFmpegKitConfig.getSafParameterForRead(context, uri)

    fun forgetCommands() = FFmpegKitConfig.clearSessions()

    fun probe(context: Context, uri: Uri): MediaInfo? = probe(input(context, uri))

    fun probe(input: String): MediaInfo? {
        val session = FFprobeKit.getMediaInformation(input)
        forgetCommands()
        val info = session.getMediaInformation() ?: return null

        val tags = linkedMapOf<String, String>()
        val streamTags = linkedMapOf<String, String>()
        info.getTags()?.copyInto(tags)
        val streams = info.getStreams().mapIndexedNotNull { index, stream ->
            val json = stream.getAllProperties() ?: return@mapIndexedNotNull null
            json.optJSONObject("tags")?.copyInto(streamTags, "Track ${index + 1} ")
            if (json.optJSONObject("disposition")?.optInt("attached_pic") == 1) return@mapIndexedNotNull null
            MediaStream(
                type = json.optString("codec_type"),
                codec = json.optString("codec_name"),
                width = json.optInt("width"),
                height = json.optInt("height"),
                framesPerSecond = fraction(json.optString("avg_frame_rate")),
                sampleRate = json.optString("sample_rate").toIntOrNull(),
                channels = json.optInt("channels"),
                isHdr = json.optString("color_transfer") in setOf("smpte2084", "arib-std-b67"),
            )
        }
        return MediaInfo(
            container = info.getLongFormat() ?: info.getFormat().orEmpty(),
            durationMs = ((info.getDuration()?.toDoubleOrNull() ?: 0.0) * 1000).toLong(),
            bitrate = info.getBitrate()?.toLongOrNull(),
            streams = streams,
            tags = tags,
            streamTags = streamTags,
        )
    }

    private fun JSONObject.copyInto(tags: MutableMap<String, String>, prefix: String = "") {
        keys().forEach { key -> tags.putIfAbsent(prefix + key, optString(key)) }
    }

    private fun fraction(text: String): Double? {
        val top = text.substringBefore('/').toDoubleOrNull() ?: return null
        val bottom = text.substringAfter('/', "1").toDoubleOrNull() ?: return null
        return if (top > 0 && bottom > 0) top / bottom else null
    }
}

class FFmpegOutput(val bytes: Long, val frames: Int)

private val commandLock = Mutex()

private const val DISCARD = "/dev/null"

suspend fun JobScope.runFFmpeg(arguments: List<String>, lengthMs: Long, from: Float = 0f, to: Float = 1f) {
    execute(arguments) { timeMs ->
        if (lengthMs > 0) progress(from + (to - from) * (timeMs / lengthMs).toFloat().coerceIn(0f, 1f))
    }
}

suspend fun measureFFmpeg(arguments: List<String>, format: String): FFmpegOutput {
    val totals = execute(arguments + listOf("-f", format, DISCARD), waitForTotals = true) { }
    return totals ?: throw IOException("FFmpeg didn't report a size")
}

private suspend fun execute(
    arguments: List<String>,
    waitForTotals: Boolean = false,
    onTime: (Double) -> Unit,
): FFmpegOutput? = commandLock.withLock {
    FFmpeg.forgetCommands()
    val command = (listOf("-y", "-hide_banner", "-nostdin") + arguments).toTypedArray()
    try {
        val finished = suspendCancellableCoroutine<FFmpegSession> { continuation ->
            val session = FFmpegKit.executeWithArgumentsAsync(
                command,
                { finished -> if (continuation.isActive) continuation.resume(finished) },
                null,
                { statistics -> onTime(statistics.time) },
            )
            continuation.invokeOnCancellation { session.cancel() }
        }
        if (!ReturnCode.isSuccess(finished.getReturnCode())) throw IOException("FFmpeg couldn't process this file")
        if (waitForTotals) {
            finished.getAllStatistics().lastOrNull()?.let { FFmpegOutput(it.size, it.videoFrameNumber) }
        } else {
            null
        }
    } finally {
        FFmpeg.forgetCommands()
    }
}

suspend fun withToneMapping(isHdr: Boolean, block: suspend (String?) -> Unit) {
    if (!isHdr) return block(null)
    try {
        block(TONE_MAP)
    } catch (e: IOException) {
        block(null)
    }
}
