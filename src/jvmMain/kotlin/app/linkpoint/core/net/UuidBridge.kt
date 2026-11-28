package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import java.util.UUID

/**
 * Interim bridge for WORK-QUEUE item 1 (UUID unification).
 *
 * The wire codec ([WireWriter]/[WireReader]) now reads and writes the
 * common type [Uuid]; the rest of the core still holds `java.util.UUID`
 * until its own migration chunk lands (see docs/UUID-DECISION.md).
 * Call sites convert at the boundary with these two functions — same
 * 128 bits, same (mostSignificantBits, leastSignificantBits) order, no
 * behaviour change.
 *
 * DELETE this file when the last `java.util.UUID` leaves the core
 * (chunk 6, `ViewerSession`); nothing may import it after that.
 */
fun UUID.toBase(): Uuid = Uuid(mostSignificantBits, leastSignificantBits)

fun Uuid.toJava(): UUID = UUID(mostSignificantBits, leastSignificantBits)
