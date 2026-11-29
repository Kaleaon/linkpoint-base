# Seam 8 — Concurrency primitives → common equivalents: design spec

Session 8, 2026-11-28 13:10 CST (goal:linkpoint-viewer-for-windows-continual-development).
Design-only. No builds, no git ops, no execution of repo content; plain file viewing only.
Flag status unchanged from Session 2: base-seed git/package-manager ops still blocked
pending Joe's plain-words go; pc-seed approval does not cover base-seed. Disk 57 GB free
(above the 55 GB floor).

Grounded in: the nine main files below (grep-verified, 2026-11-28),
`build.gradle.kts` (Kotlin 2.4.21; coroutines 1.10.2 + serialization only — no
atomics dep), `docs/CORE-MIGRATION.md` seam 8 ("→ kotlinx atomics / synchronized
structures"), `docs/WORK-QUEUE.md` item 8 (unclaimed), C-ABI spec §7 (seam 8 is a
login-path dependency), `Platform.kt` / `UdpSocket.kt` conventions (expect/actual
placement, source-set hierarchy), prior seam sessions (pure-Kotlin-vs-library
rulings in seams 4/5/6, library-adoption ruling in seam 7).

## 1. Surface audit (grep-verified, 2026-11-28)

Concurrency primitives appear in exactly **nine** main files. `commonMain` has no
concurrency use at all (its only multi-threaded touchpoint is the `UdpSocket`
expect API from seam 2, which is a transport, not a primitive).

| File | JVM primitive | Role |
|---|---|---|
| `scene/SceneStore.kt` | `ConcurrentHashMap<Long, SimObject>`; `@Volatile version` | Object table, written by the receive loop, read by the render/audio threads; `computeIfPresent` for motion updates; `version` bumps on every mutation |
| `image/TextureData.kt` | `ConcurrentHashMap<UUID, Deferred<Result<TextureData>>>`; `Semaphore` (already common) | TextureFetcher dedup cache: `putIfAbsent` = exactly-once download; `remove(id, d)` = release-after-upload; `pending` counts in-flight |
| `scene/AssetFetcher.kt` | `ConcurrentHashMap` ×2 (MeshFetcher, SculptFetcher); `Semaphore` ×2 | Same dedup pattern as TextureFetcher, for meshes and sculpt maps |
| `net/Circuit.kt` | `AtomicInteger` (sequence); `ConcurrentHashMap<Int, Pending>`; `Collections.synchronizedList` (toAck); `LinkedHashSet` + `synchronized(seen)`; `@Volatile closed`, `@Volatile lastReceivedAt` | Sequence numbers; reliable-send pending table (mutated by send, receive, resend, ack handling — three threads); ack batching; duplicate suppression |
| `ViewerSession.kt` | `AtomicLong` (ids); `ConcurrentHashMap` ×3 (profileWaits, children, pendingChildren); `@Volatile` ×12 (circuit, arrivedAt, teleport state ×5, teleportAskedAt, controlFlags, bodyYaw; Child.handshake/heard); `Mutex` (already common) | Session id counter; profile wait table; child-circuit tables; cross-thread teleport/movement flags written by event coroutines, read by the UI-facing getters and the agent-update loop |
| `net/ErrorRecoveryManager.kt` | `synchronized(retryQueue)` ×5 | Retry queue guarded by its own monitor; also uses `java.time` (seam 7) — the two seams touch this file independently |
| `audio/SoundFetcher.kt` | `synchronized(lock)` ×6; access-order `LinkedHashMap` LRU | Size-limited sound cache with retry-after-failure; every access under one lock |
| `audio/SoundScene.kt` | `@Volatile` ×2 (masterVolume, enabled); `synchronized(lock)` ×5 | Channel tables guarded by one lock; `tick()` holds it for the whole evaluation, including backend calls |
| `voice/VoiceSession.kt` | `AtomicReference<SpatialUpdate?>`; `@Volatile` ×5 (isPrimary, microphoneEnabled, remoteDescriptionSet, iceGatheringComplete, joinSent); `synchronized(pendingIce)` ×3; `ArrayDeque` | Single-slot latest-wins spatial update (100 ms ticker); ICE candidate deque fed by engine threads, drained by the flush loop |

