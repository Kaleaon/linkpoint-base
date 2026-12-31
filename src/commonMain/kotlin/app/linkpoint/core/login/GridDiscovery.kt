package app.linkpoint.core.login

import app.linkpoint.core.digest.Digests
import app.linkpoint.core.llsd.XmlLite
import app.linkpoint.core.net.Http

/** Maximum response size (1 MiB) accepted from `/get_grid_info`. */
const val MAX_GRID_INFO_BYTES: Int = 1024 * 1024

private const val DEFAULT_GRID_INFO_TIMEOUT_MS: Int = 15_000
private const val HTTP_DEFAULT_PORT: Int = 80
private const val HTTPS_DEFAULT_PORT: Int = 443
private const val MAX_PORT: Int = 65535
private const val MAX_KEY_HOST_SLUG_LENGTH: Int = 24
private const val KEY_HASH_PREFIX_LENGTH: Int = 8
private const val CONTROL_CHAR_LIMIT: Int = 0x20
private const val DEL_CHAR_CODE: Int = 0x7f
private const val SCHEME_SEPARATOR: String = "://"

/**
 * Metadata returned by an OpenSimulator grid's `GET /get_grid_info` endpoint.
 *
 * All URL fields are sanitized to well-formed `http://` or `https://` URLs
 * without control characters or userinfo when parsed via [parseGridInfoXml].
 */
data class GridInfo(
    val gridNick: String? = null,
    val gridName: String? = null,
    val loginUrl: String? = null,
    val welcomeUrl: String? = null,
    val destinationsUrl: String? = null,
    val registerUrl: String? = null,
    val passwordUrl: String? = null,
    val helpUrl: String? = null,
    val economyUrl: String? = null,
)

private data class ParsedUriParts(
    val scheme: String,
    val host: String,
    val port: Int,
    val isIpv6: Boolean,
    val suffix: String,
) {
    fun defaultPort(): Int = if (scheme == "https") HTTPS_DEFAULT_PORT else HTTP_DEFAULT_PORT

    fun formattedAuthority(): String {
        val hostPart = if (isIpv6) "[$host]" else host
        return if (port == defaultPort()) hostPart else "$hostPart:$port"
    }

    fun origin(): String = "$scheme$SCHEME_SEPARATOR${formattedAuthority()}"
}

private object GridUriParser {
    private val SUFFIX_DELIMITERS = charArrayOf('/', '?', '#')

    fun parsePort(portStr: String): Int? =
        portStr
            .takeIf { it.isNotEmpty() && it.all { c -> c in '0'..'9' } }
            ?.toIntOrNull()
            ?.takeIf { it in 1..MAX_PORT }

    private fun parseIpv6Authority(
        authority: String,
        defaultPort: Int,
    ): Triple<String, Int, Boolean>? {
        val close = authority.indexOf(']')
        if (close <= 1) return null
        val host = authority.substring(1, close).lowercase()
        val rest = authority.substring(close + 1)
        val port =
            when {
                rest.isEmpty() -> defaultPort
                rest.startsWith(':') -> parsePort(rest.substring(1))
                else -> null
            }
        return if (host.isNotEmpty() && port != null) Triple(host, port, true) else null
    }

    private fun parseHostPortAuthority(
        authority: String,
        defaultPort: Int,
    ): Triple<String, Int, Boolean>? {
        if ('[' in authority || ']' in authority) return null
        val colon = authority.indexOf(':')
        val host = (if (colon == -1) authority else authority.substring(0, colon)).lowercase()
        val port = if (colon == -1) defaultPort else parsePort(authority.substring(colon + 1))
        return if (host.isNotEmpty() && port != null) Triple(host, port, false) else null
    }

    private fun parseAuthority(
        authority: String,
        defaultPort: Int,
    ): Triple<String, Int, Boolean>? {
        val forbidden =
            authority.isEmpty() ||
                '@' in authority ||
                '\\' in authority ||
                authority.any { it.code <= CONTROL_CHAR_LIMIT }
        return when {
            forbidden -> null
            authority.startsWith('[') -> parseIpv6Authority(authority, defaultPort)
            else -> parseHostPortAuthority(authority, defaultPort)
        }
    }

    fun parseHttpUri(url: String): ParsedUriParts? {
        val hasBadChars = url.isEmpty() || url.any { it.code <= CONTROL_CHAR_LIMIT || it.code == DEL_CHAR_CODE }
        val schemeEnd = if (hasBadChars) -1 else url.indexOf(SCHEME_SEPARATOR)
        if (schemeEnd <= 0) return null
        val scheme = url.substring(0, schemeEnd).lowercase()
        val defaultPort =
            when (scheme) {
                "http" -> HTTP_DEFAULT_PORT
                "https" -> HTTPS_DEFAULT_PORT
                else -> null
            }
        val afterScheme = url.substring(schemeEnd + SCHEME_SEPARATOR.length)
        val suffixStart = afterScheme.indexOfAny(SUFFIX_DELIMITERS)
        val authority = if (suffixStart < 0) afterScheme else afterScheme.substring(0, suffixStart)
        val suffix = if (suffixStart < 0) "" else afterScheme.substring(suffixStart)
        return defaultPort
            ?.let { parseAuthority(authority, it) }
            ?.let { (host, port, isIpv6) ->
                ParsedUriParts(scheme = scheme, host = host, port = port, isIpv6 = isIpv6, suffix = suffix)
            }
    }

