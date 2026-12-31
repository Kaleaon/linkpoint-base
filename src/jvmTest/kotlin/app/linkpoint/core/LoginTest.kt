package app.linkpoint.core

import app.linkpoint.core.login.Grid
import app.linkpoint.core.login.LoginClient
import app.linkpoint.core.login.LoginFailure
import app.linkpoint.core.login.LoginRequest
import app.linkpoint.core.login.XmlRpc
import app.linkpoint.core.net.HttpException
import app.linkpoint.core.net.HttpResponse
import app.linkpoint.core.net.UrlConnectionHttp
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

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
        assertEquals(
            "$1$097a1d489af583af9dddce3bc6933add",
            LoginClient.hashPassword("LinkpointTest2026", truncate = false),
        )
        assertNotEquals(
            LoginClient.hashPassword("LinkpointTest2026"),
            LoginClient.hashPassword("LinkpointTest2026", truncate = false),
        )
    }

    @Test fun alreadyHashedPasswordPassesThrough() {
        val hashed = "$1$5ebe2294ecd0e0f08eab7690d2a6ee69"
        val upperHashed = "$1$5EBE2294ECD0E0F08EAB7690D2A6EE69"
        assertEquals(hashed, LoginClient.hashPassword(hashed))
        assertEquals(hashed, LoginClient.hashPassword(hashed, truncate = false))
        assertEquals(upperHashed, LoginClient.hashPassword(upperHashed))
        assertEquals(upperHashed, LoginClient.hashPassword(upperHashed, truncate = false))
        assertEquals(hashed, LoginClient.buildParams(req.copy(password = hashed))["passwd"])
        assertEquals(
            upperHashed,
            LoginClient.buildParams(req.copy(grid = Grid.OSGRID, password = upperHashed))["passwd"],
        )
    }

    @Test fun plaintext35CharAndDollar1PrefixedPasswordsAreHashed() {
        val digestPattern = Regex("""^\$1\$[0-9a-f]{32}$""")
        val pw35 = "ExamplePlaintextPasswordOf35Chars!!"
        val pwPrefix = "$1\$PlaintextPasswordWithDollar1"
        val pwPrefix35NonHex = "$1$5ebe2294ecd0e0f08eab7690d2a6ee6g"
        val pwPrefixShortHex = "$1$5ebe2294ecd0e0f08eab7690d2a6ee6"
        val pwPrefixLongHex = "$1$5ebe2294ecd0e0f08eab7690d2a6ee69a"
        val pwPrefixTrailingNewline = "$1$5ebe2294ecd0e0f08eab7690d2a6ee69\n"

        assertEquals(35, pw35.length)
        assertEquals(35, pwPrefix35NonHex.length)

        val candidates =
            listOf(
                pw35,
                pwPrefix,
                pwPrefix35NonHex,
                pwPrefixShortHex,
                pwPrefixLongHex,
                pwPrefixTrailingNewline,
            )
        for (candidate in candidates) {
            val expectedTruncated = "$1$" + LoginClient.md5Hex(candidate.take(LoginClient.MAX_PASSWORD_LENGTH))
            val expectedFull = "$1$" + LoginClient.md5Hex(candidate)

            val hashedSl = LoginClient.hashPassword(candidate, truncate = true)
            val hashedOs = LoginClient.hashPassword(candidate, truncate = false)

            assertTrue("Expected MD5 digest for SL: $hashedSl", digestPattern.matches(hashedSl))
            assertTrue("Expected MD5 digest for OpenSim: $hashedOs", digestPattern.matches(hashedOs))
            assertNotEquals(candidate, hashedSl)
            assertNotEquals(candidate, hashedOs)
            assertEquals(expectedTruncated, hashedSl)
            assertEquals(expectedFull, hashedOs)

            val slParams =
                LoginClient.buildParams(LoginRequest(Grid.AGNI, "Test Resident", candidate, deviceId = "dev-1"))
            val osParams =
                LoginClient.buildParams(LoginRequest(Grid.OSGRID, "Test Resident", candidate, deviceId = "dev-1"))
            assertEquals(expectedTruncated, slParams["passwd"])
            assertEquals(expectedFull, osParams["passwd"])
        }
    }

    @Test fun loginNeverTransmits35CharOrDollar1PlaintextPasswordOverWire() =
        runBlocking {
            val digestPattern = Regex("""^\$1\$[0-9a-f]{32}$""")
            val passwdPattern = Regex("""<name>passwd</name><value><string>([^<]*)</string></value>""")
            val pw35 = "ExamplePlaintextPasswordOf35Chars!!"
            val pwPrefix = "$1\$PlaintextPasswordWithDollar1"
            val capturedBodies = mutableListOf<String>()

            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            try {
                server.createContext("/login") { exchange ->
                    val requestBody = exchange.requestBody.use { it.readBytes().decodeToString() }
                    capturedBodies.add(requestBody)
                    val body = minimalSuccess().body
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                server.start()

                val grid = Grid("local-test", "Local Test", "http://127.0.0.1:${server.address.port}/login")
                for (rawPassword in listOf(pw35, pwPrefix)) {
                    val loginReq =
                        LoginRequest(
                            grid = grid,
                            username = "Test Resident",
                            password = rawPassword,
                            deviceId = "dev-1",
                            allowCleartextHttp = true,
                        )
                    val result = LoginClient.login(UrlConnectionHttp(), loginReq)
                    assertTrue(result.agentId.isNotEmpty())
                }

                assertEquals(2, capturedBodies.size)
                for ((index, rawPassword) in listOf(pw35, pwPrefix).withIndex()) {
                    val wirePasswd = passwdPattern.find(capturedBodies[index])?.groupValues?.get(1)
                    assertNotNull("Expected passwd element in XML-RPC body", wirePasswd)
                    assertTrue(
                        "Expected valid \$1\$<32-hex> wire digest, got $wirePasswd",
                        digestPattern.matches(wirePasswd!!),
                    )
                    assertNotEquals(rawPassword, wirePasswd)
                    assertEquals(LoginClient.hashPassword(rawPassword, truncate = false), wirePasswd)
                }
            } finally {
                server.stop(0)
            }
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
        assertTrue(xml.contains("<name>agree_to_tos</name><value><boolean>0</boolean>"))
        assertTrue(xml.contains("<name>read_critical</name><value><boolean>0</boolean>"))
        assertFalse(xml.contains("dev-1"))
        assertFalse(xml.contains("secret"))
    }

    @Test fun mfaFieldsOnlyWhenGiven() {
        assertFalse(LoginClient.buildParams(req).containsKey("token"))
        val p = LoginClient.buildParams(req.copy(mfaToken = "123 456", mfaHash = "h"))
        assertEquals("123456", p["token"])
        assertEquals("h", p["mfa_hash"])
    }

    @Test fun successfulLoginParses() =
        runBlocking {
            val agent = UUID.randomUUID()
            val session = UUID.randomUUID()
            val buddy = UUID.randomUUID()
            val http =
                FakeHttp { _, _ ->
                    ok(
                        """<?xml version="1.0"?><methodResponse><params><param><value><struct>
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
          </struct></value></param></params></methodResponse>""",
                    )
                }
            val r = LoginClient.login(http, req)
            assertEquals(agent.toString(), r.agentId)
            assertEquals(12345, r.circuitCode)
            assertEquals(13000, r.simPort)
            assertEquals("Test Resident", r.fullName)
            assertEquals(1, r.buddies.size)
            assertEquals(3, r.buddies[0].rightsHas)
            assertEquals("abc", r.mfaHash)
            assertEquals("https://login.agni.lindenlab.com/cgi-bin/login.cgi", http.requests[0].first)
        }

    @Test fun firstLoginFlagParsesTolerantly() {
        // U-56: `first_login` may arrive as a Boolean, an integer 1/0,
        // or the string "1"/"true"; anything else (or absent) is null.
        fun parse(firstLogin: Any?) =
            LoginClient
                .parseResult(
                    mapOf("agent_id" to "a", "session_id" to "s", "first_login" to firstLogin),
                ).firstLogin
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

    private fun failure(
        reason: String,
        message: String,
    ) = ok(
        """<?xml version="1.0"?><methodResponse><params><param><value><struct>
        <member><name>login</name><value><string>false</string></value></member>
        <member><name>reason</name><value><string>$reason</string></value></member>
        <member><name>message</name><value><string>$message</string></value></member>
        </struct></value></param></params></methodResponse>""",
    )

    @Test fun mfaChallengeIsReported() =
        runBlocking {
            val e =
                runCatching {
                    LoginClient.login(FakeHttp { _, _ -> failure("mfa_challenge", "code please") }, req)
                }.exceptionOrNull() as LoginFailure
            assertTrue(e.mfaRequired)
            assertEquals("mfa_required", e.code)
            assertEquals("code please", e.gridMessage)
        }

    @Test fun badPasswordIsReported() =
        runBlocking {
            val e =
                runCatching {
                    LoginClient.login(FakeHttp { _, _ -> failure("key", "x") }, req)
                }.exceptionOrNull() as LoginFailure
            assertEquals("bad_credentials", e.code)
            assertFalse(e.mfaRequired)
        }

    @Test fun httpErrorIsNotALoginFailure() =
        runBlocking {
            val e =
                runCatching {
                    LoginClient.login(FakeHttp { _, _ -> HttpResponse(503, ByteArray(0)) }, req)
                }.exceptionOrNull()
            // Was java.io.IOException while Login.kt lived in jvmMain; since the HTTP
            // seam's step 4 moved Login to commonMain, the transport failure is the
            // common HttpException — still not a LoginFailure, message unchanged,
            // and the status now rides along on the type.
            assertTrue(e is HttpException)
            assertEquals("The login server answered HTTP 503", e?.message)
            assertEquals(503, (e as HttpException).status)
        }

    @Test fun faultBecomesFailure() =
        runBlocking {
            val xml =
                ok(
                    """<methodResponse><fault><value><struct>
            <member><name>faultCode</name><value><int>4</int></value></member>
            <member><name>faultString</name><value><string>boom</string></value></member>
            </struct></value></fault></methodResponse>""",
                )
            val e = runCatching { LoginClient.login(FakeHttp { _, _ -> xml }, req) }.exceptionOrNull() as LoginFailure
            assertTrue(e.message.contains("boom"))
        }

    private fun minimalSuccess(
        agentId: String = UUID.randomUUID().toString(),
        sessionId: String = UUID.randomUUID().toString(),
    ) = ok(
        """<?xml version="1.0"?><methodResponse><params><param><value><struct>
        <member><name>login</name><value><string>true</string></value></member>
        <member><name>agent_id</name><value><string>$agentId</string></value></member>
        <member><name>session_id</name><value><string>$sessionId</string></value></member>
        <member><name>secure_session_id</name><value><string>${UUID.randomUUID()}</string></value></member>
        <member><name>circuit_code</name><value><i4>1</i4></value></member>
        <member><name>sim_ip</name><value><string>1.2.3.4</string></value></member>
        <member><name>sim_port</name><value><i4>13000</i4></value></member>
        <member><name>seed_capability</name><value><string>https://sim/seed</string></value></member>
        <member><name>first_name</name><value><string>Test</string></value></member>
        <member><name>last_name</name><value><string>Resident</string></value></member>
      </struct></value></param></params></methodResponse>""",
    )

    private fun indeterminate(nextUrl: String) =
        ok(
            """<?xml version="1.0"?><methodResponse><params><param><value><struct>
        <member><name>login</name><value><string>indeterminate</string></value></member>
        <member><name>next_url</name><value><string>$nextUrl</string></value></member>
        <member><name>next_options</name>
          <value><array><data><value><string>buddy-list</string></value></data></array></value>
        </member>
      </struct></value></param></params></methodResponse>""",
        )

    @Test fun allPreconfiguredGridsUseHttps() {
        assertTrue(Grid.ALL.isNotEmpty())
        for (grid in Grid.ALL) {
            assertTrue(
                "Expected https:// for ${grid.key}, got ${grid.loginUrl}",
                grid.loginUrl.startsWith("https://", ignoreCase = true),
            )
        }
        assertFalse(Grid.MOCK in Grid.ALL)
    }

    @Test fun preconfiguredGridsNeverSendCredentialsOverHttp() =
        runBlocking {
            val recordingHttp = FakeHttp { _, _ -> minimalSuccess() }
            for (grid in Grid.ALL) {
                LoginClient.login(
                    recordingHttp,
                    LoginRequest(
                        grid = grid,
                        username = "Test Resident",
                        password = "inert-marker-pass",
                        mfaToken = "000000",
                        mfaHash = "inert-mfa-hash-marker",
                        deviceId = "inert-device-1",
                    ),
                )
            }
            assertEquals(Grid.ALL.size, recordingHttp.requests.size)
            for ((url, body) in recordingHttp.requests) {
                assertTrue("Expected https:// login request, got $url", url.startsWith("https://", ignoreCase = true))
                assertFalse(
                    "Refusing cleartext credential post to $url",
                    url.startsWith("http://", ignoreCase = true) &&
                        body.contains("<name>passwd</name><value><string>$1$"),
                )
            }
        }

    @Test fun rejectsCleartextHttpLoginByDefault() =
        runBlocking {
            for (cleartextGrid in listOf(Grid("local", "Local", "http://127.0.0.1:9000/login"), Grid.MOCK)) {
                val http = FakeHttp { _, _ -> minimalSuccess() }
                val e =
                    runCatching {
                        LoginClient.login(
                            http,
                            LoginRequest(cleartextGrid, "Test Resident", "secret", deviceId = "dev-1"),
                        )
                    }.exceptionOrNull()
                assertTrue(
                    "Expected IllegalArgumentException for ${cleartextGrid.loginUrl}, got $e",
                    e is IllegalArgumentException,
                )
                assertTrue(
                    "http.post must not be called for rejected URL ${cleartextGrid.loginUrl}",
                    http.requests.isEmpty(),
                )
            }
        }

    @Test fun rejectsCleartextNextUrlDowngradeByDefault() =
        runBlocking {
            val http = FakeHttp { _, _ -> indeterminate("http://login.agni.lindenlab.com/cgi-bin/login.cgi") }
            val e = runCatching { LoginClient.login(http, req) }.exceptionOrNull()
            assertTrue("Expected LoginFailure on http:// next_url downgrade, got $e", e is LoginFailure)
            assertEquals("invalid_redirect", (e as LoginFailure).code)
            assertEquals(1, http.requests.size)
            assertEquals(Grid.AGNI.loginUrl, http.requests[0].first)
        }

    @Test fun followsHttpsNextUrlRedirect() =
        runBlocking {
            val nextUrl = "https://login-next.agni.lindenlab.com/cgi-bin/login.cgi"
            var calls = 0
            val http =
                FakeHttp { _, _ ->
                    calls++
                    if (calls == 1) indeterminate(nextUrl) else minimalSuccess()
                }
            val result = LoginClient.login(http, req)
            assertEquals("Test Resident", result.fullName)
            assertEquals(listOf(Grid.AGNI.loginUrl, nextUrl), http.requests.map { it.first })
        }

    @Test fun allowsCleartextHttpWhenExplicitlyOptedIn() =
        runBlocking {
            val nextHttp = "http://10.0.2.2:9000/login-next"
            var calls = 0
            val http =
                FakeHttp { _, _ ->
                    calls++
                    if (calls == 1) indeterminate(nextHttp) else minimalSuccess()
                }
            val result =
                LoginClient.login(
                    http,
                    LoginRequest(Grid.MOCK, "Test Resident", "secret", deviceId = "dev-1", allowCleartextHttp = true),
                )
            assertEquals("Test Resident", result.fullName)
            assertEquals(listOf(Grid.MOCK.loginUrl, nextHttp), http.requests.map { it.first })

            val badSchemeHttp = FakeHttp { _, _ -> minimalSuccess() }
            val e =
                runCatching {
                    LoginClient.login(
                        badSchemeHttp,
                        LoginRequest(
                            grid = Grid("bad", "Bad", "ftp://example.com/login"),
                            username = "Test Resident",
                            password = "secret",
                            deviceId = "dev-1",
                            allowCleartextHttp = true,
                        ),
                    )
                }.exceptionOrNull()
            assertTrue(e is IllegalArgumentException)
            assertTrue(badSchemeHttp.requests.isEmpty())
        }

    @Test fun acceptsCaseInsensitiveHttpsScheme() =
        runBlocking {
            val upperGrid = Grid("upper", "Upper", "HTTPS://login.example.com/cgi-bin/login.cgi")
            val http = FakeHttp { _, _ -> minimalSuccess() }
            val result = LoginClient.login(http, LoginRequest(upperGrid, "Test Resident", "secret", deviceId = "dev-1"))
            assertEquals("Test Resident", result.fullName)
            assertEquals(listOf(upperGrid.loginUrl), http.requests.map { it.first })
        }

    private fun assertInvalidRedirect(
        initialUrl: String,
        nextUrl: String,
    ) {
        val e =
            assertThrows(LoginFailure::class.java) {
                LoginClient.validateRedirectUrl(initialUrl, nextUrl)
            }
        assertEquals("invalid_redirect", e.code)
        assertFalse(e.mfaRequired)
    }

    @Test fun indeterminateSameOriginRedirectSucceeds() =
        runBlocking {
            val localGrid = Grid("local", "Local OpenSim", "http://127.0.0.1:9000/login")
            val localReq = req.copy(grid = localGrid, allowCleartextHttp = true)
            var calls = 0
            val http =
                FakeHttp { _, _ ->
                    calls++
                    if (calls == 1) indeterminate("HTTP://127.0.0.1:9000/login/step2") else minimalSuccess()
                }
            val result = LoginClient.login(http, localReq)
            assertTrue(result.agentId.isNotEmpty())
            assertEquals(2, http.requests.size)
            assertEquals("http://127.0.0.1:9000/login", http.requests[0].first)
            assertEquals("HTTP://127.0.0.1:9000/login/step2", http.requests[1].first)
        }

    @Test fun indeterminateSecondLifeHttpsSubdomainRedirectSucceeds() =
        runBlocking {
            var calls = 0
            val http =
                FakeHttp { _, _ ->
                    calls++
                    if (calls == 1) {
                        indeterminate("https://login.secondlife.com/cgi-bin/login.cgi")
                    } else {
                        minimalSuccess()
                    }
                }
            val result = LoginClient.login(http, req)
            assertTrue(result.agentId.isNotEmpty())
            assertEquals(2, http.requests.size)
            assertEquals("https://login.secondlife.com/cgi-bin/login.cgi", http.requests[1].first)
        }

    @Test fun validateRedirectUrlNormalizesSchemesDefaultPortsAndIpv6() {
        // Explicit default ports and uppercase scheme/host
        LoginClient.validateRedirectUrl("https://grid.example.com/login", "HTTPS://GRID.EXAMPLE.COM:443/next")
        LoginClient.validateRedirectUrl("https://grid.example.com:443/login", "https://grid.example.com/next")
        LoginClient.validateRedirectUrl("http://login.osgrid.org/", "HTTP://LOGIN.OSGRID.ORG:80/next")
        LoginClient.validateRedirectUrl("http://login.osgrid.org:80/", "http://login.osgrid.org/next")
        // Local dev / mock grids
        LoginClient.validateRedirectUrl(Grid.MOCK.loginUrl, "http://10.0.2.2:9000/next")
        // Second Life HTTPS subdomains
        LoginClient.validateRedirectUrl(
            Grid.AGNI.loginUrl,
            "HTTPS://LOGIN2.AGNI.LINDENLAB.COM:443/cgi-bin/login.cgi",
        )
        // Bracketed IPv6 hosts
        LoginClient.validateRedirectUrl("http://[::1]:9000/login", "http://[::1]:9000/next")
        LoginClient.validateRedirectUrl("http://[2001:DB8::1]/login", "HTTP://[2001:db8::1]:80/next")
        LoginClient.validateRedirectUrl("https://[2001:db8::1]/login", "https://[2001:DB8::1]:443/next")
    }

    @Test fun validateRedirectUrlRejectsHttpsDowngrade() =
        runBlocking {
            assertInvalidRedirect(Grid.AGNI.loginUrl, "http://login.agni.lindenlab.com/cgi-bin/login.cgi")
            assertInvalidRedirect(Grid.AGNI.loginUrl, "http://login.agni.lindenlab.com:443/cgi-bin/login.cgi")
            assertInvalidRedirect("https://grid.example.com/login", "http://grid.example.com/login")
            assertInvalidRedirect("https://grid.example.com:8443/login", "http://grid.example.com:8443/login")

            val http = FakeHttp { _, _ -> indeterminate("http://login.agni.lindenlab.com/cgi-bin/login.cgi") }
            val e = runCatching { LoginClient.login(http, req) }.exceptionOrNull() as LoginFailure
            assertEquals("invalid_redirect", e.code)
            assertEquals(1, http.requests.size)
        }

    @Test fun validateRedirectUrlRejectsCrossHostAndCrossPort() =
        runBlocking {
            assertInvalidRedirect(Grid.AGNI.loginUrl, "https://lindenlab.com.evil.example/login")
            assertInvalidRedirect(Grid.AGNI.loginUrl, "https://notlindenlab.com/login")
            assertInvalidRedirect("http://127.0.0.1:9000/login", "http://localhost:9000/login")
            assertInvalidRedirect("http://127.0.0.1:9000/login", "http://127.0.0.1:9001/login")
            assertInvalidRedirect("https://grid.example.com/login", "https://grid.example.com:8443/login")
            assertInvalidRedirect("http://[::1]:9000/login", "http://[::1]:9001/login")

            val http = FakeHttp { _, _ -> indeterminate("https://evil.example/steal") }
            val e = runCatching { LoginClient.login(http, req) }.exceptionOrNull() as LoginFailure
            assertEquals("invalid_redirect", e.code)
            assertEquals(1, http.requests.size)
        }

    @Test fun validateRedirectUrlRejectsUserinfoNonHttpAndMalformedUrls() {
        assertInvalidRedirect(Grid.AGNI.loginUrl, "https://login.agni.lindenlab.com@evil.example/login")
        assertInvalidRedirect(Grid.AGNI.loginUrl, "https://user:pass@login.agni.lindenlab.com/login")
        assertInvalidRedirect("http://127.0.0.1:9000/login", "http://user@127.0.0.1:9000/login")
        assertInvalidRedirect(Grid.AGNI.loginUrl, "file:///etc/passwd")
        assertInvalidRedirect(Grid.AGNI.loginUrl, "ftp://login.agni.lindenlab.com/login")
        assertInvalidRedirect(Grid.AGNI.loginUrl, "/relative/path")
        assertInvalidRedirect(Grid.AGNI.loginUrl, "https:///empty-host")
        assertInvalidRedirect(Grid.AGNI.loginUrl, "https://:443/empty-host")
        assertInvalidRedirect("http://[::1]:9000/login", "http://[]/empty-ipv6")
        assertInvalidRedirect("http://[::1]:9000/login", "http://[::1]evil:9000/login")
        assertInvalidRedirect(Grid.AGNI.loginUrl, "https://login.agni.lindenlab.com\\@evil.example/login")
        assertInvalidRedirect("http://127.0.0.1:9000/login", "http://127.0.0.1:99999/login")
    }

    @Test fun crossOriginIndeterminateRedirectNeverContactsSink() =
        runBlocking {
            val originHits = AtomicInteger(0)
            val sinkHits = AtomicInteger(0)
            val sinkServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            val originServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            try {
                sinkServer.createContext("/cross-origin-sink") { exchange ->
                    sinkHits.incrementAndGet()
                    val body = minimalSuccess().body
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                sinkServer.start()

                val sinkUrl = "http://127.0.0.1:${sinkServer.address.port}/cross-origin-sink"
                originServer.createContext("/login") { exchange ->
                    originHits.incrementAndGet()
                    val body = indeterminate(sinkUrl).body
                    exchange.sendResponseHeaders(200, body.size.toLong())
                    exchange.responseBody.use { it.write(body) }
                }
                originServer.start()

                val originUrl = "http://localhost:${originServer.address.port}/login"
                val testReq = req.copy(grid = Grid("test-origin", "Test Origin", originUrl), allowCleartextHttp = true)
                val e = runCatching { LoginClient.login(UrlConnectionHttp(), testReq) }.exceptionOrNull()
                assertTrue("Expected LoginFailure, got $e", e is LoginFailure)
                assertEquals("invalid_redirect", (e as LoginFailure).code)
                assertEquals(1, originHits.get())
                assertEquals(0, sinkHits.get())
            } finally {
                originServer.stop(0)
                sinkServer.stop(0)
            }
        }

    // llsdRoundTrip and llsdRejectsDoctype moved to commonTest (LlsdXmlTest)
    // when the XML seam moved Llsd to commonMain — they live there now.
}
