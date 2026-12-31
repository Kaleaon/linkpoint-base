@file:OptIn(ExperimentalForeignApi::class)

package app.linkpoint.core.io

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.set
import kotlinx.cinterop.toKString
import platform.posix.readlink

/**
 * Linux actual for [readBundledResource] (docs/RESOURCE-LOADER-DESIGN.md
 * D6): reads `<exe-dir>/resources/<path>`, falling back to
 * `./resources/<path>` (working directory). The exe dir is resolved
 * via `readlink("/proc/self/exe")`; the read is `fopen`/`fread`/
 * `fclose`. Installer contract: linkpoint-linux ships the
 * `resources/windlight` preset XMLs beside the binary.
 *
 * The mechanism was compile- and execution-verified by the design
 * session's linux_x64 probe (session 223, §8); this file is
 * compile-checked with the standalone kotlinc-native at landing.
 */
public actual fun readBundledResource(path: String): ByteArray? {
    if (!isSafeBundledResourcePath(path)) return null
    val fromExeDir = exeDirectory()?.let { dir -> readFileBytes("$dir/resources/$path") }
    return fromExeDir ?: readFileBytes("resources/$path")
}

private fun exeDirectory(): String? =
    memScoped {
        val buffer = allocArray<ByteVar>(4096)
        val count = readlink("/proc/self/exe", buffer, 4095.convert())
        if (count <= 0) return null
        buffer[count.toInt()] = 0 // readlink does not null-terminate
        val full = buffer.toKString()
        full.substringBeforeLast('/').takeIf { it.isNotEmpty() && it != full }
    }
