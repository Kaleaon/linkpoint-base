package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.i18n.LanguagePreference
import app.linkpoint.core.i18n.LanguageResolver
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.model.ViewerNotice
import app.linkpoint.core.net.HttpResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/**
 * U-63 session-level tests (scripted socket only — no live sockets,
 * Joe's rule): the UpdateAgentLanguage cap POST after login / region
 * change / preference change, the purge-cache flag (EXT-8308), and the
 * routed notice text (en word-for-word identical to the old literals).
 * Harness modeled on CameraSessionTest.
 */
class LanguageSessionTest {
    private val agent = Uuid(100L, 1L)
    private val sessionId = Uuid(200L, 2L)
    private val root = Uuid(300L, 3L)

    private fun <T> runSession(
        offerLangCap: Boolean = true,
        block: suspend (SessionHarness<FakeHttp>) -> T,
    ): T =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            try {
                val socket = ScriptedSocket()
                val http =
                    FakeHttp { url, _ ->
                        when (url) {
                            "http://test/seed" -> {
                                val caps =
                                    if (offerLangCap) {
                                        mapOf("UpdateAgentLanguage" to "http://test/lang")
                                    } else {
                                        emptyMap<String, Any?>()
                                    }
                                HttpResponse(200, Llsd.toXml(caps).encodeToByteArray())
                            }
                            else -> HttpResponse(200, ByteArray(0))
                        }
                    }
                val session = newSession(scope, socket, http)
                val h = SessionHarness(session, socket, http)
                connect(
                    h.session,
                    h.socket,
                    agent,
                    sessionId,
                    ConnectOptions(
                        seedCapability = "http://test/seed",
                        inventoryRootId = root,
                        inventorySkeleton = listOf(InventoryFolder(root, null, "My Inventory", 8, 1)),
                    ),
                )
                await("region settled") {
                    h.session.region.value
                        ?.position != null
                }
                block(h)
            } finally {
                scope.cancel()
            }
        }

    private fun langPosts(h: SessionHarness<FakeHttp>): List<String> =
        h.http.requests
            .filter { it.first == "http://test/lang" }
            .map { it.second }

    @Test fun postsLanguageToCapAfterLogin() =
        runSession { h ->
            await("language POST after login") { langPosts(h).isNotEmpty() }
            val body = langPosts(h).first()
            // The official body (LLAgentLanguage::update): {language, language_is_public}.
            val grid = LanguageResolver.gridCode(h.session.resolvedLanguage())
            assertTrue("body carries the language key", body.contains("language"))
            assertTrue("body carries the grid code $grid", body.contains(grid))
            assertTrue("body carries the public flag", body.contains("language_is_public"))
        }

    @Test fun noPostWhenCapAbsent() =
        runSession(offerLangCap = false) { h ->
            Thread.sleep(500)
            assertTrue(langPosts(h).isEmpty())
            assertFalse(h.session.updateAgentLanguage())
        }

    @Test fun preferenceChangeRepostsAndSetsPurgeFlag() =
        runSession { h ->
            await("language POST after login") { langPosts(h).isNotEmpty() }
            // Force the resolved language to en first, so the fr change below
            // is a change regardless of the test host's system language.
            h.session.updateLanguagePreference(LanguagePreference(language = "en"))
            h.session.markLanguageCachePurged()
            assertFalse(h.session.languagePreference.value.purgeCacheOnNextStartup)
            val before = langPosts(h).size
            h.session.updateLanguagePreference(LanguagePreference(language = "fr"))
            await("language POST after preference change") { langPosts(h).size > before }
            val body = langPosts(h).last()
            assertTrue("re-post carries the new grid code", body.contains(">fr<") || body.contains("fr"))
            assertTrue("resolved language changed", h.session.resolvedLanguage() == "fr")
            assertTrue(
                "purge flag set on language change (EXT-8308)",
                h.session.languagePreference.value.purgeCacheOnNextStartup,
            )
            h.session.markLanguageCachePurged()
            assertFalse(h.session.languagePreference.value.purgeCacheOnNextStartup)
        }

    @Test fun sameLanguageChangeSetsNoPurgeFlag() =
        runSession { h ->
            await("language POST after login") { langPosts(h).isNotEmpty() }
            val resolved = h.session.resolvedLanguage()
            h.session.updateLanguagePreference(LanguagePreference(language = resolved))
            assertFalse(h.session.languagePreference.value.purgeCacheOnNextStartup)
        }

    @Test fun togglingLanguageIsPublicAlonePostsWithoutPurgeFlag() =
        runSession { h ->
            await("language POST after login") { langPosts(h).isNotEmpty() }
            val resolved = h.session.resolvedLanguage()
            h.session.updateLanguagePreference(LanguagePreference(language = resolved, languageIsPublic = true))
            h.session.markLanguageCachePurged()
            assertFalse(h.session.languagePreference.value.purgeCacheOnNextStartup)

            val before = langPosts(h).size
            h.session.updateLanguagePreference(LanguagePreference(language = resolved, languageIsPublic = false))
            await("language POST after toggling languageIsPublic") { langPosts(h).size > before }

            val body = langPosts(h).last()
            assertTrue("re-post carries language_is_public", body.contains("language_is_public"))
            assertTrue(
                "re-post carries false boolean",
                body.contains("<boolean>0</boolean>") || body.contains("<boolean>false</boolean>"),
            )
            assertFalse(
                "languageIsPublic toggle alone must not set purge flag",
                h.session.languagePreference.value.purgeCacheOnNextStartup,
            )
            assertFalse(h.session.languagePreference.value.languageIsPublic)
        }

    @Test fun preferencePersistsThroughSerialize() =
        runSession { h ->
            h.session.updateLanguagePreference(LanguagePreference(language = "ja", languageIsPublic = false))
            val text = h.session.languagePreferenceText()
            h.session.loadLanguagePreference(text)
            assertEquals("ja", h.session.languagePreference.value.language)
            assertFalse(h.session.languagePreference.value.languageIsPublic)
            h.session.loadLanguagePreference(null)
            assertEquals(LanguagePreference.DEFAULT, h.session.languagePreference.value)
        }

    @Test fun routedNoticeTextIsEnglishIdentical() =
        runSession { h ->
            // The camera-preset error is one of the 27 routed core-owned
            // messages: the en text must be word-for-word the old literal.
            // The collector subscribes BEFORE the emission (events flow
            // replay=0 — the U-62 test lesson). UNDISPATCHED makes the
            // subscription synchronous: a plain launch + yield() is not
            // enough in a loaded full suite, where the collector may not
            // have run before applyCameraPreset emits and tryEmit drops it.
            val seen = CopyOnWriteArrayList<ViewerNotice>()
            val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
            val job = scope.launch(start = CoroutineStart.UNDISPATCHED) { h.session.notices.collect { seen += it } }
            assertFalse(h.session.applyCameraPreset("No Such Preset"))
            // Match the specific notice, not the first error: a flaked
            // handshake in a loaded suite can emit its own circuit error
            // first, and the collector sees every notice the session emits.
            await("routed error notice") {
                seen.any { it is ViewerNotice.Error && it.text == "No camera preset named \"No Such Preset\"" }
            }
            val err =
                seen.first {
                    it is ViewerNotice.Error && it.text == "No camera preset named \"No Such Preset\""
                } as ViewerNotice.Error
            assertEquals("No camera preset named \"No Such Preset\"", err.text)
            job.cancel()
            scope.cancel()
        }
}
