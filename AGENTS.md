# AGENTS.md — linkpoint-base

Instructions for contributors and coding agents verifying changes in `linkpoint-base` locally before pushing.

## Overview

`linkpoint-base` is a Kotlin Multiplatform (KMP) library targeting nine platforms:

- **JVM & Android**: `jvm`, `androidTarget` (`compileSdk = 34`)
- **Apple (iOS & macOS)**: `iosArm64`, `iosSimulatorArm64`, `macosArm64`, `macosX64` (static `linkpoint_base` framework)
- **Desktop Native**: `mingwX64` (Windows), `linuxX64`, `linuxArm64`

All shared protocol logic lives in `src/commonMain` with no platform imports. Platform actuals live in `src/javaMain`, `src/jvmMain`, `src/androidMain`, `src/nativeMain`, `src/posixMain`, `src/appleMain`, `src/linuxMain`, and `src/mingwMain`.

## Prerequisites

- **JDK 17+** (CI uses Temurin JDK 17 via `actions/setup-java@v4`) and the pinned Gradle `8.14.3` wrapper (`./gradlew` / `.\gradlew.bat`).
- **Android SDK** with platform `android-34` (`ANDROID_HOME` configured) for Android tasks.
- **Linux `libcurl` headers**: `src/linuxMain/nativeInterop/cinterop/libcurl.def` requires the system `libcurl` development headers. On Ubuntu/Debian, install them before running Linux native tasks:
  ```bash
  sudo apt-get update && sudo apt-get install -y libcurl4-openssl-dev
  ```
  For `linuxArm64` cross-compilation, ARM64 `curl/curl.h` headers must be available (for example under `/usr/include/aarch64-linux-gnu/curl/curl.h` or `/usr/include/curl/curl.h`).
- **Loopback networking**: `:jvmTest` includes mock-grid UDP/HTTP socket tests that bind to loopback (`127.0.0.1`). Environments with restricted loopback networking cannot execute socket tests.

## Local Verification Commands

These commands match the exact Gradle tasks executed by `.github/workflows/ci.yml`.

### Ubuntu / Linux (JVM, Android, and Linux Native)

Run the full Ubuntu CI suite:

```bash
./gradlew :jvmTest :compileDebugKotlinAndroid :assembleDebug :compileKotlinLinuxX64 :linuxX64Test
```

Or run individual checks:

```bash
# JVM + commonTest suite (requires loopback networking for socket tests)
./gradlew :jvmTest

# Android library compilation and debug AAR assembly
./gradlew :compileDebugKotlinAndroid :assembleDebug

# Linux x64 compilation and native commonTest suite (requires libcurl4-openssl-dev)
./gradlew :compileKotlinLinuxX64 :linuxX64Test

# Linux ARM64 compilation (when ARM64 libcurl cross-headers are available)
./gradlew :compileKotlinLinuxArm64
```

### macOS (Apple Frameworks and macOS Native Tests)

Run the full macOS CI suite (requires a macOS host with Xcode):

```bash
./gradlew :linkReleaseFrameworkIosSimulatorArm64 :linkDebugFrameworkIosArm64 :linkDebugFrameworkMacosArm64 :linkDebugFrameworkMacosX64 :macosArm64Test :macosX64Test
```

### Windows (MinGW Native)

Run the full Windows CI suite:

```powershell
.\gradlew.bat :compileKotlinMingwX64 :mingwX64Test
```

## CI Tiers & Pull Requests

- Every pull request to `main` runs the **Ubuntu** job (`:jvmTest`, `:compileDebugKotlinAndroid`, `:assembleDebug`, `:compileKotlinLinuxX64`, `:linuxX64Test`, plus `:compileKotlinLinuxArm64` when ARM64 cross-headers are present).
- **macOS** and **Windows** jobs run automatically on:
  - Pushes to `main`, daily scheduled runs, and manual `workflow_dispatch` runs.
  - Pull requests that modify `src/appleMain/`, `src/mingwMain/`, `src/posixMain/`, `src/nativeMain/`, `build.gradle.kts`, or `gradle.properties`.
  - Pull requests labeled with `run-all-os`.
