package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.time.Clock

// Seam #7 (docs/DATETIME-SEAM-DESIGN.md §4 rules 2 + 7): timestamps are
// kotlin.time.Clock.System ISO strings and ids are the common
// Uuid.random() — both keep the exact string shapes the java.time /
// java.util versions produced. The retry queue's monitor is seam #8's
// SynchronizedObject form (docs/CONCURRENCY-SEAM-DESIGN.md §3).
data class TelemetryEntry(
    val id: String = Uuid.random().toString(),
    val timestamp: String = Clock.System.now().toString(),
    val category: String,
    val code: String,
    val message: String,
    val details: Map<String, String>? = null,
)

data class DiagnosticError(
    val code: String,
    val category: String,
    val message: String,
    val attempts: Int,
    val timestamp: String = Clock.System.now().toString(),
    val details: Map<String, String>? = null,
)

data class RetryTask(
    val id: String = Uuid.random().toString(),
    val category: String,
    val code: String,
    val description: String,
    val maxRetries: Int = 3,
    var attempts: Int = 0,
    val action: suspend () -> Unit,
    val onAttempt: ((Int, Int) -> Unit)? = null,
    val onSuccess: (suspend () -> Unit)? = null,
    val onExhausted: (suspend (DiagnosticError) -> Unit)? = null,
) {
    internal var lastErrorMessage: String? = null
}

