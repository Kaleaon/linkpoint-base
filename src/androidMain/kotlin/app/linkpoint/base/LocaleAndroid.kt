package app.linkpoint.base

/**
 * Android actual for [systemLanguage]: the default locale's BCP 47 tag
 * (the same call the JVM actual uses — on Android `Locale.getDefault()`
 * is the device language; the per-app override lives in the shell via
 * `AppCompatDelegate.setApplicationLocales`, not here).
 */
public actual fun systemLanguage(): String =
    java.util.Locale.getDefault().toLanguageTag()
