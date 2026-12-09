package local.filetoolbox.metadata

import android.util.Xml
import java.io.IOException
import org.xmlpull.v1.XmlPullParser

internal class XmlElement(val name: String, val parent: XmlElement?) {
    val attributes = linkedMapOf<String, String>()
    val content = mutableListOf<Any>()

    val localName: String get() = name.substringAfter(':')
    val namespace: String get() = namespaceOf(name.substringBefore(':', "")).orEmpty()
    val elements: List<XmlElement> get() = content.filterIsInstance<XmlElement>()

    var text: String
        get() = content.filterIsInstance<String>().joinToString("")
        set(value) {
            content.clear()
            if (value.isNotEmpty()) content.add(value)
        }

    fun namespaceOf(prefix: String): String? =
        attributes[if (prefix.isEmpty()) "xmlns" else "xmlns:$prefix"] ?: parent?.namespaceOf(prefix)

    fun find(namespace: String, localName: String): XmlElement? {
        if (this.localName == localName && this.namespace == namespace) return this
        return elements.firstNotNullOfOrNull { it.find(namespace, localName) }
    }

    fun add(name: String): XmlElement = XmlElement(name, this).also { content.add(it) }

    fun add(prefix: String, namespace: String, localName: String): XmlElement {
        val child = add("$prefix:$localName")
        child.declare(prefix, namespace)
        return child
    }

    fun declare(prefix: String, namespace: String) {
        if (namespaceOf(prefix) != namespace) attributes["xmlns:$prefix"] = namespace
    }

    fun toXml(): String = StringBuilder().also { writeTo(it) }.toString()

    private fun writeTo(output: StringBuilder) {
        output.append('<').append(name)
        attributes.forEach { (key, value) ->
            output.append(' ').append(key).append("=\"").append(escaped(value, true)).append('"')
        }
        if (content.isEmpty()) {
            output.append("/>")
            return
        }
        output.append('>')
        content.forEach { part ->
            if (part is XmlElement) part.writeTo(output) else output.append(escaped(part.toString(), false))
        }
        output.append("</").append(name).append('>')
    }
}

private fun escaped(text: String, inAttribute: Boolean): String {
    val output = StringBuilder(text.length)
    var pos = 0
    while (pos < text.length) {
        val code = text.codePointAt(pos)
        pos += Character.charCount(code)
        when {
            code == '&'.code -> output.append("&amp;")
            code == '<'.code -> output.append("&lt;")
            code == '>'.code -> output.append("&gt;")
            code == '"'.code -> output.append("&quot;")
            code in 32..126 || (code == 10 && !inAttribute) -> output.append(code.toChar())
            code == 9 || code == 10 || code == 13 || code in 127..0xD7FF ||
                code in 0xE000..0xFFFD || code >= 0x10000 -> output.append("&#").append(code).append(';')
        }
    }
    return output.toString()
}

