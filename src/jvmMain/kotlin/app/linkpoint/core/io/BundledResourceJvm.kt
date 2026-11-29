package app.linkpoint.core.io

import app.linkpoint.core.env.Windlight

/**
 * JVM actual for [readBundledResource] (docs/RESOURCE-LOADER-DESIGN.md
 * D4): the classpath lookup `Windlight` always made, moved — same
 * class, same `"/windlight/…"` path with the leading slash restored
 * here, not in the expect. The Android library target resolves the
 * same classpath resource from the AAR. Behaviour on JVM is unchanged
 * by construction; the jvmTest parity test pins it byte-for-byte.
 */
public actual fun readBundledResource(path: String): ByteArray? =
    Windlight::class.java.getResourceAsStream("/$path")?.use { it.readBytes() }
