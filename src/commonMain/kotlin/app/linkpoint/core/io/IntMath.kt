package app.linkpoint.core.io

/**
 * Floor division and modulus — the common replacements for
 * `java.lang.Math.floorDiv` / `floorMod` (seam #9,
 * docs/STREAMS-SEAM-DESIGN.md §2 9g). Kotlin's `/` and `%` truncate
 * toward zero; these round toward negative infinity, exactly like the
 * JDK methods, for every sign combination (design §6 V6 pins the
 * table). A zero divisor throws [ArithmeticException] from the
 * truncating operation, as on the JVM.
 */
fun floorDiv(a: Int, b: Int): Int {
    val q = a / b
    return if (a % b != 0 && (a xor b) < 0) q - 1 else q
}

/** The modulus matching [floorDiv]: the result takes the divisor's sign (or is zero). */
fun floorMod(a: Int, b: Int): Int {
    val r = a % b
    return if (r != 0 && (r xor b) < 0) r + b else r
}
