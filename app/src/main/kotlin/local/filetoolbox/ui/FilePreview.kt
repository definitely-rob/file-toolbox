package local.filetoolbox.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.filetoolbox.convert.decodeImage
import local.filetoolbox.convert.fitWithin

private const val PICTURE_SIDE = 640
private const val TEXT_LENGTH = 400
private val textTypes = setOf("application/json", "application/xml", "application/javascript")

private sealed interface Preview {
    class Picture(val image: ImageBitmap) : Preview
    class Words(val text: String, val isExcerpt: Boolean) : Preview
}

@Composable
fun FilePreview(uri: Uri, mimeType: String) {
    val context = LocalContext.current
    val preview by produceState<Preview?>(null, uri) {
        value = withContext(Dispatchers.IO) {
            runCatching { load(context, uri, mimeType) }.getOrNull() ?: Preview.Words("No preview ($mimeType)", false)
        }
    }
    when (val current = preview) {
        null -> Text("Loading…")
        is Preview.Picture -> Image(current.image, contentDescription = null, modifier = Modifier.heightIn(max = 220.dp))
        is Preview.Words -> Text(
            text = current.text,
            fontFamily = if (current.isExcerpt) FontFamily.Monospace else null,
            style = MaterialTheme.typography.bodySmall,
            maxLines = 8,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

private fun load(context: Context, uri: Uri, mimeType: String): Preview? = when {
    mimeType.startsWith("image/") ->
        Preview.Picture(decodeImage(context, uri) { it.fitWithin(PICTURE_SIDE) }.asImageBitmap())

    mimeType.startsWith("video/") -> withRetriever(context, uri) { retriever ->
        retriever.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, PICTURE_SIDE, PICTURE_SIDE)
            ?.let { Preview.Picture(it.asImageBitmap()) }
    }

    mimeType.startsWith("audio/") || mimeType == "application/ogg" -> withRetriever(context, uri) { retriever ->
        val seconds = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.div(1000)
        val details = listOfNotNull(
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE),
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST),
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM),
            seconds?.let { "${it / 60}:${(it % 60).toString().padStart(2, '0')}" },
        )
        Preview.Words(details.joinToString("\n"), false)
    }

    mimeType == "application/pdf" -> firstPage(context, uri)?.let { Preview.Picture(it.asImageBitmap()) }

    mimeType.startsWith("text/") || mimeType in textTypes -> {
        val start = context.contentResolver.openInputStream(uri)?.use { input ->
            val buffer = CharArray(TEXT_LENGTH)
            val count = input.reader().read(buffer)
            String(buffer, 0, maxOf(count, 0))
        }
        start?.let { Preview.Words(it.trim(), true) }
    }

    else -> null
}

private inline fun <T> withRetriever(context: Context, uri: Uri, block: (MediaMetadataRetriever) -> T): T {
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(context, uri)
        return block(retriever)
    } finally {
        retriever.release()
    }
}

private fun firstPage(context: Context, uri: Uri): Bitmap? =
    context.contentResolver.openFileDescriptor(uri, "r")?.use { descriptor ->
        PdfRenderer(descriptor).use { pdf ->
            pdf.openPage(0).use { page ->
                val scale = PICTURE_SIDE.toFloat() / maxOf(page.width, page.height)
                val width = (page.width * scale).toInt().coerceAtLeast(1)
                val height = (page.height * scale).toInt().coerceAtLeast(1)
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                    it.eraseColor(Color.WHITE)
                    page.render(it, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                }
            }
        }
    }
