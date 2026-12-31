package app.linkpoint.core.login

import app.linkpoint.core.llsd.Base64
import app.linkpoint.core.llsd.XmlLite

/**
 * The small slice of XML-RPC the login service speaks. Values map to Kotlin types:
 * string -> String, int/i4 -> Int, boolean -> Boolean, double -> Double, base64 -> ByteArray,
 * struct -> Map<String, Any?>, array -> List<Any?>.
 *
 * Moved from jvmMain to commonMain by the XML seam (docs/XML-SEAM-DESIGN.md):
 * the DOM reader is the common [XmlLite] parser and Base64 is the common
 * [app.linkpoint.core.llsd.Base64] codec. The writer is unchanged.
 */
object XmlRpc {
    fun methodCall(
        method: String,
        struct: Map<String, Any?>,
    ): String {
        val sb = StringBuilder("<?xml version=\"1.0\"?>\n<methodCall>\n<methodName>")
        sb.append(escape(method)).append("</methodName>\n<params>\n<param>\n")
        writeValue(sb, struct)
        sb.append("\n</param>\n</params>\n</methodCall>\n")
        return sb.toString()
    }

    private fun writeValue(
        sb: StringBuilder,
        v: Any?,
    ) {
        sb.append("<value>")
        when (v) {
            null -> sb.append("<string></string>")
            is Boolean -> sb.append("<boolean>").append(if (v) 1 else 0).append("</boolean>")
            is Int -> sb.append("<int>").append(v).append("</int>")
            is Double -> sb.append("<double>").append(v).append("</double>")
            is String -> sb.append("<string>").append(escape(v)).append("</string>")
            is Map<*, *> -> {
                sb.append("<struct>")
                for ((k, x) in v) {
                    sb.append("<member><name>").append(escape(k.toString())).append("</name>")
                    writeValue(sb, x)
                    sb.append("</member>")
                }
                sb.append("</struct>")
            }
            is Iterable<*> -> {
                sb.append("<array><data>")
                for (x in v) writeValue(sb, x)
                sb.append("</data></array>")
            }
            else -> throw IllegalArgumentException("Cannot encode ${v::class.simpleName} as XML-RPC")
        }
        sb.append("</value>")
    }

    class Fault(
        val code: Int,
        val text: String,
    ) : Exception("XML-RPC fault $code: $text")

    /** Parse a methodResponse. Returns the single result value; throws [Fault] for a fault response. */
    fun parseResponse(xml: String): Any? {
        val root =
            try {
                XmlLite.parse(xml)
            } catch (e: Exception) {
                throw IllegalArgumentException("The server's response was not valid XML", e)
            }
        require(root.tag == "methodResponse") { "Not an XML-RPC response" }
        val fault = root.children.firstOrNull { it.tag == "fault" }
        if (fault != null) {
            val value = parseValue(fault.children.first { it.tag == "value" }) as? Map<*, *>
            throw Fault(
                (value?.get("faultCode") as? Int) ?: 0,
                value?.get("faultString")?.toString() ?: "Unknown fault",
            )
        }
        val params =
            root.children.firstOrNull { it.tag == "params" } ?: throw IllegalArgumentException("No params in response")
        val param = params.children.first { it.tag == "param" }
        return parseValue(param.children.first { it.tag == "value" })
    }

    private fun parseValue(value: XmlLite.Element): Any? {
        val inner = value.children.firstOrNull() ?: return value.text
        val text = inner.text
        return when (inner.tag) {
            "string" -> text
            "int", "i4", "i8" ->
                text.trim().toLongOrNull()?.let {
                    if (it in
                        Int.MIN_VALUE..Int.MAX_VALUE
                    ) {
                        it.toInt()
                    } else {
                        it
                    }
                }
                    ?: 0
            "boolean" -> text.trim() == "1" || text.trim().equals("true", true)
            "double" -> text.trim().toDoubleOrNull() ?: 0.0
            "base64" -> Base64.decode(text.trim())
            "dateTime.iso8601" -> text.trim()
            "nil" -> null
            "struct" -> {
                val map = LinkedHashMap<String, Any?>(inner.children.size)
                for (member in inner.children) {
                    if (member.tag != "member") continue
                    val parts = member.children
                    val name = parts.first { it.tag == "name" }.text
                    map[name] = parseValue(parts.first { it.tag == "value" })
                }
                map
            }
            "array" -> {
                val data = inner.children.first { it.tag == "data" }
                val result = ArrayList<Any?>(data.children.size)
                for (child in data.children) {
                    if (child.tag == "value") {
                        result.add(parseValue(child))
                    }
                }
                result
            }
            else -> throw IllegalArgumentException("Unknown XML-RPC type <${inner.tag}>")
        }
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
}
