# The linkpoint-base language decision

*Decided at founding, Nov 28, 2026, at Joe's direction: one shared base
module whose language every Linkpoint platform app can compile to
cleanly in its own native format — inventing a language if need be.*

## Decision: Kotlin

linkpoint-base is written in **Kotlin**, built as a **Kotlin
Multiplatform** module. One codebase compiles to a native artifact for
every platform Linkpoint ships on:

| Consumer repo | Base target | Artifact the shell consumes | How the shell uses it |
|---|---|---|---|
| Linkpoint-Android | `androidTarget` / JVM | AAR | Directly — the Android app is Kotlin / Jetpack Compose |
| Linkpoint-Apple (iOS) | `iosArm64`, `iosSimulatorArm64` | XCFramework | Swift / SwiftUI, via SKIE or plain framework export |
| linkpoint-mac | `macosArm64`, `macosX64` | Framework / XCFramework | Swift / SwiftUI macOS app |
| linkpoint-pc | `mingwX64` | `linkpointbase.dll` + generated C header | Windows shell calls the C ABI |
| linkpoint-linux | `linuxX64`, `linuxArm64` | `liblinkpointbase.so` + generated C header | Linux shell calls the C ABI |

Kotlin/Native exports a C-compatible ABI, which is the clean interop
surface on Windows and Linux, and produces real frameworks on Apple
platforms. Nothing is interpreted or emulated at runtime: each platform
runs its own native build of the same source.

## Why not invent a language?

Joe authorised inventing one *if need be*. It isn't needed, for three
concrete reasons:

1. **Kotlin already does exactly this.** A purpose-built language would
   first need a compiler per target (Android/JVM, iOS, macOS, Windows,
   Linux) before a single line of protocol code could ship. Kotlin's
   compilers for all five already exist and are maintained.
2. **The verified core is already Kotlin.** The only Linkpoint code ever
   proven against a real grid — the protocol core in Linkpoint-Android,
   210 tests, end-to-end against real OpenSim 0.9.3 — is Kotlin, and its
   sources are platform-neutral. Writing the base in anything else means
   re-proving all of that in a new language for no gain.
3. **The shells are platform languages anyway.** SwiftUI, WinUI, GTK/Qt
   shells would still be written per platform; an invented base language
   would add a second new language on top of them instead of removing
   one.

## Rules the base lives by

- **No platform imports in `commonMain`.** Platform differences are
  `expect`/`actual` seams: UDP sockets (the hardest — the Android core's
  `DatagramSocket` circuit), HTTP, message digests, clock, and storage.
  The JVM-only surface of the existing core is small and inventoried
  (17 files, all with standard multiplatform replacements).
- **Protocol behaviour is never invented.** Wire behaviour is specified
  from the official Second Life viewer and Firestorm sources; where they
  disagree, the official viewer wins and the disagreement is recorded.
- **Design lands upstream first.** All design lives in linkpoint-design;
  the base implements behaviour, it does not originate look or layout.
- **The base is versioned independently.** Each platform app pins the
  base version it was built and verified against.

## Performance

The base is not allowed to be the slow part. It compiles ahead-of-time
to machine code on every target (Kotlin/Native via LLVM on Apple,
Windows and Linux; ART on Android), and the contract in
[PERFORMANCE.md](PERFORMANCE.md) keeps it out of the frame loop:
rendering and UI run in each platform's own fastest native stack, and
the base works at network rate behind a coarse-grained boundary.

## Verification status at founding

The founding skeleton's `commonMain` + `jvmMain` sources compile clean
with kotlinc 2.4.21 (JVM target, multiplatform mode) and the compiled
smoke check runs. Native-target compilation (Kotlin/Native for iOS,
macOS, Windows, Linux) requires a Gradle + Kotlin/Native toolchain run,
which the founding sandbox cannot do — its Gradle daemon networking is
blocked and no Kotlin/Native compiler is installed there. That first
native build is the base's first work item, and until it runs, native
artifacts are **unverified**, stated plainly.

**Update, Nov 28, 2026:** the first native builds have run.
Kotlin/Native 2.4.21 (standalone, on a Linux host) compiled the shared
sources for mingwX64 and linuxX64 into a self-checking tester; the
Linux build passed in the sandbox and the Windows build passed on
Joe's PC the same day (ALL CHECKS PASSED, `platform: native
(windows)`). The founding caveat now covers only the Apple targets
and the full library-artifact builds of the whole module.
