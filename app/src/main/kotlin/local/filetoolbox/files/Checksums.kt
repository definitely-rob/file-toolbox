package local.filetoolbox.files

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import java.io.OutputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import local.filetoolbox.convert.OptionsPage
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.copyToCancellable
import local.filetoolbox.ui.ANY_TYPE
import local.filetoolbox.ui.Tool
import local.filetoolbox.ui.ToolAction

private val algorithms = listOf("SHA-256", "SHA-1", "MD5")

object Checksums : ToolAction {
    override val tool = Tool.FILES
    override val title = "Checksums"
    override val summary = "SHA-256 SHA-1 and MD5"

    override val types = ANY_TYPE

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        val context = LocalContext.current
        val results = remember(files) { mutableStateMapOf<Uri, Map<String, String>>() }
        var pasted by remember { mutableStateOf("") }

        LaunchedEffect(files) {
            for (file in files) {
                results[file.uri] = withContext(Dispatchers.IO) { checksumsOf(context, file.uri) }
            }
        }

        OptionsPage {
            OutlinedTextField(
                value = pasted,
                onValueChange = { pasted = it },
                label = { Text("Paste a checksum to compare") },
                modifier = Modifier.fillMaxWidth(),
            )
            val wanted = pasted.trim().substringBefore(' ').lowercase()
            if (wanted.isNotEmpty()) {
                val matches = files.filter { results[it.uri].orEmpty().containsValue(wanted) }
                when {
                    matches.isNotEmpty() -> Text("Match: ${matches.joinToString { it.name }}")
                    results.size < files.size -> Text("No match yet.")
                    else -> Text("No match", color = MaterialTheme.colorScheme.error)
                }
            }

            files.forEach { file ->
                Column {
                    Text(file.name, style = MaterialTheme.typography.titleMedium)
                    val values = results[file.uri]
                    when {
                        values == null -> Text("Working…")
                        values.isEmpty() -> Text("Couldn't read this file", color = MaterialTheme.colorScheme.error)
                        else -> values.forEach { (algorithm, value) ->
                            Text(algorithm, style = MaterialTheme.typography.labelMedium)
                            SelectionContainer { Text(value, fontFamily = FontFamily.Monospace) }
                        }
                    }
                }
            }
        }
    }
}

private suspend fun checksumsOf(context: Context, uri: Uri): Map<String, String> {
    val digests = algorithms.map { MessageDigest.getInstance(it) }
    try {
        openInput(context, uri).use { it.copyToCancellable(DigestStream(digests)) }
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        return emptyMap()
    }
    return algorithms.zip(digests) { name, digest -> name to digest.digest().toHex() }.toMap()
}

internal class DigestStream(private val digests: List<MessageDigest>) : OutputStream() {
    override fun write(b: Int) = digests.forEach { it.update(b.toByte()) }
    override fun write(b: ByteArray, off: Int, len: Int) = digests.forEach { it.update(b, off, len) }
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
