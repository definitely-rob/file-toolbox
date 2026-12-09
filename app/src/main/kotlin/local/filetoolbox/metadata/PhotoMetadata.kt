package local.filetoolbox.metadata

import android.Manifest
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.util.Locale
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.filetoolbox.convert.ImageFormat
import local.filetoolbox.convert.decodeImage
import local.filetoolbox.convert.encodeTo
import local.filetoolbox.convert.fitWithin
import local.filetoolbox.convert.flattenedFor
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobScope
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.JobStep
import local.filetoolbox.core.copyToCancellable

private const val JPG_QUALITY = 95
private const val CHECK_SIDE = 256
private const val MAX_JPG_XMP = 65_000
private const val PHOTO_GROUP = "photo"
private const val LOCATION_GROUP = "location"
private const val LOCATION = "Location"
private const val COMMENT_START = "ASCII\u0000\u0000\u0000"
private val datePattern = Regex("""\d{4}:\d{2}:\d{2} \d{2}:\d{2}:\d{2}""")
private val timePattern = Regex("""\d{2}:\d{2}:\d{2}""")
private val fractionPattern = Regex("""-?\d{1,10}/\d{1,10}""")
private val decimalPattern = Regex("""-?\d{1,10}(\.\d{1,12})?""")

private enum class ExifKind(val hint: String = "") {
    TEXT,
    COMMENT,
    DATE("YYYY:MM:DD HH:MM:SS"),
    TIME("HH:MM:SS, UTC"),
    FLAG("0 or 1"),
    ROTATION("1 to 8. 1 is upright"),
    SHORT,
    LONG,
    RATIO("Like 0.5 or 1/120"),
    SIGNED_RATIO("Like -0.5 or 1/3"),
}

private class ExifField(val tag: String, val kind: ExifKind, val label: String = readableName(tag))