Already multiplatform — move verbatim, no seam-8 change:
`kotlinx.coroutines.sync.Mutex` (ViewerSession.switchLock), `Semaphore` (the three
fetchers), `MutableStateFlow`/`MutableSharedFlow`, `CompletableDeferred`,
`Dispatchers`. `kotlin.collections` types (`HashMap`, `HashSet`, `LinkedHashSet`,
`LinkedHashMap`, `ArrayDeque`) are common already; only their *guards* change.

Excluded lookalikes (verified, not seam 8): `InstantMessage` identifiers
(ViewerSession, Messages, Wire); `Heightmap`, `Particles`, `Models` have no
volatile/synchronized use. Test-side concurrency (`AtomicInteger` in
ErrorRecoveryTest/SessionRobustnessTest/MockGrid, `@Volatile` in SessionTest/
MockGrid) stays JVM — tests are not migrated.

## 2. Decision

Two parts. The migration doc already points this way ("kotlinx atomics /
synchronized structures"); this session pins the how.

### 2A. Atomics + locks: kotlinx-atomicfu

Adopt `org.jetbrains.kotlinx:atomicfu` (JetBrains, same family as the coroutines
and serialization deps already declared). Use the **explicit atomic classes
only** — `AtomicInt`, `AtomicLong`, `AtomicReference` (`.value`,
`.incrementAndGet()`, `.getAndIncrement()`, `.compareAndSet()`) — plus the
locks module, `kotlinx.atomicfu.locks.SynchronizedObject` +
`synchronized(lock) { }`. No `atomic()` delegated properties, no atomicfu
Gradle plugin in this design (the delegate form is what needs the plugin; the
direct-class form is plain library code — verify at implementation, see §9).

Why atomicfu over the alternatives:

- **Over stdlib `kotlin.concurrent.atomics`:** the stdlib atomics are still
  experimental in Kotlin 2.4 (opt-in `ExperimentalAtomicApi` would spread
  through the codebase), and they solve only the atomic half — the stdlib
  has no common `synchronized()`. Atomicfu solves both halves with one
  dependency.
- **Over expect/actual per primitive:** five-plus primitives × five targets
  (JVM, Android, mingwX64, Apple, Linux) is the duplication this migration
  exists to avoid; atomicfu is the JetBrains-blessed KMP path and already
  covers every target in `build.gradle.kts`, mingwX64 included.
- **Over a single-threaded confinement refactor:** the concurrency is
  inherent, not incidental — Circuit's send/receive/resend run on three
  threads by design, and the fetchers' exactly-once `putIfAbsent` is a
  cross-thread contract. Confining everything to one dispatcher would be a
  bigger, riskier rewrite of tested behaviour for no gain.

Reconsideration triggers: stdlib atomics stabilize AND a common
`synchronized` appears; atomicfu is abandoned; Gradle cannot resolve it on a
capable host (then fall back to expect/actual locks + stdlib atomics, per §9).

### 2B. Maps: hand-rolled common SynchronizedMap

No library provides a common `ConcurrentHashMap`. `kotlinx-collections-immutable`
is persistent, not concurrent. So: one small common class in `commonMain`,
package `app.linkpoint.core.concurrent` (new file `core/concurrent/Concurrent.kt`,
alongside the `core/net/UdpSocket.kt` precedent):

```kotlin
class SynchronizedMap<K, V> {
    private val lock = SynchronizedObject()
    private val map = HashMap<K, V>()
    operator fun get(key: K): V? = synchronized(lock) { map[key] }
    operator fun set(key: K, value: V) = synchronized(lock) { map[key] = value }
    fun remove(key: K): V? = synchronized(lock) { map.remove(key) }
    fun remove(key: K, value: V): Boolean = synchronized(lock) {
        if (map[key] == value) { map.remove(key); true } else false
    }
    fun containsKey(key: K): Boolean = synchronized(lock) { map.containsKey(key) }
    fun putIfAbsent(key: K, value: V): V? = synchronized(lock) { map.putIfAbsent(key, value) }
    fun computeIfPresent(key: K, f: (K, V) -> V): V? = synchronized(lock) {
        val cur = map[key] ?: return@synchronized null
        val next = f(key, cur); map[key] = next; next
    }
    fun clear() = synchronized(lock) { map.clear() }
    val size: Int get() = synchronized(lock) { map.size }
    /** Snapshots only — there is no live iterator (see D1). */
    fun keysSnapshot(): List<K> = synchronized(lock) { map.keys.toList() }
    fun valuesSnapshot(): List<V> = synchronized(lock) { map.values.toList() }
    fun entriesSnapshot(): List<Map.Entry<K, V>> = synchronized(lock) { map.entries.toList() }
}
```

Deliberately narrow: exactly the operations the nine files use, nothing more.
Call sites keep their current shapes (`cache[id]`, `cache.putIfAbsent`,
`objects.computeIfPresent`, `pending.remove(seq)`); only iteration changes
from live to snapshot (D1). No new expect/actual: one class, all targets.

## 3. Per-file migration

| File | Change |
|---|---|
| `SceneStore.kt` | `objects`: CHM → `SynchronizedMap`. `snapshot()` / `withSound()` / `findByFullId()` take `valuesSnapshot()` (they already copy or filter — the snapshot *is* the copy). `process()`'s `computeIfPresent` is unchanged in shape, now atomic under the map lock. `version`: `kotlin.concurrent.Volatile` import swap. |
| `TextureData.kt` | `cache` → `SynchronizedMap`. `peek`/`failure`/`request`/`release` unchanged in shape (`remove(id, d)` keeps its compare-and-remove semantics, D3). `pending` counts `valuesSnapshot()`. `Semaphore` verbatim. |
| `AssetFetcher.kt` | Same as TextureData, ×2 (MeshFetcher, SculptFetcher). |
| `Circuit.kt` | `sequence`: `AtomicInteger` → atomicfu `AtomicInt`. `pending` → `SynchronizedMap`. `toAck`: `synchronizedList` goes away — plain `ArrayList<Int>` + a `SynchronizedObject`; `handle()`'s `toAck.add(...)` must be wrapped in `synchronized(lock)` (D5 — it was free before). `seen`: `LinkedHashSet` stays, its guard becomes a `SynchronizedObject` (lock identity moves off the set itself — atomicfu `synchronized` takes a `SynchronizedObject`, not `Any`). `resend()` iterates `entriesSnapshot()` (D1 — it removes entries mid-loop today, which is only safe on CHM's weakly-consistent iterator). `closed`/`lastReceivedAt`: `Volatile` import swap. |
| `ViewerSession.kt` | `ids`: `AtomicLong` → atomicfu `AtomicLong`. `profileWaits`/`children`/`pendingChildren` → `SynchronizedMap`. `closeChildren()`'s `children.keys.toList()` → `keysSnapshot()`; `processPendingChildren()`'s `pendingChildren.toMap()` → `entriesSnapshot().toMap()`. All `@Volatile` fields: import swap (incl. `Child.handshake`/`heard`). `switchLock` (Mutex) verbatim. Audit note: `names`/`requestedNames` are plain `HashMap`/`HashSet` with no lock today — every touch observed is on the session's coroutine scope, but the implementation step must audit for a second writer before declaring them confinement-safe (see §9). |
| `ErrorRecoveryManager.kt` | `retryQueue` stays a `MutableList`; its five `synchronized(retryQueue)` blocks become `synchronized(lock)` on a dedicated `SynchronizedObject` field. No behaviour change; seam 7 (`java.time` in the same file) is independent. |
| `SoundFetcher.kt` | `lock: Any()` → `SynchronizedObject()`; six `synchronized(lock)` blocks unchanged in shape. The access-order `LinkedHashMap` moves verbatim; `evict()` is already only called under the lock. |
| `SoundScene.kt` | Same lock swap; `masterVolume`/`enabled`: `Volatile` import swap. `tick()` keeps holding the lock for the whole evaluation, backend calls included — unchanged behaviour, recorded here so nobody "optimises" it later without re-checking the channel-reconciliation invariants. |
| `VoiceSession.kt` | `pendingSpatial`: `AtomicReference` → atomicfu `AtomicReference`. `pendingIce`: `ArrayDeque` stays, guard becomes a `SynchronizedObject`. Five `@Volatile` fields: import swap. |

