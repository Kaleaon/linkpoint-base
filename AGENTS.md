# AGENTS.md — linkpoint-base

Guidelines and local verification commands for contributors and coding agents working in `linkpoint-base`.
Verification commands match `.github/workflows/ci.yml` and `.github/workflows/lint.yml`, and release artifact commands match `.github/workflows/release.yml`.

## Overview

`linkpoint-base` is a Kotlin Multiplatform (KMP) library targeting nine platforms:

- **JVM & Android**: `jvm`, `androidTarget` (`compileSdk = 34`, `minSdk = 21`)
- **Apple (iOS & macOS)**: `iosArm64`, `iosSimulatorArm64`, `macosArm64`, `macosX64` (static `linkpoint_base` framework and iOS XCFramework)
- **Desktop Native**: `mingwX64` (Windows), `linuxX64`, `linuxArm64` (`linkpointbase` shared libraries)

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
- **Android SDK** with platform `android-34` (`ANDROID_HOME` / `ANDROID_SDK_ROOT` or `local.properties` configured) for Android tasks.
- **Apple frameworks / XCFramework**: macOS with Xcode command-line tools.
- **Linux `libcurl` headers**: `src/linuxMain/kotlin/app/linkpoint/core/net/HttpCurl.kt` binds against the system `libcurl` via `src/linuxMain/nativeInterop/cinterop/libcurl.def`, which is registered in `build.gradle.kts` on both `linuxX64()` and `linuxArm64()` and commonized into `linuxMain` via `kotlin.mpp.enableCInteropCommonization=true` in `gradle.properties`. On Ubuntu/Debian, install the `amd64` and `arm64` multiarch development headers before running Linux native tasks:
  ```bash
  CODENAME="$(lsb_release -cs)"
  sudo dpkg --add-architecture arm64
  if [ -f /etc/apt/sources.list.d/ubuntu.sources ]; then
    grep -q '^Architectures:' /etc/apt/sources.list.d/ubuntu.sources || \
      sudo sed -i '/^Types:/a Architectures: amd64' /etc/apt/sources.list.d/ubuntu.sources
    cat <<EOF | sudo tee /etc/apt/sources.list.d/ubuntu-arm64.sources >/dev/null
  Types: deb
  URIs: http://ports.ubuntu.com/ubuntu-ports
  Suites: ${CODENAME} ${CODENAME}-updates ${CODENAME}-security
  Components: main universe
  Architectures: arm64
  Signed-By: /usr/share/keyrings/ubuntu-archive-keyring.gpg
  EOF
  fi
  sudo apt-get update && sudo apt-get install -y -o Dpkg::Options::="--force-overwrite" libcurl4-openssl-dev libcurl4-openssl-dev:arm64
  ```
  Headers are intentionally **not** vendored into this repository; Gradle's cinterop task reads `curl/curl.h` from the host's development package and links dynamically with `-lcurl`. For `linuxArm64` cross-compilation on an `x86_64` host (mandatory in CI), `/usr/include/aarch64-linux-gnu/curl/curl.h` from `libcurl4-openssl-dev:arm64` must be present.
- **Loopback networking**: `:jvmTest` includes mock-grid UDP/HTTP socket tests that bind to loopback (`127.0.0.1`). Environments with restricted loopback networking cannot execute socket tests.

## Local Verification Commands

Always verify changes through Gradle rather than assembling manual `kotlinc-native` / `konanc` file lists, so local verification matches `.github/workflows/ci.yml` and `.github/workflows/lint.yml` and validates the source set wiring in `build.gradle.kts`.

### Formatting, Static Analysis, and Hygiene

Run these formatting, static analysis, and hygiene checks locally before opening or updating a pull request. They match the checks enforced by `.github/workflows/lint.yml`:

```bash
# Auto-format modified Kotlin and Gradle Kotlin script files
./gradlew spotlessApply

# Verify formatting against .editorconfig (ratcheted) and run Detekt across all 12 KMP source sets
./gradlew spotlessCheck detekt

# Run CI guardrail unit tests
PYTHONPATH=tools/ci python3 -m unittest discover -s tools/ci

# Check Kotlin production file-size ceiling (add --base-ref origin/main to verify PR ratchet)
python3 tools/ci/check_kotlin_file_size.py
python3 tools/ci/check_kotlin_file_size.py --base-ref origin/main

# Check GitHub Actions SHA pinning and checkout credential hardening
python3 tools/ci/check_workflow_pinning.py

# Run all pre-commit hygiene and local guardrail hooks
# (CI sets SKIP=spotless-check,detekt,kotlin-file-size,workflow-action-pinning here and runs those checks once in dedicated steps)
pre-commit run --all-files
```

### Ubuntu / Linux (JVM, Android, and Linux Native)

Run the full Ubuntu CI suite:

```bash
./gradlew :jvmTest :compileDebugKotlinAndroid :assembleDebug :compileKotlinLinuxX64 :linuxX64Test :compileKotlinLinuxArm64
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

# Linux ARM64 cinterop and compilation (mandatory in CI; requires libcurl4-openssl-dev:arm64)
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

### Gradle Wrapper & Dependency Verification

This repository cryptographically verifies both the Gradle wrapper distribution and all third-party plugins and dependencies:

- **Wrapper distribution checksum (`gradle/wrapper/gradle-wrapper.properties`)**: `distributionSha256Sum` pins the official SHA-256 digest of the Gradle distribution archive. When upgrading Gradle, fetch the official checksum from `https://services.gradle.org/distributions/gradle-<version>-bin.zip.sha256` and update the wrapper while preserving `networkTimeout=120000`:
  ```bash
  ./gradlew wrapper \
    --gradle-version <version> \
    --gradle-distribution-sha256-sum <sha256> \
    --network-timeout 120000
  ```
