package app.linkpoint.core

import app.linkpoint.core.i18n.StringKeys
import app.linkpoint.core.i18n.StringsTable
import app.linkpoint.core.login.Grid
import app.linkpoint.core.login.LoginClient
import app.linkpoint.core.login.LoginFailure
import app.linkpoint.core.login.LoginRequest
import app.linkpoint.core.login.XmlRpc
import app.linkpoint.core.net.HttpResponse
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LoginConsentTest {
    private val req = LoginRequest(Grid.AGNI, "Test Resident", "secret", deviceId = "dev-1")

    @Test
    fun consentFlagsDefaultToFalseAndSerializeExplicitOptIns() {
        val defaultXml = XmlRpc.methodCall("login_to_simulator", LoginClient.buildParams(req))
        assertTrue(defaultXml.contains("<name>agree_to_tos</name><value><boolean>0</boolean>"))
        assertTrue(defaultXml.contains("<name>read_critical</name><value><boolean>0</boolean>"))

        val bothXml =
            XmlRpc.methodCall(
                "login_to_simulator",
                LoginClient.buildParams(req.copy(tosAccepted = true, criticalRead = true)),
            )
        assertTrue(bothXml.contains("<name>agree_to_tos</name><value><boolean>1</boolean>"))
        assertTrue(bothXml.contains("<name>read_critical</name><value><boolean>1</boolean>"))

        val tosOnlyXml =
            XmlRpc.methodCall(
                "login_to_simulator",
                LoginClient.buildParams(req.copy(tosAccepted = true, criticalRead = false)),
            )
        assertTrue(tosOnlyXml.contains("<name>agree_to_tos</name><value><boolean>1</boolean>"))
        assertTrue(tosOnlyXml.contains("<name>read_critical</name><value><boolean>0</boolean>"))

        val criticalOnlyXml =
            XmlRpc.methodCall(
                "login_to_simulator",
                LoginClient.buildParams(req.copy(tosAccepted = false, criticalRead = true)),
            )
        assertTrue(criticalOnlyXml.contains("<name>agree_to_tos</name><value><boolean>0</boolean>"))
        assertTrue(criticalOnlyXml.contains("<name>read_critical</name><value><boolean>1</boolean>"))
    }

    @Test
    fun gridTermsUrlsArePopulatedOnlyForSecondLifeGrids() {
        assertEquals(Grid.SECOND_LIFE_TERMS_URL, Grid.AGNI.termsUrl)
        assertEquals(Grid.SECOND_LIFE_TERMS_URL, Grid.ADITI.termsUrl)
        assertEquals("", Grid.OSGRID.termsUrl)
        assertEquals("", Grid.KITELY.termsUrl)
        assertEquals("", Grid.MOCK.termsUrl)
    }

    @Test
    fun tosRefusalPreservesGridMessageAndValidatedNoticeUrl() {
        val gridMsg = "Please review the updated Terms of Service."
        val url = "https://lindenlab.com/legal/second-life-terms-and-conditions"
        val failure =
            LoginClient.describeFailure(
                mapOf("login" to "false", "reason" to "tos", "message" to gridMsg, "url" to url),
            )
        assertTrue(failure.tosRequired)
        assertFalse(failure.criticalRequired)
        assertFalse(failure.mfaRequired)
        assertEquals("terms", failure.code)
        assertEquals(StringKeys.LOGIN_ERROR_TERMS, failure.localized.key)
        assertEquals(gridMsg, failure.gridMessage)
        assertEquals(url, failure.noticeUrl)
        assertEquals("${StringsTable.text(StringKeys.LOGIN_ERROR_TERMS, "en")} $gridMsg", failure.message)

        val french =
            LoginClient.describeFailure(
                mapOf("login" to "false", "reason" to "tos", "message" to gridMsg, "url" to url),
                language = "fr",
            )
        assertEquals("${StringsTable.text(StringKeys.LOGIN_ERROR_TERMS, "fr")} $gridMsg", french.message)
    }

    @Test
    fun criticalRefusalPreservesGridMessageAndValidatedNoticeUrl() {
        val gridMsg = "Scheduled maintenance begins at 09:00 SLT."
        val url = "https://status.secondlifegrid.net/incidents/123"
        val failure =
            LoginClient.describeFailure(
                mapOf("login" to "false", "reason" to "critical", "message" to gridMsg, "url" to url),
            )
        assertTrue(failure.criticalRequired)
        assertFalse(failure.tosRequired)
        assertFalse(failure.mfaRequired)
        assertEquals("critical_message", failure.code)
        assertEquals(StringKeys.LOGIN_ERROR_CRITICAL_MESSAGE, failure.localized.key)
        assertEquals(gridMsg, failure.gridMessage)
        assertEquals(url, failure.noticeUrl)
        assertEquals("${StringsTable.text(StringKeys.LOGIN_ERROR_CRITICAL_MESSAGE, "en")} $gridMsg", failure.message)

        val french =
            LoginClient.describeFailure(
                mapOf("login" to "false", "reason" to "critical", "message" to gridMsg, "url" to url),
                language = "fr",
            )
        assertEquals("${StringsTable.text(StringKeys.LOGIN_ERROR_CRITICAL_MESSAGE, "fr")} $gridMsg", french.message)

        val blankMessageFailure =
            LoginClient.describeFailure(
                mapOf("login" to "false", "reason" to "critical", "message" to "   "),
            )
        assertEquals(StringsTable.text(StringKeys.LOGIN_ERROR_CRITICAL_MESSAGE, "en"), blankMessageFailure.message)
    }

    @Test
    fun describeFailureOmitsNonHttpsOrMalformedNoticeUrls() {
        val badUrls =
            listOf(
                "http://lindenlab.com/legal/second-life-terms-and-conditions",
                "javascript:alert(1)",
                "file:///etc/passwd",
                "ftp://example.com/tos",
                "https://user:pass@lindenlab.com/tos",
                "https://lindenlab.com/tos\r\n",
                "https://lindenlab.com/tos\u0000",
                "https://lindenlab.com/tos\u0085",
                "https:///missing-host",
                "https://:443/missing-host",
                "not a url",
                "   ",
            )
        for (badUrl in badUrls) {
            val failure =
                LoginClient.describeFailure(
                    mapOf("login" to "false", "reason" to "tos", "message" to "Read ToS", "url" to badUrl),
                )
            assertTrue("Expected tosRequired for $badUrl", failure.tosRequired)
            assertNull("Expected null noticeUrl for $badUrl, got ${failure.noticeUrl}", failure.noticeUrl)
        }
    }

    @Test
    fun loginSurfacesCriticalNoticeChallengeOverXmlRpc() =
        runBlocking {
            val xml =
                """<?xml version="1.0"?><methodResponse><params><param><value><struct>
                <member><name>login</name><value><string>false</string></value></member>
                <member><name>reason</name><value><string>critical</string></value></member>
                <member><name>message</name><value><string>Grid notice text</string></value></member>
                <member><name>url</name><value><string>https://secondlife.com/notice</string></value></member>
                </struct></value></param></params></methodResponse>"""
            val failure =
                runCatching {
                    LoginClient.login(FakeHttp { _, _ -> HttpResponse(200, xml.toByteArray()) }, req)
                }.exceptionOrNull() as LoginFailure
            assertTrue(failure.criticalRequired)
            assertFalse(failure.tosRequired)
            assertEquals("Grid notice text", failure.gridMessage)
            assertEquals("https://secondlife.com/notice", failure.noticeUrl)
            assertTrue(failure.message.contains("Grid notice text"))
        }
}