`@Volatile` in common code is `kotlin.concurrent.Volatile` (import change only, no
annotation-argument change). Verification of its Native behaviour is owed via
the standalone compile + tester run (D6) — do not assume JVM-identical
memory ordering from the import alone.

## 4. Divergences (recorded, all safe)

- **D1 — iteration is snapshot-based, not weakly-consistent live.** CHM's
  iterator sees some concurrent inserts mid-iteration; `SynchronizedMap`
  iterators see the map as of lock acquisition. No call site relies on
  mid-iteration visibility (SceneStore copies anyway; Circuit.resend
  re-reads every second; ViewerSession copies before iterating). The one
  mechanical change this forces is `Circuit.resend()` snapshotting before
  its remove-during-iteration loop.
- **D2 — coarser lock granularity.** One lock per map instead of CHM's
  striping. The maps are small (scene objects in the hundreds, fetcher
  caches bounded by in-flight work, Circuit.pending bounded by the resend
  window) and every operation is O(1) map work; no measurable contention is
  expected. Recorded as a performance note, not a correctness risk.
- **D3 — `remove(key, value)` semantics preserved** under the lock
  (compare-then-remove, same contract as CHM).
- **D4 — `size` is exact-at-lock, not CHM-approximate.** Stronger than
  today; no call site depends on the approximation.
