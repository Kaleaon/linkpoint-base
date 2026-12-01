package app.linkpoint.core.login

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-64: in-viewer account creation, core half. Pure string parsing +
 * constants + the system-grid gate — no sockets, no web frame.
 * Every value is pinned from the official viewer's own source (main
 * branch, read 2026-12-01): `app_settings/settings.xml`,
 * `skins/default/xui/en/panel_login.xml`, `llpanellogin.cpp`,
 * `llfloaterjoin.cpp`.
 */
class JoinFlowTest {

    @Test fun urlConstantsAreTheOfficialViewerValues() {
        assertEquals("https://join.secondlife.com/", JoinFlow.JOIN_URL)
        assertEquals("https://lindenlab.com/tos", JoinFlow.TERMS_OF_SERVICE_URL)
        assertEquals("https://lindenlab.com/legal/second-life-terms-and-conditions", JoinFlow.TERMS_AND_CONDITIONS_URL)
        assertEquals("https://lindenlab.com/privacy", JoinFlow.PRIVACY_POLICY_URL)
        // panel_login.xml `forgot_password_url`, carried verbatim (http as shipped).
        assertEquals("http://secondlife.com/account/request.php", JoinFlow.FORGOT_PASSWORD_URL)
    }

    @Test fun floaterGeometryIsTheOfficialViewerReference() {
        assertEquals(1024, JoinFlow.JOIN_FLOATER_WIDTH)
        assertEquals(768, JoinFlow.JOIN_FLOATER_HEIGHT)
        assertEquals(0.8f, JoinFlow.JOIN_FLOATER_OVERLAY_OPACITY)
    }

    @Test fun createAccountOfferedOnlyOnSystemGrids() {
        assertTrue(JoinFlow.isAccountCreationAvailable(Grid.AGNI))
        assertTrue(JoinFlow.isAccountCreationAvailable(Grid.ADITI))
        assertFalse(JoinFlow.isAccountCreationAvailable(Grid.OSGRID))
        assertFalse(JoinFlow.isAccountCreationAvailable(Grid.KITELY))
        assertFalse(JoinFlow.isAccountCreationAvailable(Grid.MOCK))
        // A custom grid pointed at a Linden login host passes, exactly as
        // the host check's existing semantics say (D64.2).
        assertTrue(JoinFlow.isAccountCreationAvailable(Grid("x", "X", "https://login.agni.lindenlab.com/cgi-bin/login.cgi")))
        assertFalse(JoinFlow.isAccountCreationAvailable(Grid("x", "X", "http://127.0.0.1:9000/")))
        assertFalse(JoinFlow.isAccountCreationAvailable(Grid("x", "X", "https://login.example.com/")))
    }

    @Test fun forgotPasswordSharesTheSystemGridGate() {
        assertTrue(JoinFlow.isForgotPasswordAvailable(Grid.AGNI))
        assertFalse(JoinFlow.isForgotPasswordAvailable(Grid.OSGRID))
        assertFalse(JoinFlow.isForgotPasswordAvailable(Grid.MOCK))
    }

    @Test fun parsesTheFourSingleActions() {
        assertEquals(JoinFlow.JoinAction.Close, JoinFlow.parse("secondlife:///app/floaterjoin/close"))
        assertEquals(JoinFlow.JoinAction.TermsOfService, JoinFlow.parse("secondlife:///app/floaterjoin/tos"))
        assertEquals(JoinFlow.JoinAction.TermsAndConditions, JoinFlow.parse("secondlife:///app/floaterjoin/tc"))
        assertEquals(JoinFlow.JoinAction.Privacy, JoinFlow.parse("secondlife:///app/floaterjoin/privacy"))
    }

    @Test fun joinDecodesPercentEscapesAndPrefills() {
        val action = JoinFlow.parse("secondlife:///app/floaterjoin/join/jane.resident/p%40ss%20word")
        assertTrue(action is JoinFlow.JoinAction.Join)
        val join = action as JoinFlow.JoinAction.Join
        assertEquals("jane.resident", join.username)
        assertEquals("p@ss word", join.password)
        val prefill = join.prefill()
        assertEquals("jane.resident", prefill.username)
        assertEquals("p@ss word", prefill.password)
        // setCredentialFields sets both remember flags true.
        assertTrue(prefill.rememberName)
        assertTrue(prefill.rememberPassword)
    }

    @Test fun joinIgnoresSegmentsPastThePassword() {
        // The official handler reads only params[1] and params[2].
        val action = JoinFlow.parse("secondlife:///app/floaterjoin/join/jane/pass/extra/segments")
        assertTrue(action is JoinFlow.JoinAction.Join)
        val join = action as JoinFlow.JoinAction.Join
        assertEquals("jane", join.username)
        assertEquals("pass", join.password)
    }

