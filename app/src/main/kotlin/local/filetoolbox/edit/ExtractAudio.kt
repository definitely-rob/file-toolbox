package local.filetoolbox.edit

import android.media.MediaFormat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.io.IOException
import local.filetoolbox.convert.OptionsPage
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.JobStep
import local.filetoolbox.metadata.saveTemp
import local.filetoolbox.ui.Tool
import local.filetoolbox.ui.ToolAction

object ExtractAudio : ToolAction {
    override val tool = Tool.EDIT
    override val title = "Extract audio"
    override val summary = "Save a video's sound as M4A"

    override val types = listOf("video/*")

    override fun accepts(file: InputFile) = file.isVideo

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        var startText by remember(files) { mutableStateOf("") }
        var endText by remember(files) { mutableStateOf("") }
        val start = if (startText.isBlank()) 0L else parseTime(startText)
        val end = if (endText.isBlank()) null else parseTime(endText)
        val endValid = endText.isBlank() || (end != null && end > (start ?: 0L))

        OptionsPage {
            Text("AAC sound, converts if needed.")
            if (files.size == 1) {
                Text("Enter w/ format 1:05 or 1:05.5 or leave them empty for all of it.")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = startText,
                        onValueChange = { startText = it },
                        label = { Text("Start") },
                        isError = start == null,
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = endText,
                        onValueChange = { endText = it },
                        label = { Text("End") },
                        isError = !endValid,
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            Button(
                enabled = start != null && endValid,
                onClick = { if (start != null) run(job(files, start, end)) },
            ) {
                Text(if (files.size == 1) "Extract audio" else "Extract audio from ${files.size} videos")
            }
        }
    }

    private fun job(files: List<InputFile>, startMs: Long, endMs: Long?) = JobSpec(
        title = if (files.size == 1) "Extract audio from ${files[0].name}" else "Extract audio from ${files.size} videos",
        inputs = files.map { it.uri },
        steps = files.map { file ->
            JobStep(file.name) {
                val type = withExtractor(context, file.uri) { extractor ->
                    extractor.findTrack("audio/")?.let {
                        extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)
                    }
                } ?: throw IOException("This video has no sound")

                val output = tempFile(".m4a")
                if (type == MediaFormat.MIMETYPE_AUDIO_AAC) {
                    copyTracks(file.uri, output, startMs, endMs, keepVideo = false, keepAudio = true)
                } else {
                    transcode(file.uri, output, startMs, endMs, removeVideo = true)
                }
                removeMovieDetails(output)
                saveTemp(output, "${file.baseName}.m4a", "audio/mp4")
            }
        },
    )
}
