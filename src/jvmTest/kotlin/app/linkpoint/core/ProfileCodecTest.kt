package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.net.Incoming
import app.linkpoint.core.net.Messages
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.WireReader
import app.linkpoint.core.net.WireWriter
import app.linkpoint.core.profile.ProfileFlags
import app.linkpoint.core.profile.ProfileProtocol
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-26 wire shapes: the profile family's replies parse field for
 * field against message_template.msg, the request builders put the
 * template's bytes on the wire (GenericMessage method calls carry
 * their ids as NUL-terminated strings, as both references encode
 * them), and the AgentProfile capability's LLSD answer parses the
 * way the official viewer's coroutine reads it.
 */
class ProfileCodecTest {

    private val agent = Uuid(11L, 22L)
    private val sessionId = Uuid(33L, 44L)
    private val target = Uuid(55L, 66L)
    private val image = Uuid(77L, 88L)
    private val flImage = Uuid(99L, 111L)
    private val partner = Uuid(222L, 333L)

    @Test fun propertiesReplyCarriesEveryField() {
        val body = WireWriter().uuid(agent).uuid(target)
            .uuid(image).uuid(flImage).uuid(partner)
            .str2("Second life about").str1("First life about").str1("3/14/2007").str1("https://example.org/p")
            .bin1(byteArrayOf(3)).u32(ProfileFlags.ALLOW_PUBLISH or ProfileFlags.IDENTIFIED or ProfileFlags.ONLINE)
            .toByteArray()
        val m = Messages.parse(Msg.AvatarPropertiesReply, body) as Incoming.AvatarProperties
        assertEquals(target, m.avatarId)
        assertEquals(image, m.imageId)
        assertEquals(flImage, m.flImageId)
        assertEquals(partner, m.partnerId)
        assertEquals("Second life about", m.aboutText)
        assertEquals("First life about", m.flAboutText)
        assertEquals("3/14/2007", m.bornOn)
        assertEquals("https://example.org/p", m.profileUrl)
        assertEquals(3, m.captionIndex)
        assertNull(m.captionText)
        assertEquals(0x15L, m.flags)
    }

    @Test fun propertiesReplyCharterMemberAsText() {
        val body = WireWriter().uuid(agent).uuid(target)
            .uuid(image).uuid(flImage).uuid(Uuid.ZERO)
            .str2("").str1("").str1("").str1("")
            .bin1("Linden Lab Employee".encodeToByteArray() + 0).u32(0)
            .toByteArray()
        val m = Messages.parse(Msg.AvatarPropertiesReply, body) as Incoming.AvatarProperties
        assertNull(m.captionIndex)
        assertEquals("Linden Lab Employee", m.captionText)
    }

    @Test fun interestsReplyParses() {
        val body = WireWriter().uuid(agent).uuid(target)
            .u32(0x2A).str1("Building, scripting").u32(0x11).str1("LSL").str1("English, Deutsch")
            .toByteArray()
        val m = Messages.parse(Msg.AvatarInterestsReply, body) as Incoming.AvatarInterests
        assertEquals(target, m.avatarId)
        assertEquals(0x2AL, m.wantToMask)
        assertEquals("Building, scripting", m.wantToText)
        assertEquals(0x11L, m.skillsMask)
        assertEquals("LSL", m.skillsText)
        assertEquals("English, Deutsch", m.languagesText)
    }

    @Test fun groupsReplyParses() {
        val g1 = Uuid(1000L, 2000L); val g2 = Uuid(3000L, 4000L); val badge = Uuid(5000L, 6000L)
        val body = WireWriter().uuid(agent).uuid(target).u8(2)
            .u64(0x1122334455667788L).bool(true).str1("Founder").uuid(g1).str1("Builders").uuid(badge)
            .u64(0L).bool(false).str1("").uuid(g2).str1("Quiet Club").uuid(Uuid.ZERO)
            .bool(true)
            .toByteArray()
        val m = Messages.parse(Msg.AvatarGroupsReply, body) as Incoming.AvatarGroups
        assertEquals(target, m.avatarId)
        assertEquals(2, m.groups.size)
        assertEquals(0x1122334455667788L, m.groups[0].groupPowers)
        assertTrue(m.groups[0].acceptNotices)
        assertEquals("Founder", m.groups[0].groupTitle)
        assertEquals(g1, m.groups[0].groupId)
        assertEquals("Builders", m.groups[0].groupName)
        assertEquals(badge, m.groups[0].groupInsigniaId)
        assertEquals(g2, m.groups[1].groupId)
        assertTrue(m.listInProfile)
    }

