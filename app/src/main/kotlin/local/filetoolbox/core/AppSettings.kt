package local.filetoolbox.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val OUTPUT_FOLDER = "output_folder"
private const val FOLDER_ACCESS =
    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION

class AppSettings(private val context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private val _outputFolder = MutableStateFlow<Uri?>(
        prefs.getString(OUTPUT_FOLDER, null)?.let { Uri.parse(it) }
    )

    val outputFolder: StateFlow<Uri?> = _outputFolder.asStateFlow()

    fun setOutputFolder(folder: Uri?) {
        val previous = _outputFolder.value
        if (folder == previous) return

        val resolver = context.contentResolver
        if (folder != null) resolver.takePersistableUriPermission(folder, FOLDER_ACCESS)
        prefs.edit().putString(OUTPUT_FOLDER, folder?.toString()).apply()
        _outputFolder.value = folder

        if (previous != null) {
            runCatching { resolver.releasePersistableUriPermission(previous, FOLDER_ACCESS) }
        }
    }
}

fun folderLabel(folder: Uri?): String {
    if (folder == null) return "Downloads/File Toolbox"
    val path = DocumentsContract.getTreeDocumentId(folder).substringAfter(':')
    return path.ifEmpty { "Top level of storage" }
}
