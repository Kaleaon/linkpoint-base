package app.linkpoint.base

import kotlin.native.Platform

public actual fun platformName(): String =
    "native (${Platform.osFamily.name.lowercase()})"
