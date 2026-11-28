# UDP socket seam — decision and migration plan

*WORK-QUEUE item 2. Design drafted 2026-11-28 by
goal:linkpoint-viewer-for-apple-platforms-continual-development
(session 200); landed 2026-11-28 (session 202) once seam #1's Wire
chunk had settled in the shared tree (remote `dc357fc8`, local
`e51b949`, tree `32720dc8`), with item 2 marked IN PROGRESS in
docs/WORK-QUEUE.md. Audit re-verified against that tree before
landing; all claims below held.*

## Decision

**A plain `interface UdpSocket` in commonMain + an `expect fun
createUdpSocket(): UdpSocket`, with one actual per platform family.**
Circuit takes the socket by injection (constructor parameter, built by
its factory) and keeps all reliability logic in common code. No Ktor,
no expect/actual class.

Why interface + factory, not expect/actual class:

- Construction differs per family in ways a shared constructor
  signature cannot express: JVM creates an unbound DatagramSocket then
  connects; POSIX needs socket() + getaddrinfo() + bind() + connect()
  (or connect-triggered implicit bind); WinSock needs WSAStartup once
  per process before any socket call. A factory function hides all of
  it; the interface is the contract.
- The interface is mockable: commonTest can drive Circuit's logic with
  a fake socket (loopback tests cannot run in this sandbox — standing
  fact), which is the only way the reliability logic ever gets a common
  test.
- It follows the base's founding seam shape (Platform.kt docstring:
  expect declaration in commonMain, one actual per platform family —
  here the expect is the factory function).

Rejected:

- expect/actual class UdpSocket — constructor parity problem above;
  actual-class members cannot differ in signature per target without
  workarounds Kotlin does not have.
