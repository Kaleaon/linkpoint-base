plugins {
    kotlin("multiplatform") version "2.4.21"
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
        commonMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-core:1.8.1")
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
        }
    }
}

android {
    namespace = "app.linkpoint.base"
    compileSdk = 34
}
