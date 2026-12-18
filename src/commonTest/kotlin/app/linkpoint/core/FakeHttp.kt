package app.linkpoint.core

import app.linkpoint.core.net.Http
import app.linkpoint.core.net.HttpResponse

/**
 * The one shared [Http] fake for tests (WORK-QUEUE item 3, step 1).
 *
 * It lived in `LoginTest.kt` (jvmTest) and was already shared by the
 * voice, bake, sound, texture and session tests; the per-file private
 * copies (AnimationPlayerTest's, TeleportSessionLifecycleTest's
 * DummyHttp) are deleted in favour of this one. The reply lambda sees
 * the request URL and the POST body decoded as UTF-8 text ("" for a
 * GET); every request is recorded in [requests] as URL to body text.
 *
 * One deliberate difference from the jvmTest original: [requests] is a
 * plain ArrayList, not a CopyOnWriteArrayList — commonTest code cannot
 * name java.util.concurrent. Tests drive the fake from a single
 * coroutine at a time and read [requests] after the calls complete.
 */
class FakeHttp(private val reply: (String, String) -> HttpResponse) : Http {
    val requests = ArrayList<Pair<String, String>>()
    val requestHeaders = ArrayList<Map<String, String>>()
    override suspend fun get(url: String, headers: Map<String, String>, timeoutMs: Int): HttpResponse { requests += url to ""; requestHeaders += headers; return reply(url, "") }
    override suspend fun post(url: String, body: ByteArray, contentType: String, headers: Map<String, String>, timeoutMs: Int): HttpResponse {
        val text = body.decodeToString()
        requests += url to text
        requestHeaders += headers
        return reply(url, text)
    }
}
