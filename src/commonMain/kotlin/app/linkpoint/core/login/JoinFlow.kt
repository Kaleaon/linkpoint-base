package app.linkpoint.core.login

/**
 * In-viewer account creation (U-64) — the CORE half of the official viewer's
 * 26.5 join flow.
 *
 * The mechanism is pinned from the official viewer's own source (main branch,
 * read 2026-12-01): `LLPanelLogin::onClickSignUp` (`sign_btn`) opens
 * `LLFloaterJoin`, a modal floater whose `LLMediaCtrl` (`join_browser`)
 * loads the `JoinURL` setting; the join page talks back through a
 * `secondlife:///app/floaterjoin/{ACTION}` SLapp bridge
 * (`LLFloaterJoinHandler`, `UNTRUSTED_THROTTLE`, `isSensitive()` — the join
 * password must never reach the log).
 *
 * This file is the part every shell shares: the URL constants, the
 * scheme/action parser, the system-grid gate, and the credential-prefill
 * contract. The web frame itself is shell-only (iOS/macOS `WKWebView`,
 * Android `WebView`, Windows WebView2, Linux Qt WebEngine) — there is no
 * web-view seam in the base, and none is invented here.
 *
 * There is ONE endpoint, the JoinURL web page. No signup API client exists
 * in the viewer, and the legacy Registration API (`check_name` /
 * `create_user` / `get_last_names`, SL wiki, last edited ~2008) is NOT the
 * viewer path and is not built against here.
 */
object JoinFlow {

    /** The sign-up page (`JoinURL`, `app_settings/settings.xml`). */
    const val JOIN_URL = "https://join.secondlife.com/"

    /** (`TermsOfServiceURL`, `app_settings/settings.xml`). */
    const val TERMS_OF_SERVICE_URL = "https://lindenlab.com/tos"

    /** (`TermsAndConditionsURL`, `app_settings/settings.xml`). */
    const val TERMS_AND_CONDITIONS_URL = "https://lindenlab.com/legal/second-life-terms-and-conditions"

    /** (`PrivacyPolicyURL`, `app_settings/settings.xml`). */
    const val PRIVACY_POLICY_URL = "https://lindenlab.com/privacy"

    /**
     * The forgot-password page (`forgot_password_url`,
     * `skins/default/xui/en/panel_login.xml`). The value is `http` as
     * shipped — the official viewer opens it in the EXTERNAL browser
     * (`LLWeb::loadURLExternal`), never in a floater. Core carries the
     * value verbatim and does not upgrade it; a shell that prefers https
     * owns that decision.
     */
    const val FORGOT_PASSWORD_URL = "http://secondlife.com/account/request.php"

    /** The join floater's reference size (`floater_join.xml`, 1024x768). */
    const val JOIN_FLOATER_WIDTH = 1024

    /** The join floater's reference size (`floater_join.xml`, 1024x768). */
    const val JOIN_FLOATER_HEIGHT = 768

    /**
     * Screen darkening behind the modal join floater
     * (`JoinFloaterOverlayOpacity`, `app_settings/settings.xml`). The
     * floater is modal: it blocks the login screen until closed.
     */
    const val JOIN_FLOATER_OVERLAY_OPACITY = 0.8f

    /**
     * Whether the login screen offers "Create account" for this grid.
     * Copies the official viewer: `LLPanelLogin` sets the login panel's
     * `links` layout panel (create-account button + forgot-password text)
     * visible only when `LLGridManager::isSystemGrid()`.
     *
     * The base has no grid-manager system-grid list, so the predicate is
     * the existing core equivalent — the login URL is Linden-hosted
     * ([LoginClient.isSecondLifeLoginServer]): Agni and Aditi pass;
     * OSgrid, Kitely, Mock, and every custom grid fail. The day a
     * grid-manager list lands, this predicate should be re-pointed at it;
     * until then a custom grid pointed at a `lindenlab.com` login URL
     * passes, exactly as the host check's existing semantics say.
     * On a non-system grid account creation is out-of-viewer (grid admin).
     */
    fun isAccountCreationAvailable(grid: Grid): Boolean =
        LoginClient.isSecondLifeLoginServer(grid.loginUrl)

    /**
     * Whether the forgot-password link is offered — the same gate, copied
     * from the official viewer (`forgot_password_text` visibility rides
     * the same `isSystemGrid()` check). Linden-hosted recovery only makes
     * sense on Linden grids.
     */
    fun isForgotPasswordAvailable(grid: Grid): Boolean = isAccountCreationAvailable(grid)

    /**
     * One action the join page can ask the viewer for, parsed from a
     * `secondlife:///app/floaterjoin/{ACTION}` URL.
     *
     * [actionName] is the only part of an action that is ever safe to log:
     * a [Join] carries the new account's plaintext password, and its
     * [Join.toString] (and [CredentialPrefill.toString]) redact it. The
     * official handler is marked sensitive for exactly this reason
     * (`isSensitive()` — "params/query_map can contain the join password,
     * keep it out of the log").
     */
    sealed interface JoinAction {
        /** The action word as it appears in the URL. Safe to log. */
        val actionName: String

