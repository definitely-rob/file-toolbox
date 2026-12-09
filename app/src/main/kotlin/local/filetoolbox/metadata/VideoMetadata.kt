package local.filetoolbox.metadata

import android.content.Context
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.filetoolbox.core.FFmpeg
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobScope
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.JobStep
import local.filetoolbox.core.MediaInfo
import local.filetoolbox.core.runFFmpeg
import local.filetoolbox.edit.formatTime

private const val RECORDING_GROUP = "recording"
private const val CONTAINER_GROUP = "container"
private const val RECORDED = "Recorded"
private const val LOCATION = "Location"
private const val SECONDS_1904_TO_1970 = 2_082_844_800L

private val mp4Types = setOf("video/mp4", "video/quicktime", "video/3gpp", "video/3gpp2", "video/x-m4v")
private val fixedTags = setOf(
    "encoder", "duration", "major_brand", "minor_version", "compatible_brands", "number_of_frames", "number_of_bytes",
)
private val usualTags = listOf(
    "title", "artist", "date", "comment", "description", "genre", "copyright", "creation_time",
)
private val containerTagName = Regex("[ -<>-~]+")
private val coordinates = Regex("""([+-]\d+(?:\.\d+)?)([+-]\d+(?:\.\d+)?).*""")
private val recordedPattern = Regex("""\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}""")
private val creationPattern = Regex("""\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(\.\d+)?Z""")

private class VideoDetails(
    val info: MediaInfo,
    val groups: List<MetaGroup>,
    val otherTags: List<Pair<String, String>>,
    val locationMayBeHidden: Boolean,
)

@Composable
internal fun VideoDetailsSection(file: InputFile, run: (JobSpec) -> Unit) {
    val context = LocalContext.current
    var loadCount by remember(file) { mutableIntStateOf(0) }
    var result by remember(file) { mutableStateOf<Result<VideoDetails?>?>(null) }

    LaunchedEffect(file, loadCount) {
        result = withContext(Dispatchers.IO) { runCatching { readVideo(context, file) } }
    }

    val loaded = result ?: return
    val details = loaded.getOrNull()
    if (details == null) {
        Text("Couldn't read details")
        return
    }
    DetailRows("Video", mediaRows(details.info))
    if (details.locationMayBeHidden) {
        HiddenLocation(file) { loadCount++ }
        Text("New copy may lose the hidden location.")
    }
    if (details.groups.isNotEmpty()) {
        MetadataEditor(details.groups) { edits -> run(editVideoJob(file, edits)) }
    }
    DetailRows("Other stored details (view only)", details.otherTags)
}

private fun isLocationTag(name: String): Boolean =
    listOf("location", "xyz", "gps").any { name.contains(it, ignoreCase = true) }

private fun readVideo(context: Context, file: InputFile): VideoDetails? {
    val original = unredactedUri(context, file.uri)
    val uri = original ?: file.uri
    val info = FFmpeg.probe(context, uri) ?: return null
    val hasLocation = (info.tags.keys + info.streamTags.keys).any(::isLocationTag)

    val groups: List<MetaGroup>
    val shownTags: Set<String>
    if (file.mimeType in mp4Types) {
        val tags = runCatching { readTags(context, uri) }.getOrNull()
        val location = editableLocation(info)
        val stored = tags.orEmpty().values.map { it.joinToString("\n") }.toSet()
        if (tags == null) {
            groups = emptyList()
            shownTags = emptySet()
        } else {
            groups = listOf(recordingGroup(info, location), tagGroup(tags, alwaysShowMain = false))
            shownTags = info.tags.filter { (key, value) ->
                key == "creation_time" || value in stored || (location != null && isLocationTag(key))
            }.keys
        }
    } else {
        groups = listOf(containerGroup(info))
        shownTags = info.tags.keys.filter { it.lowercase() !in fixedTags }.toSet()
    }

    return VideoDetails(
        info = info,
        groups = groups,
        otherTags = (info.tags - shownTags + info.streamTags)
            .map { (key, value) -> key to value.take(MAX_VALUE_LENGTH) },
        locationMayBeHidden = !hasLocation && original == null && servedByAndroid(file.uri),
    )
}

private fun recordedAt(info: MediaInfo): String =
    info.tags["creation_time"]?.take(19)?.replace('T', ' ').orEmpty()

