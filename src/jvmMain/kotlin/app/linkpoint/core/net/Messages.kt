package app.linkpoint.core.net

import java.util.UUID

/** A message ready to be sent on a circuit. */
class Outgoing(val id: Int, val body: ByteArray, val reliable: Boolean)

/** Messages the viewer receives, decoded. Anything not listed arrives as [Unhandled]. */
sealed class Incoming {
    data class ChatFromSimulator(
        val fromName: String, val sourceId: UUID, val ownerId: UUID, val sourceType: Int,
        val chatType: Int, val audible: Int, val position: FloatArray, val message: String,
    ) : Incoming()

    data class InstantMessage(
        val fromGroup: Boolean, val fromAgentId: UUID, val toAgentId: UUID, val regionId: UUID,
        val position: FloatArray, val offline: Int, val dialog: Int, val sessionId: UUID,
        val timestamp: Long, val fromName: String, val message: String, val binaryBucket: ByteArray,
    ) : Incoming()

    data class RegionHandshake(
        val regionName: String, val simAccess: Int, val regionFlags: Long, val waterHeight: Float, val regionId: UUID?,
        /** The four terrain detail texture ids, lowest layer first, or empty if the block was short. */
        val terrainDetail: List<UUID> = emptyList(),
        /** Terrain start heights and height ranges at the SW, SE, NW, NE corners (message order 00, 01, 10, 11). */
        val terrainStartHeights: FloatArray? = null, val terrainHeightRanges: FloatArray? = null,
    ) : Incoming()
    data class TerrainLayer(val type: Int, val data: ByteArray) : Incoming()
    data class AvatarProperties(
        val avatarId: UUID, val imageId: UUID, val partnerId: UUID, val aboutText: String, val bornOn: String,
        val profileUrl: String, val flags: Long,
    ) : Incoming()

    /**
     * An avatar's appearance as the simulator broadcasts it (Low 158, zerocoded): the baked
     * TextureEntry block, the positional visual-param bytes, the appearance/COF version data,
     * hover heights and the worn attachment list. Per-agent state built on this is AV-3's work;
     * this is the wire shape only.
     */
    data class AvatarAppearance(
        val agentId: UUID, val isTrial: Boolean, val textureEntry: ByteArray,
        /** Bare U8 param values; the index is positional (visual-param index in LAD order). */
        val visualParams: List<Int>,
        val appearanceData: List<AppearanceDataBlock>,
        val hoverHeights: List<FloatArray>,
        /** (attachment object id, attachment point) pairs. */
        val attachments: List<Pair<UUID, Int>>,
    ) : Incoming()