internal fun parseXml(data: ByteArray): XmlElement {
    val parser = Xml.newPullParser()
    parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
    parser.setFeature(XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
    parser.setInput(data.inputStream(), null)
    var current: XmlElement? = null
    while (true) {
        when (parser.next()) {
            XmlPullParser.START_TAG -> {
                val element = current?.add(parser.name) ?: XmlElement(parser.name, null)
                for (i in 0 until parser.attributeCount) {
                    element.attributes[parser.getAttributeName(i)] = parser.getAttributeValue(i)
                }
                current = element
            }
            XmlPullParser.TEXT -> current?.content?.add(parser.text.orEmpty())
            XmlPullParser.END_TAG -> {
                val closed = current ?: throw IOException("The file looks damaged")
                current = closed.parent ?: return closed
            }
            XmlPullParser.END_DOCUMENT -> throw IOException("The file looks damaged")
        }
    }
}

internal const val XMP_GROUP = "xmp"

private const val RDF = "http://www.w3.org/1999/02/22-rdf-syntax-ns#"
private const val DC = "http://purl.org/dc/elements/1.1/"
private const val XMP = "http://ns.adobe.com/xap/1.0/"
private const val RIGHTS = "http://ns.adobe.com/xap/1.0/rights/"
private const val PHOTOSHOP = "http://ns.adobe.com/photoshop/1.0/"
private const val EXIF = "http://ns.adobe.com/exif/1.0/"
private const val TIFF = "http://ns.adobe.com/tiff/1.0/"
private const val IPTC_CORE = "http://iptc.org/std/Iptc4xmpCore/1.0/xmlns/"
private const val IPTC_EXT = "http://iptc.org/std/Iptc4xmpExt/2008-02-29/"

private const val MAX_ROWS = 100

private val lockedNamespaces = listOf(
    "http://ns.google.com/photos/",
    "http://ns.adobe.com/hdr-gain-map/",
    "http://ns.adobe.com/xmp/note/",
    "http://ns.apple.com/HDRGainMap/",
)

private const val EMPTY_XMP = "<x:xmpmeta xmlns:x=\"adobe:ns:meta/\"><rdf:RDF xmlns:rdf=\"$RDF\">" +
    "<rdf:Description rdf:about=\"\"/></rdf:RDF></x:xmpmeta>"

private enum class XmpForm { TEXT, DATE, RATING, LANGUAGES, BAG, SEQ }

private class XmpKnown(
    val prefix: String,
    val namespace: String,
    val localName: String,
    val label: String,
    val form: XmpForm = XmpForm.TEXT,
) {
    val key = "$namespace|$localName"
}

private val knownXmp = listOf(
    XmpKnown("dc", DC, "title", "Title", XmpForm.LANGUAGES),
    XmpKnown("dc", DC, "description", "Caption", XmpForm.LANGUAGES),
    XmpKnown("dc", DC, "subject", "Keywords", XmpForm.BAG),
    XmpKnown("xmp", XMP, "Rating", "Rating", XmpForm.RATING),
    XmpKnown("xmp", XMP, "Label", "Label"),
    XmpKnown("dc", DC, "creator", "Creator", XmpForm.SEQ),
    XmpKnown("dc", DC, "rights", "Copyright", XmpForm.LANGUAGES),
    XmpKnown("xmpRights", RIGHTS, "UsageTerms", "Usage terms", XmpForm.LANGUAGES),
    XmpKnown("xmpRights", RIGHTS, "WebStatement", "Copyright page"),
    XmpKnown("photoshop", PHOTOSHOP, "Headline", "Headline"),
    XmpKnown("photoshop", PHOTOSHOP, "Credit", "Credit"),
    XmpKnown("photoshop", PHOTOSHOP, "Source", "Source"),
    XmpKnown("photoshop", PHOTOSHOP, "Instructions", "Instructions"),
    XmpKnown("photoshop", PHOTOSHOP, "AuthorsPosition", "Creator's job title"),
    XmpKnown("photoshop", PHOTOSHOP, "CaptionWriter", "Caption writer"),
    XmpKnown("photoshop", PHOTOSHOP, "DateCreated", "Date created", XmpForm.DATE),
    XmpKnown("xmp", XMP, "CreateDate", "Date digitized", XmpForm.DATE),
    XmpKnown("xmp", XMP, "ModifyDate", "Last changed", XmpForm.DATE),
    XmpKnown("xmp", XMP, "MetadataDate", "Details last changed", XmpForm.DATE),
    XmpKnown("xmp", XMP, "CreatorTool", "Made with"),
    XmpKnown("Iptc4xmpExt", IPTC_EXT, "PersonInImage", "People shown", XmpForm.BAG),
    XmpKnown("Iptc4xmpCore", IPTC_CORE, "Location", "Place"),
    XmpKnown("photoshop", PHOTOSHOP, "City", "City"),
    XmpKnown("photoshop", PHOTOSHOP, "State", "State or region"),
    XmpKnown("photoshop", PHOTOSHOP, "Country", "Country"),
    XmpKnown("Iptc4xmpCore", IPTC_CORE, "CountryCode", "Country code"),
)

private val xmpDate = Regex("""\d{4}(-\d{2}(-\d{2}(T\d{2}:\d{2}(:\d{2}(\.\d+)?)?(Z|[+-]\d{2}:\d{2})?)?)?)?""")

private fun problemWith(form: XmpForm?, value: String): String? = when (form) {
    XmpForm.RATING -> if (value in listOf("-1", "0", "1", "2", "3", "4", "5")) null else "0 to 5, or -1 for rejected"
    XmpForm.DATE -> if (xmpDate.matches(value)) null else "Example: 2026-12-08T14:30:00"
    else -> null
}

private class XmpProperty(
    val owner: XmlElement,
    val name: String,
    val namespace: String,
    val element: XmlElement?,
) {
    val localName: String get() = name.substringAfter(':')
    val key: String get() = "$namespace|$localName"
    val isLocked: Boolean get() = lockedNamespaces.any { namespace.startsWith(it) }

    private val array: XmlElement?
        get() {
            if (element == null || element.ownAttributes().isNotEmpty()) return null
            val list = element.elements.singleOrNull() ?: return null
            val isArray = list.namespace == RDF && list.localName in setOf("Bag", "Seq", "Alt")
            return if (isArray && list.elements.all { it.isPlain() }) list else null
        }

    val isList: Boolean get() = array?.let { it.localName != "Alt" } ?: false
    val isLanguages: Boolean get() = array?.localName == "Alt"

    val value: String?
        get() {
            if (element == null) return owner.attributes[name]
            if (element.isPlain()) return element.text.trim()
            val list = array ?: return null
            val items = list.elements
            if (list.localName == "Alt") {
                return if (items.all { "xml:lang" in it.attributes }) mainLanguage(items)?.text.orEmpty() else null
            }
            val texts = items.map { it.text.trim() }
            return if (texts.any { '\n' in it }) null else texts.joinToString("\n")
        }

    fun set(value: String) {
        val list = array
        when {
            element == null -> owner.attributes[name] = value
            list == null -> element.text = value
            list.localName == "Alt" -> {
                val main = mainLanguage(list.elements)
                if (main == null) {
                    list.addLanguage(value)
                } else {
                    val old = main.text
                    list.elements.filter { it.text == old }.forEach { it.text = value }
                }
            }
            else -> {
                list.content.clear()
                list.addItems(value)
            }
        }
    }

    fun remove() {
        if (element == null) owner.attributes.remove(name) else owner.content.remove(element)
    }

    fun rows(): List<Pair<String, String>> =
        element?.leaves(name) ?: listOf(name to owner.attributes[name].orEmpty())
}

private fun mainLanguage(items: List<XmlElement>): XmlElement? =
    items.firstOrNull { it.attributes["xml:lang"] == "x-default" } ?: items.firstOrNull()

private fun XmlElement.ownAttributes(): Map<String, String> =
    attributes.filterKeys { it != "xmlns" && !it.startsWith("xmlns:") && !it.startsWith("xml:") }

private fun XmlElement.isPlain(): Boolean = elements.isEmpty() && ownAttributes().isEmpty()

private fun XmlElement.rdfName(localName: String): String = name.substringBefore(':') + ":" + localName

private fun XmlElement.addLanguage(value: String) {
    val item = add(rdfName("li"))
    item.attributes["xml:lang"] = "x-default"
    item.text = value
}

private fun XmlElement.addItems(value: String) {
    valueLines(value).forEach { line -> add(rdfName("li")).text = line }
}

private fun XmlElement.leaves(path: String): List<Pair<String, String>> = buildList {
    ownAttributes().forEach { (key, value) ->
        if (namespaceOf(key.substringBefore(':', "")) != RDF || key.endsWith(":resource")) {
            add((if (key.endsWith(":resource")) path else "$path / ${key.substringAfter(':')}") to value)
        }
    }
    elements.forEach { child ->
        addAll(child.leaves(if (child.namespace == RDF) path else "$path / ${child.localName}"))
    }
    if (elements.isEmpty() && text.isNotBlank()) add(path to text.trim())
}

internal class Xmp(data: ByteArray?) {
    private val root = parseXml(data ?: EMPTY_XMP.toByteArray())
    private val rdf = root.find(RDF, "RDF") ?: throw IOException("The XMP data looks damaged")

    private fun properties(): List<XmpProperty> = rdf.elements.flatMap { owner ->
        val fromAttributes = owner.ownAttributes().keys.mapNotNull { name ->
            val namespace = owner.namespaceOf(name.substringBefore(':', ""))
            if (':' !in name || namespace == null || namespace == RDF) {
                null
            } else {
                XmpProperty(owner, name, namespace, null)
            }
        }
        fromAttributes + owner.elements.map { XmpProperty(owner, it.name, it.namespace, it) }
    }

    fun group(): MetaGroup {
        val all = properties()
        val editable = all.filter { !it.isLocked && it.value != null }.distinctBy { it.key }
        val order = knownXmp.withIndex().associate { (index, known) -> known.key to index }
        val present = all.map { it.key }.toSet()
        return MetaGroup(
            id = XMP_GROUP,
            title = "XMP",
            fields = editable.sortedBy { order[it.key] ?: Int.MAX_VALUE }.map { property ->
                val known = knownXmp.firstOrNull { it.key == property.key }
                val isList = property.isList
                MetaField(
                    key = property.key,
                    label = known?.label ?: property.name,
                    value = property.value.orEmpty(),
                    multiline = isList || property.isLanguages,
                    hint = if (isList) "One per line" else "",
                    problem = { problemWith(known?.form, it) },
                )
            },
            readOnly = all.filter { it.isLocked || it.value == null }
                .flatMap { it.rows() }
                .take(MAX_ROWS)
                .map { (label, value) -> label to value.take(MAX_VALUE_LENGTH) },
            addable = knownXmp.filter { it.key !in present }.map { known ->
                val isList = known.form == XmpForm.BAG || known.form == XmpForm.SEQ
                MetaField(
                    key = known.key,
                    label = known.label,
                    multiline = isList || known.form == XmpForm.LANGUAGES,
                    hint = if (isList) "One per line" else "",
                    problem = { problemWith(known.form, it) },
                )
            },
        )
    }

    fun value(key: String): String = properties().firstOrNull { it.key == key }?.value.orEmpty()

    fun set(key: String, value: String) {
        val existing = properties().filter { it.key == key }
        if (value.isBlank()) {
            existing.forEach { it.remove() }
            return
        }
        if (existing.isNotEmpty()) {
            existing.forEach { it.set(value) }
            return
        }
        val known = knownXmp.firstOrNull { it.key == key } ?: return
        val owner = rdf.elements.firstOrNull()
            ?: rdf.add(rdf.rdfName("Description")).also { it.attributes[rdf.rdfName("about")] = "" }
        val element = owner.add(known.prefix, known.namespace, known.localName)
        when (known.form) {
            XmpForm.LANGUAGES -> element.add(rdf.rdfName("Alt")).addLanguage(value)
            XmpForm.BAG -> element.add(rdf.rdfName("Bag")).addItems(value)
            XmpForm.SEQ -> element.add(rdf.rdfName("Seq")).addItems(value)
            else -> element.text = value
        }
    }

    fun removeLocation(withPlaceNames: Boolean): Boolean = removeAll {
        when (it.namespace) {
            EXIF -> it.localName.startsWith("GPS")
            PHOTOSHOP -> withPlaceNames && it.localName in setOf("City", "State", "Country")
            IPTC_CORE -> withPlaceNames && it.localName in setOf("Location", "CountryCode")
            IPTC_EXT -> withPlaceNames && it.localName in setOf("LocationCreated", "LocationShown")
            else -> false
        }
    }

    fun removeFormatDetails() {
        removeAll {
            it.isLocked || it.namespace == TIFF ||
                (it.namespace == EXIF && it.localName in setOf("PixelXDimension", "PixelYDimension"))
        }
    }

    private fun removeAll(matches: (XmpProperty) -> Boolean): Boolean {
        val found = properties().filter(matches)
        found.forEach { it.remove() }
        return found.isNotEmpty()
    }

    fun toPacket(): String =
        "<?xpacket begin=\"\" id=\"W5M0MpCehiHzreSzNTczkc9d\"?>${root.toXml()}<?xpacket end=\"w\"?>"
}