    fun addDefaultHttpsScheme(trimmed: String): String {
        if (trimmed.contains(SCHEME_SEPARATOR)) return trimmed
        val authorityEnd = trimmed.indexOfAny(SUFFIX_DELIMITERS).let { if (it < 0) trimmed.length else it }
        val authorityCandidate = trimmed.substring(0, authorityEnd)
        if (!authorityCandidate.startsWith('[')) {
            val colon = authorityCandidate.indexOf(':')
            if (colon != -1) {
                val afterColon = authorityCandidate.substring(colon + 1)
                require(afterColon.isNotEmpty() && afterColon.all { it in '0'..'9' }) {
                    "Unsupported or malformed URI scheme: $trimmed"
                }
            }
        }
        return "https$SCHEME_SEPARATOR$trimmed"
    }

    fun sanitizeGridInfoUrl(raw: String?): String? =
        raw
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?.let(::parseHttpUri)
            ?.let { "${it.origin()}${it.suffix}" }
}

/**
 * Normalizes a user-supplied OpenSim or Second Life login URI using pure multiplatform Kotlin.
 *
 * - Defaults scheme-less host/port inputs (e.g. `grid.kitely.com:8002`) to `https://`.
 * - Rejects non-HTTP(S) schemes, control characters, whitespace, userinfo, and invalid ports.
 * - Enforces `https://` by default unless [allowCleartextHttp] is explicitly `true`.
 * - Ensures a trailing `/` path when no path is present.
 */
fun normalizeLoginUri(
    rawUri: String,
    allowCleartextHttp: Boolean = false,
): String {
    val trimmed = rawUri.trim()
    require(trimmed.isNotEmpty()) { "Login URI must not be blank" }
    val withScheme = GridUriParser.addDefaultHttpsScheme(trimmed)
    val parsed =
        GridUriParser.parseHttpUri(withScheme)
            ?: throw IllegalArgumentException("Invalid login URI: $rawUri")
    require(parsed.scheme == "https" || allowCleartextHttp) {
        "Refusing non-HTTPS login URI: $rawUri (set allowCleartextHttp = true to allow cleartext HTTP)"
    }
    val normalizedSuffix =
        when {
            parsed.suffix.isEmpty() -> "/"
            parsed.suffix.startsWith("/") -> parsed.suffix
            else -> "/${parsed.suffix}"
        }
    return "${parsed.origin()}$normalizedSuffix"
}

/**
 * Derives the OpenSimulator `GET /get_grid_info` URL for [loginUri].
 */
fun gridInfoUrlFor(
    loginUri: String,
    allowCleartextHttp: Boolean = false,
): String {
    val normalized = normalizeLoginUri(loginUri, allowCleartextHttp)
    val parsed =
        GridUriParser.parseHttpUri(normalized)
            ?: throw IllegalArgumentException("Invalid login URI: $loginUri")
    return "${parsed.origin()}/get_grid_info"
}

/**
 * Produces a deterministic custom grid key for [loginUri].
 */
fun customGridKey(
    loginUri: String,
    allowCleartextHttp: Boolean = true,
): String {
    val normalized = normalizeLoginUri(loginUri, allowCleartextHttp)
    val parsed =
        GridUriParser.parseHttpUri(normalized)
            ?: throw IllegalArgumentException("Invalid login URI: $loginUri")
    val hostSlug =
        parsed.host
            .lowercase()
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .take(MAX_KEY_HOST_SLUG_LENGTH)
            .ifEmpty { "grid" }
    val hash = Digests.md5Hex(normalized).take(KEY_HASH_PREFIX_LENGTH)
    return "custom-$hostSlug-$hash"
}

/**
 * Derives a readable fallback grid label (`host` or `host:port`) from a normalized or raw URI.
 */
fun fallbackGridLabel(
    loginUri: String,
    allowCleartextHttp: Boolean = true,
): String {
    val normalized = normalizeLoginUri(loginUri, allowCleartextHttp)
    val parsed =
        GridUriParser.parseHttpUri(normalized)
            ?: throw IllegalArgumentException("Invalid login URI: $loginUri")
    return parsed.formattedAuthority()
}

/**
 * Parses an OpenSimulator `<gridinfo>` XML document using the XXE-hardened [XmlLite] parser.
 *
 * Returns `null` when [xml] is blank, malformed, contains a `<!DOCTYPE` declaration,
 * or does not have a `<gridinfo>` root element.
 */
