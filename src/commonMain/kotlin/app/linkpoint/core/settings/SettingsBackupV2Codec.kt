package app.linkpoint.core.settings

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Shared cross-platform JSON codec for Linkpoint Settings Backup v2.
 *
 * Enforces fail-closed validation on both encode and decode:
 * - Rejects empty or oversized payloads
 * - Rejects malformed JSON
 * - Enforces `formatIdentifier == "app.linkpoint.settings-backup"` and `schemaVersion == 2`
 * - Rejects unknown portable categories
 * - Rejects forbidden secret keys, device identifiers, and security-critical trust controls
 *   across `portablePreferences`, `platformExtensions`, and `accountPreferences`
 * - Rejects path traversal components in `accountFiles`
 * - Enforces strict primitive type matching on all typed preference entries
 */
object SettingsBackupV2Codec {
    private const val FIELD_FORMAT_IDENTIFIER = "formatIdentifier"
    private const val FIELD_SCHEMA_VERSION = "schemaVersion"
    private const val FIELD_EXPORTED_AT_UTC = "exportedAtUtc"
    private const val FIELD_SOURCE_PLATFORM = "sourcePlatform"
    private const val FIELD_APP_VERSION = "appVersion"
    private const val FIELD_PORTABLE_PREFERENCES = "portablePreferences"
    private const val FIELD_CUSTOM_GRIDS = "customGrids"
    private const val FIELD_LOGIN_PROFILES = "loginProfiles"
    private const val FIELD_ACCOUNT_PREFERENCES = "accountPreferences"
    private const val FIELD_ACCOUNT_FILES = "accountFiles"
    private const val FIELD_PLATFORM_EXTENSIONS = "platformExtensions"
    private const val FIELD_TYPE = "type"
    private const val FIELD_VALUE = "value"

    @OptIn(ExperimentalSerializationApi::class)
    private val codecJson =
        Json {
            prettyPrint = true
            prettyPrintIndent = "  "
            encodeDefaults = true
            ignoreUnknownKeys = false
        }

    /**
     * Validates and encodes [envelope] into deterministic pretty-printed v2 JSON.
     * Throws [IllegalArgumentException] if any security, schema, or type invariant is violated.
     */
    fun encode(envelope: SettingsBackupV2Envelope): String {
        require(envelope.formatIdentifier == SettingsBackupV2Envelope.FORMAT_IDENTIFIER) {
            "Invalid formatIdentifier '${envelope.formatIdentifier}'"
        }
        require(envelope.schemaVersion == SettingsBackupV2Envelope.SCHEMA_VERSION) {
            "Unsupported schemaVersion ${envelope.schemaVersion}; expected ${SettingsBackupV2Envelope.SCHEMA_VERSION}"
        }

        val normalizedPortable = LinkedHashMap<String, Map<String, SettingsBackupTypedValue>>()
        for (category in SettingsBackupCategory.entries) {
            val entries = envelope.portablePreferences[category.wireKey] ?: continue
            val sortedEntries = LinkedHashMap<String, SettingsBackupTypedValue>(entries.size)
            for (key in entries.keys.sorted()) {
                require(!SettingsBackupSecurityPolicy.isForbiddenKey(key)) {
                    "Key '$key' is forbidden from settings backup export"
                }
                val entry = entries.getValue(key)
                validateTypedValue(key, entry)?.let { err ->
                    throw IllegalArgumentException(err)
                }
                sortedEntries[key] = entry
            }
            normalizedPortable[category.wireKey] = sortedEntries
        }
        for (catKey in envelope.portablePreferences.keys) {
            require(SettingsBackupCategory.fromWireKey(catKey) != null) {
                "Unknown portable category '$catKey'"
            }
        }

        val normalizedExtensions = LinkedHashMap<String, Map<String, SettingsBackupTypedValue>>()
        for (platformKey in envelope.platformExtensions.keys.sorted()) {
            val extEntries = envelope.platformExtensions.getValue(platformKey)
            val sortedExt = LinkedHashMap<String, SettingsBackupTypedValue>(extEntries.size)
            for (key in extEntries.keys.sorted()) {
                require(!SettingsBackupSecurityPolicy.isForbiddenKey(key)) {
                    "Extension key '$key' is forbidden from settings backup export"
                }
                val entry = extEntries.getValue(key)
                validateTypedValue(key, entry)?.let { err ->
                    throw IllegalArgumentException(err)
                }
                sortedExt[key] = entry
            }
            normalizedExtensions[platformKey] = sortedExt
        }

        for (pref in envelope.accountPreferences) {
            require(!SettingsBackupSecurityPolicy.isForbiddenAccountPrefDomain(pref.domain)) {
                "Account preference domain '${pref.domain}' is forbidden from settings backup export"
            }
        }

        for (file in envelope.accountFiles) {
            require(SettingsBackupSecurityPolicy.isSafePathComponent(file.category)) {
                "Unsafe account file category '${file.category}'"
            }
            require(SettingsBackupSecurityPolicy.isSafePathComponent(file.accountDirectory)) {
                "Unsafe account file directory '${file.accountDirectory}'"
            }
            require(SettingsBackupSecurityPolicy.isSafePathComponent(file.fileName)) {
                "Unsafe account file name '${file.fileName}'"
            }
        }

        val normalizedEnvelope =
            envelope.copy(
                portablePreferences = normalizedPortable,
                platformExtensions = normalizedExtensions,
            )
        return codecJson.encodeToString(SettingsBackupV2Envelope.serializer(), normalizedEnvelope)
    }