class ErrorRecoveryManager(
    val networkMonitor: NetworkMonitor,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val baseBackoffMs: Long = 1_000L,
    private val maxBackoffMs: Long = 4_000L,
) {
    private val _isRetrying = MutableStateFlow(false)
    val isRetrying: StateFlow<Boolean> = _isRetrying.asStateFlow()

    private val _activeError = MutableStateFlow<DiagnosticError?>(null)
    val activeError: StateFlow<DiagnosticError?> = _activeError.asStateFlow()

    private val _telemetryLogs = MutableStateFlow<List<TelemetryEntry>>(emptyList())
    val telemetryLogs: StateFlow<List<TelemetryEntry>> = _telemetryLogs.asStateFlow()

    private val _exhaustedTasks = MutableStateFlow<List<RetryTask>>(emptyList())
    val exhaustedTasks: StateFlow<List<RetryTask>> = _exhaustedTasks.asStateFlow()

    private val retryQueue = mutableListOf<RetryTask>()
    private val exhaustedQueue = mutableListOf<RetryTask>()
    private val runningTaskIds = mutableSetOf<String>()
    private val activeJobs = mutableSetOf<Job>()
    private val retryLock = SynchronizedObject()

    companion object {
        private val SENSITIVE_KEYS =
            setOf(
                "password",
                "pass",
                "token",
                "mfatoken",
                "mfahash",
                "auth",
                "authorization",
                "cookie",
                "secret",
                "credential",
                "credentials",
                "email",
                "ssn",
            )

        private val SENSITIVE_KV_REGEX =
            Regex(
                """(?i)\b(password|passwd|pass|token|mfa_?token|mfa_?hash|authorization|auth|cookie|secret|credentials?|session_?id|secure_?session_?id|api_?key)\s*([=:])\s*(?:Bearer\s+)?([^\s&;,)"']+)""",
            )

        private val BEARER_REGEX = Regex("""(?i)\bBearer\s+[^\s&;,)"']+""")

        fun sanitizeMap(data: Map<String, Any?>?): Map<String, String> {
            if (data == null) return emptyMap()
            val sanitized = mutableMapOf<String, String>()
            for ((key, value) in data) {
                val lowerKey = key.lowercase()
                if (SENSITIVE_KEYS.contains(lowerKey) ||
                    lowerKey.contains("pass") ||
                    lowerKey.contains("token") ||
                    lowerKey.contains("secret")
                ) {
                    sanitized[key] = "[REDACTED]"
                } else {
                    sanitized[key] = value?.toString()?.let { sanitizeMessage(it) } ?: "null"
                }
            }
            return sanitized
        }

        fun sanitizeMessage(raw: String?): String {
            if (raw.isNullOrBlank()) return "Unknown error"
            var result =
                SENSITIVE_KV_REGEX.replace(raw) { match ->
                    "${match.groupValues[1]}${match.groupValues[2]}[REDACTED]"
                }
            result = BEARER_REGEX.replace(result, "Bearer [REDACTED]")
            return result
        }
    }

    private val _isOnline = MutableStateFlow(networkMonitor.isOnline.value)
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    private fun isCurrentlyOnline(): Boolean = _isOnline.value && networkMonitor.isOnline.value

    init {
        scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            networkMonitor.isOnline.collect { online ->
                setOnlineStatus(online)
            }
        }
    }

    suspend fun setOnlineStatus(online: Boolean) {
        if (networkMonitor.isOnline.value != online) {
            networkMonitor.setOnlineStatus(online)
        }
        val previousOnline = _isOnline.value
        if (previousOnline == online && _telemetryLogs.value.isNotEmpty()) return

        _isOnline.value = online
        if (!previousOnline && online) {
            logTelemetry("network", "NET_RESTORED", "Network connectivity restored")
            processRetryQueue()
        } else if (previousOnline && !online) {
            logTelemetry("network", "NET_DISCONNECTED", "Network connectivity lost")
        }
    }

    fun logTelemetry(
        category: String,
        code: String,
        message: String,
        details: Map<String, Any?>? = null,
    ): TelemetryEntry {
        val entry =
            TelemetryEntry(
                category = category,
                code = code,
                message = sanitizeMessage(message),
                details = sanitizeMap(details),
            )
        val current = _telemetryLogs.value.toMutableList()
        current.add(0, entry)
        if (current.size > 100) current.removeAt(current.size - 1)
        _telemetryLogs.value = current
        return entry
    }

    suspend fun enqueueRetry(
        category: String,
        code: String,
        description: String,
        maxRetries: Int = 3,
        onAttempt: ((Int, Int) -> Unit)? = null,
        onSuccess: (suspend () -> Unit)? = null,
        onExhausted: (suspend (DiagnosticError) -> Unit)? = null,
        action: suspend () -> Unit,
    ) {
        val effectiveMax = maxRetries.coerceAtLeast(1)
        val task =
            RetryTask(
                category = category,
                code = code,
                description = description,
                maxRetries = effectiveMax,
                action = action,
                onAttempt = onAttempt,
                onSuccess = onSuccess,
                onExhausted = onExhausted,
            )

        synchronized(retryLock) {
            retryQueue.add(task)
        }

        logTelemetry(category, code, "Queued task: $description")
        executeTask(task)
    }

    fun enqueueRetryAsync(
        category: String,
        code: String,
        description: String,
        maxRetries: Int = 3,
        onAttempt: ((Int, Int) -> Unit)? = null,
        onSuccess: (suspend () -> Unit)? = null,
        onExhausted: (suspend (DiagnosticError) -> Unit)? = null,
        action: suspend () -> Unit,
    ): Job {
        val job =
            scope.launch(start = CoroutineStart.LAZY) {
                enqueueRetry(
                    category = category,
                    code = code,
                    description = description,
                    maxRetries = maxRetries,
                    onAttempt = onAttempt,
                    onSuccess = onSuccess,
                    onExhausted = onExhausted,
                    action = action,
                )
            }
        synchronized(retryLock) { activeJobs.add(job) }
        job.invokeOnCompletion {
            synchronized(retryLock) { activeJobs.remove(job) }
        }
        job.start()
        return job
    }

    private suspend fun executeTask(task: RetryTask) {
        if (!isCurrentlyOnline()) {
            logTelemetry(task.category, "NET_OFFLINE", "Cannot execute ${task.description}: offline")
            _isRetrying.value = false
            return
        }

        val acquired =
            synchronized(retryLock) {
                if (!retryQueue.contains(task) || runningTaskIds.contains(task.id)) {
                    false
                } else {
                    runningTaskIds.add(task.id)
                    true
                }
            }
        if (!acquired) return

        _isRetrying.value = true

        try {
            while (task.attempts < task.maxRetries) {
                val stillQueued = synchronized(retryLock) { retryQueue.contains(task) }
                if (!stillQueued) return

                if (!isCurrentlyOnline()) {
                    logTelemetry(task.category, "NET_OFFLINE", "Paused ${task.description}: offline")
                    return
                }

                task.attempts++
                val shift = (task.attempts - 1).coerceAtMost(20)
                val backoffMs = minOf(baseBackoffMs * (1L shl shift), maxBackoffMs)

                task.onAttempt?.invoke(task.attempts, task.maxRetries)
                logTelemetry(
                    task.category,
                    "${task.code}_ATTEMPT",
                    "Executing ${task.description} (attempt ${task.attempts}/${task.maxRetries})",
                    mapOf("attempt" to task.attempts, "backoffMs" to backoffMs),
                )

                try {
                    task.action()
                    synchronized(retryLock) { retryQueue.remove(task) }
                    logTelemetry(task.category, "${task.code}_SUCCESS", "Task ${task.description} succeeded")

                    if (_activeError.value?.code == task.code) {
                        _activeError.value = null
                    }
                    task.onSuccess?.invoke()
                    return
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val sanitizedError = sanitizeMessage(e.message ?: e::class.simpleName)
                    task.lastErrorMessage = sanitizedError
                    logTelemetry(
                        task.category,
                        "${task.code}_FAILURE",
                        "Attempt ${task.attempts} failed for ${task.description}: $sanitizedError",
                        mapOf("error" to sanitizedError),
                    )

                    if (task.attempts < task.maxRetries) {
                        if (!isCurrentlyOnline()) {
                            logTelemetry(task.category, "NET_OFFLINE", "Paused ${task.description}: offline")
                            return
                        }
                        delay(backoffMs)
                    }
                }
            }

            val wasQueued =
                synchronized(retryLock) {
                    val removed = retryQueue.remove(task)
                    if (removed) {
                        exhaustedQueue.removeAll { it.id == task.id }
                        exhaustedQueue.add(task)
                        _exhaustedTasks.value = exhaustedQueue.toList()
                    }
                    removed
                }
            if (!wasQueued) return

            val cause = task.lastErrorMessage ?: "Unknown error"
            val error =
                DiagnosticError(
                    code = task.code,
                    category = task.category,
                    message = "Operation failed after ${task.maxRetries} retries: $cause",
                    attempts = task.attempts,
                    details = sanitizeMap(mapOf("description" to task.description, "cause" to cause)),
                )

            _activeError.value = error
            logTelemetry(
                task.category,
                "${task.code}_EXHAUSTED",
                "Max retries reached for ${task.description}: $cause",
                mapOf("cause" to cause),
            )
            task.onExhausted?.invoke(error)
        } finally {
            synchronized(retryLock) {
                runningTaskIds.remove(task.id)
                _isRetrying.value = isCurrentlyOnline() && retryQueue.isNotEmpty()
            }
        }
    }

    suspend fun processRetryQueue() {
        val tasks = synchronized(retryLock) { retryQueue.toList() }
        if (tasks.isEmpty() || !isCurrentlyOnline()) return

        for (task in tasks) {
            if (!isCurrentlyOnline()) break
            if (task.attempts < task.maxRetries) {
                executeTask(task)
            }
        }
    }

    /** Explicitly retries a single exhausted dead-letter task by [taskId]. */
    suspend fun retryExhaustedTask(taskId: String): Boolean {
        val task =
            synchronized(retryLock) {
                val found = exhaustedQueue.firstOrNull { it.id == taskId } ?: return@synchronized null
                exhaustedQueue.remove(found)
                _exhaustedTasks.value = exhaustedQueue.toList()
                found.attempts = 0
                found.lastErrorMessage = null
                retryQueue.add(found)
                found
            } ?: return false

        logTelemetry(task.category, "${task.code}_MANUAL_RETRY", "Manually retrying ${task.description}")
        executeTask(task)
        return true
    }

    /** Explicitly retries all exhausted dead-letter tasks. Returns the number of tasks re-queued. */
    suspend fun retryAllExhausted(): Int {
        val tasks =
            synchronized(retryLock) {
                if (exhaustedQueue.isEmpty()) return@synchronized emptyList<RetryTask>()
                val copy = exhaustedQueue.toList()
                exhaustedQueue.clear()
                _exhaustedTasks.value = emptyList()
                for (t in copy) {
                    t.attempts = 0
                    t.lastErrorMessage = null
                    retryQueue.add(t)
                }
                copy
            }
        if (tasks.isEmpty()) return 0
        for (task in tasks) {
            logTelemetry(task.category, "${task.code}_MANUAL_RETRY", "Manually retrying ${task.description}")
            executeTask(task)
        }
        return tasks.size
    }

    /** Cancels all in-flight recovery jobs and clears queued retries (e.g. during logout/teardown). */
    fun cancelPendingTasks(
        clearExhausted: Boolean = false,
        excludeJob: Job? = null,
    ) {
        val jobsToCancel =
            synchronized(retryLock) {
                retryQueue.clear()
                runningTaskIds.clear()
                if (clearExhausted) {
                    exhaustedQueue.clear()
                    _exhaustedTasks.value = emptyList()
                }
                _isRetrying.value = false
                val jobs = activeJobs.filter { it != excludeJob }
                activeJobs.removeAll(jobs.toSet())
                jobs
            }
        jobsToCancel.forEach { it.cancel() }
    }

    fun clearExhaustedTasks() {
        synchronized(retryLock) {
            exhaustedQueue.clear()
            _exhaustedTasks.value = emptyList()
        }
    }

    fun clearActiveError() {
        _activeError.value = null
    }

    fun clearTelemetry() {
        _telemetryLogs.value = emptyList()
    }
}
