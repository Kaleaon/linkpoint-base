# Seam #9 — Streams / Inflater / Base64 — design

Status: drafted Session 217 (2026-11-28, Apple goal); LANDED in-repo by the
main session at Joe's direction, 2026-11-28, with the claim of WORK-QUEUE.md
item 9. The body below is the Session 217 draft verbatim (its two
re-verification appendices included); implementation-time corrections and
the landing record are appended at the end, per the pattern of seams #5/#8.
Landing was NOT attempted in Session 217: the main session pushed AV-8
(remote `11d6fc1c`) two minutes before the landing check, so per R208.1 no
tree write and no push was attempted.

Audit base: local HEAD `55df735` (remote `11d6fc1c`, tree `146e061d` both sides,
working tree clean at audit time). All counts below were re-verified against
that tree this session (grep over `src/commonMain`, `src/jvmMain`,
`src/nativeMain`).

Apple-side status: UNVERIFIED-ON-APPLE. Native claims in §3 were verified with
kotlinc-native 2.4.21 on linux_x64 (probe compiled + ran) and ios_arm64
(library compile only — no Apple SDK here, so no link/run).

## §1 — Audit: what seam #9 actually is

The queue title says "Streams / Inflater / Base64". Base64 is NOT this seam's:
`java.util.Base64` in main code is exactly `Llsd.kt` + `XmlRpc.kt`, both owned
by seam #4 (XML), which moves Base64 with it. Seam #9 is the remainder — seven
sub-items, all in `jvmMain` today except one latent leak in `commonMain`:

| # | JVM coupling | Files / sites | Notes |
|---|--------------|---------------|-------|
| 9a | `java.io.ByteArrayOutputStream` | `net/Wire.kt` (encoder + `WireEncoder` builder, lines 129–254), `scene/LlMesh.kt:111` (inflate output), `scene/AppearanceTextureEntry.kt:103,117,123` (encoder) | `Http.kt:47` is seam #3's actual, `Llsd.kt`/`XmlRpc.kt` `ByteArrayInputStream` is seam #4's — NOT #9 |
| 9b | `java.util.zip.Inflater` | `scene/LlMesh.kt:108` — one site, `.llm` mesh-block inflate | No `Deflater`/GZIP/CRC anywhere: inflate-only |
| 9c | `java.util.Random` | `scene/Particles.kt:107` — `rnd.nextFloat()` via `rand()` | Seed is a `Long` ctor param (default `System.nanoTime()` — that default is seam #7's, not #9's) |
| 9d | `java.net.URI` | `tools/Contacts.kt:3,57–66` — WEB link validation only | Reads scheme / userInfo / host / rawPath; stores `uri.toString()` |
| 9e | `java.util.TreeMap` | `scene/KeyframeMotion.kt:412,432` — `TreeMap<Float, Quat>` / `TreeMap<Float, Vec3>` | Duplicate times collapse on put (comment cites the viewer's `std::map`); read once via `entries.map` |
| 9f | `java.io.IOException` as a *thrown* type | `ViewerSession.kt` (4 sites), `SoundFetcher.kt` (2), `TextureData.kt` (1), `Login.kt` (1), `Caps.kt` (2), `AssetFetcher.kt` (2), `AnimationFetcher.kt` (2) | No main-code `catch (IOException)` anywhere; tests assert the type at `LoginTest.kt:150`, `TextureTest.kt:56`, `SessionRobustnessTest.kt:86` (socket test — sandbox-excluded) |
| 9g | `java.lang.Math` + `System.arraycopy` | `image/J2kDecoder.kt` — `floorDiv` ×3, `floorMod` ×1, `arraycopy` ×4 (8 sites) | `ViewerSession.kt:766` `Math.sqrt/pow` is NOT #9 — it moves when that file moves (gated on seams 7+8) |

Latent leak found while auditing (not in the queue title): `commonMain`
`terrain/TerrainComposition.kt:84` uses `Math.round(...)` with no import. It
compiles today ONLY because the standalone compile recipe compiles common
sources together with JVM sources, so `java.lang`'s default import leaks in.
In a real KMP build this is a compile error. It is fixed by this seam (§4).

Out of scope (owned elsewhere): UUID (#1), `DatagramSocket`/`InetAddress`
(#2), `HttpURLConnection`/`URL` (#3), `javax.xml`/Base64/`ByteArrayInputStream`
(#4), `MessageDigest` (#5), `ByteBuffer` (#6), `java.time`/`nanoTime` (#7),
`ConcurrentHashMap`/atomics (#8).

## §2 — Decisions

- **9a — hand-rolled common `ByteArrayBuilder`.** Growable `ByteArray` with
  `writeByte(Int)`, `writeBytes(ByteArray)`, `writeBytes(ByteArray, off, len)`,
  `size`, `toByteArray()` (must COPY, never alias the buffer). No
  expect/actual, no library — mirrors seams #4/#5. Wire's uses are exactly
  `write(Int)` / `write(ByteArray)` / `toByteArray()`; LlMesh needs the
  `(buf, 0, n)` overload; `WireEncoder`'s reusable `out` field (line 232)
  becomes a builder instance field. The capacity-hint constructor arg
  (`ByteArrayOutputStream(n)`) is a hint only — the builder takes the same
  hint and may ignore it.
- **9b — hand-rolled pure-Kotlin inflate (RFC 1951) in commonMain.**
  One call site, zero native dependencies on all five platform targets, and
  the same no-library precedent as #4/#5. Expect/actual over zlib
  (JVM `Inflater`; Native libz via cinterop — libz is present on Apple and
  Linux, mingw availability UNVERIFIED) is the documented fallback if the
  pure implementation proves too big for one enabling chunk. Either way the
  enabling chunk must differential-test against system zlib (§6 V2).
  Behaviour to preserve verbatim: `setInput(data, off, len)` slicing;
  8192-byte output chunking; the loop breaks (returns PARTIAL output, no
  error) when `inflate()` returns 0 with input exhausted or a dictionary
  required; `require(size <= MAX_INFLATED)` (32 MiB, `LlMesh.kt:13`) after
  each chunk append — it throws, it does not return; `finally { inf.end() }`
  becomes nothing (no native resource to release).
- **9c — `kotlin.random.Random(seed)`**, VERIFIED on Native this session
  (§3). The sequence DIFFERS from `java.util.Random` (different algorithm)
  — invisible: values feed particle jitter only, and the tests assert
  counts/ranges, never exact values (`MeshAndSceneTest.emitterBurstsAgesAndDies`:
  count in 3..9, ≤ 400). The `Long` seed param and its `System.nanoTime()`
  default stay as they are; the default moves with seam #7.
- **9d — hand-rolled minimal URL validator in common code.** Validation-only:
  the current code never resolves or normalises — it only reads scheme,
  userInfo, host, rawPath, and stores `uri.toString()`. Replace with string
  splitting over the already-present scheme regex
  (`^[a-zA-Z][a-zA-Z0-9+.-]*:`), plus host/userInfo/path extraction that
  reproduces `java.net.URI`'s answers on the vector inputs (§6 V4). Preserve
  every error string verbatim, and the `host.contains('.')` rule exactly —
  do NOT "fix" it in this seam. Verify-at-enabling-chunk: `uri.toString()`
  equals the input string for every vector input (it does on the JVM for
  well-formed inputs; pin it rather than assume it).
- **9e — build in `MutableMap`, sort keys on read.** There is NO stdlib
  sorted map on Kotlin/Native (§3): `sortedMapOf` and `Map.toSortedMap()`
  are unresolved under kotlinc-native 2.4.21 on linux_x64 AND ios_arm64,
  although the same code compiles on JVM kotlinc. The decoder's only reads
  are `rotMap.entries.map { ... }` / `posMap.entries.map { ... }` (lines
  463–464), so `entries.sortedBy { it.key }` preserves the sorted-iteration
  contract exactly, and `MutableMap.put` preserves the duplicate-time
  collapse. If sort-on-read proves awkward in a later consumer, the fallback
  is a small hand-rolled sorted-array map — NOT an expect/actual `TreeMap`
  for two sites.
- **9f — common `IoFailure(message: String) : Exception`.** The fetchers throw
  it as a failure signal; nothing in main code catches `IOException`, so the
  swap is a throw-site + 3 test-assertion change (`LoginTest.kt:150`,
  `TextureTest.kt:56`, `SessionRobustnessTest.kt:86`). `UdpSocketJvm` already
  catches real `IOException` internally and returns failure values (seam #2),
  so it is untouched. `MockGrid`'s catches are test-only JVM code — untouched.
- **9g — hand-rolled `floorDiv`/`floorMod` + `ByteArray.copyInto`.**
  Both VERIFIED on Native this session (§3): `copyInto` is common stdlib;
  floor division is 4 lines (`q = a / b; if (a % b != 0 && signs differ) q--`).
  `Math.round` in `TerrainComposition.kt:84` becomes `roundToInt()` —
  VERIFIED: on Native, `roundToInt(2.5f) == 3` and `roundToInt(3.5f) == 4`,
  i.e. ties round up exactly like `Math.round` for the non-negative values
  this site produces (0..255) — with `import kotlin.math.roundToInt`
  (kotlin.math is NOT a default import; the first probe failed on exactly
  that). `floor(x + 0.5f).toInt()` is the equally-correct alternative if a
  reviewer prefers the explicit form.

## §3 — Native verification (Session 217, kotlinc-native 2.4.21)

Probe: `hidden_files/test-vectors/session217-probe/probe.kt` (+ `mini.kt`,
`mini2.kt`). linux_x64 binary compiled and RAN (`SEAM9-PROBE-OK`); ios_arm64
compiled as a library (no link/run — no Apple SDK here).

- `kotlin.random.Random(1).nextFloat()` works; first two values on linux_x64
  observed `0.13972723, 0.6433261` (recorded, not pinned — see V3).
- `ByteArray.copyInto(dst, 1, 2, 4)` works: `[0, 3, 4, 0, 0]`.
- Hand-rolled `floorDiv`/`floorMod` match `java.lang.Math` on the probe
  table: `floorDiv(-7,2)=-4`, `floorDiv(7,2)=3`, `floorDiv(-7,-2)=3`,
  `floorMod(-7,2)=1`, `floorMod(7,-2)=-1`.
- `2.5f.roundToInt()==3`, `3.5f.roundToInt()==4` (ties up, like `Math.round`).
- **`sortedMapOf` and `Map.toSortedMap()` are UNRESOLVED on linux_x64 and
  on ios_arm64** (same files compile clean on JVM kotlinc 2.4.21). The
  "cannot infer type for type parameter 'V'" errors in the probe were the
  cascade of the unresolved call, not a real inference problem. This kills
  the obvious `TreeMap` replacement and is the reason for the §2 9e decision.
- Probe needed `java` on PATH for kotlinc-native (`run_konan` invokes it):
  `PATH=$HOME/workspace/tools/jdk21/jdk-21.0.13.1+2/bin:...`. First run also
  downloaded the libffi dependency into the konan cache (now cached).

## §4 — Migration plan (one bounded chunk each, in queue order within the seam)

1. **Step 1 — `ByteArrayBuilder` + Wire swap.** New common file, Wire encoder
   + `WireEncoder` builder onto it. Tests: existing Wire round-trip tests
   (no new vectors needed beyond V1).
2. **Step 2 — pure-Kotlin inflate + LlMesh swap.** `inflate()` in commonMain;
   LlMesh's private `inflate()` delegates; `ByteArrayBuilder` collects
   output (needs step 1). Tests: §6 V2, incl. differential fuzz vs system zlib.
3. **Step 3 — Random swap (Particles).** One-line construction change +
   `import kotlin.random.Random`. Tests: existing emitter test (ranges only).
4. **Step 4 — URI validator (Contacts).** Hand-rolled validator + swap the
   WEB branch. Tests: §6 V4.
5. **Step 5 — TreeMap swap (KeyframeMotion).** `MutableMap` build +
   `entries.sortedBy { it.key }` reads. Tests: existing KeyframeMotion tests
   + V5 duplicate-collapse case.
6. **Step 6 — `IoFailure` swap.** New common exception; 14 throw sites;
   3 test assertions. Tests: the asserting tests themselves.
7. **Step 7 — J2kDecoder Math/arraycopy + TerrainComposition `Math.round`.**
   Self-contained; `TerrainComposition` is the only commonMain change in
   this seam. Tests: existing J2K tests + V6/V8.

Steps 1, 3, 4, 6, 7 are independent of each other; step 2 needs step 1;
step 5 is independent. Any step may land alone.

## §5 — Gating / sequencing

- `Wire.kt` moves to commonMain when #6 (ByteBuffer cursor) AND #9 (step 1)
  both land — encoder side is #9, cursor side is #6.
- `LlMesh.kt` moves when #4 (Llsd) + #9 (steps 1–2) land.
- `KeyframeMotion.kt` moves when #1 (UUID) + #6 (ByteBuffer) + #9 (step 5) land.
- `AppearanceTextureEntry.kt` moves when #1 (UUID in `writeUuid`) + #9
  (step 1) land.
- `Contacts.kt`, `Particles.kt`, `J2kDecoder.kt` need only #9.
- `TerrainComposition.kt` is ALREADY in commonMain — its `Math.round` fix
  (step 7) is the only change this seam makes to an already-common file,
  and it is the one place where the standalone compile recipe is currently
  masking a real KMP compile error.

## §6 — Test vectors (all socket-free; run under the JVM suite)

- **V1 — ByteArrayBuilder:** empty builder `toByteArray()` is empty (not null);
  write 1 byte, 300 bytes (past initial capacity — growth), `writeBytes(b, off,
  len)` slices; two `toByteArray()` calls return equal but independent arrays
  (mutating one does not affect the other); `size` tracks exactly.
- **V2 — inflate:** (a) pinned zlib stream of a known payload — generate at
  the enabling chunk with system `zlib`/`gzip` and commit the bytes, decode
  equals the payload; (b) empty input → empty output; (c) truncated stream →
  partial output, no error, no hang; (d) dictionary-required stream → empty
  output (break, not error); (e) stream expanding past 32 MiB → throws
  (the `MAX_INFLATED` require); (f) differential fuzz: N random payloads
  (fixed seeds), pure inflate == system zlib output byte-for-byte.
- **V3 — Random:** same seed → identical sequences across two emitters;
  every value in [0, 1); `Random(1)` first values observed on linux_x64
  `0.13972723, 0.6433261` — recorded for reference, NOT asserted (target
  drift is possible; determinism + range are the vector).
- **V4 — URI validator:** `example.com` → ok, label `example.com`,
  url `https://example.com`; `https://example.com/a?b=c` → ok;
  `http://example.com/` → ok, label `example.com` (path `/` dropped);
  `ftp://example.com` → "Only http and https links are allowed.";
  `https://user@example.com` → "Links with a username or password are not
  allowed."; `https://localhost` → "That is not a valid web address."
  (no dot); `https://` / garbage → "That is not a valid web address.";
  stored url equals the input string for every ok-case (the
  `uri.toString()`-verbatim check).
- **V5 — TreeMap replacement:** insert keys out of order (2.5, 0.5, 1.5) →
  iteration order 0.5, 1.5, 2.5; insert a duplicate key → value overwritten,
  size unchanged; empty map → empty key list.
- **V6 — floorDiv/floorMod table:** `(-7,2)→(-4,1)`, `(7,2)→(3,1)`,
  `(-7,-2)→(3,-1)`, `(7,-2)→(-4,-1)`, `(0,5)→(0,0)`, `(-1,2)→(-1,1)`.
- **V7 — IoFailure:** a fetcher failing on a bad HTTP status throws a
  failure whose type is the new common exception (not `java.io.IOException`);
  message text unchanged.
- **V8 — roundToInt tie:** `roundToInt(2.5f)==3`, `roundToInt(3.5f)==4`,
  `roundToInt(0.5f)==1`; `TerrainComposition.toBytes` on values
  `[0f, 1.5f, 3f]` → bytes `[0, 128, 255]` (1.5/3*255 = 127.5 → 128).

## §7 — Open points (verify at landing, not blockers)

- OP1: pure-Kotlin inflate size — if the implementation exceeds one bounded
  enabling chunk, land the expect/actual zlib fallback instead and revisit;
  the differential-fuzz requirement (V2f) stands either way.
- OP2: `Contacts` `uri.toString()`-verbatim — if any vector input
  round-trips differently under the hand-rolled validator, the validator
  must reproduce `URI.toString()`'s output for that input (usually the input
  itself), not the input.
- OP3: `J2kDecoder` is `jvmMain` image code with no other JVM couplings after
  step 7 — its move to commonMain is a separate decision (image pipeline
  ownership), not this seam's.
- OP4: `kotlin.random.Random` algorithm stability across Native targets —
  V3 asserts determinism + range only; if a future target changes the
  algorithm, particle visuals shift slightly and no test breaks.

## Rules added this session

- **R217.1 — No push within minutes of a sibling push.** Remote HEAD moved
  twice inside this session window (MessageDigest landing `08771d3e`, then
  AV-8 `11d6fc1c` 2 min before the landing check). A tree that only just went
  clean is NOT settled: the sibling session is active. Landing requires the
  tree clean AND quiet inside the session window, per R208.1 — this session
  deferred the #6/#7/#8 landings on that ground even though the tree was
  clean at check time.
- **R217.2 — `sortedMapOf` / `toSortedMap()` do not exist on Kotlin/Native.**
  Verified kotlinc-native 2.4.21, linux_x64 + ios_arm64: both unresolved,
  while the same code compiles on JVM kotlinc. Any design that reaches for a
  stdlib sorted map on Native is wrong; use `MutableMap` + `keys.sorted()`
  (verified) or a hand-rolled sorted structure.
- **R217.3 — kotlinc-native needs `java` on PATH** (JDK at
  `~/workspace/tools/jdk21/jdk-21.0.13.1+2/bin`); first use downloads the
  libffi dependency into the konan cache. `kotlin.math` is NOT a default
  import — `roundToInt`/`floor` need explicit imports.

## Re-verification — Session 219 (2026-11-28 18:38–18:50 CST, local HEAD `6ec5b0a`, remote `7037aa7e`)

Audit re-run against the live tree. **§1 HOLDS with ONE correction and two
confirmed explanations:**

- **CORRECTION — 9d `java.net.URI` is 2 sites, not 1.** `Contacts.kt:3,57–66`
  (WEB validation, imported) stands — and `Login.kt:119`
  `isSecondLifeLoginServer` uses an inline fully-qualified
  `java.net.URI(loginUrl).host` (no import line, so an import-scoped grep
  misses it; from commit `11cb451`, the login-password fix, which predates
  Session 217's audit). It is a host check (`isHostOrSubdomain` against
  `lindenlab.com` / `secondlife.com`), not a validator. Decision impact:
  the §2 9d hand-rolled replacement must cover host extraction + subdomain
  matching too, and step 4 (or a step-4b) must swap the Login site as well —
  the decision itself (hand-rolled, no expect/actual) is unchanged. V4
  gains a host-extraction vector: `isSecondLifeLoginServer` on
  `https://login.agni.lindenlab.com/cgi-bin/login.cgi` → true,
  `https://127.0.0.1:9000/` → false, `https://evil-lindenlab.com/` → false.
- **9a — `ByteArrayOutputStream` raw grep now shows 4 files incl. `Http.kt`,
  but #9's scope is still exactly 3** (Wire, LlMesh, AppearanceTextureEntry).
  `Http.kt`'s site is the `UrlConnectionHttp` body read (`:36`,
  `val out = ByteArrayOutputStream()`), present since the original migration
  (`337671e`) — seam #3's actual, as §1 already records (its line ref has
  drifted from `:47` to `:36` after the seam-#3 steps 1–2 landing rewrote
  the file; `Http`/`HttpResponse` now live in commonMain). No drift.
- **9f — `IOException` throws are now 12 sites in 6 files (was 14 in 8).**
  The 2-site drop is exactly Caps' two throws migrated to `HttpException`
  by seam #3 step 2 (`Caps.kt:19,42` verified; zero `IOException` left in
  Caps). The §2 9f decision (common `IoFailure`) is unaffected; step 6's
  count is now 12 throw sites + the same 3 test assertions.
- **9b/9c/9e/9g hold exactly:** Inflater 1 site (`LlMesh.kt:108`);
  `java.util.Random` 1 site (`Particles.kt:107`); TreeMap 2 use sites
  (`KeyframeMotion.kt:412,432`); floorDiv/floorMod/arraycopy still exactly
  8 direct sites, all `J2kDecoder.kt`; Base64 still exactly `Llsd.kt` +
  `XmlRpc.kt` — and those two files are being moved to commonMain by the
  main session RIGHT NOW (seam #4 enabling chunk in flight: deleted from
  jvmMain, untracked counterparts under commonMain), so §1's "Base64 moves
  with #4" is being realized live.
- **Latent leak confirmed still present:** `Math.round` at commonMain
  `terrain/TerrainComposition.kt:84` (path correction: `terrain/`, not
  `scene/`), untouched since the migration commit. Step 7 still owns it.

**Landing deferred (second deferral for #9):** the main session is actively
landing seam #4's enabling chunk inside this session window (claim `6ec5b0a`
at 00:38:48 UTC; tree dirty — `ViewerSession.kt`, `CentralBake.kt`,
`CentralBakeTest.kt`, `MockGrid.kt` modified; `Llsd.kt` + `XmlRpc.kt` deleted
from jvmMain with untracked commonMain counterparts)
and remote HEAD `7037aa7e` is ahead of local `6ec5b0a`. Per R207.3/R208.1/
R217.1 no tree write and no push was attempted. No code changed in this
session; no suite run (the tree is mid-edit by the sibling — a compile would
race their edits; the greps above are the verification). Apple-side status
UNVERIFIED-ON-APPLE. Disk 56 GB free (above the 55 GB floor; no downloads
made).

## Re-verification — Session 221 (2026-11-28 19:10–19:20 CST, local HEAD `d06cd75`, remote `aa8c16d3`, trees identical `1be410a0`)

Audit re-run against the live tree. **§1 HOLDS with two drifts, both caused by the seam #3 step 4 / seam #4 step 3 landing (`d06cd75` / remote `aa8c16d3`):**

- **DRIFT 1 — 9d `java.net.URI` is back to 1 real site.** Session 219's correction (2 sites) is superseded: `Login.kt` moved to commonMain and its inline `java.net.URI(loginUrl).host` is GONE — replaced by the small common host parser (`isSecondLifeLoginServer` now in commonMain; only doc comments at `Login.kt:137,142` still mention `java.net.URI`). The only remaining site is `Contacts.kt:3` (WEB validation, imported). V4's host-extraction half is therefore already done by the Login move; V4 keeps the Contacts validator vectors plus the host-extraction vectors (now regression pins on the landed parser, not new work). The §2 decision (hand-rolled, no expect/actual) is unchanged; step 4 no longer needs a Login swap.
- **DRIFT 2 — `IOException` throws 14 → 11.** Session 217 counted 14 throws; Caps' 2 migrated in seam #3 step 2 (session 219: 12); Login's transport-failure throw migrated to `HttpException` in the Login move (now 11): `ViewerSession` 4 (:457 handshake timeout, :806/:812 inventory, :885 region lookup), `SoundFetcher` 2 (:60, :61), `TextureData` 1 (:111), `AssetFetcher` 2 (:42, :91), `AnimationFetcher` 2 (:48, :50). All 11 are HTTP-status failures — the design's common `IoFailure`/`HttpException` decision covers them unchanged. (Two further `IOException` matches are `UdpSocketJvm.kt:41,53` catches — seam #2's, not #9's.)
- **Holds:** `ByteArrayOutputStream` still 4 files incl. `Http.kt` (seam #3's; #9's scope still exactly Wire, LlMesh, AppearanceTextureEntry); `Inflater` exactly 1 site (`LlMesh.kt:108`); `java.util.Random` exactly 1 site (`Particles.kt:107`); `TreeMap` exactly 2 sites (`KeyframeMotion.kt:412,432`); `floorDiv`/`floorMod`/`arraycopy` 15 line matches, all in `J2kDecoder.kt` (session 217's "8 sites" counted distinct call expressions; the file is unchanged — counting-method difference, not drift); **zero `import java.util.Base64` remains in main code** — only doc comments in commonMain `llsd/Base64.kt` mention it (Base64 fully moved with seam #4).

**Landing deferred a third time:** remote HEAD moved inside this session window (main session pushed `aa8c16d3` at 01:10:21 UTC); the sibling is active right now, so per R207.3/R208.1/R217.1 no tree write and no push was attempted. No code changed in this session; no suite run (design-only chunk). Apple-side status UNVERIFIED-ON-APPLE. Disk 56 GB free (above the 55 GB floor; no downloads made).

---

## Implementation landing (main session, 2026-11-28)

Landed by the main session at Joe's direction, on top of the claim
commit that brought this design in-repo. All seven steps implemented;
the audit below is the claiming session's own, on the live tree.

**Audit (start of landing).** `ByteArrayOutputStream` in main code:
`Wire.kt` (encoder + `WireEncoder` field), `LlMesh.kt:111`,
`AppearanceTextureEntry.kt:103/117/123` — plus `Http.kt:36`, seam
#3's JVM actual, out of scope and untouched. `Inflater`: exactly one
site, `LlMesh.kt:108`. `java.util.Random`: exactly one site,
`Particles.kt:107`. `java.net.URI`: exactly one site, `Contacts.kt:3`.
`TreeMap`: `KeyframeMotion.kt:412,432`. `java.io.IOException` throws
remaining: 10 (`ViewerSession` ×4, `SoundFetcher` ×2, `AssetFetcher`
×2, `AnimationFetcher` ×2 — `TextureData`'s had already migrated with
seam #8; session 221's count of 11 predates that move). Two leaks
inside already-common files: `J2kDecoder`'s `java.lang.Math`
floorDiv/floorMod/round sites and `TerrainComposition.kt:84`'s
`Math.round` (the latent leak session 217 flagged), plus
`AppearanceTextureEntry`'s `java.lang.Long.numberOfLeadingZeros`.

**What landed.**
- `core/io/ByteArrayBuilder.kt` — the common growable byte buffer
  (step 1); `Wire.kt` swapped onto it (encoder + `WireEncoder`).
- `core/io/ZlibInflater.kt` — pure-Kotlin zlib/DEFLATE decode (step
  2), puff's canonical-Huffman shape with a resumable phase machine
  (per-symbol bit checkpoint; stored/dynamic headers re-enter
  cleanly; Adler-32 verified at the trailer; FDICT reports
  needsDictionary with no output). `LlMesh.inflate` swapped onto it —
  loop, partial-output breaks, and the `MAX_INFLATED` cap unchanged.
  One defect found by the seam's own differential fuzz and fixed
  before landing: the code-length order table had symbols 1 and 15
  transposed against RFC 1951 §3.2.7 — invisible to streams whose
  HCLEN stays under 17 (including this doc's pinned vectors), fatal
  to real compressor output; the V2f fuzz is the regression pin.
- Step 3: `Particles` jitter on `kotlin.random.Random` (in place).
- Step 4: `core/tools/WebAddress.kt` — the hand-rolled validator;
  `Contacts`' WEB branch rewired onto it. The JDK's rules were
  pinned by two probes against JDK 21 before writing it: the scheme
  check is case-sensitive; a registry-based authority (bad host or
  port) nulls host AND userInfo together; a numeric last host label
  demands a valid dotted quad; the stored URL is the input verbatim.
  The loose `host.contains('.')` rule is preserved, per §2.
- Step 5: `KeyframeMotion`'s TreeMaps → plain maps + sorted reads
  (in place; the file stays gated on seam #6).
- Step 6: the 10 remaining `IOException` throws → the common
  `HttpException` (the type seams #3/#4/#8 already established —
  session 221's "IoFailure/HttpException decision" resolved for
  HttpException; messages byte-identical, status attached where a
  status exists). `SessionRobustnessTest`'s one assertion updated
  to match (the test stays suite-excluded per Joe's rule).
- Step 7: `J2kDecoder` + `TerrainComposition` on common
  `core/io/IntMath.kt` floorDiv/floorMod and `roundToInt()`.

**Moves.** The bake cluster moved to commonMain with its seam-#1
UUID ride-along: `AppearanceTextureEntry` (ByteArrayBuilder swap +
common `Uuid` + `countLeadingZeroBits`), `BakedTextures`,
`CentralBake`, `BakeController`. The silent-cast trap was verified
closed after the move: `CentralBake.requestBake`'s texture map is
`List<Uuid>` end-to-end now (the seam-#4 `UuidBridge` bridge is
gone — there is no boundary left), and the one consumer-side bridge
is `OwnAppearance.outboundTextures`, which converts its faces map
to common `Uuid` at the call. **Consumer follow-up:** linkpoint-pc
calls `BakeController.bakedTextureUrl` with `java.util.UUID`; its
next build against base bridges via `UuidBridge`, as with the voice
cluster in seam #8.

**Corrections to §5 recorded at implementation time.**
- `LlMesh` does NOT move: it decodes its header with `LlsdBinary`
  (jvmMain, gated on seams #1 + #6), not the XML `Llsd` §5 counted.
  Its inflater/streams couplings — this seam's part — are swapped.
- `AssetFetcher` therefore does NOT move either (its `MeshFetcher`
  consumes `LlMesh`; `SculptFetcher` shares the file), and its
  `ConcurrentHashMap` caches were NOT swapped — outside this design;
  they ride the file's own move chunk when seams #1 + #6 land.
- `Particles` and `Contacts` got their step-3/step-4 swaps in place
  but stay jvmMain: both carry seam-#7 clock defaults the audit
  missed (`System.nanoTime()` seed default; `System.currentTimeMillis()`
  decode default), and `Particles` also holds seam-#1 UUID fields.

**Verification.** Non-socket suite **446 tests, all green** (423
baseline + 23 new: ByteArrayBuilder ×4, ZlibInflater pinned ×9,
ZlibDifferential ×3 incl. the 32 MiB cap and the JDK differential
fuzz across 8 payload shapes × levels 0/1/6/9 + truncations,
IntMath ×3 incl. the TerrainComposition tie vector, Random ×2,
ToolsTest V4 ×1, KeyframeMotion V5 ×1). Joe's exclusions observed;
no known flake fired. Live-verified against the local OpenSim:
production login + caps fetch with the moved code (agent
602328bc-…, 20 skeleton folders, exactly the 10 expected caps).
Apple-side status UNVERIFIED-ON-NATIVE (the common code is
stdlib-only; the Kotlin/Native probes behind §3 stand).