    /**
     * Fail-closed parses and validates a Settings Backup v2 JSON document.
     */
    fun decode(
        rawJson: String,
        maxBytes: Long = SettingsBackupSecurityPolicy.DEFAULT_MAX_PAYLOAD_BYTES,
    ): SettingsBackupV2ParseResult {
        if (rawJson.isBlank()) {
            return SettingsBackupV2ParseResult.Failure(
                error = SettingsBackupV2Error.EMPTY_PAYLOAD,
                detail = "Backup payload is empty",
            )
        }
        val byteSize = rawJson.encodeToByteArray().size.toLong()
        if (byteSize > maxBytes) {
            return SettingsBackupV2ParseResult.Failure(
                error = SettingsBackupV2Error.PAYLOAD_TOO_LARGE,
                detail = "Backup payload ($byteSize bytes) exceeds maximum allowed size ($maxBytes bytes)",
            )
        }

        val rootElement =
            try {
                codecJson.parseToJsonElement(rawJson)
            } catch (e: SerializationException) {
                return SettingsBackupV2ParseResult.Failure(
                    error = SettingsBackupV2Error.MALFORMED_JSON,
                    detail = e.message ?: "Invalid JSON syntax",
                )
            } catch (e: IllegalArgumentException) {
                return SettingsBackupV2ParseResult.Failure(
                    error = SettingsBackupV2Error.MALFORMED_JSON,
                    detail = e.message ?: "Invalid JSON syntax",
                )
            }

        val root =
            rootElement as? JsonObject
                ?: return SettingsBackupV2ParseResult.Failure(
                    error = SettingsBackupV2Error.MALFORMED_JSON,
                    detail = "Backup JSON root must be an object",
                )

        val formatIdentifier =
            extractNonNullString(root[FIELD_FORMAT_IDENTIFIER])
                ?: return SettingsBackupV2ParseResult.Failure(
                    error = SettingsBackupV2Error.INVALID_FORMAT_IDENTIFIER,
                    detail = "Missing formatIdentifier",
                )
        if (formatIdentifier != SettingsBackupV2Envelope.FORMAT_IDENTIFIER) {
            return SettingsBackupV2ParseResult.Failure(
                error = SettingsBackupV2Error.INVALID_FORMAT_IDENTIFIER,
                detail = "Unrecognized formatIdentifier '$formatIdentifier'",
            )
        }

        val schemaVersion =
            parseStrictInt(root[FIELD_SCHEMA_VERSION])
                ?: return SettingsBackupV2ParseResult.Failure(
                    error = SettingsBackupV2Error.UNSUPPORTED_SCHEMA_VERSION,
                    detail = "Missing or non-integer schemaVersion",
                )
        if (schemaVersion != SettingsBackupV2Envelope.SCHEMA_VERSION) {
            return SettingsBackupV2ParseResult.Failure(
                error = SettingsBackupV2Error.UNSUPPORTED_SCHEMA_VERSION,
                detail =
                    "Unsupported schemaVersion $schemaVersion " +
                        "(expected ${SettingsBackupV2Envelope.SCHEMA_VERSION})",
            )
        }

        val exportedAtUtc = extractNonNullString(root[FIELD_EXPORTED_AT_UTC])?.trim() ?: ""
        val sourcePlatform = extractNonNullString(root[FIELD_SOURCE_PLATFORM])?.trim() ?: ""
        val appVersion = extractNonNullString(root[FIELD_APP_VERSION])?.trim() ?: ""

        val portablePreferences = LinkedHashMap<String, Map<String, SettingsBackupTypedValue>>()
        val rawPortable = root[FIELD_PORTABLE_PREFERENCES]
        if (rawPortable != null && rawPortable !is JsonNull) {
            val portableObj =
                rawPortable as? JsonObject
                    ?: return SettingsBackupV2ParseResult.Failure(
                        error = SettingsBackupV2Error.MALFORMED_JSON,
                        detail = "'$FIELD_PORTABLE_PREFERENCES' must be a JSON object",
                    )
            for ((catKey, catElem) in portableObj) {
                val category =
                    SettingsBackupCategory.fromWireKey(catKey)
                        ?: return SettingsBackupV2ParseResult.Failure(
                            error = SettingsBackupV2Error.UNKNOWN_CATEGORY,
                            detail = "Unknown portable preference category '$catKey'",
                        )
                val catObj =
                    catElem as? JsonObject
                        ?: return SettingsBackupV2ParseResult.Failure(
                            error = SettingsBackupV2Error.MALFORMED_JSON,
                            detail = "Category '$catKey' must be a JSON object",
                        )
                val parsedEntries = parseTypedValueMap(catObj)
                if (parsedEntries is TypedMapResult.Error) {
                    return parsedEntries.failure
                }
                portablePreferences[category.wireKey] = (parsedEntries as TypedMapResult.Ok).values
            }
        }

        val platformExtensions = LinkedHashMap<String, Map<String, SettingsBackupTypedValue>>()
        val rawExtensions = root[FIELD_PLATFORM_EXTENSIONS]
        if (rawExtensions != null && rawExtensions !is JsonNull) {
            val extRoot =
                rawExtensions as? JsonObject
                    ?: return SettingsBackupV2ParseResult.Failure(
                        error = SettingsBackupV2Error.MALFORMED_JSON,
                        detail = "'$FIELD_PLATFORM_EXTENSIONS' must be a JSON object",
                    )
            for ((platformKey, platformElem) in extRoot) {
                val platformObj =
                    platformElem as? JsonObject
                        ?: return SettingsBackupV2ParseResult.Failure(
                            error = SettingsBackupV2Error.MALFORMED_JSON,
                            detail = "Extension map '$platformKey' must be a JSON object",
                        )
                val parsedExt = parseTypedValueMap(platformObj)
                if (parsedExt is TypedMapResult.Error) {
                    return parsedExt.failure
                }
                platformExtensions[platformKey] = (parsedExt as TypedMapResult.Ok).values
            }
        }

        val customGrids =
            decodeListField(
                root[FIELD_CUSTOM_GRIDS],
                FIELD_CUSTOM_GRIDS,
                SettingsBackupCustomGrid.serializer(),
            ).let { result ->
                when (result) {
                    is ListResult.Error -> return result.failure
                    is ListResult.Ok -> result.items
                }
            }

        val loginProfiles =
            decodeListField(
                root[FIELD_LOGIN_PROFILES],
                FIELD_LOGIN_PROFILES,
                SettingsBackupLoginProfile.serializer(),
            ).let { result ->
                when (result) {
                    is ListResult.Error -> return result.failure
                    is ListResult.Ok -> result.items
                }
            }

        val accountPreferences =
            decodeListField(
                root[FIELD_ACCOUNT_PREFERENCES],
                FIELD_ACCOUNT_PREFERENCES,
                SettingsBackupAccountPreference.serializer(),
            ).let { result ->
                when (result) {
                    is ListResult.Error -> return result.failure
                    is ListResult.Ok -> result.items
                }
            }
        for (pref in accountPreferences) {
            if (SettingsBackupSecurityPolicy.isForbiddenAccountPrefDomain(pref.domain)) {
                return SettingsBackupV2ParseResult.Failure(
                    error = SettingsBackupV2Error.FORBIDDEN_KEY,
                    detail = "Account preference domain '${pref.domain}' is forbidden by security policy",
                )
            }
        }

        val accountFiles =
            decodeListField(
                root[FIELD_ACCOUNT_FILES],
                FIELD_ACCOUNT_FILES,
                SettingsBackupAccountFile.serializer(),
            ).let { result ->
                when (result) {
                    is ListResult.Error -> return result.failure
                    is ListResult.Ok -> result.items
                }
            }
        for (file in accountFiles) {
            if (!SettingsBackupSecurityPolicy.isSafePathComponent(file.category) ||
                !SettingsBackupSecurityPolicy.isSafePathComponent(file.accountDirectory) ||
                !SettingsBackupSecurityPolicy.isSafePathComponent(file.fileName)
            ) {
                return SettingsBackupV2ParseResult.Failure(
                    error = SettingsBackupV2Error.UNSAFE_PATH_COMPONENT,
                    detail = "Account file entry contains unsafe path component",
                )
            }
        }

        return SettingsBackupV2ParseResult.Success(
            SettingsBackupV2Envelope(
                formatIdentifier = formatIdentifier,
                schemaVersion = schemaVersion,
                exportedAtUtc = exportedAtUtc,
                sourcePlatform = sourcePlatform,
                appVersion = appVersion,
                portablePreferences = portablePreferences,
                customGrids = customGrids,
                loginProfiles = loginProfiles,
                accountPreferences = accountPreferences,
                accountFiles = accountFiles,
                platformExtensions = platformExtensions,
            ),
        )
    }

