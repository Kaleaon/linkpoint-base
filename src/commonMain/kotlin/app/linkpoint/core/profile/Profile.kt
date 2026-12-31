package app.linkpoint.core.profile

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.LlsdDate
import app.linkpoint.core.llsd.asLlsdList
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.model.AvatarProfile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The bits of AvatarPropertiesReply's Flags word (the official
 * viewer's `llavatarpropertiesprocessor.h` constants). The core
 * carries flags raw on [AvatarProfile]; these are the meanings a
 * shell renders from.
 */
object ProfileFlags {
    /** The profile is externally visible (web). */
    const val ALLOW_PUBLISH = 0x01L

    /** The profile is published as mature. */
    const val MATURE_PUBLISH = 0x02L

    /** The resident has provided payment info. */
    const val IDENTIFIED = 0x04L

    /** The resident has used payment info. */
    const val TRANSACTED = 0x08L

    /** The resident is online, when the grid reports it. */
    const val ONLINE = 0x10L

    /** The resident has been age-verified. */
    const val AGE_VERIFIED = 0x20L
}

/**
 * A resident's interests (AvatarInterestsReply): the WantTo / Skills
 * checkbox masks with their free-text companions, and the languages
 * text. The masks' bit meanings are the viewer's profile-panel
 * checkbox order; the core carries them raw, as it does flags.
 */
data class AvatarInterests(
    val wantToMask: Long,
    val wantToText: String,
    val skillsMask: Long,
    val skillsText: String,
    val languagesText: String,
)

/** One group an avatar lists in their profile (AvatarGroupsReply's GroupData, or the AgentProfile cap's groups). */
data class AvatarGroupMembership(
    val groupId: Uuid,
    val groupName: String,
    val groupTitle: String,
    val groupPowers: Long,
    val acceptNotices: Boolean,
    val groupInsigniaId: Uuid,
)

/** One pick in an avatar's profile (AvatarPicksReply, or the AgentProfile cap's picks): id + name; detail is separate. */
data class ProfilePick(
    val id: Uuid,
    val name: String,
)

/** A position in global (grid-wide) coordinates: the LLVector3d's three doubles. */
data class Vec3d(
    val x: Double,
    val y: Double,
    val z: Double,
)

/** One pick in full (PickInfoReply). [userName] is the parcel owner's name as the grid reports it. */
data class ProfilePickDetail(
    val pickId: Uuid,
    val creatorId: Uuid,
    val topPick: Boolean,
    val parcelId: Uuid,
    val name: String,
    val desc: String,
    val snapshotId: Uuid,
    val userName: String,
    val originalName: String,
    val simName: String,
    val posGlobal: Vec3d,
    val sortOrder: Int,
    val enabled: Boolean,
)

/** One classified in an avatar's profile (AvatarClassifiedReply): id + name; detail is separate. */
data class ClassifiedSummary(
    val id: Uuid,
    val name: String,
)

/** One classified in full (ClassifiedInfoReply). Dates are seconds since the epoch, as the wire carries them. */
data class ClassifiedDetail(
    val classifiedId: Uuid,
    val creatorId: Uuid,
    val creationDate: Long,
    val expirationDate: Long,
    val category: Long,
    val name: String,
    val desc: String,
    val parcelId: Uuid,
    val parentEstate: Long,
    val snapshotId: Uuid,
    val simName: String,
    val posGlobal: Vec3d,
    val parcelName: String,
    val classifiedFlags: Int,
    val priceForListing: Int,
)

/**
 * Everything the core knows about one resident's profile, assembled
 * section by section. A null section has not been fetched yet (or
 * the grid never sent it); an empty list or blank string is a
 * fetched answer. Sections arrive independently — on the UDP path
 * properties, interests and groups answer one request in one burst,
 * while picks, classifieds and notes are separate round trips; on
 * the AgentProfile capability path one GET fills properties,
 * groups, picks and notes together (that service carries no
 * interests or classifieds).
 */
data class AgentProfile(
    val id: Uuid,
    val properties: AvatarProfile? = null,
    val interests: AvatarInterests? = null,
    val groups: List<AvatarGroupMembership>? = null,
    val picks: List<ProfilePick>? = null,
    val classifieds: List<ClassifiedSummary>? = null,
    val notes: String? = null,
)

/**
 * The session's profile cache (U-26): one [AgentProfile] per
 * resident, filled by the session's profile verbs and by profile
 * replies arriving on their own. Entries live for the session —
 * neither reference expires a cached profile on a timer; a shell
 * re-asks through the session verbs when it wants fresh data, and
 * the verbs always go to the grid rather than serving the cache
 * (except where a capability answer already carried the section —
 * see the verbs' contracts).
 */
class ProfileStore {
    private val _profiles = MutableStateFlow<Map<Uuid, AgentProfile>>(emptyMap())
    val profiles: StateFlow<Map<Uuid, AgentProfile>> = _profiles

    fun profileOf(id: Uuid): AgentProfile? = _profiles.value[id]

    private fun update(
        id: Uuid,
        change: (AgentProfile) -> AgentProfile,
    ) {
        _profiles.value =
            _profiles.value.toMutableMap().apply {
                this[id] = change(this[id] ?: AgentProfile(id))
            }
    }

