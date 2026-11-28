# linkpoint-base

The shared core of **Linkpoint Viewer** — one codebase that every
Linkpoint platform app is built on: the Second Life / OpenSim protocol
core (login, circuit, messaging, inventory, session state) with no user
interface and no platform code of its own.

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

Founding skeleton, v0.1.0 (Nov 28, 2026): project layout, the language
decision, and the first shared types (`Uuid`, the `platformName`
expect/actual seam). The protocol core migrates here from
Linkpoint-Android's `core/` module — the only Linkpoint code verified
against a real grid (210 tests, real OpenSim 0.9.3) — keeping its tests
as it moves. JVM-target compilation of the skeleton is verified;
native-target builds are the first work item and are unverified until
they run on a machine with a full Gradle + Kotlin/Native toolchain.

## Layout

- `src/commonMain` — platform-neutral Kotlin. No platform imports, ever.
- `src/jvmMain`, `src/nativeMain`, … — the `actual` side of each seam,
  one per platform family.
- `docs/LANGUAGE.md` — the language decision and target matrix.
- `docs/PERFORMANCE.md` — the performance contract: how the base stays
  out of the frame loop and every platform keeps its fastest native
  stack.

## Licence

MIT — see [LICENSE](LICENSE).
