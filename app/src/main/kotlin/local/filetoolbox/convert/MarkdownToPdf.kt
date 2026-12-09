package local.filetoolbox.convert

import android.print.PrintManager
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobSpec
import local.filetoolbox.ui.DATA_CONVERSION
import local.filetoolbox.ui.Tool
import local.filetoolbox.ui.ToolAction
import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.parser.Parser
import org.commonmark.renderer.html.HtmlRenderer

object MarkdownToPdf : ToolAction {
    override val tool = Tool.CONVERT
    override val group = DATA_CONVERSION
    override val title = "Markdown to PDF"
    override val summary = "Through android print screen"

    override val types = listOf("text/markdown", "text/x-markdown")
    override val multiple = false

    override fun accepts(file: InputFile) = file.extension in setOf("md", "markdown") || file.mimeType in types

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        val file = files.first()
        val context = LocalContext.current
        var page by remember(file) { mutableStateOf<Result<String>?>(null) }
        var loadedView by remember(file) { mutableStateOf<WebView?>(null) }

        LaunchedEffect(file) {
            page = withContext(Dispatchers.IO) {
                runCatching { markdownToHtml(readText(context, file.uri)) }
            }
        }

        Column(
            modifier = Modifier.fillMaxSize().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val html = page?.getOrNull()
            if (page?.isFailure == true) Text("Couldn't open ${file.name}")
            if (html != null) {
                Text("On the next screen, choose \"Save as PDF\".")
                Button(
                    enabled = loadedView != null,
                    onClick = {
                        loadedView?.let { view ->
                            context.getSystemService(PrintManager::class.java).print(
                                file.baseName,
                                view.createPrintDocumentAdapter(file.baseName),
                                null,
                            )
                        }
                    },
                ) { Text("Continue") }
                Preview(html, Modifier.fillMaxWidth().weight(1f)) { loadedView = it }
            }
        }
    }
}

@Composable
private fun Preview(html: String, modifier: Modifier, onLoaded: (WebView) -> Unit) {
    AndroidView(
        modifier = modifier,
        factory = { context ->
            WebView(context).apply {
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                webViewClient = object : WebViewClient() {
                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true

                    override fun onPageFinished(view: WebView, url: String?) = onLoaded(view)
                }
                loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
            }
        },
        onRelease = { it.destroy() },
    )
}

private fun markdownToHtml(markdown: String): String {
    val extensions = listOf(TablesExtension.create())
    val document = Parser.builder().extensions(extensions).build().parse(markdown)
    val body = HtmlRenderer.builder().extensions(extensions).sanitizeUrls(true).build().render(document)
    return "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
        "<meta name=\"viewport\" content=\"width=device-width\">" +
        "<style>$PAGE_STYLE</style></head><body>$body</body></html>"
}

private const val PAGE_STYLE = """
body { font-family: sans-serif; font-size: 11pt; line-height: 1.5; color: #000; background: #fff; overflow-wrap: break-word; }
h1, h2, h3, h4 { line-height: 1.25; break-after: avoid; }
pre, code { font-family: monospace; font-size: 10pt; background: #f2f2f2; }
pre { padding: 8px; white-space: pre-wrap; }
blockquote { margin-left: 0; padding-left: 12px; border-left: 3px solid #999; }
table { border-collapse: collapse; }
th, td { border: 1px solid #999; padding: 4px 8px; text-align: left; }
img { display: none; }
"""
