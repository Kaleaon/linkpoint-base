import org.gradle.api.tasks.testing.AbstractTestTask
import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.mpp.apple.XCFramework

plugins {
    kotlin("multiplatform") version "2.4.21"
    kotlin("plugin.serialization") version "2.4.21"
    id("com.android.library") version "8.5.2"
    id("com.diffplug.spotless") version "7.2.1"
    id("io.gitlab.arturbosch.detekt") version "1.23.8"
}

group = "app.linkpoint"
version = providers
    .gradleProperty("releaseVersion")
    .map { it.trim().removePrefix("v") }
    .orNull
    ?.takeIf { it.isNotEmpty() }
    ?: "0.1.0"

kotlin {
    // Android — consumed directly by Linkpoint-Android (Kotlin / Compose).
    androidTarget {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }
    jvm {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    // Apple family — Kotlin/Native frameworks.
    // Consumed by Linkpoint-Apple (iOS) and linkpoint-mac (macOS).
    iosArm64()
    iosSimulatorArm64()
    macosArm64()
    macosX64()

    // Desktop native — Kotlin/Native shared libraries with a C ABI.
    // Consumed by linkpoint-pc (Windows) and linkpoint-linux.
    val libcurlIncludeDir =
        providers
            .gradleProperty("libcurlIncludeDir")
            .orNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    val libcurlLibDir =
        providers
            .gradleProperty("libcurlLibDir")
            .orNull
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

    mingwX64 {
        binaries.sharedLib {
            baseName = "linkpointbase"
        }
    }
    listOf(linuxX64(), linuxArm64()).forEach { target ->
        val multiarchInclude =
            when (target.name) {
                "linuxX64" -> "/usr/include/x86_64-linux-gnu"
                "linuxArm64" -> "/usr/include/aarch64-linux-gnu"
                else -> null
            }
        target.compilations.getByName("main") {
            cinterops {
                val libcurl by creating {
                    defFile(project.file("src/linuxMain/nativeInterop/cinterop/libcurl.def"))
                    if (libcurlIncludeDir != null) {
                        includeDirs(libcurlIncludeDir)
                    }
                    if (multiarchInclude != null) {
                        compilerOpts("-idirafter", multiarchInclude)
                    }
                    compilerOpts("-idirafter", "/usr/include")
                }
            }
        }
        target.binaries.sharedLib {
            baseName = "linkpointbase"
        }
        if (libcurlLibDir != null) {
            target.binaries.all {
                linkerOpts("-L$libcurlLibDir")
            }
        } else if (target.name == "linuxX64" && file("/usr/lib/x86_64-linux-gnu").isDirectory) {
            target.binaries.all {
                linkerOpts("-L/usr/lib/x86_64-linux-gnu")
            }
        }
    }

    // Framework binaries for the Apple targets. Without a declared
    // framework binary, KMP generates no link*Framework* tasks at all —
    // the Appetize CI (2026-12-01, run #7) failed with "task
    // 'linkReleaseFrameworkIosSimulatorArm64' not found". baseName pins
    // the module name the Swift shells import: `import linkpoint_base`.
    // Static, so the unsigned simulator build needs no embed/sign step.
    val xcf = XCFramework("linkpoint_base")
    listOf(iosArm64(), iosSimulatorArm64()).forEach {
        it.binaries.framework {
            baseName = "linkpoint_base"
            isStatic = true
            xcf.add(this)
        }
    }
    listOf(macosArm64(), macosX64()).forEach {
        it.binaries.framework {
            baseName = "linkpoint_base"
            isStatic = true
        }
    }

    sourceSets {
        // Kotlin 2.4 KGP: the bare `commonMain` / `nativeMain` properties on
        // the container are NamedDomainObjectProvider<KotlinSourceSet>, and
        // dependsOn(...) wants a KotlinSourceSet — the first real Gradle run
        // (Linkpoint-Apple Appetize CI, macOS, 2026-12-01) failed script
        // compilation at the two dependsOn(commonMain/nativeMain) lines.
        // Binding them with `by getting` gives KotlinSourceSet-typed locals.
        val commonMain by getting
        // nativeMain is NOT auto-registered as a source set in Kotlin 2.4
        // until the default hierarchy is applied (run #5 of the Appetize CI
        // failed with "KotlinSourceSet with name 'nativeMain' not found"),
        // so create it explicitly, chained to commonMain. The hierarchy
        // template reuses an existing set of this name.
        val nativeMain by creating {
            dependsOn(commonMain)
        }
        // Java-API intermediate set (androidMain population, 2026-11-28):
        // the default hierarchy keeps androidMain and jvmMain as siblings
        // under commonMain, so the JVM actuals did not reach Android.
        // Three of the four expects are plain java.* implementations that
        // serve both targets unchanged (UrlConnectionHttp — HttpURLConnection
        // is Android's built-in client; JvmUdpSocket — java.net.DatagramSocket;
        // the classpath readBundledResource actual), so they live here and
        // both jvmMain and androidMain depend on this set. platformName is
        // the exception: the JVM actual's label would be wrong on Android,
        // so each target keeps its own (PlatformJvm / PlatformAndroid).
        // Gradle verification of this hierarchy is still owed (the sandbox
        // cannot run Gradle); standalone kotlinc compile checks against
        // the SDK's android.jar cover the sources themselves.
        val javaMain by creating {
            dependsOn(commonMain)
        }
        val jvmMain by getting {
            dependsOn(javaMain)
        }
        val androidMain by getting {
            dependsOn(javaMain)
            // RESOURCE-LOADER-DESIGN §7.3, answered by construction:
            // commonMain/resources is not an Android resource dir by
            // default, so without this line the bundled presets (the
            // windlight XMLs) would never reach the AAR and the Android
            // classpath read of readBundledResource would find nothing.
            // Wiring the directory in as an androidMain resources dir
            // makes AGP package the presets as java resources of the
            // library — into the AAR, and from there onto the consuming
            // app's classpath, where the classpath actual reads them.
            resources.srcDir("src/commonMain/resources")
        }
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
        // appleMain / linuxMain are hierarchy intermediates, not target
        // leaf sets — like nativeMain they are not auto-registered here
        // (Appetize CI run #6, 2026-12-01: "KotlinSourceSet with name
        // 'appleMain' not found"), so create them explicitly.
        val appleMain by creating {
            dependsOn(posixMain)
        }
        val linuxMain by creating {
            dependsOn(posixMain)
        }
        val mingwMain by creating {
            dependsOn(nativeMain)
        }
        // Without the default hierarchy template applying, the per-target
        // leaf sets would depend only on commonMain and never see the
        // nativeMain/posixMain/appleMain chain (and its actuals). Wire each
        // leaf into its family intermediate explicitly.
        val iosArm64Main by getting {
            dependsOn(appleMain)
        }
        val iosSimulatorArm64Main by getting {
            dependsOn(appleMain)
        }
        val macosArm64Main by getting {
            dependsOn(appleMain)
        }
        val macosX64Main by getting {
            dependsOn(appleMain)
        }
        val linuxX64Main by getting {
            dependsOn(linuxMain)
        }
        val linuxArm64Main by getting {
            dependsOn(linuxMain)
        }
        val mingwX64Main by getting {
            dependsOn(mingwMain)
        }
        commonMain.dependencies {
            implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
            // Seam #8 (docs/CONCURRENCY-SEAM-DESIGN.md): explicit atomic
            // classes + locks only; no atomicfu Gradle plugin.
            implementation("org.jetbrains.kotlinx:atomicfu:0.29.0")
            // Seam #7 (docs/DATETIME-SEAM-DESIGN.md): wall Clock and Instant
            // come from kotlin.time stdlib; kotlinx-datetime 0.8.0 provides
            // UTC LocalDateTime conversions (TimeZone.UTC / toLocalDateTime).
            implementation("org.jetbrains.kotlinx:kotlinx-datetime:0.8.0")
            implementation("org.jetbrains.kotlinx:kotlinx-serialization-core:1.8.1")
            // The migrated core uses kotlinx.serialization.json (was an
            // `api` dependency of the Android core module).
            api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")
        }
        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
            }
        }
        val macosTest by creating {
            dependsOn(commonTest)
        }
        val macosArm64Test by getting {
            dependsOn(macosTest)
        }
        val macosX64Test by getting {
            dependsOn(macosTest)
        }
        jvmTest.dependencies {
            // The migrated core test suite is JUnit 4, as it was in
            // Linkpoint-Android's core module.
            implementation("junit:junit:4.13.2")
        }
    }
}

