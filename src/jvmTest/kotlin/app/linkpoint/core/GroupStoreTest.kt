package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.groups.GroupCapsProtocol
import app.linkpoint.core.groups.GroupStore
import app.linkpoint.core.groups.groupInfosFromEvent
import app.linkpoint.core.groups.groupNoticeFromIm
import app.linkpoint.core.model.GroupNotice
import app.linkpoint.core.model.GroupProfile
import app.linkpoint.core.net.GroupTitleEntry
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.WireWriter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-14 group state: the caps-event feed conversion (including the empty-list
 * replacement the old session guard dropped), the notice store fed by both
 * the list path and the IM path, the chatterbox event bodies, and the
 * GroupMemberData capability response shape.
 */
class GroupStoreTest {

    private val agent = Uuid(101L, 202L)
    private val group = Uuid(505L, 606L)
    private val other = Uuid(707L, 808L)
    private val noticeId = Uuid(111L, 222L)

    private fun im(dialog: Int, message: String, bucket: ByteArray = ByteArray(0), from: Uuid = group) =
        Incoming.InstantMessage(
            fromGroup = true, fromAgentId = from, toAgentId = agent, regionId = Uuid.ZERO,
            position = floatArrayOf(0f, 0f, 0f), offline = 1, dialog = dialog, sessionId = noticeId,
            timestamp = 1_700_000_000L, fromName = "Poster Name", message = message, binaryBucket = bucket,
        )

    // ---- the membership feed -------------------------------------------------

    @Test fun eventFeedParsesTheOpenSimShape() {
        val body = mapOf<String, Any?>(
            "GroupData" to listOf(
                mapOf("GroupID" to group, "GroupName" to "Test Group", "AcceptNotices" to true),
            ),
        )
        val list = groupInfosFromEvent(body)
        assertEquals(1, list.size)
        assertEquals(group, list[0].id)
        assertEquals("Test Group", list[0].name)
        assertTrue(list[0].acceptNotices)
        assertEquals(0L, list[0].powers)
        assertNull(list[0].listInProfile)
    }

    @Test fun eventFeedParsesTheExtendedShape() {
        val insignia = Uuid(1212L, 1313L)
        val body = mapOf<String, Any?>(
            "GroupData" to listOf(
                mapOf(
                    "GroupID" to group, "GroupName" to "Test Group", "AcceptNotices" to false,
                    "GroupPowers" to 9L, "GroupInsigniaID" to insignia, "Contribution" to 256,
                ),
            ),
            "NewGroupData" to listOf(mapOf("ListInProfile" to true)),
        )
        val list = groupInfosFromEvent(body)
        assertEquals(1, list.size)
        assertEquals(9L, list[0].powers)
        assertEquals(insignia, list[0].insigniaId)
        assertEquals(256, list[0].contribution)
        assertEquals(true, list[0].listInProfile)
    }

    @Test fun eventFeedEmptyListIsARealAnswer() {
        // The feed-fix semantics: an empty membership set replaces, it is not dropped.
        assertTrue(groupInfosFromEvent(mapOf("GroupData" to emptyList<Any?>())).isEmpty())
        assertTrue(groupInfosFromEvent(emptyMap()).isEmpty())
    }

    // ---- notices ---------------------------------------------------------------

    @Test fun noticeFromImSplitsSubjectAndBody() {
        val n = groupNoticeFromIm(im(32, "Big news|The body of the notice"))!!
        assertEquals(noticeId, n.id)
        assertEquals(group, n.groupId)
        assertEquals("Poster Name", n.fromName)
        assertEquals("Big news", n.subject)
        assertEquals("The body of the notice", n.body)
        assertEquals(1_700_000_000L, n.timestampSec)
        assertNull(n.attachment)
    }

    @Test fun noticeFromImReadsTheAttachmentBucket() {
        val groupBytes = WireWriter().uuid(group).toByteArray()
        val bucket = ByteArray(19 + 8)
        bucket[0] = 1 // has attachment
        bucket[1] = 3 // asset type: landmark
        groupBytes.copyInto(bucket, 2)
        "Landmark".encodeToByteArray().copyInto(bucket, 18)
        val n = groupNoticeFromIm(im(37, "With attachment|See the landmark", bucket))!!
        assertEquals(3, n.attachment!!.assetType)
        assertEquals("Landmark", n.attachment!!.name)
    }

    @Test fun noticeFromImIgnoresOtherDialogs() {
        assertNull(groupNoticeFromIm(im(0, "Subject|Body")))
        assertNull(groupNoticeFromIm(im(7, "Subject|Body")))
        assertNull(groupNoticeFromIm(im(17, "Subject|Body")))
    }

    @Test fun noticeStoreDeduplicatesAcrossPaths() {
        val store = GroupStore()
        val notice = GroupNotice(noticeId, group, "Poster Name", "Subject", "Body", 5L)
        store.applyNotice(notice)
        store.applyNotice(notice.copy(body = "A second copy"))
        assertEquals(1, store.notices.value.size)
        assertEquals("Body", store.notices.value[noticeId]!!.body)
    }

    // ---- chat sessions -----------------------------------------------------------

