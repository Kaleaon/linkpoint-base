package app.linkpoint.core.login

import app.linkpoint.base.Uuid
import app.linkpoint.core.ViewerIdentity
import app.linkpoint.core.digest.Digests
import app.linkpoint.core.i18n.LocalizedMessage
import app.linkpoint.core.i18n.StringKeys
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.net.Http
import app.linkpoint.core.net.HttpException

/** A grid a resident can log in to. */
data class Grid(
    val key: String,
    val label: String,
    val loginUrl: String,
    /** HTTPS URL where this grid's Terms of Service can be read, or empty when unpublished. */
    val termsUrl: String = "",
    /** Optional metadata discovered via OpenSimulator `/get_grid_info`. */
    val gridInfo: GridInfo? = null,
) {
    /** 3-argument secondary constructor preserving Kotlin and Swift (`linkpoint_base`) compatibility. */
    constructor(key: String, label: String, loginUrl: String) : this(key, label, loginUrl, "", null)

    /** 4-argument secondary constructor preserving Kotlin and Swift (`linkpoint_base`) compatibility. */
    constructor(
        key: String,
        label: String,
        loginUrl: String,
        termsUrl: String,
    ) : this(key, label, loginUrl, termsUrl, null)

    companion object {
        const val SECOND_LIFE_TERMS_URL = "https://lindenlab.com/legal/second-life-terms-and-conditions"
        val AGNI =
            Grid(
                "agni",
                "Second Life (Main Grid - Agni)",
                "https://login.agni.lindenlab.com/cgi-bin/login.cgi",
                termsUrl = SECOND_LIFE_TERMS_URL,
            )
        val ADITI =
            Grid(
                "aditi",
                "Second Life Beta (Aditi)",
                "https://login.aditi.lindenlab.com/cgi-bin/login.cgi",
                termsUrl = SECOND_LIFE_TERMS_URL,
            )
        val OSGRID = Grid("osgrid", "OSgrid (OpenSim)", "https://login.osgrid.org/")
        val KITELY = Grid("kitely", "Kitely (OpenSim)", "https://grid.kitely.com:8002/")

        /** Development-only local grid over cleartext HTTP: run `./gradlew :mockgrid:run --args=10.0.2.2`, point an emulator at it, and pass `allowCleartextHttp = true` on [LoginRequest]. */
        val MOCK = Grid("mock", "Mock grid (development)", "http://10.0.2.2:9000/login")
        val ALL = listOf(AGNI, ADITI, OSGRID, KITELY)

        fun byKey(key: String) = (ALL + MOCK).firstOrNull { it.key == key } ?: AGNI
    }
}

/**
 * What a grid refused a login for. The UI uses [code], [mfaRequired], [tosRequired],
 * [criticalRequired], [noticeUrl], [gridMessage], and [localized] to respond.
 */
class LoginFailure(
    val reason: String,
    val code: String,
    val mfaRequired: Boolean,
    override val message: String,
    val gridMessage: String? = null,
    val localized: LocalizedMessage = LocalizedMessage(StringKeys.LOGIN_ERROR_FAILED),
    val diagnostic: String? = gridMessage,
    /** True when the grid refused login with `reason = "tos"` until Terms of Service are accepted. */
    val tosRequired: Boolean = false,
    /** True when the grid refused login with `reason = "critical"` until a critical notice is acknowledged. */
    val criticalRequired: Boolean = false,
    /**
     * Validated `https://` notice URL returned by the grid (for example on `"tos"` or
     * `"critical"` refusals), or null.
     */
    val noticeUrl: String? = null,
) : Exception(message)