private val photoFields = listOf(
    ExifField(ExifInterface.TAG_DATETIME_ORIGINAL, ExifKind.DATE, "Date taken"),
    ExifField(ExifInterface.TAG_IMAGE_DESCRIPTION, ExifKind.TEXT, "Description"),
    ExifField(ExifInterface.TAG_ARTIST, ExifKind.TEXT, "Artist"),
    ExifField(ExifInterface.TAG_COPYRIGHT, ExifKind.TEXT, "Copyright"),
    ExifField(ExifInterface.TAG_MAKE, ExifKind.TEXT, "Camera make"),
    ExifField(ExifInterface.TAG_MODEL, ExifKind.TEXT, "Camera model"),
    ExifField(ExifInterface.TAG_USER_COMMENT, ExifKind.COMMENT, "Comment"),
    ExifField(ExifInterface.TAG_ORIENTATION, ExifKind.ROTATION, "Rotation"),
    ExifField(ExifInterface.TAG_CAMERA_OWNER_NAME, ExifKind.TEXT, "Camera owner"),
    ExifField(ExifInterface.TAG_BODY_SERIAL_NUMBER, ExifKind.TEXT, "Camera serial number"),
    ExifField(ExifInterface.TAG_LENS_MAKE, ExifKind.TEXT, "Lens make"),
    ExifField(ExifInterface.TAG_LENS_MODEL, ExifKind.TEXT, "Lens model"),
    ExifField(ExifInterface.TAG_LENS_SPECIFICATION, ExifKind.RATIO, "Lens zoom and aperture range"),
    ExifField(ExifInterface.TAG_SOFTWARE, ExifKind.TEXT, "Software"),
    ExifField(ExifInterface.TAG_DATETIME, ExifKind.DATE, "Last changed"),
    ExifField(ExifInterface.TAG_DATETIME_DIGITIZED, ExifKind.DATE, "Date digitized"),
    ExifField(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, ExifKind.TEXT, "Time zone, date taken"),
    ExifField(ExifInterface.TAG_OFFSET_TIME, ExifKind.TEXT, "Time zone, last changed"),
    ExifField(ExifInterface.TAG_OFFSET_TIME_DIGITIZED, ExifKind.TEXT, "Time zone, date digitized"),
    ExifField(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, ExifKind.TEXT, "Fraction of a second, date taken"),
    ExifField(ExifInterface.TAG_SUBSEC_TIME, ExifKind.TEXT, "Fraction of a second, last changed"),
    ExifField(ExifInterface.TAG_SUBSEC_TIME_DIGITIZED, ExifKind.TEXT, "Fraction of a second, date digitized"),
    ExifField(ExifInterface.TAG_IMAGE_UNIQUE_ID, ExifKind.TEXT, "Unique ID"),
    ExifField(ExifInterface.TAG_EXPOSURE_TIME, ExifKind.RATIO, "Exposure time"),
    ExifField(ExifInterface.TAG_F_NUMBER, ExifKind.RATIO, "Aperture"),
    ExifField(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, ExifKind.SHORT, "ISO"),
    ExifField(ExifInterface.TAG_FOCAL_LENGTH, ExifKind.RATIO, "Focal length"),
    ExifField(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, ExifKind.SHORT, "Focal length (35 mm)"),
    ExifField(ExifInterface.TAG_FLASH, ExifKind.SHORT, "Flash"),
    ExifField(ExifInterface.TAG_WHITE_BALANCE, ExifKind.SHORT, "White balance"),
    ExifField(ExifInterface.TAG_METERING_MODE, ExifKind.SHORT, "Metering mode"),
    ExifField(ExifInterface.TAG_EXPOSURE_PROGRAM, ExifKind.SHORT, "Exposure program"),
    ExifField(ExifInterface.TAG_EXPOSURE_MODE, ExifKind.SHORT, "Exposure mode"),
    ExifField(ExifInterface.TAG_EXPOSURE_BIAS_VALUE, ExifKind.SIGNED_RATIO, "Exposure compensation"),
    ExifField(ExifInterface.TAG_EXPOSURE_INDEX, ExifKind.RATIO),
    ExifField(ExifInterface.TAG_SHUTTER_SPEED_VALUE, ExifKind.SIGNED_RATIO),
    ExifField(ExifInterface.TAG_APERTURE_VALUE, ExifKind.RATIO),
    ExifField(ExifInterface.TAG_MAX_APERTURE_VALUE, ExifKind.RATIO),
    ExifField(ExifInterface.TAG_BRIGHTNESS_VALUE, ExifKind.SIGNED_RATIO),
    ExifField(ExifInterface.TAG_LIGHT_SOURCE, ExifKind.SHORT),
    ExifField(ExifInterface.TAG_SENSITIVITY_TYPE, ExifKind.SHORT),
    ExifField(ExifInterface.TAG_STANDARD_OUTPUT_SENSITIVITY, ExifKind.LONG),
    ExifField(ExifInterface.TAG_RECOMMENDED_EXPOSURE_INDEX, ExifKind.LONG),
    ExifField(ExifInterface.TAG_ISO_SPEED, ExifKind.LONG, "ISO speed"),
    ExifField(ExifInterface.TAG_ISO_SPEED_LATITUDE_YYY, ExifKind.LONG, "ISO speed latitude yyy"),
    ExifField(ExifInterface.TAG_ISO_SPEED_LATITUDE_ZZZ, ExifKind.LONG, "ISO speed latitude zzz"),
    ExifField(ExifInterface.TAG_SPECTRAL_SENSITIVITY, ExifKind.TEXT),
    ExifField(ExifInterface.TAG_SUBJECT_DISTANCE, ExifKind.RATIO),
    ExifField(ExifInterface.TAG_SUBJECT_DISTANCE_RANGE, ExifKind.SHORT),
    ExifField(ExifInterface.TAG_SUBJECT_AREA, ExifKind.SHORT),
    ExifField(ExifInterface.TAG_SUBJECT_LOCATION, ExifKind.SHORT, "Subject position in the picture"),
    ExifField(ExifInterface.TAG_SCENE_CAPTURE_TYPE, ExifKind.SHORT),
    ExifField(ExifInterface.TAG_SENSING_METHOD, ExifKind.SHORT),
    ExifField(ExifInterface.TAG_CUSTOM_RENDERED, ExifKind.SHORT),
    ExifField(ExifInterface.TAG_DIGITAL_ZOOM_RATIO, ExifKind.RATIO),
    ExifField(ExifInterface.TAG_GAIN_CONTROL, ExifKind.SHORT),
    ExifField(ExifInterface.TAG_CONTRAST, ExifKind.SHORT),
    ExifField(ExifInterface.TAG_SATURATION, ExifKind.SHORT),
    ExifField(ExifInterface.TAG_SHARPNESS, ExifKind.SHORT),
    ExifField(ExifInterface.TAG_FLASH_ENERGY, ExifKind.RATIO),
    ExifField(ExifInterface.TAG_FOCAL_PLANE_X_RESOLUTION, ExifKind.RATIO),
    ExifField(ExifInterface.TAG_FOCAL_PLANE_Y_RESOLUTION, ExifKind.RATIO),
    ExifField(ExifInterface.TAG_FOCAL_PLANE_RESOLUTION_UNIT, ExifKind.SHORT),
    ExifField(ExifInterface.TAG_RELATED_SOUND_FILE, ExifKind.TEXT),
    ExifField(ExifInterface.TAG_GAMMA, ExifKind.RATIO),
    ExifField(ExifInterface.TAG_X_RESOLUTION, ExifKind.RATIO),
    ExifField(ExifInterface.TAG_Y_RESOLUTION, ExifKind.RATIO),
    ExifField(ExifInterface.TAG_RESOLUTION_UNIT, ExifKind.SHORT),
)