    /**
     * An avatar's running animations (High 20, unencoded): the signaled animations with their
     * sequence ids, the source objects driving them, and the physical-avatar event payloads —
     * carried raw, because that payload's shape is not yet captured (do not guess it).
     */
    data class AvatarAnimation(
        val agentId: UUID,
        val animations: List<AnimationRef>,
        val sourceObjects: List<UUID>,
        val physicalEvents: List<ByteArray>,
    ) : Incoming()
    /**
     * What the dataserver says our own avatar is wearing (AgentWearablesUpdate,
     * Low 382, zerocoded): the full worn set, with a serial that increases
     * every time the wearables change so out-of-order copies can be dropped.
     * The template is explicit that this message is NEVER sent from viewer to
     * sim — the viewer-to-sim twin is AgentIsNowWearing (Low 383).
     */
    data class AgentWearablesUpdate(
        val agentId: UUID, val serialNum: Long, val wearables: List<WearableEntry>,
    ) : Incoming()
    data class AgentMovementComplete(val position: FloatArray, val lookAt: FloatArray, val regionHandle: Long) : Incoming()
    data class OnlineStatus(val ids: List<UUID>, val online: Boolean) : Incoming()
    data class UuidNames(val names: List<Triple<UUID, String, String>>) : Incoming()
    data class CoarseLocations(val locations: List<IntArray>, val youIndex: Int, val ids: List<UUID>) : Incoming()
    data class MoneyBalance(val balance: Int, val success: Boolean, val description: String) : Incoming()
    data class TeleportStart(val flags: Long) : Incoming()
    data class TeleportProgress(val flags: Long, val message: String) : Incoming()
    data class TeleportFailed(val reason: String) : Incoming()
    data class TeleportLocal(val position: FloatArray, val lookAt: FloatArray, val flags: Long) : Incoming()
    data class CrossedRegion(val ip: String, val port: Int, val regionHandle: Long, val seedCap: String, val position: FloatArray, val lookAt: FloatArray) : Incoming()
    /** A one-shot sound played at a place (llTriggerSound, collision sounds, UI sounds from the simulator). */
    data class SoundTrigger(val soundId: UUID, val ownerId: UUID, val objectId: UUID, val parentId: UUID, val regionHandle: Long, val position: FloatArray, val gain: Float) : Incoming()
    /** A sound attached to an object (llPlaySound / llLoopSound); [flags] are the [app.linkpoint.core.scene.SoundFlags] bits. */
    data class AttachedSound(val soundId: UUID, val objectId: UUID, val ownerId: UUID, val gain: Float, val flags: Int) : Incoming()
    data class AttachedSoundGainChange(val objectId: UUID, val gain: Float) : Incoming()
    /** (objectId, ownerId, soundId) triples the simulator suggests fetching before they are needed. */
    data class PreloadSound(val entries: List<Triple<UUID, UUID, UUID>>) : Incoming()
    data class ParcelMediaUpdate(
        val url: String, val mediaId: UUID, val autoScale: Boolean,
        val type: String, val description: String, val width: Int, val height: Int, val loop: Boolean,
    ) : Incoming()
    data class ParcelMediaCommand(val flags: Long, val command: Long, val time: Float) : Incoming()
    data class MapBlocks(val blocks: List<MapBlockInfo>) : Incoming()
    data class KickUser(val reason: String) : Incoming()
    data object LogoutReply : Incoming()
    data class Unhandled(val id: Int) : Incoming()
}

data class MapBlockInfo(val x: Int, val y: Int, val name: String, val access: Int, val regionFlags: Long, val waterHeight: Int, val agents: Int, val mapImageId: UUID)

/** One AppearanceData block of AvatarAppearance: appearance version, COF version (the appearance-sync handshake) and flags (read-and-ignore, as the viewer does). */
data class AppearanceDataBlock(val version: Int, val cofVersion: Int, val flags: Long)

/** One WearableData entry of the wearable messages: the worn item, its asset, and its wearable type (a [app.linkpoint.core.scene.WearableType] id). */
data class WearableEntry(val itemId: UUID, val assetId: UUID, val wearableType: Int)

/** One AnimationList entry of AvatarAnimation: the animation and its sequence id. */
data class AnimationRef(val animId: UUID, val sequenceId: Int)

object Messages {
    private val NULL_UUID = UUID(0, 0)

    private fun agentData(agentId: UUID, sessionId: UUID) = WireWriter().uuid(agentId.toBase()).uuid(sessionId.toBase())

    fun useCircuitCode(code: Int, sessionId: UUID, agentId: UUID) =
        Outgoing(Msg.UseCircuitCode, WireWriter().u32(code.toLong() and 0xFFFFFFFFL).uuid(sessionId.toBase()).uuid(agentId.toBase()).toByteArray(), true)

    fun completeAgentMovement(agentId: UUID, sessionId: UUID, code: Int) =
        Outgoing(Msg.CompleteAgentMovement, agentData(agentId, sessionId).u32(code.toLong() and 0xFFFFFFFFL).toByteArray(), true)

    fun regionHandshakeReply(agentId: UUID, sessionId: UUID) =
        Outgoing(Msg.RegionHandshakeReply, agentData(agentId, sessionId).u32(0).toByteArray(), true)

