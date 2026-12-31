package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Base64
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.XmlLite
import app.linkpoint.core.llsd.asLlsdList
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.login.XmlRpc
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The XML seam's ported tests (docs/XML-SEAM-DESIGN.md, migration step 1):
 * the LLSD round-trip and DOCTYPE-rejection tests and the XML-RPC
 * methodCall assertions moved here from the JVM `LoginTest` when `Llsd`
 * and `XmlRpc` moved to commonMain. `LoginTest` keeps the end-to-end
 * versions that exercise `LoginClient` (which itself moved to commonMain
 * later, with seam #3 step 4 — the split stays: this file pins the seam,
 * `LoginTest` pins the client); the methodCall test below pins the same
 * wire assertions against a params map of the shape
 * `LoginClient.buildParams` produces.
 */
class LlsdXmlTest {
    @Test fun llsdRoundTrip() {
        val id = Uuid.random()
        val v = mapOf("a" to 1, "b" to listOf("x&y", 2.5, true, null, id), "c" to byteArrayOf(1, 2, 3))
        val back = Llsd.parseXml(Llsd.toXml(v)).asLlsdMap()!!
        assertEquals(1, back["a"])
        val list = back["b"].asLlsdList()!!
        assertEquals("x&y", list[0])
        assertEquals(2.5, list[1])
        assertEquals(true, list[2])
        assertNull(list[3])
        assertEquals(id, list[4])
        assertTrue((back["c"] as ByteArray).contentEquals(byteArrayOf(1, 2, 3)))
    }

    @Test fun llsdRejectsDoctype() {
        // The XXE test: under the DOM parser the disallow-doctype feature
        // made this throw; XmlLite rejects any DOCTYPE by construction.
        assertFailsWith<IllegalArgumentException> {
            Llsd.parseXml("""<!DOCTYPE llsd [<!ENTITY x "y">]><llsd><string>&x;</string></llsd>""")
        }
    }

    @Test fun llsdDoubleFormattingVectors() {
        // Design check item: Double.toString() formatting parity for extreme
        // values (the pre-seam round-trip covered only 2.5). The writer
        // appends the Double via StringBuilder, i.e. Double.toString.
        assertTrue(Llsd.toXml(1.0e-7).contains("<real>1.0E-7</real>"))
        assertTrue(Llsd.toXml(1.0e20).contains("<real>1.0E20</real>"))
        assertEquals(1.0e-7, Llsd.parseXml(Llsd.toXml(1.0e-7)))
        assertEquals(1.0e20, Llsd.parseXml(Llsd.toXml(1.0e20)))
    }

    @Test fun llsdParsesWrappedBinaryAndSkipsAttributes() {
        // A server-sent <binary> may be line-wrapped; the encoding attribute
        // is parsed past and ignored, as the DOM reader ignored it.
        val back =
            Llsd.parseXml(
                """<llsd><binary encoding="base64">Zm9v
YmFy</binary></llsd>""",
            ) as ByteArray
        assertTrue(back.contentEquals("foobar".encodeToByteArray()))
    }

    @Test fun xmlRpcMethodCallCarriesIdentityAndNoRawDeviceId() {
        // The params shape LoginClient.buildParams produces: identity fields
        // in the clear, the password only as its "$1$" hash, the device only
        // as the mac/id0 hashes — never the raw device id or password.
        val params =
            mapOf(
                "channel" to "Linkpoint Viewer",
                "agree_to_tos" to true,
                "passwd" to "$1$5ebe2294ecd0e0f08eab7690d2a6ee69",
                "mac" to "9421e53f0d2ee3c32f5081d447911d98",
                "id0" to "1a6fd60a34f639eee11bf9e6b9689441",
            )
        val xml = XmlRpc.methodCall("login_to_simulator", params)
        assertTrue(xml.contains("<name>channel</name><value><string>Linkpoint Viewer</string>"))
        assertTrue(xml.contains("<name>agree_to_tos</name><value><boolean>1</boolean>"))
        assertFalse(xml.contains("dev-1"))
        assertFalse(xml.contains("secret"))
    }

