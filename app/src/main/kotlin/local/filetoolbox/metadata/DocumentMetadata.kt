package local.filetoolbox.metadata

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import local.filetoolbox.core.InputFile
import local.filetoolbox.core.JobScope
import local.filetoolbox.core.JobSpec
import local.filetoolbox.core.JobStep
import local.filetoolbox.core.UNKNOWN_TYPE
import local.filetoolbox.core.mimeTypeOf

private val officeTypes = setOf("docx", "docm", "xlsx", "xlsm", "pptx", "pptm", "odt", "ods", "odp")

internal val InputFile.isDocument: Boolean get() = extension in officeTypes

internal val documentMimeTypes: List<String> =
    officeTypes.map { mimeTypeOf("document.$it") }.distinct() - UNKNOWN_TYPE

private val labels = mapOf(
    "creator" to "Author",
    "initial-creator" to "Original author",
    "lastModifiedBy" to "Last saved by",
    "printed-by" to "Printed by",
    "Company" to "Company",
    "Manager" to "Manager",
    "title" to "Title",
    "subject" to "Subject",
    "description" to "Comments",
    "keywords" to "Keywords",
    "keyword" to "Keyword",
    "category" to "Category",
    "created" to "Created",
    "creation-date" to "Created",
    "modified" to "Last saved",
    "date" to "Last saved",
    "lastPrinted" to "Last printed",
    "print-date" to "Last printed",
    "revision" to "Times saved",
    "editing-cycles" to "Times saved",
    "TotalTime" to "Editing time in minutes",
    "editing-duration" to "Editing time",
    "Template" to "Template",
    "Application" to "Made with",
    "generator" to "Made with",
    "AppVersion" to "App version",
    "Pages" to "Pages",
    "Words" to "Words",
    "Slides" to "Slides",
)

private const val CORE_PART = "docProps/core.xml"
private const val APP_PART = "docProps/app.xml"
private const val CUSTOM_PART = "docProps/custom.xml"
private const val META_PART = "meta.xml"
private const val USER_GROUP = "user"
private const val TYPES_PART = "[Content_Types].xml"
private const val RELATIONS_PART = "_rels/.rels"

private const val DC = "http://purl.org/dc/elements/1.1/"
private const val DC_TERMS = "http://purl.org/dc/terms/"
private const val XSI = "http://www.w3.org/2001/XMLSchema-instance"
private const val CORE = "http://schemas.openxmlformats.org/package/2006/metadata/core-properties"
private const val APP = "http://schemas.openxmlformats.org/officeDocument/2006/extended-properties"
private const val VALUE_TYPES = "http://schemas.openxmlformats.org/officeDocument/2006/docPropsVTypes"
private const val OFFICE = "urn:oasis:names:tc:opendocument:xmlns:office:1.0"
private const val META = "urn:oasis:names:tc:opendocument:xmlns:meta:1.0"
private const val CUSTOM_FORMAT = "{D5CDD505-2E9C-101B-9397-08002B2CF9AE}"

private const val RELATION_TYPES = "http://schemas.openxmlformats.org/officeDocument/2006/relationships/"
private const val CONTENT_TYPES = "application/vnd.openxmlformats-officedocument."

private class NewPart(val content: String, val contentType: String, val relation: String)

private val newParts = mapOf(
    CORE_PART to NewPart(
        EMPTY_CORE,
        "application/vnd.openxmlformats-package.core-properties+xml",
        "http://schemas.openxmlformats.org/package/2006/relationships/metadata/core-properties",
    ),
    APP_PART to NewPart(EMPTY_APP, CONTENT_TYPES + "extended-properties+xml", RELATION_TYPES + "extended-properties"),
    CUSTOM_PART to NewPart(EMPTY_CUSTOM, CONTENT_TYPES + "custom-properties+xml", RELATION_TYPES + "custom-properties"),
)

private enum class DocKind(val hint: String = "") {
    TEXT,
    LIST("One per line"),
    UTC_DATE("Like 2026-12-08T14:30:00Z"),
    DATE("Like 2026-12-08T14:30:00"),
    DURATION("Like PT1H30M"),
    WHOLE,
    NUMBER,
    YES_NO("true or false"),
    VERSION("Like 16.0000"),
}

