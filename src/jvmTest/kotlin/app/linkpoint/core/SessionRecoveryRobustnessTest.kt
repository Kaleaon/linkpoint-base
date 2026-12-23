package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.login.LoginResult
import app.linkpoint.core.model.ConnectionState
import app.linkpoint.core.model.RecoveryPhase
import app.linkpoint.core.model.ViewerNotice
import app.linkpoint.core.net.BasicNetworkMonitor
import app.linkpoint.core.net.ErrorRecoveryManager
import app.linkpoint.core.net.HttpResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Session recovery robustness tests (event-queue cap refetch, exhaustion, offline pause, logout cancellation). */
class SessionRecoveryRobustnessTest {
    private val loopback = byteArrayOf(127, 0, 0, 1)
    private val noHttp = FakeHttp { _, _ -> HttpResponse(404, ByteArray(0)) }

    private fun login(
        port: Int,
        agent: Uuid,
        seed: String = "",
    ) = LoginResult(
        agentId = agent.toString(),
        sessionId = Uuid.random().toString(),
        secureSessionId = "",
        circuitCode = 99,
        simIp = "127.0.0.1",
        simPort = port,
        seedCapability = seed,
        firstName = "Test",
        lastName = "Resident",
        regionX = 256000,
        regionY = 256256,
        message = "",
        buddies = emptyList(),
        inventoryRootId = null,
        mfaHash = null,
        raw = emptyMap(),
    )

    private fun llsdOk(value: Any) = HttpResponse(200, Llsd.toXml(value).toByteArray())

    private fun teleportFinishEvent(port: Int) =
        mapOf(
            "message" to "TeleportFinish",
            "body" to
                mapOf(
                    "Info" to listOf(mapOf("SimIP" to loopback, "SimPort" to port, "SeedCapability" to "")),
                ),
        )

