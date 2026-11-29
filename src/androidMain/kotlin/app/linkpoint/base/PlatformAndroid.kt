package app.linkpoint.base

/**
 * Android actual for [platformName]. The JVM actual's label
 * ("jvm (os.name)") would be wrong here — on Android `os.name` reads
 * "Linux" — so the Android target names itself. The other three
 * expects (`createHttp`, `createUdpSocket`, `readBundledResource`)
 * are served by the javaMain actuals, which androidMain depends on
 * (see build.gradle.kts); their implementations are plain java.*
 * and unchanged.
 */
public actual fun platformName(): String = "android"