private val locationFields = listOf(
    ExifField(ExifInterface.TAG_GPS_ALTITUDE, ExifKind.RATIO, "Altitude in metres"),
    ExifField(ExifInterface.TAG_GPS_ALTITUDE_REF, ExifKind.FLAG, "Below sea level"),
    ExifField(ExifInterface.TAG_GPS_DATESTAMP, ExifKind.TEXT, "GPS date"),
    ExifField(ExifInterface.TAG_GPS_TIMESTAMP, ExifKind.TIME, "GPS time"),
    ExifField(ExifInterface.TAG_GPS_IMG_DIRECTION, ExifKind.RATIO, "Camera direction"),
    ExifField(ExifInterface.TAG_GPS_IMG_DIRECTION_REF, ExifKind.TEXT, "Camera direction type (T or M)"),
    ExifField(ExifInterface.TAG_GPS_SPEED, ExifKind.RATIO, "Speed"),
    ExifField(ExifInterface.TAG_GPS_SPEED_REF, ExifKind.TEXT, "Speed unit (K, M or N)"),
    ExifField(ExifInterface.TAG_GPS_TRACK, ExifKind.RATIO, "Movement direction"),
    ExifField(ExifInterface.TAG_GPS_TRACK_REF, ExifKind.TEXT, "Movement direction type (T or M)"),
    ExifField(ExifInterface.TAG_GPS_H_POSITIONING_ERROR, ExifKind.RATIO, "Accuracy in metres"),
    ExifField(ExifInterface.TAG_GPS_PROCESSING_METHOD, ExifKind.COMMENT, "Positioning method"),
    ExifField(ExifInterface.TAG_GPS_AREA_INFORMATION, ExifKind.COMMENT, "Area"),
    ExifField(ExifInterface.TAG_GPS_SATELLITES, ExifKind.TEXT, "Satellites"),
    ExifField(ExifInterface.TAG_GPS_STATUS, ExifKind.TEXT, "GPS status"),
    ExifField(ExifInterface.TAG_GPS_MEASURE_MODE, ExifKind.TEXT, "GPS measure mode"),
    ExifField(ExifInterface.TAG_GPS_DOP, ExifKind.RATIO, "GPS precision"),
    ExifField(ExifInterface.TAG_GPS_MAP_DATUM, ExifKind.TEXT, "Map datum"),
    ExifField(ExifInterface.TAG_GPS_DIFFERENTIAL, ExifKind.SHORT, "Differential correction"),
    ExifField(ExifInterface.TAG_GPS_DEST_LATITUDE, ExifKind.RATIO, "Subject latitude"),
    ExifField(ExifInterface.TAG_GPS_DEST_LATITUDE_REF, ExifKind.TEXT, "Subject latitude (N or S)"),
    ExifField(ExifInterface.TAG_GPS_DEST_LONGITUDE, ExifKind.RATIO, "Subject longitude"),
    ExifField(ExifInterface.TAG_GPS_DEST_LONGITUDE_REF, ExifKind.TEXT, "Subject longitude (E or W)"),
    ExifField(ExifInterface.TAG_GPS_DEST_BEARING, ExifKind.RATIO, "Subject bearing"),
    ExifField(ExifInterface.TAG_GPS_DEST_BEARING_REF, ExifKind.TEXT, "Subject bearing type (T or M)"),
    ExifField(ExifInterface.TAG_GPS_DEST_DISTANCE, ExifKind.RATIO, "Subject distance (GPS)"),
    ExifField(ExifInterface.TAG_GPS_DEST_DISTANCE_REF, ExifKind.TEXT, "Subject distance unit (K, M or N)"),
)

