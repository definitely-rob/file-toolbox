package local.filetoolbox.core

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.IOException
import java.io.OutputStream

class OutputFile(val name: String, val size: Long?)

class OutputStore(private val context: Context, private val settings: AppSettings) {
    private val resolver get() = context.contentResolver

    suspend fun save(
        name: String,
        mimeType: String,
        write: suspend (OutputStream) -> Unit,
    ): OutputFile {
        val safeName = safeFileName(name)
        val folder = settings.outputFolder.value
        val uri = if (folder != null) {
            createInFolder(folder, safeName, mimeType)
        } else {
            createInDownloads(safeName, mimeType)
        }

        try {
            val stream = resolver.openOutputStream(uri, "w")
                ?: throw IOException("Couldn't write to the output folder")
            stream.use { write(it) }
            if (folder == null) {
                val published = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(uri, published, null, null)
            }
        } catch (t: Throwable) {
            runCatching {
                if (folder != null) {
                    DocumentsContract.deleteDocument(resolver, uri)
                } else {
                    resolver.delete(uri, null, null)
                }
            }
            throw t
        }
        return describe(uri) ?: OutputFile(safeName, null)
    }

    private fun createInFolder(folder: Uri, name: String, mimeType: String): Uri {
        val created = try {
            val parent = DocumentsContract.buildDocumentUriUsingTree(
                folder,
                DocumentsContract.getTreeDocumentId(folder),
            )
            DocumentsContract.createDocument(resolver, parent, mimeType, name)
        } catch (e: Exception) {
            null
        }
        return created
            ?: throw IOException("The output folder isn't available. Choose it again in Settings.")
    }

    private fun createInDownloads(name: String, mimeType: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(
                MediaStore.MediaColumns.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/File Toolbox",
            )
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        return resolver.insert(downloads, values)
            ?: throw IOException("Couldn't create a file in Downloads")
    }

    private fun describe(uri: Uri): OutputFile? = runCatching {
        val columns = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        resolver.query(uri, columns, null, null, null)?.use {
            if (it.moveToFirst()) OutputFile(it.getString(0), it.getLong(1)) else null
        }
    }.getOrNull()
}

internal fun clipOf(uris: List<Uri>): ClipData? {
    if (uris.isEmpty()) return null
    val clip = ClipData.newRawUri(null, uris.first())
    uris.drop(1).forEach { clip.addItem(ClipData.Item(it)) }
    return clip
}
