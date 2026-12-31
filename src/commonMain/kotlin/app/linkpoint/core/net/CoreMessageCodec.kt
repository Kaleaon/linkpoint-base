@file:Suppress("TooManyFunctions")

package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import app.linkpoint.core.directory.ClassifiedHit
import app.linkpoint.core.directory.DirectoryEventInfo
import app.linkpoint.core.directory.DirectoryParcelInfo
import app.linkpoint.core.directory.EventHit
import app.linkpoint.core.directory.GroupHit
import app.linkpoint.core.directory.LandHit
import app.linkpoint.core.directory.PlaceHit
import app.linkpoint.core.money.MoneyTransaction
import app.linkpoint.core.names.PeopleHit

internal object CoreMessageCodec {
    // S32 type + UUID + BOOL + UUID + BOOL + S32 amount + 1-byte length-only ItemDescription
    private const val TRANSACTION_INFO_MIN_BYTES = 4 + 16 + 1 + 16 + 1 + 4 + 1
    private const val UUID_BYTE_SIZE = 16
    private const val TERRAIN_TEXTURE_COUNT = 4
    private const val KICK_USER_HEADER_BYTES = 6
    private const val PAY_PRICE_BUTTON_BYTES = 4
    private const val PAY_PRICE_DEFAULT = -2

    fun parseOrNull(
        id: Int,
        r: WireReader,
    ): Incoming? =
        parseCommunication(id, r)
            ?: parseWorldAndMovement(id, r)
            ?: parseTeleportAndMap(id, r)
            ?: parseDirectoryAndSocial(id, r)
            ?: parseAudioMediaAndAvatar(id, r)

    private fun parseCommunication(
        id: Int,
        r: WireReader,
    ): Incoming? =
        when (id) {
            Msg.ChatFromSimulator ->
                Incoming.ChatFromSimulator(
                    r.str1(),
                    r.uuid(),
                    r.uuid(),
                    r.u8(),
                    r.u8(),
                    r.u8(),
                    r.vec3(),
                    r.str2(),
                )
            Msg.ImprovedInstantMessage -> parseInstantMessage(r)
            Msg.ScriptDialog -> parseScriptDialog(r)
            Msg.ScriptQuestion -> parseScriptQuestion(r)
            Msg.LoadURL -> Incoming.LoadUrl(r.str1(), r.uuid(), r.uuid(), r.bool(), r.str1(), r.str1())
            Msg.PayPriceReply -> parsePayPriceReply(r)
            Msg.GenericMessage -> {
                r.uuid()
                r.uuid()
                val transaction = r.uuid()
                val method = r.str1()
                r.uuid()
                Incoming.GenericMessage(transaction, method, List(r.u8()) { r.bin1() })
            }
            Msg.GenericStreamingMessage -> Incoming.GenericStreaming(r.u16(), r.bin2())
            else -> null
        }

    private fun parseWorldAndMovement(
        id: Int,
        r: WireReader,
    ): Incoming? =
        when (id) {
            Msg.RegionHandshake -> parseRegionHandshake(r)
            Msg.AgentMovementComplete -> {
                r.uuid()
                r.uuid()
                Incoming.AgentMovementComplete(r.vec3(), r.vec3(), r.u64())
            }
            Msg.CoarseLocationUpdate -> {
                val n = r.u8()
                val locs = List(n) { intArrayOf(r.u8(), r.u8(), r.u8()) }
                val you = r.s16()
                r.s16()
                val count = r.u8()
                Incoming.CoarseLocations(locs, you, List(count) { r.uuid() })
            }
            Msg.MoneyBalanceReply -> parseMoneyBalance(r)
            Msg.LayerData -> {
                val t = r.u8()
                Incoming.TerrainLayer(t, r.bin2())
            }
            Msg.KickUser -> {
                r.bytes(KICK_USER_HEADER_BYTES)
                r.uuid()
                r.uuid()
                Incoming.KickUser(r.str2())
            }
            Msg.LogoutReply -> Incoming.LogoutReply
            else -> null
        }

    private fun parseTeleportAndMap(
        id: Int,
        r: WireReader,
    ): Incoming? =
        when (id) {
            Msg.TeleportStart -> Incoming.TeleportStart(r.u32())
            Msg.TeleportProgress -> {
                r.uuid()
                Incoming.TeleportProgress(r.u32(), r.str1())
            }
            Msg.TeleportFailed -> {
                r.uuid()
                Incoming.TeleportFailed(r.str1())
            }
            Msg.TeleportLocal -> {
                r.uuid()
                r.u32()
                Incoming.TeleportLocal(r.vec3(), r.vec3(), r.u32())
            }
            Msg.CrossedRegion -> {
                r.uuid()
                r.uuid()
                val ip = r.ipv4()
                val port = r.port()
                val handle = r.u64()
                val seed = r.str2()
                val pos = r.vec3()
                val lookAt = r.vec3()
                Incoming.CrossedRegion(ip, port, handle, seed, pos, lookAt)
            }
            Msg.MapBlockReply -> {
                r.uuid()
                r.u32()
                val n = r.u8()
                Incoming.MapBlocks(
                    List(n) {
                        MapBlockInfo(r.u16(), r.u16(), r.str1(), r.u8(), r.u32(), r.u8(), r.u8(), r.uuid())
                    },
                )
            }
            Msg.EstateCovenantReply -> ParcelMessageCodec.decodeEstateCovenantReply(r)
            else -> null
        }