data class LoginRequest(
    val grid: Grid,
    /** "First Last", "first.last" or a single name (last name becomes "Resident"). */
    val username: String,
    val password: String,
    val start: String = "last",
    val mfaToken: String = "",
    val mfaHash: String = "",
    /** A random id kept on this install; hashed into the id0 / mac fields, never sent raw. */
    val deviceId: String,
    val platformVersion: String = "Android",
    /**
     * The `platform` login field's value. docs/MESSAGE-DIGEST-SEAM-DESIGN.md
     * §8 flagged the previously hardcoded "Android" in `buildParams`: it must
     * not be carried to Apple targets verbatim, so the value is a request
     * parameter with this per-platform source. The default keeps every
     * existing consumer's wire bytes identical ("Android"); a shell on
     * another platform passes its own string.
     */
    val platform: String = "Android",
    /**
     * Explicit opt-in for cleartext `http://` login endpoints and `http://`
     * `next_url` redirects, intended only for local development (such as
     * [Grid.MOCK]) or legacy self-hosted HTTP-only OpenSim grids. Defaults to
     * `false` so credentials and MFA tokens are never sent in cleartext by
     * accident.
     */
    val allowCleartextHttp: Boolean = false,
    /**
     * Explicit opt-in indicating the resident has been shown this grid's Terms
     * of Service and accepted them. Serialized to `agree_to_tos`; defaults to
     * `false` so no caller asserts legal acceptance by accident. Native shells
     * (including Apple's `SessionBridge.swift`) pass their stored per-grid
     * acceptance state here.
     */
    val tosAccepted: Boolean = false,
    /**
     * Explicit opt-in indicating the resident has read and acknowledged a
     * grid's critical notice (after a `reason = "critical"` refusal).
     * Serialized to `read_critical`; defaults to `false`. Native shells
     * (including Apple's `SessionBridge.swift`) pass their session notice
     * acknowledgment state here.
     */
    val criticalRead: Boolean = false,
)

data class Buddy(
    val id: String,
    val rightsGiven: Int,
    val rightsHas: Int,
)

data class LoginResult(
    val agentId: String,
    val sessionId: String,
    val secureSessionId: String,
    val circuitCode: Int,
    val simIp: String,
    val simPort: Int,
    val seedCapability: String,
    val firstName: String,
    val lastName: String,
    val regionX: Int,
    val regionY: Int,
    val message: String,
    val buddies: List<Buddy>,
    val inventoryRootId: String?,
    val inventorySkeleton: List<InventoryFolder> = emptyList(),
    /** Returned after an MFA login so this device is not challenged again. */
    val mfaHash: String?,
    /**
     * The login response's `first_login` flag (U-56): whether the grid
     * reports this as the account's first login ever. Null when the grid
     * does not send it. This is NOT the install first-run flag — that is
     * [app.linkpoint.core.mode.ViewerModeState.firstRun], cleared by the
     * session after the first successful login; the two must never be
     * conflated (D56.3).
     */
    val firstLogin: Boolean? = null,
    val raw: Map<String, Any?>,
) {
    val fullName: String get() = "$firstName $lastName"
}

object LoginClient {
    private val REASONS =
        mapOf(
            "mfa_challenge" to ("mfa_required" to StringKeys.LOGIN_ERROR_MFA_REQUIRED),
            "key" to ("bad_credentials" to StringKeys.LOGIN_ERROR_BAD_CREDENTIALS),
            "presence" to ("already_logged_in" to StringKeys.LOGIN_ERROR_ALREADY_LOGGED_IN),
            "tos" to ("terms" to StringKeys.LOGIN_ERROR_TERMS),
            "update" to ("update_required" to StringKeys.LOGIN_ERROR_UPDATE_REQUIRED),
            "critical" to ("critical_message" to StringKeys.LOGIN_ERROR_CRITICAL_MESSAGE),
            "disabled" to ("account_disabled" to StringKeys.LOGIN_ERROR_ACCOUNT_DISABLED),
            "mfa_failure" to ("mfa_failed" to StringKeys.LOGIN_ERROR_MFA_FAILED),
        )

    private val OPTIONS =
        listOf(
            "inventory-root",
            "inventory-skeleton",
            "inventory-lib-root",
            "inventory-lib-owner",
            "inventory-skel-lib",
            "gestures",
            "display_names",
            "event_categories",
            "event_notifications",
            "classified_categories",
            "adult_compliant",
            "buddy-list",
            "newuser-config",
            "ui-config",
            "advanced-mode",
            "max-agent-groups",
            "map-server-url",
            "voice-config",
            "tutorial_setting",
            "login-flags",
            "global-textures",
        )

