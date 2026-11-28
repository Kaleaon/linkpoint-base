package app.linkpoint.base

public actual fun platformName(): String =
    "jvm (${System.getProperty("os.name")})"