    private fun parseDirectoryAndSocial(
        id: Int,
        r: WireReader,
    ): Incoming? =
        when (id) {
            Msg.OnlineNotification, Msg.OfflineNotification -> {
                val n = r.u8()
                Incoming.OnlineStatus(List(n) { r.uuid() }, id == Msg.OnlineNotification)
            }
            Msg.ChangeUserRights -> {
                val granter = r.uuid()
                val n = r.u8()
                Incoming.FriendRightsChanged(granter, List(n) { r.uuid() to r.s32() })
            }
            Msg.TerminateFriendship -> {
                r.uuid()
                r.uuid()
                Incoming.FriendshipTerminated(r.uuid())
            }
            Msg.UUIDNameReply -> {
                val n = r.u8()
                Incoming.UuidNames(List(n) { Triple(r.uuid(), r.str1(), r.str1()) })
            }
            Msg.DirPeopleReply -> {
                r.uuid()
                val queryId = r.uuid()
                val n = r.u8()
                Incoming.PeopleSearchResults(
                    queryId,
                    List(n) { PeopleHit(r.uuid(), r.str1(), r.str1(), r.str1(), r.bool(), r.s32()) },
                )
            }
            Msg.DirPlacesReply -> parseDirPlacesReply(r)
            Msg.DirEventsReply -> parseDirEventsReply(r)
            Msg.DirGroupsReply -> parseDirGroupsReply(r)
            Msg.DirClassifiedReply -> parseDirClassifiedReply(r)
            Msg.DirLandReply -> parseDirLandReply(r)
            Msg.ParcelInfoReply -> parseParcelInfoReply(r)
            Msg.EventInfoReply -> parseEventInfoReply(r)
            else -> null
        }

    private fun parseAudioMediaAndAvatar(
        id: Int,
        r: WireReader,
    ): Incoming? =
        when (id) {
            Msg.SoundTrigger ->
                Incoming.SoundTrigger(
                    r.uuid(),
                    r.uuid(),
                    r.uuid(),
                    r.uuid(),
                    r.u64(),
                    r.vec3(),
                    r.f32(),
                )
            Msg.AttachedSound -> Incoming.AttachedSound(r.uuid(), r.uuid(), r.uuid(), r.f32(), r.u8())
            Msg.AttachedSoundGainChange -> Incoming.AttachedSoundGainChange(r.uuid(), r.f32())
            Msg.PreloadSound -> Incoming.PreloadSound(List(r.u8()) { Triple(r.uuid(), r.uuid(), r.uuid()) })
            Msg.ParcelMediaUpdate -> parseParcelMediaUpdate(r)
            Msg.ParcelMediaCommandMessage -> Incoming.ParcelMediaCommand(r.u32(), r.u32(), r.f32())
            Msg.AvatarAppearance -> parseAvatarAppearance(r)
            Msg.AvatarAnimation -> {
                val sender = r.uuid()
                val animations = List(r.u8()) { AnimationRef(r.uuid(), r.s32()) }
                val sources = List(r.u8()) { r.uuid() }
                val events = List(r.u8()) { r.bin1() }
                Incoming.AvatarAnimation(sender, animations, sources, events)
            }
            Msg.ObjectAnimation -> {
                val sender = r.uuid()
                val animations = List(r.u8()) { AnimationRef(r.uuid(), r.s32()) }
                Incoming.ObjectAnimation(sender, animations)
            }
            Msg.AgentWearablesUpdate -> {
                val agent = r.uuid()
                r.uuid()
                val serial = r.u32()
                val wearables = List(r.u8()) { WearableEntry(r.uuid(), r.uuid(), r.u8()) }
                Incoming.AgentWearablesUpdate(agent, serial, wearables)
            }
            else -> null
        }

    private fun parseInstantMessage(r: WireReader): Incoming.InstantMessage {
        val sender = r.uuid()
        r.uuid()
        return Incoming.InstantMessage(
            fromGroup = r.bool(),
            toAgentId = r.uuid(),
            regionId =
                r.run {
                    u32()
                    uuid()
                },
            position = r.vec3(),
            offline = r.u8(),
            dialog = r.u8(),
            sessionId = r.uuid(),
            timestamp = r.u32(),
            fromName = r.str1(),
            message = r.str2(),
            binaryBucket = r.bin2(),
            fromAgentId = sender,
        )
    }

