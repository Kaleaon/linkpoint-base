package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import java.util.UUID

/**
 * Bridge between the common [Uuid] and `java.util.UUID` (WORK-QUEUE item 1,
 * UUID unification — complete: no main-source file holds `java.util.UUID`
 * any more; see docs/UUID-DECISION.md).
 *
 * This file survives the unification on purpose: it is the boundary for
 * code that legitimately still speaks `java.util.UUID` — jvmTest fixtures
 * and JVM platform shells (e.g. linkpoint-pc) whose call sites name the
 * JDK type. Call sites convert at the boundary with these two functions —
 * same 128 bits, same (mostSignificantBits, leastSignificantBits) order,
 * no behaviour change. Nothing in commonMain or jvmMain may import it.
 */
fun UUID.toBase(): Uuid = Uuid(mostSignificantBits, leastSignificantBits)

fun Uuid.toJava(): UUID = UUID(mostSignificantBits, leastSignificantBits)
