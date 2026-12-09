package local.filetoolbox.files

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import local.filetoolbox.ToolboxApp
import local.filetoolbox.convert.ChipPicker
import local.filetoolbox.convert.OptionsPage
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobScope
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.JobStep
import local.filetoolbox.core.OutputFile
import local.filetoolbox.core.copyToCancellable
import local.filetoolbox.core.mimeTypeOf
import local.filetoolbox.core.safeFileName
import local.filetoolbox.metadata.openUnredacted
import local.filetoolbox.metadata.saveTemp
import local.filetoolbox.metadata.tempCopy
import local.filetoolbox.ui.ANY_TYPE
import local.filetoolbox.ui.Tool
import local.filetoolbox.ui.ToolAction
import net.lingala.zip4j.ZipFile
import net.lingala.zip4j.exception.ZipException
import net.lingala.zip4j.io.outputstream.ZipOutputStream
import net.lingala.zip4j.model.ZipParameters
import net.lingala.zip4j.model.enums.AesKeyStrength
import net.lingala.zip4j.model.enums.EncryptionMethod
import org.apache.commons.compress.PasswordRequiredException
import org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.sevenz.SevenZMethod
import org.apache.commons.compress.archivers.sevenz.SevenZMethodConfiguration
import org.apache.commons.compress.archivers.sevenz.SevenZOutputFile
import org.tukaani.xz.LZMA2Options

private const val LZMA_PRESET = 4

private enum class ArchiveType(val label: String, val extension: String, val mimeType: String) {
    ZIP("Zip", "zip", "application/zip"),
    SEVEN_ZIP("7z", "7z", "application/x-7z-compressed"),
}

private fun archiveTypeOf(file: InputFile): ArchiveType? = ArchiveType.entries.firstOrNull {
    file.extension == it.extension
} ?: ArchiveType.entries.firstOrNull { file.mimeType == it.mimeType }

object CreateArchive : ToolAction {
    override val tool = Tool.FILES
    override val title = "Create archive"
    override val summary = "Zip or 7z // optional encryption"

    override val types = ANY_TYPE

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        var name by remember(files) { mutableStateOf(if (files.size == 1) files[0].baseName else "Archive") }
        var type by remember { mutableStateOf(ArchiveType.ZIP) }
        var password by remember { mutableStateOf("") }

        OptionsPage {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("Archive name") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            ChipPicker("Type", ArchiveType.entries, type, { it.label }) { type = it }
            if (type == ArchiveType.ZIP) {
                PasswordField("Password (optional)", password) { password = it }
                Text(
                    "Uses AES-256. Lost password can't be recovered."
                )
            }
            Button(
                enabled = name.isNotBlank(),
                onClick = { run(createJob(files, name.trim(), type, password)) },
            ) {
                Text(if (files.size == 1) "Archive 1 file" else "Archive ${files.size} files")
            }
        }
    }

    private fun createJob(files: List<InputFile>, name: String, type: ArchiveType, password: String) =
        JobSpec(
            title = "Create $name.${type.extension}",
            inputs = files.map { it.uri },
            steps = listOf(
                JobStep("$name.${type.extension}") {
                    val archive = tempFile(".${type.extension}")
                    val expected = when (type) {
                        ArchiveType.ZIP -> writeZip(files, archive, password)
                        ArchiveType.SEVEN_ZIP -> writeSevenZip(files, archive)
                    }

                    val actual = mutableListOf<Long>()
                    readArchive(type, archive, password) { _, input ->
                        val counter = ByteCounter()
                        input.copyToCancellable(counter)
                        actual += counter.count
                    }
                    if (actual != expected) throw IOException("Archive failed")
                    saveTemp(archive, "$name.${type.extension}", type.mimeType)
                }
            ),
        )
}

object ExtractArchive : ToolAction {
    override val tool = Tool.FILES
    override val title = "Extract archive"
    override val summary = "Zip and 7z"

    override val types = listOf("application/zip", "application/x-zip-compressed", "application/x-7z-compressed")

    override fun accepts(file: InputFile) = archiveTypeOf(file) != null