    @Test fun sessionStartReplyMarksJoinedAndKeepsTheName() {
        val store = GroupStore()
        val temp = Uuid(3131L, 3232L)
        store.noteSession(temp)
        val body = mapOf<String, Any?>(
            "session_id" to group, "temp_session_id" to temp, "success" to true,
            "session_info" to mapOf("session_name" to "Test Group", "type" to 1, "voice_enabled" to false),
        )
        assertEquals(group, store.applySessionStartReply(body))
        val chat = store.chats.value[group]!!
        assertTrue(chat.joined)
        assertEquals("Test Group", chat.name)
        assertEquals(temp, chat.tempSessionId)
        assertFalse(store.chats.value.containsKey(temp))
    }

    @Test fun sessionStartReplyFailureMarksNotJoined() {
        val store = GroupStore()
        store.noteSession(group)
        val body = mapOf<String, Any?>("session_id" to group, "success" to false, "error" to "no")
        store.applySessionStartReply(body)
        assertFalse(store.chats.value[group]!!.joined)
    }

    @Test fun sessionEventReplyReportsOnlyFailures() {
        val store = GroupStore()
        assertEquals(group, store.applySessionEventReply(mapOf("session_id" to group, "success" to false)))
        assertNull(store.applySessionEventReply(mapOf("session_id" to group, "success" to true)))
        assertNull(store.applySessionEventReply(emptyMap()))
    }

    @Test fun invitationParsesBothFormsAndDeduplicates() {
        val store = GroupStore()
        val imForm = mapOf<String, Any?>(
            "instantmessage" to mapOf(
                "message_params" to mapOf(
                    "from_id" to other, "from_name" to "Inviter Name", "id" to group,
                    "message" to "Join us", "from_group" to true,
                ),
            ),
        )
        val invite = store.applyInvitation(imForm)!!
        assertEquals(group, invite.sessionId)
        assertEquals(other, invite.fromId)
        assertEquals("Inviter Name", invite.fromName)
        assertFalse(invite.voice)
        store.applyInvitation(imForm)
        assertEquals(1, store.invites.value.size)

        val voiceForm = mapOf<String, Any?>(
            "from_id" to other, "from_name" to "Inviter Name", "session_id" to group, "session_name" to "Test Group",
        )
        val voice = store.applyInvitation(voiceForm)!!
        assertTrue(voice.voice)
        store.removeInvite(group)
        assertTrue(store.invites.value.isEmpty())
    }

    // ---- titles --------------------------------------------------------------------

    @Test fun ownTitlesComeFromSelectedChoicesProfilesAndUpdates() {
        val store = GroupStore()
        val roleId = Uuid(909L, 1010L)
        store.applyTitleChoices(
            group,
            listOf(
                app.linkpoint.core.model.GroupTitleChoice("Member", roleId, false),
                app.linkpoint.core.model.GroupTitleChoice("Officer", other, true),
            ),
        )
        assertEquals("Officer", store.ownTitles.value[group])

        store.applyProfile(
            GroupProfile(group, "Test Group", "", true, "Founder", 0L, null, agent, 0, false, 0, 1, 1, false, false, roleId),
        )
        assertEquals("Founder", store.ownTitles.value[group])

        // Updates about other agents do not move our title; ours do.
        store.applyTitlesUpdate(listOf(GroupTitleEntry(other, group, 0L, "Someone Else")), agent)
        assertEquals("Founder", store.ownTitles.value[group])
        store.applyTitlesUpdate(listOf(GroupTitleEntry(agent, group, 0L, "Member")), agent)
        assertEquals("Member", store.ownTitles.value[group])
    }

    // ---- the member-data capability ---------------------------------------------------

    @Test fun memberDataResponseParsesWithDefaults() {
        val response = mapOf<String, Any?>(
            "group_id" to group,
            "member_count" to 2,
            "titles" to listOf("Member", "Officer"),
            "defaults" to mapOf("default_powers" to 4L),
            "members" to mapOf(
                agent.toString() to mapOf(
                    "donated_square_meters" to 256, "owner" to "Y", "last_login" to "2026-01-01", "title" to 1,
                ),
                other.toString() to mapOf(
                    "donated_square_meters" to 0, "owner" to "N", "last_login" to "2026-02-02",
                    "powers" to 9L, "title" to 0,
                ),
            ),
        )
        val (gid, members) = GroupCapsProtocol.parseMemberDataResponse(response)!!
        assertEquals(group, gid)
        assertEquals(2, members.size)
        val mine = members.first { it.id == agent }
        assertEquals(256, mine.contribution)
        assertTrue(mine.isOwner)
        assertEquals(4L, mine.powers) // the defaults, no own entry
        assertEquals("Officer", mine.title)
        val theirs = members.first { it.id == other }
        assertEquals(9L, theirs.powers)
        assertEquals("Member", theirs.title)
        assertFalse(theirs.isOwner)
    }

    @Test fun memberDataResponseRejectsOtherShapes() {
        assertNull(GroupCapsProtocol.parseMemberDataResponse(null))
        assertNull(GroupCapsProtocol.parseMemberDataResponse(mapOf("nope" to 1)))
        assertEquals(
            group to emptyList<app.linkpoint.core.model.GroupMember>(),
            GroupCapsProtocol.parseMemberDataResponse(mapOf("group_id" to group)),
        )
    }

    @Test fun capBodiesMatchTheMirroredShapes() {
        assertEquals(
            mapOf("method" to "accept invitation", "session-id" to group),
            GroupCapsProtocol.acceptInvitationBody(group),
        )
        assertEquals(mapOf("group_id" to group), GroupCapsProtocol.memberDataRequestBody(group))
    }
}
