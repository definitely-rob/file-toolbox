package local.filetoolbox.ui

import androidx.compose.runtime.Composable
import local.filetoolbox.convert.ConvertAudio
import local.filetoolbox.convert.ConvertImages
import local.filetoolbox.convert.ConvertVideo
import local.filetoolbox.convert.CsvToJson
import local.filetoolbox.convert.JsonToCsv
import local.filetoolbox.convert.MarkdownToPdf
import local.filetoolbox.convert.VideoToGif
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobSpec
import local.filetoolbox.edit.CompressImages
import local.filetoolbox.edit.CropImage
import local.filetoolbox.edit.ExtractAudio
import local.filetoolbox.edit.ResizeImages
import local.filetoolbox.edit.VideoEdit
import local.filetoolbox.files.Checksums
import local.filetoolbox.files.CreateArchive
import local.filetoolbox.files.Duplicates
import local.filetoolbox.files.ExtractArchive
import local.filetoolbox.files.RenameFiles
import local.filetoolbox.metadata.FileDetails
import local.filetoolbox.metadata.StripDetails

val ANY_TYPE = listOf("*/*")

const val DATA_CONVERSION = "Data conversion"

enum class Tool(val title: String, val summary: String) {
    CONVERT("Convert", "Video, audio, images, GIF, CSV, JSON, markdown"),
    EDIT("Edit", "Crop, trim, resize, compress, extract audio"),
    METADATA("Metadata", "View, edit / strip metadata"),
    FILES("Files", "Archives, encryption, rename, checksums, dupe scan/remove"),
}

interface ToolAction {
    val tool: Tool
    val title: String
    val summary: String

    val group: String? get() = null

    val types: List<String>

    val multiple: Boolean get() = true

    fun accepts(file: InputFile): Boolean = true

    @Composable
    fun Content(files: List<InputFile>, run: (JobSpec) -> Unit)
}

val toolActions: List<ToolAction> = listOf(
    ConvertVideo,
    VideoToGif,
    ConvertAudio,
    ConvertImages,
    CsvToJson,
    JsonToCsv,
    MarkdownToPdf,
    VideoEdit,
    ExtractAudio,
    CropImage,
    ResizeImages,
    CompressImages,
    FileDetails,
    StripDetails,
    CreateArchive,
    ExtractArchive,
    RenameFiles,
    Checksums,
    Duplicates,
)
