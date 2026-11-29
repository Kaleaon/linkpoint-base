# HTTP seam — decision and migration plan

LANDED 2026-11-28 (Apple goal, session 213) as `docs/HTTP-SEAM-DESIGN.md`,
claimed as WORK-QUEUE item 3. Drafted in session 208; audit re-verified
against the tree at local HEAD `1171b93` (remote `53faf50`, same tree
`8e231295` — AV-6 landed and pushed by the Android-side session at
22:16:45 UTC). The HTTP landing had been deferred four times (sessions
209–212) while the shared tree held uncommitted AV-6 work; the tree is
clean now and the remote tree matches local, so the claim + landing went
ahead in this session. Body verbatim from the session 208 draft except
this header and the verification section.

## Decision

The HTTP seam is already half-built by accident, and the design follows
the shape the code already has — the same expect/actual shape as the UDP
seam (item 2, `docs/UDP-SEAM-DESIGN.md`):

- `Http` + `HttpResponse` move from `src/jvmMain/.../net/Http.kt` to
  `commonMain`, **verbatim**. The interface uses only common types
  (`String`, `ByteArray`, `Map<String, String>`, `suspend`, default
  arguments) — nothing in it is JVM-specific. `HttpResponse.text`
  (`Charsets.UTF_8`) is common-safe.
