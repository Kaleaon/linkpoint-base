package app.linkpoint.core.money

import app.linkpoint.core.login.LoginClient

/**
 * Grid-scoped LindeX Buy L$ and web transaction history URL helpers so clients
 * never hardcode billing URLs or leak Second Life URLs onto third-party/OpenSim grids.
 */
object LindeXUrls {
    /** Official Second Life LindeX Buy L$ portal (matches Firestorm `llbuycurrencyhtml.cpp`). */
    const val SECOND_LIFE_BUY_CURRENCY_URL = "https://secondlife.com/my/lindex/buy.php"

    /** Official Second Life web account transaction history page. */
    const val SECOND_LIFE_TRANSACTION_HISTORY_URL = "https://accounts.secondlife.com/transaction_history"

    private val SECOND_LIFE_GRID_KEYS = setOf("agni", "aditi", "secondlife", "second life")

    /**
     * Resolve the active grid's Buy L$ portal URL.
     *
     * - When [configuredUrl] is provided, only a valid HTTPS URL (with non-empty host and no userinfo) is accepted.
     * - Otherwise, Second Life grids (identified by login URL host `lindenlab.com`/`secondlife.com` or
     *   grid key `agni`/`aditi`) resolve to [SECOND_LIFE_BUY_CURRENCY_URL].
     * - Custom/OpenSim grids return `null` unless [configuredUrl] provides a valid HTTPS URL.
     */
    fun buyCurrencyUrl(
        gridLoginUrl: String? = null,
        gridKey: String? = null,
        configuredUrl: String? = null,
    ): String? {
        if (configuredUrl != null) {
            return sanitizeHttpsUrl(configuredUrl)
        }
        return if (isSecondLifeGrid(gridLoginUrl, gridKey)) {
            SECOND_LIFE_BUY_CURRENCY_URL
        } else {
            null
        }
    }

    /**
     * Resolve the active grid's web transaction history URL.
     *
     * - When [configuredUrl] is provided, only a valid HTTPS URL is accepted.
     * - Otherwise, Second Life grids resolve to [SECOND_LIFE_TRANSACTION_HISTORY_URL].
     * - Custom/OpenSim grids return `null` unless [configuredUrl] provides a valid HTTPS URL.
     */
    fun transactionHistoryUrl(
        gridLoginUrl: String? = null,
        gridKey: String? = null,
        configuredUrl: String? = null,
    ): String? {
        if (configuredUrl != null) {
            return sanitizeHttpsUrl(configuredUrl)
        }
        return if (isSecondLifeGrid(gridLoginUrl, gridKey)) {
            SECOND_LIFE_TRANSACTION_HISTORY_URL
        } else {
            null
        }
    }

    /**
     * Validate an external commerce/account URL: HTTPS scheme only, non-empty host,
     * no whitespace, and no embedded credentials (`user:pass@`).
     */
    fun sanitizeHttpsUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        val isValid =
            trimmed.isNotEmpty() &&
                trimmed.none { it.isWhitespace() } &&
                trimmed.startsWith("https://", ignoreCase = true) &&
                hasValidHttpsHost(trimmed.substring(HTTPS_PREFIX_LENGTH))
        return if (isValid) trimmed else null
    }

    private fun hasValidHttpsHost(afterScheme: String): Boolean {
        val authorityEnd =
            afterScheme
                .indexOfAny(charArrayOf('/', '?', '#'))
                .let { if (it < 0) afterScheme.length else it }
        val authority = afterScheme.substring(0, authorityEnd)
        val host =
            when {
                authority.isEmpty() || '@' in authority -> ""
                authority.startsWith("[") -> {
                    val close = authority.indexOf(']')
                    if (close > 1) authority.substring(1, close) else ""
                }
                else -> authority.substringBefore(':')
            }
        return host.isNotEmpty()
    }

    private fun isSecondLifeGrid(
        gridLoginUrl: String?,
        gridKey: String?,
    ): Boolean {
        val loginUrl = gridLoginUrl?.trim().orEmpty()
        if (loginUrl.isNotEmpty() && LoginClient.isSecondLifeLoginServer(loginUrl)) {
            return true
        }
        val normalizedKey = gridKey?.trim()?.lowercase().orEmpty()
        return normalizedKey in SECOND_LIFE_GRID_KEYS
    }

    private const val HTTPS_PREFIX_LENGTH = 8
}