    @Test fun picksReplyParses() {
        val p1 = Uuid(10L, 20L); val p2 = Uuid(30L, 40L)
        val body = WireWriter().uuid(agent).uuid(target).u8(2)
            .uuid(p1).str1("Home").uuid(p2).str1("The Workshop").toByteArray()
        val m = Messages.parse(Msg.AvatarPicksReply, body) as Incoming.AvatarPicks
        assertEquals(target, m.targetId)
        assertEquals(listOf(p1, p2), m.picks.map { it.pickId })
        assertEquals(listOf("Home", "The Workshop"), m.picks.map { it.pickName })
    }

    @Test fun pickInfoReplyParsesWithGlobalPosition() {
        val pick = Uuid(10L, 20L); val parcel = Uuid(30L, 40L); val snap = Uuid(50L, 60L)
        val body = WireWriter().uuid(agent)
            .uuid(pick).uuid(target).bool(true).uuid(parcel).str1("Home").str2("Where I live")
            .uuid(snap).str1("Some Resident").str1("Home Base").str1("Linkpoint Test")
            .vec3d(256000.5, 255999.25, 42.75).s32(7).bool(true)
            .toByteArray()
        val m = Messages.parse(Msg.PickInfoReply, body) as Incoming.PickInfo
        assertEquals(pick, m.pickId)
        assertEquals(target, m.creatorId)
        assertTrue(m.topPick)
        assertEquals(parcel, m.parcelId)
        assertEquals("Home", m.name)
        assertEquals("Where I live", m.desc)
        assertEquals(snap, m.snapshotId)
        assertEquals("Some Resident", m.userName)
        assertEquals("Home Base", m.originalName)
        assertEquals("Linkpoint Test", m.simName)
        assertEquals(256000.5, m.posGlobal[0], 0.0)
        assertEquals(255999.25, m.posGlobal[1], 0.0)
        assertEquals(42.75, m.posGlobal[2], 0.0)
        assertEquals(7, m.sortOrder)
        assertTrue(m.enabled)
    }

    @Test fun notesReplyParses() {
        val body = WireWriter().uuid(agent).uuid(target).str2("Met at the workshop.").toByteArray()
        val m = Messages.parse(Msg.AvatarNotesReply, body) as Incoming.AvatarNotes
        assertEquals(target, m.targetId)
        assertEquals("Met at the workshop.", m.notes)
    }

    @Test fun classifiedsReplyParses() {
        val c1 = Uuid(10L, 20L)
        val body = WireWriter().uuid(agent).uuid(target).u8(1).uuid(c1).str1("Shop rental").toByteArray()
        val m = Messages.parse(Msg.AvatarClassifiedReply, body) as Incoming.AvatarClassifieds
        assertEquals(target, m.targetId)
        assertEquals(listOf(c1), m.classifieds.map { it.classifiedId })
        assertEquals("Shop rental", m.classifieds[0].name)
    }

    @Test fun classifiedInfoReplyParses() {
        val cid = Uuid(10L, 20L); val parcel = Uuid(30L, 40L); val snap = Uuid(50L, 60L)
        val body = WireWriter().uuid(agent)
            .uuid(cid).uuid(target).u32(1700000000L).u32(1700604800L).u32(9L)
            .str1("Shop rental").str2("A fine shop").uuid(parcel).u32(1L).uuid(snap)
            .str1("Linkpoint Test").vec3d(256128.0, 256128.0, 30.0).str1("Main Parcel")
            .u8(2).s32(50)
            .toByteArray()
        val m = Messages.parse(Msg.ClassifiedInfoReply, body) as Incoming.ClassifiedInfo
        assertEquals(cid, m.classifiedId)
        assertEquals(target, m.creatorId)
        assertEquals(1700000000L, m.creationDate)
        assertEquals(1700604800L, m.expirationDate)
        assertEquals(9L, m.category)
        assertEquals("Shop rental", m.name)
        assertEquals("A fine shop", m.desc)
        assertEquals(parcel, m.parcelId)
        assertEquals(1L, m.parentEstate)
        assertEquals(snap, m.snapshotId)
        assertEquals("Linkpoint Test", m.simName)
        assertEquals(256128.0, m.posGlobal[0], 0.0)
        assertEquals("Main Parcel", m.parcelName)
        assertEquals(2, m.classifiedFlags)
        assertEquals(50, m.priceForListing)
    }

    @Test fun picksRequestIsTheViewersGenericMessage() {
        val out = Messages.avatarPicksRequest(agent, sessionId, target)
        assertEquals(Msg.GenericMessage, out.id)
        val m = Messages.parse(Msg.GenericMessage, out.body) as Incoming.GenericMessage
        assertEquals("avatarpicksrequest", m.method)
        assertEquals(1, m.parameters.size)
        assertEquals(target.toString(), m.parameters[0].decodeToString().trimEnd('\u0000'))
        // The parameter carries its NUL terminator, as both references encode it.
        assertEquals(target.toString().length + 1, m.parameters[0].size)
    }

