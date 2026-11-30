package app.linkpoint.core.net

import app.linkpoint.base.Uuid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ObjectAnimation (High 30, U-58): an animesh object's running
 * animations — the same AnimationList shape as AvatarAnimation (High
 * 20), addressed to the object's full id instead of an agent. The
 * session feeds it into the same subject-generic AnimationPlayer.
 * Wire shape from message_template.msg (official viewer develop,
 * the same template AvatarAnimation is read from).
 */
class ObjectAnimationTest {

    private val objectId = Uuid(11L, 22L)
    private val anim = Uuid(55L, 66L)

    @Test
    fun objectAnimationParsesSenderAndList() {
        val body = WireWriter()
            .uuid(objectId)
            .u8(2).uuid(anim).s32(7).uuid(anim).s32(-3)
            .toByteArray()
        val m = Messages.parse(Msg.ObjectAnimation, body)
        assertTrue(m is Incoming.ObjectAnimation, "expected ObjectAnimation, got $m")
        m as Incoming.ObjectAnimation
        assertEquals(objectId, m.objectId)
        assertEquals(listOf(AnimationRef(anim, 7), AnimationRef(anim, -3)), m.animations)
    }

    @Test
    fun objectAnimationParsesEmptyList() {
        val body = WireWriter().uuid(objectId).u8(0).toByteArray()
        val m = Messages.parse(Msg.ObjectAnimation, body) as Incoming.ObjectAnimation
        assertEquals(objectId, m.objectId)
        assertTrue(m.animations.isEmpty())
    }

    @Test
    fun truncatedObjectAnimationIsUnhandled() {
        // A Sender block without its AnimationList count byte.
        val body = WireWriter().uuid(objectId).toByteArray()
        val m = Messages.parse(Msg.ObjectAnimation, body)
        assertTrue(m is Incoming.Unhandled, "expected Unhandled, got $m")
    }

    @Test
    fun objectAnimationIsHigh30() {
        assertEquals(30, Msg.ObjectAnimation)
    }
}
