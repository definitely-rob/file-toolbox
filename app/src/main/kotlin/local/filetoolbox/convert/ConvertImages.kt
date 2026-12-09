package local.filetoolbox.convert

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.JobStep
import local.filetoolbox.ui.Tool
import local.filetoolbox.ui.ToolAction

const val DEFAULT_QUALITY = 90

object ConvertImages : ToolAction {
    override val tool = Tool.CONVERT
    override val title = "Convert images"
    override val summary = "To JPG, PNG, WebP or HEIC"

    override val types = listOf("image/*")

    override fun accepts(file: InputFile) = file.isImage

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        var format by rememberSaveable { mutableStateOf(ImageFormat.JPG) }
        var quality by rememberSaveable { mutableIntStateOf(DEFAULT_QUALITY) }

        OptionsPage {
            ChipPicker("Convert to", ImageFormat.available, format, { it.label }) { format = it }
            if (format.hasQuality) QualitySlider(quality) { quality = it }
            MetadataNote()
            Button(onClick = { run(convertJob(files, format, quality)) }) {
                Text("Convert ${imageCount(files)}")
            }
        }
    }

    private fun convertJob(files: List<InputFile>, format: ImageFormat, quality: Int) = JobSpec(
        title = "Convert ${imageCount(files)} to ${format.label}",
        inputs = files.map { it.uri },
        steps = files.map { file ->
            JobStep(file.name) {
                saveImage(decodeImage(context, file.uri), file.baseName, format, quality)
            }
        },
    )
}

internal fun imageCount(files: List<InputFile>): String =
    if (files.size == 1) "1 image" else "${files.size} images"

@Composable
internal fun OptionsPage(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
        content = content,
    )
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
internal fun <T> ChipPicker(
    title: String,
    options: List<T>,
    selected: T,
    label: (T) -> String,
    onSelect: (T) -> Unit,
) {
    Column {
        if (title.isNotEmpty()) Text(title, style = MaterialTheme.typography.titleMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { option ->
                FilterChip(
                    selected = option == selected,
                    onClick = { onSelect(option) },
                    label = { Text(label(option)) },
                )
            }
        }
    }
}

@Composable
internal fun QualitySlider(quality: Int, onChange: (Int) -> Unit) {
    Column {
        Text("Quality: $quality", style = MaterialTheme.typography.titleMedium)
        Slider(
            value = quality.toFloat(),
            onValueChange = { onChange(it.roundToInt()) },
            valueRange = 10f..100f,
        )
    }
}

@Composable
internal fun MetadataNote() {
    Text(
        text = "Exclude date location and camera details.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
