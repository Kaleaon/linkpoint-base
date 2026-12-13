# linkpoint-base

The shared core of **Linkpoint Viewer** — one codebase that every
Linkpoint platform app is built on: the Second Life / OpenSim protocol
core (login, circuit, messaging, inventory, session state) with no user
interface and no platform code of its own.

**Releases:** [github.com/Kaleaon/linkpoint-base/releases](https://github.com/Kaleaon/linkpoint-base/releases)

## The language

**Kotlin**, built as a Kotlin Multiplatform module. Each platform app
compiles the base to its own native format — Android AAR, iOS/macOS
frameworks, a Windows DLL, a Linux shared library. The full decision,
the target matrix, and why no new language needed inventing:
[docs/LANGUAGE.md](docs/LANGUAGE.md).

## Consumers

| Repo | Platform | Base target |
|---|---|---|
| [Linkpoint-Android](https://github.com/Kaleaon/Linkpoint-Android) | Android | `androidTarget` |
| [Linkpoint-Apple](https://github.com/Kaleaon/Linkpoint-Apple) | iOS | `iosArm64`, `iosSimulatorArm64` |
| [linkpoint-mac](https://github.com/Kaleaon/linkpoint-mac) | macOS | `macosArm64`, `macosX64` |
| [linkpoint-pc](https://github.com/Kaleaon/linkpoint-pc) | Windows | `mingwX64` |
| [linkpoint-linux](https://github.com/Kaleaon/linkpoint-linux) | Linux | `linuxX64`, `linuxArm64` |

Design authority for everything the apps show:
[linkpoint-design](https://github.com/Kaleaon/linkpoint-design).

## Status

v0.1.0 (Nov 28, 2026). The protocol core has migrated here from
Linkpoint-Android's `core/` module — the only Linkpoint code verified
against a real grid (real OpenSim 0.9.3) — byte-identical, with its
test suite: 46 main files split into 12 platform-neutral files in
`commonMain` and 34 JVM-coupled files in `jvmMain`, 33 test-side files
in `jvmTest`. Full detail, the seams still owed, and the verification
record: [docs/CORE-MIGRATION.md](docs/CORE-MIGRATION.md). JVM-target
compilation and the non-socket tests are verified; the socket tests
cannot run in the build sandbox (its loopback is restricted). Native
verification has begun: on Nov 28, 2026 the shared code was compiled
with Kotlin/Native for Windows (mingwX64) and Linux (linuxX64) into a
standalone self-checking tester — the Linux build ran green in the
build sandbox, and Joe ran the Windows build on a real PC: ALL CHECKS
PASSED. The Apple native targets and the full library-artifact builds
of the whole module remain unverified.

## Layout

- `src/commonMain` — platform-neutral Kotlin. No platform imports, ever.
- `src/commonTest` — shared multiplatform unit tests using `kotlin.test.*`
  and `kotlinx.coroutines.test.runTest`. No `org.junit.*` or `java.*` imports.
- `src/jvmMain`, `src/nativeMain`, … — the `actual` side of each seam,
  one per platform family.
- `src/jvmTest` — the migrated core test suite (JUnit 4), including
  the mock-grid fixtures.
- `test-vectors/` — protocol conformance vectors the wire tests load.
- `docs/LANGUAGE.md` — the language decision and target matrix.
- `docs/PERFORMANCE.md` — the performance contract: how the base stays
  out of the frame loop and every platform keeps its fastest native
  stack.
- `docs/CORE-MIGRATION.md` — what migrated from Linkpoint-Android's
  core, the layout decisions, and the seams still owed.
- `docs/VOICE-SIGNALING.md` — WebRTC voice: the SimulatorFeatures gate,
  the cap signaling flow, the SLData channel, the app-facing API on
  `ViewerSession.voice`, and the platform engine boundary.

## Testing

Verify shared multiplatform test imports, common metadata compilation, and the JVM test suite locally:

```bash
./gradlew verifyCommonTestImports compileCommonMainKotlinMetadata jvmTest
```

`verifyCommonTestImports` also runs automatically as part of `check` and all target test compilation tasks (`compileTestKotlin*`, `compileDebugUnitTestKotlinAndroid`, `compileReleaseUnitTestKotlinAndroid`) to prevent `org.junit.*` or `java.*` imports from entering `src/commonTest`.

## Licence

MIT — see [LICENSE](LICENSE).
