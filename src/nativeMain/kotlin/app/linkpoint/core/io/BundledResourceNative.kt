@file:OptIn(ExperimentalForeignApi::class, UnsafeNumber::class)

package app.linkpoint.core.io

import kotlinx.cinterop.*
import platform.posix.SEEK_END
import platform.posix.SEEK_SET
import platform.posix.fclose
import platform.posix.fopen
import platform.posix.fread
import platform.posix.fseek
import platform.posix.ftell

/**
 * Shared C stdio file reader behind [readBundledResource] on Linux and
 * Windows (`mingwX64`). Kept as an `internal` helper rather than an
 * `actual` because `appleMain` also depends on `nativeMain` (through
 * `posixMain`) and supplies its own `NSBundle`/`NSData` actual.
 */
internal fun readFileBytes(filePath: String): ByteArray? {
    val file = fopen(filePath, "rb") ?: return null
    try {
        // fseek/ftell widths differ between LP64 (Linux/Apple) and LLP64
        // (mingw) platform.posix bindings; normalise through convert()/Long.
        if (fseek(file, 0.convert(), SEEK_END).toLong() != 0L) return null
        val size = ftell(file).toLong()
        if (size < 0) return null
        if (fseek(file, 0.convert(), SEEK_SET).toLong() != 0L) return null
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