- **D5 — `toAck.add` loses its free thread-safety.** `synchronizedList`
  made every `add` safe with no explicit lock; the replacement `ArrayList`
  requires the explicit `synchronized(lock)` in `handle()`. This is the
  one call site where the migration *adds* a lock acquisition — miss it
  and the ack path races. Flagged for the implementation checklist.
- **D6 — `@Volatile` on Native.** Supported in common code; exact
  memory-ordering semantics on Kotlin/Native (and on mingwX64 specifically)
  to be confirmed by the standalone native compile + the tester-pattern
  hammer run (§7). Until then it is a labelled assumption, not a proof.

## 5. Dependencies / gating

- Seam 8 depends on **no other seam** for `Circuit`, `SceneStore`,
  `SoundScene`, and `ErrorRecoveryManager` (Int/Long/String keys, no UUID).
  The UUID-keyed maps (`TextureData`, `AssetFetcher`, `SoundFetcher`,
  `ViewerSession.profileWaits`) move mechanically when seam 1 lands — a
  type-parameter swap only, because `SynchronizedMap` is generic now. No
  rework either way.
- **C-ABI:** no new surface. Seam 8 *is* a C-ABI dependency (C-ABI spec §7
  lists 1, 2, 3, 5, 6, 8): the login path needs `Circuit` + `ViewerSession`
  in `commonMain`, and both are gated on this seam.
