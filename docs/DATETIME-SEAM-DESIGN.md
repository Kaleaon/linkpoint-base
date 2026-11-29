# Seam #7 — java.time → kotlinx-datetime / kotlin.time

Design landed in-repo with the claim commit (main session at Joe's
direction, 2026-11-28), reconciling the two goal-side drafts: the
Apple goal's session-214 draft (re-verified by its session 225) and
the Windows goal's session-7 draft. Where they differ, the
reconciliation is recorded in §3. The implementation-landing section
is appended when the seam lands.

## 1. Audit — every time use in main code (re-run at claim, HEAD `270919b9`)

`java.time` — exactly 2 files:

| File | Use |
| --- | --- |
| `tools/Ics.kt` | `Instant` (fields + `Instant.now()` default), `ZoneOffset.UTC`, `DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")` |
| `net/ErrorRecoveryManager.kt` | `Instant.now().toString()` ×2 (defaults on `TelemetryEntry`, `DiagnosticError`) |

`System.currentTimeMillis()` — exactly 3 files, 7 sites:

| File | Sites |
| --- | --- |
| `net/Circuit.kt` | ×4 — `lastReceivedAt` init (:44), `Pending` `sentAt` (:65), receive-loop stamp (:83), `resend()` `val now` (:127). The fourth site predates both drafts (original migration) and was missed by the Apple draft's first count; its session-225 re-verification corrected it. |
| `model/Models.kt` | `TeleportSessionState.startedAt` default (:130) |
| `tools/Contacts.kt` | `decode(text, now: Long = …)` default (:77) |

`System.nanoTime()` — exactly 2 files, 2 sites:

| File | Site |
| --- | --- |
| `ViewerSession.kt` | :144 — `clock = { System.nanoTime() / 1e9 }` for `AnimationPlayer` (monotonic seconds) |
| `scene/Particles.kt` | :107 — `ParticleEmitter(seed: Long = System.nanoTime())` |

No `java.util.Date`, no `Calendar`, no `LocalDate`/`ZonedDateTime`/
`Duration`/`Clock` anywhere in main code (grep-verified over
`src/jvmMain` + `src/commonMain`). `commonMain` has zero time use
today. `LlsdDate` (`llsd/Llsd.kt:18`) is a plain `String` wrapper —
already common, no interplay with this seam: LLSD dates stay opaque
ISO strings on the wire, exactly as both drafts assumed.

Adjacent couplings the audit adds to the drafts' picture:

- `Ics.fold()` also uses `String.codePointAt` / `Character.toChars` /
  `Character.charCount` / `toByteArray(Charsets.UTF_8)` /
  `StringBuilder.setLength` — all JVM-only; the fold rewrite is part
  of this seam (§4).
