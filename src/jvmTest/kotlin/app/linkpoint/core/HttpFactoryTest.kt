package app.linkpoint.core

import app.linkpoint.core.net.UrlConnectionHttp
import app.linkpoint.core.net.createHttp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** The JVM actual of the HTTP seam's factory is the existing client. */
class HttpFactoryTest {
    @Test fun createHttpReturnsUrlConnectionHttp() {
        assertTrue(createHttp() is UrlConnectionHttp)
    }

    @Test fun urlConnectionHttpRejectsCrlfAndInvalidMethodBeforeNetwork() = runBlocking {
        val http = UrlConnectionHttp()
        try {
            http.get("https://grid.example/", headers = mapOf("X-Test" to "val\r\nInjected: 1"))
            fail("Expected IllegalArgumentException for CRLF header value")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        try {
            http.post("https://grid.example/", ByteArray(0), "text/plain\nX-Injected: 1")
            fail("Expected IllegalArgumentException for LF contentType")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        try {
            http.request("GET\r\n", "https://grid.example/")
            fail("Expected IllegalArgumentException for invalid HTTP method")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }
}
