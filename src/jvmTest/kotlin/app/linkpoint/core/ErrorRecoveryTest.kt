package app.linkpoint.core

import app.linkpoint.core.net.BasicNetworkMonitor
import app.linkpoint.core.net.ErrorRecoveryManager
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class ErrorRecoveryTest {
    @Test
    fun testTelemetrySanitization() {
        val raw =
            mapOf(
                "username" to "ResidentOne",
                "password" to "Secret123",
                "token" to "auth-token-xyz",
                "mfaHash" to "hash-value",
                "publicVal" to "hello",
            )

        val sanitized = ErrorRecoveryManager.sanitizeMap(raw)

        assertEquals("ResidentOne", sanitized["username"])
        assertEquals("[REDACTED]", sanitized["password"])
        assertEquals("[REDACTED]", sanitized["token"])
        assertEquals("[REDACTED]", sanitized["mfaHash"])
        assertEquals("hello", sanitized["publicVal"])
    }

    @Test
    fun testNetworkStatusLogging() =
        runTest {
            val monitor = BasicNetworkMonitor(true)
            val manager = ErrorRecoveryManager(monitor, backgroundScope)

            assertTrue(manager.isOnline.value)

            manager.setOnlineStatus(false)
            testScheduler.advanceUntilIdle()
            assertFalse(manager.isOnline.value)
            val logs = manager.telemetryLogs.value
            assertTrue("Expected NET_DISCONNECTED log, got: $logs", logs.any { it.code == "NET_DISCONNECTED" })

            manager.setOnlineStatus(true)
            testScheduler.advanceUntilIdle()
            assertTrue(manager.isOnline.value)
            assertTrue("Expected NET_RESTORED log", manager.telemetryLogs.value.any { it.code == "NET_RESTORED" })
        }

    @Test
    fun testExponentialBackoffAndMaxRetriesExhaustion() =
        runTest {
            val monitor = BasicNetworkMonitor(true)
            val manager = ErrorRecoveryManager(monitor, backgroundScope)
            val attempts = AtomicInteger(0)

            manager.enqueueRetry("api", "FAIL_OP", "Always failing task", maxRetries = 3) {
                attempts.incrementAndGet()
                throw RuntimeException("Backend failure")
            }

            testScheduler.advanceUntilIdle()
            println("ATTEMPTS RESULT: ${attempts.get()}")
            assertEquals(3, attempts.get())
            val activeError = manager.activeError.value
            assertNotNull(activeError)
            assertEquals("FAIL_OP", activeError?.code)
            assertEquals(3, activeError?.attempts)
        }

    @Test
    fun testAutoRecoveryOnNetworkRestored() =
        runTest {
            val monitor = BasicNetworkMonitor(false)
            val manager = ErrorRecoveryManager(monitor, backgroundScope)

            val executed = AtomicInteger(0)
            manager.enqueueRetry("net", "SYNC_DATA", "Syncing chat history") {
                executed.incrementAndGet()
            }

            testScheduler.advanceUntilIdle()
            assertEquals(0, executed.get())

            // Reconnect network
            manager.setOnlineStatus(true)
            testScheduler.advanceUntilIdle()

            assertEquals(1, executed.get())
        }

    @Test
    fun testRespectsCallerProvidedMaxRetriesAboveThree() =
        runTest {
            val monitor = BasicNetworkMonitor(true)
            val manager = ErrorRecoveryManager(monitor, backgroundScope)
            val attempts = AtomicInteger(0)

            manager.enqueueRetry("api", "FIVE_TRY_OP", "Five retry operation", maxRetries = 5) {
                attempts.incrementAndGet()
                throw RuntimeException("Temporary outage")
            }

            testScheduler.advanceUntilIdle()
            assertEquals(5, attempts.get())
            assertEquals(5, manager.activeError.value?.attempts)
        }

    @Test
    fun testRethrowsCancellationExceptionWithoutCountingFailure() =
        runTest {
            val monitor = BasicNetworkMonitor(true)
            val manager = ErrorRecoveryManager(monitor, backgroundScope)
            val attempts = AtomicInteger(0)

            var caughtCancellation = false
            try {
                manager.enqueueRetry("api", "CANCEL_OP", "Cancelled task", maxRetries = 3) {
                    attempts.incrementAndGet()
                    throw kotlinx.coroutines.CancellationException("cancelled by caller")
                }
            } catch (_: kotlinx.coroutines.CancellationException) {
                caughtCancellation = true
            }

            assertTrue("Expected CancellationException to be rethrown", caughtCancellation)
            assertEquals(1, attempts.get())
            assertNull(manager.activeError.value)
            assertTrue(manager.exhaustedTasks.value.isEmpty())
        }

    @Test
    fun testExhaustedTaskIncludesSanitizedMessageAndSupportsManualRetry() =
        runTest {
            val monitor = BasicNetworkMonitor(true)
            val manager = ErrorRecoveryManager(monitor, backgroundScope)
            val attempts = AtomicInteger(0)
            var shouldFail = true

            manager.enqueueRetry("caps", "CAPS_FETCH", "Refetch capabilities", maxRetries = 2) {
                attempts.incrementAndGet()
                if (shouldFail) {
                    throw RuntimeException("HTTP 503 for token=super-secret-123 password=my-pass")
                }
            }

            testScheduler.advanceUntilIdle()
            assertEquals(2, attempts.get())

            val error = manager.activeError.value
            assertNotNull(error)
            assertTrue(
                "Expected sanitized cause in message, got: ${error!!.message}",
                error.message.contains("HTTP 503"),
            )
            assertFalse("Secret token must be redacted", error.message.contains("super-secret-123"))
            assertFalse("Password must be redacted", error.message.contains("my-pass"))
            assertTrue("Expected [REDACTED] marker", error.message.contains("[REDACTED]"))

            val deadLetter = manager.exhaustedTasks.value
            assertEquals(1, deadLetter.size)
            assertEquals("CAPS_FETCH", deadLetter.first().code)

            // Now allow the operation to succeed and manually retry the exhausted task
            shouldFail = false
            val retried = manager.retryExhaustedTask(deadLetter.first().id)
            testScheduler.advanceUntilIdle()

            assertTrue(retried)
            assertEquals(3, attempts.get())
            assertTrue(manager.exhaustedTasks.value.isEmpty())
            assertNull(manager.activeError.value)
        }

    @Test
    fun testOfflineMidRetryPausesInsteadOfBurningAttemptsAndResumesWhenOnline() =
        runTest {
            val monitor = BasicNetworkMonitor(true)
            val manager = ErrorRecoveryManager(monitor, backgroundScope)
            val attempts = AtomicInteger(0)

            manager.enqueueRetryAsync("caps", "HANDOFF_OP", "Network handoff task", maxRetries = 3) {
                val attempt = attempts.incrementAndGet()
                if (attempt == 1) {
                    monitor.setOnlineStatus(false)
                    throw RuntimeException("Socket reset during Wi-Fi drop")
                }
            }

            runCurrent()
            // Only 1 attempt should have been consumed; remaining attempts pause while offline
            assertEquals(1, attempts.get())
            assertFalse(manager.isOnline.value)
            assertNull(manager.activeError.value)
            assertTrue(manager.exhaustedTasks.value.isEmpty())

            // Restore connectivity: queued task resumes and succeeds on attempt 2
            monitor.setOnlineStatus(true)
            runCurrent()
            assertEquals(2, attempts.get())
            assertTrue(manager.isOnline.value)
            assertNull(manager.activeError.value)
            assertTrue(manager.exhaustedTasks.value.isEmpty())
        }
}
