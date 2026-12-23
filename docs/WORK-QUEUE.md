# Work queue — all Linkpoint development lives here

*Set Nov 28, 2026, at Joe's direction: all Linkpoint work moves to
linkpoint-base. The platform repos (Linkpoint-Android, Linkpoint-Apple,
linkpoint-mac, linkpoint-pc, linkpoint-linux) consume this base; their
shells get built against it, but the shared engineering — the seams
below, the tests, the protocol behaviour — is worked here, in queue
order.*

## Rules

- Work the queue top-down; one bounded chunk per session.
- Claim an item before starting it: mark it `IN PROGRESS (goal, date)`
  in this file and push, so the Android-side and Apple-side sessions
  never land on the same item.
- A chunk is done when its tests pass on the JVM target and the change
  is pushed. Native-target compilation stays labelled unverified until
  a real Kotlin/Native toolchain runs it. (First native proof landed
  Nov 28, 2026: the shared sources compiled for mingwX64 + linuxX64
  and the tester passed on Linux and on Joe's Windows PC. Apple
  targets and full library artifacts remain unverified.)
- Protocol behaviour is never invented: the official viewer is the
  spec, the migrated core is the verified reference.
- Lumiya stays its own maintained track (it is the legacy Linkpoint
  carries forward, not part of this repo).

## The seam queue (from docs/CORE-MIGRATION.md)

1. **UUID unification** — DONE (main session at Joe's direction, 2026-11-28) — the core used `java.util.UUID` in 18 files (the "14" in docs/CORE-MIGRATION.md §The UUID question is stale — re-counted 2026-11-28: 18 jvmMain files; see docs/UUID-DECISION.md for the audit); the base skeleton has its own `app.linkpoint.base.Uuid`.
   One deliberate, tested change: pick the common type, migrate the core onto it, keep the wire behaviour identical (watch
   `java.util.UUID.fromString` leniency differences). The per-file migrations rode each file's seam move; the last ones (Models, Messages, SceneStore, the scene/audio clusters, Circuit, ViewerSession) landed with the ViewerSession chunk (see item 4's landing note): **no `java.util.UUID` remains in main code** (grep-verified across commonMain + jvmMain). `UuidBridge` is KEPT, deliberately: its old header ordered its own deletion at this point, but docs/UUID-DECISION.md never did, jvmTest fixtures still bridge through it, and the consumer follow-ups recorded under items 6/8/9 point JVM platform shells at `UuidBridge.toBase()` — its header now states it serves jvmTest + JVM shells only, and nothing in main code may import it.
2. **UDP socket seam** — IN PROGRESS (goal:linkpoint-viewer-for-apple-platforms-continual-development, 2026-11-28) — `Circuit`'s `DatagramSocket` is the hardest
   JVM coupling. Design an expect/actual UDP surface narrow enough for
   Kotlin/Native (POSIX sockets), Win32 and Linux. Design landed as
   docs/UDP-SEAM-DESIGN.md (session 202); implementation follows the
   5-step migration plan there, one bounded chunk each. Steps 1–3 landed
   (sessions 203/204, remote `1931a4f5` — interface + JVM actual +
   Circuit injection + POSIX/WinSock actuals). Step 4 LANDED (main
   session, 2026-11-28, with the ViewerSession chunk): `Circuit`
   moved to commonMain consuming `createUdpSocket()` — no
   `DatagramSocket` anywhere in main code. Its `remote` is now the
   common `Endpoint(host, port)` data class (was
   `java.net.InetSocketAddress`), taken from the socket's resolved
   peer after connect; a failed connect closes the socket before
   propagating (the old resolve-first order never created one).
   Remaining: step 5 (first Apple compile on a real toolchain).
   **Verification upgrade (main session, 2026-11-29):** the POSIX
   actual is now compile-verified inside the complete linux_x64
   target (commonMain + nativeMain + posixMain + linuxMain, 0
   errors) and EXECUTED on linux_x64 — a program linked against
   the full base klib ran `createUdpSocket()` through a loopback
   echo (connect / ephemeral bind / resolved-peer cache / send /
   receive-with-data / 500 ms timeout-to-null at ~503–507 ms,
   16/16 checks; the echo leg uses a connected server socket
   because this VM's policy EPERMs a plain sendto to an ephemeral
   port). The WinSock actual is compile-verified inside the
   complete mingw_x64 target (0 errors); its execution stays
   Joe-verified/pending. Full record: the follow-up section in
   docs/HTTP-SEAM-DESIGN.md.
