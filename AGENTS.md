# AGENTS.md

Guidelines and local verification commands for contributors and coding agents working in `linkpoint-base`.
Release artifact commands below match the CI workflow in `.github/workflows/release.yml`.

## Prerequisites

- JDK 21 (Gradle wrapper `./gradlew` is checked in).
- Android SDK (`ANDROID_HOME` / `ANDROID_SDK_ROOT` or `local.properties`) with `compileSdk = 34` for Android builds.
- Linux native builds require `libcurl` development headers (`libcurl4-openssl-dev` on Debian/Ubuntu) for `src/linuxMain/nativeInterop/cinterop/libcurl.def`.
- Apple framework / XCFramework builds require macOS with Xcode command-line tools.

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

## Local Verification Commands

Run these formatting, static analysis, and hygiene checks locally before opening or updating a pull request. They match the checks enforced by `.github/workflows/lint.yml`:

```bash
# Auto-format modified Kotlin and Gradle Kotlin script files
./gradlew spotlessApply

# Verify formatting against .editorconfig (strict, ratcheted from adoption commit)
./gradlew spotlessCheck

# Run Detekt static analysis across all 12 Kotlin Multiplatform source sets
./gradlew detekt

# Run all pre-commit hygiene and Kotlin guardrail hooks
pre-commit run --all-files
```

## Style & Static Analysis Guardrails

- **Code style**: `.editorconfig` codifies `kotlin.code.style=official` (`ktlint_official`) with 4-space indentation, LF line endings, final newlines, trimmed trailing whitespace, and a 120-character line limit for `.kt` and `.kts` files.
- **Spotless (`ktlint`)**: Configured in `build.gradle.kts` with `ratchetFrom` pinned to the pre-adoption commit so all new and modified files are checked strictly without reformatting untouched legacy files.
- **Detekt**: Configured in `build.gradle.kts` with `config/detekt/detekt.yml`, `config/detekt/baseline.xml`, and `ignoreFailures = false` covering all 12 source sets (`androidMain`, `appleMain`, `commonMain`, `commonTest`, `javaMain`, `jvmMain`, `jvmTest`, `linuxMain`, `linuxX64Test`, `mingwMain`, `nativeMain`, `posixMain`). Do not disable rules or set `ignoreFailures = true` to bypass new violations.
- **Protocol fixtures**: Preserve intentional literal tab characters inside multiline protocol string fixtures such as `src/commonTest/kotlin/app/linkpoint/core/inventory/NotecardParserTest.kt`.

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

## Local Release Artifact Build Commands

Pass `-PreleaseVersion=<semver>` (without a leading `v`, e.g. `-PreleaseVersion=0.1.0`) to set the project version. When omitted, `build.gradle.kts` defaults to `0.1.0`.

### Android AAR (`ubuntu-latest` / any host with Android SDK)

```bash
./gradlew assembleRelease -PreleaseVersion=0.1.0 --no-daemon
```

Output: `build/outputs/aar/linkpoint-base-release.aar` (includes bundled `src/commonMain/resources`).

### Linux x64 Shared Library (`ubuntu-latest`)

On Debian/Ubuntu, you can optionally isolate the `curl/` header directory and pass `-PlibcurlIncludeDir` / `-PlibcurlLibDir` to match CI:

```bash
mkdir -p /tmp/curl-inc-x64
ln -sfn /usr/include/x86_64-linux-gnu/curl /tmp/curl-inc-x64/curl
./gradlew linkReleaseSharedLinuxX64 \
  -PreleaseVersion=0.1.0 \
  -PlibcurlIncludeDir=/tmp/curl-inc-x64 \
  -PlibcurlLibDir=/usr/lib/x86_64-linux-gnu \
  --no-daemon
```

Outputs: `build/bin/linuxX64/releaseShared/liblinkpointbase.so` and `build/bin/linuxX64/releaseShared/liblinkpointbase_api.h`.

### Linux arm64 Shared Library (`ubuntu-latest` with arm64 multiarch `libcurl4-openssl-dev:arm64`)

```bash
mkdir -p /tmp/curl-inc-arm64
ln -sfn /usr/include/aarch64-linux-gnu/curl /tmp/curl-inc-arm64/curl
./gradlew linkReleaseSharedLinuxArm64 \
  -PreleaseVersion=0.1.0 \
  -PlibcurlIncludeDir=/tmp/curl-inc-arm64 \
  -PlibcurlLibDir=/usr/lib/aarch64-linux-gnu \
  --no-daemon
```

Outputs: `build/bin/linuxArm64/releaseShared/liblinkpointbase.so` and `build/bin/linuxArm64/releaseShared/liblinkpointbase_api.h`.

### iOS XCFramework and macOS Frameworks (`macos-latest`)

```bash
./gradlew \
  assembleLinkpoint_baseReleaseXCFramework \
  linkReleaseFrameworkMacosArm64 \
  linkReleaseFrameworkMacosX64 \
  -PreleaseVersion=0.1.0 \
  --no-daemon
```

Outputs:
- `build/XCFrameworks/release/linkpoint_base.xcframework`
- `build/bin/macosArm64/releaseFramework/linkpoint_base.framework`
- `build/bin/macosX64/releaseFramework/linkpoint_base.framework`

### Windows x64 DLL (`windows-latest`)

```powershell
.\gradlew.bat linkReleaseSharedMingwX64 -PreleaseVersion=0.1.0 --no-daemon
```

Outputs: `build/bin/mingwX64/releaseShared/linkpointbase.dll` and `build/bin/mingwX64/releaseShared/linkpointbase_api.h`.

## Checksum and Provenance Verification

### Generate and verify `SHA256SUMS.txt` locally

```bash
cd dist
LC_ALL=C sha256sum linkpoint-base-* | sort -k2 > SHA256SUMS.txt
sha256sum -c SHA256SUMS.txt
```

### Verify SLSA build provenance on a published release asset

```bash
gh attestation verify <artifact-file> --repo Kaleaon/linkpoint-base
```

## Architectural Guardrails

- Keep platform HTTP actuals dependency-free (no Ktor or other third-party HTTP libraries; see `docs/HTTP-SEAM-DESIGN.md`).
- Do not vendor system `libcurl` headers into the repository.