- `ErrorRecoveryManager` also uses `UUID.randomUUID()` ×2,
  `synchronized(retryQueue)` ×6, and `e::class.java.simpleName` ×1.
  Both drafts gated its move on seams #1 + #8; both have since
  landed their surfaces (common `Uuid.random()`,
  `docs/UUID-DECISION.md`; atomicfu `SynchronizedObject`,
  `docs/CONCURRENCY-SEAM-DESIGN.md`), and the established per-file
  ride-along pattern (seams #6/#8/#9) discharges them in-file at
  move time. `e::class.simpleName` is the common spelling of the
  same name. Its `NetworkMonitor` dependency is already commonMain.
  **The file moves in this chunk.**
- `Particles` also uses `java.util.UUID` (fields + `Cursor.uuid()`)
  — its seam-#1 ride-along, same pattern. Its other dependencies
  (`Vec3`/`Quat`) are already commonMain (`scene/Math.kt`), and its
  `java.util.Random` was swapped in place by seam #9. **The file
  moves in this chunk**; its only main-code consumer,
  `ObjectDecoder` (jvmMain), calls `ParticleParams.parse` and holds
  the result opaquely; the one test assertion on `textureId`
  bridges via `Uuid.toJava()` (the seam-#6 test-bridge pattern).
- `SoundFetcher`'s default clock (`System::currentTimeMillis`) is
  swapped in place in this chunk (seam #9's in-place precedent).
  The file itself does **not** move: `SoundAssets` lives in
  `SoundScene.kt`, which is gated on the jvmMain scene model
  (`SceneStore`/`SimObject`) — a gate no landed seam clears. After
  this chunk the clock is its only remaining seam-#7 item, and it
  is done; the SoundScene web is the sole named remainder.

## 2. The two clock families — wall vs monotonic, never mixed

- **Wall clock** (epoch millis / instants): Circuit's resend
  timers, `TeleportSessionState.startedAt`, `Contacts.decode`'s
  `now`, telemetry timestamp strings, ICS event times, SoundFetcher
  retry stamps. Tolerates clock adjustments the way the JVM code
  already does (differences are compared, never absolutes).
- **Monotonic clock** (nanoseconds since an arbitrary origin):
  `ViewerSession`'s animation clock, the particle seed. Must never
  jump backwards and must never be read as wall time.

Nothing in this seam changes what is measured, only where the code
that measures it lives. A reviewer "simplifying" both families to
one call is the bug this section exists to catch.

## 3. Decision — kotlinx-datetime 0.6.2 for instants, kotlin.time for monotonic

**`org.jetbrains.kotlinx:kotlinx-datetime:0.6.2` in `commonMain`
for instants; stdlib `kotlin.time.TimeSource` for the monotonic
clock. No expect/actual, no hand-rolled calendar code.**

- A library here, when seams #4/#5 hand-rolled: the surface is
  small but the failure mode is calendar math (ISO-8601 parsing,
  UTC field extraction, zero-padding). Every instant in the core
  is UTC, so the library's proven vectors cover the whole need;
  hand-rolling would have to re-prove leap years and month
  lengths the core never exercises. The library is JetBrains —
  the core's `commonMain` dependencies stay JetBrains-only (the
  posture that ruled out Ktor in seam #3).
- **Version pin, verified at landing** (both drafts left this
  open — the browser harness was E2BIG-down): Maven Central
  metadata fetched 2026-11-28 lists the line up to 0.8.0, but
  0.7+ re-bases the API on `kotlin.time` stdlib types and renames
  the `LocalDateTime` fields — a different surface than both
  drafts specify (upstream ships `-0.6.x-compat` variants
  acknowledging the split). **0.6.2 is the last stable of the
  designed API line** and the Windows draft's known-compatible
  line for Kotlin 2.4. The `kotlinx-datetime-jvm-0.6.2.jar`
  artifact was fetched from Maven Central and its SHA-1 matches
  the published checksum (`f177b43c…`). Adopting the 0.7+/0.8
  API is a future deliberate step, not a silent upgrade.
- The monotonic half needs no library: `kotlin.time.TimeSource`
  is stdlib and exists on every target.

Reconciliations between the drafts:

- **ICS formatter:** the Windows draft's manual zero-padded field
  formatting over `instant.toLocalDateTime(TimeZone.UTC)` wins
  over the Apple draft's `LocalDateTime.Format` DSL — fewer
  version-sensitive API surfaces, byte-identical output, pinned
  by the §6 vectors either way.
- **Particles seed:** the Apple draft's rule-5 formula
  (`TimeSource.Monotonic.markNow().elapsedNow()`) is corrected:
  a mark created at the call site has ~zero elapsed by
  construction, so every emitter would draw nearly the same
  seed. The landed form keeps one process-wide origin mark in
  the file and reads `origin.elapsedNow().inWholeNanoseconds` —
  `System.nanoTime()`'s semantics (monotonic nanos since an
  arbitrary fixed origin), which is what the draft intended.
- **Scope:** the Apple draft's full-site audit governs (§1);
  the Windows draft's "swaps ride their file's move" rule governs
  Circuit / Models / ViewerSession (their swaps are one-liners
  inside chunks already sequenced). Contacts, Particles, Ics and
  ErrorRecoveryManager move now because their gates have cleared
  since the drafts were written (§1).

## 4. Correctness rules (the port preserves these exactly)

1. **Wall epoch millis:** every `System.currentTimeMillis()` site
   that moves becomes `Clock.System.now().toEpochMilliseconds()`.
   Stored values stay epoch-millis `Long`s; no field type changes.
2. **Instants:** `java.time.Instant` → `kotlinx.datetime.Instant`.
   Same ISO-8601 `toString()` / `parse()` shape; both libraries
   trim trailing fractional zeros in groups of 3, so telemetry
   timestamp strings keep their shape. `Instant.EPOCH` has no
   kotlinx-datetime constant — `Instant.fromEpochSeconds(0)`.
3. **ICS formatting:** UTC fields, zero-padded, `Z` suffix, via
   `toLocalDateTime(TimeZone.UTC)` + manual field formatting.
   The old pattern had no fraction field, so sub-second data was
   already dropped; the port drops it identically. No timezone
   database anywhere — every instant is UTC and `TimeZone.UTC`
   needs no tzdata on any target.
4. **Monotonic seconds (ViewerSession, rides its own move):**
   capture a `TimeSource.Monotonic` mark once at construction;
   `clock = { mark.elapsedNow().inWholeNanoseconds / 1e9 }`.
   Never re-mark per call — the origin must be stable for the
   animation player's lifetime.
5. **Particle seed:** monotonic nanoseconds from the file's
   shared origin mark (§3). Not wall millis — a seed only needs
   uniqueness, but wall time would silently coarsen its
   distribution.
6. **`Ics.fold` rewrite:** walk the line in code-point units —
   a high surrogate followed by a low surrogate is one unit
   (2 chars, 4 UTF-8 bytes); any other char is one unit with
   UTF-8 length 1/2/3 by range, **except an unpaired surrogate,
   which counts 1 byte** — the JVM original measured
   `String(Character.toChars(cp)).toByteArray(UTF_8).size`, and
   the JDK's UTF-8 encoder replaces an unpaired surrogate with
   `?` (1 byte). The appended text is the original chars,
   unchanged. `StringBuilder.setLength(0)` becomes `clear()`.
   The rewrite is differential-probed against the JVM original
   over a corpus (ASCII, é, CJK, astral pairs, lone surrogates,
   boundary lengths) before landing; the existing é-repeat fold
   test is part of the proof.
7. **Random ids:** `UUID.randomUUID().toString()` →
   `Uuid.random().toString()` — both are RFC 4122 v4, canonical
   lowercase; the strings are opaque ids either way.

## 5. Migration steps

1. **This chunk:** dependency (§3) in `build.gradle.kts`
   `commonMain.dependencies` + the JVM jar in `build-jars/`;
   `Ics.kt` → commonMain (§4 rules 2–3, 6) with its two tests →
   commonTest (kotlin.test forms; `Instant.EPOCH` →
   `fromEpochSeconds(0)`; the fold byte count via
   `encodeToByteArray()`), plus new commonTest vectors (§6);
   `Contacts.kt` → commonMain (rule 1) with its three tests →
   commonTest; `Particles.kt` → commonMain (rule 5 + the UUID
   ride-along); `ErrorRecoveryManager.kt` → commonMain (rules
   2, 7 + the seam-#8 lock form + `simpleName`); `SoundFetcher`'s
   clock default swapped in place. `ToolsTest` keeps only the
   MapTiles test in jvmTest; `ErrorRecoveryTest` stays in
   jvmTest unchanged (it asserts no timestamps).
2. **Ride-along swaps (later chunks, one line each):** Circuit
   ×4 (rule 1, with its seam-#2/#8 move), `Models.startedAt`
   (rule 1, with the seam-#1 remainder), ViewerSession's clock
   lambda (rule 4, with its own last move).
3. **Delete, don't shim:** after step 2, no `java.time` /
   `System.currentTimeMillis` / `System.nanoTime` remains in
   main code and there is no expect/actual to maintain. Verify
   by re-running the §1 greps: zero hits in `src/*/main`.

## 6. Test vectors (published values, produced by system tools in the drafts)

| Instant (ISO-8601) | Epoch seconds | Epoch millis | `Ics.date` |
| --- | --- | --- | --- |
| `2026-01-02T03:04:05Z` | `1767323045` | `1767323045000` | `20260102T030405Z` |
| `2026-01-02T04:04:05Z` | `1767326645` | `1767326645000` | `20260102T040405Z` |
| `2026-01-01T00:00:00Z` | `1767225600` | `1767225600000` | `20260101T000000Z` |
| `1970-01-01T00:00:00Z` | `0` | `0` | `19700101T000000Z` |

Plus: the fold corpus (astral-plane input folds on code-point
boundaries; a lone surrogate neither crashes nor miscounts);
`Ics.build` rejects `end == start`; reminders clamp to
`0..40320` minutes; every folded line ≤ 75 octets. The epoch row
pins the formatter: any future change must fail loudly there
rather than silently shifting every calendar notice by a timezone.

## 7. Consumer gates after this seam

- `ViewerSession` — **no unlanded seam remains.** Seams #1–#9
  have all landed their surfaces; what is left is its own move
  chunk's in-file work (its four `IOException` throws →
  `HttpException` per the seam-#9 precedent, the rule-4 clock
  lambda, and the UUID ride-alongs in its dependency web —
  `Models.kt`, `ObjectDecoder`, `SceneStore`, `SoundScene` —
  which are file moves, not seams). It stays last, as sequenced.
- `Circuit` — gated on seam #2 steps 4–5 (UDP actuals), not on
  this seam; its four rule-1 swaps ride that move.
- `SoundFetcher` — gated only on the `SoundScene` web (above).
- `Models.kt` — its `startedAt` swap rides the seam-#1 remainder
  chunk; the file's only imports are the UUID it is migrating.

## 8. Open points

- **No timezone database anywhere.** Deliberate: every instant
  is UTC. A future local-time consumer is a new design —
  `TimeZone.currentSystem()` needs tzdata on Native targets.
- **Telemetry timestamp precision** is platform-defined
  (nanoseconds where the OS provides them). Consumers treat the
  string as an opaque ISO-8601 instant, never a fixed fractional
  width.
- **`OggInfo.kt:22`** uses `Charsets.ISO_8859_1` inside
  commonMain today (flagged by the Apple draft): it compiles
  only because the JVM target resolves it and will break the
  first real native compile. Out of this seam's scope; recorded
  so the native-compile pass does not rediscover it cold.
- **Gradle verification is owed** (the sandbox cannot run
  Gradle): dependency resolution of the §3 pin on a
  Gradle-capable host, and the mingwX64/linuxX64 standalone
  native compile of the moved files, follow the established
  owed-check pattern of the prior seams.
