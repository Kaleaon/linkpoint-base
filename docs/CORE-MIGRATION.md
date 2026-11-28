# Core migration — the protocol core moves into linkpoint-base

*Nov 28, 2026. The verified Linkpoint protocol core — formerly the
`core/` module of Linkpoint-Android — now lives in this repo, in Kotlin
Multiplatform layout, with its test suite.*

## Lineage

Linkpoint is Lumiya's successor: it carries on the Lumiya viewer's
legacy under a new name, and both projects keep working — Lumiya stays
maintained and shippable while Linkpoint grows out of it. The core
migrated here descends from the same programme as the Lumiya
modernization work, and Lumiya's hard-won, verified protocol and
rendering findings are part of Linkpoint's heritage, not scrap. This
migration touches nothing in the Lumiya tree.

Within Linkpoint itself, this core is the only code verified against a
real grid: it ran end-to-end against a real OpenSim 0.9.3 (login, chat,
dialogs, teleport) from the React-Linkpoint `android-kotlin/` lineage,
and its behaviour specs come from the official viewer and Firestorm,
implemented fresh — the official viewer remains the spec wherever
anything disagrees.

## What migrated

From Linkpoint-Android's `core/` (the GitHub import tree, main
`e19e637c`), copied **byte-identical** — no protocol behaviour changed,
no file edited:

| Set | Files | Lines | Destination |
|---|---|---|---|
| Core main sources | 46 `.kt` | 7,160 | split below |
| — platform-neutral | 12 `.kt` | 996 | `src/commonMain/kotlin/app/linkpoint/core/` |
| — JVM-coupled (for now) | 34 `.kt` | 6,164 | `src/jvmMain/kotlin/app/linkpoint/core/` |
| Test sources | 31 `.kt` | — | `src/jvmTest/kotlin/app/linkpoint/core/` |
| Test fixtures (mock grid) | 2 `.kt` | — | `src/jvmTest/kotlin/app/linkpoint/core/mock/` |
| Windlight presets | 8 `.xml` | — | `src/commonMain/resources/windlight/` |
| Test resources | 95 files | — | `src/jvmTest/resources/` |
| Wire conformance vectors | 1 `.json` | — | `test-vectors/protocol/` (repo root) |

Notes on the less obvious pieces:

- **Test fixtures were flattened into `jvmTest`.** In Linkpoint-Android
  the mock grid lived in a Gradle `java-test-fixtures` source set,
  shared with the app module's tests. KMP has no direct equivalent in
  this build yet, so the fixtures sit in `jvmTest` alongside the tests
  that use them. If the Android app later consumes fixtures from here,
  they move to a proper fixtures source set then.
- **The wire vectors were almost left behind.** `WireConformanceTest`
  loads `test-vectors/protocol/master_message_template_vectors.json`
  relative to the working directory; in the old monorepo that resolved
  to the React-Linkpoint repo root, and the file never made it into the
  Linkpoint-Android import. It is migrated here from the React-Linkpoint
  tree so the conformance test can pass from this repo.
- **Dependencies** (versions unchanged from the Android core):
  kotlinx-coroutines-core 1.10.2, kotlinx-serialization-json 1.8.1
  (now declared in `commonMain`), JUnit 4.13.2 +
  kotlinx-coroutines-test 1.10.2 in `jvmTest`. The serialization
  compiler plugin is applied in `build.gradle.kts`.

## Layout decisions

The split was computed, not guessed: a file went to `commonMain` only
if it has no JVM imports **and** everything it references (types,
top-level functions, properties) is also in `commonMain`. The result:

- **12 files are genuinely platform-neutral today** — among them the
  AIS3 inventory client and repository, the UDP inventory data source
  (it speaks through the circuit interface, not sockets), Ogg/J2K
  entropy parsing, spatial audio math, the avatar skeleton, terrain
  composition, and the viewer's identity constants.
- **34 files remain JVM-coupled for now** and live in `jvmMain`, where
  the JVM target compiles them exactly as before. They are not forced
  into `commonMain` with silent compromises; each coupling is a named
  seam owed below.
- **`androidMain` is not populated yet.** The Android app keeps using
  its own `core/` module until the base's Android target carries the
  seams; nothing about this migration changes what Linkpoint-Android
  builds today.

### The UUID question

The base skeleton has its own common `app.linkpoint.base.Uuid`; the
core uses `java.util.UUID` in 14 files. They were **not** merged in
this migration: the core is the verified reference and stays
byte-identical, and the two types differ subtly
(`java.util.UUID.fromString` accepts some non-canonical forms the base
type rejects). The core's UUID use is seam #1 below; when it is done,
the core adopts the base type (or an expect/actual alias of it) as one
deliberate, tested change — not as a side effect of moving files.

