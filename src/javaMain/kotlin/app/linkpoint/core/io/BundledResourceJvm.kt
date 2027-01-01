package app.linkpoint.core.io

import app.linkpoint.core.env.Windlight

/**
 * javaMain actual for [readBundledResource] (docs/RESOURCE-LOADER-DESIGN.md
 * D4), shared by the JVM and Android targets: the classpath lookup
 * `Windlight` always made, moved — same class, same `"/windlight/…"`
 * path with the leading slash restored here, not in the expect. The
 * Android library target resolves the same classpath resource from
 * the AAR: build.gradle.kts wires `src/commonMain/resources` in as an
 * androidMain resources dir, so AGP packages the presets as the
 * library's java resources (§7.3, answered by construction at the
 * androidMain population). Behaviour on JVM is unchanged by
 * construction; the jvmTest parity test pins it byte-for-byte.
 */
public actual fun readBundledResource(path: String): ByteArray? {
    if (!isSafeBundledResourcePath(path)) return null
    return Windlight::class.java.getResourceAsStream("/$path")?.use { it.readBytes() }
}