    /** Bandwidth in bits/s for resend, land, wind, cloud, task, texture and asset. */
    fun agentThrottle(agentId: UUID, sessionId: UUID, code: Int, bps: List<Float> = DEFAULT_THROTTLE): Outgoing {
        val t = WireWriter().apply { bps.forEach { f32(it) } }.toByteArray()
        return Outgoing(Msg.AgentThrottle, agentData(agentId, sessionId).u32(code.toLong() and 0xFFFFFFFFL).u32(0).bin1(t).toByteArray(), true)
    }

    /** Wrap an angle to [-pi, pi] so the quaternion's implied w (cos of half the angle) is never negative. */
    fun wrapAngle(a: Float): Float {
        val twoPi = (2.0 * Math.PI).toFloat()
        var x = a % twoPi
        if (x > Math.PI) x -= twoPi else if (x < -Math.PI) x += twoPi
        return x
    }

    val DEFAULT_THROTTLE = listOf(150_000f, 170_000f, 34_000f, 34_000f, 446_000f, 446_000f, 220_000f)

    /** An idle AgentUpdate: standing still, camera at the origin looking along +X. Keeps the agent alive in the region. */
    fun agentUpdate(agentId: UUID, sessionId: UUID, cameraX: Float = 0f, cameraY: Float = 0f, cameraZ: Float = 0f, farMeters: Float = 128f, controlFlags: Long = 0, bodyYaw: Float = 0f): Outgoing {
        val w = agentData(agentId, sessionId)
            .quat(0f, 0f, kotlin.math.sin(wrapAngle(bodyYaw) / 2f)) // body rotation about Z; w is implied and positive in [-pi, pi]
            .quat(0f, 0f, 0f)                    // head rotation
            .u8(0)                                // state
            .vec3(cameraX, cameraY, cameraZ)      // camera centre: the simulator sends objects near here
            .vec3(1f, 0f, 0f).vec3(0f, 1f, 0f).vec3(0f, 0f, 1f)
            .f32(farMeters).u32(controlFlags).u8(0)
        return Outgoing(Msg.AgentUpdate, w.toByteArray(), false)
    }

    /** chatType: 0 whisper, 1 normal, 2 shout. */
    fun chatFromViewer(agentId: UUID, sessionId: UUID, text: String, chatType: Int, channel: Int) =
        Outgoing(Msg.ChatFromViewer, agentData(agentId, sessionId).str2(text).u8(chatType).s32(channel).toByteArray(), true)

    fun instantMessage(agentId: UUID, sessionId: UUID, fromName: String, toId: UUID, text: String, dialog: Int = 0, sessionIdForIm: UUID = imSessionId(agentId, toId)) =
        Outgoing(
            Msg.ImprovedInstantMessage,
            agentData(agentId, sessionId)
                .bool(false).uuid(toId.toBase()).u32(0).uuid(NULL_UUID.toBase()).vec3(0f, 0f, 0f)
                .u8(0).u8(dialog).uuid(sessionIdForIm.toBase()).u32(0).str1(fromName).str2(text).bin2(ByteArray(0))
                .u32(0) // EstateBlock
                .toByteArray(),
            true,
        )

    /** The id of a one-to-one IM session: the two agent ids combined with XOR. */
    fun imSessionId(a: UUID, b: UUID) = UUID(a.mostSignificantBits xor b.mostSignificantBits, a.leastSignificantBits xor b.leastSignificantBits)

    /** Ask for objects the simulator announced by id only (cache miss type 0 = full update). */
    fun requestMultipleObjects(agentId: UUID, sessionId: UUID, localIds: List<Long>): Outgoing {
        require(localIds.size in 1..255)
        val w = agentData(agentId, sessionId).u8(localIds.size)
        localIds.forEach { w.u8(0).u32(it) }
        return Outgoing(Msg.RequestMultipleObjects, w.toByteArray(), true)
    }

    fun avatarPropertiesRequest(agentId: UUID, sessionId: UUID, avatarId: UUID) =
        Outgoing(Msg.AvatarPropertiesRequest, agentData(agentId, sessionId).uuid(avatarId.toBase()).toByteArray(), true)