        /** Hide the join floater. */
        data object Close : JoinAction {
            override val actionName: String = "close"
        }

        /** Open the Terms of Service in a separate `web_modal` floater. */
        data object TermsOfService : JoinAction {
            override val actionName: String = "tos"
        }

        /** Open the Terms and Conditions in a separate `web_modal` floater. */
        data object TermsAndConditions : JoinAction {
            override val actionName: String = "tc"
        }

        /** Open the Privacy Policy in a separate `web_modal` floater. */
        data object Privacy : JoinAction {
            override val actionName: String = "privacy"
        }

        /**
         * The join page hands the new credentials back:
         * `join/<username>/<password>`. Both segments are percent-decoded
         * (`LLURI::unescape` in the official handler); further segments
         * are ignored, exactly as the official handler reads only
         * `params[1]` and `params[2]`.
         *
         * The password is held only so the shell can pass it straight
         * into the login form's password field — it is never stored,
         * never logged, and never leaves this value except into the
         * form. [toString] redacts it.
         */
        data class Join(val username: String, val password: String) : JoinAction {
            override val actionName: String = "join"

            /** The prefill the shell applies to the login form. */
            fun prefill(): CredentialPrefill = CredentialPrefill(username, password)

            override fun toString(): String = "Join(username=$username, password=•••)"
        }
    }

    /**
     * Parse a `secondlife:///app/floaterjoin/{ACTION}` URL into the action
     * it asks for, or null when the URL is not a join-floater action.
     *
     * Parity with `LLFloaterJoinHandler::handle`: the scheme is
     * `secondlife` with an empty host (three slashes); the path is
     * `app/floaterjoin/<action>/...`; action words match exactly
     * (lowercase); `join` needs at least a username and a password
     * segment. A query or fragment suffix is stripped before matching,
     * as the official handler receives path params and the query map
     * separately. Unknown actions return null (the official handler
     * returns true and does nothing; core reports "no action" so the
     * shell ignores it the same way).
     *
     * Deliberate tightening (D64.3): a blank username or an empty
     * password is refused. The official handler passes empties through
     * to `setCredentialFields`, where the login button stays disabled —
     * core refuses to mint a prefill that can never log in.
     */
    fun parse(url: String): JoinAction? {
        // Scheme `secondlife://` (case-insensitive, as URI schemes are)
        // plus the empty-host slash: the SLapp form is three slashes.
        if (url.length < 14) return null
        if (!url.regionMatches(0, "secondlife://", 0, 13, ignoreCase = true)) return null
        if (url[13] != '/') return null
        val path = url.substring(14).substringBefore('?').substringBefore('#')
        val segments = path.split('/').filter { it.isNotEmpty() }
        if (segments.size < 3) return null
        if (segments[0] != "app" || segments[1] != "floaterjoin") return null
        return when (val action = segments[2]) {
            "close" -> JoinAction.Close
            "tos" -> JoinAction.TermsOfService
            "tc" -> JoinAction.TermsAndConditions
            "privacy" -> JoinAction.Privacy
            "join" -> {
                if (segments.size < 5) return null
                val username = unescape(segments[3]) ?: return null
                val password = unescape(segments[4]) ?: return null
                if (username.isBlank() || password.isEmpty()) return null
                JoinAction.Join(username, password)
            }
            else -> null
        }
    }

    /**
     * Percent-decode one path segment (`LLURI::unescape`). A `+` stays a
     * `+` — this is a path segment, not a query value. Malformed
     * `%` escapes fail the whole parse (null) rather than guessing.
     */
    private fun unescape(segment: String): String? {
        if ('%' !in segment) return segment
        val out = StringBuilder(segment.length)
        var i = 0
        while (i < segment.length) {
            val c = segment[i]
            if (c != '%') {
                out.append(c)
                i++
                continue
            }
            if (i + 2 >= segment.length) return null
            val hi = segment[i + 1].digitToIntOrNull(16) ?: return null
            val lo = segment[i + 2].digitToIntOrNull(16) ?: return null
            out.append((hi * 16 + lo).toChar())
            i += 3
        }
        return out.toString()
    }
}

/**
 * What `LLPanelLogin::setCredentialFields` does to the login form, as a
 * value the shell applies: fill the username + password fields, set
 * remember-name + remember-password, enable login. The user then logs in
 * normally — the normal login hashing applies
 * ([LoginClient.hashPassword]), and the viewer never stores the handoff
 * password beyond the form field.
 *
 * [toString] redacts the password: a prefill must never be logged.
 */
data class CredentialPrefill(
    val username: String,
    val password: String,
    /** `setCredentialFields` sets remember-name true. */
    val rememberName: Boolean = true,
    /** `setCredentialFields` sets remember-password true (and enables it). */
    val rememberPassword: Boolean = true,
) {
    override fun toString(): String =
        "CredentialPrefill(username=$username, password=•••, rememberName=$rememberName, rememberPassword=$rememberPassword)"
}
