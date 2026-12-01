package app.linkpoint.base

/**
 * Mingw actual for [systemLanguage] (U-63): delegates to the shared
 * POSIX-environment implementation in nativeMain
 * ([systemLanguageFromPosixEnv]). The delegation exists because
 * nativeMain cannot hold the `actual` itself — appleMain depends on
 * nativeMain and has its own NSLocale actual, and two actuals for one
 * expect conflict in the Apple compilations (found by the first real
 * Kotlin/Native compile, Linkpoint-Apple Appetize CI, 2026-12-01).
 */
public actual fun systemLanguage(): String = systemLanguageFromPosixEnv()
