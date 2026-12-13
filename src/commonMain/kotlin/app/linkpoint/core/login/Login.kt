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
data class Grid(val key: String, val label: String, val loginUrl: String) {
    companion object {
        val AGNI = Grid("agni", "Second Life (Main Grid - Agni)", "https://login.agni.lindenlab.com/cgi-bin/login.cgi")
        val ADITI = Grid("aditi", "Second Life Beta (Aditi)", "https://login.aditi.lindenlab.com/cgi-bin/login.cgi")
        val OSGRID = Grid("osgrid", "OSgrid (OpenSim)", "http://login.osgrid.org/")
        val KITELY = Grid("kitely", "Kitely (OpenSim)", "http://login.kitely.com/")
        /** A fake grid for development: run `./gradlew :mockgrid:run --args=10.0.2.2` and point an emulator at it. */
        val MOCK = Grid("mock", "Mock grid (development)", "http://10.0.2.2:9000/login")
        val ALL = listOf(AGNI, ADITI, OSGRID, KITELY)
        fun byKey(key: String) = (ALL + MOCK).firstOrNull { it.key == key } ?: AGNI
    }
}

/** What a grid refused a login for. The UI uses [code], [mfaRequired], and [localized] to respond. */
class LoginFailure(
    val reason: String,
    val code: String,
    val mfaRequired: Boolean,
    override val message: String,
    val gridMessage: String? = null,
    val localized: LocalizedMessage = LocalizedMessage(StringKeys.LOGIN_ERROR_FAILED),
    val diagnostic: String? = gridMessage,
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
)