    @Composable
    override fun Content(files: List<InputFile>, run: (JobSpec) -> Unit) {
        var password by remember { mutableStateOf("") }
        OptionsPage {
            PasswordField("Password, if there is one", password) { password = it }
            Text("Each archive gets its own folder.")
            Button(onClick = { run(extractJob(files, password)) }) { Text("Extract") }
        }
    }

    private fun extractJob(files: List<InputFile>, password: String) = JobSpec(
        title = if (files.size == 1) "Extract ${files[0].name}" else "Extract ${files.size} archives",
        inputs = files.map { it.uri },
        steps = files.map { file ->
            JobStep(file.name) {
                val type = archiveTypeOf(file) ?: throw IOException("Failed tf kinda format you using")
                val folder = ExtractionFolder(context, file.baseName)
                readArchive(type, tempCopy(file), password) { name, input ->
                    addResult(folder.save(name, input))
                }
            }
        },
    )
}

@Composable
private fun PasswordField(label: String, value: String, onChange: (String) -> Unit) {
    var visible by remember { mutableStateOf(false) }
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        trailingIcon = {
            TextButton(onClick = { visible = !visible }) { Text(if (visible) "Hide" else "Show") }
        },
        modifier = Modifier.fillMaxWidth(),
    )
}

internal fun openInput(context: Context, uri: Uri): InputStream =
    openUnredacted(context, uri)
        ?: context.contentResolver.openInputStream(uri)
        ?: throw FileNotFoundException()

private suspend fun JobScope.writeZip(files: List<InputFile>, archive: File, password: String): List<Long> {
    val sizes = mutableListOf<Long>()
    val key = password.takeIf { it.isNotEmpty() }?.toCharArray()
    ZipOutputStream(archive.outputStream().buffered(), key).use { zip ->
        entryNames(files).forEachIndexed { index, name ->
            progress(index.toFloat() / files.size)
            zip.putNextEntry(
                ZipParameters().apply {
                    fileNameInZip = name
                    if (key != null) {
                        isEncryptFiles = true
                        encryptionMethod = EncryptionMethod.AES
                        aesKeyStrength = AesKeyStrength.KEY_STRENGTH_256
                    }
                }
            )
            var size = 0L
            openInput(context, files[index].uri).use { input -> input.copyToCancellable(zip) { size = it } }
            zip.closeEntry()
            sizes += size
        }
    }
    return sizes
}

private suspend fun JobScope.writeSevenZip(files: List<InputFile>, archive: File): List<Long> {
    val sizes = mutableListOf<Long>()
    SevenZOutputFile(archive).use { sevenZip ->
        sevenZip.setContentMethods(
            listOf(SevenZMethodConfiguration(SevenZMethod.LZMA2, LZMA2Options(LZMA_PRESET)))
        )
        val output = object : OutputStream() {
            override fun write(b: Int) = sevenZip.write(b)
            override fun write(b: ByteArray, off: Int, len: Int) = sevenZip.write(b, off, len)
        }
        entryNames(files).forEachIndexed { index, name ->
            progress(index.toFloat() / files.size)
            sevenZip.putArchiveEntry(SevenZArchiveEntry().apply { setName(name) })
            var size = 0L
            openInput(context, files[index].uri).use { input -> input.copyToCancellable(output) { size = it } }
            sevenZip.closeArchiveEntry()
            sizes += size
        }
    }
    return sizes
}

private fun entryNames(files: List<InputFile>): List<String> {
    val used = mutableSetOf<String>()
    return files.map { file ->
        var name = file.name
        var number = 2
        while (!used.add(name.lowercase())) {
            name = file.baseName + " (${number++})" + file.name.substring(file.baseName.length)
        }
        name
    }
}

private suspend fun readArchive(
    type: ArchiveType,
    archive: File,
    password: String,
    onFile: suspend (String, InputStream) -> Unit,
) {
    when (type) {
        ArchiveType.ZIP -> readZip(archive, password, onFile)
        ArchiveType.SEVEN_ZIP -> readSevenZip(archive, password, onFile)
    }
}

