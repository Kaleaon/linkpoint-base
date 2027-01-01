@file:OptIn(ExperimentalForeignApi::class)

package app.linkpoint.core.io

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import platform.windows.GetModuleFileNameW
import platform.windows.WCHARVar

/**
 * Windows (mingwX64) actual for [readBundledResource]
 * (docs/RESOURCE-LOADER-DESIGN.md D6): reads
 * `<exe-dir>\resources\<path>`, falling back to `.\resources\<path>`
 * (working directory). The exe dir comes from `GetModuleFileNameW`;
 * the read is the mingw CRT's `fopen`/`fread`/`fclose` (the same
 * `platform.posix` stdio the WinSock actual builds on). Installer
 * contract: linkpoint-pc ships `resources\windlight\*.xml` beside
 * the binary.
 *
 * Verify-at-landing (design §7.2): this file is compile-checked with
 * the standalone kotlinc-native at landing, but it has never run —
 * Windows execution is Joe-verified or pending, like the rest of the
 * mingw target. One known simplification: the exe path round-trips
 * through a Kotlin String into `fopen`'s ANSI-code-page path, which
 * is exact for the ASCII install paths the shell ships to.
 */
public actual fun readBundledResource(path: String): ByteArray? {
    if (!isSafeBundledResourcePath(path)) return null
    val relative = "resources\\" + path.replace('/', '\\')
    val fromExeDir = exeDirectory()?.let { dir -> readFileBytes("$dir\\$relative") }
    return fromExeDir ?: readFileBytes(relative)
}

private fun exeDirectory(): String? =
    memScoped {
        val buffer = allocArray<WCHARVar>(1024)
        val count = GetModuleFileNameW(null, buffer, 1024u)
        if (count == 0u || count >= 1024u) return null
        val full = CharArray(count.toInt()) { Char(buffer[it].toInt()) }.concatToString()
        full.substringBeforeLast('\\').takeIf { it.isNotEmpty() && it != full }
    }
