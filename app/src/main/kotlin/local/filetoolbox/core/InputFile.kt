package local.filetoolbox.core

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import android.system.Os
import android.webkit.MimeTypeMap
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

const val UNKNOWN_TYPE = "application/octet-stream"

data class InputFile(
    val uri: Uri,
    val name: String,
    val size: Long?,
    val mimeType: String,
    val modified: Long?,
) {
    val baseName: String get() = name.substringBeforeLast('.', name)
    val extension: String get() = name.substringAfterLast('.', "").lowercase()

    val isImage: Boolean get() = mimeType.startsWith("image/") && !mimeType.startsWith("image/svg")
    val isVideo: Boolean get() = mimeType.startsWith("video/")
    val isAudio: Boolean get() = mimeType.startsWith("audio/") || mimeType == "application/ogg"
}

fun readInputFile(context: Context, uri: Uri): InputFile? {
    if (uri.scheme != ContentResolver.SCHEME_CONTENT) return null

    return try {
        val resolver = context.contentResolver
        var name: String? = null
        var size: Long? = null
        var modified: Long? = null
        resolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                val modifiedColumn = cursor.getColumnIndex(Document.COLUMN_LAST_MODIFIED)
                if (nameColumn >= 0) name = cursor.getString(nameColumn)
                if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn)
                if (modifiedColumn >= 0) modified = cursor.getLong(modifiedColumn).takeIf { it > 0 }
            }
        }
        val finalName = safeFileName(name ?: uri.lastPathSegment ?: "file")
        val reportedType = resolver.getType(uri)?.takeIf { it != UNKNOWN_TYPE }
        InputFile(uri, finalName, size, reportedType ?: mimeTypeOf(finalName), modified)
    } catch (e: Exception) {
        null
    }
}

fun mimeTypeOf(name: String): String = MimeTypeMap.getSingleton()
    .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
    ?: UNKNOWN_TYPE

fun safeFileName(name: String): String {
    val cleaned = name
        .map { if (it == '/' || it == '\\' || it.isISOControl()) '_' else it }
        .joinToString("")
        .trim()
    return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "file" else cleaned
}

private val storagePath = Regex(
    "^/(?:mnt/(?:user|pass_through)/\\d+/|mnt/runtime/\\w+/|mnt/media_rw/|storage/|data/media/)(?:emulated/)?(.+)$"
)

fun realPath(openDescriptor: Int): String? {
    val path = runCatching { Os.readlink("/proc/self/fd/$openDescriptor") }.getOrNull() ?: return null
    return storagePath.find(path)?.groupValues?.get(1)
}

fun realPath(context: Context, uri: Uri): String? = runCatching {
    context.contentResolver.openFileDescriptor(uri, "r")?.use { realPath(it.fd) }
}.getOrNull()

fun folderOf(path: String): String =
    path.removePrefix("0/").substringBeforeLast('/', "").ifEmpty { "Top level of storage" }

suspend fun InputStream.copyToCancellable(output: OutputStream, onProgress: (Long) -> Unit = {}) {
    val buffer = ByteArray(128 * 1024)
    var total = 0L
    while (true) {
        currentCoroutineContext().ensureActive()
        val count = read(buffer)
        if (count < 0) break
        output.write(buffer, 0, count)
        total += count
        onProgress(total)
    }
}
