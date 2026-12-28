package app.linkpoint.core.net

import app.linkpoint.base.Uuid

internal object ProfileMessageCodec {
    private const val MAX_NOTES_LENGTH = 65534
    private const val BYTE_MASK = 0xFF

    fun avatarPropertiesRequest(
        agentId: Uuid,
        sessionId: Uuid,
        avatarId: Uuid,
    ): Outgoing =
        Outgoing(
            Msg.AvatarPropertiesRequest,
            WireWriter()
                .uuid(agentId)
                .uuid(sessionId)
                .uuid(avatarId)
                .toByteArray(),
            true,
        )

    fun avatarPicksRequest(
        agentId: Uuid,
        sessionId: Uuid,
        avatarId: Uuid,
    ): Outgoing =
        Messages.genericMessage(
            agentId,
            sessionId,
            Uuid.ZERO,
            "avatarpicksrequest",
            Uuid.ZERO,
            listOf(avatarId.toString().encodeToByteArray() + 0),
        )

    fun pickInfoRequest(
        agentId: Uuid,
        sessionId: Uuid,
        creatorId: Uuid,
        pickId: Uuid,
    ): Outgoing =
        Messages.genericMessage(
            agentId,
            sessionId,
            Uuid.ZERO,
            "pickinforequest",
            Uuid.ZERO,
            listOf(creatorId.toString().encodeToByteArray() + 0, pickId.toString().encodeToByteArray() + 0),
        )

    fun avatarClassifiedsRequest(
        agentId: Uuid,
        sessionId: Uuid,
        avatarId: Uuid,
    ): Outgoing =
        Messages.genericMessage(
            agentId,
            sessionId,
            Uuid.ZERO,
            "avatarclassifiedsrequest",
            Uuid.ZERO,
            listOf(avatarId.toString().encodeToByteArray() + 0),
        )

    fun avatarNotesRequest(
        agentId: Uuid,
        sessionId: Uuid,
        avatarId: Uuid,
    ): Outgoing =
        Messages.genericMessage(
            agentId,
            sessionId,
            Uuid.ZERO,
            "avatarnotesrequest",
            Uuid.ZERO,
            listOf(avatarId.toString().encodeToByteArray() + 0),
        )

    fun classifiedInfoRequest(
        agentId: Uuid,
        sessionId: Uuid,
        classifiedId: Uuid,
    ): Outgoing =
        Outgoing(
            Msg.ClassifiedInfoRequest,
            WireWriter()
                .uuid(agentId)
                .uuid(sessionId)
                .uuid(classifiedId)
                .toByteArray(),
            true,
        )

    fun avatarNotesUpdate(
        agentId: Uuid,
        sessionId: Uuid,
        targetId: Uuid,
        notes: String,
    ): Outgoing =
        Outgoing(
            Msg.AvatarNotesUpdate,
            WireWriter()
                .uuid(agentId)
                .uuid(sessionId)
                .uuid(targetId)
                .str2(notes.take(MAX_NOTES_LENGTH))
                .toByteArray(),
            true,
        )

    fun parseOrNull(
        id: Int,
        r: WireReader,
    ): Incoming? =
        when (id) {
            Msg.AvatarPropertiesReply -> parseAvatarPropertiesReply(r)
            Msg.AvatarInterestsReply -> {
                r.uuid()
                val avatar = r.uuid()
                Incoming.AvatarInterests(avatar, r.u32(), r.str1(), r.u32(), r.str1(), r.str1())
            }
            Msg.AvatarGroupsReply -> {
                r.uuid()
                val avatar = r.uuid()
                val groups =
                    List(r.u8()) {
                        Incoming.AvatarGroupEntry(r.u64(), r.bool(), r.str1(), r.uuid(), r.str1(), r.uuid())
                    }
                Incoming.AvatarGroups(avatar, groups, r.bool())
            }
            Msg.AvatarNotesReply -> {
                r.uuid()
                Incoming.AvatarNotes(r.uuid(), r.str2())
            }
            Msg.AvatarNotesUpdate -> {
                r.uuid()
                r.uuid()
                Incoming.AvatarNotes(r.uuid(), r.str2())
            }
            else -> parsePicksAndClassifieds(id, r)
        }

    private fun parsePicksAndClassifieds(
        id: Int,
        r: WireReader,
    ): Incoming? =
        when (id) {
            Msg.AvatarPicksReply -> {
                r.uuid()
                val target = r.uuid()
                Incoming.AvatarPicks(target, List(r.u8()) { Incoming.AvatarPickEntry(r.uuid(), r.str1()) })
            }
            Msg.PickInfoReply -> {
                r.uuid()
                Incoming.PickInfo(
                    r.uuid(),
                    r.uuid(),
                    r.bool(),
                    r.uuid(),
                    r.str1(),
                    r.str2(),
                    r.uuid(),
                    r.str1(),
                    r.str1(),
                    r.str1(),
                    r.vec3d(),
                    r.s32(),
                    r.bool(),
                )
            }
            Msg.AvatarClassifiedReply -> {
                r.uuid()
                val target = r.uuid()
                Incoming.AvatarClassifieds(target, List(r.u8()) { Incoming.AvatarClassifiedEntry(r.uuid(), r.str1()) })
            }
            Msg.ClassifiedInfoReply -> {
                r.uuid()
                Incoming.ClassifiedInfo(
                    r.uuid(),
                    r.uuid(),
                    r.u32(),
                    r.u32(),
                    r.u32(),
                    r.str1(),
                    r.str2(),
                    r.uuid(),
                    r.u32(),
                    r.uuid(),
                    r.str1(),
                    r.vec3d(),
                    r.str1(),
                    r.u8(),
                    r.s32(),
                )
            }
            else -> null
        }

    private fun parseAvatarPropertiesReply(r: WireReader): Incoming.AvatarProperties {
        r.uuid()
        val avatar = r.uuid()
        val image = r.uuid()
        val flImage = r.uuid()
        val partner = r.uuid()
        val about = r.str2()
        val flAbout = r.str1()
        val born = r.str1()
        val url = r.str1()
        val charter = r.bin1()
        val captionIndex = if (charter.size == 1) charter[0].toInt() and BYTE_MASK else null
        val captionText = if (charter.size > 1) charter.decodeToString().trimEnd('\u0000') else null
        return Incoming.AvatarProperties(
            avatar,
            image,
            partner,
            about,
            born,
            url,
            r.u32(),
            flImage,
            flAbout,
            captionIndex,
            captionText,
        )
    }
}