- `UrlConnectionHttp` stays in `jvmMain` as the JVM/Android actual: it is
  the only `java.net` use in main code besides the UDP seam's files, and
  its own file comment records why it exists ("available on every Android
  version without extra dependencies").
- One `expect fun createHttp(): Http` in `commonMain`, one actual per
  platform family, for the platform edge (app entry / session factory).
  All in-core consumers already take `Http` by constructor injection, so
  no consumer rewiring is needed — the seam is the interface, and it
  already exists.
- **No Ktor.** Considered and set aside: the core's `commonMain`
  dependencies today are only JetBrains libraries
  (kotlinx-coroutines-core 1.10.2, kotlinx-serialization-core/json 1.8.1).
  Ktor would add a third-party client + one engine per platform (Darwin,
  OkHttp, CIO) and a versioning commitment for a surface that is 54 lines
  on JVM today. Per-platform actuals stay small and dependency-free.
  Revisit only if a native actual proves harder than the sketch below.
- HTTP-related failure throws migrate to a common exception type (new
  `HttpException` in `commonMain`, carrying the status where known) as
  each consumer moves. `java.io.IOException` throws that are NOT about
  HTTP (handshake timeout, region lookup in `ViewerSession`) stay JVM
  until their files move — they are not this seam's business.

## Audit — the complete HTTP surface (2026-11-28, tree at 92c2a1b)

`java.net` in main code (excluding tests): exactly four files.

| File | Use | Seam |
| --- | --- | --- |
| `net/Http.kt` (54 lines) | `HttpURLConnection`, `java.net.URL` — `UrlConnectionHttp` only | **This seam (#3)** |
| `net/UdpSocketJvm.kt` | `DatagramSocket`/`DatagramPacket`/`SocketTimeoutException` | #2 (step 3 done) |
| `net/Circuit.kt` | `InetAddress`, `InetSocketAddress` (resolve in `Circuit.to`) | #2 (step 3 done; `Circuit` moves when 7+8 land) |
| `core/ViewerSession.kt:14` | `InetSocketAddress` (MockGrid-adjacent? verify at move time) | #2 |
| `tools/Contacts.kt:3,59` | `java.net.URI` — parsing a URI out of pasted text | #9, NOT this seam |

The `Http` interface's consumers — every one already injects it, none
constructs it:

- `ViewerSession(http, scope, ...)` — session root; also owns the
  `circuitFactory` default (`Circuit.to`).
- `Caps.fetch(http, seedUrl)` + `EventQueue(http, url)` (`net/Caps.kt`).
- `LoginClient.login(http, req)` (`login/Login.kt:162`).
- `AssetFetcher`, `AnimationFetcher` (`scene/`), `SoundFetcher`
  (`audio/`), `TextureData` (`image/`), `CentralBake`, `BakeController`
  (`scene/`), `VoiceSignaling`, `VoiceController` (`voice/`).
- 9 of the 11 import `app.linkpoint.core.net.Http`; `ViewerSession` and
  `Caps` are in the same package and need no import.
- `AisClient` (`commonMain/inventory/`) does NOT use `Http` — it takes a
  transport lambda (`OkHttpAisTransport`) and is already common. Do not
  unify it into this seam; it is a separate, already-common shape.
- Nothing in main code constructs `UrlConnectionHttp` — only tests do
  (`MockGridTest`, `MockGridSoundTest`, the `OpenSimLive*` tests, the
  `SecondLifeLiveTest`). The platform edge that constructs it for real
  use lives in Linkpoint-Android (confirm the construction site there
  before the enabling chunk — open point 1).

Tests: `FakeHttp` is defined per-file in `jvmTest` (`LoginTest.kt:12`,
package-level, shared by the voice tests via import; a second private
one in `AnimationPlayerTest.kt:167`; `DummyHttp` in
`TeleportSessionLifecycleTest.kt:13`). 8 jvmTest files import `Http` /
`HttpResponse`. The fake moves to `commonTest` with the interface, as
`FakeUdpSocket` did for seam #2.

`MockGrid` (`jvmTest/.../mock/MockGrid.kt`) serves HTTP via
`com.sun.net.httpserver.HttpServer` on ephemeral ports — test-only, stays
JVM, and stays excluded from sandbox runs under the standing no-live-
socket rule. Live HTTP verification goes against the OpenSim instance
(fixed ports TCP/UDP 9000), where the `OpenSimLive*` tests already use
`UrlConnectionHttp` against `127.0.0.1:9000`.

## The contract (commonMain — sketch; code lands in the enabling chunk)

```kotlin
class HttpResponse(val status: Int, val body: ByteArray) {
    val text: String get() = body.toString(Charsets.UTF_8)
    val ok: Boolean get() = status in 200..299
}

interface Http {
    suspend fun get(url: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 30_000): HttpResponse
    suspend fun post(url: String, body: ByteArray, contentType: String, headers: Map<String, String> = emptyMap(), timeoutMs: Int = 30_000): HttpResponse
}

expect fun createHttp(): Http
```

Behaviour the actuals must preserve (audited from `UrlConnectionHttp`
+ its callers — this is the contract, not a wish list):

- Only `http`/`https` URLs; anything else is rejected before sending.
- `timeoutMs` is BOTH the connect and the read timeout (today:
  `connectTimeout` = `readTimeout` = `timeoutMs`; default 30 s).
  `EventQueue` long-polls with 100 s — the timeout must be honoured per
  request, not per client.
- Redirects are followed (`instanceFollowRedirects = true` today) —
  caps/asset URLs redirect to CDNs.
- On status >= 400 the ERROR body is returned, not an empty body and
  not a thrown exception (today: `errorStream`); the status is the
  signal, `HttpResponse.ok` is `200..299`. Callers decide: `Caps`
  throws on `!ok`, `EventQueue` treats 404 as terminal and 499/502/504
  as "poll timed out, retry", asset fetchers throw `IOException`
  (→ `HttpException` after the move) on `!ok`.
- POST sends the body with the given `Content-Type`, defaulting to
  `application/octet-stream` when null; GET sends no body.
- Headers are set verbatim, including `Accept: application/llsd+xml`
  on caps posts. No client-added headers beyond the platform default.
- The client is stateless across calls (no cookies, no connection
  reuse contract) — `UrlConnectionHttp` disconnects per request today.
  An actual MAY reuse connections internally, but must not change
  observable behaviour (no cookie jar, no auth persistence).
- `HttpResponse.body` is the complete body as bytes; no streaming
  surface is needed — the largest bodies are textures/meshes/sounds
  fetched whole today, with per-fetcher size caps enforced by the
  CALLER (`SoundFetcher`'s `maxBytesPerSound`), not the client.

## Platform actuals

- **JVM/Android (`jvmMain`) — keep `UrlConnectionHttp` as-is**, renamed
  only if the enabling chunk wants the actual to read as the JVM
  `createHttp()` actual. `withContext(Dispatchers.IO)` stays — it is
  JVM-only code. Zero new dependencies, which is why this file exists.
- **Apple (`appleMain`, via the `posixMain` intermediate set where it
  fits — HTTP is not POSIX, so the actual lives in `appleMain` proper)
  — `NSURLSession`.** System framework, no bundling, ATS-compliant,
  HTTP/2, follows redirects by default. cinterop against Foundation;
  `NSURLSessionDataTask` with a semaphore-free suspend bridge (the
  UDP seam's native tester pattern — a self-checking native binary —
  applies here too: drive the actual against the local OpenSim
  instance, fixed port 9000). Per-request `timeoutIntervalForRequest`
  = `timeoutMs / 1000`; `timeoutIntervalForResource` must be longer
  than the 100 s event-queue poll. No background sessions — foreground
  data tasks only.
- **Linux (`linuxMain`) — libcurl via cinterop.** `CURLOPT_FOLLOWLOCATION`,
  `CURLOPT_TIMEOUT_MS` for both connect and transfer, error body read
  on >= 400. libcurl is the system library on the distros that run the
  Linux shell.
- **Windows (`mingwMain`) — WinHTTP (system, no bundling) preferred;
  libcurl bundled is the fallback.** Decide at the Windows actual
  chunk; do not guess now. Note the asymmetry that kills the "one C
  library everywhere" idea: **iOS ships no public system libcurl**,
  so libcurl cannot be the cross-native answer — Apple gets
  `NSURLSession`, the others get their own system client.
- **Dispatching on Native:** each actual owns its threading (the
  NSURLSession completion handler, libcurl's easy handle on a worker
  thread). `Dispatchers.IO` exists in kotlinx-coroutines-core on
  Native, but the actuals should not depend on its exact backing —
  record the choice in the actual chunk.

## Open points for the enabling chunk (do not guess)

1. **Who calls `createHttp()`?** Confirm the construction site in
   Linkpoint-Android (where `UrlConnectionHttp()` is passed into
   `ViewerSession` today) and mirror it for the Apple/macOS shells.
   If Android constructs it in app code, `createHttp()` is the
   multiplatform spelling of that one call site.
2. **Exception type.** `HttpException(message, status: Int?)` in
   `commonMain` is the proposal; the alternative is an expect/actual
   exception. Decide in the enabling chunk — but the migration must
   not change any message string the tests assert on (check
   `LoginTest` / `SessionRobustnessTest` for asserted messages first).
3. **Consumer move order is gated, not free.** Moving the interface
   does NOT move any consumer: `Caps`/`EventQueue` parse LLSD XML
   (`Llsd.kt` is `jvmMain`, `org.w3c.dom` — seam #4); `ViewerSession`
   needs seams 7+8; `Login` needs seam #4 (`XmlRpc.kt` is `jvmMain`).
   The enabling chunk moves the interface + factory + fake + contract
   tests only. Consumer moves follow their own gates.
4. **Timeout units.** `timeoutMs` is milliseconds everywhere in the
   interface; `NSURLSession` wants seconds (`TimeInterval`) and
   libcurl wants ms — the conversion lives inside each actual, never
   in the interface.
5. **EventQueue's 499/502/504 retry is caller logic**, not client
   behaviour — the actual must surface those statuses unchanged, never
   retry or map them.
6. **`Contacts.kt`'s `URI` is out of scope** (seam #9); do not fold a
   URI type into this seam.

## Migration plan (later sessions, one bounded chunk each)

1. **Enabling chunk:** move `Http` + `HttpResponse` to `commonMain`
   verbatim; add `expect fun createHttp()` + JVM actual (the existing
   `UrlConnectionHttp`); move `FakeHttp` to `commonTest` (one shared
   fake — delete the per-file duplicates); contract tests in
   `commonTest` mirroring `UdpSocketContractTest` (redirect? — needs a
   local server; fake-based contract only: timeouts default, `ok`
   range, `text` UTF-8, error-body passthrough). JVM suite stays green
   (non-socket 122/122 baseline).
2. **Common exception:** land `HttpException`; migrate the HTTP-related
   `IOException` throws in `Caps` only (the file that can move
   earliest); leave the rest for their files' own moves.
3. **Caps + EventQueue → commonMain**, once seam #4 (XML) lands —
   they need `Llsd.parseXml` common first.
4. **Login / AssetFetcher / AnimationFetcher / SoundFetcher /
   TextureData / CentralBake / BakeController / Voice* → commonMain**,
   each when its own gates clear (XML for login, nothing else for
   most asset fetchers — verify per file at move time).
5. **Apple actual:** `NSURLSession` in `appleMain`; verify with the
   native tester pattern against the local OpenSim instance
   (`http://127.0.0.1:9000/` login + a caps seed fetch). Apple-side
   proof stays UNVERIFIED-ON-APPLE until real Apple tooling runs it.
6. **Linux actual:** libcurl in `linuxMain`; same OpenSim verification.
7. **Windows actual:** WinHTTP (or libcurl) in `mingwMain`; verify on
   Joe's PC via the tester pattern, as the UDP seam did.
8. **`ViewerSession` → commonMain** last for this seam (needs 7+8);
   when it moves, the HTTP seam is done — every consumer common, one
   actual per platform family.

## Verification of this chunk (the landing)

- Audit re-verified by grep against the tree at local `1171b93`
  (remote `53faf50`, tree `8e231295`): `java.net` in main code is
  exactly the five files above (`Http.kt` 3 refs, `UdpSocketJvm.kt` 4,
  `Circuit.kt` 2, `ViewerSession.kt` 1, `Contacts.kt` 1); `Http.kt`
  still 54 lines; no main-code construction of `UrlConnectionHttp`;
  `Llsd.kt`/`XmlRpc.kt` confirmed `jvmMain` (seam #4 gate is real);
  no Ktor dependency in the build files.
- Collision check clean throughout: remote HEAD stayed `53faf50`
  (tree `8e231295` == local) until the push; newest tree mtime was
  `docs/WORK-QUEUE.md` at 22:16:29 UTC (the AV-6 claim commit), nothing
  modified inside this session window (started 22:30 UTC) — no live
  editing per R208.1.
- Design-only chunk: no code changed, no tests to run. Push via the
  Git Database API route; local commit recorded below on landing.

## Session rules added (session 208, kept with the design)

- **R208.1:** A file mtime inside the session window is live-edit
  evidence: `KeyframeMotionTest.kt` was modified at 15:08 CST, one
  minute into session 208 — treat the other side as actively editing
  and do not attempt any push or tree write, even if the remote HEAD
  condition holds. Re-check mtimes, not just `git status`, before
  deciding a push is safe.
- **R208.2:** A seam whose interface already exists in `jvmMain` with
  only common types moves verbatim to `commonMain` — audit the
  interface's imports, not the file's location, to decide. The enabling
  chunk moves the interface + factory + fake + contract tests only;
  consumer moves are gated on each consumer's own remaining JVM
  couplings (for HTTP: XML seam #4 gates `Caps`/`EventQueue`/`Login`).
  Record the gate in the design doc so a later session does not try to
  move consumers early.

## Landing — the design's steps 1–2 (2026-11-28, main session)

Landed at Joe's direction by the main session, on top of the seam-#5
landing (remote `1003b20f`). The claim was pushed first, per the queue
pattern (the item was claimed by the Apple goal for the design; the
implementation claim is the main session's).

- **Step 1 (enabling chunk), as designed.** `Http` + `HttpResponse`
  moved to `src/commonMain/.../net/Http.kt` verbatim (same package,
  same signatures, `text` still `body.toString(Charsets.UTF_8)`).
  `expect fun createHttp(): Http` sits beside them; the JVM actual in
  jvmMain returns the existing `UrlConnectionHttp`, whose body is
  byte-for-byte the pre-seam implementation — no scheme check, timeout,
  redirect, or error-stream behaviour changed. `FakeHttp` moved to
  commonTest as the one shared fake: same package
  (`app.linkpoint.core`), same constructor `(url, bodyText) ->
  HttpResponse`, same `requests` log — except the log is an ArrayList,
  not a CopyOnWriteArrayList (commonTest cannot name
  java.util.concurrent; tests drive the fake from one coroutine and
  read the log after the calls). The two per-file duplicates are
  deleted (AnimationPlayerTest's private fake — its two call sites and
  `urls` reads adapted to the shared shape; TeleportSessionLifecycleTest's
  DummyHttp — three construction sites). Contract tests:
  `HttpContractTest` in commonTest (9 tests, fake-based per the plan:
  ok range, UTF-8 text, error body returned as a value, default 30 s
  timeout, the 100 s per-request event-queue timeout, verbatim
  headers, POST body/content-type, GET sends no body, the shared
  fake's recording, `HttpException` shape) plus a jvmTest asserting
  `createHttp()` returns `UrlConnectionHttp`. The redirect case stays
  untested here — it needs a local server, and live-socket tests do
  not run in the sandbox.
- **Step 2 (common exception), as designed.** `HttpException(message,
  status: Int? = null)` in commonMain — open point 2 decided for the
  plain common class, not an expect/actual type. `Caps`' two status
  throws (`Caps.fetch`, `EventQueue.run`) migrated from
  `java.io.IOException` with message strings byte-identical
  ("Seed capability answered HTTP …", "Event queue answered HTTP …").
  Catch-site audit behind that call: `Caps.fetch` has exactly one
  caller (ViewerSession), which catches generic `Exception`;
  `EventQueue.run` catches `Exception` internally — no
  IOException-specific catch exists on either path, so JVM behaviour
  is unchanged. The other HTTP-related `IOException` throws (Login,
  ViewerSession's inventory fetch) stay for their files' own moves,
  per the plan.
- **Open point 1 resolved by audit:** Linkpoint-Android constructs
  `UrlConnectionHttp()` in app code (`ViewerHost.kt`) and passes it
  into the session — `createHttp()` is the multiplatform spelling of
  that one call site, as the design predicted.
- **Stopped at the design's own gate, exactly:** step 3 (Caps +
  EventQueue → commonMain) needs `Llsd.parseXml` common, which is
  seam #4 (XML); `Login.kt` likewise stays in jvmMain until #4.
  Nothing beyond step 2 was improvised.
- **Verification:** full non-socket suite once, with the standing
  exclusions (SessionTest, SessionRobustnessTest,
  UdpSocketContractTest, RegionSwitchTest, SoundProtocolTest,
  RadarTest, MockGridTest, MockGridSoundTest, SocialTest): OK
  (407 tests) — the 397 baseline + 10 new. The known
  TeleportSessionLifecycleTest timing flake did not fire.
- **Consumer audit:** every `Http` consumer (ViewerSession, Caps,
  EventQueue, LoginClient, AssetFetcher, AnimationFetcher,
  SoundFetcher, TextureData, CentralBake, BakeController,
  VoiceSignaling, VoiceController) still injects the interface and
  compiles unchanged; nothing in main code constructs
  `UrlConnectionHttp` (tests and the Android shell do). Native-target
  compilation of the new common code is JVM-verified only —
  UNVERIFIED-ON-APPLE until a real Kotlin/Native toolchain runs it.

## Landing — the design's step 3 (2026-11-28, main session)

Landed at Joe's direction by the main session, on top of the seam-#4
enabling chunk (remote `f0988543`). The claim was pushed first, per
the queue pattern; this chunk is simultaneously seam #4's step 2 —
both designs sequence `Caps` + `EventQueue` here, and both gates
(seam #3 steps 1–2, seam #4's enabling chunk) had cleared.

- **The move is a pure file move.** `Caps.kt` (`Caps`, `SimEvent`,
  `EventQueue`) went from `jvmMain` to `commonMain` with content
  byte-identical — no edit was needed. Dependency audit behind that:
  the file's imports are exactly the common `Llsd` /
  `asLlsdMap` / `asLlsdList` and `kotlinx.coroutines`
  (`CoroutineScope`, `delay`, `isActive`); `Http` and
  `HttpException` are same-package and already common; there is no
  `java.*` reference and no `java.time` / concurrency / stream use.
  The silent-cast trap seam #4 recorded does not occur here: the
  only casts on LLSD values are `as? String` (cap URLs) and
  `as? Int` (the event-queue ack id) — no `java.util.UUID` cast
  exists in the file. `SimEvent.body` stays `Map<String, Any?>`;
  its values are the common LLSD value model, and the jvmMain
  boundary conversions in `ViewerSession` are untouched.
- **No consumer changed.** `ViewerSession` (jvmMain) is the only
  main-code caller (`Caps.fetch`, `EventQueue(...).run`,
  `onEvent(SimEvent)`); it consumes the common declarations as
  before. Test consumers (`MockGrid`, `RegionSwitchTest`,
  `SessionRobustnessTest`, `SoundProtocolTest`) are likewise
  unaffected — same package, same API.
- **Behaviour is unchanged by construction** (identical bytes):
  caps fetch semantics, the 100 s per-request event-queue timeout
  (pinned by `HttpContractTest`), the 404-terminal /
  499/502/504-retry classification, and the backoff policy all ride
  along verbatim.
- **Verification:** full non-socket suite once, with the standing
  exclusions (SessionTest, SessionRobustnessTest,
  UdpSocketContractTest, RegionSwitchTest, SoundProtocolTest,
  RadarTest, MockGridTest, MockGridSoundTest, SocialTest): OK
  (417 tests) — the 417 baseline, no count change (the chunk adds
  no tests; it moves code). Neither known flake fired. Live proof
  per the XML design's pattern: production `LoginClient.login` +
  `Caps.fetch` against the local OpenSim instance with the moved
  code — login succeeded (agent `602328bc…`, matching prior
  records) and the seed fetch returned the expected 10 caps.
  (Back-to-back harness runs can hit OpenSim's "account already
  logged in" rejection — the harness never logs out; spaced runs
  pass. Grid-side artefact, not the moved code.)
- **Next in this design's order:** step 4's consumer moves, each at
  its own gate — `Login` is next (its gates, `Http` + `XmlRpc`
  common, have both cleared). Steps 5–7 (native actuals) and step 8
  (`ViewerSession`, needs seam-queue items 7+8) remain queued.
  Native-target compilation of the moved file is JVM-verified
  only — UNVERIFIED-ON-APPLE until a real Kotlin/Native toolchain
  runs it.

## Landing — the design's step 4 (Login → commonMain) (2026-11-28, main session)

Landed at Joe's direction by the main session, on top of the seam-#4
step-2 / seam-#3 step-3 landing (remote `8513cebf`). The claim was
pushed first, per the queue pattern; this chunk is simultaneously
seam #4's step 3 — both designs sequence `Login` here, and both of
its gates (`Http` common from this seam's steps 1–2, `XmlRpc` common
from seam #4's enabling chunk) had cleared.

- **The move.** `Login.kt` (`Grid`, `LoginFailure`, `LoginRequest`,
  `LoginResult`, `Buddy`, `LoginClient`) went from `jvmMain` to
  `commonMain`. Unlike `Caps.kt` it was not a pure file move — the
  file carried exactly three JVM couplings, each given the treatment
  its seam prescribes:
  - `java.io.IOException` on a non-OK login response → the common
    `HttpException`, message string byte-identical ("The login
    server answered HTTP …") with the status now riding along —
    the migration step 2's landing explicitly deferred to this
    file's own move. `LoginTest.httpErrorIsNotALoginFailure` now
    asserts the common type (+ message + status); its contract —
    an HTTP failure is a transport exception, never a
    `LoginFailure` — is unchanged. In-repo callers catch only
    `LoginFailure` / generic `Exception` (ViewerSession takes a
    `LoginResult`; the PC shell catches `LoginFailure` then
    `Exception`), so behaviour is unchanged.
  - `java.net.URI(...).host` in `isSecondLifeLoginServer` → a
    small common `hostOf` helper (scheme/authority only: userinfo
    and port stripped, bracketed IPv6 unwrapped, no `scheme://`
    shape → no host, matching the null host `java.net.URI`
    returned for relative/hostless input). The nine host-detection
    cases in `LoginTest` (Linden hosts, subdomains, the spoof
    hosts `lindenlab.com.evil.example` / `notlindenlab.com`, a
    bare IP, "not a url") all pass unchanged.
  - `java.util.UUID.fromString` on the skeleton's folder ids →
    `Uuid.parse`, the failure-tolerant form the UUID audit
    prescribed for this site (docs/UUID-DECISION.md lists
    Login.kt's `folder_id` / `parent_id` as already
    `runCatching`-tolerant); a nil parent still maps to null
    (`!= Uuid.ZERO`). This is Login's own file migration in
    seam #1's step 5, done here because the move cannot happen
    without it.
- **The one type that had to move with it: `InventoryFolder`.**
  `LoginResult.inventorySkeleton` is a list of it, and it lived in
  `Models.kt` (jvmMain) with `java.util.UUID` ids. It is now a
  commonMain type in the same package (`model/InventoryFolder.kt`)
  with common `Uuid` ids — the `InventoryFolder` slice of
  UUID-DECISION step 4; `Models.kt` proper stays in jvmMain for
  its own chunk. The jvmMain boundary converts via `UuidBridge`,
  the seam-#1 interim pattern: `ViewerSession.connect` and
  `fetchInventoryFolder` key `InventoryState.folders` (still
  `Map<java.util.UUID, …>`) by `id.toJava()`;
  `fetchInventoryFolder` passes the LLSD `Uuid` straight into the
  constructor now (only its parent fallback still converts, the
  other way, via `toBase()`); `acceptOffer`'s calling-card folder
  id converts on read; and `InventoryState.children` compares via
  `toJava()`. No other in-repo consumer names the type
  (grep-verified; the Android shell consumes its own core copy
  until the androidMain switch, and the PC shell constructs
  `LoginRequest` with named arguments only).
- **`platform` parameterised (docs/MESSAGE-DIGEST-SEAM-DESIGN.md
  §8).** §8 said the hardcoded `platform = "Android"` in
  `buildParams` "needs a per-platform source (or a constructor
  parameter)" at this move. `LoginRequest` gains
  `platform: String = "Android"` as its last constructor parameter
  and `buildParams` sends `req.platform`. Every existing
  consumer's wire bytes are identical (nobody passes it; the
  Android default stands), and a shell on another platform now
  has its per-platform source.
- **Untouched, deliberately:** the conditional-truncation
  `hashPassword` (the password fix, `d15ecb02`) — byte-identical,
  and the live proof below exercises exactly its OpenSim branch;
  `LoginTest` stays in jvmTest (the split from seam #4 stands:
  commonTest pins the parsers, `LoginTest` pins the client
  end-to-end); `ViewerSession`'s own `IOException` throws
  (inventory fetch, handshake) stay for its move (step 8).
- **Verification:** full non-socket suite once, with the standing
  exclusions (SessionTest, SessionRobustnessTest,
  UdpSocketContractTest, RegionSwitchTest, SoundProtocolTest,
  RadarTest, MockGridTest, MockGridSoundTest, SocialTest): OK
  (417 tests) — the 417 baseline, no count change (the chunk
  moves code; the only test edit is the `HttpException` assertion
  above). Neither known flake fired. Live proof: production
  `LoginClient.login` + `Caps.fetch` against the local OpenSim
  instance with the moved code — the 17-character-password test
  account logged in (agent `602328bc…`, inventory root
  `65190d3d-…`, 20 skeleton folders parsed through the new
  `Uuid.parse` path) and the seed fetch returned the expected 10
  caps. (The first live attempt hit OpenSim's "account is already
  logged in" rejection — the harness never logs out and the grid
  holds the prior session briefly; a spaced retry passed.
  Grid-side artefact, not the moved code.) Native-target
  compilation of the moved file is JVM-verified only —
  UNVERIFIED-ON-APPLE until a real Kotlin/Native toolchain runs
  it.
- **Next in this design's order:** step 4's remaining consumer
  moves (AssetFetcher / AnimationFetcher / SoundFetcher /
  TextureData / CentralBake / BakeController / Voice* — seam #4's
  step 4 names Windlight / CentralBake / VoiceSignaling), each at
  its own gate; steps 5–7 (native actuals) and step 8
  (`ViewerSession`, needs seam-queue items 7+8) remain queued.

## Landing — step 4 remainder (gate audit + the two cleared files) (2026-11-28, main session)

Step 4's remaining consumer moves (`AssetFetcher` /
`AnimationFetcher` / `SoundFetcher` / `TextureData` /
`CentralBake` / `BakeController` / Voice*, with seam #4's step 4
naming Windlight / CentralBake / VoiceSignaling) were worked as a
per-file gate audit — the same chunk as seam #4's step 4; see
that design's step-4 landing section for the full audit. The rule
applied: a file moves iff its own body is JVM-coupling-free and
everything it references is already common. Two files cleared and
moved as pure renames (100% similarity, no consumer changed):
`env/Environment.kt` (the Windlight group's EEP half — imports
are the common `Llsd` helpers + `kotlin.math`) and
`voice/SdpMunger.kt` (stdlib only).

The fetchers all stayed, on seam #8 (concurrency):

- **`scene/AssetFetcher.kt`** (`MeshFetcher`, `SculptFetcher`,
  `MaterialFetcher`) — `ConcurrentHashMap` caches; its decode
  deps are also still `jvmMain` (`LlMesh` — seam #9's `Inflater`;
  `J2kImage` via `J2kDecoder`).
- **`scene/AnimationFetcher.kt`** — `ConcurrentHashMap` cache;
  dep `KeyframeMotion` still `jvmMain`.
- **`image/TextureData.kt`** (`TextureFetcher`) —
  `ConcurrentHashMap` cache; dep `J2kDecoder` `jvmMain`.
- **`audio/SoundFetcher.kt`** — `synchronized(lock)` monitor
  blocks (4 sites) guarding an access-order `LinkedHashMap` LRU:
  seam #8's subject, whose design treatments (atomicfu /
  hand-rolled synchronized structures) have not landed. Two
  `java.io.IOException` throws ride along and swap to
  `HttpException` at move time, per step 2's pattern; it also
  implements `SoundAssets` from `SoundScene.kt` (`jvmMain`, not
  a step-4 candidate).

`CentralBake` / `BakeController` stayed on seam #9 via
`AppearanceTextures` (see the XML design's step-4 section), and
the Voice cluster stayed on seam #8 via `VoiceSession`'s
`AtomicReference`. Verification and live proof as recorded in
the XML design's step-4 landing section (417-test non-socket
suite, the one documented TextureTest load flake; OpenSim login
+ 10 caps). Next in this design's order: the gated step-4 files
as seams #8/#9 land, steps 5–7 (native actuals), step 8
(`ViewerSession`, needs seam-queue items 7+8).