## Seams still owed (in rough priority order)

1. **UUID** — 14 files (`Messages`, `Models`, `Objects`,
   `ObjectDecoder`, `Particles`, `TextureEntry`, `Llsd`, `LlsdBinary`,
   `Wire`, `ViewerSession`, the sound trio, `AssetFetcher`,
   `TextureData`, `ErrorRecoveryManager`). Unblocks most of the tree.
2. **UDP socket** — `Circuit` (`DatagramSocket`). The hardest seam;
   the expect/actual boundary the base was designed around.
3. **HTTP** — `Http` (`HttpURLConnection`) → Ktor or expect/actual.
4. **XML** — `Llsd` and `XmlRpc` (`org.w3c.dom`,
   `DocumentBuilderFactory`) → a KMP XML parser or expect/actual.
5. **Digests** — `Login`, `AccountKey` (`MessageDigest`) →
   expect/actual.
6. **Byte codec** — `Wire`, `LlsdBinary` (`java.nio.ByteBuffer`) →
   okio or expect/actual byte buffers.
7. **Time** — `Ics`, `ErrorRecoveryManager` (`java.time`) →
   kotlinx-datetime.
8. **Concurrency helpers** — `ConcurrentHashMap`, atomics
   (`SceneStore`, `TextureData`, `AssetFetcher`, `Circuit`,
   `ViewerSession`) → kotlinx atomics / synchronized structures.
9. **Streams & compression** — `java.io` in `Http`/`Llsd`/`LlMesh`
   (`Inflater`), `java.util.Base64` → KMP equivalents.

## Verification (Nov 28, 2026, in the build sandbox)

Gradle cannot run reliably in this sandbox (its daemon's loopback TCP
is intercepted by VM network policy), so verification used the
standalone Kotlin 2.4.21 compiler with JDK 21, following the pattern
that verified the founding skeleton:

- **Full JVM compile — PASS.** All 50 main files (15 common incl. the
  base skeleton, 35 JVM) compiled with `-Xmulti-platform` and the
  serialization plugin: 0 errors, one jar.
- **Common-source audit — PASS.** `commonMain` compiled alone shows
  exactly one error: the skeleton's `platformName` expect has no actual
  in a common-only compile — the expected seam, by design. No core file
  in `commonMain` references a JVM type or a `jvmMain` file.
- **Test compile — PASS.** 32 of 33 test-side files (30 test files +
  both mock-grid fixtures) compiled against JUnit 4.13.2 with 0 errors.
  `ErrorRecoveryTest` is migrated but was excluded from this compile:
  it is the one file needing `kotlinx-coroutines-test`, which is not
  available offline in this sandbox. It compiles wherever the declared
  `jvmTest` dependencies can resolve.
- **Test run — 22 of 31 classes fully green (175 tests OK).** Every
  non-socket test passes, including login (12), mesh/scene (13),
  sound scene (27), spatial audio (16), wire (8) and the wire
  conformance vectors (2). The 4 live-grid classes self-skip green, as
  designed. Two early failures were harness artifacts, fixed and
  re-run green: EnvTest needed the common resources on the classpath,
  and WireConformanceTest needed the vectors file migrated (above).
- **Socket tests cannot run in this sandbox.** MockGridTest,
  MockGridSoundTest, RadarTest, SessionTest (3/3),
  TeleportSessionLifecycleTest (1 of 3) fail on loopback sockets
  (`Connection reset`, handshake timeouts), and RegionSwitchTest,
  SessionRobustnessTest, SocialTest, SoundProtocolTest time out —
  the sandbox intercepts loopback TCP, the same policy that blocks
  Gradle's daemon. The code under test is byte-identical to the suite
  that passes in the Android repo's own environment; these classes are
  expected to run under `./gradlew :core:test`-equivalent conditions
  (here: the `jvmTest` task) on an unrestricted machine.

Honest limits of this verification: the hand-rolled classpath used
kotlinx-serialization **1.6.2** runtime jars (what the sandbox had)
against the declared 1.8.1 — compile and tests were unaffected, but a
Gradle build resolves the declared versions. The core was originally
built with Kotlin 2.1.21; it compiles clean under 2.4.21. **No
native-target compilation has been run** — Kotlin/Native builds remain
unverified until they run on a machine with a full Gradle +
Kotlin/Native toolchain, and nothing here claims otherwise.