- **Dependency verification (`gradle/verification-metadata.xml` and `gradle/verification-keyring.keys`)**: Gradle enforces PGP signature and SHA-256 verification (`pgp,sha256`) for all plugins and libraries resolved from `google()`, `mavenCentral()`, and `gradlePluginPortal()`. When adding or bumping a plugin or dependency in `build.gradle.kts`, refresh the verification metadata and ASCII-armored keyring:
  ```bash
  ./gradlew --write-verification-metadata pgp,sha256 --export-keys \
    verifyCommonTestImports compileCommonMainKotlinMetadata compileKotlinJvm jvmTest \
    spotlessCheck detekt compileDebugKotlinAndroid assembleDebug \
    compileKotlinMingwX64 compileKotlinLinuxX64 dependencies
  rm -f gradle/verification-keyring.gpg
  ```
  Review the resulting diff in `gradle/verification-metadata.xml` (checking any newly added `<trusted-key>`, `<ignored-key>`, or `<sha256>` entries) and commit both `gradle/verification-metadata.xml` and `gradle/verification-keyring.keys` (do not commit the binary `gradle/verification-keyring.gpg`). Then re-run `./gradlew verifyCommonTestImports compileCommonMainKotlinMetadata jvmTest` without `--write-verification-metadata` to confirm verification passes.

## Style & Static Analysis Guardrails

- **Code style**: `.editorconfig` codifies `kotlin.code.style=official` (`ktlint_official`) with 4-space indentation, LF line endings, final newlines, trimmed trailing whitespace, and a 120-character line limit for `.kt` and `.kts` files.
- **Spotless (`ktlint`)**: Configured in `build.gradle.kts` with `ratchetFrom` pinned to the pre-adoption commit so all new and modified files are checked strictly without reformatting untouched legacy files.
- **Detekt**: Configured in `build.gradle.kts` with `config/detekt/detekt.yml`, `config/detekt/baseline.xml`, and `ignoreFailures = false` covering all 12 source sets (`androidMain`, `appleMain`, `commonMain`, `commonTest`, `javaMain`, `jvmMain`, `jvmTest`, `linuxMain`, `linuxX64Test`, `mingwMain`, `nativeMain`, `posixMain`). Do not disable rules or set `ignoreFailures = true` to bypass new violations.
- **Protocol fixtures**: Preserve intentional literal tab characters inside multiline protocol string fixtures such as `src/commonTest/kotlin/app/linkpoint/core/inventory/NotecardParserTest.kt`.

## CI Tiers & Pull Requests

- **`main` is pull-request-only**: Direct pushes, force pushes, and branch deletion on `main` are blocked by the versioned GitHub branch protection ruleset in `.github/rulesets/main-protection.json`. All changes must land via a pull request targeting `main` with resolved review threads and up-to-date passing status checks.
- **Required status checks on `main`** (both enforced by `.github/rulesets/main-protection.json` with `strict_required_status_checks_policy: true`):
  - **`CI Gate`** (`.github/workflows/ci.yml`, job `ci-gate`): Always-running aggregator job (`needs: [changes, ubuntu, cross-os]`, `if: always()`) that requires **Detect Native & Build Changes** (`changes`) and **Ubuntu (JVM, Android, Linux)** (`ubuntu`) to succeed, requires **macOS (Apple Frameworks & Tests)** and **Windows (MinGW)** (`cross-os`) to succeed whenever `run_native == 'true'`, and allows `cross-os` to be skipped only when `run_native != 'true'`.
  - **`Pre-commit, Spotless & Detekt`** (`.github/workflows/lint.yml`, job `lint`): Always-running pre-commit hygiene hooks, CI guardrail unit tests, workflow action pinning check, Kotlin file-size ceiling check, Spotless, and Detekt checks.
- Every pull request to `main` runs the **Ubuntu** job (`:jvmTest`, `:compileDebugKotlinAndroid`, `:assembleDebug`, `:compileKotlinLinuxX64`, `:linuxX64Test`, and mandatory `:compileKotlinLinuxArm64` using multiarch `libcurl4-openssl-dev:arm64` headers).
- **macOS** and **Windows** jobs run automatically on:
  - Pushes to `main`, daily scheduled runs, and manual `workflow_dispatch` runs.
  - Pull requests that modify `src/appleMain/`, `src/mingwMain/`, `src/posixMain/`, `src/nativeMain/`, `build.gradle.kts`, or `gradle.properties`.
  - Pull requests labeled with `run-all-os`.
- **Applying or syncing the `main` branch ruleset** (repository admin action):
  ```bash
  # Create the ruleset on GitHub from the versioned manifest
  gh api --method POST repos/Kaleaon/linkpoint-base/rulesets \
    --input .github/rulesets/main-protection.json

  # Or update an existing ruleset (replace <ruleset-id> from `gh api repos/Kaleaon/linkpoint-base/rulesets`)
  gh api --method PUT repos/Kaleaon/linkpoint-base/rulesets/<ruleset-id> \
    --input .github/rulesets/main-protection.json

  # Verify the active ruleset and branch protection status
  gh api repos/Kaleaon/linkpoint-base/rulesets --jq '.[] | {id, name, enforcement}'
  gh api repos/Kaleaon/linkpoint-base/branches/main --jq '.protected'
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
