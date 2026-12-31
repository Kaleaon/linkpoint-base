package app.linkpoint.core.scene
import app.linkpoint.base.Uuid
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Outgoing
import app.linkpoint.core.net.WearableEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.concurrent.Volatile

/**
 * Our own avatar's appearance, outbound (AV-6): the wearable state, the
 * local appearance the next send carries, and the sends themselves — the
 * core's equivalent of the viewer's `LLVOAvatarSelf` appearance send plus
 * the `LLAppearanceMgr::updateAppearanceFromCOF` handshake, minus
 * inventory: the core has no inventory layer yet, so the outfit arrives
 * from the app as item ids with its COF version, exactly as the AV-4
 * bake flow already takes its COF version from the caller.
 *
 * Wearable state has two doors, matching the wire:
 *  - inbound, the dataserver's `AgentWearablesUpdate` states what we
 *    wear, serial-guarded (a serial that does not increase is an
 *    out-of-order copy and is dropped — the template's stated purpose
 *    for the field);
 *  - outbound, a local outfit change replaces the set and reports it
 *    with `AgentIsNowWearing`, the viewer-to-sim message. (The kit's
 *    shorthand named `AgentWearablesUpdate` as the sender; the message
 *    template marks that one "NEVER from viewer to sim", and OpenSim's
 *    client stack agrees — it receives `AgentIsNowWearing` and sends
 *    `AgentWearablesUpdate` — so the directions here follow the
 *    template, per the standing rule that the official sources decide.)
 *
 * The appearance send composes from the local state the app maintains:
 * visual-param weights (unset params send their LAD defaults), the
 * local texture set, the hover height, and the worn attachments. Two
 * params are injected at send time, as the viewer injects them: the
 * AppearanceMessage_Version param (wire index 251) carries
 * [APPEARANCE_VERSION], and the Hover param (wire index 252) carries
 * [hoverHeight], which also travels as the AppearanceHover block's Z
 * (X and Y are zero — the byte-exact sender in OpenSim writes them so).
 *
 * The appearance-service URL is NOT handled here: it belongs to the
 * bake/download side and stays where AV-4 put it
 * ([BakeController.appearanceServiceUrl], supplied by the login layer —
 * the viewer's `setAppearanceServiceURL` call site was never located
 * in the captures, so the split the kit recorded stands).
 */