data class Buddy(val id: String, val rightsGiven: Int, val rightsHas: Int)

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
    private val REASONS = mapOf(
        "mfa_challenge" to ("mfa_required" to StringKeys.LOGIN_ERROR_MFA_REQUIRED),
        "key" to ("bad_credentials" to StringKeys.LOGIN_ERROR_BAD_CREDENTIALS),
        "presence" to ("already_logged_in" to StringKeys.LOGIN_ERROR_ALREADY_LOGGED_IN),
        "tos" to ("terms" to StringKeys.LOGIN_ERROR_TERMS),
        "update" to ("update_required" to StringKeys.LOGIN_ERROR_UPDATE_REQUIRED),
        "critical" to ("critical_message" to StringKeys.LOGIN_ERROR_CRITICAL_MESSAGE),
        "disabled" to ("account_disabled" to StringKeys.LOGIN_ERROR_ACCOUNT_DISABLED),
        "mfa_failure" to ("mfa_failed" to StringKeys.LOGIN_ERROR_MFA_FAILED),
    )

    private val OPTIONS = listOf(
        "inventory-root", "inventory-skeleton", "inventory-lib-root", "inventory-lib-owner", "inventory-skel-lib",
        "gestures", "display_names", "event_categories", "event_notifications", "classified_categories",
        "adult_compliant", "buddy-list", "newuser-config", "ui-config", "advanced-mode", "max-agent-groups",
        "map-server-url", "voice-config", "tutorial_setting", "login-flags", "global-textures",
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
     * A value that already looks hashed (35 characters, or carrying the "$1$" prefix) passes
     * through untouched, as clients have always decided it.
     */
    fun hashPassword(password: String, truncate: Boolean = true): String {
        if (password.length == 35 || password.startsWith("$1$")) return password
        return "$1$" + md5Hex(if (truncate && password.length > MAX_PASSWORD_LENGTH) password.take(MAX_PASSWORD_LENGTH) else password)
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

    private fun isHostOrSubdomain(host: String, domain: String): Boolean =
        host.equals(domain, ignoreCase = true) || host.endsWith(".$domain", ignoreCase = true)

    /** Split a typed name into first and last. Separators are space, dot or underscore. */
    fun parseName(username: String, language: String = "en"): Pair<String, String> {
        val name = username.trim()
        var split = name.length
        for (sep in " ._") {
            val at = name.indexOf(sep)
            if (at != -1 && at < split) split = at
        }
        val first = name.substring(0, split).trim()
        val last = (if (split < name.length) name.substring(split + 1) else "").trim().ifEmpty { "Resident" }
        require(first.isNotEmpty()) { LocalizedMessage(StringKeys.LOGIN_VALIDATION_AVATAR_NAME_REQUIRED).resolve(language) }
        require((first + last).none { it.code < 0x20 || it in "<>&\"'" }) {
            LocalizedMessage(StringKeys.LOGIN_VALIDATION_AVATAR_NAME_INVALID).resolve(language)
        }
        return first to last
    }

    /**
     * "home" and "last" are accepted directly. A "uri:Region&x&y&z" start must name a region and may
     * carry only three numeric coordinates, so a caller cannot smuggle other login fields.
     */
    fun normalizeStart(start: String, language: String = "en"): String {
        val value = start.trim().ifEmpty { "last" }
        if (value == "first" || value == "home") return "home"
        if (!value.startsWith("uri:", ignoreCase = true)) return "last"
        val parts = value.substring(4).split('&')
        val region = parts[0]
        val coords = parts.drop(1)
        require(Regex("""[\w .'-]{1,64}""").matches(region) && (coords.isEmpty() || coords.size == 3) &&
            coords.all { Regex("""-?\d{1,4}""").matches(it) }) {
            LocalizedMessage(StringKeys.LOGIN_VALIDATION_START_LOCATION_INVALID).resolve(language)
        }
        return "uri:" + (listOf(region) + (if (coords.size == 3) coords else listOf("128", "128", "30"))).joinToString("&")
    }

    fun buildParams(req: LoginRequest, language: String = "en"): Map<String, Any?> {
        val (first, last) = parseName(req.username, language)
        require(req.password.isNotEmpty()) { LocalizedMessage(StringKeys.LOGIN_VALIDATION_PASSWORD_REQUIRED).resolve(language) }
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
        params["agree_to_tos"] = true
        params["read_critical"] = true
        params["options"] = OPTIONS
        if (req.mfaToken.isNotBlank()) params["token"] = req.mfaToken.replace(Regex("\\s+"), "").take(32)
        if (req.mfaHash.isNotBlank()) params["mfa_hash"] = req.mfaHash.take(256)
        return params
    }

    fun describeFailure(response: Map<String, Any?>, language: String = "en"): LoginFailure {
        val reason = response["reason"]?.toString() ?: ""
        val known = REASONS[reason]
        val gridMessage = response["message"]?.toString()
        val localized = when {
            known != null -> LocalizedMessage(known.second)
            !gridMessage.isNullOrBlank() -> LocalizedMessage.of(StringKeys.LOGIN_ERROR_FAILED_REASON, "reason" to gridMessage)
            else -> LocalizedMessage(StringKeys.LOGIN_ERROR_FAILED)
        }
        val rendered = when {
            known != null -> localized.resolve(language)
            !gridMessage.isNullOrBlank() -> gridMessage
            else -> localized.resolve(language)
        }
        return LoginFailure(
            reason = reason,
            code = known?.first ?: "login_failed",
            mfaRequired = reason == "mfa_challenge" || reason == "mfa_failure",
            message = rendered,
            gridMessage = gridMessage,
            localized = localized,
            diagnostic = gridMessage ?: reason.takeIf { it.isNotBlank() },
        )
    }

    /** Log in. Throws [LoginFailure] when the grid refuses, or another exception for transport problems. */
    suspend fun login(http: Http, req: LoginRequest, language: String = "en"): LoginResult {
        var url = req.grid.loginUrl
        var params = buildParams(req, language)
        repeat(4) {
            val body = XmlRpc.methodCall("login_to_simulator", params).encodeToByteArray()
            val response = http.post(url, body, "text/xml", mapOf("Accept" to "text/xml, application/xml"), 60_000)
            // Was java.io.IOException while this file lived in jvmMain; since the
            // HTTP seam's step 4 the transport failure is the common HttpException
            // (the migration the seam's step 2 deferred to this file's own move).
            // English message string unchanged; the status and LocalizedMessage ride along on the type.
            if (!response.ok) {
                val localized = LocalizedMessage.of(StringKeys.LOGIN_ERROR_SERVER_HTTP, "status" to response.status.toString())
                throw HttpException(localized.resolve(language), response.status, localized = localized)
            }
            val value = try {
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
            val map = value as? Map<String, Any?>
                ?: throw IllegalArgumentException(LocalizedMessage(StringKeys.LOGIN_ERROR_UNEXPECTED_RESPONSE).resolve(language))
            when (map["login"]?.toString()) {
                "true" -> return parseResult(map, language)
                "indeterminate" -> {
                    // The grid redirects the login to another service, with extra options to request.
                    val next = map["next_url"]?.toString() ?: throw describeFailure(map, language)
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

    fun parseResult(m: Map<String, Any?>, language: String = "en"): LoginResult {
        fun str(k: String) = m[k]?.toString() ?: ""
        fun int(k: String) = (m[k] as? Number)?.toInt() ?: str(k).toIntOrNull() ?: 0
        val buddies = (m["buddy-list"] as? List<*>).orEmpty().mapNotNull { b ->
            val bm = b as? Map<*, *> ?: return@mapNotNull null
            val id = bm["buddy_id"]?.toString() ?: return@mapNotNull null
            Buddy(id, (bm["buddy_rights_given"] as? Number)?.toInt() ?: 0, (bm["buddy_rights_has"] as? Number)?.toInt() ?: 0)
        }
        val root = ((m["inventory-root"] as? List<*>)?.firstOrNull() as? Map<*, *>)?.get("folder_id")?.toString()
        val skeleton = (m["inventory-skeleton"] as? List<*>).orEmpty().mapNotNull { f ->
            val fm = f as? Map<*, *> ?: return@mapNotNull null
            // The skeleton's ids are the common Uuid now (InventoryFolder is a
            // common type since this move). Uuid.parse is the failure-tolerant
            // counterpart of the runCatching { UUID.fromString(...) } this was:
            // a missing or malformed id drops the folder, exactly as before.
            // Strict-canonical parsing is the audited tightening of
            // docs/UUID-DECISION.md — grid-emitted ids are canonical.
            val id = Uuid.parse(fm["folder_id"]?.toString() ?: "") ?: return@mapNotNull null
            val parent = Uuid.parse(fm["parent_id"]?.toString() ?: "")?.takeIf { it != Uuid.ZERO }
            InventoryFolder(id, parent, fm["name"]?.toString() ?: "", (fm["type_default"] as? Number)?.toInt() ?: -1, (fm["version"] as? Number)?.toInt() ?: 0)
        }
        require(str("agent_id").isNotEmpty() && str("session_id").isNotEmpty()) {
            LocalizedMessage(StringKeys.LOGIN_ERROR_MISSING_SESSION).resolve(language)
        }
        // `first_login` (U-56): the grid may answer a Boolean, an
        // integer 1/0, or the string "1"/"true"; anything else (or
        // absent) is null — the flag is surfaced, never assumed.
        val firstLogin: Boolean? = when (val v = m["first_login"]) {
            is Boolean -> v
            is Number -> v.toInt() != 0
            is String -> when (v.trim().lowercase()) {
                "1", "true" -> true
                "0", "false" -> false
                else -> null
            }
            else -> null
        }
        return LoginResult(
            agentId = str("agent_id"), sessionId = str("session_id"), secureSessionId = str("secure_session_id"),
            circuitCode = int("circuit_code"), simIp = str("sim_ip"), simPort = int("sim_port"),
            seedCapability = str("seed_capability"),
            firstName = str("first_name").trim('"'), lastName = str("last_name").trim('"'),
            regionX = int("region_x"), regionY = int("region_y"),
            message = str("message"), buddies = buddies, inventoryRootId = root, inventorySkeleton = skeleton,
            mfaHash = m["mfa_hash"]?.toString()?.takeIf { it.isNotEmpty() }, firstLogin = firstLogin, raw = m,
        )
    }
}
