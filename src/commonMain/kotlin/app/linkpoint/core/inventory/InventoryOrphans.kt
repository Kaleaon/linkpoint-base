package app.linkpoint.core.inventory

import app.linkpoint.base.Uuid
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.model.InventoryItem

/**
 * Inventory orphan detection and filing (U-23) — the pure logic
 * behind [app.linkpoint.core.ViewerSession]'s orphan recovery.
 *
 * What counts as an orphan, and what happens to one, is the
 * official viewer's behaviour (Firestorm's is identical in every
 * particular checked; LibreMetaverse does no local recovery at
 * all — its store parks unknown-parent nodes under placeholder
 * "fake parents" and waits — so where the two disagree, the
 * viewer wins):
 *
 * - **A lost category** (`LLInventoryModel::loadSkeleton`): a
 *   folder whose parent is not a known category, or whose
 *   parent is null while the folder is not a root-type folder.
 *   Filing rule, by the folder's preferred type: no preferred
 *   type ([FT_NONE]) → the Lost and Found folder; root type
 *   ([FT_ROOT_INVENTORY]) → parent null (it is a root); any
 *   other (protected) type → the inventory root. The viewer
 *   then tells the grid with MoveInventoryFolder
 *   (`updateParentOnServer`), with its own FIXME noting the
 *   protected-type move does not work as intended server-side.
 * - **A lost item** (`LLInventoryModel::updateItem`,
 *   `AISUpdate::parseItem`'s lost set, and the descendents
 *   handler's null-folder group): an item whose parent is null
 *   or not a known category. Filing rule: the Lost and Found
 *   folder, and the grid is told with MoveInventoryItem
 *   (Stamp=false). (The one viewer path that files a
 *   null-parent item into its asset type's default folder is
 *   `updateItem`'s non-fetch add path; every *fetch* path —
 *   AIS lost items, the `/orphans` answer, the null-folder
 *   descendents group — files into Lost and Found, and items
 *   reach this core only through fetch paths.)
 *
 * Two guards are this core's extension, recorded as such: a
 * **self-parented** folder and a folder **inside a parent
 * cycle**. The viewer's model holds explicit parent-child
 * arrays, so a cycle is representable there and simply never
 * walked; this core's model is walked by parent id (see
 * [app.linkpoint.core.model.InventoryState.children]), where a
 * cycle or self-parent is exactly as unreachable as a missing
 * parent and would loop a naive walk. They are therefore
 * detected and filed by the same rules. A folder whose chain
 * merely *enters* a cycle (its parent is a cycle member) is
 * NOT an orphan: its parent exists, gets filed, and it follows
 * — the same reason a folder whose parent is itself an orphan
 * is not flagged (only the folder whose own parent is missing
 * is; the subtree follows it into its new home).
 */
object InventoryOrphans {

    /** LLFolderType values (llfoldertype.h) the filing rules use. */
    const val FT_NONE = -1
    const val FT_LANDMARK = 3
    const val FT_ROOT_INVENTORY = 8
    const val FT_LOST_AND_FOUND = 16

    /** Where a recovered folder goes. */
    sealed interface Filing {
        /** Move the folder under [parentId] (locally and on the grid). */
        data class MoveTo(val parentId: Uuid) : Filing

        /**
         * The folder is a root: its parent becomes null, locally
         * only. The viewer still emits its MoveInventoryFolder
         * with a null parent here (its FIXME flags the path);
         * no service can honour a move to a null parent, so this
         * core records the local filing and sends nothing.
         */
        data object NullParent : Filing
    }

    /**
     * The orphaned folders in [folders]: parent missing, parent
     * null on a non-root folder, self-parent, or membership in
     * a parent cycle. [rootId] (when known) always counts as a
     * known parent, and the root folder itself is never an
     * orphan. Detection is a snapshot rule over the folder set
     * as given — for the login skeleton that set is complete by
     * construction, which is what makes a missing parent mean
     * "orphan" rather than "not fetched yet".
     */
    fun findOrphanedFolders(folders: Map<Uuid, InventoryFolder>, rootId: Uuid?): List<InventoryFolder> {
        val known = folders.keys + listOfNotNull(rootId)
        return folders.values.filter { folder ->
            if (folder.id == rootId) return@filter false
            val parent = folder.parentId
            when {
                parent == null || parent == Uuid.ZERO ->
                    // Only root-type folders may sit on a null parent.
                    folder.typeDefault != FT_ROOT_INVENTORY
                parent == folder.id -> true
                parent !in known -> true
                else -> isInCycle(folder, folders)
            }
        }
    }

    /**
     * True when walking [folder]'s parent chain returns to
     * [folder] itself. A chain that reaches a null parent, the
     * root, an unknown id, or a *different* repeated id (it
     * entered someone else's cycle) is not a cycle membership.
     */
    private fun isInCycle(folder: InventoryFolder, folders: Map<Uuid, InventoryFolder>): Boolean {
        val seen = HashSet<Uuid>()
        var current = folder
        while (true) {
            val parent = current.parentId ?: return false
            if (parent == Uuid.ZERO) return false
            if (parent == folder.id) return true
            if (!seen.add(parent)) return false
            current = folders[parent] ?: return false
        }
    }

    /**
     * The viewer's filing rule for one orphaned [folder]:
     * [FT_NONE] → Lost and Found; [FT_ROOT_INVENTORY] → null
     * parent; any other type → the inventory root. Falls back
     * to whichever of Lost and Found / root is known when the
     * preferred target is not; null when neither is known, or
     * when the target would be the folder itself or its current
     * parent (nothing honest to file). [lostAndFoundId] and
     * [rootId] are ids, resolved by the caller from the folder
     * set (the type-16 folder; the login root).
     */
    fun filingFor(folder: InventoryFolder, lostAndFoundId: Uuid?, rootId: Uuid?): Filing? {
        val filing: Filing = when (folder.typeDefault) {
            FT_NONE -> Filing.MoveTo(lostAndFoundId ?: rootId ?: return null)
            FT_ROOT_INVENTORY -> Filing.NullParent
            else -> Filing.MoveTo(rootId ?: lostAndFoundId ?: return null)
        }
        if (filing is Filing.MoveTo && (filing.parentId == folder.id || filing.parentId == folder.parentId)) return null
        return filing
    }

    /**
     * The orphaned items among [items]: parent null (the zero
     * id) or not in [knownFolderIds]. Callers pass the folder
     * set the items were fetched against — the skeleton (always
     * complete) plus any categories the same reply carried,
     * plus the root id — so a missing parent means the item is
     * lost, not merely unfetched: on every fetch path an item's
     * parent is either the folder it was grouped under, a
     * category the same reply carried, null, or bogus.
     */
    fun findOrphanedItems(items: Collection<InventoryItem>, knownFolderIds: Set<Uuid>): List<InventoryItem> =
        items.filter { it.parentId == Uuid.ZERO || it.parentId !in knownFolderIds }
}
