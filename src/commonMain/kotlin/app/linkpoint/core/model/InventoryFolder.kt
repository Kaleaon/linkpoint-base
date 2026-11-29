package app.linkpoint.core.model

import app.linkpoint.base.Uuid

/**
 * One inventory folder: an entry of the login inventory skeleton, or of a
 * folder-contents fetch.
 *
 * This class lived in `Models.kt` (jvmMain) with `java.util.UUID` ids
 * until the Login move (WORK-QUEUE seam #3 step 4 / seam #4 step 3):
 * `LoginResult.inventorySkeleton` is built by `LoginClient.parseResult`,
 * which is common code now, so the folder type is common too and its ids
 * are the common [Uuid] — this also completes the `InventoryFolder`
 * slice of UUID-DECISION step 4 and `Login`'s own entry in step 5.
 * jvmMain consumers that key state by `java.util.UUID` (ViewerSession's
 * `InventoryState.folders`) convert at the boundary via `UuidBridge`,
 * the seam-#1 interim pattern; `Models.kt` itself stays in jvmMain
 * until its own UUID-migration chunk.
 */
data class InventoryFolder(val id: Uuid, val parentId: Uuid?, val name: String, val typeDefault: Int, val version: Int)
