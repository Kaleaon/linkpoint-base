package app.linkpoint.core.mode

import app.linkpoint.core.io.KeyValueSettingsParser

/**
 * Text-only client mode (U-60, Radegast) — the CORE half.
 *
 * Radegast's low-resource pitch is a client that never fetches what
 * it cannot show: no object textures, no meshes, no materials, no
 * animation assets, no sounds, no gesture assets. The core
 * contribution is this file: the one session option that gates the
 * downloads, and the per-account file format the shell persists
 * (D56.5 / D59.6 pattern). The shells are follow-up — the native
 * SwiftUI text shell and the Kotlin/JVM CLI shell read this setting
 * and run the same session with no renderer.
 *
 * The option gates DOWNLOADS only (D60.4): ObjectUpdate still flows
 * into the SceneStore and the `nearby` list, so the text shell keeps
 * its world model; nothing is replaced with a placeholder asset.
 * Baked-texture uploads (central bake) are appearance, not scene
 * fetching, and are out of scope.
 */
data class TextModeSettings(
    /** Skip every scene-asset download (textures, meshes, materials, animations, sounds, gestures). */
    val noAssetFetch: Boolean = false,
) {
    /** Serializes to the shell's per-account file format (D56.5 pattern). */
    fun serialize(): String = buildString {
        appendLine("# linkpoint-text-mode-settings v1")
        appendLine("no_asset_fetch=$noAssetFetch")
    }

    companion object {
        val DEFAULT = TextModeSettings()

        /**
         * Parses the per-account file format. Tolerant by design:
         * blank lines, `#` comments and unknown keys are ignored; a
         * missing or unparseable value fails safe to its default —
         * `no_asset_fetch` fails safe to false (assets fetch on a
         * corrupt file, so a bad file can never silently blind the
         * client).
         */
        fun parse(text: String): TextModeSettings {
            var noAssetFetch = DEFAULT.noAssetFetch
            KeyValueSettingsParser.forEachEntry(text) { key, value ->
                when (key) {
                    "no_asset_fetch" -> noAssetFetch = KeyValueSettingsParser.parseBooleanOrNull(value) == true
                }
            }
            return TextModeSettings(noAssetFetch)
        }
    }
}
