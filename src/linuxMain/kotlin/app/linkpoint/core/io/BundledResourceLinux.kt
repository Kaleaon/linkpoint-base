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
    exeDirectory()?.let { dir ->
        readFileBytes("$dir/resources/$path")?.let { return it }
    }
    return readFileBytes("resources/$path")
}

private fun exeDirectory(): String? = memScoped {
    val buffer = allocArray<ByteVar>(4096)
    val count = readlink("/proc/self/exe", buffer, 4095.convert())
    if (count <= 0) return null
    buffer[count.toInt()] = 0 // readlink does not null-terminate
    val full = buffer.toKString()
    full.substringBeforeLast('/').takeIf { it.isNotEmpty() && it != full }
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
