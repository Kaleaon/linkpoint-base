package app.linkpoint.core.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SettingsBackupV2CodecTest {
    @Test
    fun roundTripCrossPlatformEnvelopeSucceeds() {
        val envelope =
            SettingsBackupV2Envelope(
                exportedAtUtc = "2026-12-31T12:00:00Z",
                sourcePlatform = "android",
                appVersion = "2.6.0",
                portablePreferences =
                    mapOf(
                        SettingsBackupCategory.APPEARANCE_UI.wireKey to
                            mapOf(
                                "palette" to SettingsBackupTypedValue.string("linkpoint"),
                                "large_type_enabled" to SettingsBackupTypedValue.boolean(true),
                            ),
                        SettingsBackupCategory.GRAPHICS_PHOTOTOOLS.wireKey to
                            mapOf(
                                "draw_distance_meters" to SettingsBackupTypedValue.float(128.0f),
                                "shadow_detail" to SettingsBackupTypedValue.int(2),
                                "vram_budget_mb" to SettingsBackupTypedValue.long(1024L),
                            ),
                    ),
                customGrids =
                    listOf(
                        SettingsBackupCustomGrid(
                            key = "custom:osgrid",
                            label = "OSGrid",
                            loginUrl = "https://login.osgrid.org/",
                            allowInsecureHttp = false,
                            allowInsecureTls = false,
                        ),
                    ),
                loginProfiles =
                    listOf(
                        SettingsBackupLoginProfile(
                            name = "Alice Resident",
                            gridKey = "agni",
                            start = "home",
                            lastLoginMs = 1_700_000_000_000L,
                        ),
                    ),
                accountPreferences =
                    listOf(
                        SettingsBackupAccountPreference(
                            domain = "graphicsRender",
                            gridKey = "agni",
                            accountName = "Alice Resident",
                            storageKind = "jsonData",
                            payload = """{"drawDistanceMeters":128}""",
                        ),
                    ),
                accountFiles =
                    listOf(
                        SettingsBackupAccountFile(
                            category = "eep-presets",
                            accountDirectory = "Alice_Resident",
                            fileName = "sunset.json",
                            content = """{"name":"Sunset"}""",
                        ),
                    ),
                platformExtensions =
                    mapOf(
                        "android" to
                            mapOf(
                                "hud_global_scale" to SettingsBackupTypedValue.float(1.1f),
                            ),
                    ),
            )

        val encoded = SettingsBackupV2Codec.encode(envelope)
        assertTrue(encoded.contains(""""formatIdentifier": "app.linkpoint.settings-backup""""))
        assertTrue(encoded.contains(""""schemaVersion": 2"""))
        assertTrue(encoded.contains(""""sourcePlatform": "android""""))

        val parsed = assertIs<SettingsBackupV2ParseResult.Success>(SettingsBackupV2Codec.decode(encoded))
        assertEquals(envelope, parsed.envelope)
    }

    @Test
    fun rejectsMalformedOversizedAndUnsupportedSchemaVersions() {
        val empty = assertIs<SettingsBackupV2ParseResult.Failure>(SettingsBackupV2Codec.decode("   "))
        assertEquals(SettingsBackupV2Error.EMPTY_PAYLOAD, empty.error)

        val malformed = assertIs<SettingsBackupV2ParseResult.Failure>(SettingsBackupV2Codec.decode("{not-json"))
        assertEquals(SettingsBackupV2Error.MALFORMED_JSON, malformed.error)

        val oversized =
            assertIs<SettingsBackupV2ParseResult.Failure>(
                SettingsBackupV2Codec.decode(
                    """{"formatIdentifier":"app.linkpoint.settings-backup","schemaVersion":2}""",
                    maxBytes = 10L,
                ),
            )
        assertEquals(SettingsBackupV2Error.PAYLOAD_TOO_LARGE, oversized.error)

        val wrongFormat =
            assertIs<SettingsBackupV2ParseResult.Failure>(
                SettingsBackupV2Codec.decode("""{"formatIdentifier":"com.evil.backup","schemaVersion":2}"""),
            )
        assertEquals(SettingsBackupV2Error.INVALID_FORMAT_IDENTIFIER, wrongFormat.error)

        val futureSchema =
            assertIs<SettingsBackupV2ParseResult.Failure>(
                SettingsBackupV2Codec.decode(
                    """{"formatIdentifier":"app.linkpoint.settings-backup","schemaVersion":99}""",
                ),
            )
        assertEquals(SettingsBackupV2Error.UNSUPPORTED_SCHEMA_VERSION, futureSchema.error)
    }

    @Test
    fun rejectsInjectedSecretsAndSecurityTrustTogglesOnEncodeAndDecode() {
        val forbiddenKeys =
            listOf(
                "pwd:agni:alice",
                "mfa:agni:alice",
                "linkpoint.saved-password.agni",
                "linkpoint.device-id",
                "linkpoint.mfa-hash.agni",
                "linkpoint.local-region-invite-code",
                "local_grid_access_code",
                "mcp_bearer_token",
                "mcp_relay_token",
                "rlva_enabled",
                "lovense_enabled",
                "biometric_payment_confirm",
                "device",
                "tos_accepted_agni",
            )

        for (secretKey in forbiddenKeys) {
            assertTrue(
                SettingsBackupSecurityPolicy.isForbiddenKey(secretKey),
                "Expected $secretKey to be forbidden",
            )
            val badJson =
                """
                {
                  "formatIdentifier": "app.linkpoint.settings-backup",
                  "schemaVersion": 2,
                  "portablePreferences": {
                    "advanced_storage": {
                      "$secretKey": { "type": "string", "value": "injected" }
                    }
                  }
                }
                """.trimIndent()
            val decoded = assertIs<SettingsBackupV2ParseResult.Failure>(SettingsBackupV2Codec.decode(badJson))
            assertEquals(
                SettingsBackupV2Error.FORBIDDEN_KEY,
                decoded.error,
                "Expected FORBIDDEN_KEY for $secretKey",
            )

            assertFailsWith<IllegalArgumentException> {
                SettingsBackupV2Codec.encode(
                    SettingsBackupV2Envelope(
                        portablePreferences =
                            mapOf(
                                SettingsBackupCategory.ADVANCED_STORAGE.wireKey to
                                    mapOf(
                                        secretKey to SettingsBackupTypedValue.string("secret"),
                                    ),
                            ),
                    ),
                )
            }
        }
    }

    @Test
    fun rejectsPathTraversalInAccountFiles() {
        assertFalse(SettingsBackupSecurityPolicy.isSafePathComponent(".."))
        assertFalse(SettingsBackupSecurityPolicy.isSafePathComponent("../etc/passwd"))
        assertFalse(SettingsBackupSecurityPolicy.isSafePathComponent("a\\b"))

        val traversalJson =
            """
            {
              "formatIdentifier": "app.linkpoint.settings-backup",
              "schemaVersion": 2,
              "accountFiles": [
                {
                  "category": "eep-presets",
                  "accountDirectory": "../escape",
                  "fileName": "evil.json",
                  "content": "{}"
                }
              ]
            }
            """.trimIndent()
        val decoded = assertIs<SettingsBackupV2ParseResult.Failure>(SettingsBackupV2Codec.decode(traversalJson))
        assertEquals(SettingsBackupV2Error.UNSAFE_PATH_COMPONENT, decoded.error)
    }
}
