package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.net.Http
import app.linkpoint.core.net.HttpException

/** The simulator applies at most 255 material updates per ModifyMaterialParams POST (the viewer's MAX_TASK_UPDATES). */
const val MAX_MATERIAL_UPDATES = 255

/** One queued material update: set a face's override to glTF JSON, or apply a whole material asset to it. */
sealed class MaterialUpdate {
    abstract val objectId: Uuid
    abstract val side: Int

    /** Set face [side]'s material override to [gltfJson] (a glTF JSON string, one material at index 0). */
    data class Modify(override val objectId: Uuid, override val side: Int, val gltfJson: String) : MaterialUpdate()
    /** Apply the material asset [assetId] to face [side] — a null-UUID id (Llsd.NIL_UUID) is the viewer's blank form (clear the face). */
    data class Apply(override val objectId: Uuid, override val side: Int, val assetId: Uuid) : MaterialUpdate()
}

/**
 * The outbound ModifyMaterialParams write path (design §6, step 7;
 * pinned official viewer cf58687, llgltfmateriallist.h:88-97 +
 * llgltfmateriallist.cpp:62-125, :325-391, :435-466, :719-757):
 * updates queue up and flush as ONE LLSD array per POST to the
 * ModifyMaterialParams capability, each element exactly
 * `{object_id, side, gltf_json}` or `{object_id, side, asset_id}` —
 * never both payload keys in one element.
 *
 * The viewer's rules, kept verbatim: the validator (`is_valid_update`)
 * rejects a null object id, a missing payload, or both payload forms;
 * `gltf_json` is counted by presence, so an empty string IS a valid
 * payload — it is the clear-overrides form (`queueModify(obj, side,
 * mat=null)` pushes `has_override=false` and the flush writes
 * `gltf_json = ""`); `side == -1` means all faces (the header's "TE
 * index of face to set, or -1 for all faces") and only sides below −1
 * are rejected. Flush clears the queue on send regardless of outcome
 * — no retry, no re-queue — and a flush is triggered at 255 pending
 * updates. There is no per-frame idle hook in the core: the caller
 * flushes explicitly.
 *
 * One deliberate tightening, documented: the viewer's validator checks
 * `isUUID()` only and never rejects a null object id; this writer
 * rejects the null id anyway — a null-UUID update can only come from a
 * caller bug, and the grid would drop it.
 */
class MaterialWriter(
    private val http: Http,
    private val capability: () -> String?,
    private val onFlushNeeded: () -> Unit = {},
) {
    private val pending = ArrayList<MaterialUpdate>()

    val pendingCount: Int get() = pending.size
    val flushNeeded: Boolean get() = pending.size >= MAX_MATERIAL_UPDATES

    /**
     * Queue a face-override set. Returns false (and queues nothing) when
     * the update is invalid: a null object id or a side below −1. An
     * empty [gltfJson] is the viewer's clear-overrides form (it clears
     * the face's override); [side] −1 addresses all faces.
     */
    fun queueModify(objectId: Uuid, side: Int, gltfJson: String): Boolean {
        if (objectId == Llsd.NIL_UUID || side < -1) return false
        pending += MaterialUpdate.Modify(objectId, side, gltfJson)
        if (flushNeeded) onFlushNeeded()
        return true
    }

    /**
     * Queue a whole-material apply. Returns false (and queues nothing)
     * for a null object id or a side below −1; a null-UUID asset id
     * (Llsd.NIL_UUID) is the viewer's blank form and IS accepted, as is
     * side −1 (all faces).
     */
    fun queueApply(objectId: Uuid, side: Int, assetId: Uuid): Boolean {
        if (objectId == Llsd.NIL_UUID || side < -1) return false
        pending += MaterialUpdate.Apply(objectId, side, assetId)
        if (flushNeeded) onFlushNeeded()
        return true
    }

    fun clear() = pending.clear()

    /** Build the request body: one LLSD array, one element per update. */
    fun buildRequest(updates: List<MaterialUpdate>): String {
        val elements = updates.map { update ->
            when (update) {
                is MaterialUpdate.Modify -> mapOf<String, Any?>(
                    "object_id" to update.objectId, "side" to update.side, "gltf_json" to update.gltfJson,
                )
                is MaterialUpdate.Apply -> mapOf<String, Any?>(
                    "object_id" to update.objectId, "side" to update.side, "asset_id" to update.assetId,
                )
            }
        }
        return Llsd.toXml(elements)
    }

    /**
     * POST the queued updates to the ModifyMaterialParams capability and
     * clear the queue either way. Returns true only when the region
     * answers success; false when the cap is missing, the transport
     * fails, the region refuses, or the reply is not parseable LLSD
     * (F267.3: a non-XML 200 body used to escape as an exception). A
     * flush with nothing pending is a no-op success. The region's
     * success flag is read as a boolean OR an integer 1 — OpenSim
     * answers `<integer>1</integer>`, not a boolean, and the first live
     * flush read that as a refusal (the grid had applied the override).
     */
    suspend fun flush(): Boolean {
        val updates = pending.toList()
        pending.clear()
        val cap = capability() ?: return false
        if (updates.isEmpty()) return true
        return try {
            val body = buildRequest(updates).encodeToByteArray()
            val response = http.post(cap, body, "application/llsd+xml", emptyMap(), 60_000)
            if (!response.ok) return false
            val map = Llsd.parseXml(response.body).asLlsdMap()
            when (val success = map?.get("success")) {
                is Boolean -> success
                is Number -> success.toInt() == 1
                else -> false
            }
        } catch (_: HttpException) {
            false
        } catch (_: IllegalArgumentException) {
            false
        }
    }
}
