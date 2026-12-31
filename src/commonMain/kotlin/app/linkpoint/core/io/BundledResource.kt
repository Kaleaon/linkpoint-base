package app.linkpoint.core.io

/**
 * Reads a file bundled with the base, or null when it is absent.
 *
 * [path] is slash-separated and relative, e.g. `"windlight/A-12AM.xml"`.
 * The bytes are returned exactly as bundled; callers decode. Absence is
 * the caller's decision — this seam (docs/RESOURCE-LOADER-DESIGN.md)
 * never throws for a missing resource, so a caller like `Windlight`
 * keeps its own error, byte-identical on every target.
 *
 * The bundled data lives in `src/commonMain/resources/`; how a target
 * resolves it is each actual's business (JVM: the classpath; Apple:
 * the app bundle; Linux/Windows: `resources/` beside the binary, then
 * the working directory). No caching, no registry, no path
 * normalisation: the path is taken as given, and malformed or
 * traversal paths return `null`.
 */
public expect fun readBundledResource(path: String): ByteArray?

/**
 * Validates that [path] is a strict slash-separated relative resource path
 * without traversal segments, leading/trailing/empty slashes, backslashes,
 * drive/stream colons, or NUL bytes.
 */
internal fun isSafeBundledResourcePath(path: String): Boolean {
    val hasInvalidEdge = path.isEmpty() || path.startsWith('/') || path.endsWith('/')
    val hasForbiddenChar = path.any { it == '\\' || it == '\u0000' || it == ':' }
    if (hasInvalidEdge || hasForbiddenChar) return false
    return path.split('/').none { segment ->
        segment.isEmpty() || segment == "." || segment == ".."
    }
}