    private sealed class TypedMapResult {
        data class Ok(
            val values: Map<String, SettingsBackupTypedValue>,
        ) : TypedMapResult()

        data class Error(
            val failure: SettingsBackupV2ParseResult.Failure,
        ) : TypedMapResult()
    }

    private sealed class ListResult<out T> {
        data class Ok<T>(
            val items: List<T>,
        ) : ListResult<T>()

        data class Error(
            val failure: SettingsBackupV2ParseResult.Failure,
        ) : ListResult<Nothing>()
    }

    private fun <T> decodeListField(
        element: JsonElement?,
        fieldName: String,
        itemSerializer: kotlinx.serialization.KSerializer<T>,
    ): ListResult<T> {
        if (element == null || element is JsonNull) {
            return ListResult.Ok(emptyList())
        }
        val array =
            element as? JsonArray
                ?: return ListResult.Error(
                    SettingsBackupV2ParseResult.Failure(
                        error = SettingsBackupV2Error.MALFORMED_JSON,
                        detail = "'$fieldName' must be a JSON array",
                    ),
                )
        val out = ArrayList<T>(array.size)
        for (item in array) {
            val decoded =
                try {
                    codecJson.decodeFromJsonElement(itemSerializer, item)
                } catch (e: SerializationException) {
                    return ListResult.Error(
                        SettingsBackupV2ParseResult.Failure(
                            error = SettingsBackupV2Error.MALFORMED_JSON,
                            detail = "Invalid entry in '$fieldName': ${e.message ?: "decode error"}",
                        ),
                    )
                } catch (e: IllegalArgumentException) {
                    return ListResult.Error(
                        SettingsBackupV2ParseResult.Failure(
                            error = SettingsBackupV2Error.MALFORMED_JSON,
                            detail = "Invalid entry in '$fieldName': ${e.message ?: "decode error"}",
                        ),
                    )
                }
            out += decoded
        }
        return ListResult.Ok(out)
    }

