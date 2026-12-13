# AGENTS.md — linkpoint-base

Guidelines for contributors and coding agents verifying changes in `linkpoint-base` locally before pushing.

## Overview

`linkpoint-base` is a Kotlin Multiplatform (KMP) library targeting nine platforms:

- **JVM & Android**: `jvm`, `androidTarget` (`compileSdk = 34`, `minSdk = 21`)
- **Apple (iOS & macOS)**: `iosArm64`, `iosSimulatorArm64`, `macosArm64`, `macosX64` (static `linkpoint_base` framework)
- **Desktop Native**: `mingwX64` (Windows), `linuxX64`, `linuxArm64`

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

## Prerequisites

- **JDK 17+** (CI uses Temurin JDK 17 via `actions/setup-java@v4`) and the pinned Gradle `8.14.3` wrapper (`./gradlew` / `.\gradlew.bat`).
- **Android SDK** with platform `android-34` (`ANDROID_HOME` or `local.properties` configured) for Android tasks.
- **Linux `libcurl` headers**: `src/linuxMain/kotlin/app/linkpoint/core/net/HttpCurl.kt` binds against the system `libcurl` via `src/linuxMain/nativeInterop/cinterop/libcurl.def`, which is registered in `build.gradle.kts` on both `linuxX64()` and `linuxArm64()` and commonized into `linuxMain` via `kotlin.mpp.enableCInteropCommonization=true` in `gradle.properties`. On Ubuntu/Debian, install the development headers before running Linux native tasks:
  ```bash
  sudo apt-get update && sudo apt-get install -y libcurl4-openssl-dev
  ```
  Headers are intentionally **not** vendored into this repository; Gradle's cinterop task reads `curl/curl.h` from the host's development package and links dynamically with `-lcurl`. For `linuxArm64` cross-compilation on an `x86_64` host, Kotlin/Native's `aarch64` toolchain and matching `aarch64` `libcurl` headers must be available (for example under `/usr/include/aarch64-linux-gnu/curl/curl.h` or `/usr/include/curl/curl.h`).
- **Loopback networking**: `:jvmTest` includes mock-grid UDP/HTTP socket tests that bind to loopback (`127.0.0.1`). Environments with restricted loopback networking cannot execute socket tests.

## Local Verification Commands

Always verify changes through Gradle rather than assembling manual `kotlinc-native` / `konanc` file lists, so local verification matches `.github/workflows/ci.yml` and validates the source set wiring in `build.gradle.kts`.

### Ubuntu / Linux (JVM, Android, and Linux Native)

Run the full Ubuntu CI suite:

```bash
./gradlew :jvmTest :compileDebugKotlinAndroid :assembleDebug :compileKotlinLinuxX64 :linuxX64Test
```

Or run individual checks:

```bash
# Common multiplatform metadata compilation
./gradlew :compileCommonMainKotlinMetadata

# JVM compilation and JUnit 4 + commonTest suite (requires loopback networking for socket tests)
./gradlew :compileKotlinJvm
./gradlew :jvmTest

# Run a single JVM test class or method quickly during iteration
./gradlew :jvmTest --tests "app.linkpoint.core.<TestClassName>"

# Android library compilation and debug AAR assembly
./gradlew :compileDebugKotlinAndroid :assembleDebug

# Linux x64 cinterop, compilation, and native commonTest suite (requires libcurl4-openssl-dev)
./gradlew :compileKotlinLinuxX64 :linuxX64Test

# Linux ARM64 compilation (when ARM64 libcurl cross-headers are available)
./gradlew :compileKotlinLinuxArm64
```

You can also confirm that Gradle configures both Linux cinterop tasks (`cinteropLibcurlLinuxX64` and `cinteropLibcurlLinuxArm64`) via `./gradlew tasks --all`.

### macOS (Apple Frameworks and macOS Native Tests)

Run the full macOS CI suite (requires a macOS host with Xcode):

```bash
./gradlew :linkReleaseFrameworkIosSimulatorArm64 :linkDebugFrameworkIosArm64 :linkDebugFrameworkMacosArm64 :linkDebugFrameworkMacosX64 :macosArm64Test :macosX64Test
```

To compile Apple targets without linking frameworks:

```bash
./gradlew :compileKotlinIosArm64 :compileKotlinIosSimulatorArm64 :compileKotlinMacosArm64 :compileKotlinMacosX64
```

### Windows (MinGW Native)

Run the full Windows CI suite:

```powershell
.\gradlew.bat :compileKotlinMingwX64 :mingwX64Test
```

On non-Windows hosts, you can still cross-compile `commonMain`, `nativeMain`, and `mingwMain` together:

```bash
./gradlew :compileKotlinMingwX64
```

## CI Tiers & Pull Requests

- Every pull request to `main` runs the **Ubuntu** job (`:jvmTest`, `:compileDebugKotlinAndroid`, `:assembleDebug`, `:compileKotlinLinuxX64`, `:linuxX64Test`, plus `:compileKotlinLinuxArm64` when ARM64 cross-headers are present).
- **macOS** and **Windows** jobs run automatically on:
  - Pushes to `main`, daily scheduled runs, and manual `workflow_dispatch` runs.
  - Pull requests that modify `src/appleMain/`, `src/mingwMain/`, `src/posixMain/`, `src/nativeMain/`, `build.gradle.kts`, or `gradle.properties`.
  - Pull requests labeled with `run-all-os`.

## Architectural Guardrails

- Keep platform HTTP actuals dependency-free (no Ktor or other third-party HTTP libraries; see `docs/HTTP-SEAM-DESIGN.md`).
- Do not vendor system `libcurl` headers into the repository.
