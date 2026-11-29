plugins {
    kotlin("multiplatform") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    id("com.android.library") version "8.5.2"
}

group = "app.linkpoint"
version = "0.1.0"

kotlin {
    // Android — consumed directly by Linkpoint-Android (Kotlin / Compose).
    androidTarget()
    jvm()

    // Apple family — Kotlin/Native frameworks.
    // Consumed by Linkpoint-Apple (iOS) and linkpoint-mac (macOS).
    iosArm64()
    iosSimulatorArm64()
    macosArm64()
    macosX64()

    // Desktop native — Kotlin/Native shared libraries with a C ABI.
    // Consumed by linkpoint-pc (Windows) and linkpoint-linux.
    mingwX64()
    linuxX64()
    linuxArm64()

    sourceSets {
        // POSIX socket actual (WORK-QUEUE item 2, step 3): the default
        // hierarchy has no posixMain intermediate set, so declare one
        // between nativeMain and the Apple/Linux families. mingwMain
        // stays on nativeMain directly — it gets the WinSock actual.
        // Gradle verification of this hierarchy is still owed (the
        // sandbox cannot run Gradle); the standalone kotlinc-native
        // compile check covers the actuals themselves.
        val posixMain by creating {
            dependsOn(nativeMain)
        }
        val appleMain by getting {
            dependsOn(posixMain)
        }
        val linuxMain by getting {
            dependsOn(posixMain)
        }
        commonMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
            // Seam #8 (docs/CONCURRENCY-SEAM-DESIGN.md): explicit atomic
            // classes + locks only; no atomicfu Gradle plugin.
            implementation("org.jetbrains.kotlinx:atomicfu:0.29.0")
            // Seam #7 (docs/DATETIME-SEAM-DESIGN.md): instants in
            // commonMain; 0.6.2 is the last stable of the designed
            // API line (0.7+ re-bases on kotlin.time stdlib types).
            implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.6.2")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-core:1.8.1")
            // The migrated core uses kotlinx.serialization.json (was an
            // `api` dependency of the Android core module).
            api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
        jvmTest.dependencies {
            // The migrated core test suite is JUnit 4, as it was in
            // Linkpoint-Android's core module.
            implementation("junit:junit:4.13.2")
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
        }
    }
}

android {
    namespace = "app.linkpoint.base"
    compileSdk = 34
}

// The migrated core suite is JUnit 4 (it ran under useJUnit() in
// Linkpoint-Android's core module).
tasks.named<Test>("jvmTest") {
    useJUnit()
    maxHeapSize = "4g"
}