    /** Offer a teleport to [targetId]: the simulator turns it into a lure instant message for them. */
    fun startLure(agentId: UUID, sessionId: UUID, targetId: UUID, message: String) =
        Outgoing(Msg.StartLure, agentData(agentId, sessionId).u8(0).str1(message.take(254)).u8(1).uuid(targetId.toBase()).toByteArray(), true)

    fun teleportLureRequest(agentId: UUID, sessionId: UUID, lureId: UUID, flags: Long = 0) =
        Outgoing(Msg.TeleportLureRequest, agentData(agentId, sessionId).uuid(lureId.toBase()).u32(flags).toByteArray(), true)

    fun acceptFriendship(agentId: UUID, sessionId: UUID, transactionId: UUID, callingCardFolder: UUID) =
        Outgoing(Msg.AcceptFriendship, agentData(agentId, sessionId).uuid(transactionId.toBase()).u8(1).uuid(callingCardFolder.toBase()).toByteArray(), true)

    fun declineFriendship(agentId: UUID, sessionId: UUID, transactionId: UUID) =
        Outgoing(Msg.DeclineFriendship, agentData(agentId, sessionId).uuid(transactionId.toBase()).toByteArray(), true)

    fun uuidNameRequest(ids: List<UUID>): Outgoing {
        require(ids.size in 1..255) { "1..255 ids per request" }
        val w = WireWriter().u8(ids.size)
        ids.forEach { w.uuid(it.toBase()) }
        return Outgoing(Msg.UUIDNameRequest, w.toByteArray(), true)
    }

    fun moneyBalanceRequest(agentId: UUID, sessionId: UUID) =
        Outgoing(Msg.MoneyBalanceRequest, agentData(agentId, sessionId).uuid(NULL_UUID.toBase()).toByteArray(), true)

    fun mapNameRequest(agentId: UUID, sessionId: UUID, name: String) =
        Outgoing(Msg.MapNameRequest, agentData(agentId, sessionId).u32(0).u32(0).bool(false).str1(name).toByteArray(), true)

    fun teleportLocationRequest(agentId: UUID, sessionId: UUID, regionHandle: Long, x: Float, y: Float, z: Float) =
        Outgoing(
            Msg.TeleportLocationRequest,
            agentData(agentId, sessionId).u64(regionHandle).vec3(x, y, z).vec3(0f, 1f, 0f).toByteArray(),
            true,
        )

    /** Teleport to the home location (a null landmark means "home"). */
    fun teleportHome(agentId: UUID, sessionId: UUID) =
        Outgoing(Msg.TeleportLandmarkRequest, agentData(agentId, sessionId).uuid(NULL_UUID.toBase()).toByteArray(), true)

    fun logoutRequest(agentId: UUID, sessionId: UUID) =
        Outgoing(Msg.LogoutRequest, agentData(agentId, sessionId).toByteArray(), true)

    /**
     * Start/stop animations on our own avatar (AgentAnimation, High 5): one
     * AnimationList entry per (animation, start) toggle, and the
     * PhysicalAvatarEventList carried as a single empty TypeData block —
     * the viewer sends 0-byte TypeData; nothing is invented for it.
     */
    fun agentAnimation(agentId: UUID, sessionId: UUID, toggles: List<Pair<UUID, Boolean>>): Outgoing {
        val w = agentData(agentId, sessionId).u8(toggles.size)
        for ((animId, start) in toggles) w.uuid(animId.toBase()).bool(start)
        w.u8(1).bin1(ByteArray(0))
        return Outgoing(Msg.AgentAnimation, w.toByteArray(), true)
    }