class OwnAppearance(
    private val send: (Outgoing) -> Unit,
    private val agentId: () -> Uuid?,
    private val sessionId: () -> Uuid?,
    private val requestBake: (Int) -> Unit,
    private val requestForcedBake: (Int) -> Unit = requestBake,
) {
    // ------------------------------------------------------------------
    // Local appearance state (set by the app / wearable layer)
    // ------------------------------------------------------------------

    /** Visual-param weights by param id; unset params send their LAD defaults. */
    @Volatile
    var visualParamWeights: Map<Int, Float> = emptyMap()

    /** The local texture set (wearable textures + latest bakes) the next send is composed from. */
    @Volatile
    var textures: AppearanceTextures = AppearanceTextures.EMPTY

    /** Worn attachments as (object id, attachment point), carried in the appearance send. */
    @Volatile
    var attachments: List<Pair<Uuid, Int>> = emptyList()

    /** Hover height offset in metres: the Hover visual param and the AppearanceHover block's Z. */
    @Volatile
    var hoverHeight: Float = 0f

    /** The Sender block's trial-account flag, supplied by the login layer. */
    @Volatile
    var isTrial: Boolean = false

    /** The Current Outfit Folder version our AppearanceData carries; -1 until an outfit is known. */
    @Volatile
    var cofVersion: Int = -1
        private set

    // ------------------------------------------------------------------
    // Wearable state
    // ------------------------------------------------------------------

    private val _wearables = MutableStateFlow<List<WearableEntry>>(emptyList())

    /** What we are wearing: the newest accepted update, or the last local outfit change. */
    val wearables: StateFlow<List<WearableEntry>> = _wearables

    @Volatile
    private var lastSerial: Long? = null

    /** The newest AgentWearablesUpdate serial accepted; older or equal copies are out-of-order. */
    val wearablesSerial: Long? get() = lastSerial

    /**
     * Apply one AgentWearablesUpdate. Returns false — state untouched —
     * for another agent's update or a serial that does not increase.
     */
    fun applyWearablesUpdate(message: Incoming.AgentWearablesUpdate): Boolean {
        val self = agentId()
        if (self != null && message.agentId != self) return false
        val last = lastSerial
        if (last != null && message.serialNum <= last) return false
        lastSerial = message.serialNum
        _wearables.value = message.wearables
        return true
    }

    /** Replace the worn set locally and tell the simulator (AgentIsNowWearing carries the full set). */
    fun setWearables(items: List<WearableEntry>) {
        _wearables.value = items
        sendAgentIsNowWearing()
    }

    /** Send the current worn set as AgentIsNowWearing; false while the session has no ids. */
    fun sendAgentIsNowWearing(): Boolean {
        val agent = agentId() ?: return false
        val session = sessionId() ?: return false
        send(Messages.agentIsNowWearing(agent, session, _wearables.value.map { it.itemId to it.wearableType }))
        return true
    }

    // ------------------------------------------------------------------
    // Appearance send
    // ------------------------------------------------------------------

    /**
     * The TextureEntry the next appearance send carries, after the
     * viewer's `sendAppearanceMessage` rule: only baked textures travel.
     * Every local (non-baked) slot is nulled to IMG_DEFAULT_AVATAR, and
     * a baked slot with no bake yet carries IMG_DEFAULT_AVATAR too — so
     * packing IMG_DEFAULT_AVATAR as the block default with exceptions
     * only for real baked ids reproduces the viewer's bytes: local
     * slots resolve to the default on the receiving side.
     */
    fun outboundTextures(): AppearanceTextures {
        // AppearanceTextures holds the common Uuid since the seam #9 move;
        // this map is built fresh from its values, so it is common-typed too.
        val faces = LinkedHashMap<TextureIndex, Uuid>()
        for (bake in BakedTexture.entries) {
            val id = textures.baked(bake) ?: IMG_DEFAULT_AVATAR
            if (id != IMG_DEFAULT_AVATAR) faces[bake.textureIndex] = id
        }
        return AppearanceTextures(IMG_DEFAULT_AVATAR, faces)
    }

    /** Compose the AvatarAppearance message from current state; null until the session has an agent id. */
    fun buildAppearance(): Outgoing? {
        val agent = agentId() ?: return null
        val weights =
            visualParamWeights +
                (AvatarAppearanceStore.APPEARANCE_VERSION_PARAM_ID to APPEARANCE_VERSION.toFloat()) +
                (HOVER_PARAM_ID to hoverHeight)
        return Messages.avatarAppearance(
            agentId = agent,
            isTrial = isTrial,
            textureEntry = AppearanceTextureEntry.pack(outboundTextures()),
            visualParams = VisualParams.encodeWeights(weights),
            appearanceVersion = APPEARANCE_VERSION,
            cofVersion = cofVersion,
            hover = floatArrayOf(0f, 0f, hoverHeight),
            attachments = attachments,
        )
    }

    /** Send our appearance to the simulator; false while the session has no agent id. */
    fun sendAppearance(): Boolean {
        val message = buildAppearance() ?: return false
        send(message)
        return true
    }

    /**
     * Ask the simulator to re-push our own appearance (the
     * "avatartexturesrequest" GenericMessage); false while the session
     * has no ids. Wired by the session into the bake flow, whose
     * ExpectedMismatch outcome is exactly the viewer's trigger for it.
     */
    fun sendAvatarTexturesRequest(): Boolean {
        val agent = agentId() ?: return false
        val session = sessionId() ?: return false
        send(Messages.avatarTexturesRequest(agent, session))
        return true
    }

    // ------------------------------------------------------------------
    // The COF handshake
    // ------------------------------------------------------------------

    /**
     * The `updateAppearanceFromCOF` equivalent: the outfit changed at
     * [newCofVersion]. Adopt the version, replace the worn set and tell
     * the simulator, ask the server to re-bake (the AV-4 flow applies
     * its own COF guards to the request), and re-send our appearance
     * carrying the new COF version in its AppearanceData block.
     */
    fun updateAppearanceFromCOF(
        items: List<WearableEntry>,
        newCofVersion: Int,
    ) {
        cofVersion = newCofVersion
        _wearables.value = items
        sendAgentIsNowWearing()
        requestBake(newCofVersion)
        sendAppearance()
    }

    /**
     * Force an avatar texture rebake for [targetCofVersion] (defaults to
     * the current [cofVersion]): asks the simulator to re-push our avatar
     * textures (`avatartexturesrequest`) and requests a forced server bake
     * when a COF version is known. Returns true if the textures request
     * was sent.
     */
    fun forceRebake(targetCofVersion: Int = cofVersion): Boolean {
        val texturesRequested = sendAvatarTexturesRequest()
        if (targetCofVersion >= 0) {
            requestForcedBake(targetCofVersion)
        }
        return texturesRequested
    }

    /** The session is going away (logout / disconnect): outfit and appearance state reset with it. */
    fun onDisconnected() {
        _wearables.value = emptyList()
        lastSerial = null
        cofVersion = -1
        visualParamWeights = emptyMap()
        textures = AppearanceTextures.EMPTY
        attachments = emptyList()
        hoverHeight = 0f
    }

    companion object {
        /** The appearance version this viewer speaks (the AV-3 gate accepts exactly this). */
        const val APPEARANCE_VERSION: Int = 1

        /** Param id 11001, Hover — its weight is the hover height. */
        const val HOVER_PARAM_ID: Int = 11001
    }
}