private fun editableLocation(info: MediaInfo): String? {
    val others = (info.tags.keys + info.streamTags.keys).filter { isLocationTag(it) && !it.startsWith("location") }
    val match = info.tags["location"]?.let { coordinates.matchEntire(it.trim()) }
    if (others.isNotEmpty() || match == null) return null
    return "${match.groupValues[1].removePrefix("+")}, ${match.groupValues[2].removePrefix("+")}"
}

private fun recordingGroup(info: MediaInfo, location: String?) = MetaGroup(
    id = RECORDING_GROUP,
    title = "Recording",
    fields = listOfNotNull(
        MetaField(
            key = RECORDED,
            label = "Date recorded (UTC)",
            value = recordedAt(info),
            hint = "YYYY-MM-DD HH:MM:SS",
            problem = { if (movieTime(it) == null) "Example: 2026-12-08 14:30:00, from 1970 to 2039" else null },
        ),
        location?.let {
            MetaField(
                key = LOCATION,
                label = "Location (latitude, longitude)",
                value = it,
                problem = { text -> if (parseLocation(text) == null) "eg: 51.5007, -0.1246" else null },
            )
        },
    ),
)

private fun movieTime(value: String): Long? {
    if (!recordedPattern.matches(value)) return null
    val time = runCatching { LocalDateTime.parse(value.replace(' ', 'T')) }.getOrNull() ?: return null
    return if (time.year in 1970..2039) time.toEpochSecond(ZoneOffset.UTC) + SECONDS_1904_TO_1970 else null
}

private fun containerGroup(info: MediaInfo): MetaGroup {
    val editable = info.tags.filterKeys { it.lowercase() !in fixedTags }
    val present = editable.keys.map { it.lowercase() }
    return MetaGroup(
        id = CONTAINER_GROUP,
        title = "Tags",
        fields = editable.map { (key, value) -> containerField(key, value) },
        addable = usualTags.filter { it !in present }.map { containerField(it, "") },
        custom = { name ->
            val key = editable.keys.firstOrNull { it.equals(name, ignoreCase = true) } ?: name
            if (containerTagName.matches(key) && key.lowercase() !in fixedTags) containerField(key, "") else null
        },
    )
}

private fun containerField(key: String, value: String): MetaField {
    val isDate = key.equals("creation_time", ignoreCase = true)
    return MetaField(
        key = key,
        label = readableName(key),
        value = value,
        multiline = !isDate,
        problem = { if (isDate && !creationPattern.matches(it)) "Example: 2026-12-08T14:30:00Z" else null },
    )
}

private fun editVideoJob(file: InputFile, edits: MetaEdits) = JobSpec(
    title = "Edit details of ${file.name}",
    inputs = listOf(file.uri),
    steps = listOf(
        JobStep(file.name) {
            val containerEdits = edits.of(CONTAINER_GROUP)
            val edited = if (containerEdits.isEmpty()) tempCopy(file) else copyWithTags(file, containerEdits)
            if (edits.of(RECORDING_GROUP).isNotEmpty()) editRecording(edited, edits.of(RECORDING_GROUP))
            if (edits.of(TAG_GROUP).isNotEmpty()) editTags(edited, edits.of(TAG_GROUP))
            checkVideo(edited, edits)
            saveTemp(edited, file.name, file.mimeType)
        }
    ),
)

private suspend fun JobScope.copyWithTags(file: InputFile, edits: Map<String, String>): File {
    val uri = unredactedUri(context, file.uri) ?: file.uri
    val info = FFmpeg.probe(context, uri)
    val output = tempFile(".${file.extension.ifEmpty { "mkv" }}")
    runFFmpeg(
        listOf("-i", FFmpeg.input(context, uri), "-map", "0", "-c", "copy") +
            edits.flatMap { (key, value) -> listOf("-metadata", "$key=$value") } + output.path,
        info?.durationMs ?: 0,
    )
    return output
}

private fun editRecording(file: File, edits: Map<String, String>) {
    RandomAccessFile(file, "rw").use { data ->
        val movie = data.boxes(0, data.length(), strict = false).firstOrNull { it.type == "moov" }
            ?: throw IOException("This format isn't supported")
        edits[RECORDED]?.let { data.setMovieDates(movie, movieTime(it) ?: 0) }
        edits[LOCATION]?.let { data.setMovieLocation(movie, parseLocation(it)) }
    }
}