- **New dependency:** atomicfu, version pinned at implementation time from
  Maven Central; Gradle resolution check owed on a capable host (same
  treatment as seam 7's kotlinx-datetime pin). Explicit-class-only use, no
  plugin — verify at implementation that the direct-class form needs no
  plugin on mingwX64 (§9).

## 6. Staging (ordered steps)

1. Add the atomicfu dependency; land `core/concurrent/Concurrent.kt` +
   `commonTest` vectors: `putIfAbsent` race (N threads, one winner),
   `computeIfPresent` atomicity, snapshot isolation (mutation during a
   snapshot does not corrupt the copy), `remove(key, value)` mismatch
   no-op, `size` under contention.
2. Migrate atomics + `@Volatile` + `synchronized` sites file by file:
   `Circuit` first (C-ABI path), then `SceneStore`, then the three
   fetchers, then `ViewerSession`, then audio/voice/`ErrorRecoveryManager`.
   D5 (`toAck.add`) on the implementation checklist.
3. JVM differential harness vs the `java.util.concurrent` oracle: same op
   sequences against CHM/`Atomic*`, same visible results (the map is
   behaviourally a CHM for these call sites, modulo D1/D4).
4. Standalone-kotlinc mingwX64/linuxX64 compile + tester-pattern exe on
   Joe's PC: a thread-hammer run over `SynchronizedMap` + atomics +
   `@Volatile` flags (no credentials, no login attempt).
5. Move the files to `commonMain` in the seam's file-move step; live-grid
   proof Joe-gated (Phase 0 test account).

## 7. Verification tiers

| Tier | What it proves |
|---|---|
| commonTest vectors (§6.1) | The new map + atomics behave under contention, on every target's test runner |
| JVM suite unchanged | `SceneStore`/`Circuit`/`ViewerSession`/audio/voice tests green with the new primitives (same tests, new implementations) |
| JVM differential harness | New map ≡ CHM oracle on identical op sequences |
| Standalone-kotlinc mingwX64/linuxX64 compile | atomicfu + `SynchronizedObject` + `kotlin.concurrent.Volatile` compile for the Windows target |
| Tester-pattern exe on Joe's PC | Thread hammer passes on real Windows; labels the Windows proof Joe-verified, not Linux-inferred |
| Live-grid proof (Joe-gated) | `SessionTest` / teleport lifecycle / voice flows over a real circuit — the session paths this seam touches |

## 8. Open items (carried forward, not skipped)

- **Web verification failed this session:** `browser.search` hit the sandbox
  E2BIG error twice (same failure as Session 5's open item), so the
  atomicfu latest version, the stdlib-atomics stability status in Kotlin
  2.4, and the atomicfu mingwX64 locks backend could not be checked
  against live sources. The decision rests on established knowledge
  (atomicfu = JetBrains KMP atomics + locks, all Native targets; stdlib
  atomics experimental since 2.1 with no locks story); the version pin,
  the no-plugin claim for the direct-class form, and the mingwX64 lock
  backend are verified at implementation on a capable host. Fallback if
  atomicfu locks do not work on mingwX64: expect/actual lock for
  `mingwMain` only (recorded, not chosen).
- **`names`/`requestedNames` in ViewerSession:** plain collections, no lock
  today; implementation step audits for a second writer before relying on
  coroutine confinement.
- **Test-side concurrency stays JVM** (no change); `commonTest` vectors are
  new work in §6.1, not a migration of the JVM tests.
- NOT done this session: WORK-QUEUE.md claim + push + implementation
  (blocked by the execution-risk notice — needs Joe's go on base-seed ops,
  or the flag clearing; ask Joe in plain words next time he is reachable).
  Next chunk: if flag clears, claim seam 3 and implement (queue order —
  seam 3 is ahead of seam 8); if flag stands, seam-9 streams/compression
  design (`java.io` in `Http`/`Llsd`/`LlMesh` (`Inflater`), `java.util.Base64`
  → KMP equivalents; seam 6 owns the codec's buffers, seam 9 keeps the
  Http/LlMesh stream uses — check the overlap first).

---

## Landing note (main session at Joe's direction, 2026-11-28)

This design was drafted in the Windows goal's session 8 (2026-11-28)
and is landed in the base repo here, unchanged above, as the first
step of the seam-#8 implementation chunk (Joe's direction: "move all
work to linkpoint base"; "add everything missing and work on it till
complete"). The session-8 header's execution-risk flag on base-seed
ops is superseded for main-session chunks by those approvals — the
same basis on which seams #3/#4/#5 landed earlier today.

Implementation-time verifications and corrections, recorded here so
the draft above stays faithful:

- **Version pin: atomicfu 0.29.0** (Maven Central,
  `org.jetbrains.kotlinx:atomicfu`), resolved in this sandbox as the
  plain `atomicfu-jvm` jar for the manual kotlinc pipeline.
- **§9's no-plugin claim: VERIFIED for the JVM.** A standalone
  kotlinc 2.4.21 compile + run of the explicit-class form
  (`AtomicInt`/`AtomicLong`/`AtomicRef` + `SynchronizedObject`) with
  no atomicfu Gradle plugin and no bytecode transformation passed an
  8-thread hammer (exact counts, CAS winner, synchronized-map
  putIfAbsent). The mingwX64 half of §9 remains owed on a capable
  host, as does §6 step 4's tester-pattern run (D6).
- **Naming correction to §2A/§3:** atomicfu's reference class is
  `kotlinx.atomicfu.AtomicRef<T>` (factory `atomic(...)`); there is
  no `AtomicReference` class in the library — that is the JDK name
  the draft used. Call sites use `AtomicRef`.
- §1's audit predates the seam-#3/#4 moves; the file set it names is
  unchanged, but `Caps`/`Login` have since left `jvmMain`. The
  per-file migration table (§3) is worked for the files this chunk
  moves; the `Circuit`/`SceneStore`/`ViewerSession`/
  `ErrorRecoveryManager` rows belong to those files' own move chunks
  (ViewerSession last, per the queue), which inherit this surface.

## Implementation landing (main session at Joe's direction, 2026-11-28)

The surface landed as designed. `core/concurrent/Concurrent.kt`
holds §2B's `SynchronizedMap` (shape verbatim); atomicfu 0.29.0 is
declared in `build.gradle.kts` commonMain (explicit classes + locks
only, no plugin — the §9 verification in the landing note above).
§6.1's vectors landed as `commonTest` `SynchronizedMapTest` (6
tests: putIfAbsent race, computeIfPresent atomicity, snapshot
isolation, remove(key, value) mismatch, exact size under contention,
atomics under contention — contention via Dispatchers.Default
coroutines, multi-threaded on the JVM runner).

One implementation finding the draft did not predict: **atomicfu's
`synchronized` carries no `callsInPlace` contract**, so a `val`
assigned inside the block (definite-assignment analysis) does not
compile, even though the function is inline. Two call sites were
restructured to value-returning blocks — `VoiceSession.flushIce`
(the batch is the block's result) and `SoundFetcher.request` (the
entry is the block's result, null = keep the cached entry). Shape
changes only; semantics identical.

Moved to commonMain by this chunk:

- **The voice cluster** (all six files, as both seam designs
  require): `VoiceSession` (`AtomicReference` → atomicfu
  `AtomicRef`; the ICE deque's guard → a `SynchronizedObject`),
  `VoiceController`, `VoiceTypes`, `SlData`, plus pure renames
  `VoiceSignaling` and `VoiceEngine`. The cluster's seam-#1
  ride-along went with it (`java.util.UUID` → common `Uuid` in
  `VoiceParticipant.agentId`, the participant maps, and the
  mute/gain entry points). `SlData`'s move-time parse decision:
  strict-canonical `Uuid.parse` replaces the lenient
  `java.util.UUID.fromString` at all three sites (documented in the
  file; per the UUID-DECISION audit, no call site depends on
  lenient forms — a non-canonical mixer key is now skipped like any
  malformed entry).
- **`image/TextureData.kt`** (`TextureFetcher` + `TextureData` +
  `TextureOps` + `J2kHeader`): cache → `SynchronizedMap`, ids →
  common `Uuid`, the one `java.io.IOException` → common
  `HttpException` (message unchanged, status attached — the
  established move-time swap).
- **`image/J2kDecoder.kt`**, TextureData's decode dependency: its
  only JVM couplings were four `System.arraycopy` calls, swapped to
  the common `copyInto` (same ranges, same semantics), then moved.

Applied in place (the files stay in jvmMain; their §3 rows are the
lock swaps): `SoundFetcher` and `SoundScene` — `lock: Any()` →
`SynchronizedObject()` with atomicfu `synchronized` at every site;
the access-order `LinkedHashMap` LRU and `SoundScene.tick()`'s
whole-evaluation lock hold are unchanged.

Still gated, with the exact couplings:

- **`scene/AssetFetcher.kt`** — `MeshFetcher` decodes via `LlMesh`
  (`java.util.zip.Inflater` + `java.io.ByteArrayOutputStream` —
  seam #9; `LlsdBinary` — seams #1 + #6). `SculptFetcher` is
  individually clear (its deps `J2kDecoder`/`J2kHeader` are common
  now) but shares the file with `MeshFetcher`; the file stays whole
  until seam #9.
- **`scene/AnimationFetcher.kt`** — `KeyframeMotion`
  (`java.nio.ByteBuffer` — seam #6; `java.util.TreeMap` — no common
  sorted map exists, a seam-#6 decision).
- **`SoundFetcher`'s move** — it implements `SoundAssets`, defined
  in `SoundScene.kt`; `SoundScene` is transitively gated on the
  jvmMain scene model (`SceneStore` → `Received`/`SimObject`,
  `SoundEvents` → `Vec3`/`Objects.kt`, all still `java.util.UUID`
  -typed), which is not seam-#8 scope. Its own remaining coupling
  is the `System::currentTimeMillis` default clock (seam #7
  territory). The move is mechanical once that web moves.
- The §3 rows for `Circuit`, `SceneStore`, `ViewerSession`, and
  `ErrorRecoveryManager` ride those files' own move chunks
  (ViewerSession last, per the queue), which inherit this surface.

Consumer follow-up outside this repo: linkpoint-pc's voice panel
and 3D view call the moved APIs (`VoiceController.setPeerMuted` /
`setPeerVolume` / participants, `TextureFetcher`) with
`java.util.UUID`; the pc repo's next build against base bridges at
its call sites via `UuidBridge.toBase()` — the base suite does not
compile the pc shell.

Verification: full non-socket suite once, with the standing
exclusions — **423 tests** (417 baseline + 6 new vectors). The
single failure was `TeleportSessionLifecycleTest`'s
`retryTeleportRestartsTeleportSession`, the pre-existing timing
flake proven against earlier baselines (passed 3/3 in isolation
immediately after; this chunk touches no teleport/session code).
Live proof against the local OpenSim with the moved code:
production `LoginClient.login` (17-char-password account) + `Caps`
seed fetch — login OK, 10 caps, as in every prior chunk. Native
compilation of the moved files is JVM-verified only —
UNVERIFIED-ON-NATIVE; §6 step 4's tester-pattern hammer and D6's
`@Volatile` confirmation remain owed on a capable host.
