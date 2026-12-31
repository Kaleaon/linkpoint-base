package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import app.linkpoint.core.concurrent.SynchronizedMap

/**
 * One object's extended properties (design §14 U-51): the shared
 * model carried by [app.linkpoint.core.net.Incoming.ObjectPropertiesFamily]
 * and stored in [ObjectPropertiesStore] as the answer to a
 * RequestObjectPropertiesFamily. This is what Area Search filters
 * on — name, owner, description — because [SimObject] carries none
 * of those. There is no creator field: the reply has no CreatorID,
 * so a creator column is out of scope for the core (the shell shows
 * it only if some other source provides it). Masks are the
 * permission-mask U32s widened to Long unsigned; [saleType] is the
 * template's SaleType U8 (0 = not for sale); [requestFlags] is the
 * value the request carried, echoed back by the simulator.
 */
data class ObjectProperties(
    val fullId: Uuid,
    val ownerId: Uuid,
    val groupId: Uuid,
    val baseMask: Long,
    val ownerMask: Long,
    val groupMask: Long,
    val everyoneMask: Long,
    val nextOwnerMask: Long,
    val ownershipCost: Int,
    val saleType: Int,
    val salePrice: Int,
    val category: Long,
    val lastOwnerId: Uuid,
    val name: String,
    val description: String,
    val requestFlags: Long = 0,
)

/**
 * The session's object-properties cache (design §14 U-51): one
 * [ObjectProperties] per object id, filled by
 * [app.linkpoint.core.ViewerSession.requestObjectProperties] and by
 * ObjectPropertiesFamily replies arriving on their own. Pure state:
 * it neither draws nor talks to the network. A missing entry means
 * "not asked yet, or asked and never answered" — the session's
 * requested-set (not this store) is what stops re-asking.
 */
class ObjectPropertiesStore {
    private val map = SynchronizedMap<Uuid, ObjectProperties>()

    fun put(props: ObjectProperties) {
        map[props.fullId] = props
    }

    operator fun get(fullId: Uuid): ObjectProperties? = map[fullId]

    fun contains(fullId: Uuid): Boolean = map.containsKey(fullId)

    val size: Int get() = map.size

    fun clear() = map.clear()
}
