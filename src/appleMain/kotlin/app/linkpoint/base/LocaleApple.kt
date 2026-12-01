package app.linkpoint.base

import platform.Foundation.NSLocale

/**
 * Apple actual for [systemLanguage] (U-63): the first preferred
 * language (`Locale.preferredLanguages`, WWDC23 session 10155's
 * `Bundle.main.preferredLocalizations` family). An in-app override is
 * a per-`Locale` / `environment(\.locale)` choice in the shell, not
 * the OS setting, so it never flows through here.
 *
 * First compiled by the Linkpoint-Apple Appetize CI (macOS,
 * 2026-12-01): `preferredLanguages` is a class method in the
 * Kotlin/Native binding, so it is called, not read as a property.
 */
public actual fun systemLanguage(): String =
    (NSLocale.preferredLanguages().firstOrNull() as? String)?.takeIf { it.isNotBlank() } ?: "en"