    private suspend fun <T> eventually(
        timeoutMs: Long = 8000,
        f: () -> T?,
    ): T {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            f()?.let { return it }
            delay(25)
        }
        throw AssertionError("timed out after ${timeoutMs}ms")
    }

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private fun collectNotices(
        s: ViewerSession,
        sc: CoroutineScope,
    ): CopyOnWriteArrayList<ViewerNotice> {
        val list = CopyOnWriteArrayList<ViewerNotice>()
        sc.launch(start = CoroutineStart.UNDISPATCHED) { s.notices.collect { list += it } }
        return list
    }

    @Test
    fun eventQueue404RefetchesCapsAndDeliversSubsequentTeleportFinish() =
        runBlocking {
            FakeSim("Origin").use { origin ->
                FakeSim("Destination").use { dest ->
                    val sc = scope()
                    val seedCalls = AtomicInteger(0)
                    val newQueueEvents = ConcurrentLinkedQueue<Map<String, Any?>>()
                    val http =
                        FakeHttp { url, _ ->
                            when {
                                url.endsWith("/seed") -> {
                                    val eqUrl =
                                        if (seedCalls.incrementAndGet() == 1) {
                                            "http://caps.test/eq-old"
                                        } else {
                                            "http://caps.test/eq-new"
                                        }
                                    llsdOk(mapOf("EventQueueGet" to eqUrl))
                                }
                                url.endsWith("/eq-old") -> HttpResponse(404, ByteArray(0))
                                url.endsWith("/eq-new") ->
                                    newQueueEvents.poll()?.let { llsdOk(mapOf("id" to 1, "events" to listOf(it))) }
                                        ?: run {
                                            Thread.sleep(25)
                                            HttpResponse(499, ByteArray(0))
                                        }
                                else -> HttpResponse(404, ByteArray(0))
                            }
                        }
                    val monitor = BasicNetworkMonitor(true)
                    val recovery = ErrorRecoveryManager(monitor, sc, baseBackoffMs = 50, maxBackoffMs = 100)
                    val s = ViewerSession(http, sc, networkMonitor = monitor, errorRecoveryManager = recovery)
                    s.connect(login(origin.socket.localPort, origin.agent, "http://caps.test/seed"))
                    eventually { s.region.value?.takeIf { it.name == "Origin" } }

                    // Wait for the 404 on /eq-old to trigger a seed refetch and switch to /eq-new
                    eventually { seedCalls.get().takeIf { it >= 2 } }
                    eventually { s.recoveryState.value.takeIf { it.phase == RecoveryPhase.RECOVERED } }
                    assertEquals(ConnectionState.CONNECTED, s.state.value)

                    // Deliver a TeleportFinish over the recovered event queue
                    newQueueEvents.add(teleportFinishEvent(dest.socket.localPort))
                    eventually { s.region.value?.takeIf { it.name == "Destination" } }
                    assertEquals(ConnectionState.CONNECTED, s.state.value)
                    s.logout()
                    sc.cancel()
                }
            }
        }

    @Test
    fun eventQueueRefetchExhaustionDisconnectsWithSanitizedReasonAndClosesCircuit() =
        runBlocking {
            FakeSim("Testville").use { sim ->
                val sc = scope()
                val seedCalls = AtomicInteger(0)
                val http =
                    FakeHttp { url, _ ->
                        when {
                            url.endsWith("/seed") -> {
                                if (seedCalls.incrementAndGet() == 1) {
                                    llsdOk(mapOf("EventQueueGet" to "http://caps.test/eq"))
                                } else {
                                    throw IOException("Upstream error token=top-secret-token")
                                }
                            }
                            url.endsWith("/eq") -> HttpResponse(404, ByteArray(0))
                            else -> HttpResponse(404, ByteArray(0))
                        }
                    }
                val monitor = BasicNetworkMonitor(true)
                val recovery = ErrorRecoveryManager(monitor, sc, baseBackoffMs = 50, maxBackoffMs = 100)
                val s = ViewerSession(http, sc, networkMonitor = monitor, errorRecoveryManager = recovery)
                val notices = collectNotices(s, sc)
                s.connect(login(sim.socket.localPort, sim.agent, "http://caps.test/seed"))

                val disconnected = eventually { notices.filterIsInstance<ViewerNotice.Disconnected>().firstOrNull() }
                assertEquals(ConnectionState.DISCONNECTED, s.state.value)
                assertNull(s.currentCircuit)
                assertEquals(RecoveryPhase.FAILED, s.recoveryState.value.phase)
                assertTrue(s.recoveryState.value.canRetry)
                assertFalse(
                    "Secret token must be redacted from disconnect notice",
                    disconnected.reason.contains("top-secret-token"),
                )
                assertTrue(
                    "Expected sanitized failure reason in notice: ${disconnected.reason}",
                    disconnected.reason.contains("[REDACTED]"),
                )
                sc.cancel()
            }
        }

    @Test
    fun offlineNetworkMonitorPausesRecoveryUntilConnectivityReturns() =
        runBlocking {
            FakeSim("Testville").use { sim ->
                val sc = scope()
                val monitor = BasicNetworkMonitor(true)
                val recovery = ErrorRecoveryManager(monitor, sc, baseBackoffMs = 50, maxBackoffMs = 100)
                val seedCalls = AtomicInteger(0)
                val eqNewPolled = AtomicBoolean(false)
                val http =
                    FakeHttp { url, body ->
                        when {
                            url.endsWith("/seed") && body.contains("EventQueueGet") -> {
                                val eqUrl =
                                    if (seedCalls.incrementAndGet() == 1) {
                                        "http://caps.test/eq-old"
                                    } else {
                                        "http://caps.test/eq-new"
                                    }
                                llsdOk(mapOf("EventQueueGet" to eqUrl))
                            }
                            url.endsWith("/seed") -> llsdOk(emptyMap<String, Any?>())
                            url.endsWith("/eq-old") -> {
                                // Go offline right as the event queue expires
                                monitor.setOnlineStatus(false)
                                HttpResponse(404, ByteArray(0))
                            }
                            url.endsWith("/eq-new") -> {
                                eqNewPolled.set(true)
                                Thread.sleep(25)
                                HttpResponse(499, ByteArray(0))
                            }
                            else -> HttpResponse(404, ByteArray(0))
                        }
                    }
                val s = ViewerSession(http, sc, networkMonitor = monitor, errorRecoveryManager = recovery)
                s.connect(login(sim.socket.localPort, sim.agent, "http://caps.test/seed"))

                eventually { s.state.value.takeIf { it == ConnectionState.RECOVERING } }
                delay(250)
                // Still offline: seed refetch must not have burned retries yet
                assertEquals(1, seedCalls.get())
                assertEquals(ConnectionState.RECOVERING, s.state.value)

                // Bring network back online: queued recovery resumes and restores session
                monitor.setOnlineStatus(true)
                eventually { eqNewPolled.get().takeIf { it } }
                eventually { s.state.value.takeIf { it == ConnectionState.CONNECTED } }
                assertEquals(RecoveryPhase.RECOVERED, s.recoveryState.value.phase)
                s.logout()
                sc.cancel()
            }
        }

    @Test
    fun intentionalLogoutCancelsActiveRecoveryImmediately() =
        runBlocking {
            val sim = FakeSim()
            val sc = scope()
            val monitor = BasicNetworkMonitor(true)
            val recovery = ErrorRecoveryManager(monitor, sc, baseBackoffMs = 500, maxBackoffMs = 1000)
            val s =
                ViewerSession(
                    noHttp,
                    sc,
                    silenceTimeoutMs = 300,
                    watchdogIntervalMs = 80,
                    networkMonitor = monitor,
                    errorRecoveryManager = recovery,
                )
            s.connect(login(sim.socket.localPort, sim.agent))
            sim.close()

            // Wait until watchdog starts bounded circuit recovery
            eventually { s.state.value.takeIf { it == ConnectionState.RECOVERING } }

            // Intentional logout must cancel recovery immediately and stay disconnected
            val logoutStart = System.currentTimeMillis()
            s.logout()
            val elapsed = System.currentTimeMillis() - logoutStart
            assertTrue("Expected immediate logout during recovery, took ${elapsed}ms", elapsed < 2_000)
            assertEquals(ConnectionState.DISCONNECTED, s.state.value)
            assertEquals(RecoveryPhase.IDLE, s.recoveryState.value.phase)
            assertFalse(recovery.isRetrying.value)
            assertTrue(recovery.exhaustedTasks.value.isEmpty())
            sc.cancel()
        }
}
