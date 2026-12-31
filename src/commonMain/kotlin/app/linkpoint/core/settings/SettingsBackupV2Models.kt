package app.linkpoint.core.settings

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive

/**
 * Canonical cross-platform preference categories carried in Linkpoint Settings Backup v2.
 *
 * Wire keys match Android's `SettingsCategory` buckets so Android, Apple, and web/design
 * clients share a single portable taxonomy.
 */
enum class SettingsBackupCategory(
    val wireKey: String,
) {
    APPEARANCE_UI("appearance_ui"),
    GRAPHICS_PHOTOTOOLS("graphics_phototools"),
    CONTROLS_AUDIO("controls_audio"),
    GRIDS_NAVIGATION("grids_navigation"),
    SOCIAL_AO("social_ao"),
    ADVANCED_STORAGE("advanced_storage"),
    ;

    companion object {
        private val byWireKeyMap: Map<String, SettingsBackupCategory> =
            entries.associateBy { it.wireKey }

        fun fromWireKey(wireKey: String?): SettingsBackupCategory? = wireKey?.let { byWireKeyMap[it] }
    }
}

/** Supported primitive value types for portable preference entries in Settings Backup v2. */
enum class SettingsBackupValueType(
    val wireName: String,
) {
    STRING("string"),
    BOOLEAN("boolean"),
    INT("int"),
    LONG("long"),
    FLOAT("float"),
    ;

    companion object {
        private val byWireNameMap: Map<String, SettingsBackupValueType> =
            entries.associateBy { it.wireName }

        fun fromWireName(wireName: String?): SettingsBackupValueType? = wireName?.let { byWireNameMap[it] }
    }
}

/** Typed preference entry serialized as `{"type": "...", "value": ...}`. */
@Serializable
data class SettingsBackupTypedValue(
    val type: String,
    val value: JsonPrimitive,
) {
    companion object {
        fun string(value: String): SettingsBackupTypedValue =
            SettingsBackupTypedValue(SettingsBackupValueType.STRING.wireName, JsonPrimitive(value))

        fun boolean(value: Boolean): SettingsBackupTypedValue =
            SettingsBackupTypedValue(SettingsBackupValueType.BOOLEAN.wireName, JsonPrimitive(value))

        fun int(value: Int): SettingsBackupTypedValue =
            SettingsBackupTypedValue(SettingsBackupValueType.INT.wireName, JsonPrimitive(value))

        fun long(value: Long): SettingsBackupTypedValue =
            SettingsBackupTypedValue(SettingsBackupValueType.LONG.wireName, JsonPrimitive(value))

        fun float(value: Float): SettingsBackupTypedValue {
            require(value.isFinite()) { "Float preference value must be finite" }
            return SettingsBackupTypedValue(
                SettingsBackupValueType.FLOAT.wireName,
                JsonPrimitive(value.toDouble()),
            )
        }
    }
}

/** Portable custom grid definition (never contains passwords or credentials). */
@Serializable
data class SettingsBackupCustomGrid(
    val key: String,
    val label: String,
    val loginUrl: String,
    val allowInsecureHttp: Boolean = false,
    val allowInsecureTls: Boolean = false,
    val buyCurrencyUrl: String? = null,
    val marketplaceUrl: String? = null,
    val gridNick: String? = null,
    val welcomeUrl: String? = null,
    val registerUrl: String? = null,
    val passwordUrl: String? = null,
    val helpUrl: String? = null,
    val economyUrl: String? = null,
)

/** Portable saved login profile (avatar name + grid + start location; never a password). */
@Serializable
data class SettingsBackupLoginProfile(
    val name: String,
    val gridKey: String,
    val customUrl: String = "",
    val customGridLabel: String = "",
    val start: String = "last",
    val lastLoginMs: Long = 0L,
)

/** Per-account domain preference entry carried across installs. */
@Serializable
data class SettingsBackupAccountPreference(
    val domain: String,
    val gridKey: String,
    val accountName: String,
    val storageKind: String = "jsonData",
    val payload: String,
)

/** Per-account preset or settings file entry (validated against path traversal). */
@Serializable
data class SettingsBackupAccountFile(
    val category: String,
    val accountDirectory: String,
    val fileName: String,
    val content: String,
)

/**
 * Canonical Linkpoint Settings Backup v2 JSON envelope shared across Android, iOS, macOS,
 * desktop, and web/design clients.
 */
@Serializable
data class SettingsBackupV2Envelope(
    val formatIdentifier: String = FORMAT_IDENTIFIER,
    val schemaVersion: Int = SCHEMA_VERSION,
    val exportedAtUtc: String = "",
    val sourcePlatform: String = "",
    val appVersion: String = "",
    val portablePreferences: Map<String, Map<String, SettingsBackupTypedValue>> = emptyMap(),
    val customGrids: List<SettingsBackupCustomGrid> = emptyList(),
    val loginProfiles: List<SettingsBackupLoginProfile> = emptyList(),
    val accountPreferences: List<SettingsBackupAccountPreference> = emptyList(),
    val accountFiles: List<SettingsBackupAccountFile> = emptyList(),
    val platformExtensions: Map<String, Map<String, SettingsBackupTypedValue>> = emptyMap(),
) {
    companion object {
        const val FORMAT_IDENTIFIER: String = "app.linkpoint.settings-backup"
        const val SCHEMA_VERSION: Int = 2
    }
}

/** Fail-closed validation error codes returned by [SettingsBackupV2Codec.decode]. */
enum class SettingsBackupV2Error {
    EMPTY_PAYLOAD,
    PAYLOAD_TOO_LARGE,
    MALFORMED_JSON,
    INVALID_FORMAT_IDENTIFIER,
    UNSUPPORTED_SCHEMA_VERSION,
    UNKNOWN_CATEGORY,
    FORBIDDEN_KEY,
    TYPE_MISMATCH,
    UNSAFE_PATH_COMPONENT,
}

/** Result of fail-closed decoding and validating a Settings Backup v2 JSON payload. */
sealed class SettingsBackupV2ParseResult {
    data class Success(
        val envelope: SettingsBackupV2Envelope,
    ) : SettingsBackupV2ParseResult()

    data class Failure(
        val error: SettingsBackupV2Error,
        val detail: String,
    ) : SettingsBackupV2ParseResult()
}