    @Test fun xmlRpcFaultThrowsFault() {
        val xml =
            "<methodResponse><fault><value><struct>" +
                "<member><name>faultCode</name><value><int>4</int></value></member>" +
                "<member><name>faultString</name><value><string>boom</string></value></member>" +
                "</struct></value></fault></methodResponse>"
        val e = assertFailsWith<XmlRpc.Fault> { XmlRpc.parseResponse(xml) }
        assertEquals(4, e.code)
        assertEquals("boom", e.text)
    }

    @Test fun xmlRpcRejectsNonXml() {
        val e = assertFailsWith<IllegalArgumentException> { XmlRpc.parseResponse("not xml at all") }
        assertEquals("The server's response was not valid XML", e.message)
    }

    @Test fun base64Rfc4648Vectors() {
        // RFC 4648 §10 test vectors, both directions.
        val vectors =
            listOf(
                "" to "",
                "f" to "Zg==",
                "fo" to "Zm8=",
                "foo" to "Zm9v",
                "foob" to "Zm9vYg==",
                "fooba" to "Zm9vYmE=",
                "foobar" to "Zm9vYmFy",
            )
        for ((raw, encoded) in vectors) {
            assertEquals(encoded, Base64.encode(raw.encodeToByteArray()))
            assertTrue(Base64.decode(encoded).contentEquals(raw.encodeToByteArray()))
        }
    }

    @Test fun base64DecodeIsMimeTolerant() {
        // Line breaks and stray whitespace inside the data are ignored,
        // matching Base64.getMimeDecoder(); unpadded final units decode.
        assertTrue(Base64.decode("Zm9v\r\nYmFy").contentEquals("foobar".encodeToByteArray()))
        assertTrue(Base64.decode("Q Q==").contentEquals(byteArrayOf(65)))
        assertTrue(Base64.decode("Zm9vYg").contentEquals("foob".encodeToByteArray()))
    }

    @Test fun xmlLiteRejectsDeepNestingWithoutStackOverflow() {
        val deepLlsd = "<llsd>" + "<array>".repeat(10_000) + "</array>".repeat(10_000) + "</llsd>"
        assertFailsWith<IllegalArgumentException> { XmlLite.parse(deepLlsd) }
        assertFailsWith<IllegalArgumentException> { Llsd.parseXml(deepLlsd) }

        val deepRpc = "<methodResponse>" + "<a>".repeat(10_000) + "</a>".repeat(10_000) + "</methodResponse>"
        assertFailsWith<IllegalArgumentException> { XmlRpc.parseResponse(deepRpc) }
    }

    @Test fun xmlLiteEnforcesExactMaxDepthBoundary() {
        val atLimit = "<a>".repeat(4) + "ok" + "</a>".repeat(4)
        val root = XmlLite.parse(atLimit, maxDepth = 4)
        assertEquals("a", root.tag)

        val overLimit = "<a>".repeat(5) + "no" + "</a>".repeat(5)
        assertFailsWith<IllegalArgumentException> { XmlLite.parse(overLimit, maxDepth = 4) }

        val selfClosingOverLimit = "<a>".repeat(4) + "<b/>" + "</a>".repeat(4)
        assertFailsWith<IllegalArgumentException> { XmlLite.parse(selfClosingOverLimit, maxDepth = 4) }

        assertFailsWith<IllegalArgumentException> { XmlLite.parse("<a/>", maxDepth = 0) }
        assertFailsWith<IllegalArgumentException> { XmlLite.parse("<a/>", maxDepth = -1) }
    }

    @Test fun xmlLiteStoresDirectTextOnlyWithoutAncestorDuplication() {
        val payload = "x".repeat(20_000)
        val ampXml =
            "<llsd>" + "<array>".repeat(32) + "<string>" + payload + "</string>" + "</array>".repeat(32) + "</llsd>"
        val root = XmlLite.parse(ampXml)

        fun totalTextLength(el: XmlLite.Element): Int = el.text.length + el.children.sumOf { totalTextLength(it) }

        assertEquals("", root.text)
        assertEquals(20_000, totalTextLength(root))

        // Mixed direct text around a child element keeps only direct text on the parent.
        val mixed = XmlLite.parse("<a>hello<b>world</b>!</a>")
        assertEquals("hello!", mixed.text)
        assertEquals("world", mixed.children.single().text)
    }

