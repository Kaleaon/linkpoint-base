package app.linkpoint.core

import app.linkpoint.core.net.Http
import app.linkpoint.core.net.HttpResponse
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized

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
 * Guarded by [SynchronizedObject] so concurrent background session
 * coroutines (e.g. event-queue polling) can record requests while
 * tests inspect [requests] and [requestHeaders] safely across all KMP targets.
 */
class FakeHttp(
    private val reply: (String, String) -> HttpResponse,
) : Http {
    private val lock = SynchronizedObject()
    private val _requests = ArrayList<Pair<String, String>>()
    private val _requestHeaders = ArrayList<Map<String, String>>()
    val requests: List<Pair<String, String>> get() = synchronized(lock) { _requests.toList() }
    val requestHeaders: List<Map<String, String>> get() = synchronized(lock) { _requestHeaders.toList() }

    override suspend fun get(
        url: String,
        headers: Map<String, String>,
        timeoutMs: Int,
    ): HttpResponse {
        synchronized(lock) {
            _requests += url to ""
            _requestHeaders += headers
        }
        return reply(url, "")
    }

    override suspend fun post(
        url: String,
        body: ByteArray,
        contentType: String,
        headers: Map<String, String>,
        timeoutMs: Int,
    ): HttpResponse {
        val text = body.decodeToString()
        synchronized(lock) {
            _requests += url to text
            _requestHeaders += headers
        }
        return reply(url, text)
    }
}