private class DocKnown(
    val prefix: String,
    val namespace: String,
    val localName: String,
    val kind: DocKind = DocKind.TEXT,
) {
    val key = "$namespace|$localName"
}

private val coreFields = listOf(
    DocKnown("dc", DC, "title"),
    DocKnown("dc", DC, "creator"),
    DocKnown("cp", CORE, "lastModifiedBy"),
    DocKnown("dc", DC, "subject"),
    DocKnown("dc", DC, "description"),
    DocKnown("cp", CORE, "keywords"),
    DocKnown("cp", CORE, "category"),
    DocKnown("cp", CORE, "contentStatus"),
    DocKnown("dcterms", DC_TERMS, "created", DocKind.UTC_DATE),
    DocKnown("dcterms", DC_TERMS, "modified", DocKind.UTC_DATE),
    DocKnown("cp", CORE, "lastPrinted", DocKind.UTC_DATE),
    DocKnown("cp", CORE, "revision", DocKind.WHOLE),
    DocKnown("cp", CORE, "version"),
    DocKnown("dc", DC, "language"),
    DocKnown("dc", DC, "identifier"),
)

private val appFields = listOf("Company", "Manager", "Template", "HyperlinkBase", "Application")
    .map { DocKnown("", APP, it) } +
    DocKnown("", APP, "AppVersion", DocKind.VERSION) +
    listOf(
        "TotalTime", "Pages", "Words", "Characters", "CharactersWithSpaces", "Lines", "Paragraphs", "Slides", "Notes",
        "HiddenSlides", "MMClips", "DocSecurity",
    ).map { DocKnown("", APP, it, DocKind.WHOLE) } +
    listOf("ScaleCrop", "LinksUpToDate", "SharedDoc", "HyperlinksChanged").map { DocKnown("", APP, it, DocKind.YES_NO) }

private val metaFields = listOf(
    DocKnown("dc", DC, "title"),
    DocKnown("meta", META, "initial-creator"),
    DocKnown("dc", DC, "creator"),
    DocKnown("meta", META, "printed-by"),
    DocKnown("dc", DC, "subject"),
    DocKnown("dc", DC, "description"),
    DocKnown("meta", META, "keyword", DocKind.LIST),
    DocKnown("meta", META, "creation-date", DocKind.DATE),
    DocKnown("dc", DC, "date", DocKind.DATE),
    DocKnown("meta", META, "print-date", DocKind.DATE),
    DocKnown("meta", META, "editing-cycles", DocKind.WHOLE),
    DocKnown("meta", META, "editing-duration", DocKind.DURATION),
    DocKnown("meta", META, "generator"),
    DocKnown("dc", DC, "language"),
)

private val version = Regex("""\d{1,2}\.\d{1,4}""")
private val number = Regex("""-?\d{1,15}(\.\d{1,15})?""")
private val whole = Regex("""-?\d{1,9}""")

private fun problemWith(kind: DocKind, value: String): String? {
    val valid = when (kind) {
        DocKind.TEXT, DocKind.LIST -> true
        DocKind.UTC_DATE -> value.endsWith("Z") && runCatching { Instant.parse(value) }.isSuccess
        DocKind.DATE -> runCatching { LocalDateTime.parse(value.removeSuffix("Z")) }.isSuccess ||
            runCatching { LocalDate.parse(value) }.isSuccess
        DocKind.DURATION -> value.startsWith("P") && runCatching { Duration.parse(value) }.isSuccess
        DocKind.WHOLE -> whole.matches(value)
        DocKind.NUMBER -> number.matches(value)
        DocKind.YES_NO -> value == "true" || value == "false"
        DocKind.VERSION -> version.matches(value)
    }
    return when {
        valid -> null
        kind == DocKind.WHOLE -> "Whole numbers only"
        kind == DocKind.NUMBER -> "Numbers only"
        else -> kind.hint
    }
}

