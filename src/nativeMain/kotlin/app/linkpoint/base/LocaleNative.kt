package app.linkpoint.base

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.toKString
import platform.posix.getenv

/**
 * Native actual for [systemLanguage] (U-63): the POSIX locale
 * environment, first set variable wins (`LANGUAGE` — a colon-separated
 * list, first entry — then `LC_ALL`, `LC_MESSAGES`, `LANG`). The
 * encoding (`.UTF-8`) and `@modifier` suffixes are stripped and `_`
 * becomes `-` (`en_US.UTF-8` → `en-US`); `C`/`POSIX`/unset is `"en"`.
 * The same call serves the linuxX64 and mingwX64 targets (both read
 * the process environment this way); a shell-level override is a
 * shell decision, not a core one.
 */
@OptIn(ExperimentalForeignApi::class)
public actual fun systemLanguage(): String {
    val raw = getenv("LANGUAGE")?.toKString()?.substringBefore(":")
        ?: getenv("LC_ALL")?.toKString()
        ?: getenv("LC_MESSAGES")?.toKString()
        ?: getenv("LANG")?.toKString()
        ?: return "en"
    val base = raw.substringBefore(".").substringBefore("@").trim().replace('_', '-')
    if (base.isEmpty() || base == "C" || base.equals("POSIX", ignoreCase = true)) return "en"
    return base
}
