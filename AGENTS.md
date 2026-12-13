# AGENTS.md

Guidelines for contributors and coding agents working in `linkpoint-base`.

## Linux Native Prerequisites & Verification

The Linux HTTP actual (`src/linuxMain/kotlin/app/linkpoint/core/net/HttpCurl.kt`) binds against the system `libcurl` via `src/linuxMain/nativeInterop/cinterop/libcurl.def`, which is registered in `build.gradle.kts` on both `linuxX64()` and `linuxArm64()` and commonized into `linuxMain` via `kotlin.mpp.enableCInteropCommonization=true` in `gradle.properties`.

### System prerequisite

Install the `libcurl` development headers before compiling Linux native targets:

```bash
sudo apt-get update && sudo apt-get install -y libcurl4-openssl-dev
```

Headers are intentionally **not** vendored into this repository; Gradle's cinterop task reads `curl/curl.h` from the host's development package and links dynamically with `-lcurl`.

### Local verification command

Verify Linux native cinterop generation, commonization, and compilation with:

```bash
./gradlew compileKotlinLinuxX64
```

You can also confirm that Gradle configures both Linux cinterop tasks (`cinteropLibcurlLinuxX64` and `cinteropLibcurlLinuxArm64`) via:

```bash
./gradlew tasks --all
```

> **Note on `linuxArm64`**: Cross-compiling `linuxArm64` on an `x86_64` host requires Kotlin/Native's `aarch64` toolchain to extract cleanly and matching `aarch64` `libcurl` headers to be available to `cinterop`.

## Architectural Guardrails

- Keep platform HTTP actuals dependency-free (no Ktor or other third-party HTTP libraries; see `docs/HTTP-SEAM-DESIGN.md`).
- Do not vendor system `libcurl` headers into the repository.