private val mainTags = photoFields.take(6).map { it.tag }.toSet()

private val lockedTags = listOf(
    ExifInterface.TAG_IMAGE_WIDTH,
    ExifInterface.TAG_IMAGE_LENGTH,
    ExifInterface.TAG_PIXEL_X_DIMENSION,
    ExifInterface.TAG_PIXEL_Y_DIMENSION,
    ExifInterface.TAG_BITS_PER_SAMPLE,
    ExifInterface.TAG_COMPRESSION,
    ExifInterface.TAG_COMPRESSED_BITS_PER_PIXEL,
    ExifInterface.TAG_COLOR_SPACE,
    ExifInterface.TAG_Y_CB_CR_POSITIONING,
    ExifInterface.TAG_Y_CB_CR_SUB_SAMPLING,
    ExifInterface.TAG_EXIF_VERSION,
    ExifInterface.TAG_FLASHPIX_VERSION,
    ExifInterface.TAG_INTEROPERABILITY_INDEX,
    ExifInterface.TAG_DNG_VERSION,
)

private val tagsWithDefaults = setOf(ExifInterface.TAG_ORIENTATION, ExifInterface.TAG_LIGHT_SOURCE)

private val locationTags = listOf(
    ExifInterface.TAG_GPS_VERSION_ID,
    ExifInterface.TAG_GPS_LATITUDE_REF,
    ExifInterface.TAG_GPS_LATITUDE,
    ExifInterface.TAG_GPS_LONGITUDE_REF,
    ExifInterface.TAG_GPS_LONGITUDE,
    ExifInterface.TAG_GPS_ALTITUDE_REF,
    ExifInterface.TAG_GPS_ALTITUDE,
    ExifInterface.TAG_GPS_TIMESTAMP,
    ExifInterface.TAG_GPS_SATELLITES,
    ExifInterface.TAG_GPS_STATUS,
    ExifInterface.TAG_GPS_MEASURE_MODE,
    ExifInterface.TAG_GPS_DOP,
    ExifInterface.TAG_GPS_SPEED_REF,
    ExifInterface.TAG_GPS_SPEED,
    ExifInterface.TAG_GPS_TRACK_REF,
    ExifInterface.TAG_GPS_TRACK,
    ExifInterface.TAG_GPS_IMG_DIRECTION_REF,
    ExifInterface.TAG_GPS_IMG_DIRECTION,
    ExifInterface.TAG_GPS_MAP_DATUM,
    ExifInterface.TAG_GPS_DEST_LATITUDE_REF,
    ExifInterface.TAG_GPS_DEST_LATITUDE,
    ExifInterface.TAG_GPS_DEST_LONGITUDE_REF,
    ExifInterface.TAG_GPS_DEST_LONGITUDE,
    ExifInterface.TAG_GPS_DEST_BEARING_REF,
    ExifInterface.TAG_GPS_DEST_BEARING,
    ExifInterface.TAG_GPS_DEST_DISTANCE_REF,
    ExifInterface.TAG_GPS_DEST_DISTANCE,
    ExifInterface.TAG_GPS_PROCESSING_METHOD,
    ExifInterface.TAG_GPS_AREA_INFORMATION,
    ExifInterface.TAG_GPS_DATESTAMP,
    ExifInterface.TAG_GPS_DIFFERENTIAL,
    ExifInterface.TAG_GPS_H_POSITIONING_ERROR,
)

private class PhotoDetails(
    val groups: List<MetaGroup>,
    val hasLocation: Boolean,
    val locationMayBeHidden: Boolean,
)

@Composable
internal fun PhotoDetailsSection(file: InputFile, run: (JobSpec) -> Unit) {
    val context = LocalContext.current
    var loadCount by remember(file) { mutableIntStateOf(0) }
    var result by remember(file) { mutableStateOf<Result<PhotoDetails>?>(null) }

    LaunchedEffect(file, loadCount) {
        result = withContext(Dispatchers.IO) { runCatching { readDetails(context, file.uri) } }
    }

    if (result?.isFailure == true) Text("Couldn't read metadata")
    val details = result?.getOrNull() ?: return
    if (details.locationMayBeHidden) {
        HiddenLocation(file) { loadCount++ }
        Text("New copy may lose the hidden location.")
    }
    if (!canWriteExif(file)) Text("Can't edit, have to convert to JPG")
    MetadataEditor(details.groups) { edits -> run(editJob(file, edits, details.hasLocation)) }
}

