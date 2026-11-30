package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import app.linkpoint.core.concurrent.SynchronizedMap

/**
 * The region-object query (design §14 U-51, Firestorm's Area Search):
 * filters over the [SceneStore] snapshot joined to the properties
 * store. Every filter is ANDed; a filter that needs properties
 * (name, owner, description) matches nothing for an object whose
 * properties have not arrived yet — the session asks for them
 * before searching (see
 * [app.linkpoint.core.ViewerSession.searchArea]).
 *
 * Firestorm's own filter set is wider (locked/physical/temporary/
 * phantom flags, sale-price range, click action, permissions); the
 * core carries the fields Area Search is actually used for — name,
 * owner, description, distance — and the flags that change which
 * objects are even candidates. A shell that needs the wider set
 * filters [AreaHit.obj] itself (flags live on [SimObject]).
 */
data class AreaQuery(
    /** Case-insensitive substring of the object's name. */
    val name: String? = null,
    /** Exact owner id. */
    val ownerId: Uuid? = null,
    /** Case-insensitive substring of the owner's resolved name. */
    val ownerName: String? = null,
    /** Case-insensitive substring of the object's description. */
    val description: String? = null,
    /** Closest distance in metres; null = no near bound. */
    val minDistance: Float? = null,
    /** Farthest distance in metres; null = no far bound. */
    val maxDistance: Float? = null,
    /**
     * Include avatars in the results. Default false: Firestorm's
     * Area Search does not list avatars ("Avatars are spechiel
     * objects that don't have normal properties" —
     * fsareasearch.cpp, isSearchableObject), because the simulator
     * sends no ObjectPropertiesFamily for them; an avatar hit would
     * carry null properties and only its resolved name.
     */
    val includeAvatars: Boolean = false,
    /**
     * Include attachments (objects parented to an avatar). Only
     * reachable with [rootOnly] false — attachments are children.
     */
    val includeAttachments: Boolean = false,
    /**
     * Roots only (parentId == 0). Default true, as Firestorm's
     * "exclude child prims" default: a search lists whole objects,
     * and children are reachable through their root's parentId.
     */
    val rootOnly: Boolean = true,
)

/** One Area Search hit: the scene object, its properties if they arrived, and its distance from us. */
data class AreaHit(
    val obj: SimObject,
    /** Null when the properties never arrived (an avatar hit, or an object the sim did not answer for). */
    val properties: ObjectProperties?,
    /** Metres from [AreaQuery]'s self position, or null when the self position (or the object's world position) is unknown. */
    val distance: Float?,
    /** The owner's resolved name, or null when the name cache does not know them yet. */
    val ownerName: String?,
)

/**
 * Whether [obj] can appear in an [AreaQuery]'s results at all —
 * the structural pass (avatar/root/attachment) before any property
 * filter. The session verb uses it to pick the candidates worth
 * asking properties for; [searchArea] applies it too, so the two
 * never disagree about who is a candidate.
 */
fun isAreaCandidate(obj: SimObject, query: AreaQuery, isAttachment: (SimObject) -> Boolean = { false }): Boolean {
    if (obj.isAvatar && !query.includeAvatars) return false
    if (query.rootOnly && obj.parentId != 0L) return false
    if (!query.includeAttachments && isAttachment(obj)) return false
    return true
}

/**
 * The pure Area Search query: [objects] (a [SceneStore.snapshot])
 * joined to [properties], distances from [selfPosition].
 * [worldPositionOf] composes a child's world position (the session
 * passes `scene.worldTransform(it)?.first`; the default is the
 * object's own region-relative position, which is already the world
 * position for roots). [ownerNameOf] resolves an owner id to a name
 * (the session passes its name cache after warming it). [isAttachment]
 * reports whether an object is parented to an avatar (the session
 * passes `scene::isAttachment`). Results come back in snapshot
 * order; the shell sorts (by name, owner, distance) for display.
 * An object whose world position is unknown is dropped when any
 * distance bound is set, and kept with a null distance otherwise.
 */
fun searchArea(
    objects: List<SimObject>,
    properties: ObjectPropertiesStore,
    selfPosition: Vec3?,
    query: AreaQuery,
    worldPositionOf: (SimObject) -> Vec3? = { it.position },
    ownerNameOf: (Uuid) -> String? = { null },
    isAttachment: (SimObject) -> Boolean = { false },
): List<AreaHit> {
    val nameNeedle = query.name?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
    val ownerNeedle = query.ownerName?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
    val descNeedle = query.description?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
    val out = ArrayList<AreaHit>()
    for (obj in objects) {
        if (!isAreaCandidate(obj, query, isAttachment)) continue
        // An object with no full id yet (a terse update before its
        // full one) has no properties to filter on.
        val props = obj.fullId?.let { properties[it] }
        if (nameNeedle != null && (props?.name?.lowercase()?.contains(nameNeedle) != true)) continue
        if (query.ownerId != null && props?.ownerId != query.ownerId) continue
        if (ownerNeedle != null) {
            val ownerName = props?.ownerId?.let(ownerNameOf)
            if (ownerName?.lowercase()?.contains(ownerNeedle) != true) continue
        }
        if (descNeedle != null && (props?.description?.lowercase()?.contains(descNeedle) != true)) continue
        val world = worldPositionOf(obj)
        val distance = if (selfPosition != null && world != null) (world - selfPosition).length() else null
        if (query.minDistance != null && (distance == null || distance < query.minDistance)) continue
        if (query.maxDistance != null && (distance == null || distance > query.maxDistance)) continue
        out += AreaHit(obj, props, distance, props?.ownerId?.let(ownerNameOf))
    }
    return out
}