android {
    namespace = "app.linkpoint.base"
    compileSdk = 34

    defaultConfig {
        minSdk = 21
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val verifyCommonTestImports by tasks.registering {
    group = "verification"
    description = "Fails if any file in src/commonTest imports org.junit.* or java.*."
    val commonTestDir = layout.projectDirectory.dir("src/commonTest")
    inputs.dir(commonTestDir)
    doLast {
        val forbiddenImport = Regex("""^\s*import\s+(org\.junit|java)\.""")
        val violations = mutableListOf<String>()
        commonTestDir.asFileTree.matching { include("**/*.kt") }.files.sorted().forEach { file ->
            file.readLines().forEachIndexed { index, line ->
                if (forbiddenImport.containsMatchIn(line)) {
                    val relPath = file.relativeTo(project.projectDir).path
                    violations += "$relPath:${index + 1}: ${line.trim()}"
                }
            }
        }
        if (violations.isNotEmpty()) {
            throw GradleException(
                "Forbidden JVM-only imports found in src/commonTest (use kotlin.test.* instead):\n" +
                    violations.joinToString("\n"),
            )
        }
    }
}

tasks.named("check") {
    dependsOn(verifyCommonTestImports)
}

tasks
    .matching {
        it.name.startsWith("compileTestKotlin") ||
            it.name == "compileDebugUnitTestKotlinAndroid" ||
            it.name == "compileReleaseUnitTestKotlinAndroid"
    }.configureEach {
        dependsOn(verifyCommonTestImports)
    }

// Stage commonMain/resources beside native test executables inside <target>Test
// doFirst (rather than a separate Copy task writing into linkDebugTest*'s output
// directory) so Gradle 8.14.3 with caching/parallelism passes implicit-dependency
// validation while native readBundledResource actuals resolve bundled presets.
val commonMainResourcesDir = layout.projectDirectory.dir("src/commonMain/resources")
listOf(
    "linuxX64" to "resources",
    "mingwX64" to "resources",
    "macosArm64" to "",
    "macosX64" to "",
).forEach { (targetName, subDir) ->
    val testTaskName = "${targetName}Test"
    val destDir =
        layout.buildDirectory.dir(
            if (subDir.isEmpty()) "bin/$targetName/debugTest" else "bin/$targetName/debugTest/$subDir",
        )
    tasks.matching { it.name == testTaskName }.configureEach {
        inputs
            .dir(commonMainResourcesDir)
            .withPropertyName("bundledTestResources")
            .withPathSensitivity(PathSensitivity.RELATIVE)
        doFirst {
            val srcDir = commonMainResourcesDir.asFile
            if (srcDir.isDirectory) {
                val targetDir = destDir.get().asFile
                targetDir.mkdirs()
                srcDir.copyRecursively(targetDir, overwrite = true)
            }
        }
    }
}

// The migrated core suite is JUnit 4 (it ran under useJUnit() in
// Linkpoint-Android's core module).
tasks.named<Test>("jvmTest") {
    useJUnit()
    maxHeapSize = "4g"
}

tasks.withType<AbstractTestTask>().configureEach {
    testLogging {
        events(TestLogEvent.FAILED)
        exceptionFormat = TestExceptionFormat.FULL
        showExceptions = true
        showCauses = true
        showStackTraces = true
        showStandardStreams = false
    }
}

spotless {
    ratchetFrom("4ff6978b2f7da90b791f98a0a2d1f98d33e697bd")
    kotlin {
        target("src/**/*.kt")
        ktlint("1.5.0")
    }
    kotlinGradle {
        target("*.gradle.kts")
        ktlint("1.5.0")
    }
}

detekt {
    buildUponDefaultConfig = true
    allRules = false
    config.setFrom(files("config/detekt/detekt.yml"))
    baseline = file("config/detekt/baseline.xml")
    ignoreFailures = false
    source.setFrom(
        files(
            "src/androidMain/kotlin",
            "src/appleMain/kotlin",
            "src/commonMain/kotlin",
            "src/commonTest/kotlin",
            "src/javaMain/kotlin",
            "src/jvmMain/kotlin",
            "src/jvmTest/kotlin",
            "src/linuxMain/kotlin",
            "src/linuxX64Test/kotlin",
            "src/macosTest/kotlin",
            "src/mingwMain/kotlin",
            "src/nativeMain/kotlin",
            "src/posixMain/kotlin",
        ),
    )
}
