package app.linkpoint.base

/**
 * The host operating system's UI language as a BCP 47 code (`en-US`,
 * `fr-FR`, `ja-JP` …) — the "System language" the [LanguagePreference]
 * default follows (U-63, Aurora's model: saved choice wins, "System
 * language" follows the OS, then English).
 *
 * A new expect/actual seam beside [platformName] (session 335 survey,
 * F335.4): one expect in commonMain, one actual per platform family
 * (JVM `Locale.getDefault()`, Android `Locale.getDefault()`, native
 * `LANG`/`LC_*`, Apple `Locale.preferredLanguages`).
 */
public expect fun systemLanguage(): String
