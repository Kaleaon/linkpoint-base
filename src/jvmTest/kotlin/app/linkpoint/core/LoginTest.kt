package app.linkpoint.core

import app.linkpoint.core.login.*
import app.linkpoint.core.net.Http
import app.linkpoint.core.net.HttpException
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.UrlConnectionHttp
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LoginTest {
    private val req = LoginRequest(Grid.AGNI, "Test Resident", "secret", deviceId = "dev-1")

    private fun ok(xml: String) = HttpResponse(200, xml.toByteArray())

    @Test fun passwordHashMatchesLegacyForShortPasswords() {
        // "$1$" + md5("secret"): the exact value the pre-fix code produced. Passwords of 16
        // characters or fewer hash identically in both modes, so Second Life logins do not change.
        assertEquals("$1$5ebe2294ecd0e0f08eab7690d2a6ee69", LoginClient.hashPassword("secret"))
        assertEquals(LoginClient.hashPassword("secret"), LoginClient.hashPassword("secret", truncate = false))
        assertTrue(LoginClient.hashPassword("x").startsWith("$1$"))
        assertEquals(3 + 32, LoginClient.hashPassword("x").length)
    }

    @Test fun secondLifeTruncatesToFirst16Chars() {
        // "$1$" + md5("0123456789abcdef"): Second Life's login server reads only that many characters.
        assertEquals("$1$4032af8d61035123906e58e067140cc5", LoginClient.hashPassword("0123456789abcdefEXTRA"))
        assertEquals(LoginClient.hashPassword("0123456789abcdef"), LoginClient.hashPassword("0123456789abcdefEXTRA"))
    }

    @Test fun openSimHashesTheWholePassword() {
        // "$1$" + md5("LinkpointTest2026"): the 17-character password the local OpenSim test account
        // was created with. Its truncated form is what the grid rejected with reason "key" pre-fix.
        assertEquals("$1$097a1d489af583af9dddce3bc6933add", LoginClient.hashPassword("LinkpointTest2026", truncate = false))
        assertNotEquals(LoginClient.hashPassword("LinkpointTest2026"), LoginClient.hashPassword("LinkpointTest2026", truncate = false))
    }

    @Test fun alreadyHashedPasswordPassesThrough() {
        val hashed = "$1$5ebe2294ecd0e0f08eab7690d2a6ee69"
        assertEquals(hashed, LoginClient.hashPassword(hashed))
        assertEquals(hashed, LoginClient.hashPassword(hashed, truncate = false))
    }

    @Test fun uppercaseAlreadyHashedPasswordPassesThrough() {
        val upperHashed = "$1$5EBE2294ECD0E0F08EAB7690D2A6EE69"
        val mixedHashed = "$1$5ebe2294ECD0e0f08EAB7690d2a6ee69"
        for (digest in listOf(upperHashed, mixedHashed)) {
            assertEquals(digest, LoginClient.hashPassword(digest))
            assertEquals(digest, LoginClient.hashPassword(digest, truncate = false))
            assertEquals(digest, LoginClient.buildParams(req.copy(password = digest))["passwd"])
            assertEquals(digest, LoginClient.buildParams(req.copy(grid = Grid.OSGRID, password = digest))["passwd"])
        }
    }

    @Test fun plaintext35CharPasswordIsHashedNotPassedThrough() {
        val pw35 = "ExamplePlaintextPasswordOf35Chars!!"
        assertEquals(35, pw35.length)
        val expectedTruncated = "$1$" + LoginClient.md5Hex(pw35.take(LoginClient.MAX_PASSWORD_LENGTH))
        val expectedFull = "$1$" + LoginClient.md5Hex(pw35)
        val hexDigestPattern = Regex("""^\$1\$[0-9a-f]{32}$""")

        val hashedTruncated = LoginClient.hashPassword(pw35, truncate = true)
        val hashedFull = LoginClient.hashPassword(pw35, truncate = false)
        assertEquals(expectedTruncated, hashedTruncated)
        assertEquals(expectedFull, hashedFull)
        assertNotEquals(pw35, hashedTruncated)
        assertNotEquals(pw35, hashedFull)
        assertNotEquals(hashedTruncated, hashedFull)
        assertTrue(hexDigestPattern.matches(hashedTruncated))
        assertTrue(hexDigestPattern.matches(hashedFull))

        val slParams = LoginClient.buildParams(LoginRequest(Grid.AGNI, "Test Resident", pw35, deviceId = "dev-1"))
        val osParams = LoginClient.buildParams(LoginRequest(Grid.OSGRID, "Test Resident", pw35, deviceId = "dev-1"))
        assertEquals(expectedTruncated, slParams["passwd"])
        assertEquals(expectedFull, osParams["passwd"])
    }

    @Test fun dollarOnePrefixedInvalidDigestsAreHashed() {
        val candidates = listOf(
            "\$1\$PlaintextPasswordWithDollar1",
            "\$1\$zzzzzzzzzzzzzzzzzzzzzzzzzzzzzzzz", // 35 chars, non-hex
            "\$1\$5ebe2294ecd0e0f08eab7690d2a6ee6",   // 34 chars (31 hex)
            "\$1\$5ebe2294ecd0e0f08eab7690d2a6ee690", // 36 chars (33 hex)
            "\$1\$5ebe2294ecd0e0f08eab7690d2a6ee69\n", // trailing newline
            "\$1\$",
        )
        val hexDigestPattern = Regex("""^\$1\$[0-9a-f]{32}$""")

        for (pw in candidates) {
            val expectedTruncated = "$1$" + LoginClient.md5Hex(
                if (pw.length > LoginClient.MAX_PASSWORD_LENGTH) pw.take(LoginClient.MAX_PASSWORD_LENGTH) else pw
            )
            val expectedFull = "$1$" + LoginClient.md5Hex(pw)

            val hashedTruncated = LoginClient.hashPassword(pw, truncate = true)
            val hashedFull = LoginClient.hashPassword(pw, truncate = false)
            assertEquals("truncate=true for $pw", expectedTruncated, hashedTruncated)
            assertEquals("truncate=false for $pw", expectedFull, hashedFull)
            assertNotEquals(pw, hashedTruncated)
            assertNotEquals(pw, hashedFull)
            assertTrue(hexDigestPattern.matches(hashedTruncated))
            assertTrue(hexDigestPattern.matches(hashedFull))

            val slParams = LoginClient.buildParams(LoginRequest(Grid.AGNI, "Test Resident", pw, deviceId = "dev-1"))
            val osParams = LoginClient.buildParams(LoginRequest(Grid.OSGRID, "Test Resident", pw, deviceId = "dev-1"))
            assertEquals(expectedTruncated, slParams["passwd"])
            assertEquals(expectedFull, osParams["passwd"])
        }
    }

    @Test fun loginWirePayloadNeverEmitsRawPlaintextFor35CharOrDollarOnePasswords() = runBlocking {
        val pw35 = "ExamplePlaintextPasswordOf35Chars!!"
        val pwPrefix = "\$1\$PlaintextPasswordWithDollar1"
        val capturedBodies = CopyOnWriteArrayList<String>()

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/login") { exchange ->
            val body = exchange.requestBody.readBytes().toString(Charsets.UTF_8)
            capturedBodies.add(body)
            val resp = """<?xml version="1.0"?><methodResponse><params><param><value><struct>
                <member><name>login</name><value><string>false</string></value></member>
                <member><name>reason</name><value><string>key</string></value></member>
                <member><name>message</name><value><string>rejected</string></value></member>
            </struct></value></param></params></methodResponse>""".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/xml")
            exchange.sendResponseHeaders(200, resp.size.toLong())
            exchange.responseBody.use { it.write(resp) }
        }
        server.start()
        try {
            val localGrid = Grid("local", "Local Test", "http://127.0.0.1:${server.address.port}/login")
            val http = UrlConnectionHttp()
            for (pw in listOf(pw35, pwPrefix)) {
                val err = runCatching {
                    LoginClient.login(http, LoginRequest(localGrid, "Test Resident", pw, deviceId = "dev-1"))
                }.exceptionOrNull()
                assertTrue("Expected LoginFailure from mock login server, got $err", err is LoginFailure)
            }
        } finally {
            server.stop(0)
        }

        assertEquals(2, capturedBodies.size)
        val passwdRegex = Regex("""<name>passwd</name><value><string>([^<]*)</string></value>""")
        val digestRegex = Regex("""^\$1\$[0-9a-f]{32}$""")

        val wirePasswd35 = passwdRegex.find(capturedBodies[0])?.groupValues?.get(1)
        val wirePasswdPrefix = passwdRegex.find(capturedBodies[1])?.groupValues?.get(1)

        assertNotNull("passwd element missing for 35-char password", wirePasswd35)
        assertNotNull("passwd element missing for $1$-prefixed password", wirePasswdPrefix)
        assertTrue("Expected hashed digest for 35-char password, got $wirePasswd35", digestRegex.matches(wirePasswd35!!))
        assertTrue("Expected hashed digest for $1$-prefixed password, got $wirePasswdPrefix", digestRegex.matches(wirePasswdPrefix!!))
        assertNotEquals(pw35, wirePasswd35)
        assertNotEquals(pwPrefix, wirePasswdPrefix)
        assertFalse(capturedBodies[0].contains(pw35))
        assertFalse(capturedBodies[1].contains(pwPrefix))
    }

    @Test fun secondLifeLoginServerDetection() {
        assertTrue(LoginClient.isSecondLifeLoginServer(Grid.AGNI.loginUrl))
        assertTrue(LoginClient.isSecondLifeLoginServer(Grid.ADITI.loginUrl))
        assertTrue(LoginClient.isSecondLifeLoginServer("https://login.secondlife.com/"))
        assertFalse(LoginClient.isSecondLifeLoginServer(Grid.OSGRID.loginUrl))
        assertFalse(LoginClient.isSecondLifeLoginServer(Grid.KITELY.loginUrl))
        assertFalse(LoginClient.isSecondLifeLoginServer("http://127.0.0.1:9000/"))
        assertFalse(LoginClient.isSecondLifeLoginServer("https://lindenlab.com.evil.example/"))
        assertFalse(LoginClient.isSecondLifeLoginServer("https://notlindenlab.com/"))
        assertFalse(LoginClient.isSecondLifeLoginServer("not a url"))
    }

    @Test fun requestHashesByGrid() {
        val longPw = "0123456789abcdefEXTRA"
        val sl = LoginClient.buildParams(LoginRequest(Grid.AGNI, "Test Resident", longPw, deviceId = "dev-1"))
        val os = LoginClient.buildParams(LoginRequest(Grid.OSGRID, "Test Resident", longPw, deviceId = "dev-1"))
        assertEquals("$1$4032af8d61035123906e58e067140cc5", sl["passwd"])
        assertEquals(LoginClient.hashPassword(longPw, truncate = false), os["passwd"])
    }

    @Test fun wireVectorsArePinned() {
        // Design §6 fixed vectors, asserted against the re-pointed
        // LoginClient (seam #5): md5Hex itself, and the mac / id0
        // fields buildParams derives from deviceId "dev-1".
        assertEquals("9dd4e461268c8034f5c8564e155c67a6", LoginClient.md5Hex("x"))
        val params = LoginClient.buildParams(req)
        assertEquals("1a6fd60a34f639eee11bf9e6b9689441", params["id0"])
        assertEquals("9421e53f0d2ee3c32f5081d447911d98", params["mac"])
    }

    @Test fun namesAreParsed() {
        assertEquals("Test" to "Resident", LoginClient.parseName("Test"))
        assertEquals("first" to "last", LoginClient.parseName("first.last"))
        assertEquals("A" to "B C", LoginClient.parseName("A B C"))
        assertThrows(IllegalArgumentException::class.java) { LoginClient.parseName("a<b c") }
    }

    @Test fun startLocationIsValidated() {
        assertEquals("home", LoginClient.normalizeStart("first"))
        assertEquals("last", LoginClient.normalizeStart("garbage"))
        assertEquals("uri:Ahern&128&128&30", LoginClient.normalizeStart("uri:Ahern"))
        assertThrows(IllegalArgumentException::class.java) { LoginClient.normalizeStart("uri:Bad&1&2") }
        assertThrows(IllegalArgumentException::class.java) { LoginClient.normalizeStart("uri:<x>") }
    }

    @Test fun requestCarriesIdentityAndNoRawDeviceId() {
        val xml = XmlRpc.methodCall("login_to_simulator", LoginClient.buildParams(req))
        assertTrue(xml.contains("<name>channel</name><value><string>Linkpoint Viewer</string>"))
        assertTrue(xml.contains("<name>agree_to_tos</name><value><boolean>1</boolean>"))
        assertFalse(xml.contains("dev-1"))
        assertFalse(xml.contains("secret"))
    }

    @Test fun mfaFieldsOnlyWhenGiven() {
        assertFalse(LoginClient.buildParams(req).containsKey("token"))
        val p = LoginClient.buildParams(req.copy(mfaToken = "123 456", mfaHash = "h"))
        assertEquals("123456", p["token"]); assertEquals("h", p["mfa_hash"])
    }

    @Test fun successfulLoginParses() = runBlocking {
        val agent = UUID.randomUUID(); val session = UUID.randomUUID(); val buddy = UUID.randomUUID()
        val http = FakeHttp { _, _ -> ok("""<?xml version="1.0"?><methodResponse><params><param><value><struct>
            <member><name>login</name><value><string>true</string></value></member>
            <member><name>agent_id</name><value><string>$agent</string></value></member>
            <member><name>session_id</name><value><string>$session</string></value></member>
            <member><name>secure_session_id</name><value><string>${UUID.randomUUID()}</string></value></member>
            <member><name>circuit_code</name><value><i4>12345</i4></value></member>
            <member><name>sim_ip</name><value><string>1.2.3.4</string></value></member>
            <member><name>sim_port</name><value><i4>13000</i4></value></member>
            <member><name>seed_capability</name><value><string>https://sim/seed</string></value></member>
            <member><name>first_name</name><value><string>"Test"</string></value></member>
            <member><name>last_name</name><value><string>Resident</string></value></member>
            <member><name>region_x</name><value><i4>256000</i4></value></member>
            <member><name>region_y</name><value><i4>256256</i4></value></member>
            <member><name>buddy-list</name><value><array><data><value><struct>
              <member><name>buddy_id</name><value><string>$buddy</string></value></member>
              <member><name>buddy_rights_given</name><value><i4>1</i4></value></member>
              <member><name>buddy_rights_has</name><value><i4>3</i4></value></member>
            </struct></value></data></array></value></member>
            <member><name>mfa_hash</name><value><string>abc</string></value></member>
          </struct></value></param></params></methodResponse>""") }
        val r = LoginClient.login(http, req)
        assertEquals(agent.toString(), r.agentId); assertEquals(12345, r.circuitCode); assertEquals(13000, r.simPort)
        assertEquals("Test Resident", r.fullName); assertEquals(1, r.buddies.size); assertEquals(3, r.buddies[0].rightsHas)
        assertEquals("abc", r.mfaHash)
        assertEquals("https://login.agni.lindenlab.com/cgi-bin/login.cgi", http.requests[0].first)
    }

    @Test fun firstLoginFlagParsesTolerantly() {
        // U-56: `first_login` may arrive as a Boolean, an integer 1/0,
        // or the string "1"/"true"; anything else (or absent) is null.
        fun parse(firstLogin: Any?) =
            LoginClient.parseResult(mapOf("agent_id" to "a", "session_id" to "s", "first_login" to firstLogin)).firstLogin
        assertEquals(true, parse(true))
        assertEquals(false, parse(false))
        assertEquals(true, parse(1))
        assertEquals(false, parse(0))
        assertEquals(true, parse("1"))
        assertEquals(true, parse("true"))
        assertEquals(false, parse("0"))
        assertEquals(false, parse("false"))
        assertEquals(null, parse("maybe"))
        assertEquals(null, LoginClient.parseResult(mapOf("agent_id" to "a", "session_id" to "s")).firstLogin)
    }

    private fun failure(reason: String, message: String) = ok("""<?xml version="1.0"?><methodResponse><params><param><value><struct>
        <member><name>login</name><value><string>false</string></value></member>
        <member><name>reason</name><value><string>$reason</string></value></member>
        <member><name>message</name><value><string>$message</string></value></member></struct></value></param></params></methodResponse>""")

    @Test fun mfaChallengeIsReported() = runBlocking {
        val e = runCatching { LoginClient.login(FakeHttp { _, _ -> failure("mfa_challenge", "code please") }, req) }.exceptionOrNull() as LoginFailure
        assertTrue(e.mfaRequired); assertEquals("mfa_required", e.code); assertEquals("code please", e.gridMessage)
    }

    @Test fun badPasswordIsReported() = runBlocking {
        val e = runCatching { LoginClient.login(FakeHttp { _, _ -> failure("key", "x") }, req) }.exceptionOrNull() as LoginFailure
        assertEquals("bad_credentials", e.code); assertFalse(e.mfaRequired)
    }

    @Test fun httpErrorIsNotALoginFailure() = runBlocking {
        val e = runCatching { LoginClient.login(FakeHttp { _, _ -> HttpResponse(503, ByteArray(0)) }, req) }.exceptionOrNull()
        // Was java.io.IOException while Login.kt lived in jvmMain; since the HTTP
        // seam's step 4 moved Login to commonMain, the transport failure is the
        // common HttpException — still not a LoginFailure, message unchanged,
        // and the status now rides along on the type.
        assertTrue(e is HttpException)
        assertEquals("The login server answered HTTP 503", e?.message)
        assertEquals(503, (e as HttpException).status)
    }

    @Test fun faultBecomesFailure() = runBlocking {
        val xml = ok("""<methodResponse><fault><value><struct><member><name>faultCode</name><value><int>4</int></value></member><member><name>faultString</name><value><string>boom</string></value></member></struct></value></fault></methodResponse>""")
        val e = runCatching { LoginClient.login(FakeHttp { _, _ -> xml }, req) }.exceptionOrNull() as LoginFailure
        assertTrue(e.message.contains("boom"))
    }

    // llsdRoundTrip and llsdRejectsDoctype moved to commonTest (LlsdXmlTest)
    // when the XML seam moved Llsd to commonMain — they live there now.
}