    /** Replace the whole record (the capability path answers every section it carries at once). */
    fun put(profile: AgentProfile) {
        _profiles.value = _profiles.value + (profile.id to profile)
    }

    fun putProperties(properties: AvatarProfile) = update(properties.id) { it.copy(properties = properties) }

    fun putInterests(
        id: Uuid,
        interests: AvatarInterests,
    ) = update(id) { it.copy(interests = interests) }

    fun putGroups(
        id: Uuid,
        groups: List<AvatarGroupMembership>,
    ) = update(id) { it.copy(groups = groups) }

    fun putPicks(
        id: Uuid,
        picks: List<ProfilePick>,
    ) = update(id) { it.copy(picks = picks) }

    fun putClassifieds(
        id: Uuid,
        classifieds: List<ClassifiedSummary>,
    ) = update(id) { it.copy(classifieds = classifieds) }

    fun putNotes(
        id: Uuid,
        notes: String,
    ) = update(id) { it.copy(notes = notes) }

    fun clear() {
        _profiles.value = emptyMap()
    }
}

/**
 * The AgentProfile capability's answer (U-26): an LLSD map keyed as
 * the official viewer's `requestAvatarPropertiesCoro` reads it —
 * `id`, `sl_image_id`, `fl_image_id`, `partner_id`, `sl_about_text`,
 * `fl_about_text`, `member_since`, `customer_type`, `notes`, the
 * `online` / `allow_publish` / `identified` / `transacted` booleans
 * (mapped onto the UDP flags word exactly as the viewer maps them),
 * `charter_member` (integer) or `caption` (string), `groups` (maps
 * with `id` / `name` / `image_id`) and `picks` (maps with `id` /
 * `name`). An answer whose `id` does not match the asked-for avatar
 * is rejected, as the viewer rejects it.
 */
object ProfileProtocol {
    fun parseAgentProfile(
        root: Any?,
        expectedId: Uuid,
    ): AgentProfile? {
        val m = root.asLlsdMap()
        val id = m?.get("id").asUuid()
        if (m == null || id == null || id != expectedId) return null
        val groups = parseProfileGroups(m)
        val properties =
            AvatarProfile(
                id = id,
                about = m["sl_about_text"] as? String ?: "",
                bornOn = parseBornOn(m["member_since"]),
                partnerId = m["partner_id"].asUuid()?.takeIf { it != Uuid.ZERO },
                // The viewer's cap path synthesises the profile URL from
                // the id rather than reading one; the core leaves it
                // blank and lets the shell do the same.
                profileUrl = "",
                flags = parseProfileFlags(m),
                imageId = m["sl_image_id"].asUuid() ?: Uuid.ZERO,
                flImageId = m["fl_image_id"].asUuid() ?: Uuid.ZERO,
                flAbout = m["fl_about_text"] as? String ?: "",
                captionIndex = (m["charter_member"] as? Number)?.toInt(),
                captionText = m["caption"] as? String,
                groups = groups.map { it.groupName.trim().ifEmpty { it.groupId.toString() } },
            )
        return AgentProfile(
            id = id,
            properties = properties,
            groups = groups,
            picks = parseProfilePicks(m),
            notes = m["notes"] as? String ?: "",
        )
    }

    private fun parseProfileFlags(m: Map<String, Any?>): Long {
        var flags = 0L
        if (m["online"] as? Boolean == true) flags = flags or ProfileFlags.ONLINE
        if (m["allow_publish"] as? Boolean == true) flags = flags or ProfileFlags.ALLOW_PUBLISH
        if (m["identified"] as? Boolean == true) flags = flags or ProfileFlags.IDENTIFIED
        if (m["transacted"] as? Boolean == true) flags = flags or ProfileFlags.TRANSACTED
        return flags
    }

    private fun parseBornOn(raw: Any?): String =
        when (raw) {
            is LlsdDate -> raw.iso.substringBefore('T')
            is String -> raw.substringBefore('T')
            else -> ""
        }

    private fun parseProfileGroups(m: Map<String, Any?>): List<AvatarGroupMembership> =
        m["groups"].asLlsdList().orEmpty().mapNotNull { e ->
            val g = e.asLlsdMap() ?: return@mapNotNull null
            val gid = g["id"].asUuid() ?: return@mapNotNull null
            val name = g["name"] as? String ?: ""
            // The viewer's cap reading: powers and notice acceptance
            // are not in the answer ("Not in use"), the title rides
            // as the group name.
            AvatarGroupMembership(gid, name, name, 0L, false, g["image_id"].asUuid() ?: Uuid.ZERO)
        }

    private fun parseProfilePicks(m: Map<String, Any?>): List<ProfilePick> =
        m["picks"].asLlsdList().orEmpty().mapNotNull { e ->
            val p = e.asLlsdMap() ?: return@mapNotNull null
            val pid = p["id"].asUuid() ?: return@mapNotNull null
            ProfilePick(pid, p["name"] as? String ?: "")
        }

    private fun Any?.asUuid(): Uuid? =
        when (this) {
            is Uuid -> this
            is String -> runCatching { Uuid.fromString(this) }.getOrNull()
            else -> null
        }
}
