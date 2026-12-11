package app.linkpoint.core.inventory

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Canonical notecard codec vectors (base consolidation, 2026-12-10).
 * Ported from the Android core test of the same name (JUnit to
 * kotlin.test, Charsets to common encode/decode), plus the CR pin:
 * encode does not normalize CR, decode normalizes CRLF to LF.
 */
class NotecardParserTest {

    @Test
    fun extractsMultiByteUtf8BodyFromLindenTextVersion2WithoutTrailingBrace() {
        val expected = "Café naïve — 東京タワー — 🚀✨\nSecond line with } braces { inside body!"
        val encoded = NotecardParser.encodeLindenNotecard(expected)
        val actual = NotecardParser.extractBodyText(encoded)
        assertEquals(expected, actual)
    }

    @Test
    fun handlesEmbeddedItemsBlockWithNestedBracesBeforeOuterTextLength() {
        val body = "Rules of the region:\n1. Be kind.\n2. Have fun!"
        val bodyBytes = body.encodeToByteArray()
        val header = """
            Linden text version 2
            {
            LLEmbeddedItems version 1
            {
            count 1
            {
            ext char index 0
            inv_item	0
            	{
            	item_id	11111111-2222-3333-4444-555555555555
            	name	Embedded Landmark|
            	}
            }
            }
            Text length ${bodyBytes.size}
        """.trimIndent() + "\n"
        val wire = header.encodeToByteArray() + bodyBytes + "\n}\n".encodeToByteArray()

        assertEquals(body, NotecardParser.extractBodyText(wire))
    }

    @Test
    fun handlesCrlfLineEndingsAndEmptyNotecard() {
        val emptyWire = "Linden text version 1\r\n{\r\nText length 0\r\n}\r\n".encodeToByteArray()
        assertEquals("", NotecardParser.extractBodyText(emptyWire))

        val crlfBody = "Line A\r\nLine B"
        val crlfBytes = crlfBody.encodeToByteArray()
        val crlfWire = ("Linden text version 2\r\n{\r\nLLEmbeddedItems version 1\r\n{\r\ncount 0\r\n}\r\nText length ${crlfBytes.size}\r\n")
            .encodeToByteArray() + crlfBytes + "\r\n}\r\n".encodeToByteArray()
        assertEquals("Line A\nLine B", NotecardParser.extractBodyText(crlfWire))
    }

    @Test
    fun fallsBackToPlainUtf8WhenNoLindenHeaderPresent() {
        val plain = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "Plain OpenSim text asset — привет!".encodeToByteArray()
        assertEquals("Plain OpenSim text asset — привет!", NotecardParser.extractBodyText(plain))
    }

    @Test
    fun encodeDoesNotNormalizeCrAndPinsByteLength() {
        // The canonical-encoder decision: the live Android upload path
        // never normalized CR on encode; the dead twin that did is
        // superseded. Text length counts the body bytes as given.
        val body = "Line A\r\nLine B\rLine C"
        val encoded = NotecardParser.encodeLindenNotecard(body)
        val header = encoded.decodeToString()
        assertTrue(header.contains("Text length ${body.encodeToByteArray().size}\n"))
        // Decode normalizes CRLF to LF; a lone CR survives.
        assertEquals("Line A\nLine B\rLine C", NotecardParser.extractBodyText(encoded))
    }
}
