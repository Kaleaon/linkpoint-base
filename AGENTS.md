# AGENTS.md

Instructions and local verification commands for working in `linkpoint-base`.
These commands match the CI release workflow in `.github/workflows/release.yml`.

## Prerequisites

- JDK 21 (Gradle wrapper `./gradlew` is checked in).
- Android SDK (`ANDROID_HOME` / `ANDROID_SDK_ROOT`) with `compileSdk = 34` for Android AAR builds.
- Linux native builds require `libcurl` development headers (`libcurl4-openssl-dev` on Debian/Ubuntu) for `src/linuxMain/nativeInterop/cinterop/libcurl.def`.
- Apple framework / XCFramework builds require macOS with Xcode command-line tools.

## Local Release Artifact Build Commands

Pass `-PreleaseVersion=<semver>` (without a leading `v`, e.g. `-PreleaseVersion=0.1.0`) to set the project version. When omitted, `build.gradle.kts` defaults to `0.1.0`.

### Android AAR (`ubuntu-latest` / any host with Android SDK)

```bash
./gradlew assembleRelease -PreleaseVersion=0.1.0 --no-daemon
```

Output: `build/outputs/aar/linkpoint-base-release.aar` (includes bundled `src/commonMain/resources`).

### Linux x64 Shared Library (`ubuntu-latest`)

On Debian/Ubuntu, isolate the `curl/` header directory so Kotlin/Native's bundled sysroot headers are not shadowed by `/usr/include/x86_64-linux-gnu`:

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

## Running Tests

Run the JVM test suite (JUnit 4):

```bash
./gradlew jvmTest --no-daemon
```

For targeted test runs:

```bash
./gradlew jvmTest --tests "app.linkpoint.core.<TestClass>" --no-daemon
```