@Composable
internal fun HiddenLocation(file: InputFile, onAnswer: () -> Unit) {
    var asked by remember(file) { mutableStateOf(false) }
    val permissions = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        asked = true
        onAnswer()
    }
    if (asked) {
        Text("Location unknown. Android isn't sharing it for this file.")
    } else {
        Text("Location unknown. Android may hide it without photos access.")
        OutlinedButton(onClick = { permissions.launch(locationPermissions(file.isVideo)) }) {
            Text("Show location")
        }
    }
}

@Composable
internal fun DetailRows(title: String, items: List<Pair<String, String>>) {
    if (items.isEmpty()) return
    Text(title, style = MaterialTheme.typography.titleMedium)
    SelectionContainer {
        Column {
            items.forEach { (label, value) -> Text("$label: $value") }
        }
    }
}

private fun problemWith(kind: ExifKind, value: String): String? = when (kind) {
    ExifKind.TEXT, ExifKind.COMMENT -> if (value.all { it.code in 32..126 }) null else "Only standard english chars"
    ExifKind.DATE -> if (datePattern.matches(value)) null else "Example: 2026:12:08 14:30:00"
    ExifKind.TIME -> if (timePattern.matches(value)) null else "Example: 14:30:00"
    ExifKind.FLAG -> if (value == "0" || value == "1") null else "0 or 1"
    ExifKind.ROTATION -> if (value.length == 1 && value[0] in '1'..'8') null else "1 to 8"
    ExifKind.SHORT -> if (isWhole(value, 65_535)) null else "Whole numbers up to 65535"
    ExifKind.LONG -> if (isWhole(value, Int.MAX_VALUE)) null else "Whole numbers only"
    ExifKind.RATIO -> if (toFractions(value)?.contains('-') == false) null else "Example: 0.5 or 1/120"
    ExifKind.SIGNED_RATIO -> if (toFractions(value) != null) null else "Example: -0.5 or 1/3"
}

private fun isWhole(value: String, max: Int): Boolean = value.split(',').all { part ->
    val text = part.trim()
    text.isNotEmpty() && text.all { it in '0'..'9' } && text.toIntOrNull()?.let { it <= max } == true
}

private fun toFractions(value: String): String? {
    val parts = value.split(',').map { toFraction(it.trim()) ?: return null }
    return parts.joinToString(",")
}

private fun toFraction(text: String): String? {
    val (top, bottom) = if (fractionPattern.matches(text)) {
        BigDecimal(text.substringBefore('/')) to BigDecimal(text.substringAfter('/'))
    } else {
        if (!decimalPattern.matches(text)) return null
        val number = BigDecimal(text)
        val rounded = number.setScale(number.scale().coerceIn(0, 6), RoundingMode.HALF_UP)
        BigDecimal(rounded.unscaledValue()) to BigDecimal.TEN.pow(rounded.scale())
    }
    val max = BigDecimal(Int.MAX_VALUE)
    if (top.abs() > max || bottom > max || bottom.signum() == 0) return null
    return "${top.toPlainString()}/${bottom.toPlainString()}"
}

private fun fromFractions(value: String): String = value.split(',').joinToString(", ") { part ->
    val top = part.substringBefore('/').trim().toBigDecimalOrNull()
    val bottom = part.substringAfter('/', "1").trim().toBigDecimalOrNull()
    if (top == null || bottom == null || bottom.signum() == 0) {
        part
    } else {
        top.divide(bottom, MathContext(6)).stripTrailingZeros().toPlainString()
    }
}

private fun encoded(kind: ExifKind, value: String): String? = when {
    value.isBlank() -> null
    kind == ExifKind.COMMENT -> COMMENT_START + value
    kind == ExifKind.SHORT || kind == ExifKind.LONG -> value.split(',').joinToString(",") { it.trim() }
    kind == ExifKind.RATIO || kind == ExifKind.SIGNED_RATIO -> toFractions(value)
    else -> value
}

