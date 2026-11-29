package app.linkpoint.core.names

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.asLlsdList
import app.linkpoint.core.llsd.asLlsdMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * One agent's names as the grid reports them (design §14 U-17).
 *
 * [firstName]/[lastName] are the legacy name — the identity friend
 * requests, profiles and directory hits key on. [displayName] and
 * [username] only ever arrive through the GetDisplayNames capability;
 * the UDP name reply carries the legacy pair alone. A display name the
 * grid flags as the default (it just repeats the legacy name) is
 * stored as null: it adds nothing over [fullName].
 */
data class AgentName(
    val id: Uuid,
    val firstName: String,
    val lastName: String,
    val displayName: String? = null,
    val username: String? = null,
) {
    /** The legacy full name, "First Last" — or the username when the grid sent no legacy parts. */
    val fullName: String get() = "$firstName $lastName".trim().ifEmpty { username ?: "" }

    companion object {
        /**
         * Split a "First Last" string the way the grid composes one:
         * the last space separates the parts; a single-token name is a
         * first name with an empty last name (the "Resident" shape).
         */
        fun fromFullName(id: Uuid, fullName: String): AgentName {
            val t = fullName.trim()
            val sp = t.lastIndexOf(' ')
            return if (sp > 0) AgentName(id, t.substring(0, sp), t.substring(sp + 1)) else AgentName(id, t, "")
        }
    }
}

/**
 * One hit of a people directory search (DirPeopleReply's QueryReplies
 * block, field for field). [online] is carried because the wire has
 * it, but do not build presence on it: OpenSim always sends false and
 * LibreMetaverse documents the field as obsolete. [group] is the
 * hit's active group title line, [reputation] a legacy dataserver
 * score modern grids leave at 0.
 */
data class PeopleHit(
    val id: Uuid,
    val firstName: String,
    val lastName: String,
    val group: String,
    val online: Boolean,
    val reputation: Int,
) {
    val fullName: String get() = "$firstName $lastName".trim()
}

/**
 * DirFindQuery's QueryFlags bits for the searches this chunk sends
 * (LibreMetaverse's DirFindFlags). The remaining bits (events, groups,
 * land…) belong to the directory-search entry (U-25), not to name
 * resolution.
 */
object DirFindFlags {
    /** Query the people database. */
    const val PEOPLE = 1
    /** Restrict a people query to online agents. */
    const val ONLINE = 2
}

/**
 * The session's agent-name cache (design §14 U-17), fed by every name
 * source the core has: UUIDNameReply, the GetDisplayNames capability,
 * people-search hits, login and IM sender names. It replaces the
 * session's old private id→string map so shells can resolve names
 * through one surface.
 *
 * Resolution order for id→name lives in [ViewerSession]: this cache
 * first, then the GetDisplayNames capability when the region offers
 * it (the official viewer's name cache and LibreMetaverse both prefer
 * the cap — it is bulk and carries display names), then the UDP
 * UUIDNameRequest/UUIDNameReply pair as the universal fallback. For
 * name→id there is no cap at all: the directory people search
 * (DirFindQuery/DirPeopleReply) is the only mechanism the protocol
 * has, which is why friend-by-name resolves through it.
 *
 * Merge rule: a later answer replaces the legacy name parts, but an
 * answer without display data (a UDP reply) never erases a display
 * name or username an earlier cap answer supplied.
 */
class NameStore {
    private val _names = MutableStateFlow<Map<Uuid, AgentName>>(emptyMap())
    val names: StateFlow<Map<Uuid, AgentName>> = _names

    fun agentName(id: Uuid): AgentName? = _names.value[id]

    /** The cached legacy full name for [id], or null when the grid has not told us yet. */
    fun nameOf(id: Uuid): String? = _names.value[id]?.fullName

    fun put(name: AgentName) {
        _names.update { cur ->
            val old = cur[name.id]
            val merged = if (old == null) name else name.copy(
                displayName = name.displayName ?: old.displayName,
                username = name.username ?: old.username,
            )
            cur + (name.id to merged)
        }
    }

    fun putAll(names: Collection<AgentName>) = names.forEach(::put)

    /**
     * The cached agent whose name is exactly [name] (case-insensitive):
     * matched against the legacy full name, the username, and the
     * username with its dot read as a space ("first.last" for
     * "First Last"). Exact matches only — a partial name is a search
     * result, not an identity.
     */
    fun findByName(name: String): AgentName? {
        val q = name.trim()
        if (q.isEmpty()) return null
        return _names.value.values.firstOrNull { a ->
            a.fullName.equals(q, ignoreCase = true) ||
                a.username?.equals(q, ignoreCase = true) == true ||
                a.username?.replace('.', ' ')?.equals(q, ignoreCase = true) == true
        }
    }

    fun clear() {
        _names.value = emptyMap()
    }
}

/** The GetDisplayNames capability's answer: the names it knew, and the ids it called bad. */
data class DisplayNamesResult(val names: List<AgentName>, val badIds: List<Uuid>)

/**
 * Pure LLSD transforms for the GetDisplayNames capability — the bulk
 * id→name service (a GET with repeated `ids` query parameters, at
 * most 90 per request per LibreMetaverse; the answer is an LLSD map
 * `{ agents: [...], bad_ids: [...] }`). Field names are
 * LibreMetaverse's AgentDisplayName OSD keys, cross-checked against
 * OpenSim's BunchOfCaps handler, which emits exactly those keys (plus
 * `display_name_expires`, which no client reads). Unknown agents are
 * simply absent from `agents` — OpenSim omits them without listing
 * them in `bad_ids`.
 */
object DisplayNamesProtocol {
    /** The request URL for one batch: the cap URL with one `ids` parameter per id. */
    fun url(capUrl: String, ids: List<Uuid>): String =
        capUrl + "?ids=" + ids.joinToString("&ids=") { it.toString() }

    /** Parse a response body (already LLSD-parsed); null when the body is not a map at all. */
    fun parseResponse(root: Any?): DisplayNamesResult? {
        val m = root.asLlsdMap() ?: return null
        val names = m["agents"].asLlsdList().orEmpty().mapNotNull { e ->
            val a = e.asLlsdMap() ?: return@mapNotNull null
            val id = a["id"] as? Uuid
                ?: (a["id"] as? String)?.let { runCatching { Uuid.fromString(it) }.getOrNull() }
                ?: return@mapNotNull null
            val isDefault = a["is_display_name_default"] as? Boolean ?: false
            AgentName(
                id = id,
                firstName = a["legacy_first_name"]?.toString() ?: "",
                lastName = a["legacy_last_name"]?.toString() ?: "",
                displayName = (a["display_name"]?.toString())?.takeIf { it.isNotBlank() && !isDefault },
                username = (a["username"]?.toString())?.takeIf { it.isNotBlank() },
            )
        }
        val badIds = m["bad_ids"].asLlsdList().orEmpty().mapNotNull { e ->
            e as? Uuid ?: (e as? String)?.let { runCatching { Uuid.fromString(it) }.getOrNull() }
        }
        return DisplayNamesResult(names, badIds)
    }
}