/**
 * The session-only temporary derender set (design §14 U-51, F289.1
 * option a, Firestorm-faithful): object instance UUIDs hidden until
 * relog. Firestorm keeps this in the object list
 * (`gObjectList.addDerenderedItem`); the core keeps it here and the
 * shell's Pass-1 draw list skips listed ids. A re-rezzed copy gets
 * a new object UUID and is NOT derendered by this set — that is
 * what the [AssetBlacklist] is for. Cleared on login (a fresh
 * session starts with nothing derendered); survives teleports and
 * region crossings within the session.
 */
class DerenderStore {
    private val ids = SynchronizedMap<Uuid, Unit>()

    /** Hide this object instance for the rest of the session. */
    fun derender(fullId: Uuid) {
        ids[fullId] = Unit
    }

    /** Show a derendered object again. */
    fun underender(fullId: Uuid) {
        ids.remove(fullId)
    }

    fun isDerendered(fullId: Uuid): Boolean = ids.containsKey(fullId)

    fun snapshot(): List<Uuid> = ids.keysSnapshot()

    fun clear() = ids.clear()
}

/**
 * The permanent Asset Blacklist (design §14 U-51, F289.1 option a,
 * Firestorm-faithful): asset UUIDs hidden everywhere they appear,
 * so a re-rezzed copy of a blacklisted asset stays hidden. The set
 * itself is the core's; the per-account file is the shell's (see
 * [serialize]/[deserialize] and the persistence note below).
 *
 * Persistence decision (this chunk): the shells own the file.
 * The core's expect/actual seams are read-only
 * (`readBundledResource`); a new file-write seam (#10) would add
 * platform actuals on JVM/Native/Apple for a file the shells
 * already know how to write per-account (they own `AccountKey`
 * and the settings directory), and Firestorm's own file is an
 * LLSD-XML document the core has no writer for. The core therefore
 * owns the set and its line format, and the shell owns the
 * per-account file (`asset_blacklist.xml`-style in name and
 * placement, Linkpoint line format inside): the shell loads it
 * after login with [deserialize] and saves [serialize] whenever
 * the set changes. If a shell later needs the core to own the
 * file, the seam is the documented next step — the format version
 * in the header is there for it.
 */
class AssetBlacklist {
    private val ids = SynchronizedMap<Uuid, Unit>()

    /** Blacklist this asset everywhere it appears. */
    fun add(assetId: Uuid) {
        ids[assetId] = Unit
    }

    /** Remove an asset from the blacklist. */
    fun remove(assetId: Uuid) {
        ids.remove(assetId)
    }

    fun isBlacklisted(assetId: Uuid): Boolean = ids.containsKey(assetId)

    fun snapshot(): List<Uuid> = ids.keysSnapshot()

    /** Replace the whole set (what a shell loads from its per-account file). */
    fun loadFrom(assetIds: Collection<Uuid>) {
        ids.clear()
        assetIds.forEach { ids[it] = Unit }
    }

    fun clear() = ids.clear()

    /**
     * The persisted form: a `# linkpoint-asset-blacklist v1`
     * header, then one asset UUID per line, sorted so the file is
     * stable across saves. Names, types and dates are NOT in the
     * file — Firestorm records them, but the core has no source
     * for an arbitrary asset's name or type; the shell keeps its
     * own labels when it adds an asset and reads them back from
     * its own side.
     */
    fun serialize(): String {
        val out = StringBuilder("# linkpoint-asset-blacklist v1\n")
        snapshot().sortedBy { it.toString() }.forEach { out.append(it.toString()).append('\n') }
        return out.toString()
    }

    companion object {
        /**
         * Read the [serialize] form back. Tolerant: blank lines,
         * `#` comments and malformed lines are skipped, and a
         * foreign header (a Firestorm file dropped in by mistake,
         * whose lines are not bare UUIDs) yields an empty set
         * rather than an error — the shell, not the core, owns
         * telling the user their file was not a Linkpoint list.
         */
        fun deserialize(text: String): AssetBlacklist {
            val list = AssetBlacklist()
            for (raw in text.lineSequence()) {
                val line = raw.trim()
                if (line.isEmpty() || line.startsWith("#")) continue
                try {
                    list.add(Uuid.fromString(line))
                } catch (_: IllegalArgumentException) {
                    continue
                }
            }
            return list
        }
    }
}

/**
 * The assets an object is made of — the candidates the shell offers
 * when the user blacklists from an Area Search hit (Firestorm
 * blacklists the asset the user selects from the object's assets,
 * and the core cannot choose for them). Order is the shell's
 * default pick order: the sculpt/mesh asset first (the thing the
 * object visibly is), then the texture assets, then the PBR
 * material assets. The null id and the viewer's blank white texture
 * never appear (blacklisting the blank texture would hide
 * everything). An object's sound asset is NOT a candidate:
 * blacklisting hides, it does not mute — object sounds are the
 * mute store's business.
 */
fun candidateAssets(obj: SimObject): List<Uuid> {
    val out = ArrayList<Uuid>()
    fun add(id: Uuid) {
        if (id != Uuid.ZERO && id !in out) out += id
    }
    obj.sculpt?.let { add(it.assetId) }
    obj.textures?.let { te ->
        if (te.default.hasTexture) add(te.default.textureId)
        for (faceIndex in te.explicitFaces) {
            val face = te.face(faceIndex)
            if (face.hasTexture) add(face.textureId)
        }
    }
    for (id in obj.materialIds.values) add(id)
    return out
}