private fun ExifInterface.read(field: ExifField): String {
    val value = getAttribute(field.tag)?.trim('\u0000', ' ').orEmpty()
    return when {
        value == "0" && field.tag in tagsWithDefaults -> ""
        value.isNotEmpty() && (field.kind == ExifKind.RATIO || field.kind == ExifKind.SIGNED_RATIO) ->
            fromFractions(value)
        else -> value
    }
}

private fun isKept(field: ExifField, wanted: String, saved: String): Boolean = when {
    wanted.isBlank() -> saved.isBlank() || field.tag == ExifInterface.TAG_DATETIME
    wanted == "0" && field.tag in tagsWithDefaults -> saved.isBlank()
    field.kind == ExifKind.RATIO || field.kind == ExifKind.SIGNED_RATIO -> {
        val first = toFractions(wanted)?.let(::fromFractions)
        val (a, b) = listOf(first.orEmpty(), saved).map { text -> text.split(',').map { it.trim().toDoubleOrNull() } }
        a.size == b.size && a.zip(b).all { (x, y) ->
            x != null && y != null && abs(x - y) <= 0.0001 * maxOf(abs(x), abs(y))
        }
    }
    field.kind == ExifKind.SHORT || field.kind == ExifKind.LONG ->
        wanted.split(',').map { it.trim().toLongOrNull() } == saved.split(',').map { it.trim().toLongOrNull() }
    else -> wanted.trim() == saved.trim()
}

internal fun parseLocation(text: String): Pair<Double, Double>? {
    val parts = text.split(',').map { it.trim().toDoubleOrNull() }
    val latitude = parts.getOrNull(0) ?: return null
    val longitude = parts.getOrNull(1) ?: return null
    val valid = parts.size == 2 && latitude in -90.0..90.0 && longitude in -180.0..180.0
    return if (valid) latitude to longitude else null
}

private fun locationPermissions(video: Boolean): Array<String> = arrayOf(
    when {
        Build.VERSION.SDK_INT < 33 -> Manifest.permission.READ_EXTERNAL_STORAGE
        video -> Manifest.permission.READ_MEDIA_VIDEO
        else -> Manifest.permission.READ_MEDIA_IMAGES
    },
    Manifest.permission.ACCESS_MEDIA_LOCATION,
)

private fun readDetails(context: Context, uri: Uri): PhotoDetails {
    val original = openUnredacted(context, uri)
    val exif = (original ?: openPlain(context, uri)).use { ExifInterface(it) }
    val location = exif.latLong
        ?.let { String.format(Locale.ROOT, "%.6f, %.6f", it[0], it[1]) }
        .orEmpty()

    val unreadable = mutableListOf<Pair<String, String>>()
    val xmp = runCatching { Xmp(exif.getAttributeBytes(ExifInterface.TAG_XMP)).group() }
        .onFailure { unreadable += "XMP" to "Couldn't be read" }
    val iptc = runCatching {
        (openUnredacted(context, uri) ?: openPlain(context, uri)).use { Iptc.read(it)?.group() }
    }.onFailure { unreadable += "IPTC" to "Couldn't be read" }

    return PhotoDetails(
        groups = listOfNotNull(
            photoGroup(exif, unreadable),
            locationGroup(exif, location),
            xmp.getOrNull(),
            iptc.getOrNull(),
        ),
        hasLocation = location.isNotEmpty(),
        locationMayBeHidden = location.isEmpty() && original == null && servedByAndroid(uri),
    )
}

private fun ExifField.toField(value: String) =
    MetaField(tag, label, value, hint = kind.hint, problem = { problemWith(kind, it) })

private fun photoGroup(exif: ExifInterface, extraRows: List<Pair<String, String>>): MetaGroup {
    val all = photoFields.map { it.toField(exif.read(it)) }
    val (shown, missing) = all.partition { it.value.isNotEmpty() || it.key in mainTags }
    val locked = lockedTags.mapNotNull { tag ->
        val value = exif.getAttribute(tag)?.trim('\u0000', ' ')
        if (value.isNullOrEmpty() || value == "0") null else readableName(tag) to value.take(MAX_VALUE_LENGTH)
    }
    val makerNote = if (exif.hasAttribute(ExifInterface.TAG_MAKER_NOTE)) {
        listOf("Camera maker notes" to "Present")
    } else {
        emptyList()
    }
    return MetaGroup(PHOTO_GROUP, "Photo", shown, locked + makerNote + extraRows, missing)
}