    private fun parseScriptDialog(r: WireReader): Incoming.ScriptDialog {
        val objectId = r.uuid()
        val firstName = r.str1()
        val lastName = r.str1()
        val objectName = r.str1()
        val message = r.str2()
        val chatChannel = r.s32()
        val imageId = r.uuid()
        val buttons = List(r.u8()) { r.str1() }
        val ownerId =
            if (r.remaining > 0) {
                val count = r.u8()
                if (count > 0) r.uuid().also { repeat(count - 1) { r.uuid() } } else null
            } else {
                null
            }
        return Incoming.ScriptDialog(
            objectId,
            firstName,
            lastName,
            objectName,
            message,
            chatChannel,
            imageId,
            buttons,
            ownerId,
        )
    }

    private fun parseScriptQuestion(r: WireReader): Incoming.ScriptQuestion {
        val taskId = r.uuid()
        val itemId = r.uuid()
        val objectName = r.str1()
        val objectOwner = r.str1()
        val questions = r.s32()
        val experienceId = if (r.remaining >= UUID_BYTE_SIZE) r.uuid() else Uuid.ZERO
        return Incoming.ScriptQuestion(taskId, itemId, objectName, objectOwner, questions, experienceId)
    }

    private fun parsePayPriceReply(r: WireReader): Incoming.PayPriceReply {
        val objectId = r.uuid()
        val defaultPayPrice = r.s32()
        val buttonCount = if (r.remaining > 0) r.u8() else 0
        val buttons =
            List(buttonCount) {
                if (r.remaining >= PAY_PRICE_BUTTON_BYTES) r.s32() else PAY_PRICE_DEFAULT
            }
        return Incoming.PayPriceReply(objectId, defaultPayPrice, buttons)
    }

    private fun parseRegionHandshake(r: WireReader): Incoming.RegionHandshake {
        val flags = r.u32()
        val access = r.u8()
        val name = r.str1()
        val simOwner = r.uuid().takeIf { it != Uuid.ZERO }
        val estateManager = r.bool()
        val water = r.f32()
        return try {
            r.f32()
            r.uuid()
            repeat(TERRAIN_TEXTURE_COUNT) { r.uuid() }
            val detail = List(TERRAIN_TEXTURE_COUNT) { r.uuid() }
            val starts = floatArrayOf(r.f32(), r.f32(), r.f32(), r.f32())
            val ranges = floatArrayOf(r.f32(), r.f32(), r.f32(), r.f32())
            Incoming.RegionHandshake(name, access, flags, water, null, detail, starts, ranges, simOwner, estateManager)
        } catch (_: IllegalArgumentException) {
            Incoming.RegionHandshake(
                name,
                access,
                flags,
                water,
                null,
                simOwner = simOwner,
                isEstateManager = estateManager,
            )
        }
    }

    private fun parseDirPlacesReply(r: WireReader): Incoming.PlacesSearchResults {
        r.uuid()
        val queryBlocks = r.u8()
        require(queryBlocks > 0) { "DirPlacesReply with no QueryData block" }
        val queryId = r.uuid()
        repeat(queryBlocks - 1) { r.uuid() }
        val n = r.u8()
        val hits = List(n) { PlaceHit(r.uuid(), r.str1(), r.bool(), r.bool(), r.f32()) }
        val status = if (r.remaining >= 1 && r.u8() > 0) r.s32() else 0
        return Incoming.PlacesSearchResults(queryId, hits, status)
    }

    private fun parseDirEventsReply(r: WireReader): Incoming.EventsSearchResults {
        r.uuid()
        val queryId = r.uuid()
        val n = r.u8()
        val hits =
            List(n) {
                EventHit(r.uuid(), r.str1(), r.u32(), r.str1(), r.u32(), r.s32())
            }
        val status = if (r.remaining >= 1 && r.u8() > 0) r.s32() else 0
        return Incoming.EventsSearchResults(queryId, hits, status)
    }

    private fun parseDirGroupsReply(r: WireReader): Incoming.GroupsSearchResults {
        r.uuid()
        val queryId = r.uuid()
        val n = r.u8()
        val hits = List(n) { GroupHit(r.uuid(), r.str1(), r.s32(), r.f32()) }
        return Incoming.GroupsSearchResults(queryId, hits)
    }

    private fun parseDirClassifiedReply(r: WireReader): Incoming.ClassifiedsSearchResults {
        r.uuid()
        val queryId = r.uuid()
        val n = r.u8()
        val hits =
            List(n) {
                ClassifiedHit(r.uuid(), r.str1(), r.u8(), r.u32(), r.u32(), r.s32())
            }
        val status = if (r.remaining >= 1 && r.u8() > 0) r.s32() else 0
        return Incoming.ClassifiedsSearchResults(queryId, hits, status)
    }