    /**
     * Lowercase hex MD5 of the string's UTF-8 bytes. Delegates to the
     * common [Digests] implementation (WORK-QUEUE seam #5), so the
     * wire values are identical on every platform. (This file moved to
     * commonMain with seam #3 step 4 / seam #4 step 3, once both seams'
     * gates had cleared.)
     */
    fun md5Hex(text: String): String = Digests.md5Hex(text)

    /** How many characters of a password Second Life's login server takes into account. */
    const val MAX_PASSWORD_LENGTH = 16

    private const val PREHASHED_PREFIX = "$1$"
    private const val PREHASHED_LENGTH = 35 // "$1$" + 32 ASCII hex digits

    private fun isPreHashedPassword(password: String): Boolean =
        password.length == PREHASHED_LENGTH &&
            password.startsWith(PREHASHED_PREFIX) &&
            (PREHASHED_PREFIX.length until PREHASHED_LENGTH).all { i ->
                val c = password[i]
                c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
            }

    /**
     * The password as it goes to a login server: "$1$" plus the MD5 hex of the password.
     *
     * Truncation parity (LibreMetaverse `LoginRequest.HashPassword`, cross-proved live against a
     * local OpenSim on Nov 28, 2026): only Second Life's login server reads just the first
     * [MAX_PASSWORD_LENGTH] characters, so only there is the password truncated before hashing.
     * Other grids — OpenSim keeps a hash of the whole password as created — reject a hash of the
     * first 16 characters, so the previous unconditional truncation made every OpenSim login with
     * a password longer than 16 characters fail with reason "key". For passwords of 16 characters
     * or fewer both forms are identical, so Second Life logins are byte-for-byte unchanged.
     * Only a valid pre-hashed digest (exactly 35 characters: "$1$" followed by 32 ASCII
     * hexadecimal digits) passes through untouched; all other inputs are hashed.
     */
    fun hashPassword(
        password: String,
        truncate: Boolean = true,
    ): String {
        if (isPreHashedPassword(password)) return password
        val toHash =
            if (truncate && password.length > MAX_PASSWORD_LENGTH) {
                password.take(MAX_PASSWORD_LENGTH)
            } else {
                password
            }
        return PREHASHED_PREFIX + md5Hex(toHash)
    }

    /** Whether a login URL is Linden Lab's (Second Life main or beta grid), as opposed to an OpenSim or other grid. */
    fun isSecondLifeLoginServer(loginUrl: String): Boolean {
        val host = hostOf(loginUrl) ?: return false
        return isHostOrSubdomain(host, "lindenlab.com") || isHostOrSubdomain(host, "secondlife.com")
    }

