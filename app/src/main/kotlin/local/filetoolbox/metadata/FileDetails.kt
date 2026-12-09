package local.filetoolbox.metadata

import android.text.format.Formatter
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import java.io.IOException
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.filetoolbox.convert.OptionsPage
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.JobStep
import local.filetoolbox.core.folderOf
import local.filetoolbox.core.realPath
import local.filetoolbox.ui.ANY_TYPE
import local.filetoolbox.ui.Tool
import local.filetoolbox.ui.ToolAction

object FileDetails : ToolAction {
    override val tool = Tool.METADATA
    override val title = "View and edit details"
    override val summary = "Edit photos / audio / video / documents."
    override val types = ANY_TYPE
    override val multiple = false

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        val file = files.first()
        val context = LocalContext.current
        val folder by produceState("…", file) {
            value = withContext(Dispatchers.IO) { realPath(context, file.uri) }?.let(::folderOf) ?: "Unknown"
        }

        OptionsPage {
            DetailRows(
                "File",
                listOf(
                    "Name" to file.name,
                    "Type" to file.mimeType,
                    "Size" to (file.size?.let { Formatter.formatFileSize(context, it) } ?: "Unknown"),
                    "Last changed" to formatDate(file.modified),
                    "Folder" to folder,
                ),
            )
            when {
                file.isImage -> PhotoDetailsSection(file, run)
                file.isAudio -> AudioDetailsSection(file, run)
                file.isVideo -> VideoDetailsSection(file, run)
                file.isDocument -> DocumentDetailsSection(file, run)
            }
        }
    }
}

object StripDetails : ToolAction {
    override val tool = Tool.METADATA
    override val title = "Strip details"
    override val summary = "Remove location/date/author etc"
    override val types = listOf("image/*", "video/*", "audio/*", "application/ogg") + documentMimeTypes

    override fun accepts(file: InputFile) = file.isImage || file.isVideo || file.isAudio || file.isDocument

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        OptionsPage {
            Text("Saves stripped copies. File names stay the same")
            Button(onClick = { run(job(files)) }) {
                Text(if (files.size == 1) "Strip 1 file" else "Strip ${files.size} files")
            }
        }
    }

    private fun job(files: List<InputFile>) = JobSpec(
        title = "Strip details",
        inputs = files.map { it.uri },
        steps = files.map { file ->
            JobStep(file.name) {
                val stripped = when {
                    file.isImage -> tempCopy(file).also { stripPhotoChecked(it) }
                    file.isVideo -> stripVideo(file)
                    file.isAudio -> stripAudio(tempCopy(file))
                    file.isDocument -> stripDocument(tempCopy(file))
                    else -> throw IOException("This type isn't supported")
                }
                saveTemp(stripped, file.name, file.mimeType)
            }
        },
    )
}

internal fun formatDate(time: Long?): String =
    time?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it)) } ?: "Unknown"