@Composable
internal fun DocumentDetailsSection(file: InputFile, run: (JobSpec) -> Unit) {
    val context = LocalContext.current
    var result by remember(file) { mutableStateOf<Result<List<MetaGroup>>?>(null) }
    LaunchedEffect(file) {
        result = withContext(Dispatchers.IO) {
            runCatching {
                val input = context.contentResolver.openInputStream(file.uri) ?: throw FileNotFoundException()
                documentGroups(readParts(input))
            }
        }
    }
    val loaded = result ?: return
    val groups = loaded.getOrNull()
    if (groups == null) {
        Text("Couldn't read, password maybe?")
    } else {
        MetadataEditor(groups) { edits -> run(editDocumentJob(file, edits)) }
    }
}

private fun isDetailFile(name: String) = name == META_PART || name in newParts

private fun readParts(input: InputStream): Map<String, XmlElement> {
    val parts = mutableMapOf<String, XmlElement>()
    val names = mutableSetOf<String>()
    ZipInputStream(input).use { zip ->
        while (true) {
            val entry = zip.nextEntry ?: break
            names += entry.name
            if (isDetailFile(entry.name)) parts[entry.name] = parseXml(zip.readBytes())
        }
    }
    if (names.isEmpty()) throw IOException("Not a readable document")
    if (TYPES_PART in names) {
        newParts.forEach { (name, part) -> if (name !in parts) parts[name] = parseXml(part.content.toByteArray()) }
    } else if (META_PART !in parts) {
        throw IOException("Not a readable document")
    }
    return parts
}

private fun documentGroups(parts: Map<String, XmlElement>): List<MetaGroup> = listOfNotNull(
    parts[CORE_PART]?.let { fieldGroup(CORE_PART, "Document", it, coreFields) },
    parts[APP_PART]?.let { fieldGroup(APP_PART, "App details", it, appFields) },
    parts[CUSTOM_PART]?.let { customGroup(CUSTOM_PART, customProperties(it)) },
    parts[META_PART]?.let { fieldGroup(META_PART, "Document", metaOf(it), metaFields) },
    parts[META_PART]?.let { customGroup(USER_GROUP, userProperties(it)) },
)

private fun metaOf(root: XmlElement): XmlElement =
    root.find(OFFICE, "meta") ?: throw IOException("The file looks damaged")

private val XmlElement.key: String get() = "$namespace|$localName"

private fun labelOf(localName: String): String = labels[localName] ?: readableName(localName)

private fun fieldGroup(id: String, title: String, parent: XmlElement, known: List<DocKnown>): MetaGroup {
    val found = parent.elements.filter { it.localName != "user-defined" }.groupBy { it.key }
    val editable = found.filterValues { same ->
        same.all { it.elements.isEmpty() && (it.text.isNotBlank() || it.attributes.isEmpty()) }
    }
    val kinds = known.associate { it.key to it.kind }
    val order = known.map { it.key }
    val keys = order.filter { it in editable } + editable.keys.filter { it !in order }

    fun field(key: String, value: String): MetaField {
        val kind = kinds[key] ?: if (editable[key].orEmpty().size > 1) DocKind.LIST else DocKind.TEXT
        val name = key.substringAfter('|')
        return MetaField(
            key = key,
            label = labelOf(name),
            value = value,
            multiline = kind == DocKind.LIST || name == "description",
            hint = kind.hint,
            problem = { problemWith(kind, it) },
        )
    }
    return MetaGroup(
        id = id,
        title = title,
        fields = keys.map { key -> field(key, valueOf(parent, key)) },
        readOnly = (found - editable.keys).values.flatten().flatMap { detailRows(it, labelOf(it.localName)) }
            .map { (label, value) -> label to value.take(MAX_VALUE_LENGTH) },
        addable = order.filter { it !in found }.map { field(it, "") },
    )
}

private fun detailRows(element: XmlElement, label: String): List<Pair<String, String>> {
    val attributes = element.attributes.filterKeys { !it.startsWith("xmlns") && ':' in it }
        .map { (name, value) -> "$label, ${readableName(name.substringAfter(':')).lowercase()}" to value }
    val text = if (element.elements.isEmpty()) listOf(element.text.trim()).filter { it.isNotEmpty() } else emptyList()
    return attributes + text.map { label to it } + element.elements.flatMap { detailRows(it, label) }
}

