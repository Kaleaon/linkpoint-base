package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.inventory.InventoryOrphans
import app.linkpoint.core.model.InventoryFolder
import app.linkpoint.core.model.InventoryItem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * U-23 detection and filing rules over synthetic trees — the
 * official viewer's `loadSkeleton` / lost-item rules as recorded
 * on [InventoryOrphans], including this core's cycle and
 * self-parent guards.
 */
class InventoryOrphansTest {

    private val root = Uuid(1000L, 1L)
    private val lnf = Uuid(1000L, 2L)
    private val trash = Uuid(1000L, 3L)
    private val plain = Uuid(1000L, 4L)
    private val child = Uuid(1000L, 5L)
    private val missing = Uuid(1000L, 99L)

    private fun folder(id: Uuid, parent: Uuid?, type: Int = -1, name: String = "f$id") =
        InventoryFolder(id, parent, name, type, 1)

    /** A well-formed skeleton: root (type 8, null parent), L&F and Trash under it, one plain folder and its child. */
    private fun healthy(): Map<Uuid, InventoryFolder> = mapOf(
        root to folder(root, null, InventoryOrphans.FT_ROOT_INVENTORY, "My Inventory"),
        lnf to folder(lnf, root, InventoryOrphans.FT_LOST_AND_FOUND, "Lost and Found"),
        trash to folder(trash, root, 14, "Trash"),
        plain to folder(plain, root),
        child to folder(child, plain),
    )

    @Test fun aHealthyTreeHasNoOrphans() {
        assertTrue(InventoryOrphans.findOrphanedFolders(healthy(), root).isEmpty())
    }

    @Test fun aMissingParentIsAnOrphanButItsChildIsNot() {
        val folders = healthy() + (plain to folder(plain, missing))
        val orphans = InventoryOrphans.findOrphanedFolders(folders, root)
        // Only the folder whose own parent is missing: the child
        // follows its parent into the new home (the viewer's rule).
        assertEquals(listOf(plain), orphans.map { it.id })
    }

    @Test fun aDeepChainBreakFlagsOnlyTheBreakPoint() {
        val a = Uuid(1000L, 10L); val b = Uuid(1000L, 11L); val c = Uuid(1000L, 12L)
        val folders = healthy() + mapOf(
            a to folder(a, missing),
            b to folder(b, a),
            c to folder(c, b),
        )
        assertEquals(listOf(a), InventoryOrphans.findOrphanedFolders(folders, root).map { it.id })
    }

    @Test fun aNullParentIsAnOrphanUnlessRootType() {
        val stray = Uuid(1000L, 20L)
        val folders = healthy() + (stray to folder(stray, null))
        assertEquals(listOf(stray), InventoryOrphans.findOrphanedFolders(folders, root).map { it.id })
        // A second root-type folder on a null parent is a root, not an orphan.
        val root2 = Uuid(1000L, 21L)
        val folders2 = healthy() + (root2 to folder(root2, null, InventoryOrphans.FT_ROOT_INVENTORY))
        assertTrue(InventoryOrphans.findOrphanedFolders(folders2, root).isEmpty())
    }

    @Test fun theRootItselfIsNeverAnOrphan() {
        // Even if a corrupt skeleton parents the root somewhere unknown.
        val folders = healthy() + (root to folder(root, missing, InventoryOrphans.FT_ROOT_INVENTORY))
        assertTrue(InventoryOrphans.findOrphanedFolders(folders, root).isEmpty())
    }

    @Test fun aSelfParentIsAnOrphan() {
        val folders = healthy() + (plain to folder(plain, plain))
        assertEquals(listOf(plain), InventoryOrphans.findOrphanedFolders(folders, root).map { it.id })
    }

    @Test fun cycleMembersAreOrphansButAHangerOnIsNot() {
        val a = Uuid(1000L, 30L); val b = Uuid(1000L, 31L); val hanger = Uuid(1000L, 32L)
        val folders = healthy() + mapOf(
            a to folder(a, b),
            b to folder(b, a),
            hanger to folder(hanger, a),
        )
        assertEquals(setOf(a, b), InventoryOrphans.findOrphanedFolders(folders, root).map { it.id }.toSet())
    }

    @Test fun aParentThatIsTheRootCountsAsKnownEvenWithoutItsRecord() {
        val folders = mapOf(plain to folder(plain, root), child to folder(child, plain))
        assertTrue(InventoryOrphans.findOrphanedFolders(folders, root).isEmpty())
    }

    @Test fun filingFollowsTheViewerRuleByPreferredType() {
        val noType = folder(plain, missing, InventoryOrphans.FT_NONE)
        assertEquals(
            InventoryOrphans.Filing.MoveTo(lnf),
            InventoryOrphans.filingFor(noType, lnf, root),
        )
        val protected = folder(trash, missing, 14)
        assertEquals(
            InventoryOrphans.Filing.MoveTo(root),
            InventoryOrphans.filingFor(protected, lnf, root),
        )
        val rootType = folder(plain, missing, InventoryOrphans.FT_ROOT_INVENTORY)
        assertEquals(
            InventoryOrphans.Filing.NullParent,
            InventoryOrphans.filingFor(rootType, lnf, root),
        )
    }

    @Test fun filingFallsBackAndRefusesTheImpossible() {
        val noType = folder(plain, missing, InventoryOrphans.FT_NONE)
        // No Lost and Found in the model: a plain folder files to the root.
        assertEquals(InventoryOrphans.Filing.MoveTo(root), InventoryOrphans.filingFor(noType, null, root))
        // Neither target known: nowhere honest to file it.
        assertNull(InventoryOrphans.filingFor(noType, null, null))
        // Lost and Found itself, orphaned: a protected type, filed to the root.
        val lostLnF = folder(lnf, missing, InventoryOrphans.FT_LOST_AND_FOUND)
        assertEquals(InventoryOrphans.Filing.MoveTo(root), InventoryOrphans.filingFor(lostLnF, lnf, root))
    }

    private fun item(id: Uuid, parent: Uuid) = InventoryItem(id, parent, "i$id", 6, 6, "", null)

    @Test fun itemOrphansAreNullOrUnknownParents() {
        val items = listOf(
            item(Uuid(1000L, 40L), plain),
            item(Uuid(1000L, 41L), Uuid.ZERO),
            item(Uuid(1000L, 42L), missing),
            item(Uuid(1000L, 43L), root),
        )
        val orphans = InventoryOrphans.findOrphanedItems(items, setOf(root, plain))
        assertEquals(listOf(Uuid(1000L, 41L), Uuid(1000L, 42L)), orphans.map { it.id })
    }
}