3. **HTTP seam** — IN PROGRESS (goal:linkpoint-viewer-for-apple-platforms-continual-development, 2026-11-28) — `HttpURLConnection` behind an expect/actual client
   (or Ktor); caps calls are the consumers. Design landed as
   docs/HTTP-SEAM-DESIGN.md (session 213): `Http` + `HttpResponse` move
   to commonMain verbatim, expect/actual `createHttp()`, NSURLSession
   Apple actual, no Ktor. The design's steps 1–2 LANDED (main session
   at Joe's direction, 2026-11-28): `Http` + `HttpResponse` moved to
   commonMain verbatim; `expect fun createHttp()` with the JVM actual
   returning the unchanged `UrlConnectionHttp`; one shared `FakeHttp`
   in commonTest (the per-file duplicates in AnimationPlayerTest and
   TeleportSessionLifecycleTest deleted; its request log is an
   ArrayList, not CopyOnWriteArrayList — common code cannot name
   java.util.concurrent); fake-based contract tests (`HttpContractTest`,
   9 tests: ok range, UTF-8 text, error-body-as-value, per-request
   timeout incl. the 100 s event-queue poll, header/body passthrough);
   and step 2's `HttpException` (commonMain, carries the status) with
   `Caps`' two status throws migrated — message strings unchanged, and
   the only call sites catch generic `Exception`, so JVM behaviour is
   identical. Open point 1 confirmed: Linkpoint-Android constructs
   `UrlConnectionHttp()` in app code (ViewerHost), so `createHttp()` is
   that call site's multiplatform spelling. Non-socket suite 407
   green. Remaining: the design's step 3 (Caps + EventQueue →
   commonMain) was gated on seam #4 (XML) — that gate cleared
   2026-11-28 when seam #4's enabling chunk landed (`Llsd`/`XmlRpc`
   in commonMain), so step 3 is this item's next chunk;
   step 4 consumer moves follow their own gates; steps 5–7 are the
   native actuals (NSURLSession / libcurl / WinHTTP); step 8
   (ViewerSession) is last, needing seam-queue items 7+8. Step 3
   LANDED (main session, 2026-11-28 — the same chunk as seam #4's
   step 2): `Caps` + `EventQueue` + `SimEvent` moved to commonMain
   as a pure file move, content byte-identical — the dependency
   audit found zero JVM couplings left in the file (imports are the
   common `Llsd`/`asLlsdMap`/`asLlsdList` + kotlinx.coroutines;
   `Http`/`HttpException` are same-package common; the only LLSD
   value casts are `String`/`Int`, no `java.util.UUID`), and no
   consumer changed (`ViewerSession`, still jvmMain, calls it as
   before). Non-socket suite 417 green; live-verified against the
   local OpenSim (production login + `Caps.fetch` through the
   moved code, 10 caps). Step 4 LANDED (main session, 2026-11-28
   — the same chunk as seam #4's step 3): `Login.kt` moved to
   commonMain. Its three JVM couplings were replaced per the
   designs: the login `IOException` → common `HttpException`
   (message byte-identical, status attached; `LoginTest`'s
   transport-failure assertion updated to the common type), the
   `java.net.URI` host lookup → a small common host parser (all
   nine detection cases unchanged), and the skeleton's
   `java.util.UUID.fromString` → `Uuid.parse` (Login's file
   migration in item 1's step 5). `InventoryFolder` moved to
   commonMain with it (common `Uuid` ids — the InventoryFolder
   slice of item 1's step 4; `Models.kt` stays jvmMain), with
   `UuidBridge` conversions at the ViewerSession/Models boundary.
   The digest design's §8 flag is discharged: `LoginRequest.
   platform` (default "Android") is now `buildParams`' platform
   source, wire bytes unchanged for existing consumers.
   Non-socket suite 417 green; live-verified against the local
   OpenSim (17-character-password login, agent 602328bc…, 20
   skeleton folders, 10 caps). Remaining in this item: step 4's
   other consumer moves, steps 5–7 (native actuals), step 8
   (ViewerSession). Step 4's remaining consumer moves claimed by
   the main session at Joe's direction, 2026-11-28 (the same chunk
   as seam #4's step 4): per-file gate audit first; only files
   whose own couplings have cleared move. Step 4 remainder LANDED
   (main session, 2026-11-28 — the same chunk as seam #4's
   step 4): the per-file audit moved the two files whose gates
   had cleared — `env/Environment.kt` and `voice/SdpMunger.kt`,
   both pure renames — and left the rest on named gates: the
   fetchers (`AssetFetcher`, `AnimationFetcher`, `TextureData`,
   `SoundFetcher`) on item 8 (ConcurrentHashMap caches;
   `SoundFetcher`'s synchronized/LRU + `SoundAssets` in
   `SoundScene`), `CentralBake`/`BakeController` on item 9 via
   `AppearanceTextures` (`AppearanceTextureEntry`'s
   ByteArrayOutputStream), the Voice cluster on item 8 via
   `VoiceSession`'s AtomicReference. Non-socket suite 417 (the
   one documented TextureTest load flake); live-verified
   against the local OpenSim (login + 10 caps). Remaining in
   this item: the gated step-4 files as items 8/9 land, steps
   5–7 (native actuals), step 8 (ViewerSession). Step-4 follow-up
   (item 8's chunk, main session, 2026-11-28): the voice cluster
   and `TextureData` (+ `J2kDecoder`) moved to commonMain;
   `AssetFetcher`/`AnimationFetcher`/`SoundFetcher` remain gated
   (see item 8's landing note). Step-4 follow-up (item 9's chunk,
   main session, 2026-11-28): the bake cluster
   (`CentralBake`/`BakeController` + `AppearanceTextureEntry`/
   `BakedTextures`) moved to commonMain — see item 9's landing
   note; `AssetFetcher` stays gated on `LlMesh` → `LlsdBinary`
   (items 1 + 6), `AnimationFetcher` on item 6 via
   `KeyframeMotion` (its own couplings are now clear). Step-4
   follow-up (item 6's chunk, main session, 2026-11-28):
   `AnimationFetcher` + `AssetFetcher` moved to commonMain — see
   item 6's landing note; `SoundFetcher` remains gated (the
   `SoundScene` web + its item-7 clock default). Step 8 LANDED
   (main session, 2026-11-28): `ViewerSession` → commonMain — see
   item 4's landing note for the full record. Remaining in this
   item: steps 5–7 (the native HTTP actuals). **Steps 5–7 LANDED
   (main session at Joe's direction, 2026-11-29):** the native
   `createHttp()` actuals — Apple `NSURLSession` (step 5,
   appleMain; UNVERIFIED-ON-APPLE by construction here), Linux
   libcurl via cinterop (step 6, linuxMain; compile-checked AND
   executed, differentially vs the JVM actual, cases 1–6
   byte-identical), Windows WinHTTP (step 7, mingwMain;
   compile-checked, probe binary produced, execution
   Joe-verified/pending). The chunk also ran the first full
   commonMain linux_x64 compile (0 errors) and fixed everything
   it found — the Charsets sweep, `String.toByteArray()` ->
   `encodeToByteArray()`, `@Volatile` -> `kotlin.concurrent`,
   `@Synchronized` -> explicit lock, `sortedSetOf` /
   `toSortedMap`, `Integer.numberOfLeadingZeros`,
   `HashMap.putIfAbsent`, the `fillInStackTrace` override, and
   a hand-rolled LRU for SoundFetcher (Native's LinkedHashMap
   has no access-order constructor). Full record: the steps 5–7
   landing section in docs/HTTP-SEAM-DESIGN.md. JVM non-socket
   suite 469 (the one documented TeleportSessionLifecycleTest
   flake, re-run green alone). Remaining: step 5 first Apple
   compile; linuxArm64 libcurl bindings + compile (konan's
   aarch64 toolchain extraction fails in this sandbox).
   **Native-compile verification + HTTP follow-ups LANDED
   (main session at Joe's direction, 2026-11-29):** session
   234's D1 (JVM scheme-check prefix require; the old
   post-parse protocol require deleted), D2 (redirect-
   downgrade contract KDoc — platform-defined, no code
   change), D3 (WinHTTP bare-host path `.ifEmpty { "/" }`)
   and F233.1 (`toNSData()` KDoc) are in; differential probe
   cases 8 + 9 (V-H1/V-H2) added to the steps 5–7 scratch
   probe for the capable-host re-run. O233.4's downgrade
   NOT acted on (resolved against it — the JVM differential
   passes 7/7 byte-identical with
   `-Djava.net.preferIPv4Stack=true`; see the follow-up
   section in docs/HTTP-SEAM-DESIGN.md). Full-target native
   compiles re-run from scratch (konanc 2.4.21, one
   invocation per target over every native source set):
   linux_x64 (commonMain + nativeMain + posixMain +
   linuxMain, 92 files) **0 errors**, and mingw_x64
   (commonMain + nativeMain + mingwMain, 92 files) **0
   errors**; both klibs verifiably contain their UDP + HTTP
   actuals (the probe session's missing-UdpSocket-strings
   concern does not reproduce against these artifacts).
   No code fixes were forced — the explicit-import
   `alloc { value }` idiom compiles in situ (the one
   explicit-import file imports `kotlinx.cinterop.value`;
   the socket actuals star-import). JVM non-socket suite
   OK (502 tests). The POSIX UDP actual was also EXECUTED
   on linux_x64 (see item 2). Remaining native labels:
   WinHTTP + WinSock execution Joe-verified/pending; Apple
   actuals UNVERIFIED-ON-APPLE; linuxArm64 as above.
4. **XML seam** — IN PROGRESS (goal:linkpoint-viewer-for-apple-platforms-continual-development, 2026-11-28) — `org.w3c.dom` parsing (XML-RPC login, LLSD XML) to a
   common parser or expect/actual. Design landed as docs/XML-SEAM-DESIGN.md (session 210): hand-rolled common `XmlLite` parser, no library, no expect/actual DOMs; Base64 moves with this seam. Implementation of the design's enabling chunk (migration-plan step 1) claimed by the main session at Joe's direction, 2026-11-28. Enabling chunk LANDED (main session, 2026-11-28): `XmlLite` + common `Base64` in commonMain; `Llsd` + `XmlRpc` + `LlsdDate` moved to commonMain (writers verbatim; readers on `XmlLite`; `Uuid` type swap, `NIL_UUID` = `Uuid.ZERO`). The design's open point 4 under-counted the value-model ripple — the jvmMain readers of LLSD uuid values convert at the boundary via `UuidBridge`: `ViewerSession.fetchInventoryFolder` (both directions), its event-body casts (GroupID / parcel OwnerID / MediaID — `SimEvent` bodies are EventQueue LLSD), `CentralBake.requestBake`, and the `MockGrid` inventory + `CentralBakeTest` fixtures. Tests: `llsdRoundTrip` / `llsdRejectsDoctype` ported to commonTest with a seam-level methodCall-identity test and a direct `parseResponse` fault test (the end-to-end originals stay in `LoginTest` — `LoginClient` is still jvmMain, so commonTest cannot call it), the design's Double vectors (1.0e-7, 1e20), RFC 4648 Base64 vectors, and a JVM parity test pinning the common codec against `java.util.Base64` (its MIME semantics probed against the JDK first). Lenient-UUID re-check (open point 3): no non-canonical UUID reaches `Llsd.parseXml` in tests or vectors. Live-verified against the local OpenSim (production login + caps seed fetch, 10 caps). Non-socket suite 417 tests — every seam test green; the single failure was `TextureTest.fetcherDownloadsDecodesAndRemembersFailures`, an intermittent load-dependent flake in code this seam does not touch (passed 3/3 in isolation immediately after). Recorded delta: `Llsd.parseXml(ByteArray)` decodes UTF-8 (the DOM path honoured the declaration's encoding; LLSD is UTF-8 and the String overload always forced it). Remaining (design steps 3–5): Login → commonMain, Windlight / CentralBake / VoiceSignaling moves, ViewerSession last; `LlsdBinary` separately on seams #1 + #6. (Step 2 — Caps + EventQueue → commonMain — LANDED with seam #3's step 3, main session, 2026-11-28; see that item's landing note.) Step 3 LANDED (main session, 2026-11-28 — the same chunk as seam #3's step 4): Login → commonMain (see item 3's landing note and the step-3 landing section in docs/XML-SEAM-DESIGN.md). Remaining (design steps 4–5): Windlight / CentralBake / VoiceSignaling moves, ViewerSession last; `LlsdBinary` separately on seams #1 + #6. Step 4 claimed by the main session at Joe's direction, 2026-11-28 (the same chunk as seam #3's step-4 remainder). Step 4 LANDED
   (main session, 2026-11-28): per-file gate audit — `Environment.kt`
   and `SdpMunger.kt` moved to commonMain as pure renames;
   `Windlight` gated on its classpath-resource preset load (no
   design specifies a common bundled-resource loader) with
   `RegionEnvironment` transitively behind it; the bake cluster
   gated on seam #9 via `AppearanceTextures`; the VoiceSignaling
   cluster gated on seam #8 via `VoiceSession`'s AtomicReference.
   See the step-4 landing sections in both design docs. Step-4
   follow-up (seam #8 chunk, main session, 2026-11-28): the Voice
   cluster and `TextureData` (+ `J2kDecoder`) moved to commonMain
   — see the follow-up section at the end of
   docs/XML-SEAM-DESIGN.md; the bake cluster (item 9) and
   `Windlight` remain gated as recorded there. Step-4 follow-up
   (item 9's chunk, main session, 2026-11-28): the bake cluster
   moved to commonMain with its seam-#1 ride-along (see item 9's
   landing note); `Windlight` remains gated on the
   classpath-resource preset load, as recorded. Step-5 follow-up
   (item 6's chunk, main session, 2026-11-28): `LlsdBinary` moved
   to commonMain with the ByteBuffer codec — see item 6's landing
   note; its `'u'` values are the common `Uuid`, matching this
   item's `Llsd` value model. Step-4 Windlight remainder —
   bundled-resource loader seam — LANDED (main session at Joe's
   direction, 2026-11-28): design in-repo as
   docs/RESOURCE-LOADER-DESIGN.md (Apple-goal session 223 draft;
   its implementation-landing section is the full record). One
   `readBundledResource` expect (the tree's 4th) in `core/io` +
   JVM / Apple / Linux / mingw actuals; `Windlight` moved with
   the design's two-line loader change, `RegionEnvironment`
   byte-identical — the last step-4 files are in commonMain, and
   step 4 is now fully landed. Linux actual compile-checked AND
   executed (probe: exe-dir + cwd fallback, pinned bytes);
   mingw compile-checked (execution pending); Apple actual
   UNVERIFIED-ON-APPLE (never compiled; framework-bundle
   question stays verify-at-landing). Non-socket suite 469
   (462 + 7 net new; the one failure was the documented
   TextureTest load flake); live-verified against the local
   OpenSim (login + 10 caps + the FALLBACK/Windlight path
   exercised through the moved loader). With this, every
   seam-queue item 1–9 has landed its surface; the remaining
   commonMain move work is the ViewerSession chunk and its
   dependency web — the queue's last move chunk.
   **ViewerSession chunk CLAIMED (main session at Joe's
   direction, 2026-11-28) — IN PROGRESS:** step 8 of this item
   (= seam #3's step 8): `ViewerSession` and its dependency web
   (`Models`, `ObjectDecoder`, `SceneStore`, the `SoundScene`
   cluster incl. `SoundFetcher`'s move, `Circuit`, `Messages`,
   and the scene leftovers they gate) → commonMain, in
   dependency order, each file on its landed seams (#1 UUID
   ride-alongs, #6 cursor, #7 clock swaps, #8 concurrency
   surface, #9 exception precedent). Per-file audit first; only
   files the audit proves ungated move.
   **ViewerSession chunk LANDED (main session, 2026-11-28) —
   step 5 of this item and step 8 of item 3 are DONE; the seam
   queue's move programme is complete.** All 18 audited files
   moved to commonMain; jvmMain now holds only the five by-design
   JVM files (`PlatformJvm`, `BundledResourceJvm`,
   `UrlConnectionHttp` in `net/Http.kt`, `UdpSocketJvm`,
   `UuidBridge`). Per file: `Models` (UUID web → common `Uuid`;
   `startedAt` → item 7's rule-1 Clock swap, discharging item
   7's last in-place rider; the `InventoryState.children`
   boundary conversion deleted — folder ids are common on both
   sides now); `Objects`, `TextureEntry` (`NULL_ID` =
   `Uuid.ZERO`, `BLANK_ID` via strict `Uuid.fromString`,
   `Float.fromBits`, `kotlin.math.PI`), `ObjectDecoder`,
   `SoundEvents`, `terrain/BitReader` (`Float.fromBits` /
   `toBits()`), `TerrainDecoder`, `Sculpt`
   (`Math.round` → `kotlin.math.roundToInt`), `PrimVolume`
   (pure rename — its gate was `PrimParams` in `Objects.kt`) —
   the leaf batch. `Messages` (every `.toBase()`/`.toJava()`
   dropped — params and parse results are common `Uuid`
   throughout; `NULL_UUID` = `Uuid.ZERO`; `imSessionId` xor on
   the common type), `SceneStore` (`ConcurrentHashMap` →
   `SynchronizedMap`, snapshot reads), `AvatarAppearanceStore`,
   `AnimationPlayer` (`Any()` lock → atomicfu
   `SynchronizedObject`), `OwnAppearance`, `SoundScene`
   (clock default → rule-1 Clock lambda), `SoundFetcher` (UUID
   ride-along only — its LRU's access-order `LinkedHashMap`
   constructor was probe-verified against the common stdlib
   surface under `-Xmulti-platform` before landing; JVM
   behaviour is `java.util.LinkedHashMap` by construction,
   the Native actual's access-order fidelity stays
   UNVERIFIED-ON-NATIVE like every native claim here) — the
   mid batch. `Circuit` (see item 2's step-4 note; its four
   clock sites incl. `resend()` → rule-1, discharging item 7's
   Circuit rider) and `ViewerSession` itself — the final batch:
   `AtomicLong` → atomicfu, the three `ConcurrentHashMap`s →
   `SynchronizedMap` (`requestProfile`'s getOrPut inlined via
   `putIfAbsent` — the seam surface is unchanged), the
   animation clock → item 7's rule 4 (one `TimeSource.Monotonic`
   mark captured at construction), `UUID.randomUUID()` →
   `Uuid.random()`, `applyCoarse`'s `Math.sqrt`/`Math.pow` →
   `kotlin.math` (bit-identical on the JVM), and every LLSD
   boundary conversion deleted (event bodies, fetchInventoryFolder
   in both directions, `acceptOffer`'s card-folder id).
   The four `IOException` throws the datetime design predicted
   were already `HttpException` in the current code — no
   exception work remained. Decisions recorded: (1)
   `ObjectDecoder`'s private `Bytes` cursor was NOT unified
   onto `ByteCursor` (item 6's §9 follow-up, evaluated on the
   path): `parseCompressed` catches `IndexOutOfBoundsException`
   to drop one object, while `ByteCursor` throws
   `IllegalArgumentException`, which would escape to
   `decode()`'s catch and drop the whole message — a behaviour
   change; `Bytes` stays, with the minimal float-bits swap.
   (2) `UuidBridge` is kept — see item 1's note. Test side:
   jvmTest fixtures + the `MockGrid`/`Encoders` harness migrated
   to the common type with bridges only at genuine crossings
   (assertions unchanged; one assertion in `MeshAndSceneTest`
   gained the `.toJava()` bridge its moved counterpart now
   requires — same 128 bits compared). Common-source audit:
   exactly the four by-design expect errors. Non-socket suite
   469 green (baseline 469, no test count change; the single
   first-run failure was that `MeshAndSceneTest` bridge,
   fixed and green in isolation + full re-run). Live-verified
   against the local OpenSim (production login + `Caps.fetch`
   through the moved code: agent 602328bc…, inventory root
   65190d3d…, 20 skeleton folders parsed through the migrated
   path, 10 caps, Windlight ambient in tolerance).
   Session-establishment live proof stays environment-blocked
   (this VM's UDP policy), as recorded before. **Consumer
   follow-ups:** Linkpoint-Android's core consumers and
   linkpoint-pc's app (session/scene/audio call sites, incl.
   `View3DPanel`/`VoicePanel`) name moved types on their next
   builds against base: `java.util.UUID` → common `Uuid` across
   the `Models`/`ViewerSession`/`Messages`/`SceneStore`/
   `SoundScene` APIs, and `Circuit.remote` is now
   `Endpoint(host, port)`, not `InetSocketAddress` — bridge via
   `UuidBridge` where a shell still holds the JDK type. What
   remains in the base queue is under "After the seams":
   androidMain population + the Linkpoint-Android switchover,
   first native builds on real toolchain machines, and the
   platform shells' first screens.
5. **MessageDigest seam** — DONE (main session at Joe's direction, 2026-11-28; design + initial claim: goal:linkpoint-viewer-for-apple-platforms-continual-development, session 215) — hand-rolled common MD5 + SHA-256 (`app.linkpoint.core.digest.Digests`), no expect/actual, no third-party lib; MD5 is wire-mandated, SHA-256 is a storage key. `AccountKey` moved to commonMain on `Digests.sha256Hex`, its test to commonTest with the pinned storage vector (`35e7e6f1…`) now asserted. `LoginClient.md5Hex` delegates to `Digests` and the design §6 wire vectors are pinned in `LoginTest` — `Login.kt` itself stays in jvmMain until seams #3/#4 let it move, but no `java.security.MessageDigest` remains anywhere in main code (grep-verified, so the design's step-3 end-state is reached). Published vectors all pass: RFC 1321 suite + million-'a', FIPS 180-4 examples, the §6 boundary/wire vectors, and the password fix's cross-checks (full password `097a1d48…`, truncated form `a7e79b56…`). Non-socket suite 397 tests green.
6. **ByteBuffer codec seam** — LANDED (main session at Joe's direction, 2026-11-28) — the message codec's `ByteBuffer` use to
   a common byte buffer abstraction. Design + implementation-landing
   record: docs/BYTEBUFFER-SEAM-DESIGN.md (Apple-goal session 212
   draft, re-verified by its sessions 219/221, + Windows-goal
   session 6 draft, reconciled and landed in-repo with the claim).
   Surface: `core/io/ByteCursor` — hand-rolled read-only cursor,
   per-method endianness suffixes, a per-callsite truncation
   message, atomic multi-byte reads; the writer side is seam #9's
   already-landed `ByteArrayBuilder`. Moved to commonMain: `Wire`
   (cursor swap + `f32` → `toBits()`), `LlsdBinary` (cursor swap +
   its seam-#1 UUID ride-along — binary/notation `'u'` now yield
   the common `Uuid`, matching the XML `Llsd` model; the
   silent-cast sweep verified its only main-code consumer,
   `LlMesh`, casts no UUID values), `KeyframeMotion` (cursor swap
   + UUID ride-along + `Math.toRadians` → the probed bit-exact
   `deg * (PI / 180)` form), `AnimationFetcher` + `AssetFetcher`
   (`SynchronizedMap` caches + UUID ride-alongs; `ViewerSession`'s
   loader lambda and the test consumers bridge via `toBase()`),
   `LlMesh`, and `MeshFace` (extracted verbatim from
   `PrimVolume.kt` — `PrimVolume` itself stays jvmMain behind
   `PrimParams`/`Objects.kt`). Zero `java.nio` remains in main
   code. **Consumer follow-up:** linkpoint-pc's `View3DPanel`
   constructs `MeshFetcher`/`SculptFetcher` and calls them with
   `java.util.UUID`; its next build against base bridges via
   `UuidBridge.toBase()`, as with the voice/bake clusters.
   Still gated / follow-ups (design §9): the
   `ObjectDecoder.Bytes` / `Particles.Cursor` cursor unification
   and their float-bits one-liners; `Sculpt` audited clean but
   unmoved (not required by this chunk). Non-socket suite 460
   (446 + 14 new commonTest vectors; the first run's two
   ByteCursor failures were the seam's own — a non-atomic composed
   read and a test-side wrong-value comparison — fixed and
   re-run clean; the documented TextureTest load flake fired
   once, green in isolation); live-verified against the local
   OpenSim (login + 10 caps).
7. **java.time → kotlinx-datetime** — LANDED (main session at Joe's
   direction, 2026-11-28) — design: docs/DATETIME-SEAM-DESIGN.md
   (reconciling the Apple-goal session-214/225 draft and the
   Windows-goal session-7 draft; its implementation-landing
   section is the full record). Dependency:
   `org.jetbrains.kotlinx:kotlinx-datetime:0.6.2` in commonMain
   (the last stable of the designed API line — 0.7+ re-bases on
   kotlin.time stdlib types; the JVM jar was fetched from Maven
   Central and SHA-1-verified against the published checksum).
   Moved to commonMain: `Ics` (kotlinx `Instant`/`Clock`, manual
   UTC field formatting, the code-point fold rewrite),
   `Contacts` (epoch-millis default), `Particles` (monotonic
   seed from a shared `TimeSource` origin mark + its seam-#1
   UUID ride-along), `ErrorRecoveryManager` (kotlinx timestamps,
   `Uuid.random()` ids, seam-#8 `SynchronizedObject` queue lock,
   common `simpleName`). Applied in place: `SoundFetcher`'s
   clock default — its move now waits only on the `SoundScene`
   web (the jvmMain scene model). Tests: the Ics + Contacts
   halves of `ToolsTest` moved to commonTest as `ToolsCommonTest`
   (assertions verbatim) + the design's §6 date vectors and the
   fold corpus (astral pairs, lone surrogates); a differential
   probe ran the JVM original against the rewrite over 524 fold
   cases + 13 date vectors + 10 `Instant.toString` shapes —
   byte-identical. Still riding their own moves (one-line swaps,
   design §5 step 2): Circuit ×4, `Models.startedAt`,
   ViewerSession's animation-clock lambda. **ViewerSession has
   no unlanded seam left** — items 1–9 have all landed their
   surfaces; its move is its own chunk's in-file work (see the
   design doc §7). Non-socket suite 462 (460 + 2 net new);
   live-verified against the local OpenSim (login + 10 caps).
8. **Concurrency primitives** — LANDED (main session at Joe's direction, 2026-11-28) — `ConcurrentHashMap` / atomics to
   common equivalents. Design: docs/CONCURRENCY-SEAM-DESIGN.md
   (Windows-goal session 8 draft, landed in-repo with the claim;
   its implementation-landing section is the full record). Surface:
   `core/concurrent/Concurrent.kt`'s hand-rolled `SynchronizedMap`
   + atomicfu 0.29.0 explicit classes/locks (no plugin; §9's
   no-plugin claim verified on the JVM). Moved to commonMain: the
   voice cluster (six files, with its seam-#1 UUID ride-along and
   SlData's strict-canonical parse decision), `TextureData`, and
   `J2kDecoder`. Applied in place: `SoundFetcher`/`SoundScene`
   lock swaps. Still gated: `AssetFetcher` (item 9 via `LlMesh`),
   `AnimationFetcher` (item 6 via `KeyframeMotion`), `SoundFetcher`'s
   move (the `SoundScene` web + its item-7 clock default); the
   `Circuit`/`SceneStore`/`ViewerSession`/`ErrorRecoveryManager`
   rows ride their own move chunks. Non-socket suite 423 (417 + 6
   new commonTest vectors; the one failure was the pre-existing
   teleport timing flake, 3/3 in isolation); live-verified against
   the local OpenSim (login + 10 caps).
9. **Streams / Inflater / Base64** — LANDED (main session at Joe's
   direction, 2026-11-28) — remaining JVM utilities to common
   implementations. Design + implementation-landing record:
   docs/STREAMS-SEAM-DESIGN.md (Apple-goal session 217 draft, landed
   in-repo with the claim; re-verified by sessions 219/221 and by
   the claiming session's own audit). Surface: `core/io/` —
   `ByteArrayBuilder` (Wire + LlMesh + the bake linchpin swapped),
   pure-Kotlin `ZlibInflater` (LlMesh's one Inflater site; the
   differential fuzz caught a transposed code-length-order pair
   pre-landing — see the design doc), `IntMath` floorDiv/floorMod
   (J2kDecoder + TerrainComposition leaks closed), and
   `core/tools/WebAddress` (Contacts' WEB validator, JDK-probed).
   In-place swaps: Particles' `kotlin.random.Random`, KeyframeMotion's
   TreeMap → sorted reads, the last 10 `IOException` throws → common
   `HttpException`. Moved to commonMain: the bake cluster
   (`AppearanceTextureEntry`, `BakedTextures`, `CentralBake`,
   `BakeController`) with its seam-#1 UUID ride-along — the
   silent-cast trap verified closed (no bridge remains in
   `CentralBake`; `OwnAppearance.outboundTextures` converts at its
   call). Still gated, with the design doc's §5 corrected:
   `LlMesh` + `AssetFetcher` on `LlsdBinary` (items 1 + 6 —
   AssetFetcher's ConcurrentHashMap caches ride its own move
   chunk); `Particles`/`Contacts` were on item 7 clock defaults
   (their #9 swaps landed in place) — both moved with item 7's
   landing, below. Non-socket suite 446 (423 + 23 new);
   live-verified against the local OpenSim (login + 10 caps).

## After the seams

- **Voice signaling (WebRTC)** — DONE (main session at Joe's
  direction, 2026-11-28) — the voice caps the session requests are now
  consumed (`ProvisionVoiceAccountRequest`, `ParcelVoiceInfoRequest`,
  `VoiceSignalingRequest`), gated on the `SimulatorFeatures`
  `VoiceServerType`, with the SDP/ICE signaling state machine and a
  platform engine boundary (the media engine stays platform-side).
  Design + API: docs/VOICE-SIGNALING.md. Remaining for a live call:
  platform engines behind the boundary + app wiring.
- **Avatar programme (avatar-kit AV-1…AV-9)** — AV-1 DONE (main
  session at Joe's direction, 2026-11-28): `Msg.AvatarAppearance`
  (Low 158, zerocoded) + `Msg.AvatarAnimation` (High 20, unencoded)
  constants and `Messages.parse` arms; live-grid appearance traffic
  is no longer dropped as `Unhandled`. Spec:
  linkpoint-design/avatar-kit/IMPLEMENTATION.md.
  AV-2 DONE (2026-11-28): the full 133-bone Bento skeleton + 26
  collision volumes (`AvatarSkeleton`, generated from the official
  skeleton XML; the trunk's BACK volume is dropped — it is not in
  the official file) and the 253-param transmitted table
  (`VisualParams`: ascending-ID wire order, group 0 + group 3, the
  shared 664 Pop_Eye twin excluded, viewer quantization).
  AV-3 DONE (2026-11-28): per-agent appearance + animation state
  (`AvatarAppearanceStore`, exposed as `ViewerSession.appearances`):
  decoded weights, raw TextureEntry block (baked-ID decoding is
  AV-4), attachments, hover, and the viewer's strict appearance
  version gate (block/param agreement, 0 < v <= 1, <= 1 param
  discarded, self-avatar stale-COF drop).
  AV-4 DONE (2026-11-28): baked-texture reader + BoM tables + the
  central-bake flow. A NEW reader for the appearance TextureEntry
  block (`AppearanceTextureEntry` — the prim parser is a different
  face model and is not reused); the BoM dictionary (`BakedTextures`:
  45 `TextureIndex` slots, 11 `BakedTexture` channels with locals /
  sizes / IMG_USE_BAKED_* magic ids, `WearableType`); accepted
  appearances now carry decoded per-slot textures
  (`AvatarAppearanceStore.textures`). Own-avatar baking is central
  only: `CentralBake` POSTs the scalar cof_version to
  `UpdateAvatarAppearance` (the cap is now in `Caps.WANTED`;
  `UploadBakedTexture` requested-but-unused, as in the official
  viewer — no viewer-side bake upload exists), and `BakeController`
  (exposed as `ViewerSession.centralBake`) runs the viewer's B6 COF
  guards, the B5 not-baked-yet check (head/upper/lower/eyes slots
  zero or IMG_DEFAULT_AVATAR) and the pow(2, n) − 1 retry policy.
  Remaining in this area: the ExpectedMismatch resync needs a
  GenericMessage sender ("avatartexturesrequest") the core does not
  have yet, and the appearance-service URL is supplied by the
  app/login layer (the viewer's mAppearanceServiceURL setter call
  site was never located — AV-6 open detail). 28 AV-4 tests;
  non-socket suite 262 green.
  AV-5 DONE (2026-11-28): animation state + `.anim` playback. The
  LLKeyframeMotion decoder (`KeyframeMotion`: little-endian v1.0 plus
  the legacy 0.1 Euler path, U16-quantized compressed quaternions with
  the viewer's unpack rule, duplicate-time key collapse, IK
  constraints carried as data) applies the viewer's acceptance rules —
  version / duration / priority gates, base priority clamped below
  ADDITIVE, `mScreen`/`mRoot` reject the file, the SL-17206 loop
  carve-out — with kit note O8's corrections: joint lookup is
  exact-name only (no alias resolution on this path) and unknown
  joints are tolerated as inert dummies by default (both live viewer
  call sites use allow_invalid_joints=true). Sampling follows the
  viewer's curves (raw key on exact / single / past-last, `nlerp`
  with the `slerp` branch between keys); timing wraps loops with
  fmod, finishes a stopped loop's current pass before running to the
  end, and eases in/out with `cubic_step`. `AnimationPlayer` (exposed
  as `ViewerSession.animationPlayer`, fed by every AvatarAnimation
  message) is the `processAnimationStateChanges` equivalent:
  sequence-id change restarts, removals ease out, zero UUIDs skipped,
  failed loads retried after 30 s (max 3) while still wanted;
  `AnimationBlending` applies the viewer's blend rule (per-channel
  capped running weighted average, newest-first within equal
  priority, 6 joint states per joint per frame; the O4 note's
  position table transposes its shares against its own quoted
  llpose.cpp formula — the formula governs). Assets are
  runtime-fetched via `AnimationFetcher` over the ViewerAsset cap
  (`?animatn_id=`) — never bundled; all 118 built-in fixtures decode
  locally (118/118, 1,946 joint entries, exactly the kit's 4 dummy
  entries). Outbound: `Messages.agentAnimation` with 0-byte TypeData.
  Not in AV-5: IK constraint application, hand-pose / emote delivery
  to a character layer, renderer consumption (AV-8). 38 AV-5 tests;
  non-socket suite 300 tests with only the pre-existing
  TeleportSessionLifecycleTest timing flake (proven against the
  pre-AV-5 baseline under the same load).
  AV-6 DONE (2026-11-28): outbound appearance. Wearable state:
  `Msg.AgentWearablesUpdate` (Low 382) parse arm feeds
  `ViewerSession.ownAppearance` (serial guard drops out-of-order
  copies; another agent's update is refused). The viewer→sim wearable
  sender is the template's `AgentIsNowWearing` (Low 383) —
  `AgentWearablesUpdate` is "NEVER from viewer to sim" (the kit's
  shorthand corrected against the template + OpenSim's client stack).
  Own-appearance send: `Messages.avatarAppearance` (the
  `sendAppearanceToServer` equivalent — Sender, ObjectData
  TextureEntry, positional param bytes, one AppearanceData block with
  Flags = 0, AppearanceHover, AttachmentBlock) composed by
  `OwnAppearance` from local state: the TE writer counterpart
  (`AppearanceTextureEntry.pack`) with the viewer's
  `sendAppearanceMessage` nulling rule (only baked textures travel;
  local slots and unbaked channels carry IMG_DEFAULT_AVATAR), the
  version + hover params injected at wire indices 251/252 (hover also
  the AppearanceHover Z, X/Y zero), and
  `updateAppearanceFromCOF(items, cofVersion)` running the handshake
  (wearables → bake request → appearance send). AV-4's named loose
  end is closed: `Messages.avatarTexturesRequest` (GenericMessage
  Low 261, "avatartexturesrequest", agent-id-as-string parameter —
  LibreMetaverse's mirror of the viewer's sender) fires from
  `BakeController`'s new mismatch hook on every ExpectedMismatch
  reply. Still open, honestly: the `mAppearanceServiceURL` setter
  call site (the AV-4 login-layer split stands — a re-check on
  2026-11-28 found the web harness down, so no new source read was
  possible). 12 AV-6 tests; non-socket suite 312 tests with only the
  pre-existing TeleportSessionLifecycleTest timing flake (failed
  under full-suite load and once in isolation at load average 21 on
  this 1.5-CPU VM, passed on rerun — the AV-5-proven flake, not
  chased).
  AV-7 DONE (2026-11-28): the morph / visual-param apply path, in
  commonMain `scene` (`MorphData.kt`, `MorphTables.kt`, `LlmMesh.kt`,
  `MorphEngine.kt`). The `apply()` implementations the kit flagged
  as listed-but-unread were read at the kit pin first (llpolymorph,
  lldriverparam, llviewervisualparam, llvisualparam, llpolymesh,
  llpolyskeletaldistortion — the clone helpers live in the last).
  Landed: the generated LAD tables (83 skeleton params, 255 morph
  params over the 8 mesh types, 164 drivers with 359 driven entries;
  verified — no driven param is itself a driver, and the only range
  disagreement in the file is 664 Pop_Eye, head-of-chain −1.3..1.3
  vs the eyelash copy's −2..2); weight resolution (AV-2 wire clamps,
  then the LLDriverParam trapezoid cascade, single pass in file
  order); the differential morph apply (LLPolyMorphTarget::apply —
  delta from last applied weight, sex-mismatch default substitution,
  NORMAL_SOFTEN_FACTOR 0.65 on the scaled-normal/binormal buffers,
  clothing-morph accumulation, vertex masks with the viewer's
  generateMask sampling and applyMask replace dance); skeletal
  distortion (LLPolySkeletalDistortion::apply, with collision
  volumes as the only scale-inheriting children, registered at
  restScale × bone deformation); volume morphs in a param-level
  pass; and the `.llm` decoder (LLPolyMeshSharedData::loadData +
  LLPolyMorphData::loadBinary, incl. the loader's synthesised
  physics clones — cleavage ×0.75 with the y-sign flip, duplicates,
  and the (0,0,0.05)/(0,0.03,0) direction clones — carrying the
  source's distortion stats verbatim). Viewer quirks reproduced
  deliberately: initializeForMorph seeds the working binormals from
  the base NORMALS (llpolymesh.cpp), and morph lookup falls back to
  the "_Driven" suffix strip. Not implemented, honestly: weight
  animation (mIsAnimating extrapolation — the core has no weight
  animation system; appearance weights arrive final), and the
  ASCII .llm variant (the binary loader path is the viewer's).
  Sex is an engine input defaulting to BOTH (the viewer's character
  default); deriving it from param 80 was not located in the sources
  read. 19 AV-7 tests (LAD table integrity, trapezoid vectors incl.
  the real 763 "Hair Volume" entries, differential apply + soften
  factor + sex fallback + volume/skeleton deltas on synthetic
  meshes, synthetic-stream .llm parse + clone rules); non-socket
  suite 331 tests with only the pre-existing
  TeleportSessionLifecycleTest timing flake (failed in the full
  run, passed 3/3 in isolation — the AV-5-proven flake, not
  chased). Unblocked by Joe's §12.3 option-B pick.
  AV-8 core side DONE (2026-11-28): the local Bakes-on-Mesh
  compositing baker — design §14 U-12's core remainder — in
  commonMain `scene/`. `BakeImage` is the core's minimal decoded
  raster (1–4 components, row 0 = v0, TextureOps component
  expansion, GL texel-centre bilinear sampling); `BakeModel` the
  layer/param/instance types; `BakeTables` the generated tables
  (all 11 LAD layer sets — 93 layers, 193 params — the three
  global colours, per-slot wearable types, and each channel's
  TextureEntry slot + IMG_USE_BAKED_* claim); `BakeCompositor`
  the engine, reimplemented rule-by-rule from the viewer at pin
  cc3888cf (lltexlayer.cpp / lltexlayerparams.cpp /
  lltexglobalcolor.cpp / llrender.cpp / alphamaskF.glsl /
  llimagetga.cpp): layer-set render order and the IMG_INVISIBLE
  whole-set rule, findNetColor precedence, calculateTexLayerColor
  (ADD / MULTIPLY / BLEND — the ramp reads the sex-adjusted
  effective weight while OP_BLEND folds by the raw weight, the
  source's asymmetry), the alpha-mask build (clear unless the
  first param is multiply-blend; add ≈ max, multiply ≈ min;
  texture-alpha multiply only for 4-component textures;
  static-mask and net-alpha multiplies), byte-exact
  decodeAndProcess, masked draws on (DEST_ALPHA,
  ONE_MINUS_DEST_ALPHA), write_all_channels as BT_REPLACE, the
  0.004 alpha-mask discard, and renderAlphaMaskTextures' final
  alpha. Output per channel: the composited RGBA image + its
  claim. No upload, no renderer work — platform consumption is
  AV-8's shell side. The tables cross-check caught and fixed an
  AV-4 transcription error: eight tattoo-named slots
  (skirt/hair/eyes/left-arm/left-leg/aux1–3) are WT_UNIVERSAL in
  the dictionary, not WT_TATTOO (BakedTextures.kt + its test
  corrected). Honest gaps: float accumulation with one output
  quantise (the viewer quantises per GL draw); the morph-mask
  geometry readback stays with AV-7's apply path; fetched-texture
  mask reads follow the viewer's static-mask convention
  (llimagegl.cpp's GL format mapping was not readable at the
  pin). 31 baker tests (per-rule hand-derived vectors + table
  cross-checks); non-socket suite 385 tests, all passing.
- Populate `androidMain` and switch Linkpoint-Android to consume the
  base (its own `core/` retires only when the base's Android target
  passes the same test suite). **androidMain population CLAIMED
  (main session at Joe's direction, 2026-11-28) — IN PROGRESS:** the
  four expects audited per target; the population half of this item
  lands in this chunk, including the RESOURCE-LOADER-DESIGN §7.3
  answer (do the bundled presets reach the AAR?). The switchover
  half (Linkpoint-Android consuming the base, its `core/` retiring
  on the same-suite gate) remains a later chunk, worked with the
  Android side; no Linkpoint-Android edits in this chunk.
  **androidMain population LANDED (main session, 2026-11-28).**
  Per-expect audit of the four expects: `createHttp`,
  `createUdpSocket`, and `readBundledResource` are plain java.*
  implementations (HttpURLConnection — Android's built-in client;
  java.net.DatagramSocket; classpath lookup) that serve Android
  unchanged, so a new `javaMain` intermediate source set (the
  build file's posixMain pattern) now sits between commonMain and
  {jvmMain, androidMain} and holds those three actual files, moved
  from jvmMain as renames with header-comment updates only.
  `platformName` is the one target-specific actual: the JVM label
  ("jvm (os.name)") would read "jvm (Linux)" on Android, so
  androidMain carries `PlatformAndroid` ("android") and jvmMain
  keeps `PlatformJvm`. androidMain also gains the minimal library
  `AndroidManifest.xml` AGP requires (package from the build file's
  namespace). §7.3 ANSWERED by construction — see
  docs/RESOURCE-LOADER-DESIGN.md's §7.3 resolution: unwired, the
  presets would not have reached the AAR; build.gradle.kts now
  wires `src/commonMain/resources` in as an androidMain resources
  dir, so AGP packages them as the library's java resources onto
  the app's classpath, where the shared classpath actual reads
  them. Verification: the Android target's sources (commonMain +
  javaMain + androidMain, 91 files) compile with standalone
  kotlinc 2.4.21 against the SDK's API-34 android.jar under
  `-no-jdk` — java.* resolving against Android's stub surface —
  0 errors; the JVM non-socket suite (recipe extended with the
  javaMain sources) is OK (469 tests), baseline held, no flakes.
  Labels: this is a kotlinc type-check against android.jar, NOT
  an AGP/AAR build — Gradle cannot run in this sandbox, so AAR
  production + the hierarchy's Gradle resolution remain owed on a
  Gradle-capable machine, as with the posixMain hierarchy before
  it. Remaining for the switchover chunk (with the Android side):
  (1) on a Gradle-capable machine, build the base's Android target
  and confirm the AAR carries `windlight/*.xml` as java resources;
  (2) point Linkpoint-Android at the base artifact and run its
  app-side build against it; (3) run the base's suite as the
  Android target's suite (the item's gate) and Linkpoint-Android's
  own tests; (4) retire Linkpoint-Android's `core/` only when that
  gate passes, migrating its consumers (incl. the ViewerHost
  `UrlConnectionHttp()` call site → `createHttp()`) in the same
  chunk; (5) record the consumer follow-ups from the ViewerSession
  chunk (common `Uuid` across the session/scene APIs,
  `Circuit.remote` as `Endpoint`) as that chunk's bridging work.
- **U-14 groups (design §14)** — group data model + codecs, chat-session
  lifecycle, FromGroup parameter, dialog routing, profile/roles/members.
  **LANDED 2026-11-29** (claim session 05306014-f70e-4a5d-baf7-0b542edb23d6;
  audited + landed by the finisher session). Core surface:
  `core/groups/GroupStore` (notices, profiles, roles, members, titles,
  chat sessions, invites) fed by new UDP codecs in `Messages`/`Wire`
  (58/59/60, 339–352, 366–372, 375–377, 388/389 — field orders verified
  against message_template.msg + LibreMetaverse) and the caps events
  (AgentGroupDataUpdate feed now replaces on empty; ChatterBox session
  start/event/invitation/force-close). `Messages.instantMessage` gained
  a real `fromGroup` parameter (default false; 1:1 call sites
  byte-identical, regression-tested). `GroupMemberData` added to
  `Caps.WANTED` and consumed (`GroupCapsProtocol`), with the UDP
  members request as fallback. Suite: OK (502 tests, +33 group tests).
  Live vs the local OpenSim: production login + caps fetch pass (11
  caps incl. GroupMemberData) and a GroupMemberData POST was answered
  by the grid and parsed by the production parser. Still pending a
  capable host: session-gated paths (group chat traffic, notice IMs,
  the UDP membership feed) — this VM drops simulator→viewer UDP, and
  the test grid's Groups Module V2 cannot be enabled here (0.9.3 has
  no SQLite IGroupsData; no MySQL/PGSQL server on the VM). Shells
  consume `ViewerSession.groupStore` + the new session methods on
  their next builds; no shell changes in this chunk.
- **U-15 mute/block list, grid-synced (design §14)** — mute data model +
  store, the five mute codecs (262/263/264/318/319), the Xfer download
  the list file arrives by (156/157 + High 18/19), session surface +
  enforcement at the core's delivery points. **LANDED 2026-11-29 (main
  session f0befd45-a8e7-45b7-98bb-9f14f81f9d7c).** `core/mute`:
  `MuteType`/`MuteFlags`/`MuteEntry` (wire codes + file parser verified
  against LibreMetaverse incl. its MuteListParsingTests vectors) and
  `MuteStore` (entries + `loaded` StateFlows; per-channel `isMuted` —
  flags 0 is the legacy full mute — and `isMutedAny` for offers).
  `net/Xfer.kt`: `XferDownloader` (sequential append — OpenSim sends
  1024-byte chunks, libomv's 1000-byte-stride copy would corrupt them;
  confirm/re-confirm and EOF-bit rules per libomv's receiver).
  ViewerSession: `muteStore`, `requestMuteList()`, `addMute()`,
  `setMuteFlags()`, `removeMute()`; the list is requested on connect
  (MuteCRC always 0), MuteListUpdate triggers the Xfer download,
  OpenSim's `emptymutelist` GenericMessage and UseCachedMuteList are
  handled; changes apply locally on send (the protocol has no
  confirmation message — viewer + libomv behaviour, superseding the
  screen spec's confirm-first wording). Enforcement at delivery:
  local chat, IM dialogs 0/17/19, inventory offers (4/9, existence),
  sound triggers/preloads. Voice peer-mute and particle suppression
  are NOT session drops — shells use `MuteStore.isMuted(…, VOICE_CHAT
  / PARTICLES)` at the engine/renderer boundary. Also landed here: a
  race fix in enterSimulator (messages collector subscribes before
  circuit start; the replay-0 flow dropped fast movement completions).
  Suite 537 OK (+35). Live (local OpenSim, MuteListModule enabled for
  the run and left on): production login + 11 caps; via a native
  one-way UDP helper (this VM blocks JVM UDP sends outright and drops
  simulator→viewer replies) UpdateMuteListEntry was stored
  field-for-field in the grid's SQLite MuteList table and
  RemoveMuteListEntry deleted it. The inbound leg (MuteListUpdate →
  Xfer download from a live grid) is covered by the scripted-socket
  session test; live round-trip stays pending a capable host. Shells
  consume `ViewerSession.muteStore` + the session methods on their
  next builds (Mute List screen spec: MUTE LIST · 2050); no shell
  changes in this chunk.
- **U-16 friend removal and rights (design §14)** — TerminateFriendship
  (Low 300) + GrantUserRights (Low 320) builders, the inbound
  ChangeUserRights (Low 321) + TerminateFriendship arms, a FriendRights
  bit model over the existing `Friend.rightsGiven`/`rightsHas`, and the
  ViewerSession surface (`removeFriend`, `setFriendRights`) with the
  resulting friends-list/presence updates. **LANDED 2026-11-29 (main
  session deb2b928-254a-46f1-9057-8b50f23e45c3).** Wire shapes verified
  field-by-field against message_template.msg; semantics against
  LibreMetaverse's FriendsManager and OpenSim's FriendsModule /
  LLClientView: rights bits are see-online 1, see-on-map 2,
  modify-objects 4; a login buddy's `buddy_rights_given` is the set the
  friend holds over us (`rightsGiven`), `buddy_rights_has` the set we
  hold over them (`rightsHas`). Removal applies locally on send with a
  friend-list guard (no confirmation exists); rights do NOT apply on
  send — the grid's ChangeUserRights echo updates `rightsGiven`, and a
  block naming us updates the granter's `rightsHas` (LibreMetaverse's
  two-branch rule). Parity fix riding along: the friendship-accepted IM
  arm now seeds the protocol defaults (see-online both ways, online =
  true — LibreMetaverse + OpenSim agree) instead of 0/0/null. Suite 545
  OK (+8: FriendCodecTest 7, FriendSessionTest 1 end-to-end over a
  scripted socket). Live (local OpenSim; a second account "Linkpoint
  Friend" seeded directly in the grid's SQLite with an accepted
  friendship both ways): production login + 11 caps, the buddy list
  carried the friend at given=1/has=1; via the native one-way UDP
  helper (this VM refuses JVM UDP sends), GrantUserRights(5) stored
  Flags=5 on the grid's Friends row and TerminateFriendship deleted
  both rows; a fresh login's buddy list came back empty. Inbound legs
  (a friend terminating or re-granting, arriving live) are covered by
  the scripted-socket session test; live round-trip stays pending a
  capable host. Shells consume `ViewerSession.friends` +
  `removeFriend`/`setFriendRights` on their next builds; no shell
  changes in this chunk.
- **U-17 find-by-name (design §14) — LANDED 2026-11-29.** Name↔UUID
  lookup so friend requests and profile lookups go by name, not just
  UUID. Mechanism precedence (official viewer's LLAvatarNameCache +
  LibreMetaverse, recorded in NameStore's KDoc): UUID→name is session
  cache → the **GetDisplayNames** capability where the region offers
  it (bulk GET `?ids=`, ≤90 ids per request; default display names
  stored as none) → the UDP UUIDNameRequest/UUIDNameReply pair as the
  universal fallback. Name→UUID has exactly one mechanism — no cap
  offers a reverse lookup — **DirFindQuery** (Low 31, People flag,
  QueryStart paging) answered by **DirPeopleReply** (Low 36); a page
  is ~100 hits (OpenSim sends up to 101) and only an exact
  case-insensitive full-name match resolves an identity (partials are
  picker material, never an identity). New `core/names` NameStore
  (StateFlow cache, merge-on-put so UDP-shaped entries never erase
  cap display data) + DisplayNamesProtocol transforms; ViewerSession
  exposes `nameStore`, `nameOf`, `resolveNames`, `searchPeople`,
  `findUuidByName` and `sendFriendRequestByName`; the session's old
  private name map is gone (friends, radar and IM dialog-39 seeding
  all read the store). Wire shapes verified field-by-field against
  message_template.msg; behaviour cross-checked against LibreMetaverse
  (DirectoryManager/AvatarManager), the official viewer's name cache
  and OpenSim (BunchOfCaps + BasicSearchModule). 17 new tests
  (NameCodecTest/NameStoreTest/NameSessionTest), suite 562. Live vs
  the local OpenSim: production login + Caps.fetch now returns 12
  caps including GetDisplayNames, and a production-shaped GET on the
  cap resolved both grid accounts (the unknown id was omitted, no
  bad_ids entry); the DirFindQuery/UUIDNameRequest outbound went out
  through the native-helper pattern, and the simulator's UDP replies
  remain dropped by this VM's network policy — the inbound legs are
  covered by the scripted-socket session tests and stay pending a
  capable host. Shells consume `ViewerSession.nameStore` + the
  resolver surface on their next builds; no shell changes in this
  chunk.
- **U-18 unread counts and typing indicators (design §14) — LANDED
  2026-11-29 (main session).** Typing rides the existing IM channel —
  no new wire format: ImprovedInstantMessage dialogs 41
  (StartTyping) / 42 (StopTyping) with empty text and bucket,
  verified against message_template.msg, LibreMetaverse's
  InstantMessageDialog and its send shape (session id = target XOR
  agent for one-to-one, the session id for group sessions), and
  OpenSim's InstantMessageModule (forwards 41/42; generates NO busy
  response for a failed typing send — typing to an offline resident
  is dropped, never stored; the offline store only keeps dialogs
  0/4/9/32/37). New `core/im/ConversationStore.kt` (commonMain):
  per-conversation unread counts + typing sets keyed by conversation
  (one-to-one keyed by the IM session id, group sessions by their
  session id — the key the chat model already carries); a message
  counts unread unless the shell has that conversation active
  (`setActiveConversation`, which also marks read);
  `markConversationRead` clears a count; typing indications expire
  after 10 s without refresh (a local choice — no source pins a
  value; stops are authoritative) and a real message from a resident
  clears their indication. ViewerSession exposes
  `conversationStore`, `unreadCount(key)`, `totalUnreadCount`,
  `setActiveConversation(key)`, `markConversationRead(key)`,
  `sendTyping(toId, typing)` and `sendSessionTyping(sessionKey,
  typing)`; the 10-second watchdog sweeps expired indications. BUG
  FIXED on the way in: the inbound dispatch lumped dialog 41 into
  the friendship-offer arm (`38, 41 ->`), so a typing start surfaced
  as a phantom friendship offer; 41/42 now route to the store and 38
  stands alone. Counts only accrue for messages that reach the chat
  model — muted senders count for nothing; a session close clears
  typing state. ChatterBoxSessionAgentListUpdates carries
  participant and voice state, not typing (its real body is
  `agent_updates` / `info` maps) — participant lists stay
  U-14/GroupStore domain. Tests: ConversationStoreTest (8),
  TypingCodecTest (5 — dialog values pinned, builder readback
  field-by-field), ConversationSessionTest (scripted socket end to
  end: unread accrual, active suppression, typing without chat/offer
  side effects, message-clears-typer, group session counting, muted
  sender counts nothing, outbound typing packet fields). Suite 576
  (562 baseline + 14). Full commonMain linux_x64 native compile
  clean. Live (local OpenSim): production login + the standing 12
  caps; from the tester's real circuit the native helper sent
  production-built StartTyping / plain IM / StopTyping to the
  logged-out friend over the core's POSIX UDP actual (the U-15
  transport pattern) — the simulator's answers cannot return in this
  sandbox (standing VM policy), so the inbound legs rest on the
  scripted-socket test and stay pending a capable host, as with
  U-15…U-17. Shell follow-ups: IM surfaces show `conversationStore`
  unread badges + typing lines, call `setActiveConversation` on
  open/close and `sendTyping` from the composer; the PC app's IM tab
  and the Android shell are list-only here today.
- **U-19 Offline IM (design §14) — LANDED 2026-11-29 (main
  session).** Offline IM retrieval, once per login, on the official
  viewer's shape (`LLIMProcessing::requestOfflineMessages`, fetched
  from secondlife/viewer main and read line by line; LibreMetaverse's
  RetrieveInstantMessagesAsync/OfflineMessageHandlerCallback and
  OpenSim's OfflineMessageModule cross-checked): when the region
  offers `ReadOfflineMsgs` together with `AcceptFriendship` and
  `AcceptGroupInvite` (all three now in the wanted set), a GET on the
  cap returns the backlog as LLSD — both live document shapes (bare
  array-of-arrays; map with a `messages` key) parsed by the new
  `core/im/OfflineMessages.kt` into the ordinary inbound IM shape,
  field for field (transaction-id is the session id, with the
  viewer's asset-id fallback for task messages; `offline` defaults
  to 1; `binary_bucket` to a single zero byte; `from_group` accepts
  boolean/integer/"Y"). An HTTP failure or an undecodable body falls
  back to the legacy path (LibreMetaverse's behaviour; the viewer
  itself drops an undecodable body — the divergence is recorded in
  the protocol's KDoc and is duplicate-safe because the store drains
  on retrieval). Otherwise — OpenSim offers no such cap — the session
  sends the new `Messages.retrieveInstantMessages` (RetrieveInstant
  Messages, Low 255, AgentData only) and the simulator delivers the
  stored messages as ordinary IMs with the Offline byte set. The
  retrieval waits for the region's capability fetch to settle
  (bounded at 20 s) and runs once per connection. Delivery: chat
  entries for dialogs 0/17/19 now carry the sender's original
  timestamp (the IM Timestamp field) and a new `ChatEntry.offline`
  mark when the Offline byte is set, and accrue unread through the
  U-18 ConversationStore exactly like live arrivals; no dedup is
  needed (one path, once, draining store — recorded in code docs).
  OpenSim's stored-dialog set, from its UndeliveredMessage filter:
  0/3/4/9/19/32 (this corrects the "0/4/9/32/37" shorthand — 37 is a
  reply, never stored). **F247.1 settled and fixed in the same
  landing:** the official viewer's `LLIMModel::sendTypingState`
  (llimview.cpp) sends the literal text `"typing"` for both typing
  dialogs — LibreMetaverse has no typing send at all — so
  `sendTyping`/`sendSessionTyping` now send `"typing"` (they sent
  empty text), the KDoc cites the viewer, and codec + session tests
  pin the text. Suite 588 (12 new: OfflineCodecTest 9,
  OfflineSessionTest 3 — legacy path + offline marking, cap path
  with no legacy packet, cap-500 fallback); full linux_x64 native
  compile clean (98 sources). Live against the local OpenSim:
  production login + caps for the tester (12 offered; ReadOfflineMsgs
  absent → the legacy path is this grid's path), a production-built
  dialog-0 IM sent to the logged-out friend from the tester's real
  circuit, the friend's production login, and the production
  RetrieveInstantMessages request sent from the friend's fresh
  circuit — all over the native-helper POSIX transport (JVM UDP
  sends refused here; simulator→viewer UDP never delivered in this
  VM, so the delivery leg itself rests on the scripted-socket tests
  and stays pending a capable host, as with U-15…U-18). Grid-side
  honesty: this instance runs no offline-message module ([Messaging]
  selects none), so nothing was stored or redelivered here. Fixture
  fix on the way: the U-16-created friend account had no inventory
  skeleton and could not log in ("unable to retrieve user
  inventory"); its 20 system folders now exist, cloned from the
  tester's structure with fresh ids. Shell follow-ups: render
  `ChatEntry.offline` with the viewer's saved-message time
  decoration; shells that sort conversations by time should use the
  entry timestamps (offline entries carry their original send
  times).
- **U-20 L$ payments (design §14) — LANDED 2026-11-29 (main
  session).** Paying from the core: `ViewerSession.payResident` /
  `payGroup` / `payObject` over the one primitive `transferMoney`,
  sending MoneyTransferRequest (Low 311) in the official viewer's
  `give_money` shape (llviewermessage.cpp, fetched and read line by
  line; LibreMetaverse's GiveMoney/GiveAvatarMoney/GiveObjectMoney/
  GiveGroupMoney and OpenSim's LLClientView handler cross-checked):
  Gift (5001) for residents, PayObject (5008) for objects with the
  object's root name as the description (the pay floater's shape),
  and a group gift differing only by the DestGroup flag (2) — the
  viewer's `pack_transaction_flags(false, is_group)`; both
  AggregatePerm fields AP_EMPTY (0); reliable. New
  `core/money/Money.kt`: the full lltransactiontypes.h type table
  and lltransactionflags.cpp flag bits (both mirrored by
  LibreMetaverse) plus `MoneyTransaction`, the TransactionInfo
  record. The balance side already existed (MoneyBalanceRequest
  with a null TransactionID — the viewer's llstatusbar and
  LibreMetaverse's RequestBalance send exactly that — plus
  `ViewerSession.balance` / `refreshBalance`) and now completes:
  the MoneyBalanceReply parser captures the reply's TransactionID
  and its TransactionInfo block (guarded on the whole block being
  present, so a truncated pre-1.40 reply still yields its balance),
  the session updates the balance on success only, and every
  non-pure transaction (the viewer's both-ids-null rule) is emitted
  on the new `ViewerSession.moneyTransactions` flow — that reply,
  not an ack, is how a payment confirms; a refusal (insufficient
  funds) arrives the same way with success = false and the balance
  unchanged. MONEY SAFETY, recorded in `transferMoney`'s KDoc:
  destination and amount explicit at every call site (no
  defaults); amount must be positive and the destination non-null,
  refused before a byte is sent (the viewer's silent abs(amount)
  is deliberately *not* mirrored — a negative amount in a core API
  is a caller bug, not a payment); a payment is sent exactly once
  and never retried by the core, on timeout or reconnect, because
  a retry cannot tell a lost request from a lost confirmation;
  the cached balance is not pre-checked (the viewer's
  can_afford_transaction is a UI affordance that opens the
  buy-currency floater — the grid is the authority). Transaction
  history is U-21's separate entry and is untouched. Suite 599
  (11 new: MoneyCodecTest 6 — builder readback field by field,
  group gift differing in exactly the flags byte, reply parse with
  and without TransactionInfo, constants pinned; MoneySessionTest
  5 — scripted socket: exactly-one send, validation refusals send
  nothing, object/group shapes, confirmation moves balance and
  emits, refusal moves nothing and still emits); full linux_x64
  native compile clean (99 sources). Live against the local
  OpenSim: production login + caps for the tester (standing 12),
  and from the tester's real circuit the production
  MoneyBalanceRequest + MoneyTransferRequest (L$10 gift) sent via
  the native-helper POSIX transport — the sim accepted the
  circuit and repeatedly tried to answer (its sends are refused
  by this VM's UDP policy, per OpenSim.log; no packet errors).
  Grid-money honesty: this instance runs OpenSim's default
  economy stub (no economymodule override, no economy URL, no
  currency table in any grid database — "only implements just
  enough to allow free actions"), so no balance change exists to
  observe here; the reply leg rests on the scripted-socket tests
  and stays pending a capable, money-enabled host, as with
  U-15…U-19's inbound legs. Shell follow-ups: pay UI on
  `payResident`/`payObject`/`payGroup` (with a confirm step —
  payments are irreversible), balance + transaction notifications
  from `balance` / `moneyTransactions`; the PC shell's balance
  display already consumes the pre-U-20 surface and is unaffected.
- **U-21 Transaction history (design §14) — LANDED 2026-11-29 (main
  session).** The data source for the Transactions screen.
  Mechanism, from sources (nothing assumed): the SL/OpenSim viewer
  protocol serves no transaction history — no UDP message in
  message_template.msg (the only history-shaped message,
  LogFailedMoneyTransaction, is simulator→dataserver internal and
  never reaches a viewer), no capability in LibreMetaverse's cap
  list, and the official viewer ships no history surface at all
  (its main menu — fetched from secondlife/viewer and read — has
  no history item; full history lives only on the account website
  behind a web login the viewer never performs programmatically).
  OpenSim's money module keeps no history and serves no route.
  The one in-viewer precedent is Firestorm's `fsmoneytracker`
  (fetched and read): a session-local list fed by
  MoneyBalanceReply confirmations — the flow U-20 surfaces as
  `moneyTransactions`. So U-21 is that ledger in the core: new
  `core/money/TransactionHistory.kt` — `TransactionHistoryStore`
  records every non-pure transaction the session observes (the
  session's MoneyBalance dispatch records alongside the
  `moneyTransactions` emission, cleared on each new login) as a
  `TransactionHistoryEntry` from our side of the books: direction,
  signed amount, counterpart + its group flag, the balance the
  confirming reply carried (new balance on success, unchanged on
  a refusal), and the observation time (a reply carries no
  transaction time, so entries are stamped with arrival, never an
  invented grid time). Query surface: `entries` (newest first),
  `query(incoming / counterpartId / sinceMs / untilMs)` — the
  screen's ALL / PAYMENTS / RECEIPTS tabs and range filters — and
  `totals(...)` for its summary strip, summing settled entries
  only (a refusal is a ledger row with success = false; it moves
  no money and no totals). Session surface:
  `ViewerSession.transactionHistory`. Coverage is stated plainly
  in the store's KDoc: since-login observations only — a protocol
  limit, not a backlog item, since no request returns older rows.
  Older records a shell obtains outside the viewer protocol merge
  through `addExternal` (source forced EXTERNAL, list stays
  newest-first); no account-website export parser ships, because
  its format could not be verified against a primary source from
  this sandbox (the site needs an authenticated web session; the
  browser harness is E2BIG-down) and the core does not invent
  wire formats. Suite 609 (10 new: TransactionHistoryStoreTest 8
  — direction/sign/counterpart/group flag, newest-first, query
  filters, settled-only totals, external ingest, clear;
  TransactionHistorySessionTest 2 — scripted socket: pure update
  records nothing, credit + debit recorded with the replies'
  balances and correct totals, refusal recorded with the
  unchanged balance and excluded from totals). The two failures
  in the run are exactly the standing known flakes
  (TeleportSessionLifecycleTest.retryTeleportRestartsTeleportSession
  and the load-dependent TextureTest decode poll), neither in
  touched code. Full linux_x64 native compile clean (100
  sources). Live against the local OpenSim: production login +
  caps for the tester (standing 12 offered; a name scan finds no
  transaction/history/money/economy cap — the negative proven
  live), and the grid's own databases hold no money/transaction
  table in any of the 8 SQLite files, so this grid stores no
  history to serve. The ledger's live inputs ride the same
  inbound UDP this VM's policy never delivers, so the recording
  leg rests on the scripted-socket tests, as with U-15…U-20's
  inbound legs. Shell follow-ups: the Transactions screen renders
  `transactionHistory.entries`, tabs via `query(incoming=…)`,
  the summary strip via `totals(sinceMs=…)`; counterpart names
  resolve through `nameStore` (U-17); USD equivalents and
  category labels are shell presentation (the protocol carries a
  transaction-type code and a description, not a category).
- **U-22 AIS3 inventory wiring (design §14) — LANDED
  2026-11-29 (main session).** The AIS3 mutation core is wired
  into ViewerSession under the Lumiya-proven fallback policy
  (design §8; lumiya-repair/AIS3-DESIGN.md §6), the missing
  operations are built, and the log-only UDP stub is replaced
  by real packets:
  - Session surface: createInventoryFolder, deleteInventoryItem /
    deleteInventoryFolder, renameInventoryItem /
    renameInventoryFolder, updateInventoryItem /
    updateInventoryFolder, moveInventoryItem /
    moveInventoryFolder, createInventoryLink, copyInventoryItem,
    createInventoryItem — over a per-region InventoryRepository
    binding an LLSD-shaped AisClient when the region offers the
    InventoryAPIv3 cap (new in Caps.WANTED), UDP otherwise.
  - AIS3 client brought to viewer parity: LLSD-XML bodies
    (CreateInventory categories/links shapes), `?tid=` on creates
    and copies, COPY with the Destination header as the plain
    destination id, PATCH updateItem/updateCategory, DELETE with
    410 mapped to AisAlreadyGoneException. The lineage MOVE-verb
    "moveCategory" — no reference implementation has it — was
    removed, as was the stub's invented UDP category copy (none
    exists). Http gained a general request(): a default in
    common, overridden per actual — the JVM actual refuses the
    verbs HttpURLConnection cannot send (PATCH/COPY/MOVE) as
    UnsupportedOperationException, which HttpAisTransport maps
    to capability-unavailable; the libcurl actual sends any verb
    via CURLOPT_CUSTOMREQUEST; WinHTTP passes the verb through;
    Apple delegates (UNVERIFIED-ON-APPLE).
  - UDP builders: UpdateInventoryItem (Low 266, with the
    LibreMetaverse ItemCRC, golden-pinned), MoveInventoryItem
    (268), CopyInventoryItem (269), RemoveInventoryItem (270),
    CreateInventoryFolder (273), UpdateInventoryFolder (274),
    MoveInventoryFolder (275), RemoveInventoryFolder (276),
    RemoveInventoryObjects (284), CreateInventoryItem (305),
    LinkInventoryItem (426) — Stamp=false on both moves, as both
    reference senders do. UdpInventoryDataSource builds the real
    packets on the session circuit. InventoryItem now carries
    the full record (permission masks, group, flags, sale info,
    creation date) and fetchInventoryFolder fills it — the UDP
    update writes the whole record, so a partial model would
    have corrupted items on rename.
  - Policy as wired: cap absent → UDP; capability-unavailable
    (405/501, or the platform Http cannot send the verb) → UDP
    for every op; any other AIS failure → UDP re-issue only for
    idempotent field sets (rename/update); non-idempotent ops
    (create/delete/link/copy) surface the error and the session
    refetches the affected parent; a 410 on delete reconciles
    (item: local copy dropped + parent refetched; folder: local
    tree dropped + parent refetched — the viewer's refetch rule,
    adapted to this core's merge-only fetch and recorded on the
    session). Local model: an AIS success applies the confirmed
    change; UDP mutations apply at send (both references do);
    an AIS failure changes nothing locally beyond the 410 rule.
    Moves and item create/copy are always UDP (viewer parity;
    LibreMetaverse's PATCH-move extension not adopted).
  - Tests: suite 637 (was 609) — InventoryMessagesTest (11,
    field-by-field read-backs + ItemCRC golden 1469473303),
    InventorySessionTest (5, scripted socket: UDP rename /
    delete / move / create, local-model semantics, and the
    cap-present-but-verb-unsendable fallback), AisClientTest
    (+6: LLSD shapes, PATCH, 410, Destination),
    InventoryRepositoryTest (8: the policy matrix). The single
    full run's only failures were 3 of the new tests (a missed
    Variable-block count in one read-back, a strict-UUID test
    fixture, a caps-landing race in the session harness) — all
    fixed and verified in a targeted re-run (36/36); neither
    known flake fired. Full linux_x64 native compile clean
    (100 sources).
  - Live (local OpenSim): production login + caps — the grid
    offers no InventoryAPIv3 (proven negative; OpenSim has no
    AIS3 handler), so the HTTP mutation half cannot be exercised
    here and rests on the LLSD-shape tests. The UDP half is
    proven grid-side in the inventory database:
    CreateInventoryFolder created the exact row,
    UpdateInventoryFolder renamed it, and MoveInventoryFolder +
    RemoveInventoryFolder purged both probe folders (OpenSim
    deletes only folders parented to Trash — XInventoryService's
    onlyIfTrash — so the delete proof is the full viewer
    trash-then-purge flow). Harness finding: the simulator binds
    a circuit to the first UDP endpoint that registers it —
    packets from a second process on the same circuit are
    silently dropped, so live helpers must send from one
    process. Inbound replies (BulkUpdateInventory) remain
    undeliverable in this VM — pending a capable host, as with
    U-15…U-21.
  - Shell follow-ups: inventory UIs bind the new session
    surface on their next builds; on JVM shells the AIS verbs
    are platform-refused, so mutations take the UDP path
    automatically unless the shell injects an Http that can
    send PATCH/COPY.
- **U-23 Inventory orphan recovery (design §14) — LANDED
  2026-11-29 (main session).** The viewer's orphan handling,
  absent from this core until now. Reference behaviour,
  established from sources before design (official viewer
  @ develop, fetched 2026-11-29; Firestorm identical in every
  particular checked; LibreMetaverse disagrees — see below):
  a category is "lost" when its parent is not a known category
  or is null on a non-root folder (`loadSkeleton`); an item is
  lost when its parent is null or unknown (`updateItem`, the
  AIS parse's lost set, the descendents handler's null-folder
  group); recovery files items into Lost and Found (folder
  type 16) and categories by preferred type (none → Lost and
  Found, root type → null parent, protected → the root), and
  the grid is told in every case (MoveInventoryItem /
  MoveInventoryFolder, Stamp=false — `updateParentOnServer`).
  Detection runs at skeleton load, continuously at item-add
  time, and once per login as a dedicated fetch —
  `LLStartUp`'s `findLostItems()` step (DEV-17797): AIS
  `GET {InventoryAPIv3}/orphans`, else a descendents request
  for the null folder (items only). LibreMetaverse does no
  local recovery (its store parks unknown-parent nodes under
  placeholder parents and waits; it does have the AIS
  `/orphans` GET) — the viewer wins the disagreement.
  - Built: `core/inventory/InventoryOrphans.kt` — the pure
    detection + filing rules over the core's model, with two
    guards recorded as this core's extension (self-parented
    folders and parent-cycle members are orphans too: this
    model is walked by parent id, where both are exactly as
    unreachable as a missing parent; a folder whose chain
    merely enters a cycle, or whose parent is itself an
    orphan, is NOT flagged — the subtree follows its parent).
    `ViewerSession` wiring: `orphanedItems` /
    `orphanedFolders` flows (the per-login recovery record,
    pre-move records, for a shell's recovered-items surface);
    a once-per-login job after caps settle (skeleton pass,
    then the lost-items fetch; best-effort, mirroring the
    offline-IM job); orphan diversion inside the descendents
    reply processing (the null group is the lost group; any
    item parented null/unknown is lost; categories a reply
    carries are judged by the skeleton rules) — with the
    fetch's reply parsing factored into shared helpers the
    AIS path also uses; public `fetchLostItems()` (AIS
    `/orphans` first, else the null-folder descendents
    request in the viewer's exact shape; lost-only filing, so
    its answer never reverts fresher local state). One
    implementation note: the item wire move goes through the
    repository directly, because the state filing happens in
    the reply processing and the session move's local update
    assumes the item still sits under its old parent.
  - Tests: suite 650 (was 637) — InventoryOrphansTest (11,
    commonTest: missing/null/self parents, deep chain break
    flagging only the break point, cycle members vs a
    hanger-on, the filing rule by type, fallbacks, item
    rules), OrphanRecoverySessionTest (2, scripted socket:
    login recovery re-files both skeleton orphans and sends
    both folder moves; the descendents lost fetch recovers
    the null-group item with its move and does not
    double-record on a repeat fetch; the AIS `/orphans`
    answer recovers likewise). The full run's only failure
    was the known load-dependent TextureTest flake (passes
    on re-run; untouched code). Full linux_x64 native
    compile clean (101 sources).
  - Live (local OpenSim, seeded rows, removed afterwards;
    account left at its original 20 folders / 12 items):
    production login — the skeleton carried a seeded
    bogus-parent folder, production detection flagged
    exactly it, and the filing rule chose the grid's real
    Lost and Found; the recovery moves for it and for a
    seeded null-parent item were then sent with the
    production builders (native helper, the tester's
    circuit) and verified in inventory.db (both rows
    re-parented to Lost and Found). Proven negative: the
    grid offers no InventoryAPIv3 (the `/orphans` half rests
    on LLSD-shape tests), and OpenSim's
    FetchInvDescHandler serves the null-folder request an
    EMPTY group by design — its source filters folder Zero
    deliberately, naming this exact viewer request — so
    descendents-path discovery rests on the scripted-socket
    tests here; both discovery halves are pending a
    Linden-grid session. A full-session live run remains
    impossible in this VM (the handshake's UDP reply is
    never delivered), as with U-15…U-22.
  - Shell follow-ups: surface `orphanedItems` /
    `orphanedFolders` as a recovered-into-Lost-and-Found
    note; the recovered entries themselves already render
    from `inventory` under Lost and Found.
- **U-30 Avatar attachments, incl. rigged (design §14) — LANDED 2026-11-29
  (main session), CORE SIDE. Remote main `e1176d30` (local `e84e29d`,
  tree `863627d3`), claim `08d6262d`. Suite 823 → 851 (+28 attachment
  tests: 12 codec + 11 store + 5 session); native konanc linux_x64
  clean, 110 sources.** The core side of §14's attachments entry: the
  attachment-point table 0–55 (LAD names, joints, groups; HUD 31–38),
  attach/detach/rez verbs, per-avatar attachment store fed by
  AvatarAppearance + ObjectUpdate, rigged-mesh joint binding against
  the AV-2 skeleton — the Filament draw itself stays shell-side, named
  below.
  Survey: template ObjectAttach 112 / ObjectDetach 113 / ObjectDrop 114 /
  RezSingleAttachmentFromInv 395 / RezMultipleAttachmentsFromInv 396 /
  DetachAttachmentIntoInv 397 / CreateNewOutfitAttachments 398 (all
  field-for-field from message_template.msg; Rotation is the 12-byte
  packed LLQuaternion — the U-29 template-size lesson held); points
  0–55 verified identical in the official viewer avatar_lad.xml @
  cc3888cf and libomv's AttachmentPoint enum; attachments reach the
  viewer via AvatarAppearance's AttachmentBlock (already parsed) and
  ObjectUpdate (parentId = avatar local id, State byte = point, high
  nibble); UpdateAttachment 331 / RemoveAttachment 332 are
  sim→dataserver and never sent. Rigged mesh: LlMesh already decoded
  skin + per-face weights; the core holds the resolved RigBinding, the
  shell skins per frame.
  Built: new `scene/Attachments.kt` (AttachmentPoint enum 0–55 +
  `isHud` + `fromId`; AvatarAttachment record with the `rigResolved`
  settled/never flag — O277.1: the shell calls requestAttachmentRig
  only while it is false, then draws skinned when rig is non-null and
  unrigged otherwise; RigBinding with `resolve(skin)` via
  AvatarSkeleton.boneResolvingAlias; AttachmentStore with
  applyAppearance wholesale + pending self-rez item-id matching,
  applyObject merge, setRig/markRigResolved, removeObject/removeAgent/
  clear, hudAttachments/worldAttachments); `net/Wire.kt` gained the
  eight message ids (331/332 as never-send constants); `net/Messages.kt`
  gained the seven builders + RezAttachment; `scene/SceneStore.kt`
  gained applyAndReport + withAttachments + isAttachment;
  `ViewerSession.kt` gained the attachments store, meshFetcher over
  GetMesh2/GetMesh, the ObjectUpdate + AvatarAppearance hooks, per-login
  clearing, verbs rezAttachment/rezAttachments/detachAttachment/
  attachObject/detachObject/dropObject/createNewOutfitAttachments, and
  requestAttachmentRig (returns false once settled; a failed fetch or a
  skinless mesh settles the record with rig null).
  Live (local OpenSim): login + 13 caps; in-process chain on production
  code; native-helper ObjectAttach on a seeded prim proven grid-side
  (prim left the world into inventory at point 6, assetType 6; sim log
  "Updating asset for attachment 30e30e30..., attachpoint 6";
  attachment ObjectUpdate parent=avatar, State 96 = point 6) and
  ObjectDrop proven (in-scene update parent=0/state=0; prim back in the
  world at 128,128,25 with LastAttachPoint 6 after a graceful-shutdown
  save). Seed removed (prim rows + 7 U30 assets), region back to 0
  prims, tester back to 12 items / 20 folders, final login healthy.
  Live-leg findings now in the U-30 scratch record: local ids are
  random-based per region start and re-allocated every login (a re-rez
  mints a fresh group UUID too) — observe the id from the current
  login's own ObjectUpdate stream, never reuse one; the LD_PRELOAD
  shim is the observation route (strace/ptrace blocked); one process
  per circuit; send within ~30 s of registering (the sim's 60 s
  no-packets watchdog drops idle circuits); `systemctl stop` (SIGTERM)
  kills dotnet without a region save — graceful shutdown is SIGINT to
  the dotnet pid, not the sh wrapper. RezSingleAttachmentFromInv rests
  on codec + session tests (no type-6 Object assets on this grid).
  Suite notes: first full run 851 with 2 failures (known teleport
  flake + an OfflineSessionTest unread-count race, passed 3/3
  standalone); second run 851 with only the known teleport flake.
  Shell-side remainder: Filament attachment draw — world attachments in
  Pass 1 (skinned via RigBinding + AnimationPlayer poses), HUD points
  31–38 in Pass 2 (orthographic, HudSafeRect, face/UV hit results);
  rez/detach verbs + attachment store for the inventory/worn UI;
  requestAttachmentRig for rigged draws. Open follow-ups: (1) the real
  ObjectUpdate echo of an attach from a sim (undeliverable here);
  (2) RezSingleAttachmentFromInv live rez needs a grid with real
  type-6 Object assets; (3) HUD hit-testing is shell-side; (4) the
  `avatarTexturesRequest` missing-trailing-NUL divergence (standing,
  since U-26) is untouched. Next §14 entry: U-31 Pose-aware skinning
  bounds (ABSENT).
- **U-31 Pose-aware skinning bounds (design §14) — LANDED 2026-11-30
  (main session), CORE SIDE. Remote main `4f87cf32` (local `d3fd017`,
  tree `f602ada5`), claim `d06b17bc`. Suite 851 → 880 (+29: 25
  SkinningBoundsTest + 3 SkinningBoundsSessionTest + 1 KeyframeMotion
  legacy-Euler vector); native konanc linux_x64 clean, 111 sources.**
  The core side of §14's pose-aware-bounds entry: §6's performance rule
  (skinned objects excluded from culling until bounds are pose-aware)
  is now implementable — the core computes exact per-pose bounds for
  rigged meshes and the avatar's own dynamic box, so shells can cull
  skinned objects instead of excluding them. The Filament draw itself
  stays shell-side, named below.
  Survey: implementable — the U-13 core pieces U-31 needs are all
  in-tree (AnimationPlayer.pose, AV-2 skeleton, LlMesh skin decode,
  U-30 RigBinding); the AV-8 shell consumption, IK solver and
  hand-pose/emote layer U-13 still lacks are not needed by the core
  bounds computation. Viewer model pinned from primary sources
  (official viewer `release`, fetched 2026-11-30):
  LLRiggedVolume::update deforms vertices per frame (palette =
  inverseBind * world in row-vector land, per-vertex matrix =
  weight-blended palette, dst = final * (bindShape * v)) and takes
  per-face extents from the deformed positions; genBBoxes unions them
  into the drawable's spatial extents (the culling bounds);
  calculateSpatialExtents builds the avatar's own box from joint world
  positions + 0.25 padding + static (non-rigged) attachments (rigged
  skipped — they carry their own dynamic boxes);
  LLSkinningUtil::initSkinningMatrixPalette +
  getPerVertexSkinMatrix; LLJoint setRotation replaces (pose
  rotations are absolute local rotations); mayaQ XYZ for the skeleton
  rest rotations. Column-major math follows the in-house TS stack
  (avatar-skeleton.ts: compose/multiply/worldMatrices/skinMatrices/
  skinPoint — asset floats read as column-major are exactly the
  viewer's row-vector form, no transpose). Session 283's companion
  survey agreed the gate clears; its O283.1–O283.4 are dispositioned
  in the landing record (exact computation read; poseBounds
  conservativeness pinned by test; morphs flow through the faces the
  caller passes; tight bound recomputed from positions, the decode
  Min/Max being quantization bounds).
  Built: new `scene/SkinningBounds.kt` (Mat4 column-major + compose
  TRS + transformPoint; Aabb + expand/union/transformed-8-corners/
  intersectsFrustum; mayaQuatXyz; SkeletonPose.worldMatrices with
  position overrides + pelvis offset + scale overrides, parents first;
  jointPositionOverrides, 0.1 mm vs rest, raw alt translation;
  skinMatrices M_i = world * inverseBind * bindShape, unknown joint
  → mPelvis; skinnedBounds + skinnedFaceBounds, exact viewer path,
  zero-weight vertices stay at bind; poseBounds, conservative union
  AABB; avatarSpatialExtents, joint positions + 0.25 padding +
  static boxes, rigged attachments excluded; restBounds, jointExtents);
  `ViewerSession.kt` gained avatarSpatialExtents(agentId, now,
  staticAttachmentBoxes) and riggedAttachmentBounds(agentId, point,
  now) (null while mesh/rig unresolved — shell draws unculled until
  then), both defaulting `now` to the animation player's monotonic
  clock. Correction found during implementation: every `Bone.rot` in
  the generated AvatarSkeleton.BONE_TABLE is (0,0,0) — the non-zero
  rotations belong to the 26 collision volumes, not the bones; the
  mayaQuatXyz rest-rotation path is implemented per the viewer and
  pinned by direct tests, identity for every bone in the current
  table. Audit (Apple loop session 285) F285.1 — FIXED before landing:
  the viewer's operator* is the REVERSED Hamilton product
  (llquaternion.cpp:535), so viewer mayaQ XYZ is the standard
  H(zQ, H(yQ, xQ)) and the correct Kotlin form is `qz * qy * qx`;
  the implementation first returned `qx * qy * qz` and its test pinned
  the wrong sign, so the suite passed with the wrong order. Both the
  XYZ function and the landed `mayaQuatZyx` twin in KeyframeMotion
  (viewer ZYX = standard `qx * qy * qz`; the twin returned the mirror
  form) were swapped, with a new legacy-.anim multi-axis Euler vector
  (90, 90, 0) → (0.5, 0.5, +0.5, 0.5) confirming the ZYX direction
  and the XYZ test pinning (0.5, 0.5, -0.5, 0.5). Severity: latent for
  U-31 (all rest rotations zero), live but narrow for the ZYX twin
  (legacy .anim Euler keys with ≥2 non-zero components decoded with
  the axes reversed — now corrected). F285.2 — FIXED before landing:
  the session test's expected bound omitted the fixture's
  alt-inverse-bind position overrides and its 0.125 pelvis offset;
  the expectation now builds the world matrices with the same
  overrides + offset. O285.1–O285.6 recorded as KDoc notes (line
  cites re-pinned to the 2026-11-30 `release` fetch; rest-rotation
  fallback differs from the TS stack in the viewer-faithful
  direction; skinPoint renormalisation matches the viewer; the
  malformed-inverse-bind fallback differs three ways, nearly
  unreachable; avatarSpatialExtents uses all 133 joint positions vs
  the viewer's polymesh render-data positions — a conservative
  superset; jointExtents uses any weight > 0 vs the viewer's 0.2
  threshold — more conservative).
  Live (local OpenSim): production login as Linkpoint Tester + 13 caps
  incl. ModifyMaterialParams + GetMesh; a real session connected over
  a scripted socket answered avatarSpatialExtents min (-1.079,
  -1.057, -0.244), max (0.475, 1.057, 2.061) — pelvis contained,
  max.z 2.061; the fixture mesh (526 bytes) decoded in-process gave
  skinnedBounds rest (-0.286, -0.086, 1.021)–(0.214, 0.893, 1.647)
  and overrides + pelvis 0.125 (-0.286, -0.165, -1.604)–(0.214, 0.335,
  1.271); riggedAttachmentBounds stayed null while unresolved and the
  rig fetch against the real GetMesh cap settled null — this grid
  holds no Type 49 mesh assets (433 assets, 0 meshes), so the live
  success path rests on the scripted-socket session test. A konanc
  linux_x64 program against the landing klib decoded the same 526
  bytes and printed byte-identical bounds (cross-runtime agreement).
  Two "already logged in" retries (grid-side presence linger, the
  known artifact) before the clean run. Link note: the VM has only
  the runtime `libcurl.so.4`, no dev symlink — a scratch-dir symlink
  was needed to link the native program; konanc also re-downloaded
  the 180 MB LLVM essentials into /root/.konan (VM replacement had
  wiped the cache). Disk was 54 GB free at landing, below the 55 GB
  floor — the drop is not this chunk's (scratch 13 MB); flagged for
  Joe.
  Suite notes: full run 880 with 1 failure, the known TextureTest
  load flake (passes 8/8 in isolation); the known teleport flake did
  not fire. The audit expected 879 — the +1 is the ZYX vector test.
  Shell-side remainder: Filament culling over the new bounds — world
  Pass 1 culls rigged objects by riggedAttachmentBounds (avatar-space
  bound composed with the avatar's region transform) and avatars by
  avatarSpatialExtents, refresh batched per the viewer's
  AvatarExtentRefreshPeriodBatch / MaxPerBatch precedent; HUD points
  31–38 use the same avatar-space bound for Pass-2 hit-testing and
  layout, not world culling; a morph-aware session verb is an open
  follow-up (bounds functions take faces as input, so morphed
  positions flow through the caller). Open follow-ups: (1) the real
  ObjectUpdate echo of an attach from a sim (undeliverable here);
  (2) a live riggedAttachmentBounds success needs a grid with real
  mesh assets; (3) the `avatarTexturesRequest` missing-trailing-NUL
  divergence (standing, since U-26) is untouched. Next §14 entry:
  U-51 Area Search + permanent derender (ABSENT) — per Joe (DM msg
  2458), U-51–U-67 in rank order after U-31.
- **U-51 Area Search + permanent derender (design §14) — LANDED 2026-11-30
  (main session), CORE SIDE. Remote main `cdd5a778` (local `57b2364`,
  tree `03b9858d`), claim `9fb20cbf`. Suite 880 → 905 (+25: 4
  ObjectPropertiesCodecTest + 14 AreaSearchTest + 7
  ObjectPropertiesSessionTest); native konanc linux_x64 clean, 113
  sources.** The core side of §14's Area Search entry: the session
  surface the shells consume — object properties, the area query, and
  the two hiding mechanisms — with enforcement left to the shell's
  Pass-1 draw list (O289.2), not U-27/U-28. The search floater, the
  Asset Blacklist manager, and the teleport-to/derender/blacklist
  actions stay shell-side, named below.
  Survey (Apple loop session 289): implementable — SceneStore is
  in-tree with the query substrate (snapshot/get/findByFullId/
  worldTransform/root/isAttachment, filter precedent
  withSound/withParticles/withGrass/withMaterials); the central gap is
  that SimObject carries no name/owner/description, so the query fields
  come from RequestObjectPropertiesFamily (Medium 5) /
  ObjectPropertiesFamily (Medium 10) — one object per request, deduped
  queue, no bulk query in the template. F289.1 decided (main session,
  2026-11-29, Firestorm-faithful option a): hiding is TWO mechanisms —
  session-only temporary derender keyed by object instance UUID, plus
  the permanent Asset Blacklist keyed by asset UUID (persisted
  per-account file, `asset_blacklist.xml`-style).
  Firestorm behaviour confirmed against the Firestorm source itself
  (FirestormViewer/phoenix-firestorm master, fetched 2026-11-30 —
  fsareasearch.cpp, fsareasearchmenu.cpp, fsassetblacklist.cpp,
  menu_fs_area_search.xml), not the wiki/forum docs the survey rested
  on: the blacklist file is per-SL-account `asset_blacklist.xml`
  (LL_PATH_PER_SL_ACCOUNT) with name/region/type/flags/permanent/date
  per entry; derender is `gObjectList.addDerenderedItem(uid, ...)`
  keyed by object UUID; the menu carries Script Info, Touch, Sit,
  Teleport to, Zoom, Inspect, Edit, Return Combined/Separately, Delete,
  Blacklist, Buy object, Filter My Objects; MAX_OBJECTS_PER_PACKET is
  255 and the per-region outstanding cap is (255*3)-3 = 762; filters
  include name/description/owner/group/creator/last-owner, distance
  min/max, and the attachment flag; avatars are NOT searchable objects
  ("Avatars are spechiel objects that don't have normal properties");
  terrain (VO_SURFACE_PATCH) is excluded; roots are the default
  (mExcludeChildPrims).
  Protocol pinned from the master message template
  (message_template.msg @ 9e1954e): request AgentData + ObjectData
  Single {RequestFlags U32, ObjectID LLUUID}; reply ObjectData Single
  {RequestFlags, ObjectID, OwnerID, GroupID, Base/Owner/Group/
  Everyone/NextOwner masks, OwnershipCost, SaleType, SalePrice,
  Category, LastOwnerID, Name, Description} — no CreatorID, no position
  (distance comes from the SceneStore object). OpenSim implements the
  full request→reply path (LLClientView.cs: HandleRequestObjectPropertiesFamily
  :9792 fires OnRequestObjectPropertiesFamily; SendObjectPropertiesFamilyData
  :5970 enqueues the zerocoded reply).
  DIVERGENCE from Firestorm, deliberate: Firestorm's Area Search
  triggers properties with ObjectSelect (select then deselect, batched
  by local id). This chunk uses RequestObjectPropertiesFamily instead —
  selecting hundreds of objects to read their names would disturb the
  user's selection state and show selection outlines; the Family
  request is side-effect-free, one object per request.
  LibreMetaverse corroborates the Family form: RequestFlags 0 for a
  plain request (non-zero is only the bug-report echo, which the reply
  carries back as a ReportType), and its reply handler reads the same
  field order as the template.
  Persistence settled this chunk: the shells own the per-account file;
  the core owns the in-memory set + its line format (`# linkpoint-asset-blacklist
  v1` header, one asset UUID per line, sorted). The expect/actual
  seams are read-only (`readBundledResource`); a new file-write seam
  would add platform actuals on JVM/Native/Apple for a file the shells
  already know how to write per-account (they own `AccountKey` and the
  settings dir), and Firestorm's own file is LLSD-XML the core has no
  writer for. If a shell later needs the core to own the file, that
  seam is the documented next step; the format version in the header
  is there for it. Names/types/dates are NOT in the core's file — the
  shell keeps its own labels.
  Built: new `scene/ObjectProperties.kt` (`ObjectProperties` + the
  SynchronizedMap-backed `ObjectPropertiesStore`); new
  `scene/AreaSearch.kt` (`AreaQuery`, `AreaHit`, the shared
  `isAreaCandidate`, the pure `searchArea`, `DerenderStore`,
  `AssetBlacklist` with tolerant `serialize()`/`deserialize()`, and
  `candidateAssets`); `Wire.kt` gains `Msg.RequestObjectPropertiesFamily`
  (medium 5) and `Msg.ObjectPropertiesFamily` (medium 10);
  `Messages.kt` gains the `requestObjectPropertiesFamily` builder
  (AgentData + u32 flags + objectId, reliable; sent uncompressed like
  the other zerocoded-template builders — the circuit never zerocodes
  outbound) and the `Incoming.ObjectPropertiesFamily` decode arm (the
  body is already zero-decoded by `PacketCodec.decode` before parse);
  `ViewerSession` gains `propertiesStore`, `propertiesWaits`,
  `requestedProperties`, `derenderStore`, `assetBlacklist`, the
  dispatch arm, `PROPERTIES_TIMEOUT_MS` (15 s) and
  `MAX_PROPERTIES_IN_FLIGHT` (762, Firestorm's number), and the verbs
  `requestObjectProperties`, `searchArea`, `derender`/`underender`,
  `isDerendered`, `blacklistAsset`/`unblacklistAsset`, `isBlacklisted`,
  `isHidden`, `loadAssetBlacklist`, `assetBlacklistText`,
  `blacklistedAssets`. Connect() clears the properties store, the
  requested set and the derender store — never the blacklist (the
  shell loads it after login).
  Session semantics: `requestObjectProperties(ids)` stores hits at once
  and asks the rest one-per-message with dedup (`requestedProperties`,
  the `requestedNames` pattern), bounded at 762 in flight, waiting up
  to 15 s; unlike names, an id whose answer never arrives IS retriable
  — on timeout its in-flight marks are dropped so the next search
  re-asks it (a busy region can drop some of a 500-request burst; a
  late reply still lands in the store through the dispatch arm).
  `searchArea(query)` takes structural candidates first (so properties
  are requested only for objects that can match), requests properties
  only when the query needs them (name/owner/description), and warms
  owner names via `resolveNames`; a search with no property filter does
  NOT fetch properties for the whole region (the shell fetches names
  for visible rows itself, as Firestorm fetches on demand); hits carry
  cached properties when the store has them. Query defaults:
  `rootOnly = true`, `includeAvatars = false` (avatars have no
  Family answer), `includeAttachments = false`; name/owner-name/
  description are case-insensitive substrings; ownerId exact; min+max
  distance (Firestorm's dmn/dmx). Unknown distance drops a hit only
  when a distance bound is set, else the hit carries null distance.
  Results are in snapshot order; the shell sorts. `isHidden(obj)` =
  derendered OR any candidate asset blacklisted — the Pass-1
  draw-loop predicate. `candidateAssets(obj)` order: sculpt/mesh asset
  first, then texture assets (default + explicit faces,
  `hasTexture`-filtered — excludes the null id and the blank white
  texture), then PBR material assets; deduped. Sound is NOT a
  candidate: blacklisting hides, it does not mute (object sounds are
  the mute store's business).
  Tests: 25 new (4 codec: builder field order, requestFlags
  ride-through, reply decodes field-for-field, reply decodes from a
  zerocoded packet; 14 area: name substring, no-properties exclusion,
  blank search, owner id/name, description, distance bounds with child
  world positions, unknown distance, root-only/attachments, avatars,
  hits carry distance+ownerName, DerenderStore, blacklist serialize
  round-trip, blacklist deserialize tolerance, candidateAssets order;
  7 session, scripted-socket: request round-trip into the store,
  second request sends nothing, stale reply completes nothing,
  timed-out request is retriable, searchArea asks properties only for
  candidates, blank search sends no requests, derender clears on login
  but the blacklist survives). Final full suite: 905 tests, 2 failures —
  both known pre-existing flakes, neither in U-51 code:
  TeleportSessionLifecycleTest.retryTeleportRestartsTeleportSession
  (the proven intermittent teleport flake) and
  TransactionHistorySessionTest.observedTransactionsLandInTheLedgerFromOurSide
  (the simulator-handshake 30 s timeout under full-suite load; it
  passes in isolation — the targeted 27-test re-run was all green).
  Lesson re-learned this chunk and recorded here: reliable packets are
  resent every 1 s until acked, reusing the sequence number — count
  distinct sequences, not packets, when asserting send counts in
  scripted-socket tests (the timeout test first failed on this).
  Live leg A (JVM, Nov 30): login ok as Linkpoint Tester (agent
  602328bc-15b7-4a9b-b81a-27005d389ff4), circuitCode 1292385360,
  sessionId a267a2d2-c4aa-42f3-929c-70013efbf6fc, 13 caps, session
  connected, scene seeded (3 objects); RequestObjectPropertiesFamily
  on the wire for the box, flags 0; searchArea(name=box) → 1 hit,
  distance 10.0; blank search → 1 hit, no new property requests,
  cached properties reused; derender/blacklist verbs + isHidden behave.
  Live leg C (native helper, same session): sent
  RequestObjectPropertiesFamily for the seeded prim
  51e51e51-51e5-4000-8000-000000000051 from the tester's live circuit,
  packetsBack=0 (simulator→viewer UDP never arrives in this sandbox —
  standing policy; the leg proves the send). The seeded prim ("U51
  Properties Seed (temporary)", box at 128,128,25) is temporary test
  data in the local grid only.
  Open follow-ups: a live ObjectPropertiesFamily reply success needs a
  grid whose UDP replies reach the viewer — unobservable here; the
  answer path is proven by the scripted-socket session test + the
  OpenSim source reading above. Creator column out of scope — no
  CreatorID in the reply. The survey's test list was cut off
  mid-sentence; the tests written here are the chunk's own list. The
  standing `avatarTexturesRequest` missing-trailing-NUL divergence is
  untouched since U-26. Next §14 entry: U-52 Built-in multi-track
  Animation Override (ABSENT) — per Joe (DM msg 2458), U-52–U-67 in
  rank order after U-51.
- **U-52 Built-in multi-track Animation Override (design §14) — LANDED 2026-11-30
  (main session), CORE SIDE. Remote main `33a45459` (local `d8bb673`,
  tree `0fe3dc3b`), claim `f095cc7a`. Suite 905 → 955 (+50: 44
  AnimationOverrideTest + 6 AnimationOverrideSessionTest); native konanc
  linux_x64 clean, 114 sources; live legs A+C green against the local
  OpenSim.** The core side of §14's AO entry: the session surface the
  shells consume — `scene/AnimationOverride.kt` (the AoSet model: 26 states
  incl. Always, steps + tracks + groups, LLSD serial form, inventory
  folder-name encodings; the AoEngine state machine; the built-in UUID
  table pinned from the official viewer llanimationstates.cpp @ cf586871)
  + `ViewerSession.animationOverride` and verbs (enable/disable, select set,
  update state, cycle next/previous, reassert Always) + the AvatarAnimation
  interception for self (`applyOwnAnimations`: diff the signaled list,
  send the batched AgentAnimation toggles, feed the effective playlist to
  AnimationPlayer). Persistence settles like U-51's blacklist: shells own
  the per-account file, core holds the model + its serial form.
  Survey (Apple loop session 292): implementable — the animation state
  machine (AV-5/U-13) is DONE and in-tree, so the AO is a state machine
  driving AnimationPlayer; what is NOT in-tree is the AO itself (no state
  model, no motion→state map, no built-in animation UUID table, no session
  verb to request own-avatar animations). Firestorm primary-source audit
  (@ 4c731f55, refs saved in the Apple goal): 26 states, not 27
  (F292.1 — the kit doc's "27" is a miscount), multi-track model with
  steps + tracks + groups (F292.3), Always pseudo-state reasserted
  (F292.4), stop-system-animations + variant cleanup (F292.5), hook at
  motion start/stop for the self avatar only (F292.2). Built-in UUID
  table pinned from the official viewer llanimationstates.cpp @
  cf586871. Design consequence for this chunk: the base has no
  startMotion/stopMotion equivalent — AnimationPlayer.setAnimations
  is fed wholesale by the AvatarAnimation signal — so the interception
  lives in the session's AvatarAnimation handling, mapping the
  self subject's built-in motions to states and sending the toggles.
  Survey corrections established from source and recorded in the engine
  KDoc: F292.4 is WRONG on the Always steps (they cycle one step at a
  time via `cycleAlwaysStep`, they do NOT all start together); F292.5 is
  narrower than the survey's wording (the built-in is stopped only on
  enable, never on the normal override start path — the variant STOPs on
  enable are the viewer cleaning up motions it started itself while the
  AO was off); the cycle off-by-one is reproduced (a cycling state's
  first play is step 1); random is uniform with repeats allowed
  (Slipstream's no-repeat rule is NOT copied). Live leg A (JVM, real
  login + scripted socket): STAND tracked while disabled with nothing
  sent, enable sends STOP(STAND) + START(standIn), the sim's echo of
  the replacement is held with no toggles re-sent, WALK swaps to
  START(walkIn) + STOP(standIn), disable restores START(WALK). Live leg
  C (native, same credentials): a real AgentAnimation STOP(STAND) +
  START(standIn) from the tester's live circuit, then the restore.
  FINDING of this chunk (caught by leg A, pinned by
  `stateChangeAfterReplacementEchoStopsOldStep` + the CLEANUP_STATES
  composition test): `BuiltInAnimations.CLEANUP_STATES` was built eagerly
  at object-init time, but `AoState`'s entries reference
  `BuiltInAnimations` — so when `AoState` is the class touched first the
  set is built from unassigned enum constants (nulls), the nulls are
  silently skipped by the `isNullOrEmpty()` guard, and the cleanup never
  runs (the old step is never stopped when the sim echoes the
  replacement before the state changes). Fixed by building the set lazily;
  the direct STAND→WALK swap worked all along because it goes through
  the built-in's stop branch, not the cleanup. Honest limits: the
  scripted session test proves the wire + engine state, not the player's
  loaded-playing set (assets never load against FakeHttp — the player
  actually plays on a real grid); the sim's AvatarAnimation echo is
  unproven live here (simulator→viewer UDP never arrives in this
  sandbox); the AO richness proof is Joe on a real grid + a second
  viewer. ZHAO-II notecard import, reading Firestorm sets in place from
  inventory, and the shell floater/editor/set picker are out of this core
  chunk's scope. Next §14 entry: U-53 Photo studio/poser — per
  Joe (DM msg 2458), U-53–U-67 in rank order after U-52.
- **U-53 Photo studio: poser + photo tools (design §14) — LANDED 2026-11-30
  (main session), CORE SIDE. Remote main `64bf57bc` (local `708c227`,
  tree `38d3b852`), claim `f3e4882c`. Suite 955 → 986 (+31: 20
  PoserTest + 6 PhotoToolsTest + 5 PoserSessionTest); native konanc
  linux_x64 clean, 116 sources; live legs A+C green against the local
  OpenSim.** The core side of §14's photo-studio entry: a pose model
  over the AV-2 skeleton (bone-by-bone overrides incl. fingers, applied
  at the AnimationPlayer pose-map level so rigged-attachment skinning
  flows through SkinningBounds with no further plumbing), pose save/load
  in a serial form (LLSD, per the survey), and the session surface
  (ViewerSession poser verbs: set/clear bone overrides, save/load pose,
  pose presets, legacy pose animation). Photo tools that are core-side:
  the settings model for DoF / lens flare / vignette / motion blur /
  B&W / shadow-distance-decoupled-from-draw-distance as typed values the
  shell's Filament post-processing consumes (no rendering in core —
  Filament is shell-side). Built: `scene/Poser.kt` (override map +
  interpolation + mirror/clone/swap + undo/redo + T-pose + motion-state
  capture + LLSD save/load), `scene/PhotoTools.kt` (settings model),
  `Quat.conjugated()`/`inversed()` in `scene/Math.kt`,
  `AnimationPlayer.playingStartedAt()`, `ViewerSession` poser surface
  (`poser`, `posedPose()`, poser verbs, `photoSettings` StateFlow,
  presets, `setLegacyPoseAnimation`). U-31 bounds verbs now read
  `posedPose`.
  Survey (Apple loop session 293, full Firestorm poser read — six files,
  2,094 lines @ 4c731f55, refs saved in the Apple goal): implementable —
  U-13 core DONE, U-30 landed; BONE_TABLE has all 133 bones incl. the
  30 finger bones; `AnimationPlayer.pose()` is the hook; `SkinningBounds`
  takes the pose map, so an override applied at the pose-map level flows
  to rigged-attachment skinning with no further plumbing. Design
  decisions for this chunk (from the survey's findings): F293.1 — the
  poser is an override map over `pose()` output (base-vs-delta per joint,
  Firestorm's `FSJointPose` shape: target rotation = delta * base,
  target position = delta + base, target scale = delta + baseScale),
  NOT an additive-motion blender extension (the base has no additive
  concept); F293.2 — pose save is an LLSD record (per-joint deltas +
  motion states, versioned; no `.anim` encoder needed); F293.3 — motion
  blur has NO Filament built-in, so the core carries it as a setting the
  shell implements with a custom post-process material, default off;
  F293.4 — shadow distance maps cleanly (`shadowFar` + cascade splits,
  independent of draw distance). Scope: the orbit-camera half is NOT in
  this chunk (O293.3 — no orbit camera exists in the base; it overlaps
  U-61/U-66); BVH export is a follow-up (O293.5 — LLSD save first); the
  legacy pose-as-animation-UUID path (Firestorm `FSPose`) rides the
  existing AgentAnimation send. Wire: none — the poser sends only
  ordinary AgentAnimation START/STOP. Survey corrections established in
  this chunk and recorded in KDoc: scale overrides are saved but not
  rendered (`JointPose` has no scale channel — stated, not hidden);
  interpolation is exponential (time constant 0.25 s, snap at residual
  < 1e-6 — a 300 ms wait is only ~70% converged, so live probes must
  settle ~4 s); undo = whole-map snapshots bounded to 64; T-pose clears
  undo; presets are named saved poses in-session (no invented joint
  angles). Targeted run 31/31 green after three fixes found by it
  (loadPose treated absent optional channels as malformed; posedPose
  built its base joint without the rest-position fallback; a test
  asserted -0.0 == 0.0 through data-class equals). Full suite 986:
  run 1 and run 2 both 971 passing with 15 failures, all the known
  scripted-handshake 30 s timeout flake under full-suite load (run 1
  also had the known Offline unread-count race once); all five
  affected classes pass in isolation (22/22). Live leg A (JVM, real
  login + scripted socket): login ok, 13 caps; shoulder 90-degree
  override moves the posed map and the spatial extents (max z 2.061 →
  2.414); T-pose returns the avatar to its rest extents exactly;
  save → clear → load round-trips the chest override; preset
  save/load/delete; legacy pose animation START then STOP on the wire;
  photo settings held (DoF focus 3.5 m, shadowFar 200 m). Live leg C
  (native, same credentials): a real AgentAnimation START then STOP of
  the pose animation (SIT_GENERIC) from the tester's live circuit, then
  the restore. Honest limits: the sim's AvatarAnimation echo is unproven
  live here (simulator→viewer UDP never arrives in this sandbox); the
  Filament post-processing and the poser UI are shell-side; snapshot/
  readback seam, BVH export, and orbit camera are follow-ups (U-61/
  U-66 for the camera). Next §14 entry: U-54 Cross-device chat history
  — per Joe (DM msg 2458), U-54–U-67 in rank order after U-53.
- **U-54 Cross-device chat history (design §14) — LANDED 2026-11-30
  (main session), CORE SIDE. Remote main `e014f7cc` (local `c11e560`,
  tree `750c1fd5`), claim `ef0f5a12`. Suite 986 → 1004 (+18: 15
  ChatHistoryTest + 3 ChatHistorySessionTest); native konanc
  linux_x64 clean, 118 sources; live leg green against the local
  OpenSim.** The core side of §14's cross-device-chat-history entry:
  the official viewer 26.5 ChatService (llchatservicehistory +
  llchatservicehistorycore @ cf586871, release 26.5.1) — the §14
  entry's "no capability is known yet" was stale; the capability
  PINS CLEANLY. Caps `PersistentChatConversationsRequest` (GET — LLSD
  array of conversation rows: conversation_type direct/group/adhoc,
  conversation_id, other_participant_id, last_msg_id) and
  `PersistentChatHistoryRequest` (POST {conversation_id, limit 100,
  before_msg_id?} — map echoing conversation_id + limit 100, messages
  array ≤ 100, strictly descending UUIDv1 keys). Conversation id =
  min-UUID + "_" + max-UUID; rows carry msg_id (UUIDv1), from_id,
  from_name ≤ 256, message ≤ 1024, dialog in {0,3,4,20,22,26,38},
  created_at ISO (offset-less = UTC). Whole page invalidates on any
  bad row; rows at/below the deletion cutoff are suppressed, not
  flagged. Dedup by service ID + plaintext occurrence with
  receipt/local/sent clock windows (lead 5 s, delay 60 s, skew 59 s);
  merge = union by service ID, interleave by timestamp, service first
  on ties. Pacing 2.1 s, timeout 30 s, no HTTP retries, 429 → 120 s,
  list refresh hourly; per-resident CSV archive
  `chat_service_<uuid>.csv` is the durable form (shell owns the file,
  core the model + format). Scope: 1:1 direct messages only
  (group/adhoc validated and ignored); muted residents never sync;
  transcript consent gates presentation.
  Built: new `im/ChatHistory.kt` (TimeUuidKey parse/format/order,
  directConversationId, created_at normalization, list/page LLSD
  validation, CSV format + incremental reader, sameOccurrence /
  filterDuplicates / mergeHistoryRows / interleaveHistory,
  ChatHistoryStore), new `im/ChatHistoryClient.kt` (fetchList /
  fetchPage, 2.1 s pacing, one retry after 5 s, 429 gate), Caps
  gained both caps, `ChatEntry.history`, `ViewerSession` history
  surface (`chatHistoryStore` / `chatHistoryClient`,
  `syncChatHistoryAtLogin` / `syncChatHistoryResident` /
  `requestChatHistory` / `chatHistoryEntries` /
  `recordChatHistoryLive`, live recording in the dialog-0 1:1 arm
  and in `sendInstantMessage`). Deliberate divergences from the
  viewer, in KDoc: no plaintext log (so the legacy minute-window
  match is out of scope by design), UUID-only sender identity, the
  full local-echo DP instead of the viewer's band-limited one, the
  store cleared per login with the shell owning the on-disk archive.
  Live leg (local OpenSim, `linkpoint-u54/live-run.log`): production
  login as Linkpoint Tester, 13 caps fetched — the grid offers
  neither history cap — session connected, caps settled; after 25 s
  the store is empty, the stitched view is empty, an explicit
  `requestChatHistory` is a no-op, and 0 `PersistentChat` URLs were
  requested. Honest limit: the server half rests on the protocol
  tests + the scripted-socket session test; a live fetch against a
  grid that offers the caps is unproven here, and the shell-side
  archive file + history UI are still to come. Next §14 entry: U-55
  Game controller — per Joe (DM msg 2458), U-55–U-67 in rank order
  after U-54.
- **U-55 Game controller / joystick support (design §14) — LANDED 2026-11-30
  (main session), CORE SIDE. Remote main `a87bd38f` (local `ba1d2bc8`,
  tree `867fd246`), claim `ff49ecaa` (local `9a6948c5`). Suite 1004 → 1028
  (+24: 19 GameControlTest + 5 GameControlSessionTest); konanc linux_x64
  clean on the final tree (119 sources).** Readiness read (main session, official viewer
  @ cf586871, release 26.5): the capability PINS CLEANLY — the wire contract
  and the viewer model are pinned from the Apple-loop session-295 survey
  plus my own re-read of its refs (`llgamecontrol.h/.cpp`,
  `message_template-26.5.msg`, `indra_constants.h`,
  `llappviewer-gamecontrol.txt`). `GameControlData` High 33 (NotTrusted,
  Zerocoded, unreliable) replaces deprecated `GameControlInput` High 32:
  AgentData (AgentID, SessionID, Packet U8 seq wrapping 255→0, ActionMode
  0 Avatar / 1 Mouselook / 2 Flycam / 3 Captive / 4 Cursor) + canonical Axes
  (S16, ≤6: LEFTX/LEFTY/RIGHTX/RIGHTY/L_TRIG/R_TRIG) + Buttons (U32 mask,
  SDL names SOUTH=0 … TOUCHPAD=20 … BUTTON_31=31) + ModeAxes (S16, per-mode
  slot count: Avatar/Mouselook/Captive 5, Flycam 7, Cursor 6) + ModeButtons
  (U32, bit = the canonical index the action is mapped to BY DEFAULT).
  Device Options: per-axis multiplier (default 1), deadZone (default 2048,
  max 16384), offset (default 0, max 16384); trigger-pair fan-out
  (negative half → LEFT_TRIGGER, positive → RIGHT_TRIGGER). Default mode
  mappings verbatim from `buildDefaultModeMappings` (Avatar Strafe LEFTX /
  Advance LEFTY / Turn RIGHTX / Look RIGHTY / Fly TRIGGERS, invert Strafe /
  Advance / Turn; Jump SOUTH, Crouch EAST, Toggle sit WEST, Toggle
  mouselook START, Toggle flycam R_STICK; Mouselook + mouse clicks on the
  shoulders; Cursor left stick drives the cursor; Flycam Truck/Dolly/Pan/
  Tilt/Boom + Zoom out SOUTH / Zoom in NORTH / Orbit R_SHOULDER). Run
  hysteresis 0.9 engage / 0.7 release; control-flag threshold 4096
  (32768/8); keyboard translated at half (walk) / full (run) magnitude.
  Send gating: only on change or resend, throttled to the server frame rate
  (default 45 Hz, clamp [1,45]), only when the region advertises
  SimulatorFeatures `GameControlEnabled`; resend backoff 100 ms ×4. LSL
  `game_control` event + `PERMISSION_GAME_CONTROL` are server-side — the
  core's half is the GameControlData send + mode state that drives them.
  Scope (core side): input abstraction in commonMain (canonical model,
  default mappings, semantic re-encoding, actions translation, wire
  builder, gate, session verbs incl. run/crouch/sit) — per-platform
  adapters (iOS GameController / Android gamepad / PC XInput-or-SDL) are
  shell-side; no camera model in core (turn/look amplitudes exposed for
  shells, U-61 follow-up); the base's `AgentControl.ALWAYS_RUN` (0x80000)
  is a nudge bit, not a run flag — dropped as part of this chunk, run is
  FAST_AT. Design + vectors: `~/workspace/linkpoint-u55/DESIGN.md`.
  Landing (subagent, same day): the core side built from the readiness
  read above — new `input/GameControl.kt` (modes, canonical axes/buttons,
  semantic slots, calibration, trigger fan-out/merge, default mode
  mappings verbatim, keyboard translation, computeServerState /
  computeActions, run hysteresis, GameControlEngine, region gate),
  `Wire.kt` (full 32-bit AgentControl table; ALWAYS_RUN deleted — it is
  NUDGE_AT_POS; GameControlData High 33 send-only; WireWriter.s16),
  `Messages.kt` (gameControlData + agentRequestSit High 6),
  `ViewerSession` (gameControl engine + gameControlEnabled /
  gameControlActions flows, feedGameControlInput, setGameControlMode,
  cursor position/buttons, sitOnGround/standUp one-pulse verbs,
  requestSitOnObject, maybeSendGameControlData, setMovement rewritten
  onto the engine — FAST_AT only, never the deleted bit).
  Full suite 1028 run, 23 failures — ALL the known scripted-handshake
  30 s timeout flake (Offline/OrphanRecovery/Poser/Profile/SkinningBounds/
  TransactionHistory session tests); 24/24 in those six classes pass in
  isolation. The suite ran on the pre-gate-fix tree; the gate fix below
  is covered by the targeted run (24/24) and the live leg.
  Live leg vs local OpenSim: login ok, caps 13, gate false (the seed
  answers a SimulatorFeatures cap URL, the feature map lacks the key),
  controller feed (stick up + SOUTH) → AgentUpdate 0x411 (AT_POS |
  UP_POS) with 0 GameControlData, keyboard W+run → 0x411 with FAST_AT
  and no NUDGE_AT_POS, sit/stand one AgentUpdate each. Honest limits:
  no physical controller exists in this VM — the leg proves the session
  verbs move the avatar through the same paths the controller drives;
  the server half (sim honouring flags, GameControlData delivery to
  scripts) rests on the protocol tests + scripted-socket session test.
  Readiness re-read (subagent, same day, F55.1–F55.5): F55.1 sign
  convention — SDL stick-up is negative but the keyboard translation
  writes control-flag polarity directly, so keyboard W is +16383 on the
  canonical LEFTY while stick-up is −32767; the semantic fold-in agrees
  (+16383 ADVANCE either way); the first targeted run caught the test
  vectors (not the code) getting this backwards. F55.2 doc/code drift —
  the template doc names Flycam ModeButtons bit 4 "Toggle AltZoom" and
  bit 10 "Roll CW", but the code binds SELECT→"Toggle mouse cursor" and
  R_SHOULDER→"Orbit"; the core follows the code. F55.3 outbound
  zerocoding — Circuit.send never zero-encodes outbound packets,
  GameControlData follows the same convention. F55.4 no camera model in
  core (overlaps U-61) — turn/look amplitudes + flycam channels exposed
  for shells; bodyYaw NOT integrated from yaw amplitude (no pinned
  turn-rate constant). F55.5 mode is shell-set; the core never
  auto-derives CAPTIVE from sitting.
  GATE FIX (caught by the live leg, fixed before landing): the first
  draft fetched the gate with one seed POST and treated the answer as
  the feature map — but the seed answers the SimulatorFeatures cap URL,
  so the gate would have read false forever on a grid that offers the
  feature. The gate now does the viewer two-step
  (llviewerregion.cpp: requestSimulatorFeatures +
  requestSimulatorFeatureCoro GET the cap URL; gameControlEnabled reads
  the returned map) and the tests assert a seed answering the feature
  map directly does NOT open the gate. Note: VoiceSignaling.
  simulatorFeatures has the same one-step shape — a pre-existing
  voice-side item, not fixed in this chunk. Next §14 entry: U-56
  (in rank order after U-55).
- **U-56 Simplified / onboarding mode (design §14) — LANDED 2026-11-30
  (main session), CORE SIDE. Remote main `116c08f4f` (local `ca571db`,
  tree `0160d756`), claim `6490445d` (local `7b03940`). Suite 1028 → 1043
  (+15: 9 ViewerModeTest + 5 ModeSessionTest + 1 LoginTest parse test);
  konanc linux_x64 clean on the final tree (120 sources).** Readiness
  survey Apple session 297 (F297.1–F297.6, O297.1–O297.7): Scenegate's
  mechanism is one `Mode` setting selecting an alternate XUI tree at
  startup; the core half is a new seam — `ViewerMode` enum + defaults
  bundle + first-run flag — and the one core-side wire behaviour is the
  `agentUpdate` far value (default 128f today). Landing choices pinned in
  `~/workspace/linkpoint-u56/DESIGN.md`: simplified draw distance 64 m
  (chosen, not a Scenegate fact — RenderFarClip is 256.0 in Scenegate
  AND the official viewer); mode parse fails open to Extended, fresh
  install defaults to Simplified; first-run flag mirrors
  `FirstLoginThisInstall` (cleared after first successful login) while
  login `first_login` is read and surfaced separately; camera tuning
  carried as data (Scenegate-faithful values), no camera model in core
  (first-person default is U-61). Built: `core/mode/ViewerMode.kt`
  (`ViewerMode`, `ModeDefaults`, `ViewerModeState` + the
  `linkpoint-viewer-mode v1` line format — shell owns the per-account
  file, core owns the format); `LoginResult.firstLogin` (tolerant parse:
  Boolean / int / string); session surface (`viewerMode` /
  `loginFirstLogin` flows, `setViewerMode` / `loadViewerMode` /
  `viewerModeText`); `sendAgentUpdate` carries the active mode's draw
  distance, and a mode flip re-sends an AgentUpdate at once. Full suite
  on the final tree: 1043 run, 28 failures — ALL the known
  scripted-handshake 30 s timeout flake (28/28 the same
  `enterSimulator` signature), spread over Offer 4, Offline 3,
  OrphanRecovery 2, Poser 7, Profile 7, SkinningBounds 3,
  TransactionHistory 2; zero U-56 failures; the seven affected classes
  re-run in isolation OK (35 tests). Live leg (local OpenSim,
  `linkpoint-u56/live-run.log`): LIVE-LEG-OK — production login as
  Linkpoint Tester, 13 caps; fresh install Simplified, first-run cleared
  on login; AgentUpdate far 64 m in Simplified, 128 m after flip to
  Extended, 64 m back; per-account file text round-trips. Honest limit:
  OpenSim does NOT send `first_login` (raw key absent) — the flag
  surfaces as null, exactly as designed; the parse half rests on the
  unit test + the session test, not on a live grid that sends it. The
  shell-side menu/XUI trim and the first-person default camera mode are
  still to come (the latter is U-61). Incidents: a service restart
  killed the first konanc invocation mid-flight (empty log, no klib;
  re-ran clean) and took OpenSim down (unit gone after a VM
  replacement; restored via ensure-running.sh). Next §14 entry: U-57
  (in rank order after U-56).
- **FIX: `SynchronizedMap.entriesSnapshot()` native CME (follow-up to U-55) — LANDED 2026-11-30 (main session). Remote main `b836723c` (local `dd5db92`, tree `55111901`), claim `e3db712d` (local `097b369`).** U-55's native live leg found the native session crashing in `Circuit.maintenanceLoop` with `ConcurrentModificationException` at `HashMap.EntryRef.checkForComodification` (kexe exit 134, SIGABRT); the minimal native repro proved the mechanism — `entriesSnapshot()` returned live `EntryRef` views, destructured after the lock, so a concurrent structural mutation trips the native modCount check (88,031 CMEs in 10 s; keys/values 0). Fix: `entriesSnapshot()` now materializes detached `Pair`s under the lock (`Concurrent.kt:61`); the 5 `for ((k, v) in …)` call sites need no edit (Pair destructuring is identical), `ViewerSession.processPendingChildren` and the `SynchronizedMapTest` snapshot test change `.key`/`.value` → `.first`/`.second`. Verification: repro re-run **0 CMEs** (88,031 → 0); native live leg stayed alive through real traffic (login + 13 caps + the full 30 s handshake window with the resend loop running throughout — the grid log shows the resends arriving) with 0 CMEs in two runs, and an A/B run of the pre-fix klib reproduced the CME in the same window; full suite **1043 run, 28 failures — all the known scripted-handshake 30 s timeout flake** (byte-identical list to U-56); JVM live leg LIVE-LEG-OK on the fixed tree (real login, 13 caps, mode flips 64→128→64 m); konanc linux_x64 clean (120 sources). Honest limit: no native leg can complete `enterSimulator` in this VM — the handshake needs a simulator→viewer UDP packet (`AgentMovementComplete`) that this VM's network policy never delivers, so the native leg times out at 30 s after proving the fix; the U-55 leg never reached LEG-OK either (it died with the CME first). Next §14 entry: U-57 (in rank order after U-56).
- **U-57 Render-others-as / avatar-complexity management (design §14) — LANDED 2026-11-30
  (main session), CORE SIDE. Remote main `484ee96d` (local `80e2b6c`,
  tree `f1cf16d1`), claim `4e4d1e9d` (local `81cb583`). Suite 1043 → 1111
  (+68: AvatarComplexity/RenderMode/AvatarRenderInfo + session/flags/mesh-cost);
  konanc linux_x64 clean on the final tree (124 sources).** Readiness
  survey Apple session 298 (F298.1–F298.6, O298.1–O298.6): Catznip's
  per-avatar render modes; core owns the complexity value, the
  per-avatar mode/exception model, and the pure render-mode decision;
  shell owns the imposter draw, jelly tint, texture-download
  suppression, and the warning bar. Built: `core/render/AvatarComplexity.kt`
  (ARC calculator verbatim from llvoavatar/llvovolume — body parts 200/slot,
  per-attachment clamp, mesh streaming-cost form, `LlMesh.costData` from the
  header alone), `core/render/RenderMode.kt` (isTooComplex/isTooSlow/
  isVisuallyMuted/shouldImpostor/computeUpdatePeriod/decideRender,
  jellyColor, the five Catznip modes, `linkpoint-render-exceptions v1`
  format, shouldNotifyRegion), `core/render/AvatarRenderInfo.kt` (GET
  every 15 s, POST every 60 + 2/av, strict per-entry validation, S32_MAX
  clamp), `core/render/AvatarComplexityGatherer.kt` (scene + appearance +
  attachments, HUD excluded from the total); `Caps.WANTED` +=
  `AvatarRenderInfo` (27); `TextureEntry` retains bump/shiny/media/texGen
  (the media byte was parsed and discarded); `ObjectDecoder` 0x20 light
  extra param → `SimObject.hasLight`; session surface
  (`renderSettings`/`renderExceptions`/`avatarComplexity`/
  `renderInfoRegion` flows, `renderDecisionFor`, `setAvatarRenderTime`,
  `recomputeAvatarComplexity`, cap loop starts only when the cap is
  offered). Decisions pinned in `~/workspace/linkpoint-u57/DESIGN.md`:
  D57.1 per-avatar setting beats the mode switch, mute list beats
  everything; D57.2 ONLY_SELF absolute for non-self, control avatars
  exempt from both hiding modes; D57.3 POST eligibility proxied by
  presence in the complexity map; D57.4 friendsAlwaysFull defaults ON;
  D57.5 event-driven recompute (no frame clock in core); D57.6 skirt
  proxied by the skirt local texture; D57.10 region notification is
  shell-side via pure `shouldNotifyRegion`. Gaps F57.1–F57.10 recorded
  in code (prim triangles, texture sizes, alpha pool, animated-object
  flag, surface area, media face count, skirt proxy, visibility rank
  needs U-61 camera, ART feed shell-side, header-only mesh costs).
  Real catches before landing: the particle ARC term uses the PARTICLE
  max age (`partMaxAge`, llvovolume.cpp:4329), not the system max age;
  the weighted-mesh ×1.2 applies to animated rigged meshes too
  (llvovolume.cpp:4179/4313 — golden corrected 1550 → 1610); a control
  avatar over the limit IS too complex (llvoavatar.cpp:8817 — the
  control-only-tooSlow rule lives in isVisuallyMuted, not isTooComplex).
  Verification: targeted 68/68 green; full suite **1111 run, 28 failures
  — all the known scripted-handshake 30 s timeout flake** (Offer 4,
  Offline 3, Orphan 2, Poser 7, Profile 7, SkinningBounds 3,
  TransactionHistory 2; zero U-57 failures; the 7 affected classes pass
  in isolation, 35/35); JVM live leg LIVE-LEG-OK on the local OpenSim
  (real login, 13 caps — no AvatarRenderInfo — official render defaults,
  **zero render-info requests in a 20 s window past the GET interval**,
  self stays FULL under a 99 ms ART feed and DO_NOT_RENDER, non-self
  DO_NOT_RENDER → SILHOUETTE, ALWAYS_RENDER beats maxComplexity 1,
  self tracked at complexity 0 with no POST entries). Honest limits:
  the sim→viewer UDP replies never arrive in this VM, so no ObjectUpdate
  ever reaches the live scene — the gatherer over real object/appearance
  traffic is proven by the scripted-socket session test (2496 total:
  2200 body parts + 296 attachment), not by the live leg; shell-side
  remainder (imposter draw, jelly tint, download suppression, warning
  bar, mode UI, settings persistence, exceptions floater, ART feed,
  visibility rank) is follow-up, never faked. Next §14 entry: U-58
  (in rank order after U-57).
- **U-58 Animesh (design §14) — LANDED 2026-11-30
  (main session), CORE SIDE. Remote main `2fe32317` (local `9942442`,
  tree `6799cbda`), claim `ea66c2d6` (local `ab373ee`). Suite 1111 → 1136
  (+25: Animesh store/settings + ObjectAnimation decode + 0x70 codec +
  gatherer goldens + session feed); konanc linux_x64 clean on the final
  tree (125 sources).** Independent animated objects attached to avatars
  (Catznip's performance-budget concern is the ARC half): the linkset
  root's 0x70 extended-mesh flag is the detector (single LE U32,
  `LLExtendedMeshParams`, official viewer llprimitive.cpp @ cf586871
  :2273–2285, re-verified live — see F328.5 note below); ObjectAnimation
  (High 30) feeds the subject-generic AnimationPlayer keyed by the
  object id; attached roots cost as control avatars (ARC +1250 base
  term + 1000 surcharge, goldens 2770) and join the owner's total, never
  the attachment list; in-world animeshes carry their own control cost
  with no avatar total; the U-57 only-myself filter exempts them.
  Built: `core/scene/Animesh.kt` (`ExtendedMeshParams`,
  `AnimeshSettings` — viewer defaults, `AnimeshObject` with the
  rigResolved settled/never signal, `AnimeshStore` flip-only on the
  root flag); `net/Wire.kt` (`ObjectAnimation = high(30)`) +
  `net/Messages.kt` (decode arm, Sender + AnimationList); `scene/Objects.kt`
  (`SimObject.extendedMeshFlags`, `isAnimeshRoot`); `scene/ObjectDecoder.kt`
  (0x70 branch in `parseExtraAt`, LE U32 via new `Bytes.u32At`, both Full
  and Compressed paths, short/lying payload drops the block); `scene/SceneStore.kt`
  (`linkRoot` — walks the linkset, stops at an avatar parent);
  `render/AvatarComplexityGatherer.kt` (control-avatar bucketing,
  `controlAvatarCost`); `ViewerSession.kt` (animesh store + settings
  flow, `onMessage` detection hook — animesh parts skip the attachment
  store — ObjectAnimation arm, `clear()`, `requestAnimeshRig`,
  `animeshPose`, `animeshBounds`, `renderDecisionInputs` isControlAvatar
  + complexity via `complexityFor`, control-avatar complexity map).
  Apple companion session 328 deep-verified the in-progress code:
  F328.3 applied (`renderDecisionInputs` reads complexity via
  `complexityFor`, so a control avatar's own cap can fire);
  F328.4 fixed (goldens were 1520/1500, omitting the +1250 base term —
  correct 2770, and the attached test was internally inconsistent);
  F328.5 REJECTED on verification (the 2273–2285 citation is correct:
  live re-fetch byte-identical, blob 70026 bytes per the GitHub API;
  lldatapacker.cpp lives at `indra/llmessage/`, packU32 at 446,
  unpackU32 at 462 — both citations re-verified, not changed).
  Targeted run caught three more before landing (all fixed): the store's
  settle guard (setRig/markRigResolved returned true after settling),
  the decoder's skip clamp (a lying entry length threw out of
  `Bytes.skip` and dropped the whole object), and a session-test pose
  assertion (the minimal .anim's joint has no keys, so the sampler
  correctly yields no pose — the test now awaits the animation reaching
  Entry). Verification: targeted 105/105; full suite 1136 run, 32
  failures — all the known scripted-handshake 30 s timeout flake
  (Offer 8, Offline 3, Orphan 2, Poser 7, Profile 7, SkinningBounds 3,
  TransactionHistory 2), 35/35 in isolation, zero U-58 failures.
  Live leg LIVE-LEG-OK vs local OpenSim: login ok, 13 caps, animesh
  settings at defaults, store empty after login (grid sends no 0x70 —
  the negative); scripted object traffic through the live session
  proves detection, the ObjectAnimation feed (subject registered),
  control cost 1020 (= 1000 surcharge + 0 unknown-mesh volume + 20
  child — the viewer drops an unknown mesh's cost before the +1250
  term), and ONLY_SELF exempting the animesh. Honest limits: detection
  over real grid traffic rests on the scripted tests (OpenSim sends no
  0x70); the control avatar has no avatar record; settings enforcement
  is shell-side; a killed linkset child does not recompute (same
  staleness class as U-57's attachment kills). Shell-side remainder
  (control-avatar draw, animesh bounds culling, settings enforcement,
  animesh UI, U-57 warning bar's animesh line) is follow-up, never
  faked. Next §14 entry: U-59 (in rank order after U-58).
- **U-59 Lua scripting / automation (design §14) — LANDED 2026-11-30
  (main session), CORE SIDE. Remote main `a3d63f06` (local `e33eb54`,
  tree `8206d0a5`), claim `e7ab320b` (local `e7c58b0`). Suite 1136 → 1161
  (+25: MacroDsl + MacroEngine + MacroSession); konanc linux_x64 clean on the final
  tree (127 sources).** Cool VL's in-viewer Lua scripting, reimplemented as
  user-driven macros, not unattended botting: D59.1 chose (b) a Kotlin-native
  macro DSL in common code — Lua is C and cannot live in KMP common code, and
  a full Lua via expect/actual would leave common code with an untestable
  interface (a stub, forbidden); the macro API (`MacroEngine`, `MacroActions`,
  `MacroSettings`) is engine-agnostic, so a future full-Lua actual can
  implement the same interface. Built: `core/macro/MacroDsl.kt` (`MacroSource`,
  `MacroCommand` — Say/Im/Teleport/Home/Sit/Stand/MoveItem/Wait/Print/Stop —
  `MacroCallbackKind`, `MacroCallback`, `MacroScript`, `MacroError`,
  `MacroOutcome`, `MacroRunResult`, `MacroParser` collecting all errors with
  line numbers, double-quoted strings with `\"`/`\\` escapes, `on chat` /
  `on im` with optional `from` filter); `core/macro/MacroEngine.kt`
  (`MacroSettings` — `# linkpoint-macro-settings v1`, per-account, survives
  disconnect; `MacroEnforcement` checked before every viewer action, fail
  closed, default AllowAll; unsafe sources — LSL, D-Bus — restricted to print
  + outbound chat only, no teleport/sit/stand/inventory/callback registration;
  LSL channel OFF by default, opt-in + prefix-gated `/lua`; deterministic
  1000-step budget, `wait` costs 1 step); `ViewerSession.kt` (`macros`,
  `macroSettings` flow, `macroEnforcement` var, `runMacro` /
  `runMacroCommand`, the `addChat` hook firing callbacks for inbound
  non-outgoing non-SYSTEM non-history entries, `macros.clear()` on connect).
  RLVa/no-bypass is a design constraint (U-42 duty, §15 R-07): every macro
  action routes through the same enforcement points as the equivalent manual
  action. Verification: targeted 25/25; full suite 1161 run, 38 failures —
  all the known scripted-handshake 30 s timeout flake (Offer 11, Offline 3,
  Orphan 2, Poser 7, Profile 7, SkinningBounds 3, TransactionHistory 2,
  ObjectProperties 3), 42/42 in isolation, zero U-59 failures. Live leg
  LIVE-LEG-OK vs local OpenSim: login ok, 13 caps, macro settings at defaults
  with the LSL channel OFF and no callbacks registered, a say macro on the
  live circuit, a print macro with its log, an on-chat callback answering
  scripted inbound chat through the live session, and an LSL line refused
  while OFF / accepted after opt-in. Honest limits: no variables,
  conditionals, or loops; no teleport/region callbacks; no real RLVa gate
  yet (AllowAll default — no RLVa code exists); no D-Bus input; scripts are
  NOT portable to/from Cool VL Lua; no background threads. Shell-side
  remainder (automation-script file + `/lua` console UI) is follow-up, never
  faked. Next §14 entry: U-60 (in rank order after U-59).
- **U-60 Text-only client mode (design §14) — LANDED 2026-11-30
  (main session), CORE SIDE. Remote main `f6c88047` (local `e6d25d0`,
  tree `cb4ae1e0`), claim `289e44a1` (local `fa73026`). Suite 1161 → 1189
  (+28: MessagesGrab + Gesture + GesturePlayer + TextModeSession);
  konanc linux_x64 clean on the final tree (131 sources).** The three
  small additive session verbs Apple session 332 named as gaps, pinned
  against the template (never invented): (1) touch/grab —
  `Messages.objectGrab` (Low 117, zerocoded) / `objectGrabUpdate` (Low
  118) / `objectDeGrab` (Low 119, Unencoded), SurfaceInfo variable
  block (1-byte count + UVCoord/STCoord/FaceIndex S32/Position/Normal/
  Binormal entries), `ViewerSession.touchObject` = the libomv
  `ClickObject` shape (grab + de-grab 50 ms apart), plus `grabObject` /
  `moveGrabbedObject` (full object id) / `releaseGrab`; (2) landmarks —
  `Messages.createInventoryItem` (Low 305) with Type = AT_LANDMARK (3),
  InvType = IT_LANDMARK (3), TransactionID all-zero, NextOwnerMask
  0x7FFFFFFF into the Landmarks folder (the sim builds the asset from
  the agent's position; no asset data, no position sent),
  `createLandmark` / `landmarks()` / `teleportToLandmark`
  (TeleportLandmarkRequest, Low 65); (3) gesture / animation-start —
  `startAnimation` / `stopAnimation` / `stopAllAnimations` over the
  proven `sendOwnAnimations` + `Messages.agentAnimation` (High 5, one
  batched message; stop-all is a pulse — the AO engine re-asserts on
  the next motion signal), `Gesture.parse` (LibreMetaverse v2, one
  field per line; strict — bad version / truncated / negative count /
  unknown step → null), `GestureFetcher` (ViewerAsset cap) +
  `GesturePlayer` (sequential steps; WaitForAnimation polls the
  sim-signaled set, capped at 30 s), `playGesture` / `playGestureAsset`.
  Plus the survey's open question, resolved: `TextModeSettings`
  (`# linkpoint-text-mode-settings v1`, per-account, shell persists) —
  every asset fetcher gains `enabled: () -> Boolean`, wired to
  `{!noAssetFetch}` for the session-owned fetchers; it gates DOWNLOADS
  only, ObjectUpdate → SceneStore → `nearby` keeps flowing. Verification:
  targeted 28/28, then 41/41 on the merged tree (28 U-60 + 13
  VoiceSignalingTest); full suite 1189 run, 47 failures — all the known
  scripted-handshake 30 s timeout flake (the U-59 set of 38 + all 9
  TextModeSessionTest), 9/9 in isolation, zero U-60 failures. Live leg
  LIVE-LEG-OK vs local OpenSim: login ok (first attempt "already logged
  in", retry ok), agent 602328bc-15b7-4a9b-b81a-27005d389ff4, 13 caps,
  touch / grab / move / release + landmark + animation toggles on the
  live circuit, gate ON → playGestureAsset false with zero asset GETs,
  gate OFF → the fetch fired and the unknown asset failed cleanly with
  a notice, session alive after. **This push also restored the U-59
  macro code and kept the voice gate:** commit 5569886f (built from the
  stale e7c58b0 snapshot) had wiped MacroDsl/MacroEngine + both macro
  tests off main, so main claimed U-59 LANDED while the code was gone
  (honest suite on main 1136, not 1161); the voice-gate hunks
  (VoiceTypes.kt + VoiceSignalingTest.kt) were applied to the working
  tree — never the ViewerSession.kt hunk, which would have clobbered
  the macro wiring — and the code push carried the 4 macro files as
  restorations alongside the 15 U-60 files (remote tree == local tree
  `cb4ae1e0`, verified by independent readback). Honest limits: the two
  shells (native SwiftUI text shell, Kotlin/JVM CLI shell) are
  shell-side follow-up, never faked; no gesture trigger table yet
  (playback by explicit item id only); no drag-path helper; `playGesture`
  needs the item in loaded inventory; the live leg proves the gesture
  fetch-failure path for an unknown asset — real gesture playback is
  proven in the scripted session test. Next §14 entry: U-61 (in rank
  order after U-60).
- **U-61 Camera presets + LEAP-style camera API (design §14) — LANDED 2026-11-30
  (main session), CORE SIDE. Remote main `fe95aaba` (local `c32d129`,
  tree `9e63fb91`), claim `ce004606` (local `a117d74`). Suite 1189 → 1218
  (+29: CameraTest 20 + CameraSessionTest 9); konanc linux_x64 clean on
  the final tree (133 sources).** Official viewer 6.4.2 presets as pure
  data (`scene/Camera.kt`): Front (2.2, 0, 0)/(0, 0, 0), Rear (-3.0, 0,
  0.75)/(1.0, 0, 1.0), Side (-1.0, 0.7, 0.5)/(1.5, 0.7, 1.0) — pinned
  from the viewer preset files at cf586871 — plus Penny Patton
  over-the-shoulder Left/Centre/Right (scale 1.5, Inara tutorial table);
  FoV 1.047197551 rad (60°), zoomFraction 0.90322577953338623, offsetScale
  1.0. Resolve follows the viewer's third-person math
  (`llagentcamera.cpp` 26.5.1, `calcCameraPositionTargetGlobal`): camera
  offset × zoomFraction × offsetScale, rotated into the avatar frame;
  focus offset unscaled. The `CameraOffset` KDoc is clarified (x =
  forward axis, negative = behind — the stored values were already
  verbatim). Session surface (D56.5/D60.4 pattern): `cameraPresetSettings`
  + `cameraState` StateFlows, apply/save/delete/reset, live-camera drive,
  `# linkpoint-camera-presets v1` format (shell owns the file, core owns
  the format); default active preset "Rear View". LEAP read-out
  (`scene/LeapCamera.kt`): `LLAgent` / `getCamera` reply map — `position`,
  `rotation` [x,y,z,w], `fov` (radians), `focus_position` — pinned from
  official viewer 26.5.1 (a29aae20). Survey corrections established in
  this chunk and recorded in KDoc/DESIGN.md: `getCamera` exists at
  cf586871 too (3 hits in `llagentlistener.cpp`) — it is NOT 26.5-new in
  code, 26.5's note announced it; the preset-file zoomFraction is
  0.90322577953338623 (the survey's 0.9 is the rounded settings default);
  first-person default resolved as D56.4 (mouselook is a mode, avatar
  visibility follows `ViewerMode.firstPersonAvatarVisible`). Verification:
  targeted 29/29; full suite 1218 run, 55 failures — 54 the known
  scripted-handshake 30 s timeout flake + 1 timing-sensitive Inventory
  UUID assertion, verified message-by-message, 60/60 in isolation across
  the 12 failing classes, zero U-61 failures. Live leg LIVE-LEG-OK vs
  local OpenSim: login ok (first attempt "already logged in", retry ok),
  agent 602328bc-15b7-4a9b-b81a-27005d389ff4, 13 caps; presets resolved at
  the live region position (Rear/Side/Front/Penny Patton), LEAP
  `getCamera` read-back over the live state, custom save/apply/delete/
  reset. Honest limits: the two shells (camera floater, FoV slider) are
  shell-side follow-up, never faked; the LEAP transport (child process,
  stdin/stdout LLSD pumps) does not exist in core; Kokua's five extra
  presets (Left/Right/Top/FPS/Nearer) are unpinned — 6+ failed pin
  attempts, follow-up from a Kokua 6.4.2-era tree or RLV defaults, values
  never invented; orbit controller is U-66's job; `setCameraParams` /
  `removeCameraParams` (follow-cam, permission-gated) not in scope; the
  viewer's live camera adds `mThirdPersonHeadOffset` on top of the frame
  centre, which the core does not model (resolve starts from the avatar
  root position). Next §14 entry: U-62 (in rank order after U-61).
- **U-62 Parcel/group voice moderation + AI noise suppression (design §14) — LANDED 2026-12-01
  (main session), CORE SIDE. Remote main `17c9be78` (local `606dee9`,
  tree `2df47a4c`), claim `b23b359b` (local `b05cee6`). Suite 1218 → 1260
  (+42: VoiceModerationTest 20 + VoiceProcessingSettingsTest 5 +
  TrustRankTest 6 + VoiceSignalingTest 4 + VoiceSessionTest 7); konanc
  linux_x64 clean on the final tree (136 sources).** Official viewer 26.2
  moderation (`voice/VoiceModeration.kt`): `isNearbyChatModerator` verbatim
  from `llnearbyvoicemoderation.cpp:197-224` @ cf586871 — WebRTC region +
  spatial channel only + voice-connected; restricted parcel → owner with
  `GP_SESSION_MODERATOR` 1<<37 (`roles_constants.h:146`), else estate
  manager / region owner (`llviewerregion.cpp:942-947`); parcel flags
  `PF_ALLOW_VOICE_CHAT` 1<<29 / `PF_USE_ESTATE_VOICE_CHAN` 1<<30
  (`llparcelflags.h:62-63`). `SpatialVoiceModerationRequest` cap (WANTED
  27 → 28) with the four operand POSTs (`mute`/`unmute` + `agent_id`,
  `mute_all`/`unmute_all` without; fire-and-forget, result over SLData
  `"m"` frames); self-moderator-mute event (`VoiceEvent.SelfModeratorMuted`)
  + PTT cut, unmute never re-enables the mic; the `"m"`-before-join race
  held in a pending map, applied on join, no phantom participant.
  RegionHandshake now keeps `SimOwner` + `IsEstateManager` (the decode was
  discarding both); ParcelProperties `ParcelData` carries `ParcelFlags` +
  `GroupID` + `IsGroupOwned` into `ParcelInfo`. Voice-processing settings
  (`voice/VoiceProcessingSettings.kt`): echo cancellation / AGC / noise
  suppression 0..4, viewer APM defaults (1/1/4 = VeryHigh,
  `llwebrtc.cpp:579-612`), `# linkpoint-voice-processing-settings v1`
  tolerant format, `VoiceEngine.applyVoiceProcessing` default no-op, applied
  at join and on update — the APM itself is the engine's (U-32's half),
  never faked here. Trust ranks (`voice/TrustRank.kt`): VRChat's ladder as
  a client-side display badge + local defaults from account age / friends /
  shared groups / locally muted; thresholds are Linkpoint-chosen, labelled
  so; never moderation power. Session surface (D56.5/D60.4 pattern):
  `voiceProcessingSettings` StateFlow + load/update/serialize,
  `moderationContext()` from live session state (`isSpatialChannel`
  tracked at join, never hardcoded), `trustRankFor()`, moderate verbs on
  session + controller. Verification: targeted 76/76; full suite 1260 run,
  55 failures — ALL 55 the identical known scripted-handshake 30 s timeout
  flake, verified message-by-message, zero U-62 failures (the self-mute
  event test needed three rounds: caps count 28, 30 s waits, then the real
  cause — the events flow has replay=0, so the collector must subscribe
  before the emission, test-scope launch + `yield()`; the in-suite
  starvation traces to leaked scopes from failing session tests saturating
  Default — a suite-hygiene follow-up). Live leg LIVE-LEG-OK vs local
  OpenSim: login ok (first attempt "already logged in", retry ok), agent
  602328bc-15b7-4a9b-b81a-27005d389ff4, 13 caps, no moderation cap (OpenSim
  has none — the honest limit); RegionHandshake SimOwner/IsEstateManager
  carried through; availability resolved to WebRtc; estate branch through
  the real predicate; verbs false with no cap; settings round-trip; trust
  ranks from live session data. Honest limits: shell UI (Conversations
  moderation menu, nameplate badge, settings UI) is follow-up; the engine
  APM (WebRTC AudioProcessing::Config, Windows Voice Clarity, Apple
  VoiceProcessingIO) is U-32's half; OpenSim cannot prove moderation —
  pending a real grid; god level is open (O62.1 — no wire source in this
  core); the base never requests parcel properties (no ParcelProperties
  event arrived in 10 s live — follow-up: send ParcelPropertiesRequest on
  region entry); availability resolves asynchronously (connect launches
  onRegionEntered without awaiting it). Next §14 entry: U-63 (in rank
  order after U-62).
- **U-63 i18n — English / French / Japanese UI (design §14) — LANDED 2026-12-01
  (main session), CORE SIDE. Remote main `b72d1104` (local `821856c`,
  tree `e2d3b62e`), claim `f16bce33` (local `1051e68`). Suite 1260 → 1291
  (+31: LanguagePreferenceTest 6 + LanguageResolverTest 10 +
  StringsTableTest 9 + LanguageSessionTest 6); konanc linux_x64 clean on
  the final tree (142 sources).** Strings inventory extracted over the 22
  mockup screens (145 screen candidates + 268 shared, hand-curated):
  **346 keys**, en/fr/ja complete with variable parity asserted by the
  generator. Core table is hand-rolled (`core/i18n/StringsTable.kt`,
  D63.1 — zero new dependency; Lyricist would pull KSP and is
  Compose-first, moko-resources 0.27.1 would add a third-party
  dependency). `LanguagePreference` (`# linkpoint-language-preference v1`,
  ViewerMode precedent — stored catalogue code, `"default"` = system) +
  `LanguageResolver` (exact → parent → same-language region → English;
  zh-CN → zh-Hans, zh-TW → zh-Hant, pt-PT reads pt-BR, no/nn → nb) +
  `gridCode`. `UpdateAgentLanguage` in Caps WANTED (28 → 29) +
  `ViewerSession.updateAgentLanguage()` POSTs `{language,
  language_is_public}` after login / region change / preference change;
  language change sets `PurgeCacheOnNextStartup` (EXT-8308).
  Locale seam (`base/Locale.kt` expect + JVM/Android/native/Apple
  actuals; Apple UNVERIFIED-ON-APPLE). 40 emission sites routed through
  `t()` (all 27 inventoried core-owned messages + teleport status texts +
  force-closed chat system message); en text word-for-word the old
  literals. fr/ja are hand-written first-pass (D63.5 — not machine
  output); native-speaker review owed before release. Verification:
  targeted 37/37; full suite 1291 run, 61 failures — ALL 61 the identical
  known scripted-handshake 30 s timeout flake, verified
  message-by-message, zero U-63 failures (the routed-notice test needed
  two rounds: first it took the first error notice — a flaked handshake's
  circuit error — then the specific-notice wait timed out because a plain
  `launch` + `yield()` does not guarantee the collector has subscribed
  before `tryEmit` on the replay=0 flow; fixed with `launch(start =
  CoroutineStart.UNDISPATCHED)`, the MockGridSoundTest precedent). Live
  leg LIVE-LEG-OK vs local OpenSim: login ok (first attempt "already
  logged in", retry ok), agent 602328bc-15b7-4a9b-b81a-27005d389ff4, **14
  caps — OpenSim 0.9.3.0 DOES offer UpdateAgentLanguage once requested**
  (the old "13 caps, no language cap" baseline was a request gap, not a
  grid gap); the cap POST to the real cap URL answers true (2xx) — the
  post path is proven live, not only by unit tests; preference round-trip
  (defaults → fr → serialize → load → clear) on the live session; purge
  flag set on change, cleared by the shell verb; table through the
  resolved language (en/fr/ja); routed notice en-identical. Side finding:
  a routed notice follows the resolved language — with the preference on
  ja the preset error renders in Japanese, which is the live switch
  working as designed. Honest limits: per-shell catalogues (Apple
  xcstrings, Android values-fr/values-ja, WinUI .resw, Qt .ts) are
  follow-up; Apple locale actual unverified; fr/ja first-pass pending
  native-speaker review; appearance-parameter names, EventQueue error
  strings, and German (first community catalogue) are follow-ups. Next
  §14 entry: U-64 (in rank order after U-63).
- **U-64 In-viewer account creation (design §14) — LANDED 2026-12-01
  (main session), CORE SIDE. Remote main `0f915818` (local `c9086b2`,
  tree `002f389d`), claim `bbf35e1e` (local `704026e`). Suite 1291 → 1306
  (+15: JoinFlowTest); konanc linux_x64 clean on the final tree (143
  sources).** Core half of the official viewer 26.5 join flow, every
  value pinned from the viewer's own main branch (read 2026-12-01):
  `core/login/JoinFlow.kt` — the four Join/ToS URLs + forgot-password
  URL as constants (JoinURL `https://join.secondlife.com/`,
  TermsOfServiceURL, TermsAndConditionsURL, PrivacyPolicyURL, all
  from `settings.xml`; forgot-password `http://secondlife.com/account/request.php`
  from `panel_login.xml`, http as shipped) + floater geometry (1024x768,
  overlay 0.8) + the `secondlife:///app/floaterjoin/` scheme/action
  parser (5 actions; `join` takes params[1]/params[2], percent-decoded,
  extras ignored — `LLFloaterJoinHandler` parity, `isSensitive()`) +
  the system-grid gate (`isSecondLifeLoginServer` — Agni/Aditi pass,
  OSgrid/Kitely/Mock/custom fail; a custom grid on a `lindenlab.com`
  login URL passes, D64.2) + the credential-prefill contract
  (`CredentialPrefill`, mirroring `setCredentialFields` — remember-name
  + remember-password true, then normal login hashing). `Join` and
  `CredentialPrefill` both redact the password in `toString()` (D64.4
  — the no-log rule is structural). Deliberate tightening (D64.3):
  blank username / empty password refused. No unverified-account reason
  invented (D64.6): unknown reasons surface the grid's message
  verbatim, but for a KNOWN reason the curated message wins — so if
  Linden reports an unverified account under `key`, the user sees the
  generic bad-credentials text. No Registration API, no signup client,
  no web-view seam in core; no age wording (ToS age floor unpinned).
  Verification: targeted 15/15; full suite 1306 run, 61 failures —
  ALL 61 the identical known scripted-handshake 30 s timeout flake,
  zero U-64 failures; konanc linux_x64 rc=0, 0 errors, 143 sources.
  Live leg LIVE-LEG-OK vs local OpenSim: login ok (first attempt
  "already logged in", retry ok), agent 602328bc-15b7-4a9b-b81a-27005d389ff4;
  the live grid offers NO create-account entry (correct — not a system
  grid); Agni/Aditi offer it; constants exact; join handoff parses +
  prefills with the password never logged; prefill builds a normal
  LoginRequest (`$1$` hash). Honest limits: the web frame is shell
  follow-up on all five platforms (modal sheet, 1024x768 reference,
  0.8 overlay, interceptor calling `JoinFlow.parse`); Apple actuals
  UNVERIFIED-ON-APPLE; ToS age floor unpinned; forgot-password URL is
  http as shipped; the gate is the host check, not a grid-manager
  system-grid list. Firestorm 7.2.5 re-checked: no join floater (its
  base predates 26.5). Next §14 entry: U-65 (in rank order after U-64).
- **U-65 Omnifilter + CmdLine (design §14) — LANDED 2026-12-01
  (main session), CORE SIDE. Remote main `679aebeb` (local `aeda00d`,
  tree `d71b5b92`), claim `aa976260` (local `3062b74`). Suite 1306 →
  1362 (+56); konanc linux_x64 clean on the final tree (147 sources).**
  Firestorm 7.2.5's Omnifilter (Zi Ree, 2025) + CmdLine (Phoenix
  inheritance), core side only, both halves pinned from Firestorm's
  own source (re-read 2026-12-01): `core/filter/MessageRule.kt` —
  needle model + `MessageRuleEngine` (first enabled rule in user
  order wins, one match per message; 13 types with Firestorm eType
  ordinals; sender regex = FULL match, content regex = partial/search;
  empty content matches anything; empty type set matches ANY type;
  case-insensitive lowercases both sides for Exact/Substring, regex
  icase on the originals; invalid regex never matches; new-rule
  defaults = Firestorm `newNeedle`; dialog haystack carries
  `\nbutton_name=<label>` lines; `parseOfferRegion` splits the
  SLURL description on "/" (7 tokens, region = token -4,
  URL-unescaped) and reads `located at <region> <` on OpenSim;
  ScriptError has an enum value + no hook — dropped, D65.2),
  `core/filter/OmnifilterSettings.kt` (LLSD XML store, `# linkpoint-omnifilter`
  v1, `enabled` + `selected` + `rule_sets`, "Default" always exists,
  cannot be removed; parse tolerant, fails safe to OFF), `core/filter/OmnifilterNotecard.kt`
  (Firestorm notecard import/export, header + version ≤ 4 validated;
  owner always read — Firestorm's owner-only-when-enabled quirk NOT
  reproduced; duplicate names rejected), `core/cmdline/CmdLine.kt`
  (word table = Firestorm 7.2.5 shipped defaults; first-word/args
  parsing; `gtp` position parse; `rolld` 1d6 default, dice 1..100,
  faces 2..1000; small arithmetic evaluator for `calc`; camera
  `pos|focus|roll` spec; `CmdLineSettings` `# linkpoint-cmdline` v1,
  empty word disables that command). `ViewerSession.kt` hooks:
  chat/IM replace-or-drop on ChatFromSimulator (local/object) + IM
  dialogs 0/17/19 (dropped lines never reach chat history / `_chat` /
  macro callbacks, D65.3); auto-answer for ScriptDialog (label→index,
  exact then case-insensitive; textbox dialogs answered as chat on
  the dialog's channel, empty → "true"), inventory offers, group
  invites, lures, friendship offers, LoadURL suppression; group
  notices auto-answer the attachment ONLY, notice always lands
  (D65.6); ScriptPermissions never auto-answered (D65.5); TP Request
  (dialog 26) has a model type but no v1 hook (D65.4). RLVa gate:
  `macroEnforcement.check("omnifilter-reply")` beside the match, fail
  closed. CmdLine verbs: `runChatCommand` (20 v1 words: gtp/gth/flr/
  tph/mapto/dd/key2name/offertp/calc/cpcampos/pstcampos/rolld/bw/cao/
  clrchat/tp2cam/tp2//touch//siton//standup), `sendChatLine` (channel-0
  only, D65.15; consumed reports go out as `system()` lines, D65.13),
  `setDrawDistance`/`drawDistanceMeters` (16..1024 m, per-login,
  pushed via AgentUpdate, D65.10), `setBandwidthKbps`/`bandwidthKbps`
  (50..3000 KBPS, rescales DEFAULT_THROTTLE, pushed via AgentThrottle;
  handshake arms re-send current target, D65.11), `clearChat`,
  `importOmnifilterRuleSet` (duplicate names rejected),
  `exportOmnifilterRuleSet`, `clearFilterLog`. Camera paste inverts
  U-61's resolve at zoom 1 / scale 1 into a "CmdLine" preset; roll
  recorded, not applied. `offerTeleport` gained an internal report
  flag so `offertp` reports in its own words. Delayed auto-answers
  (0–3 s) fire only while still connected. Ships OFF (Omnifilter) /
  ON (CmdLine). Deferred: take/package family, /media, /music,
  rezplat, /zoffset*, trkpos (D65.14). Verification: targeted 56/56;
  full suite 1362 run, 77 failures — ALL 77 the identical known
  scripted-handshake 30 s timeout flake at `enterSimulator:987`
  (16 are the new OmnifilterSessionTest tests, which fail at
  `session.connect()` before any U-65 code runs and pass in
  isolation), zero U-65 logic failures; konanc linux_x64 rc=0, 0
  errors, 147 sources. Live leg LIVE-LEG-OK vs local OpenSim: login
  ok (first attempt "already logged in", retry ok), agent
  602328bc-15b7-4a9b-b81a-27005d389ff4; drop rule kept the spam line
  out of chat (filter log recorded it); replace rule rewrote the line
  as `Omnifilter Replacement: [filtered]`; filter off, the line
  passes through unchanged; `dd 300` set the draw distance with
  AgentUpdate far=300 on the wire; `tph` sent TeleportLandmarkRequest;
  `calc 2 + 3 * 4 = 14`. Honest limits: script-dialog auto-answer
  rests on unit tests (the live grid cannot produce a dialog on
  demand); scripted socket never transmits (JVM UDP sends refused in
  this VM); region name stays null on the hybrid so live rules don't
  gate on region; `calc` is a small evaluator, not Firestorm's full
  engine; camera roll recorded not applied; CmdLine/filter reports
  not yet in the U-63 i18n table; Apple actuals UNVERIFIED-ON-APPLE;
  shell follow-up on all five platforms (rule editor + rule-set
  manager UI, filter-log surface, CmdLine settings UI, notecard
  inventory write). Next §14 entry: U-66 (in rank order after U-65).
- **U-66 Director — keyframed machinima camera (design §14) — LANDED 2026-12-01
  (main session), CORE SIDE. Remote main `63b2ca34` (local `10c8fea`,
  tree `ea642a77`), claim `d865c2c2` (local `2b73cdf`). Targeted 85/85;
  full suite 1427 run, 86 failures — all the identical known
  scripted-handshake 30 s flake at `enterSimulator:1035`, zero U-66
  failures; konanc linux_x64 clean on the final tree (153 sources).**
  Aurora 0.9.10's Director (PR #3815; survey session 338 + companion
  re-verification session 368, 59/59 vectors; WinUI shell spec session
  177), core side only: `core/scene/Director.kt` (DirectorTrack /
  DirectorKeyframe / DirectorLockTarget, picture formats, track lens,
  isolation, validation, pace model), `DirectorSampler.kt` (Catmull-Rom
  on segment-local u + straight lines; canonical vector (5, 11.25, 0)
  verified by test), `DirectorPlayback.kt` (idle → 2 s delay → playing
  → last view held 1 s → idle; Escape/stop ends, Loop restarts with
  delay per loop, stop-keyframe hold + resume, teleport/region-crossing
  ends playback, return to pre-play view), lock resolver (centre-of-view,
  0.15 s exponential smoothing, 0 for dance steps; missing target plays
  free), RLVa gate via `macroEnforcement.check("director-*")` (allow-all
  until U-42; checked at start AND per scrub/lock AND per playback tick),
  recorder seam (real-time frame clock, late frame repeated; shell
  encodes; ffmpeg user-supplied, never shipped; Apple platform capture),
  `DirectorPersistence.kt` (`linkpoint-director` v1 LLSD, core owns
  format, shell owns file), `OrbitCamera.kt` (pure orbit/dolly/pan
  controller — the mode value becomes a controller), roll-aware
  `CameraState.lookAt(..., roll)` + `withRoll` + `rollRadians` (F368.4),
  stale KDoc fixes at `GameControl.kt:48` + `RenderMode.kt:332` (F368.1).
  Playback writes through the camera state of record (no second camera
  state, F368.3); keyframe capture shares the U-65 CmdLine `pos|focus|roll`
  spec (F368.5); `CAMERA_PASTE` applies the pasted roll (the D65.9
  "recorded, not applied" note is superseded) and `CAMERA_COPY` reports
  the live roll. Positions are GLOBAL (D66.1); per-keyframe lock targets
  (D66.2); DoF track-level (D66.3); lock steers rotation only (D66.4);
  persistence per `linkpoint-pose` precedent (D66.5); recording
  shell-side (D66.6); no new event kind (D66.7); RLVa gate (D66.8);
  AgentUpdate camera centre follows the playback camera during playback
  only (D66.9 — the sim streams around the view); script-camera
  precedence (D66.10); uniform Catmull-Rom (D66.11); pace (D66.12);
  focus (D66.13); lock smoothing (D66.14); roll (D66.15); capture shares
  the CmdLine spec (D66.16); orbit pure core math (D66.17); notices plain
  strings (D66.18); C-ABI reservation proposed-only (D66.19); time edit
  moves only that keyframe (D66.20); playback frames mode Flycam (D66.21);
  publish stops playback (D66.22); duration/time invariant (D66.23);
  `addKeyframe` places at the keyframe's own time (D66.24). Two real
  defects found by the U-66 tests and fixed in the chunk: the pace edits
  scaled durations without moving times (D66.23), and `addKeyframe`
  re-timed a capture to the end, duplicating the last keyframe's time
  (D66.24). Scope guards: a local camera tool — never moves the avatar,
  never sends the track/playback state to the grid, never shows another
  avatar's name; recording is local capture only. U-72 (replay) is
  separate — the playback clock is reusable by it, not re-implemented
  there. Verification: targeted 85/85 (DirectorTest, DirectorPlaybackTest,
  CameraTest, DirectorSessionTest); full suite 1427 run, 86 failures —
  verified programmatically, all 86 the identical known
  scripted-handshake 30 s timeout flake at `enterSimulator:1035`, zero
  U-66 failures, zero non-handshake failures; konanc linux_x64 rc=0, 0
  errors, 153 sources. Live leg LIVE-LEG-OK vs local OpenSim: login ok
  (first attempt "already logged in", retry ok), agent
  602328bc-15b7-4a9b-b81a-27005d389ff4; valid track publishes, invalid
  rejected; scrub to 4.5 s published the sampled view (5, 11.25, 0);
  capture appended a keyframe at 4.5 s; play moved the camera along the
  track live; AgentUpdate camera centre followed the playback camera on
  the wire; stop returned the camera to its pre-play view; a teleport
  session ended playback; the live lock steered the camera at the self
  avatar; the track round-tripped through the `linkpoint-director` v1
  record. Honest limits: script-camera precedence is a core decision, not
  a viewer-pinned fact; Catmull-Rom tangent weighting by segment duration
  unverified (G-U66-5); the recorder seam rests on unit tests — no
  encoder exists in this sandbox; Director notices not yet in the U-63
  i18n table; Apple actuals UNVERIFIED-ON-APPLE; shell follow-up on all
  five platforms (timeline strip + window, in-world path drawing, format
  bars + rule-of-thirds overlay, green-screen key color, free-camera +
  photo-window integration, undo/redo 100 steps, recorder UI). Next §14
  entry: U-67 (in rank order after U-66).
- **U-67 Recording-consent privacy flag (design §14) — IN PROGRESS (goal:linkpoint-viewer-for-apple-platforms-continual-development, 2026-12-01), CORE SIDE.**
  WolfViewer 7.2.5.113 "Space Dragon" (survey session 339 + companion 369, 52/52 vectors; WinUI shell spec session 178; iOS cycle-22 piece `.pendingBase`; C-ABI pre-stage in linux-seed header :4631+). Core side only: own preference `RecordingConsentSettings` (`doNotIncludeMe`, default false) in core beside `transcriptConsent`, `# linkpoint-recording-consent v1` format (core owns format, shell owns file); per-avatar `recordingOptedOut: Boolean?` presence attribute on `NearbyAvatar` (null = unknown); session surface (`recordingConsentSettings` flow + setter/loader/serializer, `recordingOptedOutFor`, `recordingOptedOutCount`); four `recording_consent.*` i18n keys via the U-63 generator. No carrier in v1 (no wire form exists; AgentUpdate state-byte refuted; no grid service on SL; OpenSim has no channel) — the flag never travels to the grid; no WolfViewer interop claimed. Grey-shape enforcement is U-73's (capture-mode override), not this chunk's. Next §14 entry: U-68 (in rank order after U-67).
- **Automated bug/log reporting — core diagnostics package (Joe's order, Dec 1, 2026) — LANDED 2026-12-01 (Apple goal session 381), CORE SIDE. Remote main `002f76433` (local `3076d7d`, tree `07093ef8`), claim `95e6a5e10` (local `053b809`). Full commonMain JVM compile clean (warnings only, all pre-existing); DiagnosticsTest 9/9 + HttpContractTest 9/9 (seam guard) via standalone kotlinc 2.4.21 (session381-verify.sh; the script needed two fixes en route: `-Xcommon-sources` files must ALSO be free arguments, and the test runtime classpath needs kotlin-stdlib.jar).**
  Spec: bug-reporting-spec.md (Android goal hidden_files) + queued mirror target in MIRROR-STATE.md. Additive-only new package `app.linkpoint.core.diagnostics`: `LogBuffer` (300-line atomicfu ring) + `LpLog` facade, `BugReport` schema v1 (@Serializable), `ReportRedactor` (strips password/token/secret assignments, Authorization headers, session-id/secure-session-id before queueing), `DiagnosticsReporter` over the core `Http` seam (`capture` synchronous/non-suspending, `flush` POSTs JSON and drops only on 2xx, `pendingJson`/`restorePending` shell persistence seam; default endpoint the public Vercel ingest `https://linkpoint-reports.vercel.app/report`). Code + `DiagnosticsTest` pre-written + verified by the mirror parent, staged at Android goal `hidden_files/bug-reporting-core/`; this session re-verified against the post-U-66 tree (remote `7336281c` at claim time) and landed it. Note: the push chain also carried the main session's U-67 claim `7e37bfd` (recreated `23e42047f`) — it landed in the local tree mid-verification, so the chain push preserved local history exactly rather than rebasing around it. Mirror cycle (five shells, PC bridge leg first) starts after cycle 32 closes AND this package is on base main — it now is. Shell follow-up: uncaught-exception capture per platform, `bug-reports/` file queue, flush on capture/launch/login, LpLog feeding, settings toggle default ON + endpoint override, MANUAL report button; Vercel ingest function deploy still owed (until then shells queue on-device).
- **U-29 PBR material overrides end-to-end (design §14) — LANDED 2026-11-29
  (main session), CORE SIDE. Remote main `6cb5e181` (local `c944928`,
  tree `a5566e46`), claim `a49448f7`. Suite 761 → 823 (+62: 58 U-29
  tests + 2 agentUpdate template-shape tests + 2 flush integer-success
  tests); native konanc linux_x64 clean, 109 sources.** The core side
  of §14's PBR entry: the Phase 4 end-to-end chain the Android trunk
  already carries (design §6, steps 2–7) ported into the base — the
  glTF material asset model + ViewerAsset fetch (AT_MATERIAL 57), the
  GenericStreamingMessage 0x4175 per-face override codec arm +
  override store, the ExtraParams 0x80 per-face base material ids,
  the override → base → sDefault resolve rule with the
  effective-texture helpers, and the ModifyMaterialParams outbound
  write path (MaterialWriter) — the Filament draw itself stays
  shell-side, named below.
  Survey: the base had no material model, no 0x4175 arm, no 0x80
  ExtraParams handling, no ModifyMaterialParams writer, no
  ObjectExtraParams/ObjectDelete builders, and Caps.WANTED lacked
  ModifyMaterialParams (it had RenderMaterials). The Android trunk
  carries the full chain (its GltfMaterial/MaterialWriter/0x4175
  dispatch/0x80 params/ModifyMaterialParams) and was the port source;
  the PC bridge's interim shader applies none of it.
  Built: new `scene/GltfMaterial.kt` (GltfMaterial model +
  parseAsset/parseGltf/toGltfJson + MaterialOverride +
  parseOverridePayload + renderMaterialPayload/
  parseRenderMaterialParams + ResolvedPbr + effective texture fns +
  MAX_TES 45 + PARAMS_RENDER_MATERIAL 0x80 +
  MAX_RENDER_MATERIAL_IDS 14); new `scene/MaterialWriter.kt`
  (queueModify/queueApply/clear/buildRequest/flush,
  MAX_MATERIAL_UPDATES 255); `scene/AssetFetcher.kt` gained
  MaterialFetcher (ViewerAsset `/?material_id=<uuid>`, AT_MATERIAL
  57, cache + failure memory); `scene/Objects.kt` SimObject gained
  `materialIds: Map<Int, Uuid>` + `mediaTextureIds: List<Uuid>`;
  `scene/SceneStore.kt` gained overrides map + `applyOverride`
  (wholesale replace — unlisted faces' overrides nulled, per
  viewer) + `overridesFor` + `withMaterials` + clear/kill cleanup;
  `scene/ObjectDecoder.kt` gained the 0x80 arm in `parseExtraAt`
  (malformed block drops the block, not the object) wired into both
  full() and parseCompressed(); `net/Wire.kt` gained
  `GenericStreamingMessage = high(31)`, `ObjectDelete = low(89)`,
  `ObjectExtraParams = low(99)`; `net/Messages.kt` gained
  `Incoming.GenericStreaming` + parse arm + builders `objectAdd`/
  `objectExtraParams`/`objectDelete` (field-verified against
  message_template.msg); `net/Caps.kt` WANTED gained
  `ModifyMaterialParams`; `ViewerSession.kt` gained
  `materialFetcher`, `materialWriter`, `materialUpdatesPending`/
  `materialFlushNeeded` StateFlows, `unknownStreamingMethodsSeen`,
  `onGenericStreaming` (0x4175 → `scene.applyOverride`),
  `resolveFaceMaterial`/`requestFaceMaterial`/
  `queueFaceMaterialModify`/`queueFaceMaterialClear`/
  `queueFaceMaterialApply`/`flushMaterialUpdates`, per-login
  clearing of fetcher + writer.
  Audit findings folded in before landing: **F266.1** (functional —
  the 0x80 wire form is U8 count + sparse (te_idx, UUID) pairs,
  max 14, NOT "U32 count + dense UUIDs"; verified against the
  official viewer @ cf58687; parser/encoder/tests/SimObject
  rewritten to the sparse form); **F266.2** (writer now accepts
  the empty-gltf_json clear form and side −1); **F267.2**
  (parseGltf now records a transform for every slot, identity
  when texture-less); **F267.3** (flush() catches
  IllegalArgumentException from a non-XML 200 reply and returns
  false). **F267.1 and F268.1 were WITHDRAWN (F269.1/F269.2)** —
  both claimed a template LLQuaternion is 4 floats; the message
  system packs it as 12 bytes (viewer
  lltemplatemessagebuilder.cpp addQuat: packToVector3,
  sizeof(LLVector3); libomv PacketSourceGenerator:
  LLQuaternion => 12, Quaternion(bytes, i, true), i += 12 —
  re-verified in the local libomv tree). The 4-float "fixes"
  applied to agentUpdate and objectAdd were live regressions and
  were reverted before landing; the two new template-shape tests
  now pin the correct 114-byte AgentUpdate (camera centre 57,
  ControlFlags 109) and the packed rotation. **Lesson recorded:
  a template-field size claim needs the message-system
  implementation (builder or generated packet code), not the
  type name.** The Android trunk's 3-float agentUpdate/objectAdd
  rotations were correct all along — no trunk action there.
  Live leg (local OpenSim): production login + **13 caps**
  (ModifyMaterialParams newly offered by this OpenSim);
  in-process chain on production code (LLClientView-shaped
  ObjectUpdate with sparse 0x80 block → decoder → store →
  0x4175 override wins over base). A prim carrying the 42-byte
  sparse 0x80 block was seeded into the grid DB: OpenSim loaded
  it ("Loaded 1 objects") and re-persisted it **byte-for-byte
  identical** through a shutdown save cycle. A real
  ModifyMaterialParams POST for the seed prim was **accepted
  (200, success as integer 1)** — the flush at first read that
  as a refusal (boolean-only success check), fixed live:
  flush() now accepts boolean true OR integer 1, with tests
  pinning both. A real ViewerAsset material fetch for a missing
  id returned HTTP 404 and the failure was recorded (the
  request path works live; no prim.mat asset exists on this
  grid, so the envelope form — XML vs binary/notation — stays
  unpinned). **OpenSim does not persist the override**: after
  the accepted POSTs and a shutdown save cycle MatOvrd stayed
  NULL and the grid log is silent — its handler answers success
  without writing the override to the database (in-memory-only
  at best); the 0x4175 echo is unobservable in this VM. Seed
  removed; region back to 0 prims; final login healthy.
  Seed gotcha, again: the seed template's DynAttrs='' (empty
  string) throws InvalidCastException in DAMap.ReadXml and the
  prim fails to load — DynAttrs AND sopanims must be NULL in
  the seeded row (the U-27/U-28 first attempts hit the same
  failure; the file template still carries ''). Fix the template
  or UPDATE the row before restarting. VM replacement during
  this landing wiped /etc (opensim unit gone) and SIGTERM'd a
  suite run mid-compile — recovered via ensure-running.sh and
  a fresh suite run; the killed run's partial log proves nothing.
  Shell-side remainder: the Filament material application —
  `materialFetcher` + `resolveFaceMaterial` +
  `queueFaceMaterialModify/Clear/Apply` + `flushMaterialUpdates`
  — for Android's view and the PC bridge on their next builds.
  Android-trunk follow-ups (NOT fixed here): the trunk's 0x80
  parse/encode/tests/live probe still implement the dense form
  (F266.1) and its MaterialWriter still rejects the clear form
  and side −1 (F266.2). Open: the real 0x4175 od-element form
  from a sim (O267.6) and the material-asset envelope form
  (O267.7) — both need a grid that serves real PBR materials;
  the agentUpdate movement proof on a capable host (F268.1's
  sim-side consequence was never in doubt after the withdrawal,
  but no live movement run has happened in this VM).
- **U-28 Grass rendering (design §14) — LANDED 2026-11-29
  (main session), CORE SIDE.** The scene surface the shells
  render from is whole; the Filament draw itself stays
  shell-side (named below). Survey first: the chunk brief's
  hypothesis (grass species ride the LayerData terrain
  stream) is DISPROVEN — TerrainDecoder's Land-only handling
  (LAYER_LAND 0x4C) is complete for heights, and grass is an
  ordinary scene object with PCode 95 whose ObjectData
  **State byte is the species id** (message_template.msg
  ObjectUpdate ObjectData order ID U32, State U8, FullID…;
  LibreMetaverse ObjectManager.AddGrass sets
  State = (byte)grassType; OpenSim LLClientView writes
  part.Shape.State in both update forms; the viewer's
  LLVOGrass::updateSpecies reads getAttachmentState() =
  that byte). Lumiya heritage has NO grass implementation
  (a shader alpha-cutoff note only). Base state before:
  both decoder paths walked over the State byte and
  discarded it, SimObject had no state field, SceneStore
  held grass as ordinary objects (hence §14's "counted"),
  the PC bridge counted and skipped grass explicitly, and
  Android did nothing beyond the PCode constant.
  Built: `SimObject.state: Int = 0` + `isGrass` (the state
  byte also serves trees/attachments later); ObjectDecoder
  captures State in full() and parseCompressed() (the only
  two SimObject construction sites); `SceneStore.withGrass()`;
  new `scene/Grass.kt` — `GrassSpeciesTable` with the
  viewer's six grass.xml species field-for-field (0 Grass 0
  tex 6c4727b8-… 1.35×1.35; 1 Grass 1 79504bf5-… 1.0×0.66;
  2 Grass 2 6c4727b8-… 1.8×1.8; 3 Grass 3 99bd60a2-…
  1.0×1.0; 4 Grass 4 7a2b3a4a-… 2.25×2.25; 5 undergrowth_1
  8f458549-… 2.0×2.0), unknown ids resolving to the first
  entry exactly as updateSpecies does; `GrassBladeTables`
  — the shared 32-blade tables rolled with the viewer's
  exact formulas and draw order (Box-Muller over ll_frand,
  GRASS_DISTRIBUTION_SD 0.15, rot = frand(π),
  dz = frand(0.0625), w_mod = 0.5 + frand) but from a FIXED
  seed (kotlin.random.Random, XorWow — the viewer re-rolls
  per process start, so exact table values are not a
  cross-viewer property; the recorded divergence keeps
  this core's geometry reproducible and testable, goldens
  pinned in GrassTest); `GrassGeometry` — per-blade
  corners at getGeometry parity INCLUDING the viewer's
  quirk that corner C subtracts xf from BOTH x and y
  (present in getGeometry and lineSegmentIntersect;
  mirrored deliberately, pinned by test), blade height
  0.5·sizeY·w_mod, base 0.25·sizeX·w_mod, terrain height
  sampled per bottom corner, normal = (A−B)×(B−C) with z
  forced to 0.75 and the back normal negating x/y only,
  texcoords A(0,0) B(0,0.98) C(1,0) D(1,0.98) (the
  8-vert/12-index two-sided expansion is shell business);
  LOD at updateLOD parity — target =
  clamp(trunc(scaleX·scaleY/distance·5), 1, 32), the live
  count starts at 32 and moves only by powers of two with
  the viewer's hysteresis (grow only at ≥2×, overshooting;
  shrink only at ≤½ — target 5 settles at 4; both pinned).
  Wind: LLVOGrass carries mGrassBend/mGrassVel/mWind
  fields but getGeometry at this pin applies NO wind
  displacement — recorded, not invented. New
  `scene/GrassScene.kt` — per-clump LOD counts,
  build(scene, heightAt, camera) plus a heightmap
  convenience overload (unarrived patch → the clump's own
  z), pruning of departed clumps, clear();
  `ViewerSession.grassScene` beside particleScene,
  cleared in both the same places. Fixtures: ObjectSpec
  gained state and both packet builders write it.
  Tests: suite 746 → 761 from the on-disk junit log, ZERO
  failures (15 new GrassTest: species table vs grass.xml,
  substitution, table ranges + goldens, LOD targets incl.
  distance-0 and zero-area edges, hysteresis stepping,
  geometry incl. the quirk and the normal shape, full +
  compressed State decode, scene build/LOD/pruning).
  Native konanc linux_x64 clean, 107 sources. Live:
  production login + the known 12 caps with U-28 code;
  the full chain proven in-process on production code (an
  ObjectUpdate in LLClientView's exact shape for a grass
  prim → decoder → store → GrassScene patch: species 3,
  its texture, 32 blades, blade 0's top at
  z = base + 0.5·wMod exactly); a grass prim (PCode 95,
  State 3, 5×5, Phantom) seeded into the grid DB —
  OpenSim loaded it ("Loaded 1 objects from the
  datastore") and PCode/State/scale survived a full
  shutdown save cycle byte-identical in primshapes; seed
  removed, region back to 0 prims, final login healthy
  (seed notes for future chunks: DynAttrs and sopanims
  must be NULL and ExtraParams needs its count byte
  X'00' — ''/empty-blob forms fail DAMap / extra-params
  parsing). The simulator→viewer reply leg rests on the
  scripted-socket/codec tests, as with U-15…U-27 — this
  VM's policy never delivers those replies.
  - Shell follow-ups: the Filament grass draw — crossed
    alpha-tested quads per blade from GrassPatch corners
    (8 verts / 12 indices per blade, two-sided pair with
    normalBack), batched by species texture from
    GrassSpeciesTable, textures via the existing
    TextureFetcher; Android's view and the PC bridge
    (which today counts and skips grass) consume
    `grassScene` on their next builds.
- **U-27 Particle systems rendered (design §14) — LANDED 2026-11-29
  (main session), CORE SIDE.** The scene surface the shells render from
  is whole; the Filament draw itself stays shell-side (named below).
  Reference behaviour, established from sources before design (official
  viewer @ develop — llpartdata.h/.cpp, llviewerpartsource.cpp,
  llviewerpartsim.cpp, llvovolume.cpp's processUpdateMessage and
  llviewerobject.cpp, fetched 2026-11-29 — the
  openmetaversefoundation/libopenmetaverse successor repo's
  ParticleSystem.cs, and OpenSimulator 0.9.3's LLClientView.cs /
  LSL_Api.cs; the viewer wins every disagreement): the wire has two
  forms — legacy 68-byte system + 18-byte data blocks (86 bytes) and
  the extended form with an S32 size prefix on each block (up to 98,
  +2 for glow, +2 for blend); the viewer rejects any system size != 68
  and any leftover byte in the data block; CRC == 0 is "no system"
  (OpenSim's LSL builds systems with CRC 1, so the null rule is safe
  to apply at decode); the compressed update's newer particle form
  (HasParticlesNew, flag 0x400) follows the texture-animation block
  and replaces the legacy form when both are sent, and OpenSim picks
  the form by stored-blob length (>86 bytes → 0x400, else legacy).
  Built: the PSBlock decode brought to viewer parity
  (`ParticleParams` — the LLPartSysData-equivalent model, now with
  CRC, the blend-function pair (defaults SOURCE_ALPHA /
  ONE_MINUS_SOURCE_ALPHA; blend 6/8 are the viewer's UNSUPPORTED
  values), the full data-flag set and accessors, `isNull`, and a
  `pack()` that round-trips both forms byte-for-byte and sets
  DATA_GLOW / DATA_BLEND from the values, as LibreMetaverse's
  GetBytes does — the viewer declares LLPartData::pack but never
  defines it, so there is no viewer packer to match); the emission +
  lifecycle simulation rewritten to LLViewerPartSource /
  LLViewerPartGroup math (`ParticleEmitter` — the burst loop with
  its first-run burst and catch-up cap max(1 s, 10 x burstRate),
  per-burst angular-velocity spin of the emission frame, DROP /
  EXPLODE / ANGLE / ANGLE_CONE with the deprecated extra tilt only
  without LL_PART_USE_NEW_ANGLE, ANGLE_CONE_EMPTY emitting at the
  source with no velocity (the viewer has no branch for it), bounce
  mirroring across the source height with vz x -0.75, wind blending
  velocity 10% x dt toward the sampled wind, follow-src offset
  recapture, target-position steering and target-linear
  interpolation, glow always lerped, per-particle birth copies so
  in-flight particles keep their birth data, a per-source live
  cap); `ParticleScene` (global cap 8192, per-source 4096, sources
  reconciled from `SceneStore.withParticles()`, a params swap
  keeping birth data and restarting the clock only on a
  max/start-age change with a non-zero new maxAge — the viewer's
  unpackPSS rule — vanished systems orphaned and drained at their
  last transform); `Quat.aroundAxis`; `ViewerSession.particleScene`
  (cleared per login with the other stores); the decoder's full
  path (null systems dropped) and compressed path (legacy 0x08,
  then the 0x400 new form); the test fixture `Wire.particleBlock`
  now writes CRC 1, as OpenSim's LSL does. Gaps the survey found
  in the old code and closed: blend functions never decoded, CRC
  discarded, the glow read using whole-array `remaining`, the
  0x400 form ignored entirely, angular velocity / wind / follow /
  target / glow ignored by the emitter, bounce as clamp+0.5, the
  acceleration wrongly rotated when object-relative (OBJ_REL is
  never applied anywhere in the viewer's particle code — only
  LL_PART_USE_NEW_ANGLE is tested), and startAge wrongly delaying
  emission (the viewer emits from t=0; the source dies when
  startAge + elapsed > maxAge). Two defects caught before landing:
  the 0x400 branch had a double off-by-four — the data-size offset
  and the parse window both started four bytes late, so the new
  form could never decode and one flag combination would have
  overwritten the legacy system with shifted fields — found by
  the new suite AND independently by the Apple loop's session 261
  pre-landing audit (F261.3, same offsets); fixed, with the
  sysSize guard tightened to exactly 68 per the audit's secondary
  note, and a regression test added. The audit's doc findings
  were folded in at the same time: F261.1 (flag names —
  LL_PART_SRC_OBJ_REL_MASK, LL_PART_USE_NEW_ANGLE), F261.2 (the
  viewer-packer attribution corrected above), O261.1 (the
  LibreMetaverse successor repo named). Kept as the viewer does
  it: O261.2 (extended validation stricter than libomv — bad
  sysSize or leftover bytes rejected). Known unmodelled nuances,
  recorded not hidden: O261.3 (a newborn particle's first dt is
  reduced by its skipOffset in the viewer — sub-frame, the base
  steps newborns with the full dt) and O261.4 (under overload the
  viewer's burst loop breaks per source while the base caps at
  collection, so later sources' sprites can be dropped wholesale
  for a frame). Tests: 28 new (ParticleTest — extended-form
  golden and rejection cases, CRC-0 null rule at decoder level,
  pack() byte-exact round trips for both forms, the compressed
  0x400 decode and new-wins-over-legacy, the bad-sysSize
  regression, and the emitter / scene behaviours above);
  suite 718 -> 746 from the on-disk junit log (zero failures).
  Native linux_x64 compile clean (konanc over all 105 sources).
  Live leg, honestly labelled: production login + caps fetch with
  U-27 code PROVEN (the known 12 caps). A prim carrying a
  production-encoded 98-byte extended particle system (glow +
  non-default blend, built by the new pack()) was seeded into
  the grid database: OpenSim loaded it ("Loaded 1 objects from
  the datastore") and re-persisted the blob byte-for-byte
  identical through a shutdown save cycle — the production
  encoder's output survives the simulator's own store. The seed
  was removed afterwards; the region is back to 0 prims and a
  final login proves it healthy. The simulator-to-viewer reply
  leg (an ObjectUpdate carrying the system reaching a viewer)
  and the render itself rest on the scripted-socket tests, as
  with U-15...U-26 — this VM's network policy never delivers
  simulator -> viewer UDP. The avatarTexturesRequest missing-NUL
  divergence recorded in U-26's note sits outside this chunk's
  path and stays recorded for a future texture chunk.
  Shell consumption (the actual Filament particle draw — the
  Android view carries particles in its own core copy, compile-
  verified only and never on a device; the PC bridge counts
  particle-system objects and draws none) is the remaining half;
  one behaviour proven on hardware is still the bar. Next: U-28.
- **U-26 Profiles and picks (design §14) — LANDED 2026-11-29
  (main session).** The shared profile surface the shells
  render is whole. Reference behaviour, established from
  sources before design (official viewer @ develop —
  llavatarpropertiesprocessor.cpp/.h and the viewer's current
  message_template.msg, fetched 2026-11-29 — LibreMetaverse,
  and OpenSimulator 0.9.3's UserProfileModule +
  UserProfilesService; the viewer wins every disagreement):
  the current viewer's properties path is the `AgentProfile`
  capability ONLY (GET {cap}/{avatar id}); the UDP properties
  request survives in its source as a legacy path its own
  header calls truncating. Interests have no request of their
  own anywhere (they answer the properties request; the
  viewer's interests-reply handler is a no-op stub, its
  groups/picks reply handlers only log — that data comes from
  the capability), and picks / pick info / classifieds list /
  notes are GenericMessage method calls ("avatarpicksrequest",
  "pickinforequest" [creator id, pick id],
  "avatarclassifiedsrequest", "avatarnotesrequest") with
  ClassifiedInfoRequest a real packet. Built: the full UDP
  wire family field-for-field against the template
  (AvatarPropertiesReply now also yields the image / first-life
  image ids, first-life about text and the charter-member
  caption the old decode dropped — `AvatarProfile` carries
  them; AvatarInterestsReply 172, AvatarGroupsReply 173,
  AvatarPicksReply 178, PickInfoReply 184 with its LLVector3d
  global position — `WireReader/Writer.vec3d` + `f64` are new
  — AvatarNotesReply 176 / AvatarNotesUpdate 177,
  AvatarClassifiedReply 42, ClassifiedInfoRequest/Reply
  43/44; generic parameters are NUL-terminated id strings, as
  both references encode them); the typed model +
  `ProfileStore` in core/profile (`AgentProfile` sections —
  properties, interests, groups, picks, classifieds, notes —
  null until fetched, `ProfileFlags` bit values, the
  capability answer's LLSD parser `ProfileProtocol`, which
  rejects another avatar's record); and the session surface —
  `requestProfile` (capability first per the viewer; a failed
  capability answer falls back to UDP, the U-17 name-resolver
  rule, recorded in its KDoc as a deliberate divergence — the
  viewer itself would show no profile), `requestInterests`
  (rides the properties fetch), `requestPicks` /
  `requestPickDetail`, `requestClassifieds` /
  `requestClassifiedDetail`, `requestNotes` / `updateNotes`,
  every answer also landing in `profileStore` (cleared per
  login with the other stores). "AgentProfile" joins
  `Caps.WANTED`. Own-profile editing (AvatarPropertiesUpdate
  174 / AvatarInterestsUpdate 175 / PickInfoUpdate 185 /
  PickDelete 186 / classified updates) stays outside §14
  U-26's letter — inspection + picks + notes — and is not
  built. Tests: 23 new (ProfileCodecTest — every reply's
  fields, the builders' bytes incl. the NUL-terminated generic
  parameters, the capability LLSD parse + id-mismatch
  rejection; ProfileSessionTest — scripted-socket round trips
  for the assembled UDP fetch, picks, pick detail, classifieds,
  notes read/write, the capability path serving picks/notes
  from one GET with no UDP traffic, and the UDP fallback);
  suite 695 → 718 from the on-disk junit log (one unrelated
  InventorySessionTest failure in the full run —
  moveFolderSendsMoveAndReparentsLocally, a sent-packet race
  under load; the class passes 3/3 standalone). Native
  linux_x64 compile clean (konanc over all 104 sources).
  Live leg, honestly labelled: production login + caps fetch
  with U-26 code PROVEN (the known 12 caps; no AgentProfile on
  this grid, as surveyed). All five profile sends went out
  from the login's real circuit via the native helper with the
  friend's profile rows seeded in the grid's profile tables:
  the simulator's own log proves the [UserProfiles] module
  received and processed the properties request and the notes
  update (its Debug lines name the friend's id and the
  avatar_notes_update RPC), and the picks / classifieds /
  notes-read handlers are log-silent on service failure by
  source. But NO profile data flows end to end on this grid:
  the standalone does not host the JSON-RPC profile endpoint
  at the configured ProfileServiceURL (the module's service
  calls fail with WebUtil 499; a direct probe of the endpoint
  returns 404) — a grid configuration limit downstream of the
  module, not a client defect; the seeded rows were never
  read and the notes write never persisted. The reply leg and
  the data round trips rest on the scripted-socket tests, as
  with U-15…U-25. Seeded rows removed afterwards; all four
  profile tables verified empty again, accounts as found.
  One pre-existing divergence noticed, not fixed:
  `avatarTexturesRequest` sends its generic parameter without
  the trailing NUL both references append — worth a look in a
  future texture chunk. Shell consumption (the Profile screen
  itself) is the remaining half. Next: U-27.
- **U-25 Directory search — people / places / events (design
  §14) — LANDED 2026-11-29 (main session).** The Search
  screen's core query path now exists for the three categories
  §14 names. Reference behaviour, established from sources
  before design (official viewer @ develop — llqueryflags.h,
  llpaneldirplaces.cpp, llpaneldirevents.cpp, and the viewer's
  current message_template.msg, fetched 2026-11-29 —
  LibreMetaverse, and OpenSimulator 0.9.3; the viewer wins
  every disagreement): directory search is a UDP-only
  mechanism — no capability answers a directory query anywhere
  in the references (LibreMetaverse's only search-named caps,
  SearchStatRequest / SearchStatTracking, report web-search
  result clicks and return nothing), and the local grid's live
  cap set confirms it (12 caps, none search-related). People
  and events share DirFindQuery (Low 31): people by the People
  flag (U-17's path, unchanged), events by DateEvents with the
  query text packed `"<day>|<category>|<text>"` exactly as
  LLPanelDirEvents packs it (day "u" for upcoming, or a signed
  relative-day count). Places have their own message,
  DirPlacesQuery (Low 33), with the viewer's shape: flags
  always carrying the maturity includes, a ParcelCategory S8
  (Any = −1), SimName always empty (the viewer never queries
  by region name), and empty text legitimate. Replies:
  DirPeopleReply (Low 36, U-17), DirPlacesReply (Low 35 —
  count-prefixed QueryData, the first QueryID wins),
  DirEventsReply (Low 37 — QueryData is a SINGLE block: the
  stale Linden template copy says Variable, but the viewer's
  current template and LibreMetaverse's both say Single, and
  a Variable parse would misalign every field after the query
  id; viewer + libomv govern). StatusData carries the
  STATUS_SEARCH_* bits (banned word / short string / found
  none / search disabled, plus per-kind bits); the core
  surfaces the raw status and the typed DirSearchStatus
  predicates. Correlation is by query id against the
  outstanding waits — a reply naming no live query is stale
  and drops, as in the viewer ("data from an old query") and
  libomv's handlers. Paging is QueryStart in steps of 100; a
  reply page carries up to 101 hits and the 101st is the
  more-pages signal (the viewer's showNextButton rule,
  OpenSim's ≤101 slice). OpenSim support, from its sources:
  BasicSearchModule answers DirFindQuery for PEOPLE and
  GROUPS only; DirPlacesQuery is raised by LLClientView but
  no module subscribes, so it is never answered; the events
  flag has no branch and drops silently. Built: `DirFindFlags`
  completed to the full llqueryflags.h set (it previously
  carried only the people subset); a new
  `core/directory/Directory.kt` — PlaceHit / EventHit /
  DirEventFlags / ParcelCategory / EventCategory /
  DirSearchStatus / DirectoryPage (hasMore = the extra hit) /
  DirectoryStore holding the latest page per kind (a separate
  store beside NameStore on purpose: an identity cache and a
  search-results surface have different lifetimes and
  consumers, and PeopleHit stays the one people model);
  `Messages.dirPlacesQuery` plus DirPlacesReply /
  DirEventsReply parsers (parse failures degrade to
  Unhandled); session verbs `searchPlaces(text, queryStart,
  category, flags)` and `searchEvents(text, queryStart, day,
  category, flags)` returning `DirectoryPage` or null on the
  15 s no-answer timeout (an answered empty page is a page,
  not null), with `searchPeople` now also publishing its page
  into the store. Deferred, NOT in §14's letter: groups
  search (DirFindQuery Groups flag → DirGroupsReply Low 38),
  classifieds (DirClassifiedQuery Low 39 / DirClassifiedReply
  Low 41), and land (DirLandQuery Low 48 / DirLandReply
  Low 50, reply UDPDeprecated) — the flags and message ids
  are recorded here and in Directory.kt for the chunk that
  takes them. Tests: 20 new (DirectoryCodecTest 12 — full
  flag/category/status constants, places-query read-backs
  incl. category −1 → 0xFF, the events text packing asserted
  on the wire bytes, both reply parsers, a hand-assembled
  67-byte golden DirPlacesReply, the first-QueryID /
  first-Status rule against OpenSim's per-hit StatusData
  shape, unsigned U32 widening; DirectoryStoreTest 2;
  DirectorySessionTest 6 — scripted-socket round trips,
  pagination with a zerocoded 101-hit reply in the shape a
  grid actually sends, stale-reply drop, events defaults,
  people publishing). Suite 675 → 695, counted from the
  on-disk junit log (the full run's only two failures were
  bugs in the new tests themselves — a NUL-inclusive length
  assertion and a raw 101-hit packet no real grid sends —
  both fixed and re-verified in a targeted 32-test run with
  the neighbouring name tests). Native: konanc linux_x64
  over all 103 sources, rc=0, 0 errors. Live legs against
  the local grid: (A, JVM/HTTP) production login + caps fetch
  with the U-25 code — the 12 known caps, none search-related;
  (B, native helper) the three production-built queries sent
  from the login's real circuit in one process; the
  simulator's own log brackets the sends with the circuit
  registration ("Adding new child scene presence … ViaLogin",
  "Complete movement") and the closing logout for the same
  session. The replies are simulator → viewer UDP, which
  this VM never delivers, so the reply leg rests on the
  scripted-socket tests — and on this grid places/events
  replies do not exist to deliver (see the OpenSim support
  note above). Next: U-26.
- **U-24 Actionable offers and dialogs (design §14) — LANDED
  2026-11-29 (main session).** Everything another resident or
  object asks of us is now a pending offer with working
  response verbs. Reference behaviour, established from
  sources before design (official viewer @ develop —
  llviewermessage.cpp / llimprocessing.cpp /
  llinstantmessage.h / llfoldertype.cpp, fetched 2026-11-29 —
  and LibreMetaverse; the viewer wins every disagreement):
  an inventory offer's reply is an ImprovedInstantMessage to
  the offerer whose dialog is the offer's +1 (accept) or +2
  (decline), whose session id is the offer's transaction id,
  and whose binary bucket is the destination folder's raw id
  on accept, empty on decline. The destination folder is the
  one whose default type is the offered asset type (the
  viewer's `assetTypeToFolderType` is an identity cast;
  LibreMetaverse scans the root's children first and falls
  back to the root — this core prefers the root's typed
  child, then any typed folder, then the root, which agrees
  on every ordinary skeleton). Agent offers (dialog 4) carry
  a 17-byte bucket (asset-type byte + item id); task offers
  (dialog 9) a 1-byte bucket, with the viewer's legacy
  `"N|…"` string salvage for the type (LibreMetaverse drops
  that shape; the viewer governs). Malformed buckets are
  dropped whole by both references. A group invitation
  (dialog 3, bucket = big-endian S32 fee + role id, exactly
  20 bytes) is answered online by IM dialogs 35/36 to the
  group, from-name literally `"name"`, text literally
  `"message"` (the viewer's send_join_group_response;
  LibreMetaverse's internal handler copies the quirk, its
  public API does not — the viewer governs). An invitation
  stored offline (no transaction id, the Offline byte set)
  is answered instead by POSTing `{"group": id}` to the
  AcceptGroupInvite / DeclineGroupInvite capability. A
  group-notice attachment (dialogs 32/37, parsed by U-14)
  answers exactly like an inventory offer (dialogs 33/34).
  Script dialogs arrive as the dedicated ScriptDialog
  message (Low 190; the OwnerData block may be absent) and
  are answered by ScriptDialogReply (Low 191) with the
  chosen button's index and label; dismissal sends nothing.
  Script permission requests arrive as ScriptQuestion (Low
  188) and are answered by ScriptAnswerYes (Low 132) —
  granting echoes the requested permission bits, denying
  sends the same message with bits 0. Load-URL offers
  (LoadURL Low 194, and the system IM dialog 28 whose bucket
  is the NUL-terminated URL) have no wire reply: accepting
  is the shell opening the URL. Declining a teleport lure
  sends IM dialog 24 (both references; this core previously
  sent nothing). Out of scope, recorded: IM 26
  TeleportRequest and 25 GodlikeLure (response path not
  pinnable from primary sources this chunk); IM 1 MessageBox
  stays display-only (a system line, no offer); the viewer's
  notification-level "Discard = accept into Trash" is shell
  UX over the same reply (a shell can accept into Trash
  explicitly); offers from muted senders stay unsurfaced per
  U-15 (the viewer's auto-decline nuance not adopted).
  - Built: `core/im/Offers.kt` — the ScriptPermission bits,
    the bucket parsers (agent / task / group-invite /
    goto-url), the +1/+2 reply rule, and the
    destination-folder rule. `PendingOffer` gained `fromId`
    and five new kinds (Inventory, GroupInvite, ScriptDialog,
    ScriptPermissions, LoadUrl) beside Lure and Friend.
    Wire: Msg ids for ScriptAnswerYes (132), ScriptQuestion
    (188), ScriptDialog (190), ScriptDialogReply (191),
    LoadURL (194); Messages parses the three inbound messages
    (OwnerData / Experience blocks tolerated absent) and
    builds the two replies; ImDialog gained 10/11/28;
    `DeclineGroupInvite` joined the wanted caps.
    `ViewerSession`: IM arms for dialogs 3, 4/9 (bucket
    parsed; the system line stays, only when surfaced), 28
    and 1; message arms for the three new packets, mute-gated
    on object and owner like the viewer; `acceptOffer` /
    `declineOffer` now exhaustive over all seven kinds
    (accepting an inventory offer also fetches the
    destination folder so the granted item joins the model);
    new public verbs `respondToScriptDialog(offer,
    buttonIndex)` and `respondToGroupNoticeAttachment(notice,
    accept)`. MuteSessionTest's offer fixtures gained valid
    17-byte buckets (a bucket-less dialog-4 IM is a malformed
    offer now, dropped whole as both references drop it).
  - Tests: suite 675 (was 650) — OfferCodecTest (14: bucket
    parsers incl. malformed and legacy shapes, the reply
    arithmetic, the destination rule, the permission bits,
    field-by-field read-backs of both new parses and both
    new builders) and OfferSessionTest (11, scripted socket:
    agent offer accept files into the type folder + decline
    is empty; task offer dialogs 10/11; malformed offer
    dropped; group invite online 35/36 with the literal
    name/message; offline invite answered by both caps with
    no IM; script dialog button reply + silent dismissal;
    permission grant echoes bits, denial sends 0; LoadURL
    packet and dialog-28 offers surface and dismiss without
    wire traffic; lure decline sends dialog 24; notice
    attachment answers 33/34; muted senders' offers stay
    hidden). The full run's only failure was the known
    intermittent TeleportSessionLifecycleTest
    retryTeleportRestartsTeleportSession (passes on re-run
    in isolation; untouched code). Full linux_x64 native
    compile clean (102 sources).
  - Live (local OpenSim): production login with the U-24
    code succeeds and the capability fetch returns exactly
    the grid's known 12 caps — AcceptGroupInvite and
    DeclineGroupInvite are NOT among them (proven negative),
    so the offline-invite capability path rests on the
    scripted-socket tests. All other offer traffic is
    session-gated (simulator → viewer UDP, never delivered
    in this VM), the grid runs no groups service, and no
    scripted objects exist in the test region to send
    dialogs, questions or LoadURL offers — those legs rest
    on the scripted-socket tests, pending a Linden-grid
    session, as with U-15…U-23.
  - Shell follow-ups: surface `offers` with per-kind
    actions — inventory offers with accept (into the type
    folder) / decline; group invites showing the fee, with
    both answer paths already wired; script dialogs with
    their buttons via `respondToScriptDialog`; permission
    prompts naming the `ScriptPermissions.questions` bits;
    LoadUrl offers opening the URL on accept; group-notice
    attachments via `respondToGroupNoticeAttachment`; lure
    decline is wired end to end now.
- First native builds on a real toolchain machine (macOS for the Apple
  targets; Windows for mingwX64) — until then every native claim in
  this repo stays labelled unverified.
- Platform shells' first screens (login) per the design, in their own
  repos, against the base.

## Base consolidation (Joe's order, 2026-12-10 17:53 CST)

Shared/important logic sorts through linkpoint-base commonMain first;
shells re-implement against it. Ordered queue + audit:
`base-consolidation-queue-2026-12-10.md` in the Android goal's
hidden_files (BC-1..BC-9). Claim BC items here before starting.

- **BC-1 Canonical notecard codec — LANDED 2026-12-10**
  (goal:linkpoint-viewer-new-version-continual-development).
  Android core `inventory/NotecardParser` (the live upload encoder)
  moved to commonMain; Charsets converted to common encode/decode.
  CR decision pinned by test: encode does NOT normalize CR (live
  Android behaviour), decode normalizes CRLF to LF; the dead
  CR-normalizing `NotecardEncoder` twin on Android is superseded.
  Verified standalone (kotlinc 2.4.21): harness 5/5 PASS and a
  SHA-256 differential corpus byte-identical to the Android
  original. Native compile unverified. Shell follow-up: consume
  this codec, delete local encoders; Android loop retires the twin.
- Next: BC-2 ObjectMedia decode/cap, BC-3 saved-password contract,
  BC-4 presence/QuickPrefs verbs, BC-5 live-unpack verbs,
  BC-6 payment surface contract, BC-7 pure policy files,
  BC-8 diverged-file reconciliation, BC-9 feature clusters.
- **Inventory verbs (task inventory, notecard create/save, give) — DONE 2026-12-15**
  (goal:linkpoint-viewer-for-apple-platforms-continual-development s1352;
  claim recorded in this landing commit, no separate claim push).
  Base commonMain gains: RequestTaskInventory/MoveTaskInventory/
  ReplyTaskInventory (Low 288/289/290) + TaskInventoryParser over the
  Xfer file, UpdateCreateInventoryItem/BulkUpdateInventory (Low
  267/281) decode + live merge, createNotecardAsync/saveNotecardText
  via UpdateNotecardAgentInventory + BC-1 codec, giveInventoryItem
  (IM dialog 4, 17-byte bucket; links/trashed/non-transferable
  blocked), deleteObject, taskInventories/objectProperties flows,
  and InventoryState.findItem/trashFolderId/subtreeFolderIds +
  InventoryItem.isLink (asset types 24/25). Shell follow-up:
  consume copyTaskInventoryToFolder/taskInventories in shells;
  XCFramework/Appetize pickup is the Apple shell's next step.
- **ChatEntry ownerId provenance — DONE 2026-12-22 (goal:linkpoint-viewer-for-apple-platforms-continual-development s1796).** Wire `ChatFromSimulator.OwnerID` is decoded and used for mute/omnifilter in `ViewerSession`, then dropped: `ChatEntry` has no owner field, so shells cannot purge overhead bubbles by object owner or anchor llSay-object chat (iOS c939/c941 shell hops landed, rows nil until this). Add defaulted `ChatEntry.ownerId`, feed it in `ViewerSession` (zero UUID = absent), tests. Shell bridge mapping follows per platform. Shell follow-up: bridge mapping per platform (iOS LocalChatEntry.ownerId already landed c941, feed it from ChatEntry.ownerId; Android/mac/Windows/Linux likewise at their gates). Native compile unverified; JVM suite socket classes excluded in sandbox.