private fun RandomAccessFile.setMovieDates(parent: Box, time: Long) {
    for (box in boxes(parent.body, parent.end, strict = true)) {
        when (box.type) {
            "trak", "mdia" -> setMovieDates(box, time)
            "mvhd", "tkhd", "mdhd" -> {
                seek(box.body)
                val isLong = read() == 1
                seek(box.body + 4)
                repeat(2) { if (isLong) writeLong(time) else writeInt(time.toInt()) }
            }
        }
    }
}

private fun RandomAccessFile.setMovieLocation(movie: Box, location: Pair<Double, Double>?) {
    val details = boxes(movie.body, movie.end, strict = true)
        .filter { it.type == "udta" }
        .flatMap { boxes(it.body, it.end, strict = false) }
    val places = details.filter { it.type == "\u00A9xyz" }
    if (places.isEmpty()) throw IOException("This video's location can't be changed. Nothing was saved.")

    details.filter { it.type == "loci" }.forEach { blank(it) }
    for (box in places) {
        if (location == null) {
            blank(box)
            continue
        }
        seek(box.body)
        val length = readUnsignedShort()
        if (length !in 14..40 || box.body + 4 + length > box.end) {
            throw IOException("This video's location can't be changed. Nothing was saved.")
        }
        val first = (length - 10) / 2
        val second = length - 10 - first
        val format = "%+0${first + 4}.${first}f%+0${second + 5}.${second}f/"
        seek(box.body + 4)
        write(String.format(Locale.ROOT, format, location.first, location.second).toByteArray())
    }
}

private fun checkVideo(file: File, edits: MetaEdits) {
    val saved = FFmpeg.probe(file.path) ?: throw IOException("Copy didn't open. Nothing was saved.")
    val refused = edits.of(CONTAINER_GROUP).filterNot { (key, value) ->
        val kept = saved.tags.entries.firstOrNull { it.key.equals(key, ignoreCase = true) }?.value.orEmpty()
        val isDate = key.equals("creation_time", ignoreCase = true)
        sameText(kept, value) || (isDate && kept.isNotEmpty() && value.isNotBlank())
    }.map { (key, _) -> readableName(key) }.toMutableList()

    edits.of(RECORDING_GROUP)[RECORDED]?.let { if (recordedAt(saved) != it) refused += "Date recorded" }
    edits.of(RECORDING_GROUP)[LOCATION]?.let {
        if (it.isBlank() != (editableLocation(saved) == null)) refused += LOCATION
    }
    requireKept(refused)
}

internal fun mediaRows(info: MediaInfo): List<Pair<String, String>> = buildList {
    add("Format" to info.container)
    if (info.durationMs > 0) add("Length" to formatTime(info.durationMs))
    info.video?.let { video ->
        val rate = video.framesPerSecond?.let { String.format(Locale.ROOT, ", %.2f fps", it) }.orEmpty()
        val hdr = if (video.isHdr) ", HDR" else ""
        add("Picture" to "${video.width} × ${video.height}, ${video.codec.uppercase()}$rate$hdr")
    }
    info.audio?.let { audio ->
        val channels = when (audio.channels) {
            1 -> "mono"
            2 -> "stereo"
            else -> "${audio.channels} channels"
        }
        val rate = audio.sampleRate?.let { ", $it Hz" }.orEmpty()
        add("Sound" to "${audio.codec.uppercase()}, $channels$rate")
    }
    info.bitrate?.let { add("Bitrate" to "${it / 1000} kb/s") }
}

internal suspend fun JobScope.stripVideo(file: InputFile): File {
    val info = FFmpeg.probe(context, file.uri)
    val output = tempFile(".${file.extension.ifEmpty { "mkv" }}")
    runFFmpeg(
        listOf(
            "-i", FFmpeg.input(context, file.uri), "-map", "0:V", "-map", "0:a?", "-c", "copy",
            "-map_metadata", "-1", "-map_chapters", "-1", "-fflags", "+bitexact", output.path,
        ),
        info?.durationMs ?: 0,
    )
    return output
}
