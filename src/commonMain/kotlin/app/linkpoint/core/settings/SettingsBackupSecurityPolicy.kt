package app.linkpoint.core.settings

/**
 * Shared fail-closed security policy for Linkpoint Settings Backup v2.
 *
 * Rejects Keychain/Keystore secrets, device identifiers, MFA hashes, local grid access codes,
 * third-party OAuth/proxy credentials, security-critical trust toggles (RLVa, Lovense, biometric
 * payment/unlock, MCP/AppFunctions, bug auto-upload endpoints, TPV ToS acceptance flags), and
 * unsafe file path components before any local storage write occurs.
 */
object SettingsBackupSecurityPolicy {
    /** Default fail-closed maximum import payload size (10 MiB). */
    const val DEFAULT_MAX_PAYLOAD_BYTES: Long = 10L * 1024L * 1024L

    /** Exact preference keys that must NEVER be exported, imported, or reset via backups. */
    val FORBIDDEN_EXACT_KEYS: Set<String> =
        setOf(
            // Keystore / Keychain secrets & tokens
            "local_grid_access_code",
            "mcp_bearer_token",
            "mcp_relay_token",
            "external_routine_trigger_token",
            "proxy_socks5_password",
            "flickr_access_token",
            "flickr_access_token_secret",
            "flickr_pending_request_token",
            "flickr_pending_request_token_secret",
            "flickr_pending_request_token_ts",
            "flickr_consumer_key",
            "flickr_consumer_secret",
            "flickr_username",
            "flickr_user_nsid",
            // Device identifiers & compliance
            "device",
            "linkpoint.saved-password",
            "linkpoint.device-id",
            "linkpoint.mfa-hash",
            "linkpoint.local-region-invite-code",
            // Security-critical trust, authentication, remote-control, and diagnostic upload toggles
            "rlva_enabled",
            "rlva_owner_verification_mode",
            "rlva_trusted_owners",
            "lovense_enabled",
            "lovense_host",
            "lovense_http_port",
            "lovense_https_port",
            "lovense_use_https",
            "lovense_intensity_cap",
            "lovense_trusted_owners",
            "biometric_payment_confirm",
            "biometric_payment_threshold",
            "biometric_saved_account_unlock",
            "mcp_enabled",
            "mcp_app_functions_enabled",
            "external_routine_intent_enabled",
            "voice_shortcuts_sync_enabled",
            "voice_shortcuts_confirm_routines",
            "mcp_lan_enabled",
            "mcp_access_scope",
            "mcp_public_endpoint_url",
            "mcp_relay_url",
            "mcp_port",
            "mcp_tool_permissions",
            "mcp_approval_timeout_ms",
            "bug_auto_upload",
            "bug_upload_endpoint",
            // Ephemeral crash / update / permission bookkeeping
            "bug_unacknowledged_crash_id",
            "bug_last_exit_ts",
            "update_last_check_ms",
            "update_skipped_tag",
            "update_deferred_install",
            "notification_permission_requested",
            "microphone_permission_requested",
            "camera_permission_requested",
            "last_mute_crc",
        )

    /** Key prefixes that must NEVER be exported, imported, or reset via backups. */
    val FORBIDDEN_KEY_PREFIXES: Set<String> =
        setOf(
            // Android Keystore / account secrets
            "pwd:",
            "mfa:",
            // Apple Keychain service prefixes
            "linkpoint.saved-password",
            "linkpoint.device-id",
            "linkpoint.mfa-hash",
            "linkpoint.local-region-invite-code",
            // Compliance & security-critical trust policies
            "tos_accepted_",
            "rlva_trusted_owners_",
            "rlva_trust_policy_",
            "lovense_trusted_owners_",
            "linden_spend_guardrails_",
            // Ephemeral server caches
            "mute_raw_",
            "mute_crc_",
            "notifications_",
            "cached_favorites_",
        )

    /** Account preference domains that are forbidden from carrying secrets. */
    val FORBIDDEN_ACCOUNT_PREF_DOMAINS: Set<String> =
        setOf(
            "saved-password",
            "device-id",
            "mfa-hash",
            "local-region-invite-code",
            "mcp_bearer_token",
            "mcp_relay_token",
        )

    /**
     * Returns `true` if [key] matches any forbidden exact key or prefix (case-insensitive).
     */
    fun isForbiddenKey(key: String): Boolean {
        val normalized = key.trim().lowercase()
        if (normalized.isEmpty()) return true
        if (normalized in FORBIDDEN_EXACT_KEYS) return true
        return FORBIDDEN_KEY_PREFIXES.any { prefix -> normalized.startsWith(prefix) }
    }

    /**
     * Returns `true` if an account preference [domain] is forbidden by security policy.
     */
    fun isForbiddenAccountPrefDomain(domain: String): Boolean {
        val normalized = domain.trim().lowercase()
        if (normalized.isEmpty()) return true
        if (normalized in FORBIDDEN_ACCOUNT_PREF_DOMAINS) return true
        return isForbiddenKey(normalized) || isForbiddenKey("linkpoint.$normalized")
    }

    /**
     * Returns `true` when [component] is a single safe filename or directory segment:
     * non-empty, not `.` or `..`, not dots-only, and containing no path separators or NUL bytes.
     */
    fun isSafePathComponent(component: String): Boolean {
        if (component.isEmpty()) return false
        if (component == "." || component == "..") return false
        if ('/' in component || '\\' in component || '\u0000' in component) return false
        if (component.all { it == '.' }) return false
        return true
    }
}