private fun valueOf(parent: XmlElement, key: String): String =
    parent.elements.filter { it.key == key }.joinToString("\n") { it.text.trim() }

private fun setField(parent: XmlElement, known: List<DocKnown>, key: String, value: String) {
    val existing = parent.elements.filter { it.key == key }
    val field = known.firstOrNull { it.key == key }
    val isList = field?.kind == DocKind.LIST || existing.size > 1
    val values = if (isList) valueLines(value) else listOf(value).filter { it.isNotBlank() }
    values.forEachIndexed { index, text ->
        val element = existing.getOrNull(index)
            ?: existing.firstOrNull()?.let { parent.add(it.name) }
            ?: addField(parent, field ?: return)
        element.text = text
    }
    parent.content.removeAll(existing.drop(values.size).toSet())
}

private fun addField(parent: XmlElement, field: DocKnown): XmlElement {
    if (field.prefix.isEmpty()) {
        return parent.add(siblingName(parent, field.localName))
    }
    val element = parent.add(field.prefix, field.namespace, field.localName)
    if (field.namespace == DC_TERMS) {
        element.declare("xsi", XSI)
        element.attributes["xsi:type"] = "${field.prefix}:W3CDTF"
    }
    return element
}

private class CustomProperty(val name: String, val owner: XmlElement, val valueElement: XmlElement?, val kind: DocKind?)

private fun customProperties(root: XmlElement): List<CustomProperty> =
    root.elements.filter { it.localName == "property" }.map { owner ->
        val value = owner.elements.singleOrNull()
        val kind = when (value?.localName) {
            "lpwstr", "lpstr", "bstr" -> DocKind.TEXT
            "i4", "int" -> DocKind.WHOLE
            "r4", "r8", "decimal" -> DocKind.NUMBER
            "bool" -> DocKind.YES_NO
            "filetime", "date" -> DocKind.UTC_DATE
            else -> null
        }
        CustomProperty(owner.attributes["name"].orEmpty(), owner, value, kind)
    }

private fun userProperties(root: XmlElement): List<CustomProperty> =
    metaOf(root).elements.filter { it.localName == "user-defined" }.map { owner ->
        val details = owner.attributes.mapKeys { it.key.substringAfter(':') }
        val kind = when (details["value-type"]) {
            null, "string" -> DocKind.TEXT
            "float" -> DocKind.NUMBER
            "boolean" -> DocKind.YES_NO
            "date" -> DocKind.DATE
            "time" -> DocKind.DURATION
            else -> null
        }
        CustomProperty(details["name"].orEmpty(), owner, owner, kind)
    }

private fun customGroup(id: String, properties: List<CustomProperty>): MetaGroup {
    val (editable, locked) = properties.partition { it.kind != null && it.name.isNotBlank() }
    return MetaGroup(
        id = id,
        title = "Custom details",
        fields = editable.distinctBy { it.name }.map { property ->
            val kind = property.kind ?: DocKind.TEXT
            MetaField(
                key = property.name,
                label = property.name,
                value = property.valueElement?.text.orEmpty().trim(),
                multiline = kind == DocKind.TEXT,
                hint = kind.hint,
                problem = { problemWith(kind, it) },
            )
        },
        readOnly = locked.flatMap { detailRows(it.owner, it.name) }
            .map { (label, value) -> label to value.take(MAX_VALUE_LENGTH) },
        custom = { name ->
            val match = properties.firstOrNull { it.name.equals(name, ignoreCase = true) }
            if (match == null) MetaField(name, name, multiline = true) else null
        },
    )
}

private fun setCustom(root: XmlElement, name: String, value: String) {
    val existing = customProperties(root).firstOrNull { it.name == name }
    when {
        value.isBlank() -> existing?.let { root.content.remove(it.owner) }
        existing != null -> existing.valueElement?.text = value
        else -> {
            val lastId = root.elements.mapNotNull { it.attributes["pid"]?.toIntOrNull() }.maxOrNull() ?: 1
            val property = root.add(siblingName(root, "property"))
            property.attributes["fmtid"] = CUSTOM_FORMAT
            property.attributes["pid"] = maxOf(lastId + 1, 2).toString()
            property.attributes["name"] = name
            property.add("vt", VALUE_TYPES, "lpwstr").text = value
        }
    }
}

