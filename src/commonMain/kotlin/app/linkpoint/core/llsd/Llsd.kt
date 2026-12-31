package app.linkpoint.core.llsd

import app.linkpoint.base.Uuid

/**
 * LLSD (Linden Lab Structured Data) in its XML form, as used by capabilities and the event queue.
 *
 * Values map to plain Kotlin types: undef -> null, boolean -> Boolean, integer -> Int,
 * real -> Double, string/uri -> String, uuid -> [Uuid], date -> [LlsdDate], binary -> ByteArray,
 * map -> Map<String, Any?>, array -> List<Any?>.
 *
 * Moved from jvmMain to commonMain by the XML seam (docs/XML-SEAM-DESIGN.md):
 * the DOM reader is the common [XmlLite] parser, Base64 is the common
 * [Base64] codec, and the uuid type is the common [Uuid] (strict-canonical
 * parse — see docs/UUID-DECISION.md; wire UUIDs are canonical by spec).
 * The writer below is the pre-seam string-building unchanged.
 */
data class LlsdDate(
    val iso: String,
)

object Llsd {
    fun parseXml(xml: String): Any? {
        // XmlLite is stronger than the DOM setup it replaces: it rejects any
        // DOCTYPE outright and never resolves external entities, so there is
        // nothing to configure.
        val root = XmlLite.parse(xml)
        require(root.tag == "llsd") { "Not an LLSD document" }
        val first = root.children.firstOrNull() ?: return null
        return parseElement(first)
    }

    fun parseXml(bytes: ByteArray): Any? = parseXml(bytes.decodeToString())

    private fun parseElement(e: XmlLite.Element): Any? {
        val text = e.text
        return when (e.tag) {
            "undef" -> null
            "boolean" -> text.trim().let { it == "1" || it.equals("true", true) }
            "integer" ->
                text
                    .trim()
                    .ifEmpty { "0" }
                    .toLong()
                    .toInt()
            "real" -> text.trim().ifEmpty { "0" }.toDouble()
            "string" -> text
            "uri" -> text
            "uuid" -> text.trim().let { if (it.isEmpty()) NIL_UUID else Uuid.fromString(it) }
            "date" -> LlsdDate(text.trim())
            "binary" -> Base64.decode(text.trim())
            "map" -> {
                val kids = e.children
                val map = LinkedHashMap<String, Any?>(kids.size / 2)
                var i = 0
                while (i + 1 < kids.size) {
                    require(kids[i].tag == "key") { "Expected <key> in LLSD map" }
                    map[kids[i].text] = parseElement(kids[i + 1])
                    i += 2
                }
                map
            }
            "array" -> e.children.map { parseElement(it) }
            else -> throw IllegalArgumentException("Unknown LLSD element <${e.tag}>")
        }
    }

    fun toXml(value: Any?): String {
        val sb = StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?><llsd>")
        write(sb, value)
        return sb.append("</llsd>").toString()
    }

    private fun write(
        sb: StringBuilder,
        v: Any?,
    ) {
        when (v) {
            null -> sb.append("<undef />")
            is Boolean -> writeBoolean(sb, v)
            is Int -> sb.append("<integer>").append(v).append("</integer>")
            is Long -> sb.append("<integer>").append(v.toInt()).append("</integer>")
            is Double -> sb.append("<real>").append(v).append("</real>")
            is Float -> sb.append("<real>").append(v.toDouble()).append("</real>")
            is String -> sb.append("<string>").append(escape(v)).append("</string>")
            is Uuid -> sb.append("<uuid>").append(v).append("</uuid>")
            is LlsdDate -> sb.append("<date>").append(escape(v.iso)).append("</date>")
            is ByteArray -> sb.append("<binary encoding=\"base64\">").append(Base64.encode(v)).append("</binary>")
            is Map<*, *> -> writeMap(sb, v)
            is Iterable<*> -> writeArray(sb, v)
            else -> throw IllegalArgumentException("Cannot encode ${v::class.simpleName} as LLSD")
        }
    }

    private fun writeBoolean(
        sb: StringBuilder,
        v: Boolean,
    ) {
        sb.append("<boolean>").append(if (v) "1" else "0").append("</boolean>")
    }

    private fun writeMap(
        sb: StringBuilder,
        v: Map<*, *>,
    ) {
        sb.append("<map>")
        for ((k, x) in v) {
            sb.append("<key>").append(escape(k.toString())).append("</key>")
            write(sb, x)
        }
        sb.append("</map>")
    }

    private fun writeArray(
        sb: StringBuilder,
        v: Iterable<*>,
    ) {
        sb.append("<array>")
        for (x in v) write(sb, x)
        sb.append("</array>")
    }

    private fun escape(s: String) =
        buildString(s.length) {
            for (c in s) {
                when (c) {
                    '&' -> append("&amp;")
                    '<' -> append("&lt;")
                    '>' -> append("&gt;")
                    else -> append(c)
                }
            }
        }

    val NIL_UUID: Uuid = Uuid.ZERO
}

@Suppress("UNCHECKED_CAST")
fun Any?.asLlsdMap(): Map<String, Any?>? = this as? Map<String, Any?>

@Suppress("UNCHECKED_CAST")
fun Any?.asLlsdList(): List<Any?>? = this as? List<Any?>