    @Test fun joinRejectsMissingOrBlankCredentials() {
        assertNull(JoinFlow.parse("secondlife:///app/floaterjoin/join/jane"))
        assertNull(JoinFlow.parse("secondlife:///app/floaterjoin/join"))
        assertNull(JoinFlow.parse("secondlife:///app/floaterjoin/join//pass"))
        assertNull(JoinFlow.parse("secondlife:///app/floaterjoin/join/%20/pass"))
        assertNull(JoinFlow.parse("secondlife:///app/floaterjoin/join/jane/"))
    }

    @Test fun joinRejectsMalformedEscapes() {
        assertNull(JoinFlow.parse("secondlife:///app/floaterjoin/join/jane/p%zz"))
        assertNull(JoinFlow.parse("secondlife:///app/floaterjoin/join/jane/p%2"))
        assertNull(JoinFlow.parse("secondlife:///app/floaterjoin/join/ja%ne/pass"))
    }

    @Test fun plusStaysAPlusInPathSegments() {
        val action = JoinFlow.parse("secondlife:///app/floaterjoin/join/jane/a+b")
        val join = action as JoinFlow.JoinAction.Join
        assertEquals("a+b", join.password)
    }

    @Test fun rejectsNonJoinUrls() {
        assertNull(JoinFlow.parse("https://join.secondlife.com/"))
        // Two slashes: host "app", not the empty-host SLapp form.
        assertNull(JoinFlow.parse("secondlife://app/floaterjoin/close"))
        assertNull(JoinFlow.parse("secondlife:///app/other/close"))
        assertNull(JoinFlow.parse("secondlife:///app/floaterjoin"))
        assertNull(JoinFlow.parse("secondlife:///app/floaterjoin/dance"))
        // Action words match exactly, lowercase.
        assertNull(JoinFlow.parse("secondlife:///app/floaterjoin/CLOSE"))
        assertNull(JoinFlow.parse("secondlife:///app/floaterjoin/Join/jane/pass"))
        assertNull(JoinFlow.parse(""))
        assertNull(JoinFlow.parse("secondlife:///"))
    }

    @Test fun querySuffixIsIgnored() {
        assertEquals(JoinFlow.JoinAction.Close, JoinFlow.parse("secondlife:///app/floaterjoin/close?x=1"))
    }

    @Test fun joinPasswordNeverAppearsInToString() {
        val join = JoinFlow.JoinAction.Join("jane.resident", "s3cret-pass")
        val text = join.toString()
        assertFalse(text.contains("s3cret-pass"))
        assertTrue(text.contains("jane.resident"))
        assertEquals("join", join.actionName)
        val prefill = join.prefill()
        assertFalse(prefill.toString().contains("s3cret-pass"))
        assertTrue(prefill.toString().contains("jane.resident"))
    }

    @Test fun prefillBuildsANormalLoginRequest() {
        // The handoff feeds the existing login path: normal hashing applies.
        val prefill = JoinFlow.JoinAction.Join("jane", "hunter2-hunter2-hunter2").prefill()
        val params = LoginClient.buildParams(
            LoginRequest(grid = Grid.AGNI, username = prefill.username, password = prefill.password, deviceId = "device-1"),
        )
        assertEquals("jane", params["first"])
        assertEquals("Resident", params["last"])
        val passwd = params["passwd"].toString()
        assertTrue(passwd.startsWith("\$1\$"))
        // Linden login truncates to 16 chars before hashing; the 25-char
        // password hashes as its first 16.
        assertEquals(LoginClient.hashPassword("hunter2-hunter2-", truncate = true), passwd)
    }

    @Test fun unknownFailureReasonSurfacesTheGridMessageVerbatim() {
        // No unverified-account reason is invented (D64.6): for a reason
        // the table does not know, describeFailure surfaces the grid's
        // message word-for-word with code login_failed.
        val unknown = LoginClient.describeFailure(
            mapOf("login" to "false", "reason" to "not_verified", "message" to "Account not verified."),
        )
        assertEquals("login_failed", unknown.code)
        assertEquals("Account not verified.", unknown.message)
        assertEquals("Account not verified.", unknown.gridMessage)
        // For a KNOWN reason the curated message wins and the grid's
        // words ride along on gridMessage for the UI — so if Linden
        // reports an unverified account under reason "key", the user
        // sees the generic bad-credentials text (honest limit, DESIGN.md).
        val known = LoginClient.describeFailure(
            mapOf("login" to "false", "reason" to "key", "message" to "Please verify your email address before logging in."),
        )
        assertEquals("key", known.reason)
        assertEquals("bad_credentials", known.code)
        assertEquals("The name or password is incorrect.", known.message)
        assertEquals("Please verify your email address before logging in.", known.gridMessage)
    }
}
