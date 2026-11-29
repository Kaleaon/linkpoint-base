package app.linkpoint.base

import kotlin.native.Platform

@OptIn(kotlin.experimental.ExperimentalNativeApi::class)
public actual fun platformName(): String =
    "native (${Platform.osFamily.name.lowercase()})"