private fun setUserDefined(root: XmlElement, name: String, value: String) {
    val meta = metaOf(root)
    val existing = userProperties(root).firstOrNull { it.name == name }
    when {
        value.isBlank() -> existing?.let { meta.content.remove(it.owner) }
        existing != null -> existing.owner.text = value
        else -> {
            val property = meta.add("meta", META, "user-defined")
            property.attributes["meta:name"] = name
            property.text = value
        }
    }
}

private fun editDocumentJob(file: InputFile, edits: MetaEdits) = JobSpec(
    title = "Edit details of ${file.name}",
    inputs = listOf(file.uri),
    steps = listOf(
        JobStep(file.name) {
            val original = tempCopy(file)
            val parts = readParts(original.inputStream())
            edits.of(CORE_PART).forEach { (key, value) -> setField(parts.getValue(CORE_PART), coreFields, key, value) }
            edits.of(APP_PART).forEach { (key, value) -> setField(parts.getValue(APP_PART), appFields, key, value) }
            edits.of(CUSTOM_PART).forEach { (name, value) -> setCustom(parts.getValue(CUSTOM_PART), name, value) }
            edits.of(META_PART).forEach { (key, value) ->
                setField(metaOf(parts.getValue(META_PART)), metaFields, key, value)
            }
            edits.of(USER_GROUP).forEach { (name, value) -> setUserDefined(parts.getValue(META_PART), name, value) }

            val changed = edits.keys.map { if (it == USER_GROUP) META_PART else it }.toSet()
            val edited = tempFile(".zip")
            writeDocument(original, edited, parts.filterKeys { it in changed })
            requireKept(refusedEdits(readParts(edited.inputStream()), edits))
            saveTemp(edited, file.name, file.mimeType)
        }
    ),
)

private fun refusedEdits(parts: Map<String, XmlElement>, edits: MetaEdits): List<String> {
    val saved = documentGroups(parts).associate { group -> group.id to group.fields.associateBy { it.key } }
    return edits.flatMap { (group, changes) ->
        changes.filterNot { (key, value) -> sameText(saved[group]?.get(key)?.value.orEmpty(), value) }
            .map { (key, _) -> labelOf(key.substringAfter('|')) }
    }
}