private fun locationGroup(exif: ExifInterface, location: String): MetaGroup {
    val main = MetaField(
        key = LOCATION,
        label = "Location (latitude, longitude)",
        value = location,
        hint = "Clears old location's other details",
        problem = { if (parseLocation(it) == null) "eg: 51.5007, -0.1246" else null },
    )
    val (shown, missing) = locationFields.map { it.toField(exif.read(it)) }.partition { it.value.isNotEmpty() }
    return MetaGroup(LOCATION_GROUP, "Location", listOf(main) + shown, addable = missing)
}

private fun canWriteExif(file: InputFile) =
    file.mimeType in setOf("image/jpeg", "image/png", "image/webp")

private fun editJob(file: InputFile, edits: MetaEdits, hadLocation: Boolean) = JobSpec(
    title = "Edit details of ${file.name}",
    inputs = listOf(file.uri),
    steps = listOf(
        JobStep(file.name) {
            val original = tempCopy(file)
            val keepsFormat = canWriteExif(file)
            val start = if (keepsFormat) original else jpgWithDetails(file, original)

            val newLocation = edits.of(LOCATION_GROUP)[LOCATION]
            val dropsPlaces = newLocation != null && hadLocation
            if (edits.keys.any { it != IPTC_GROUP }) editExifAndXmp(start, edits, newLocation, dropsPlaces)
            val edited = editIptc(start, edits.of(IPTC_GROUP), dropsPlaces)

            requireKept(refusedEdits(edited, edits, newLocation))
            try {
                decodeImage(context, Uri.fromFile(edited)) { it.fitWithin(CHECK_SIDE) }
            } catch (e: IOException) {
                throw IOException("Copy didn't open. Nothing was saved.", e)
            }

            val name = if (keepsFormat) file.name else "${file.baseName}.jpg"
            saveTemp(edited, name, if (keepsFormat) file.mimeType else "image/jpeg")
        }
    ),
)

private fun editExifAndXmp(file: File, edits: MetaEdits, newLocation: String?, dropsPlaces: Boolean) {
    val exif = ExifInterface(file)
    if (newLocation != null) {
        locationTags.forEach { exif.setAttribute(it, null) }
        parseLocation(newLocation)?.let { (latitude, longitude) -> exif.setLatLong(latitude, longitude) }
    }
    exifEdits(edits).forEach { (field, value) -> exif.setAttribute(field.tag, encoded(field.kind, value)) }

    val xmpEdits = edits.of(XMP_GROUP)
    val oldXmp = exif.getAttributeBytes(ExifInterface.TAG_XMP)
    if (xmpEdits.isNotEmpty() || (newLocation != null && oldXmp != null)) {
        val xmp = runCatching { Xmp(oldXmp) }.getOrNull()
        if (xmp == null) {
            exif.setAttribute(ExifInterface.TAG_XMP, null)
        } else {
            val lostLocation = newLocation != null && xmp.removeLocation(dropsPlaces)
            xmpEdits.forEach { (key, value) -> xmp.set(key, value) }
            if (lostLocation || xmpEdits.isNotEmpty()) exif.replaceXmp(xmp, isJpg(file))
        }
    }
    exif.saveAttributes()
}

private fun isJpg(file: File): Boolean = file.inputStream().use { it.read() == 0xFF && it.read() == 0xD8 }

private fun ExifInterface.replaceXmp(xmp: Xmp, isJpg: Boolean) {
    val packet = xmp.toPacket()
    if (isJpg && packet.length > MAX_JPG_XMP) throw IOException("Too much XMP text to fit. Nothing was saved.")
    setAttribute(ExifInterface.TAG_XMP, null)
    setAttribute(ExifInterface.TAG_XMP, packet)
}

private fun exifEdits(edits: MetaEdits): List<Pair<ExifField, String>> {
    val values = edits.of(PHOTO_GROUP) + edits.of(LOCATION_GROUP)
    return (photoFields + locationFields).mapNotNull { field -> values[field.tag]?.let { field to it } }
}

private fun JobScope.editIptc(file: File, edits: Map<String, String>, dropsPlaces: Boolean): File {
    if (edits.isEmpty() && !dropsPlaces) return file
    val read = runCatching { file.inputStream().use { Iptc.read(it) } }
    val iptc = (if (edits.isEmpty()) read.getOrNull() else read.getOrThrow()) ?: return file
    val lostPlaces = dropsPlaces && iptc.removePlaceNames()
    if (edits.isEmpty() && !lostPlaces) return file
    edits.forEach { (key, value) -> iptc.set(key, value) }
    return tempFile(".jpg").also { iptc.writeTo(file, it) }
}

