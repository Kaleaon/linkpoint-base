package app.linkpoint.base

import platform.Foundation.NSLocale

/**
 * Apple actual for [systemLanguage] (U-63): the first preferred
 * language (`Locale.preferredLanguages`, WWDC23 session 10155's
 * `Bundle.main.preferredLocalizations` family). An in-app override is
 * a per-`Locale` / `environment(\.locale)` choice in the shell, not
 * the OS setting, so it never flows through here.
 *
 * UNVERIFIED-ON-APPLE: no Xcode/macOS SDK exists in this sandbox, so
 * this actual is written from the documented API, never compiled here
 * — the same standing label as every other Apple-side file.
 */
public actual fun systemLanguage(): String =
    (NSLocale.preferredLanguages.firstOrNull() as? String)?.takeIf { it.isNotBlank() } ?: "en"
