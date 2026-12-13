package app.linkpoint.core.i18n

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Unit tests for [LocalizedMessage] and jargon-free core message catalogues
 * across en, fr, and ja.
 */
class LocalizedMessageTest {

    @Test fun resolvesAcrossShippedLanguagesWithNamedArgs() {
        val msg = LocalizedMessage.of(
            StringKeys.INVENTORY_OFFER_RECEIVED,
            "name" to "Ada Resident",
        )
        assertEquals("Inventory offer · Ada Resident", msg.resolve("en"))
        assertEquals("Offre d'inventaire · Ada Resident", msg.resolve("fr"))
        assertEquals("インベントリオファー · Ada Resident", msg.resolve("ja"))
        assertEquals(msg.resolve("fr"), StringsTable.text(msg, "fr"))
        assertEquals(msg.resolve("ja"), StringsTable.text(msg, "ja"))
    }

    @Test fun coreVoiceAndCommandMessagesContainNoProtocolOrCoreJargon() {
        val forbidden = listOf(
            "ProvisionVoiceAccountRequest",
            "ParcelVoiceInfoRequest",
            "VoiceSignalingRequest",
            "EventQueueGet",
            "UpdateAgentLanguage",
            "ICE",
            "WebRTC",
            "in core",
        )
        val keys = StringKeys.ALL
            .map { it.key }
            .filter {
                it.startsWith("voice.error.") ||
                    it.startsWith("cmd.") ||
                    it.startsWith("session.event_queue.") ||
                    it == StringKeys.SESSION_CAPS_SERVER_ERROR
            }
        for (key in keys) {
            for (lang in StringsTable.LANGUAGES) {
                val text = StringsTable.text(key, lang)
                for (term in forbidden) {
                    assertFalse(
                        "Key $key ($lang) should not expose '$term': $text",
                        text.contains(term, ignoreCase = false),
                    )
                }
            }
        }
    }
}