    @Test fun pickInfoRequestCarriesCreatorThenPick() {
        val pick = Uuid(10L, 20L)
        val out = Messages.pickInfoRequest(agent, sessionId, target, pick)
        val m = Messages.parse(Msg.GenericMessage, out.body) as Incoming.GenericMessage
        assertEquals("pickinforequest", m.method)
        assertEquals(2, m.parameters.size)
        assertEquals(target.toString(), m.parameters[0].decodeToString().trimEnd('\u0000'))
        assertEquals(pick.toString(), m.parameters[1].decodeToString().trimEnd('\u0000'))
    }

    @Test fun notesAndClassifiedsRequestsAreTheViewersGenericMessages() {
        val notes = Messages.parse(Msg.GenericMessage, Messages.avatarNotesRequest(agent, sessionId, target).body) as Incoming.GenericMessage
        assertEquals("avatarnotesrequest", notes.method)
        assertEquals(target.toString(), notes.parameters[0].decodeToString().trimEnd('\u0000'))
        val classifieds = Messages.parse(Msg.GenericMessage, Messages.avatarClassifiedsRequest(agent, sessionId, target).body) as Incoming.GenericMessage
        assertEquals("avatarclassifiedsrequest", classifieds.method)
        assertEquals(target.toString(), classifieds.parameters[0].decodeToString().trimEnd('\u0000'))
    }

    @Test fun notesUpdateBytes() {
        val out = Messages.avatarNotesUpdate(agent, sessionId, target, "A note.")
        assertEquals(Msg.AvatarNotesUpdate, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(sessionId, r.uuid())
        assertEquals(target, r.uuid())
        assertEquals("A note.", r.str2())
    }

    @Test fun classifiedInfoRequestBytes() {
        val cid = Uuid(10L, 20L)
        val out = Messages.classifiedInfoRequest(agent, sessionId, cid)
        assertEquals(Msg.ClassifiedInfoRequest, out.id)
        val r = WireReader(out.body)
        assertEquals(agent, r.uuid()); assertEquals(sessionId, r.uuid())
        assertEquals(cid, r.uuid())
    }

    @Test fun agentProfileCapAnswerParses() {
        val group = Uuid(1000L, 2000L); val badge = Uuid(5000L, 6000L); val pick = Uuid(10L, 20L)
        val xml = """
            <llsd><map>
            <key>id</key><uuid>$target</uuid>
            <key>sl_image_id</key><uuid>$image</uuid>
            <key>fl_image_id</key><uuid>$flImage</uuid>
            <key>partner_id</key><uuid>$partner</uuid>
            <key>sl_about_text</key><string>Second life about</string>
            <key>fl_about_text</key><string>First life about</string>
            <key>member_since</key><date>2007-03-14T00:00:00Z</date>
            <key>customer_type</key><string>Premium</string>
            <key>notes</key><string>Cap notes</string>
            <key>online</key><boolean>true</boolean>
            <key>allow_publish</key><boolean>true</boolean>
            <key>identified</key><boolean>false</boolean>
            <key>transacted</key><boolean>true</boolean>
            <key>charter_member</key><integer>2</integer>
            <key>groups</key><array><map>
              <key>id</key><uuid>$group</uuid><key>name</key><string>Builders</string><key>image_id</key><uuid>$badge</uuid>
            </map></array>
            <key>picks</key><array><map>
              <key>id</key><uuid>$pick</uuid><key>name</key><string>Home</string>
            </map></array>
            </map></llsd>
        """.trimIndent()
        val parsed = ProfileProtocol.parseAgentProfile(Llsd.parseXml(xml.encodeToByteArray()), target)!!
        val props = parsed.properties!!
        assertEquals(image, props.imageId)
        assertEquals(flImage, props.flImageId)
        assertEquals(partner, props.partnerId)
        assertEquals("Second life about", props.about)
        assertEquals("First life about", props.flAbout)
        assertEquals("2007-03-14", props.bornOn)
        assertEquals(ProfileFlags.ONLINE or ProfileFlags.ALLOW_PUBLISH or ProfileFlags.TRANSACTED, props.flags)
        assertEquals(2, props.captionIndex)
        assertNull(props.captionText)
        assertEquals(1, parsed.groups!!.size)
        assertEquals(group, parsed.groups!![0].groupId)
        assertEquals("Builders", parsed.groups!![0].groupName)
        assertEquals(badge, parsed.groups!![0].groupInsigniaId)
        assertEquals(listOf(pick), parsed.picks!!.map { it.id })
        assertEquals("Cap notes", parsed.notes)
        assertNull(parsed.interests)
        assertNull(parsed.classifieds)
    }

    @Test fun agentProfileCapAnswerRejectsAnotherAvatarsRecord() {
        val xml = "<llsd><map><key>id</key><uuid>$partner</uuid></map></llsd>"
        assertNull(ProfileProtocol.parseAgentProfile(Llsd.parseXml(xml.encodeToByteArray()), target))
    }
}