    /**
     * Our own appearance, sent to the simulator (AvatarAppearance, Low 158 —
     * the `LLVOAvatarSelf::sendAppearanceToServer` equivalent): Sender,
     * the ObjectData TextureEntry blob, the positional visual-param bytes,
     * exactly one AppearanceData block (Flags always 0 — the field is never
     * read, on either end), the AppearanceHover block when a hover offset
     * is carried, and the worn AttachmentBlock list. The TextureEntry blob
     * is the caller's composition; [app.linkpoint.core.scene.OwnAppearance]
     * applies the viewer's baked-only nulling rule before packing it.
     */
    fun avatarAppearance(
        agentId: UUID, isTrial: Boolean, textureEntry: ByteArray, visualParams: List<Int>,
        appearanceVersion: Int, cofVersion: Int, hover: FloatArray?,
        attachments: List<Pair<UUID, Int>>,
    ): Outgoing {
        require(visualParams.size <= 255) { "visual param block is a U8 count" }
        require(attachments.size <= 255) { "attachment block is a U8 count" }
        val w = WireWriter().uuid(agentId.toBase()).bool(isTrial).bin2(textureEntry)
        w.u8(visualParams.size)
        visualParams.forEach { w.u8(it) }
        w.u8(1).u8(appearanceVersion).s32(cofVersion).u32(0)
        if (hover != null) {
            require(hover.size == 3) { "hover is an LLVector3" }
            w.u8(1).vec3(hover[0], hover[1], hover[2])
        } else {
            w.u8(0)
        }
        w.u8(attachments.size)
        attachments.forEach { (id, point) -> w.uuid(id.toBase()).u8(point) }
        return Outgoing(Msg.AvatarAppearance, w.toByteArray(), true)
    }

    /**
     * "Here's what I'm wearing now" (AgentIsNowWearing, Low 383): the full
     * worn set as (item, wearable type) pairs, sent on every wearable
     * change. This — not AgentWearablesUpdate, which the template marks
     * "NEVER from viewer to sim" — is the wearable message a viewer sends.
     */
    fun agentIsNowWearing(agentId: UUID, sessionId: UUID, wearables: List<Pair<UUID, Int>>): Outgoing {
        require(wearables.size <= 255) { "wearable block is a U8 count" }
        val w = agentData(agentId, sessionId).u8(wearables.size)
        wearables.forEach { (itemId, type) -> w.uuid(itemId.toBase()).u8(type) }
        return Outgoing(Msg.AgentIsNowWearing, w.toByteArray(), true)
    }

    /** A GenericMessage (Low 261): a method name, an invoice, and opaque parameter blobs. */
    fun genericMessage(
        agentId: UUID, sessionId: UUID, transactionId: UUID, method: String, invoice: UUID,
        parameters: List<ByteArray>,
    ): Outgoing {
        require(parameters.size <= 255) { "param list is a U8 count" }
        val w = agentData(agentId, sessionId).uuid(transactionId.toBase())
            .bin1(method.toByteArray(Charsets.UTF_8)).uuid(invoice.toBase())
            .u8(parameters.size)
        parameters.forEach { w.bin1(it) }
        return Outgoing(Msg.GenericMessage, w.toByteArray(), true)
    }

    /**
     * Ask the simulator to re-push our own avatar's appearance
     * ("avatartexturesrequest" — the viewer's
     * `LLAvatarPropertiesProcessor::sendAvatarTexturesRequest`): zero
     * transaction and invoice, and the single parameter is our agent id
     * as a string. The COF-mismatch resync: the sim's answer arrives as
     * an ordinary AvatarAppearance, which is what lets the bake flow's
     * received-COF watermark advance.
     */
    fun avatarTexturesRequest(agentId: UUID, sessionId: UUID): Outgoing =
        genericMessage(
            agentId, sessionId, NULL_UUID, "avatartexturesrequest", NULL_UUID,
            listOf(agentId.toString().toByteArray(Charsets.UTF_8)),
        )

    fun completePingCheck(pingId: Int) = Outgoing(Msg.CompletePingCheck, WireWriter().u8(pingId).toByteArray(), false)

    fun packetAck(sequences: List<Int>): Outgoing {
        require(sequences.size in 1..255)
        val w = WireWriter().u8(sequences.size)
        sequences.forEach { w.u32(it.toLong() and 0xFFFFFFFFL) }
        return Outgoing(Msg.PacketAck, w.toByteArray(), false)
    }

