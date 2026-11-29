package app.linkpoint.core.mute

import app.linkpoint.base.Uuid
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/**
 * The grid-synced mute list (design §14 U-15), fed by [ViewerSession]:
 * the list file a MuteListUpdate points at (downloaded over Xfer), the
 * grid's empty-list answer, and the local echo of our own add/remove
 * sends. The grid is the source of truth — a fresh MuteListRequest
 * replaces the whole list — but, exactly as in the official viewer and
 * LibreMetaverse, our own changes apply locally when sent: the protocol
 * has no confirmation message for them (OpenSim's MuteListModule stores
 * an update silently), so waiting for one would strand every change.
 *
 * [loaded] is the distinction the shells' empty state depends on: an
 * empty [entries] list means "you mute nobody" only once [loaded] is
 * true; before that it means "not asked yet".
 */
class MuteStore {
    private val _entries = MutableStateFlow<List<MuteEntry>>(emptyList())
    val entries: StateFlow<List<MuteEntry>> = _entries
    private val _loaded = MutableStateFlow(false)
    val loaded: StateFlow<Boolean> = _loaded

    /** The grid's full list arrived (or its empty-list answer): replace wholesale and mark loaded. */
    fun replaceAll(entries: List<MuteEntry>) {
        _entries.value = entries
        _loaded.value = true
    }

    /** The grid told us our current list is already current (UseCachedMuteList): keep it, mark loaded. */
    fun markLoaded() {
        _loaded.value = true
    }

    fun clear() {
        _entries.value = emptyList()
        _loaded.value = false
    }

    /** Record one of our own adds/updates (keyed by id + name, LibreMetaverse's dictionary key). */
    fun addOrUpdate(entry: MuteEntry) {
        _entries.update { cur ->
            val rest = cur.filterNot { it.id == entry.id && it.name == entry.name }
            rest + entry
        }
    }

    /** Record one of our own removals. */
    fun remove(id: Uuid, name: String) {
        _entries.update { cur -> cur.filterNot { it.id == id && it.name == name } }
    }

    /** The entry keyed by id + name, or null. */
    fun entry(id: Uuid, name: String): MuteEntry? =
        _entries.value.firstOrNull { it.id == id && it.name == name }

    /**
     * Is [channel] (a [MuteFlags] bit) suppressed for this sender?
     * Identity entries (resident, object, group, external) match by
     * [id]; by-name entries match by [name], case-insensitively. An
     * entry applies to a channel when its flags are 0 (the legacy full
     * mute — see [MuteEntry]) or when they carry the channel's bit.
     */
    fun isMuted(id: Uuid?, name: String?, channel: Int): Boolean =
        _entries.value.any { e -> matches(e, id, name) && (e.flags == 0 || e.flags and channel != 0) }

    /** Is this sender muted at all, on any channel? (Inventory offers key on the entry's existence.) */
    fun isMutedAny(id: Uuid?, name: String?): Boolean =
        _entries.value.any { e -> matches(e, id, name) }

    private fun matches(e: MuteEntry, id: Uuid?, name: String?): Boolean = when (e.type) {
        MuteType.BY_NAME -> name != null && e.name.equals(name, ignoreCase = true)
        else -> id != null && e.id == id
    }
}
