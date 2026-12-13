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

### Linux Targets

Compile Linux Kotlin/Native targets:

```bash
./gradlew :compileKotlinLinuxX64 :compileKotlinLinuxArm64
```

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