    @Test fun xmlLitePreservesBomEntitiesCdataAndLineEndings() {
        val xml =
            "\uFEFF<?xml version=\"1.0\"?><!-- comment -->" +
                "<llsd><string>a&amp;b&#65;&#x42;<![CDATA[<c>\r\nd\re]]></string></llsd>"
        val parsed = Llsd.parseXml(xml)
        assertEquals("a&bAB<c>\nd\ne", parsed)
    }

    @Test fun xmlLiteUsesEmptyCollectionsForAttributeFreeAndLeafElements() {
        val root = XmlLite.parse("""<root><leaf>hello</leaf><empty/><attr k="v">x</attr></root>""")
        assertTrue(root.attributes === emptyMap<String, String>())
        assertEquals(3, root.children.size)

        val leaf = root.children[0]
        assertTrue(leaf.attributes === emptyMap<String, String>())
        assertTrue(leaf.children === emptyList<XmlLite.Element>())
        assertEquals("hello", leaf.text)

        val empty = root.children[1]
        assertTrue(empty.attributes === emptyMap<String, String>())
        assertTrue(empty.children === emptyList<XmlLite.Element>())
        assertEquals("", empty.text)

        val withAttr = root.children[2]
        assertEquals(mapOf("k" to "v"), withAttr.attributes)
        assertTrue(withAttr.children === emptyList<XmlLite.Element>())
        assertEquals("x", withAttr.text)
    }

    @Test fun xmlLiteHandlesSingleRunAndMultiRunTextWithEntitiesCdataAndCrLf() {
        assertEquals("plain text", XmlLite.parse("<t>plain text</t>").text)
        assertEquals("", XmlLite.parse("<t></t>").text)
        assertEquals("&", XmlLite.parse("<t>&amp;</t>").text)
        assertEquals("a&b<c>d\"e'f", XmlLite.parse("<t>a&amp;b&lt;c&gt;d&quot;e&apos;f</t>").text)
        assertEquals("line1\nline2\nline3\n", XmlLite.parse("<t>line1\r\nline2\rline3\r\n</t>").text)
        assertEquals("pre<mid>\npost", XmlLite.parse("<t>pre<![CDATA[<mid>\r\n]]>post</t>").text)
        assertEquals("only cdata\nend", XmlLite.parse("<t><![CDATA[only cdata\rend]]></t>").text)
        assertEquals("ab", XmlLite.parse("<t>a<!-- skipped -->b</t>").text)
        assertEquals("a\rb", XmlLite.parse("<t>a&#13;b</t>").text)
    }

    @Test fun xmlLiteRejectsMismatchedAndMalformedClosingTags() {
        assertFailsWith<IllegalArgumentException> { XmlLite.parse("<a>hello</b>") }
        assertFailsWith<IllegalArgumentException> { XmlLite.parse("<a>hello</ab>") }
        assertFailsWith<IllegalArgumentException> { XmlLite.parse("<ab>hello</a>") }
        assertFailsWith<IllegalArgumentException> { XmlLite.parse("<a>hello</>") }
        assertFailsWith<IllegalArgumentException> { XmlLite.parse("<a>hello</a") }
    }

    @Test fun xmlRpcParsesBareValueTextAndContainers() {
        val xml =
            """<methodResponse><params><param><value><struct>""" +
                """<member><name>bare</name><value>hello &amp; world</value></member>""" +
                """<member><name>items</name><value><array><data>""" +
                """<value>first</value><value><int>42</int></value><value><string>third</string></value>""" +
                """</data></array></value></member>""" +
                """</struct></value></param></params></methodResponse>"""
        val map = XmlRpc.parseResponse(xml).asLlsdMap()!!
        assertEquals("hello & world", map["bare"])
        assertEquals(listOf("first", 42, "third"), map["items"])
    }
}