    private fun parseTypedValueMap(obj: JsonObject): TypedMapResult {
        val out = LinkedHashMap<String, SettingsBackupTypedValue>(obj.size)
        for ((prefKey, entryElem) in obj) {
            if (SettingsBackupSecurityPolicy.isForbiddenKey(prefKey)) {
                return TypedMapResult.Error(
                    SettingsBackupV2ParseResult.Failure(
                        error = SettingsBackupV2Error.FORBIDDEN_KEY,
                        detail = "Key '$prefKey' is forbidden by security policy",
                    ),
                )
            }
            val entryObj =
                entryElem as? JsonObject
                    ?: return TypedMapResult.Error(
                        SettingsBackupV2ParseResult.Failure(
                            error = SettingsBackupV2Error.TYPE_MISMATCH,
                            detail = "Entry '$prefKey' must be a {type, value} object",
                        ),
                    )
            val declaredType =
                extractNonNullString(entryObj[FIELD_TYPE])
                    ?: return TypedMapResult.Error(
                        SettingsBackupV2ParseResult.Failure(
                            error = SettingsBackupV2Error.TYPE_MISMATCH,
                            detail = "Entry '$prefKey' is missing a string 'type' field",
                        ),
                    )
            val valuePrimitive = entryObj[FIELD_VALUE] as? JsonPrimitive
            if (valuePrimitive == null || valuePrimitive is JsonNull) {
                return TypedMapResult.Error(
                    SettingsBackupV2ParseResult.Failure(
                        error = SettingsBackupV2Error.TYPE_MISMATCH,
                        detail = "Entry '$prefKey' is missing a non-null primitive 'value'",
                    ),
                )
            }
            val typed = SettingsBackupTypedValue(type = declaredType, value = valuePrimitive)
            val validationError = validateTypedValue(prefKey, typed)
            if (validationError != null) {
                return TypedMapResult.Error(
                    SettingsBackupV2ParseResult.Failure(
                        error = SettingsBackupV2Error.TYPE_MISMATCH,
                        detail = validationError,
                    ),
                )
            }
            out[prefKey] = typed
        }
        return TypedMapResult.Ok(out)
    }

