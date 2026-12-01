package app.linkpoint.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.MainScope

/**
 * The session scope for shells that cannot construct one themselves.
 *
 * The Apple shell (Swift) has no way to build a [CoroutineScope]:
 * kotlinx.coroutines' `MainScope()` factory is not re-exported
 * through this framework's generated header (only types the core's
 * own public API references are), so the core hands shells a scope
 * here. Android/Windows shells running Kotlin call `MainScope()`
 * directly and do not need this.
 */
fun linkpointMainScope(): CoroutineScope = MainScope()