private fun refusedEdits(file: File, edits: MetaEdits, newLocation: String?): List<String> {
    val exif = ExifInterface(file)
    val refused = exifEdits(edits)
        .filterNot { (field, value) -> isKept(field, value, exif.read(field)) }
        .map { (field, _) -> field.label }
        .toMutableList()

    if (newLocation != null) {
        val wanted = parseLocation(newLocation)
        val saved = exif.latLong
        val kept = if (wanted == null || saved == null) {
            wanted == null && saved == null
        } else {
            abs(wanted.first - saved[0]) < 0.0001 && abs(wanted.second - saved[1]) < 0.0001
        }
        if (!kept) refused += LOCATION
    }
    if (edits.of(XMP_GROUP).isNotEmpty()) {
        val xmp = Xmp(exif.getAttributeBytes(ExifInterface.TAG_XMP))
        if (edits.of(XMP_GROUP).any { (key, value) -> !sameText(xmp.value(key), value) }) refused += "XMP"
    }
    if (edits.of(IPTC_GROUP).isNotEmpty()) {
        val iptc = file.inputStream().use { Iptc.read(it) }
        if (edits.of(IPTC_GROUP).any { (key, value) -> !sameText(iptc?.value(key).orEmpty(), value) }) refused += "IPTC"
    }
    return refused
}

private fun JobScope.jpgWithDetails(file: InputFile, original: File): File {
    val jpg = tempFile(".jpg")
    val bitmap = decodeImage(context, file.uri).flattenedFor(ImageFormat.JPG)
    jpg.outputStream().use { bitmap.encodeTo(it, ImageFormat.JPG, JPG_QUALITY) }

    val from = ExifInterface(original)
    val to = ExifInterface(jpg)
    val comments = (photoFields + locationFields).filter { it.kind == ExifKind.COMMENT }.map { it.tag }
    val tags = photoFields.map { it.tag } + locationTags -
        setOf(ExifInterface.TAG_GPS_VERSION_ID, ExifInterface.TAG_ORIENTATION)
    tags.forEach { tag ->
        val value = from.getAttribute(tag)
        if (!value.isNullOrBlank()) to.setAttribute(tag, if (tag in comments) COMMENT_START + value else value)
    }
    from.getAttributeBytes(ExifInterface.TAG_XMP)?.let { data ->
        runCatching {
            val xmp = Xmp(data)
            xmp.removeFormatDetails()
            to.replaceXmp(xmp, isJpg = true)
        }
    }
    to.saveAttributes()
    return jpg
}

internal fun servedByAndroid(uri: Uri): Boolean =
    uri.authority == MediaStore.AUTHORITY || uri.authority.orEmpty().startsWith("com.android.")

internal fun unredactedUri(context: Context, uri: Uri): Uri? = try {
    val mediaUri = if (uri.authority == MediaStore.AUTHORITY) uri else MediaStore.getMediaUri(context, uri)
    mediaUri?.let { MediaStore.setRequireOriginal(it) }
        ?.takeIf { original -> context.contentResolver.openInputStream(original)?.use { true } == true }
} catch (e: Exception) {
    null
}

internal fun openUnredacted(context: Context, uri: Uri): InputStream? =
    unredactedUri(context, uri)?.let { context.contentResolver.openInputStream(it) }

private fun openPlain(context: Context, uri: Uri): InputStream =
    context.contentResolver.openInputStream(uri) ?: throw FileNotFoundException()

internal suspend fun JobScope.tempCopy(file: InputFile): File {
    val copy = tempFile(if (file.extension.isEmpty()) ".tmp" else ".${file.extension}")
    (openUnredacted(context, file.uri) ?: openPlain(context, file.uri)).use { input ->
        copy.outputStream().use { input.copyToCancellable(it) }
    }
    if (copy.length() == 0L) throw IOException("The file is empty")
    return copy
}

internal suspend fun JobScope.saveTemp(file: File, name: String, mimeType: String) {
    save(name, mimeType) { output -> file.inputStream().use { it.copyToCancellable(output) } }
}
