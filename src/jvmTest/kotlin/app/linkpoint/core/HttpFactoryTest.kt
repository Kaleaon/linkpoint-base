package app.linkpoint.core

import app.linkpoint.core.net.UrlConnectionHttp
import app.linkpoint.core.net.createHttp
import org.junit.Assert.assertTrue
import org.junit.Test

/** The JVM actual of the HTTP seam's factory is the existing client. */
class HttpFactoryTest {
    @Test fun createHttpReturnsUrlConnectionHttp() {
        assertTrue(createHttp() is UrlConnectionHttp)
    }
}