- Ktor network sockets — a whole dependency for one seam; Ktor's UDP
  API needs the same endpoint/timeout semantics, and its native
  transport is POSIX/WinSock under the hood. The hand-rolled surface
  is ~60 lines and keeps the base dependency-free. (Ktor stays on the
  table for seam #3 HTTP, where the queue names it.)
- Keeping Circuit in jvmMain behind a JVM-only interface — defeats the
  seam's purpose; Circuit is the transport and must become common.

## Audit — the complete socket surface (2026-11-28, tree at dc357fc8)

Main code: exactly **one** file touches java.net sockets:
`src/jvmMain/kotlin/app/linkpoint/core/net/Circuit.kt`.

- `import java.net.{DatagramPacket, DatagramSocket, InetAddress,
  InetSocketAddress}` (lines 3–6).
- `private val socket = DatagramSocket().apply { soTimeout = 500 }`
  (line 33) — ephemeral local port; 500 ms receive timeout.
- `socket.send(DatagramPacket(bytes, bytes.size, remote))` in
  `transmit()` — remote is an InetSocketAddress; IOException swallowed
  (resend logic covers reliable messages).
- `socket.receive(DatagramPacket(buf, buf.size))` in `receiveLoop()` —
  buf is a reused 2048-byte array; SocketTimeoutException → continue;
  other IOException → continue unless closed.
- Source filter: `dp.address != remote.address || dp.port !=
  remote.port` → drop. `dp.length` is the actual byte count;
  `PacketCodec.decode(buf, dp.length)`.
- `val localPort: Int get() = socket.localPort` (line 50) — exposed as
  Circuit.localPort; read by jvmTest to aim fake sims at the circuit
  (SessionTest:161,179; SessionRobustnessTest:251,259,281,292,299).
- `socket.close()` in `close()`.
- Companion `Circuit.to(scope, host, port)` — `InetAddress.getByName
  (host)` (DNS) + InetSocketAddress.
- Also in Circuit — **not** this seam, noted for sequencing:
  ConcurrentHashMap, AtomicInteger, Collections.synchronizedList,
  LinkedHashSet, @Volatile, System.currentTimeMillis() — seams 7 (time)
  + 8 (concurrency). Circuit moves to commonMain only when 2+7+8 land.
- `ViewerSession.kt:14` imports InetSocketAddress (only to pass an
  endpoint to Circuit; goes away with the seam) and constructs via the
  injectable `circuitFactory` (line 42) — the injection point already
  exists.
- `UdpInventoryDataSource` (commonMain) speaks through the circuit
  interface, not sockets — unaffected.
- Test code (jvmTest, JVM-only harness, stays): SessionTest,
  SessionRobustnessTest, MockGrid. MockGrid binds its own DatagramSocket
  on the sim port — it IS the peer side and never migrates.

## The contract (commonMain — sketch; code lands in the enabling chunk)

```kotlin
package app.linkpoint.core.net

/** One received datagram: bytes read into the caller's buffer + sender. */
class ReceivedDatagram(val length: Int, val senderHost: String, val senderPort: Int)

interface UdpSocket {
    /** Ephemeral local port assigned by the OS; -1 before connect(). */
    val localPort: Int
    /** Resolved peer, as an IP literal, after connect(); "" before. */
    val remoteHost: String
    val remotePort: Int
    /** Resolve host, bind an ephemeral local port, connect to the peer. Call once. */
    fun connect(host: String, port: Int)
    /** Send to the connected peer. Returns false on failure (caller ignores, as today). */
    fun send(bytes: ByteArray): Boolean
    /** Blocking receive into [buffer]; null on timeout or error (loop continues unless closed). */
    fun receive(buffer: ByteArray): ReceivedDatagram?
    fun close()
}

/** Platform factory: JVM -> DatagramSocket wrapper; native -> POSIX/WinSock. */
expect fun createUdpSocket(): UdpSocket
```

Design points, each traced to an audited behaviour:

1. Sender in the receive result — preserves Circuit's source filter
   verbatim. The filter compares against the **resolved** peer
   (remoteHost), not the typed host string: a hostname typed as
   "sim.example.com" resolves to 1.2.3.4, and the datagram's sender
   arrives as 1.2.3.4 — comparing against the typed string would drop
   every packet. JVM actual: `socket.inetAddress.hostAddress` after
   connect; POSIX: inet_ntop of the connected sockaddr. This is the
   one subtle behaviour the seam must not get wrong.
2. `send` returns Boolean, `receive` returns null on timeout/error —
   common code has no java.io.IOException. Circuit's current
   swallow/continue behaviour maps 1:1.
3. `localPort` valid after connect() — tests read it after constructing
   a Circuit; Circuit's factory connects in the constructor path, so
   the value is ready when the constructor returns. POSIX: bind(fd,
   port 0) then getsockname; a connected socket's local port reads the
   same way.
4. Timeout 500 ms and the 2048-byte buffer stay named constants in
   Circuit — the seam changes the socket, not the tuning.
5. IPv4/IPv6: resolve AF_UNSPEC, first result (JVM getByName does the
   same). Never hard-code AF_INET — SL sims are IPv4 today; the seam
   must not bake that in.
6. Connected sockets: JVM DatagramSocket.connect() and POSIX connect()
   both make the kernel filter by peer — the application-level filter
   stays anyway (defence in depth + parity if a platform's connect
   semantics differ).
7. Threading: receiveLoop blocks on recv; it runs on the scope Circuit
   is given (Dispatchers.IO on JVM today). The iOS/macOS shell must hand
   Circuit a background dispatcher and never run start() on the main
   thread; the native actual must not assume a particular thread.
   Dispatchers.IO's exact Native behaviour is an enabling-chunk
   verification point.
8. No DNS on the send path: connect() resolves once; send() never
   resolves. Per-packet resolution would be a performance and behaviour
   regression.

## Platform actuals

- JVM: thin wrapper over DatagramSocket — constructor creates the
  unbound socket, soTimeout=500; connect(host, port) → getByName +
  connect(); send → try send, IOException → false; receive → try
  receive, SocketTimeoutException → null, other IOException → null;
  localPort → socket.localPort; remoteHost →
  socket.inetAddress.hostAddress; close → socket.close().
- POSIX (Apple + Linux): nativeMain or a posixMain intermediate set (to
  be declared in build.gradle.kts if the default hierarchy has none —
  the enabling chunk verifies): socket(AF_UNSPEC, SOCK_DGRAM, 0) via
  getaddrinfo; setsockopt SO_RCVTIMEO 500 ms; bind port 0; connect;
  sendto/recvfrom; getsockname for localPort; inet_ntop for
  remoteHost/senderHost; EAGAIN/EWOULDBLOCK → null. Via
  kotlinx.cinterop platform.posix.
- WinSock (mingwX64): same shape via WinSock2 interop (WSAStartup once
  — process-level, idempotent guard; socket/sendto/recvfrom/
  closesocket; SO_RCVTIMEO is a DWORD of milliseconds, unlike POSIX
  timeval). Lives in mingwMain (default hierarchy) or its own set —
  enabling chunk verifies.
- First native proof (Nov 28, 2026, Android-side session):
  Kotlin/Native 2.4.21 standalone compiled the shared sources for
  mingwX64 + linuxX64 into a self-checking tester; Linux green
  in-sandbox, Windows green on Joe's PC (ALL CHECKS PASSED). That proves
  nativeMain compiles for mingw/linux — the actuals' home is real, not
  assumed. Apple targets and full library artifacts remain unverified.

## Open points for the enabling chunk (do not guess)

1. androidTarget actual placement: no androidMain source set exists
   today and PlatformJvm.kt lives in jvmMain — verify which set the
   android target resolves platformName() (and the socket actual) from;
   add the missing actual if the target is uncompilable. (The native
   tester covered mingw/linux only.)
2. Confirm the default hierarchy template provides the intermediate
   sets the actuals need (nativeMain is proven by PlatformNative.kt
   compiling for mingw/linux; appleMain/linuxMain/mingwMain/posixMain
   need the same confirmation at implementation time).
3. Dispatchers.IO behaviour on Kotlin/Native for the receive/
   maintenance loops.
4. WinSock WSAStartup ownership: who calls it once (base init vs
   shell) — decide in the enabling chunk, not here.

## Migration plan (later sessions, one bounded chunk each)

1. Enabling chunk: interface + ReceivedDatagram + expect factory in
   commonMain; jvmActual; commonTest fake UdpSocket proving the
   contract shape (send/receive/timeout/localPort semantics against the
   fake); JVM compile via standalone kotlinc 2.4.21 + JDK 21. No Circuit
   changes yet. (Live-socket tests cannot run in the sandbox — standing
   rule; they run on an unrestricted machine.)
2. Circuit takes an injected UdpSocket (constructor param;
   Circuit.to builds it via createUdpSocket() + connect());
   ViewerSession.circuitFactory unchanged in shape; jvmTest call sites
   updated (SessionTest:161,179; SessionRobustnessTest:251,281,292 —
   construct via the factory/helper instead of InetSocketAddress);
   jvmTest green on the non-socket classes.
3. POSIX actual (Apple + Linux) in the native set; WinSock actual in
   mingwMain. Compile check on a real Kotlin/Native toolchain; Apple
   targets still labelled unverified until they run.
   DONE (Apple-side session 207, 2026-11-28): `src/posixMain/.../
   UdpSocketPosix.kt` + `src/mingwMain/.../UdpSocketWinSock.kt` +
   `build.gradle.kts` posixMain intermediate set (appleMain/linuxMain
   depend on it; mingwMain stays on nativeMain). Verified: linuxX64
   klib + tester program built with kotlinc-native 2.4.21, tester
   11/11 checks passed on loopback (500 ms timeout measured 509 ms,
   localhost resolves to ::1); mingwX64 klib built clean (compile-only
   proof, cannot run on Linux); JVM main compile 0 errors, non-socket
   JUnit 122/122 OK. Apple targets UNVERIFIED-ON-APPLE. Push deferred
   to the next session: AV-5 work was uncommitted in the shared tree
   when this chunk verified (see session note).
4. Circuit → commonMain once seams 7 (Clock) + 8 (concurrency) land;
   the socket seam is then fully consumed.
5. First Apple-target compile on a real toolchain machine (macOS) —
   unverified until then.

Wire behaviour unchanged throughout: PacketCodec untouched; sequence/
ack/resend logic, 500 ms timeout, 2048-byte buffer all preserved.
Nothing in this item touches the wire vectors.

## Verification of this chunk (the design landing)

- Audit claims verified by grep/read against the 2026-11-28 tree at
  remote `dc357fc8` (local `e51b949`, same tree `32720dc8`):
  DatagramSocket in main code only in Circuit.kt (1 file);
  InetSocketAddress only in Circuit.kt + ViewerSession.kt:14; localPort
  consumers listed from grep; ViewerSession.circuitFactory at line 42;
  UdpInventoryDataSource takes the circuit, not a socket.
- No code changed by this chunk; no tests to run; the design lands
  with the WORK-QUEUE item-2 claim in this commit.
- Apple-side status UNVERIFIED-ON-APPLE throughout.
