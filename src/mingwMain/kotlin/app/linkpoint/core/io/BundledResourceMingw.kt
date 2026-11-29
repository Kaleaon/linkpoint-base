@file:OptIn(ExperimentalForeignApi::class)

package app.linkpoint.core.io

import kotlinx.cinterop.*
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell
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
    val relative = "resources\\" + path.replace('/', '\\')
    exeDirectory()?.let { dir ->
        readFileBytes("$dir\\$relative")?.let { return it }
    }
    return readFileBytes(relative)
}

private fun exeDirectory(): String? = memScoped {
    val buffer = allocArray<WCHARVar>(1024)
    val count = GetModuleFileNameW(null, buffer, 1024u)
    if (count == 0u || count >= 1024u) return null
    val full = CharArray(count.toInt()) { buffer[it].toInt().toChar() }.concatToString()
    full.substringBeforeLast('\\').takeIf { it.isNotEmpty() && it != full }
}

private fun readFileBytes(filePath: String): ByteArray? {
    val file = fopen(filePath, "rb") ?: return null
    try {
        // fseek/ftell widths differ between the Linux and mingw
        // platform.posix bindings; normalise through Long.
        if (fseek(file, 0, SEEK_END).toLong() != 0L) return null
        val size = ftell(file).toLong()
        if (size < 0) return null
        if (fseek(file, 0, SEEK_SET).toLong() != 0L) return null
        if (size == 0L) return ByteArray(0)
        val bytes = ByteArray(size.toInt())
        val read = bytes.usePinned { pinned ->
            fread(pinned.addressOf(0), 1.convert(), size.convert(), file)
        }
        return if (read.convert<Long>() == size) bytes else null
    } finally {
        fclose(file)
    }
}
