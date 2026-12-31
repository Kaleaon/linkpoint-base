@file:OptIn(ExperimentalForeignApi::class)

package app.linkpoint.core.io

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.readBytes
import kotlinx.cinterop.reinterpret
import platform.Foundation.NSBundle
import platform.Foundation.NSData
import platform.Foundation.dataWithContentsOfFile

/**
 * Apple actual for [readBundledResource] (docs/RESOURCE-LOADER-DESIGN.md
 * D5): reads from the app bundle via
 * `pathForResource:ofType:inDirectory:`. Shell contract (Linkpoint-Apple
 * / linkpoint-mac): the windlight preset XMLs are copied into the app
 * bundle under `windlight/` until the framework-bundle question is
 * settled (design §7.1 — whether KMP 2.4.21 embeds
 * `commonMain/resources` into the produced framework bundle is
 * verify-at-landing against the real plugin; if it does, this lookup
 * should prefer the framework bundle, and the expect's signature does
 * not change either way).
 *
 * UNVERIFIED-ON-APPLE: no Apple toolchain exists on this Linux VM, so
 * this file has never been compiled — it is written against the
 * Foundation cinterop API the design names, nothing more is claimed.
 */
public actual fun readBundledResource(path: String): ByteArray? {
    if (!isSafeBundledResourcePath(path)) return null
    val fileName = path.substringAfterLast("/")
    val name = fileName.substringBeforeLast(".", fileName)
    val type = fileName.substringAfterLast(".", "")
    val dir = path.substringBeforeLast("/", "")
    val file =
        NSBundle.mainBundle.pathForResource(
            name,
            ofType = type.ifEmpty { null },
            inDirectory = dir.ifEmpty { null },
        ) ?: return null
    val data = NSData.dataWithContentsOfFile(file) ?: return null
    val length = data.length.toInt()
    if (length == 0) return ByteArray(0)
    val bytes = data.bytes ?: return null
    return bytes.reinterpret<ByteVar>().readBytes(length)
}
