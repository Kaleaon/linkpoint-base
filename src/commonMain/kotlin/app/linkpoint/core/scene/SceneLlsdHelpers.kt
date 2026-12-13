package app.linkpoint.core.scene

/**
 * Strict LLSD value parsing helpers shared by scene persistence loaders
 * ([DirectorPersistence], [Poser]).
 *
 * Only actual [Number] values are accepted (no string coercion), list lengths
 * must match exactly, and parsed quaternions are returned unnormalized.
 */
internal fun llsdDouble(v: Any?): Double? = when (v) {
    is Number -> v.toDouble()
    else -> null
}

internal fun llsdVec3(list: List<*>): Vec3? {
    if (list.size != 3) return null
    val x = llsdDouble(list[0]) ?: return null
    val y = llsdDouble(list[1]) ?: return null
    val z = llsdDouble(list[2]) ?: return null
    return Vec3(x.toFloat(), y.toFloat(), z.toFloat())
}

internal fun llsdQuat(list: List<*>): Quat? {
    if (list.size != 4) return null
    val x = llsdDouble(list[0]) ?: return null
    val y = llsdDouble(list[1]) ?: return null
    val z = llsdDouble(list[2]) ?: return null
    val w = llsdDouble(list[3]) ?: return null
    return Quat(x.toFloat(), y.toFloat(), z.toFloat(), w.toFloat())
}