private suspend fun readZip(
    archive: File,
    password: String,
    onFile: suspend (String, InputStream) -> Unit,
) {
    try {
        ZipFile(archive, password.toCharArray()).use { zip ->
            if (zip.isEncrypted && password.isEmpty()) throw IOException("Needs a password")
            for (header in zip.fileHeaders) {
                if (!header.isDirectory) zip.getInputStream(header).use { onFile(header.fileName, it) }
            }
        }
    } catch (e: ZipException) {
        if (e.type == ZipException.Type.WRONG_PASSWORD) throw IOException("Wrong password", e)
        throw e
    }
}

private suspend fun readSevenZip(
    archive: File,
    password: String,
    onFile: suspend (String, InputStream) -> Unit,
) {
    val builder = SevenZFile.builder()
        .setFile(archive)
        .setMaxMemoryLimitKiB((Runtime.getRuntime().maxMemory() / 2 / 1024).toInt())
    if (password.isNotEmpty()) builder.setPassword(password.toCharArray())

    try {
        builder.get().use { sevenZip ->
            val input = object : InputStream() {
                override fun read(): Int = sevenZip.read()
                override fun read(b: ByteArray, off: Int, len: Int): Int = sevenZip.read(b, off, len)
            }
            while (true) {
                val entry = sevenZip.nextEntry ?: break
                if (!entry.isDirectory) onFile(entry.name ?: "file", input)
            }
        }
    } catch (e: PasswordRequiredException) {
        throw IOException("This archive needs a password", e)
    } catch (e: IOException) {
        if (password.isEmpty()) throw e
        throw IOException("Blank password maybe? idfk  ${e.message}", e)
    }
}

private class ByteCounter : OutputStream() {
    var count = 0L
        private set

    override fun write(b: Int) {
        count++
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        count += len
    }
}

private class ExtractionFolder(private val context: Context, archiveName: String) {
    private val resolver = context.contentResolver
    private val outputFolder = (context.applicationContext as ToolboxApp).settings.outputFolder.value
    private val rootName = safeFileName(archiveName)
    private val createdFolders = mutableMapOf<List<String>, Uri>()

    suspend fun save(entryName: String, input: InputStream): OutputFile {
        val parts = entryName.split('/', '\\').filter { it.isNotBlank() && it != "." && it != ".." }
        val name = safeFileName(parts.lastOrNull() ?: "file")
        val folders = listOf(rootName) + parts.dropLast(1).map { safeFileName(it) }
        val mimeType = mimeTypeOf(name)

        val uri = if (outputFolder != null) {
            createDocument(folderIn(outputFolder, folders), mimeType, name)
        } else {
            createDownload(folders, mimeType, name)
        }
        try {
            val output = resolver.openOutputStream(uri, "w") ?: throw IOException("Couldn't write $name")
            var size = 0L
            output.use { input.copyToCancellable(it) { total -> size = total } }
            if (outputFolder == null) {
                val published = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(uri, published, null, null)
            }
            return OutputFile((folders + name).joinToString("/"), size)
        } catch (t: Throwable) {
            runCatching {
                if (outputFolder != null) {
                    DocumentsContract.deleteDocument(resolver, uri)
                } else {
                    resolver.delete(uri, null, null)
                }
            }
            throw t
        }
    }

    private fun folderIn(tree: Uri, folders: List<String>): Uri {
        if (folders.isEmpty()) {
            return DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
        }
        return createdFolders.getOrPut(folders) {
            val parent = folderIn(tree, folders.dropLast(1))
            createDocument(parent, DocumentsContract.Document.MIME_TYPE_DIR, folders.last())
        }
    }

    private fun createDocument(parent: Uri, mimeType: String, name: String): Uri {
        val created = runCatching { DocumentsContract.createDocument(resolver, parent, mimeType, name) }
        return created.getOrNull() ?: throw IOException("Couldn't create $name in the output folder")
    }

    private fun createDownload(folders: List<String>, mimeType: String, name: String): Uri {
        val path = listOf(Environment.DIRECTORY_DOWNLOADS, "File Toolbox") + folders
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, path.joinToString("/"))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        return resolver.insert(downloads, values) ?: throw IOException("Couldn't create $name in Downloads")
    }
}