    /**
     * The host of an absolute URL, or null when it has none — the common-code
     * replacement for the `java.net.URI(...).host` this used while the file
     * lived in jvmMain (WORK-QUEUE seam #3 step 4). Login URLs are
     * operator-configured http(s) endpoints, so only the scheme/authority
     * shape is parsed: userinfo and port are stripped, a bracketed IPv6
     * literal is unwrapped, and anything without a `scheme://authority`
     * shape has no host (matching the null `java.net.URI` returned for
     * relative or hostless input, which the caller maps to false).
     */
    private fun hostOf(url: String): String? {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0) return null
        val authority = url.substring(schemeEnd + 3).takeWhile { it != '/' && it != '?' && it != '#' }
        if (authority.isEmpty()) return null
        val hostPort = authority.substringAfterLast('@')
        if (hostPort.startsWith("[")) {
            val close = hostPort.indexOf(']')
            return if (close > 1) hostPort.substring(1, close) else null
        }
        return hostPort.substringBefore(':').ifEmpty { null }
    }

    private data class ParsedHttpUrl(
        val scheme: String,
        val host: String,
        val port: Int,
    )

    private fun parseHttpUrl(url: String): ParsedHttpUrl? {
        if (url.any { it.code < 0x20 || it.code == 0x7f }) return null
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0) return null
        val scheme = url.substring(0, schemeEnd).lowercase()
        val defaultPort =
            when (scheme) {
                "http" -> 80
                "https" -> 443
                else -> return null
            }
        val authority = url.substring(schemeEnd + 3).takeWhile { it != '/' && it != '?' && it != '#' }
        if (authority.isEmpty()) return null
        if ('@' in authority || '\\' in authority || authority.any { it.code <= 0x20 }) return null

        val host: String
        val port: Int
        if (authority.startsWith('[')) {
            val close = authority.indexOf(']')
            if (close <= 1) return null
            host = authority.substring(1, close).lowercase()
            val rest = authority.substring(close + 1)
            port =
                when {
                    rest.isEmpty() -> defaultPort
                    rest.startsWith(':') -> parsePort(rest.substring(1)) ?: return null
                    else -> return null
                }
        } else {
            if ('[' in authority || ']' in authority) return null
            val colon = authority.indexOf(':')
            if (colon == -1) {
                host = authority.lowercase()
                port = defaultPort
            } else {
                host = authority.substring(0, colon).lowercase()
                port = parsePort(authority.substring(colon + 1)) ?: return null
            }
        }
        if (host.isEmpty()) return null
        return ParsedHttpUrl(scheme, host, port)
    }

    private fun parsePort(portStr: String): Int? {
        if (portStr.isEmpty() || !portStr.all { it in '0'..'9' }) return null
        return portStr.toIntOrNull()?.takeIf { it in 1..65535 }
    }

    /**
     * Validates an `indeterminate` login redirect target ([nextUrl]) against the initial
     * [initialUrl] before re-POSTing credentials. Throws [LoginFailure] with code
     * `"invalid_redirect"` if the target is malformed, contains userinfo, downgrades HTTPS to
     * HTTP, or leaves the allowed host/port scope.
     */
    fun validateRedirectUrl(
        initialUrl: String,
        nextUrl: String,
    ) {
        fun reject(detail: String): Nothing =
            throw LoginFailure(
                reason = "invalid_redirect",
                code = "invalid_redirect",
                mfaRequired = false,
                message = "The login server redirected to an untrusted URL: $detail",
            )

        val initial = parseHttpUrl(initialUrl) ?: reject("invalid initial login URL")
        val next = parseHttpUrl(nextUrl) ?: reject("invalid redirect URL")
        if (initial.scheme == "https" && next.scheme != "https") {
            reject("HTTPS downgrade is not allowed")
        }
        if (isSecondLifeLoginServer(initialUrl)) {
            if (next.scheme != "https" || !isSecondLifeLoginServer(nextUrl)) {
                reject("redirect left Second Life HTTPS login servers")
            }
        } else {
            if (next.host != initial.host || next.port != initial.port) {
                reject("redirect left initial login host or port")
            }
        }
    }

    /**
     * Validates a notice URL extracted from a grid login failure response.
     * Returns the trimmed URL only when it is a well-formed `https://` URL
     * without control characters or userinfo; returns `null` otherwise without
     * throwing.
     */
    fun validateNoticeUrl(rawUrl: String?): String? =
        rawUrl
            ?.takeIf { it.isNotBlank() && it.none(Char::isISOControl) }
            ?.trim()
            ?.takeIf { parseHttpUrl(it)?.scheme == "https" }

    private fun isHostOrSubdomain(
        host: String,
        domain: String,
    ): Boolean = host.equals(domain, ignoreCase = true) || host.endsWith(".$domain", ignoreCase = true)

    /** Split a typed name into first and last. Separators are space, dot or underscore. */
    fun parseName(
        username: String,
        language: String = "en",
    ): Pair<String, String> {
        val name = username.trim()
        var split = name.length
        for (sep in " ._") {
            val at = name.indexOf(sep)
            if (at != -1 && at < split) split = at
        }
        val first = name.substring(0, split).trim()
        val last = (if (split < name.length) name.substring(split + 1) else "").trim().ifEmpty { "Resident" }
        require(
            first.isNotEmpty(),
        ) { LocalizedMessage(StringKeys.LOGIN_VALIDATION_AVATAR_NAME_REQUIRED).resolve(language) }
        require((first + last).none { it.code < 0x20 || it in "<>&\"'" }) {
            LocalizedMessage(StringKeys.LOGIN_VALIDATION_AVATAR_NAME_INVALID).resolve(language)
        }
        return first to last
    }

    /**
     * "home" and "last" are accepted directly. A "uri:Region&x&y&z" start must name a region and may
     * carry only three numeric coordinates, so a caller cannot smuggle other login fields.
     */
    fun normalizeStart(
        start: String,
        language: String = "en",
    ): String {
        val value = start.trim().ifEmpty { "last" }
        return when {
            value == "first" || value == "home" -> "home"
            !value.startsWith("uri:", ignoreCase = true) -> "last"
            else -> {
                val parts = value.substring(4).split('&')
                val region = parts[0]
                val coords = parts.drop(1)
                require(
                    Regex("""[\w .'-]{1,64}""").matches(region) &&
                        (coords.isEmpty() || coords.size == 3) &&
                        coords.all { Regex("""-?\d{1,4}""").matches(it) },
                ) {
                    LocalizedMessage(StringKeys.LOGIN_VALIDATION_START_LOCATION_INVALID).resolve(language)
                }
                val resolvedCoords = if (coords.size == 3) coords else listOf("128", "128", "30")
                "uri:" + (listOf(region) + resolvedCoords).joinToString("&")
            }
        }
    }

    fun buildParams(
        req: LoginRequest,
        language: String = "en",
    ): Map<String, Any?> {
        val (first, last) = parseName(req.username, language)
        require(
            req.password.isNotEmpty(),
        ) { LocalizedMessage(StringKeys.LOGIN_VALIDATION_PASSWORD_REQUIRED).resolve(language) }
        val params = LinkedHashMap<String, Any?>()
        params["first"] = first
        params["last"] = last
        params["passwd"] = hashPassword(req.password, truncate = isSecondLifeLoginServer(req.grid.loginUrl))
        params["start"] = normalizeStart(req.start, language)
        params["channel"] = ViewerIdentity.CHANNEL
        params["version"] = ViewerIdentity.VERSION
        params["platform"] = req.platform
        params["platform_version"] = req.platformVersion
        params["mac"] = md5Hex(req.deviceId + ":mac")
        params["id0"] = md5Hex(req.deviceId)
        params["viewer_digest"] = md5Hex(ViewerIdentity.IDENTITY)
        params["agree_to_tos"] = req.tosAccepted
        params["read_critical"] = req.criticalRead
        params["options"] = OPTIONS
        if (req.mfaToken.isNotBlank()) params["token"] = req.mfaToken.replace(Regex("\\s+"), "").take(32)
        if (req.mfaHash.isNotBlank()) params["mfa_hash"] = req.mfaHash.take(256)
        return params
    }

    private fun renderFailureMessage(
        known: Pair<String, String>?,
        localized: LocalizedMessage,
        gridMessage: String?,
        includeGridMessage: Boolean,
        language: String,
    ): String =
        when {
            includeGridMessage && known != null && !gridMessage.isNullOrBlank() ->
                "${localized.resolve(language)} $gridMessage"
            known != null -> localized.resolve(language)
            !gridMessage.isNullOrBlank() -> gridMessage
            else -> localized.resolve(language)
        }

    fun describeFailure(
        response: Map<String, Any?>,
        language: String = "en",
    ): LoginFailure {
        val reason = response["reason"]?.toString() ?: ""
        val known = REASONS[reason]
        val gridMessage = response["message"]?.toString()
        val tosRequired = reason == "tos"
        val criticalRequired = reason == "critical"
        val noticeUrl = validateNoticeUrl(response["url"]?.toString())
        val localized =
            when {
                known != null -> LocalizedMessage(known.second)
                !gridMessage.isNullOrBlank() ->
                    LocalizedMessage.of(
                        StringKeys.LOGIN_ERROR_FAILED_REASON,
                        "reason" to gridMessage,
                    )
                else -> LocalizedMessage(StringKeys.LOGIN_ERROR_FAILED)
            }
        val rendered =
            renderFailureMessage(
                known = known,
                localized = localized,
                gridMessage = gridMessage,
                includeGridMessage = tosRequired || criticalRequired,
                language = language,
            )
        return LoginFailure(
            reason = reason,
            code = known?.first ?: "login_failed",
            mfaRequired = reason == "mfa_challenge" || reason == "mfa_failure",
            message = rendered,
            gridMessage = gridMessage,
            localized = localized,
            diagnostic = gridMessage ?: reason.takeIf { it.isNotBlank() },
            tosRequired = tosRequired,
            criticalRequired = criticalRequired,
            noticeUrl = noticeUrl,
        )
    }

    private fun requireAllowedLoginUrl(
        url: String,
        allowCleartextHttp: Boolean,
    ) {
        val allowed =
            url.startsWith("https://", ignoreCase = true) ||
                (allowCleartextHttp && url.startsWith("http://", ignoreCase = true))
        require(allowed) {
            if (allowCleartextHttp) {
                "Login URL must use https:// or http://: $url"
            } else {
                "Refusing non-HTTPS login URL: $url (set allowCleartextHttp = true to allow cleartext HTTP)"
            }
        }
    }

    private fun parseLoginResponseMap(
        response: app.linkpoint.core.net.HttpResponse,
        language: String,
    ): Map<String, Any?> {
        if (!response.ok) {
            val localized =
                LocalizedMessage.of(
                    StringKeys.LOGIN_ERROR_SERVER_HTTP,
                    "status" to response.status.toString(),
                )
            throw HttpException(localized.resolve(language), response.status, localized = localized)
        }
        val value =
            try {
                XmlRpc.parseResponse(response.text)
            } catch (e: XmlRpc.Fault) {
                val localized = LocalizedMessage.of(StringKeys.LOGIN_ERROR_FAILED_REASON, "reason" to e.text)
                throw LoginFailure(
                    reason = "",
                    code = "login_failed",
                    mfaRequired = false,
                    message = localized.resolve(language),
                    gridMessage = e.text,
                    localized = localized,
                    diagnostic = e.text,
                )
            }

        @Suppress("UNCHECKED_CAST")
        return requireNotNull(value as? Map<String, Any?>) {
            LocalizedMessage(StringKeys.LOGIN_ERROR_UNEXPECTED_RESPONSE).resolve(language)
        }
    }

    /** Log in. Throws [LoginFailure] when the grid refuses, or another exception for transport problems. */
    suspend fun login(
        http: Http,
        req: LoginRequest,
        language: String = "en",
    ): LoginResult {
        var url = req.grid.loginUrl
        requireAllowedLoginUrl(url, req.allowCleartextHttp)
        var params = buildParams(req, language)
        repeat(4) {
            val body = XmlRpc.methodCall("login_to_simulator", params).encodeToByteArray()
            val response = http.post(url, body, "text/xml", mapOf("Accept" to "text/xml, application/xml"), 60_000)
            // Was java.io.IOException while this file lived in jvmMain; since the
            // HTTP seam's step 4 the transport failure is the common HttpException
            // (the migration the seam's step 2 deferred to this file's own move).
            // English message string unchanged; the status and LocalizedMessage ride along on the type.
            val map = parseLoginResponseMap(response, language)
            val next = if (map["login"]?.toString() == "indeterminate") map["next_url"]?.toString() else null
            when {
                map["login"]?.toString() == "true" -> return parseResult(map, language)
                next != null -> {
                    // The grid redirects the login to another service, with extra options to request.
                    validateRedirectUrl(req.grid.loginUrl, next)
                    requireAllowedLoginUrl(next, req.allowCleartextHttp)
                    url = next
                    val extra = (map["next_options"] as? List<*>)?.mapNotNull { it?.toString() }.orEmpty()
                    params = params + ("options" to extra.ifEmpty { OPTIONS })
                }
                else -> throw describeFailure(map, language)
            }
        }
        val localized = LocalizedMessage(StringKeys.LOGIN_ERROR_TOO_MANY_REDIRECTS)
        throw LoginFailure("", "login_failed", false, localized.resolve(language), localized = localized)
    }

    private fun parseBuddies(m: Map<String, Any?>): List<Buddy> =
        (m["buddy-list"] as? List<*>).orEmpty().mapNotNull { b ->
            val bm = b as? Map<*, *> ?: return@mapNotNull null
            val id = bm["buddy_id"]?.toString() ?: return@mapNotNull null
            Buddy(
                id,
                (bm["buddy_rights_given"] as? Number)?.toInt() ?: 0,
                (bm["buddy_rights_has"] as? Number)?.toInt() ?: 0,
            )
        }

    private fun parseInventorySkeleton(m: Map<String, Any?>): List<InventoryFolder> =
        (m["inventory-skeleton"] as? List<*>).orEmpty().mapNotNull { f ->
            val fm = f as? Map<*, *> ?: return@mapNotNull null
            // The skeleton's ids are the common Uuid now (InventoryFolder is a
            // common type since this move). Uuid.parse is the failure-tolerant
            // counterpart of the runCatching { UUID.fromString(...) } this was:
            // a missing or malformed id drops the folder, exactly as before.
            // Strict-canonical parsing is the audited tightening of
            // docs/UUID-DECISION.md — grid-emitted ids are canonical.
            val id = Uuid.parse(fm["folder_id"]?.toString() ?: "") ?: return@mapNotNull null
            val parent = Uuid.parse(fm["parent_id"]?.toString() ?: "")?.takeIf { it != Uuid.ZERO }
            InventoryFolder(
                id,
                parent,
                fm["name"]?.toString() ?: "",
                (fm["type_default"] as? Number)?.toInt() ?: -1,
                (fm["version"] as? Number)?.toInt() ?: 0,
            )
        }

    private fun parseFirstLogin(rawValue: Any?): Boolean? =
        // `first_login` (U-56): the grid may answer a Boolean, an
        // integer 1/0, or the string "1"/"true"; anything else (or
        // absent) is null — the flag is surfaced, never assumed.
        when (rawValue) {
            is Boolean -> rawValue
            is Number -> rawValue.toInt() != 0
            is String ->
                when (rawValue.trim().lowercase()) {
                    "1", "true" -> true
                    "0", "false" -> false
                    else -> null
                }
            else -> null
        }

    fun parseResult(
        m: Map<String, Any?>,
        language: String = "en",
    ): LoginResult {
        fun str(k: String) = m[k]?.toString() ?: ""

        fun int(k: String) = (m[k] as? Number)?.toInt() ?: str(k).toIntOrNull() ?: 0
        val root = ((m["inventory-root"] as? List<*>)?.firstOrNull() as? Map<*, *>)?.get("folder_id")?.toString()
        require(str("agent_id").isNotEmpty() && str("session_id").isNotEmpty()) {
            LocalizedMessage(StringKeys.LOGIN_ERROR_MISSING_SESSION).resolve(language)
        }
        return LoginResult(
            agentId = str("agent_id"),
            sessionId = str("session_id"),
            secureSessionId = str("secure_session_id"),
            circuitCode = int("circuit_code"),
            simIp = str("sim_ip"),
            simPort = int("sim_port"),
            seedCapability = str("seed_capability"),
            firstName = str("first_name").trim('"'),
            lastName = str("last_name").trim('"'),
            regionX = int("region_x"),
            regionY = int("region_y"),
            message = str("message"),
            buddies = parseBuddies(m),
            inventoryRootId = root,
            inventorySkeleton = parseInventorySkeleton(m),
            mfaHash = m["mfa_hash"]?.toString()?.takeIf { it.isNotEmpty() },
            firstLogin = parseFirstLogin(m["first_login"]),
            raw = m,
        )
    }
}
