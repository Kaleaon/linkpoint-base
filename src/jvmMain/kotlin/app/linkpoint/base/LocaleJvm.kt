package app.linkpoint.base

/** JVM actual for [systemLanguage]: the default locale's BCP 47 tag. */
public actual fun systemLanguage(): String =
    java.util.Locale.getDefault().toLanguageTag()