    private fun parseDirLandReply(r: WireReader): Incoming.LandSearchResults {
        r.uuid()
        val queryId = r.uuid()
        val n = r.u8()
        val hits =
            List(n) {
                LandHit(r.uuid(), r.str1(), r.bool(), r.bool(), r.s32(), r.s32())
            }
        return Incoming.LandSearchResults(queryId, hits)
    }

    private fun parseParcelInfoReply(r: WireReader): Incoming.ParcelInfoReply {
        r.uuid()
        val parcelId = r.uuid()
        val ownerId = r.uuid()
        val name = r.str1()
        val desc = r.str1()
        val actualArea = r.s32()
        val billableArea = r.s32()
        val flags = r.u8()
        val globalX = r.f32()
        val globalY = r.f32()
        val globalZ = r.f32()
        val simName = r.str1()
        val snapshotId = r.uuid()
        val dwell = r.f32()
        val salePrice = if (r.remaining >= Int.SIZE_BYTES) r.s32() else 0
        val auctionId = if (r.remaining >= Int.SIZE_BYTES) r.s32() else 0
        return Incoming.ParcelInfoReply(
            DirectoryParcelInfo(
                parcelId = parcelId,
                ownerId = ownerId,
                name = name,
                desc = desc,
                actualArea = actualArea,
                billableArea = billableArea,
                flags = flags,
                globalX = globalX,
                globalY = globalY,
                globalZ = globalZ,
                simName = simName,
                snapshotId = snapshotId,
                dwell = dwell,
                salePrice = salePrice,
                auctionId = auctionId,
            ),
        )
    }

    private fun parseEventInfoReply(r: WireReader): Incoming.EventInfoReply {
        r.uuid()
        val eventId = r.u32()
        val creator = r.str1()
        val name = r.str1()
        val category = r.str1()
        val desc = r.str2()
        val date = r.str1()
        val dateUtc = r.u32()
        val duration = r.u32().toInt()
        val cover = r.u32().toInt()
        val amount = r.u32().toInt()
        val simName = r.str1()
        val globalX = r.f64()
        val globalY = r.f64()
        val globalZ = r.f64()
        val eventFlags = r.u32().toInt()
        return Incoming.EventInfoReply(
            DirectoryEventInfo(
                eventId = eventId,
                creator = creator,
                name = name,
                category = category,
                desc = desc,
                date = date,
                dateUtc = dateUtc,
                duration = duration,
                cover = cover,
                amount = amount,
                simName = simName,
                globalX = globalX,
                globalY = globalY,
                globalZ = globalZ,
                eventFlags = eventFlags,
            ),
        )
    }

    private fun parseMoneyBalance(r: WireReader): Incoming.MoneyBalance {
        r.uuid()
        val tid = r.uuid()
        val ok = r.bool()
        val bal = r.s32()
        r.s32()
        r.s32()
        val desc = r.str1()
        val txn =
            if (r.remaining >= TRANSACTION_INFO_MIN_BYTES) {
                val type = r.s32()
                val src = r.uuid()
                val srcGroup = r.bool()
                val dst = r.uuid()
                val dstGroup = r.bool()
                val amt = r.s32()
                val item = r.str1()
                MoneyTransaction(type, src, srcGroup, dst, dstGroup, amt, item, ok)
            } else {
                null
            }
        return Incoming.MoneyBalance(bal, ok, desc, tid, txn)
    }

    private fun parseParcelMediaUpdate(r: WireReader): Incoming.ParcelMediaUpdate {
        val url = r.str1()
        val mediaId = r.uuid()
        val auto = r.u8() != 0
        return if (r.remaining >= 2) {
            Incoming.ParcelMediaUpdate(url, mediaId, auto, r.str1(), r.str1(), r.s32(), r.s32(), r.u8() != 0)
        } else {
            Incoming.ParcelMediaUpdate(url, mediaId, auto, "", "", 0, 0, false)
        }
    }

    private fun parseAvatarAppearance(r: WireReader): Incoming.AvatarAppearance {
        val sender = r.uuid()
        val trial = r.bool()
        val textureEntry = r.bin2()
        val params = List(r.u8()) { r.u8() }
        val appearanceData = List(r.u8()) { AppearanceDataBlock(r.u8(), r.s32(), r.u32()) }
        val hovers = List(r.u8()) { r.vec3() }
        val attachments = List(r.u8()) { r.uuid() to r.u8() }
        return Incoming.AvatarAppearance(sender, trial, textureEntry, params, appearanceData, hovers, attachments)
    }
}