    /** Decode a received message. Returns null for a start-ping/ack that the circuit handles itself. */
    fun parse(id: Int, body: ByteArray): Incoming = try {
        parseOrThrow(id, body)
    } catch (e: IllegalArgumentException) {
        Incoming.Unhandled(id)
    }

    private fun parseOrThrow(id: Int, body: ByteArray): Incoming {
        val r = WireReader(body)
        return when (id) {
            Msg.ChatFromSimulator -> Incoming.ChatFromSimulator(
                r.str1(), r.uuid().toJava(), r.uuid().toJava(), r.u8(), r.u8(), r.u8(), r.vec3(), r.str2(),
            )
            Msg.ImprovedInstantMessage -> {
                val sender = r.uuid().toJava(); r.uuid() // AgentData: the sender's agent id, then session id
                Incoming.InstantMessage(
                    fromGroup = r.bool(), toAgentId = r.uuid().toJava(), regionId = r.run { u32(); uuid().toJava() },
                    position = r.vec3(), offline = r.u8(), dialog = r.u8(), sessionId = r.uuid().toJava(),
                    timestamp = r.u32(), fromName = r.str1(), message = r.str2(), binaryBucket = r.bin2(),
                    fromAgentId = sender,
                )
            }
            Msg.RegionHandshake -> {
                val flags = r.u32(); val access = r.u8(); val name = r.str1()
                r.uuid(); r.bool()
                val water = r.f32()
                // The terrain block is optional for our purposes: a short message still names the region.
                try {
                    r.f32(); r.uuid()                       // billable factor, cache id
                    repeat(4) { r.uuid() }                  // terrain base textures (unused)
                    val detail = List(4) { r.uuid().toJava() }
                    val starts = floatArrayOf(r.f32(), r.f32(), r.f32(), r.f32())
                    val ranges = floatArrayOf(r.f32(), r.f32(), r.f32(), r.f32())
                    Incoming.RegionHandshake(name, access, flags, water, null, detail, starts, ranges)
                } catch (_: IllegalArgumentException) {
                    Incoming.RegionHandshake(name, access, flags, water, null)
                }
            }
            Msg.AgentMovementComplete -> {
                r.uuid(); r.uuid()
                Incoming.AgentMovementComplete(r.vec3(), r.vec3(), r.u64())
            }
            Msg.OnlineNotification, Msg.OfflineNotification -> {
                val n = r.u8()
                Incoming.OnlineStatus(List(n) { r.uuid().toJava() }, id == Msg.OnlineNotification)
            }
            Msg.UUIDNameReply -> {
                val n = r.u8()
                Incoming.UuidNames(List(n) { Triple(r.uuid().toJava(), r.str1(), r.str1()) })
            }
            Msg.CoarseLocationUpdate -> {
                val n = r.u8()
                val locs = List(n) { intArrayOf(r.u8(), r.u8(), r.u8()) }
                val you = r.s16(); r.s16()
                val count = r.u8()
                Incoming.CoarseLocations(locs, you, List(count) { r.uuid().toJava() })
            }
            Msg.MoneyBalanceReply -> {
                r.uuid(); r.uuid()
                val ok = r.bool(); val bal = r.s32(); r.s32(); r.s32()
                Incoming.MoneyBalance(bal, ok, r.str1())
            }
            Msg.TeleportStart -> Incoming.TeleportStart(r.u32())
            Msg.TeleportProgress -> { r.uuid(); Incoming.TeleportProgress(r.u32(), r.str1()) }
            Msg.TeleportFailed -> { r.uuid(); Incoming.TeleportFailed(r.str1()) }
            Msg.TeleportLocal -> { r.uuid(); r.u32(); Incoming.TeleportLocal(r.vec3(), r.vec3(), r.u32()) }
            Msg.CrossedRegion -> {
                r.uuid(); r.uuid()
                val ip = r.ipv4(); val port = r.port(); val handle = r.u64(); val seed = r.str2()
                val pos = r.vec3(); val lookAt = r.vec3()
                Incoming.CrossedRegion(ip, port, handle, seed, pos, lookAt)
            }
            Msg.SoundTrigger -> Incoming.SoundTrigger(r.uuid().toJava(), r.uuid().toJava(), r.uuid().toJava(), r.uuid().toJava(), r.u64(), r.vec3(), r.f32())
            Msg.AttachedSound -> Incoming.AttachedSound(r.uuid().toJava(), r.uuid().toJava(), r.uuid().toJava(), r.f32(), r.u8())
            Msg.AttachedSoundGainChange -> Incoming.AttachedSoundGainChange(r.uuid().toJava(), r.f32())
            Msg.PreloadSound -> Incoming.PreloadSound(List(r.u8()) { Triple(r.uuid().toJava(), r.uuid().toJava(), r.uuid().toJava()) })
            Msg.ParcelMediaUpdate -> {
                val url = r.str1(); val id = r.uuid().toJava(); val auto = r.u8() != 0
                // The extended block is missing from older simulators.
                if (r.remaining >= 2) Incoming.ParcelMediaUpdate(url, id, auto, r.str1(), r.str1(), r.s32(), r.s32(), r.u8() != 0)
                else Incoming.ParcelMediaUpdate(url, id, auto, "", "", 0, 0, false)
            }
            Msg.ParcelMediaCommandMessage -> Incoming.ParcelMediaCommand(r.u32(), r.u32(), r.f32())
            Msg.MapBlockReply -> {
                r.uuid(); r.u32()
                val n = r.u8()
                Incoming.MapBlocks(List(n) {
                    MapBlockInfo(r.u16(), r.u16(), r.str1(), r.u8(), r.u32(), r.u8(), r.u8(), r.uuid().toJava())
                })
            }
            Msg.KickUser -> { r.bytes(6); r.uuid(); r.uuid(); Incoming.KickUser(r.str2()) }
            Msg.AvatarPropertiesReply -> {
                r.uuid(); val avatar = r.uuid().toJava()
                val image = r.uuid().toJava(); r.uuid(); val partner = r.uuid().toJava()
                val about = r.str2(); r.str1(); val born = r.str1(); val url = r.str1(); r.bin1()
                Incoming.AvatarProperties(avatar, image, partner, about, born, url, r.u32())
            }
            Msg.AvatarAppearance -> {
                val sender = r.uuid().toJava(); val trial = r.bool()
                val textureEntry = r.bin2()
                // VisualParam is a variable block of bare U8s: the param index is the position.
                val params = List(r.u8()) { r.u8() }
                val appearanceData = List(r.u8()) { AppearanceDataBlock(r.u8(), r.s32(), r.u32()) }
                val hovers = List(r.u8()) { r.vec3() }
                val attachments = List(r.u8()) { r.uuid().toJava() to r.u8() }
                Incoming.AvatarAppearance(sender, trial, textureEntry, params, appearanceData, hovers, attachments)
            }
            Msg.AvatarAnimation -> {
                val sender = r.uuid().toJava()
                val animations = List(r.u8()) { AnimationRef(r.uuid().toJava(), r.s32()) }
                val sources = List(r.u8()) { r.uuid().toJava() }
                // TypeData payloads are carried raw: their shape is not yet captured.
                val events = List(r.u8()) { r.bin1() }
                Incoming.AvatarAnimation(sender, animations, sources, events)
            }
            Msg.AgentWearablesUpdate -> {
                val agent = r.uuid().toJava(); r.uuid() // AgentData: the agent id, then the session id (not carried)
                val serial = r.u32()
                val wearables = List(r.u8()) { WearableEntry(r.uuid().toJava(), r.uuid().toJava(), r.u8()) }
                Incoming.AgentWearablesUpdate(agent, serial, wearables)
            }
            Msg.LayerData -> { val t = r.u8(); Incoming.TerrainLayer(t, r.bin2()) }
            Msg.LogoutReply -> Incoming.LogoutReply
            else -> Incoming.Unhandled(id)
        }
    }
}
