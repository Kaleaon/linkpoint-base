# AGENTS.md

Guidelines for contributors and coding agents working in `linkpoint-base`.

## Source Set Hierarchy

`build.gradle.kts` defines the Kotlin Multiplatform source set hierarchy explicitly:

- `commonMain` — platform-neutral protocol core (no platform imports).
  - `javaMain` -> `commonMain`
    - `jvmMain` -> `javaMain`
    - `androidMain` -> `javaMain` (also includes `src/commonMain/resources`)
  - `nativeMain` -> `commonMain`
    - `posixMain` -> `nativeMain`
      - `appleMain` -> `posixMain` -> `iosArm64Main`, `iosSimulatorArm64Main`, `macosArm64Main`, `macosX64Main`
      - `linuxMain` -> `posixMain` -> `linuxX64Main`, `linuxArm64Main`
    - `mingwMain` -> `nativeMain` -> `mingwX64Main`

Keep `mingwMain` attached directly to `nativeMain` (independent of `posixMain`) so Windows targets compile the WinSock, WinHttp, and Win32 `actual` implementations under `src/mingwMain/kotlin` without conflicting with POSIX `actual` implementations.

## Local Gradle Verification

Always verify changes through Gradle rather than assembling manual `kotlinc-native` / `konanc` file lists, so local verification matches CI and validates the source set wiring in `build.gradle.kts`.

### Windows (`mingwX64`)

Compile `commonMain`, `nativeMain`, and `mingwMain` together for Windows:

```bash
./gradlew :compileKotlinMingwX64
```

### Common Metadata

Verify common multiplatform metadata compilation:

```bash
./gradlew :compileCommonMainKotlinMetadata
```

### JVM Compilation & Tests

Compile JVM sources and run the JUnit 4 test suite:

```bash
./gradlew :compileKotlinJvm
./gradlew :jvmTest
```

To run a single test class or method quickly during iteration:

```bash
./gradlew :jvmTest --tests "app.linkpoint.core.<TestClassName>"
```

### Linux Targets (`linuxX64`, `linuxArm64`)

The Linux HTTP actual (`src/linuxMain/kotlin/app/linkpoint/core/net/HttpCurl.kt`) binds against the system `libcurl` via `src/linuxMain/nativeInterop/cinterop/libcurl.def`, which is registered in `build.gradle.kts` on both `linuxX64()` and `linuxArm64()` and commonized into `linuxMain` via `kotlin.mpp.enableCInteropCommonization=true` in `gradle.properties`.

Install the `libcurl` development headers before compiling Linux native targets:

```bash
sudo apt-get update && sudo apt-get install -y libcurl4-openssl-dev
```

Headers are intentionally **not** vendored into this repository; Gradle's cinterop task reads `curl/curl.h` from the host's development package and links dynamically with `-lcurl`.

Verify Linux native cinterop generation, commonization, and compilation with:

```bash
./gradlew :compileKotlinLinuxX64
```

You can also confirm that Gradle configures both Linux cinterop tasks (`cinteropLibcurlLinuxX64` and `cinteropLibcurlLinuxArm64`) via:

```bash
./gradlew tasks --all
```

> **Note on `linuxArm64`**: Compiling both Linux targets (`./gradlew :compileKotlinLinuxX64 :compileKotlinLinuxArm64`) on an `x86_64` host requires Kotlin/Native's `aarch64` toolchain to extract cleanly and matching `aarch64` `libcurl` headers to be available to `cinterop`.

### Apple Targets (macOS host)

Compile Apple Kotlin/Native targets and static frameworks (requires a macOS host with Xcode):

```bash
./gradlew :compileKotlinIosArm64 :compileKotlinIosSimulatorArm64 :compileKotlinMacosArm64 :compileKotlinMacosX64
```

### Android Target

Compile Android sources (requires an Android SDK configured via `ANDROID_HOME` or `local.properties`):

```bash
./gradlew :compileDebugKotlinAndroid
```

## Architectural Guardrails

- Keep platform HTTP actuals dependency-free (no Ktor or other third-party HTTP libraries; see `docs/HTTP-SEAM-DESIGN.md`).
- Do not vendor system `libcurl` headers into the repository.