private fun writeDocument(original: File, target: File, changed: Map<String, XmlElement>) {
    ZipFile(original).use { source ->
        val missing = changed.keys.filter { source.getEntry(it) == null }
        ZipOutputStream(target.outputStream().buffered()).use { zip ->
            for (entry in source.entries()) {
                val part = changed[entry.name]
                when {
                    part != null -> writeEntry(zip, entry, xmlBytes(part), entry.time)
                    entry.name == "mimetype" ->
                        writeEntry(zip, entry, source.getInputStream(entry).use { it.readBytes() }, entry.time)
                    missing.isNotEmpty() && (entry.name == TYPES_PART || entry.name == RELATIONS_PART) -> {
                        val root = parseXml(source.getInputStream(entry).use { it.readBytes() })
                        if (entry.name == TYPES_PART) addContentTypes(root, missing) else addRelations(root, missing)
                        writeEntry(zip, entry, xmlBytes(root), entry.time)
                    }
                    else -> {
                        zip.putNextEntry(ZipEntry(entry.name).apply { time = entry.time })
                        source.getInputStream(entry).use { it.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
            }
            missing.forEach { name -> writeEntry(zip, ZipEntry(name), xmlBytes(changed.getValue(name))) }
        }
    }
}

private fun xmlBytes(root: XmlElement): ByteArray = (XML + root.toXml()).toByteArray()

private fun siblingName(root: XmlElement, localName: String): String {
    val prefix = root.name.substringBefore(':', "")
    return if (prefix.isEmpty()) localName else "$prefix:$localName"
}

private fun addContentTypes(root: XmlElement, names: List<String>) {
    names.forEach { name ->
        if (root.elements.any { it.attributes["PartName"] == "/$name" }) return@forEach
        val entry = root.add(siblingName(root, "Override"))
        entry.attributes["PartName"] = "/$name"
        entry.attributes["ContentType"] = newParts.getValue(name).contentType
    }
}

private fun addRelations(root: XmlElement, names: List<String>) {
    names.forEach { name ->
        val relation = newParts.getValue(name).relation
        if (root.elements.any { it.attributes["Type"] == relation }) return@forEach
        val ids = root.elements.mapNotNull { it.attributes["Id"] }
        val link = root.add(siblingName(root, "Relationship"))
        link.attributes["Id"] = generateSequence(1) { it + 1 }.map { "rIdDetails$it" }.first { it !in ids }
        link.attributes["Type"] = relation
        link.attributes["Target"] = name
    }
}

private const val XML = "<?xml version=\"1.0\" encoding=\"UTF-8\" standalone=\"yes\"?>"
private const val EMPTY_CORE = XML + "<cp:coreProperties " +
    "xmlns:cp=\"http://schemas.openxmlformats.org/package/2006/metadata/core-properties\"/>"
private const val EMPTY_APP = XML +
    "<Properties xmlns=\"http://schemas.openxmlformats.org/officeDocument/2006/extended-properties\"/>"
private const val EMPTY_CUSTOM = XML +
    "<Properties xmlns=\"http://schemas.openxmlformats.org/officeDocument/2006/custom-properties\"/>"
private const val EMPTY_META = XML + "<office:document-meta " +
    "xmlns:office=\"urn:oasis:names:tc:opendocument:xmlns:office:1.0\" office:version=\"1.2\">" +
    "<office:meta/></office:document-meta>"

private val thumbnailLink = Regex("<Relationship\\b[^>]*metadata/thumbnail[^>]*/>")
private val thumbnailListing = Regex("<manifest:file-entry\\b[^>]*Thumbnails/[^>]*/>")

internal fun JobScope.stripDocument(file: File): File {
    val output = tempFile(".zip")
    try {
        ZipFile(file).use { source ->
            ZipOutputStream(output.outputStream().buffered()).use { zip ->
                for (entry in source.entries()) {
                    val name = entry.name
                    if (name.startsWith("docProps/thumbnail") || name.startsWith("Thumbnails/")) continue
                    val data = source.getInputStream(entry).use { it.readBytes() }
                    writeEntry(zip, entry, strippedPart(name, data))
                }
            }
        }
    } catch (e: ZipException) {
        throw IOException("This is a catch all error so I really don't know what happened ", e)
    }
    return output
}

private fun JobScope.strippedPart(name: String, data: ByteArray): ByteArray = when {
    name == "meta.xml" -> EMPTY_META.toByteArray()
    name == "_rels/.rels" -> thumbnailLink.replace(data.decodeToString(), "").toByteArray()
    name == "META-INF/manifest.xml" -> thumbnailListing.replace(data.decodeToString(), "").toByteArray()
    name.startsWith("docProps/") && name.endsWith(".xml") -> when {
        "custom" in name -> EMPTY_CUSTOM
        "app" in name -> EMPTY_APP
        else -> EMPTY_CORE
    }.toByteArray()
    name.substringAfterLast('.').lowercase() in setOf("jpg", "jpeg", "png") -> {
        val picture = tempFile(".picture")
        picture.writeBytes(data)
        runCatching { stripPhoto(picture) }.fold({ picture.readBytes() }, { data }).also { picture.delete() }
    }
    else -> data
}

private fun writeEntry(zip: ZipOutputStream, original: ZipEntry, data: ByteArray, time: Long = 315_576_000_000) {
    val entry = ZipEntry(original.name)
    entry.time = time
    if (original.name == "mimetype") {
        entry.method = ZipEntry.STORED
        entry.size = data.size.toLong()
        entry.compressedSize = data.size.toLong()
        entry.crc = CRC32().apply { update(data) }.value
    }
    zip.putNextEntry(entry)
    zip.write(data)
    zip.closeEntry()
}