    private fun validateTypedValue(
        key: String,
        entry: SettingsBackupTypedValue,
    ): String? {
        val valueType =
            SettingsBackupValueType.fromWireName(entry.type)
                ?: return "Key '$key' has unsupported value type '${entry.type}'"
        val primitive = entry.value
        if (primitive is JsonNull) {
            return "Key '$key' has null value"
        }
        return when (valueType) {
            SettingsBackupValueType.STRING ->
                if (primitive.isString) null else "Key '$key' expects a string value"

            SettingsBackupValueType.BOOLEAN ->
                if (!primitive.isString && primitive.booleanOrNull != null) {
                    null
                } else {
                    "Key '$key' expects a boolean value"
                }

            SettingsBackupValueType.INT -> {
                val longVal = if (!primitive.isString) primitive.longOrNull else null
                if (longVal != null && longVal in Int.MIN_VALUE..Int.MAX_VALUE) {
                    null
                } else {
                    "Key '$key' expects an int value"
                }
            }

            SettingsBackupValueType.LONG ->
                if (!primitive.isString && primitive.longOrNull != null) {
                    null
                } else {
                    "Key '$key' expects a long value"
                }

            SettingsBackupValueType.FLOAT -> {
                val doubleVal =
                    if (!primitive.isString && primitive.booleanOrNull == null) {
                        primitive.doubleOrNull
                    } else {
                        null
                    }
                val floatVal = doubleVal?.toFloat()
                if (floatVal != null && floatVal.isFinite()) {
                    null
                } else {
                    "Key '$key' expects a finite float value"
                }
            }
        }
    }

    private fun extractNonNullString(element: JsonElement?): String? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive is JsonNull || !primitive.isString) return null
        return primitive.content
    }

    private fun parseStrictInt(element: JsonElement?): Int? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive is JsonNull || primitive.isString) return null
        val longVal = primitive.longOrNull ?: return null
        return if (longVal in Int.MIN_VALUE..Int.MAX_VALUE) longVal.toInt() else null
    }
}