fun parseGridInfoXml(xml: String): GridInfo? {
    val root =
        xml
            .trim()
            .takeIf { it.isNotEmpty() }
            ?.let { runCatching { XmlLite.parse(it) }.getOrNull() }
            ?.takeIf { it.tag.equals("gridinfo", ignoreCase = true) }
            ?: return null

    val fields = LinkedHashMap<String, String>()
    for (child in root.children) {
        val value = child.text.trim()
        if (value.isNotEmpty()) {
            fields[child.tag.lowercase()] = value
        }
    }

    return GridInfo(
        gridNick = fields["gridnick"],
        gridName = fields["gridname"],
        loginUrl = GridUriParser.sanitizeGridInfoUrl(fields["login"]),
        welcomeUrl = GridUriParser.sanitizeGridInfoUrl(fields["welcome"]),
        destinationsUrl = GridUriParser.sanitizeGridInfoUrl(fields["destinations"]),
        registerUrl = GridUriParser.sanitizeGridInfoUrl(fields["register"]),
        passwordUrl = GridUriParser.sanitizeGridInfoUrl(fields["password"]),
        helpUrl = GridUriParser.sanitizeGridInfoUrl(fields["help"]),
        economyUrl = GridUriParser.sanitizeGridInfoUrl(fields["economy"]),
    )
}

/**
 * Fetches and parses `/get_grid_info` metadata from [infoUrl] using [http].
 *
 * Enforces HTTPS-by-default (unless [allowCleartextHttp] is `true`), a 1 MiB response
 * cap ([MAX_GRID_INFO_BYTES]), and sends no credentials or session tokens.
 * Returns `null` on transport error, non-2xx status, oversized body, or invalid XML.
 */
suspend fun fetchGridInfo(
    http: Http,
    infoUrl: String,
    allowCleartextHttp: Boolean = false,
    timeoutMs: Int = DEFAULT_GRID_INFO_TIMEOUT_MS,
): GridInfo? {
    val normalizedInfoUrl = normalizeLoginUri(infoUrl, allowCleartextHttp)
    val response =
        runCatching {
            http.get(
                url = normalizedInfoUrl,
                headers = mapOf("Accept" to "application/xml, text/xml"),
                timeoutMs = timeoutMs,
                maxResponseBytes = MAX_GRID_INFO_BYTES,
            )
        }.getOrNull()
    return response
        ?.takeIf { it.ok && it.body.size <= MAX_GRID_INFO_BYTES }
        ?.let { parseGridInfoXml(it.text) }
}

/**
 * Resolves a custom OpenSim [Grid] from a single [rawLoginUri].
 *
 * Probes `/get_grid_info` over [http] with a 1 MiB cap and validates any `<login>` URI
 * override using [LoginClient.validateRedirectUrl] and the [allowCleartextHttp] policy.
 * If `/get_grid_info` is unavailable or invalid, falls back cleanly to [customLabel]
 * or a host-derived label without failing grid creation.
 */
suspend fun resolveCustomGrid(
    http: Http,
    rawLoginUri: String,
    customLabel: String? = null,
    allowCleartextHttp: Boolean = false,
    timeoutMs: Int = DEFAULT_GRID_INFO_TIMEOUT_MS,
): Grid {
    val normalizedLoginUri = normalizeLoginUri(rawLoginUri, allowCleartextHttp)
    val infoUrl = gridInfoUrlFor(normalizedLoginUri, allowCleartextHttp)
    val rawInfo = fetchGridInfo(http, infoUrl, allowCleartextHttp, timeoutMs)

    var effectiveLoginUrl = normalizedLoginUri
    var effectiveInfo = rawInfo
    val candidateLogin = rawInfo?.loginUrl
    if (candidateLogin != null) {
        val validatedOverride =
            runCatching {
                val normalizedCandidate = normalizeLoginUri(candidateLogin, allowCleartextHttp)
                LoginClient.validateRedirectUrl(normalizedLoginUri, normalizedCandidate)
                normalizedCandidate
            }.getOrNull()
        if (validatedOverride != null) {
            effectiveLoginUrl = validatedOverride
            effectiveInfo = rawInfo.copy(loginUrl = validatedOverride)
        } else {
            effectiveInfo = rawInfo.copy(loginUrl = null)
        }
    }

    val resolvedLabel =
        customLabel?.trim()?.takeIf { it.isNotEmpty() }
            ?: effectiveInfo?.gridName?.trim()?.takeIf { it.isNotEmpty() }
            ?: effectiveInfo?.gridNick?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackGridLabel(effectiveLoginUrl, allowCleartextHttp)

    return Grid(
        key = customGridKey(effectiveLoginUrl, allowCleartextHttp),
        label = resolvedLabel,
        loginUrl = effectiveLoginUrl,
        gridInfo = effectiveInfo,
    )
}
