# Bundled-resource loader seam — design

Status: IN REPO — landed with the claim (main session at Joe's direction,
2026-11-28), implementation following in the same chunk. Draft: Apple-goal
session 223, 2026-11-28, written against local HEAD `bf3c559` while the main
session was landing seam #9 in the shared tree, so per R207.3/R208.1/R217.1
that session made no tree write and no push; the draft is landed here
faithfully (this status block is the only edit), and the implementation
landing section is appended at the end when the chunk lands.

## Why this seam exists

WORK-QUEUE item 4 (XML seam), step 4, names the gate in plain words:
`Windlight` is "gated on its classpath-resource preset load (no design
specifies a common bundled-resource loader)". This design specifies it.
It is the last gate on the environment cluster: once it lands,
`Windlight.kt` + `RegionEnvironment.kt` move to commonMain and the
pre-region fallback sky works on every target, including iOS/macOS.

## §1 Audit — the live tree at local HEAD `bf3c559`

All refs below are greps/reads done this session against that HEAD. The
tree is mid-landing (seam #9), so line numbers may drift by a few lines;
the facts are structural and do not depend on them.

1. **Exactly one bundled-resource read in main code.** `grep -rn
   "getResource\|getResourceAsStream\|ClassLoader" src/commonMain
   src/jvmMain src/appleMain src/nativeMain` returns a single site:
   `src/jvmMain/kotlin/app/linkpoint/core/env/Windlight.kt:50`:
   ```kotlin
   val text = Windlight::class.java.getResourceAsStream("/windlight/$name.xml")
       ?.use { it.readBytes().toString(Charsets.UTF_8) }
       ?: error("missing windlight preset $name")
   ```
   No other main-code file names a resource, a classloader, or a
   classpath. Test code is separate (§1.6).
2. **The data is already common.** The 8 preset XMLs already live in
   `src/commonMain/resources/windlight/` (`A-12AM`, `A-3AM`, `A-6AM`,
   `A-9AM`, `A-12PM`, `A-3PM`, `A-6PM`, `A-9PM` — 32,502 bytes total,
   ~4 KB each, all pure ASCII, verified byte-by-byte this session).
   No data file moves. Only the loader is JVM-coupled.
3. **Everything else in `Windlight.kt` is already common-safe.**
   Imports are `Llsd`/`asLlsdMap` (commonMain since seam #4) plus
   `kotlin.math.*`. The parser reads 10 keys (`ambient`,
   `sunlight_color`, `blue_density`, `blue_horizon`, `haze_density`,
   `haze_horizon`, `cloud_color`, `star_brightness`, `sun_angle`,
   `east_angle`) and ignores the rest of each preset file
   (`cloud_scale`, `gamma`, `preset_num`, … — present in the XML,
   unused by the port). `vec()` reads indices 0..2 of each 4-element
   array (the 4th element is alpha; dropped, as in Lumiya's rules).
   `by lazy` presets, `at()` wraparound, `sunDirection`,
   `estimatedSunHour`, `sky()` — no platform calls anywhere.
4. **`RegionEnvironment.kt` has zero couplings of its own.** It imports
   nothing platform-specific; it calls `Windlight.*` and `Env.*`, and
   `Env` is already commonMain (`Environment.kt:37`). Its only gate is
   Windlight. It moves as a pure rename.
5. **The expect/actual pattern is established, and this is the 4th
   expect.** The tree has exactly 3 expects today: `platformName()`
   (`commonMain/.../base/Platform.kt:12`, JVM actual `PlatformJvm.kt`),
   `createUdpSocket()` (`net/UdpSocket.kt:86`, JVM `UdpSocketJvm.kt:63`,
   POSIX `posixMain/.../UdpSocketPosix.kt`), `createHttp()`
   (`net/Http.kt:55`, JVM `Http.kt:46`). This seam adds the 4th, in the
   same shape. Source sets `appleMain` and `linuxMain` are already
   declared in `build.gradle.kts` (both `dependsOn(posixMain)`), but no
   `src/appleMain/` or `src/linuxMain/` directory exists yet — the
   actuals create them. `mingwMain` stays on `nativeMain` directly (as
   for the socket seam). Kotlin 2.4.21; no `binaries.framework` block
   yet (sessions 218/222).
6. **Test-side resource use stays JVM-only and out of scope.**
   `EnvTest.kt:17` reads `/env_ref.json` (9,357 bytes) via
   `javaClass.getResourceAsStream` — that is a jvmTest fixture for the
   TypeScript-port comparison, not a runtime resource, and it stays in
   jvmTest. The `.anim` fixtures (118, AV-5) are test-only likewise.
   Only the `windlightFallbackFollowsLumiyaRules` test moves (§4 step 5).
7. **No stdlib resource API is available to lean on.** There is no
   stable common-Kotlin API in 2.4.21 for reading a bundled resource
   from common code, and the base has no Compose dependency (so Compose
   Multiplatform's `Res` is out of scope). The seam is expect/actual,
   like seams #2 and #3 — not a library, not a hand-rolled copy of a
   platform API.

## §2 Decisions

- **D1 — One expect, bytes, nullable.** In commonMain
  `core/io/BundledResource.kt` (the `core/io/` package is seam #9's;
  this seam only adds a file to it, no code dependency on #9):
  ```kotlin
  package app.linkpoint.core.io

  /** Reads a file bundled with the base, or null when it is absent.
   *  [path] is slash-separated and relative, e.g. "windlight/A-12AM.xml".
   *  The bytes are returned exactly as bundled; callers decode. */
  public expect fun readBundledResource(path: String): ByteArray?
  ```
  Nullable return, not an exception: absence is the caller's decision
  (Windlight's `error(...)` stays the caller's, message byte-identical
  — D3). `ByteArray?` keeps the read binary-safe; no text assumption.
- **D2 — Windlight changes by exactly two lines.** The loader line
  becomes
  ```kotlin
  val bytes = readBundledResource("windlight/$name.xml")
      ?: error("missing windlight preset $name")
  val text = bytes.decodeToString()
  ```
  `decodeToString()` is UTF-8 by definition; the current
  `String(bytes, Charsets.UTF_8)` is the same decode. The presets are
  pure ASCII (§1.2), so the two spellings are byte-identical on this
  data — and V1 pins the bytes, not just the parse (§6). Nothing else
  in `Windlight.kt` changes. `RegionEnvironment.kt` moves byte-identical.
- **D3 — Error strings are frozen.** `error("missing windlight preset
  $name")` stays verbatim. `parse()`'s errors (`"Windlight preset is
  not a map"`, `"Windlight preset is missing \"$key\""`, `"missing
  $key"`) stay verbatim. A missing preset must fail the same way on
  every target — it is a packaging bug, never a fallback.
- **D4 — JVM actual is the current call, moved.** In jvmMain, next to
  the other JVM actuals:
  ```kotlin
  public actual fun readBundledResource(path: String): ByteArray? =
      Windlight::class.java.getResourceAsStream("/$path")?.use { it.readBytes() }
  ```
  `Windlight` is in commonMain after the move, and a jvmMain actual may
  reference a commonMain class's `::class.java` — so the classloader
  lookup is the identical one (same class, same `"/windlight/…"` path
  with the leading slash restored here, not in the expect). The
  Android library target (`androidTarget()`) resolves the same
  classpath resource from the AAR. Behaviour on JVM is unchanged by
  construction; V1 proves it byte-for-byte.
- **D5 — Apple actual reads the app bundle; the framework-bundle
  question is verify-at-landing.** In new `src/appleMain`, Foundation
  cinterop (`platform.Foundation.NSBundle`):
  ```kotlin
  public actual fun readBundledResource(path: String): ByteArray? {
      val name = path.substringAfterLast("/").substringBeforeLast(".")
      val type = path.substringAfterLast(".", "")
      val dir = path.substringBeforeLast("/", "")
      val file = NSBundle.mainBundle.pathForResource(name, ofType = type, inDirectory = dir)
          ?: return null
      return NSData.dataWithContentsOfFile(file)?.toByteArray() // sketch; exact NSData→ByteArray bridge at landing
  }
  ```
  `pathForResource:ofType:inDirectory:` is the real NSBundle API; the
  `NSData`→`ByteArray` bridge is standard cinterop at landing time.
  Contract on the shell (Linkpoint-Apple / linkpoint-mac): the 8
  `windlight/*.xml` files are copied into the app bundle under
  `windlight/` (Xcode "Copy Bundle Resources" or the SPM resource
  equivalent) until the framework-bundle question is settled.
  **Verify-at-landing:** whether the KMP Gradle plugin (2.4.21)
  embeds `commonMain/resources` into the produced framework bundle,
  and if so the actual prefers the framework bundle over mainBundle.
  Do not guess this in the design; check it against the real plugin
  when the framework lands (session 222's `APPLE-FRAMEWORK-DESIGN`
  owns that landing). The expect's signature does not change either
  way — only the Apple's actual's lookup order does.
- **D6 — Linux/macOS-desktop actuals resolve beside the binary.**
  `linuxMain` (new dir) and `mingwMain` (exists) each get an actual
  that reads `<exe-dir>/resources/<path>`, falling back to
  `./resources/<path>` (working directory). Linux resolves the exe dir
  via `readlink("/proc/self/exe")` (`platform.posix`); Windows via
  `GetModuleFileNameW` (`platform.windows` — the WinSock actual already
  lives in `mingwMain`, so the cinterop precedent is set). The read
  itself is `fopen`/`fread`/`fclose` on POSIX, the Win32 file APIs on
  mingw. **Installer contract:** the linkpoint-linux / linkpoint-pc
  shells ship `resources/windlight/*.xml` beside the binary. The
  fallback order is the design's decision; the exact syscalls are
  verify-at-landing on a real native build (a linux_x64 probe of the
  `readlink`+`fopen` mechanism is listed in §7, not claimed here).
- **D7 — No caching, no registry, no path normalisation.** The expect
  takes the path as given; no `..`, no backslashes, no case folding.
  Windlight calls it 8 times, once, behind `by lazy` — the lazy stays
  the cache. A future resource consumer reuses the same expect; if a
  second consumer needs a directory listing or a write, that is a new
  design, not an extension of this one.
- **D8 — Test split, not test move.** `EnvTest` splits: the
  `windlightFallbackFollowsLumiyaRules` assertions move to commonTest
  as `WindlightTest` (vectors V3–V6, §6) — they exercise the real
  loader on every target, which is the point: on JVM the test proves
  classpath parity, on Native it proves the actual resolves. The
  `env_ref.json`-driven tests (`skyWaterAndAtmosphereMatchTheTypeScriptPort`,
  `dayFractionWraps`, `missingSettingsFallBackToViewerDefaults`) stay
  in jvmTest untouched — they test commonMain `Env`, which needs no
  loader. New: a JVM parity test (V1) and a missing-path test (V2).
  `commonTest/resources` is NOT used for the reference data — the moved
  vectors are small constants taken from the existing assertions, so no
  second resource-loading problem is created inside the test.
- **D9 — This seam is independent of seams #6, #7, #9.** It shares no
  files with the ByteBuffer (#6), datetime (#7), or streams (#9)
  work, and it touches no socket, crypto, or concurrency code. It can
  land in any quiet window, before or after them. Its only ordering
  constraint is the tree-quiet rule (R207.3/R208.1).
- **D10 — `RegionEnvironment.FALLBACK` is the visible behaviour.**
  Nothing about the fallback changes: before the region answers, the
  sample is the bundled presets at the estimated hour, `estimated =
  true`. The seam is invisible to callers — same values, same types,
  same laziness. The only observable change is the file's source set.

## §3 The seam (what lands)

| File | Change |
|---|---|
| `src/commonMain/kotlin/app/linkpoint/core/io/BundledResource.kt` | NEW — the expect (D1). |
| `src/commonMain/kotlin/app/linkpoint/core/env/Windlight.kt` | MOVE from jvmMain; 2-line loader change (D2). |
| `src/commonMain/kotlin/app/linkpoint/core/env/RegionEnvironment.kt` | MOVE from jvmMain; byte-identical (D2). |
| `src/jvmMain/kotlin/app/linkpoint/core/io/BundledResourceJvm.kt` | NEW — JVM actual (D4). |
| `src/appleMain/kotlin/app/linkpoint/core/io/BundledResourceApple.kt` | NEW — Apple actual, mainBundle (D5). |
| `src/linuxMain/kotlin/app/linkpoint/core/io/BundledResourceLinux.kt` | NEW — Linux actual, exe-dir + cwd (D6). |
| `src/mingwMain/kotlin/app/linkpoint/core/io/BundledResourceMingw.kt` | NEW — Windows actual, exe-dir + cwd (D6). |
| `src/commonTest/kotlin/app/linkpoint/core/WindlightTest.kt` | NEW — moved assertions + V1/V2 (§6). |
| `src/jvmTest/kotlin/app/linkpoint/core/EnvTest.kt` | EDIT — delete the moved test only. |
| `docs/RESOURCE-LOADER-DESIGN.md` | This file. |
| `docs/WORK-QUEUE.md` | Claim line (item 4 step-4 Windlight remainder) + landing note. |

No build-file change: `appleMain`/`linuxMain` source sets are already
declared (`build.gradle.kts`, the `posixMain` block); creating the
directories is enough. No new dependency. No `binaries.framework`
change — that is session 222's design, not this one.

## §4 Migration plan

1. **Claim.** WORK-QUEUE item 4, step-4 Windlight remainder:
   `IN PROGRESS (goal:linkpoint-viewer-for-apple-platforms-continual-development,
   <date>)`, pushed before the code moves (claim-before-work rule).
2. **Expect first.** Land `BundledResource.kt` (commonMain) + the JVM
   actual + V1/V2 tests. Run the non-socket suite once; V1 must pass
   (byte parity with the classpath read) before anything moves.
3. **Move the cluster.** `git mv` Windlight + RegionEnvironment to
   commonMain, apply D2's two lines, delete the moved EnvTest test.
   Move `WindlightTest` to commonTest. Run the non-socket suite once.
4. **Native actuals.** Add appleMain + linuxMain + mingwMain actuals.
   Compile-check each with the standalone kotlinc-native path
   (sessions 217/218 precedent — the sandbox has kotlinc-native
   2.4.21; Gradle verification stays owed, as the build file itself
   notes). Apple compile is UNVERIFIED-ON-APPLE until real Apple
   tooling runs it — label it so, never present the kotlinc-native
   check as an Apple build.
5. **Verify.** Non-socket suite green once; live-verify against the
   local OpenSim (login → `RegionEnvironment.FALLBACK.sample(now)` is
   exercised by the normal pre-environment path; a direct
   `Windlight.at(0.5)` noon check against V3's pinned value). Record
   the landing note in WORK-QUEUE + the landing section in this doc.
6. **Close the gate.** WORK-QUEUE item 4 step 4: Windlight +
   RegionEnvironment marked landed; the remaining step-4 gate is
   `LlsdBinary` (seams #1 + #6) and ViewerSession last.

## §5 What it unblocks / what it does not

- Unblocks: WORK-QUEUE item 4 step 4's environment remainder
  (Windlight + RegionEnvironment to commonMain); the Apple shell's
  pre-environment sky on iOS/macOS — the first visible environment
  behaviour the shell can call without a region.
- Does not unblock: EEP day-cycle parsing from the region (that is
  `Env.skyAt`, already commonMain — no gate), the renderer consuming
  the sky (AV-8 / Filament), or the framework packaging (session 222).
- Does not touch: seams #6/#7/#9, the socket tests (excluded in this
  sandbox per the standing rule), or any wire behaviour.

## §6 Test vectors (all socket-free)

- **V1 — JVM byte parity.** `readBundledResource("windlight/A-12AM.xml")`
  returns bytes equal, byte-for-byte, to
  `Windlight::class.java.getResourceAsStream("/windlight/A-12AM.xml").readBytes()`
  (jvmTest parity test). First bytes `<llsd>`; length 3,983.
  (Verified this session: the file on disk is 3,983 bytes, starts
  `<llsd>`, pure ASCII.)
- **V2 — Missing path is null, not an exception.**
  `readBundledResource("windlight/NOPE.xml") == null` on every target.
  Windlight's `error("missing windlight preset NOPE")` is asserted
  separately at the Windlight level (the caller, not the loader).
- **V3 — Noon ambient is the pinned Lumiya rule.** `Windlight.at(0.5).ambient[0]`
  equals `(1.05 / 3).pow(1 / 2.2) * 1.25` within 1e-4. Grounded: the
  A-12PM preset's `ambient[0]` is `1.0499999523162842` (read from the
  file this session), and the existing EnvTest asserts exactly this.
- **V4 — Wraparound.** `Windlight.at(0.25).ambient[1] ==
  Windlight.at(1.25).ambient[1]` within 1e-9.
- **V5 — Estimated hour.** `Windlight.estimatedSunHour(3600_000L) ==
  0.25` within 1e-9 (one SL hour = 3,600,000 ms into a 4-hour day).
- **V6 — Sun up at noon, down at midnight.** `Windlight.sky(0.5)` sun
  direction z > 0.5; `Windlight.sky(0.0)` sun direction z < 0. Grounded:
  A-12PM `sun_angle` is π/2 (1.5707963705062866), A-12AM `sun_angle` is
  3π/2 (4.7123894691467285) — read from the files this session. The
  noon `skyState` is `sunUp && !moonUp`; the overhead atmosphere color
  is bluer by day than by night (`dayBlue[2] > dayBlue[0]`,
  `night.sum() < dayBlue.sum()`).
- **V7 — Decode spelling.** `bytes.decodeToString()` on the A-12AM
  bytes equals `String(bytes, Charsets.UTF_8)` (JVM parity test; the
  data is pure ASCII, so this is a guard against a future non-ASCII
  preset silently changing the decode, not a live difference).
- **V8 — Lazy, once.** `Windlight.at(0.5)` called twice returns equal
  `ambient` values (the `by lazy` presets parse once; no re-read per
  call — observable via V3 repeated, plus a loader-call count in the
  commonTest fake if the implementer wants it; not required).

## §7 Open points / verify-at-landing

1. **Framework-bundle embedding (D5).** Whether KMP 2.4.21 copies
   `commonMain/resources` into the XCFramework — check against the
   real plugin when session 222's framework design lands. If it does,
   the Apple actual prefers the framework bundle; the shell contract
   (copy into the app bundle) is the fallback either way. The expect
   signature is unaffected.
2. **Linux/mingw resolution order (D6) — Linux half VERIFIED this
   session.** The `readlink`/`GetModuleFileNameW` + `fopen` mechanism
   was a linux_x64 kotlinc-native probe away from being
   compile-verified — the probe ran and passed (see §8): exe-dir
   resolution via `readlink("/proc/self/exe")`, `fopen`/`fread` of
   `A-12AM.xml` returning exactly 3,983 bytes starting `<llsd>`,
   missing path returning null. What remains verify-at-landing is the
   mingw half (`GetModuleFileNameW`) and the installer contract
   (shell ships `resources/windlight/*.xml` beside the binary). If the
   mingw probe shows the mechanism is awkward, the fallback is a
   shell-set resource root passed at startup (a second, later design).
3. **Android asset path.** The JVM actual covers the Android library
   target via the classpath; if Linkpoint-Android packages the base as
   an AAR without `commonMain/resources` on the classpath, that is an
   Android-packaging issue for the Android goal, not this seam — flag
   it to the Android-side session at landing time.
4. **Future consumers.** The 118 `.anim` fixtures and any future
   bundled data reuse this expect; if a consumer needs a listing or a
   write, that is a new design.

## §8 Verification performed this session (design-only)

- Greps: single resource-read site in main code (`Windlight.kt:50`);
  zero other `getResource`/`ClassLoader` sites; `RegionEnvironment`
  + `Env` coupling check; 3 expects counted; `appleMain`/`linuxMain`
  declared in `build.gradle.kts`, dirs absent; no `src/appleMain`.
- File checks (python): 8 presets, 32,502 bytes total, 0 non-ASCII
  bytes; A-12PM `ambient[0]` = 1.0499999523162842 (V3's 1.05);
  A-12PM `sun_angle` = π/2, A-12AM `sun_angle` = 3π/2 (V6).
- Existing-test read: `EnvTest.windlightFallbackFollowsLumiyaRules`
  (:79–101) — V3–V6 are its assertions, carried verbatim.
- No code changed in the shared tree; no suite run (tree mid-landing
  by the main session; a compile would race their edits). No push
  attempted. Apple-side status UNVERIFIED-ON-APPLE throughout.
- **Probe (firsts):** the D6 Linux mechanism was compile- AND
  execution-verified on linux_x64 with kotlinc-native 2.4.21
  (`hidden_files/probes/session223-resprobe.kt` →
  `session223-resprobe.kexe`, 699,280 bytes). Run output:
  `EXE-DIR=…/hidden_files/probes`, `CWD-READ=3983`,
  `FIRST=<llsd>`, `MISSING=true`, `SEAM223-PROBE-OK`. Notes: the first
  compile attempt died at the 280 s timeout while konan downloaded +
  extracted the 190 MB LLVM essentials dep (now cached in
  `/root/.konan`); the retry needed the JDK on PATH
  (`JAVA_HOME=~/workspace/tools/jdk21/jdk-21.0.13.1+2` — the minimal
  env has no `java`) and one `@OptIn(ExperimentalForeignApi)` for
  `toKString()`. The mingw half of D6 and the Apple actual are still
  verify-at-landing.
- Disk: 56 GB free at session start and end (above the 55 GB floor;
  no downloads made by this session — the 181 MB LLVM tarball went
  into `/root/.konan`, not `/home/hatch`).

## Implementation landing (main session, 2026-11-28)

Landed as designed, in the claim's chunk. The claim attribution in §4
step 1 names the Apple goal (the draft's author); the actual claim and
implementation are the main session's, at Joe's direction — the design
is session 223's, landed faithfully (the status block at the top is
the only editorial change).

**What landed.** `core/io/BundledResource.kt` — the expect, verbatim
per D1 (the tree's 4th expect). JVM actual per D4 (the identical
`Windlight::class.java` classpath lookup, leading slash restored in
the actual). Apple actual per D5 (mainBundle,
`pathForResource:ofType:inDirectory:`, NSData bridge) —
**UNVERIFIED-ON-APPLE**: no Apple toolchain exists on this VM, so the
file has never been compiled; §7.1's framework-bundle question stays
verify-at-landing, and the shell contract (preset XMLs copied into
the app bundle under `windlight/`) stands. Linux actual per D6
(`readlink("/proc/self/exe")` exe-dir, then `./resources/`), and
mingw actual per D6 (`GetModuleFileNameW` exe-dir, then
`.\resources\`; the read is the mingw CRT's `fopen`/`fread`, the
`platform.posix` stdio the WinSock actual already builds on — the
exe path round-trips through a Kotlin String into `fopen`'s
ANSI-code-page path, exact for the ASCII install paths the shell
ships to; recorded here as the landing's one simplification).
`Windlight.kt` moved with exactly D2's two lines (plus the import);
`RegionEnvironment.kt` moved byte-identical. No build-file change,
no new dependency (D7/D9 held).

**Native verification.** The Linux actual was compile-checked with
the standalone kotlinc-native 2.4.21 and *executed*: a probe kexe
read the bundled A-12AM through the actual — 3,983 bytes, head
`<llsd>`, missing path null — twice: once resolving via the exe dir
(run from `/`), once via the cwd fallback (exe in a resourceless
directory). The mingw actual compile-checks clean for mingw_x64
(probe.exe produced); it has never run — Windows execution stays
Joe-verified or pending. Two landing fixes the checks caught: a
`/*` sequence inside a KDoc comment (`windlight/*.xml`) starts a
nested comment in Kotlin and broke both native files' first
compile — reworded; and the `fseek`/`ftell` widths differ between
the Linux and mingw `platform.posix` bindings — both read helpers
normalise through `Long`, identically in both files.

**Tests.** D8's split, with one placement refinement: V1's strict
byte-parity half and V7 sit in jvmTest (`BundledResourceJvmTest`,
3 tests) because they name the classpath read they pin against;
commonTest carries V1's portable half + V2 (`BundledResourceTest`,
3 tests: the 8 presets pinned by length — 3983/4091/4104/4105/
4057/4088/3984/4090 — head `<llsd>`, missing path null) and the
moved `windlightFallbackFollowsLumiyaRules` assertions as
`WindlightTest` (V3–V6 verbatim, V8 as the repeat-call check, plus
a `RegionEnvironment.FALLBACK.sample` noon check: estimated, sun
up). EnvTest keeps only its env_ref.json tests. Preset parity is
therefore pinned three ways: loader bytes == classpath bytes
(jvmTest), bundled bytes == pinned lengths/head (commonTest), and
parsed values == the Lumiya rules (commonTest, unchanged vectors).

**Suite + live proof.** Common-source audit: commonMain compiled
alone shows exactly the four by-design expect errors
(`platformName`, `createHttp`, `createUdpSocket`,
`readBundledResource`) — no moved file touches a JVM type, and the
silent-cast sweep is clean (the cluster's only LLSD casts are on
the common `Llsd` value model; the sole remaining
`getResourceAsStream` in main code is the JVM actual itself).
Non-socket suite, run once with the standing exclusions: **469
tests** (462 baseline + 7 net new), one failure — the documented
load-dependent `TextureTest.fetcherDownloadsDecodesAndRemembersFailures`
flake (async poll budget; the same empty-request-log signature as
recorded for seams #4/#9; 2 of 3 isolated reruns green, and this
chunk's diff touches no texture-path code). Live-verified against
the local OpenSim: production login (agent 602328bc…, 20 skeleton
folders) + exactly the 10 expected caps, and the moved code
exercised end-to-end — `Windlight.at(0.5).ambient[0]` =
0.77565430 vs the pinned 0.77565432 (V3, within 1e-4) and
`RegionEnvironment.FALLBACK.sample(7200)` estimated with the sun
up. (Two harness notes: the live classpath must carry
`commonMain/resources`, as the suite's does; and spaced retries
dodge the grid's "already logged in" artefact, as before.)

**What remains.** With this landing, every seam-queue item 1–9 has
landed its surface and no unlanded seam stands in front of any
remaining move. The remaining commonMain move work is the
ViewerSession chunk and its dependency web (`Models`,
`ObjectDecoder`, `SceneStore`, the `SoundScene` cluster incl.
`SoundFetcher`'s move, `Circuit`, `Messages`, and the scene
leftovers they gate) — in-file work in that chunk, per the
datetime design's §7 statement. ViewerSession is the last move
chunk in the queue.

## §7.3 resolution — Android asset path (androidMain population, 2026-11-28)

Answered by construction at the androidMain population (main session,
2026-11-28). The flag was well-placed: as the tree stood, the presets
would **not** have reached the AAR. In the KMP default hierarchy,
resource directories are per-source-set — `commonMain/resources` is
processed for the JVM target (which is why the JVM suite's classpath
carries it), but nothing wired it into the Android target, whose only
resource dirs are androidMain's own. D4's "resolves the same classpath
resource from the AAR" was therefore a claim about a packaging step
that did not exist yet.

The construction, in `build.gradle.kts`: androidMain gains
`resources.srcDir("src/commonMain/resources")`, so AGP packages the
eight preset XMLs as the library's java resources — into the AAR, and
from there onto the consuming app's classpath, where the classpath
actual (now the shared javaMain actual, see the WORK-QUEUE landing
note) reads them with the identical `getResourceAsStream` lookup.
No second copy of the data exists; no Android-specific loader was
needed; the expect's contract is unchanged.

Verification labels, honestly: the androidMain + javaMain + commonMain
sources compile against the SDK's API-34 `android.jar` with kotlinc
`-no-jdk` (java.* resolving against Android's stub surface, 0 errors)
— the strongest check this sandbox allows. The AGP packaging step
itself (resources dir → AAR → app classpath) cannot be executed here:
Gradle does not run in this sandbox, so AAR production is owed on a
Gradle-capable machine, exactly like the hierarchy verification the
build file already records. If that future check ever contradicts the
wiring, the fallback is a literal copy of the presets under
`src/androidMain/resources` — same AGP mechanism, no design change.
