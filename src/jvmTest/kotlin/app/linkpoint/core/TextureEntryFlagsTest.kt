package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.mock.FaceSpec
import app.linkpoint.core.mock.ObjectPackets
import app.linkpoint.core.mock.ObjectSpec
import app.linkpoint.core.mock.Wire
import app.linkpoint.core.net.Msg
import app.linkpoint.core.net.Received
import app.linkpoint.core.scene.SceneStore
import app.linkpoint.core.scene.TextureEntry
import app.linkpoint.core.scene.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-57: the parse retention the ARC face loop reads — the material
 * byte's bump/shiny, the media byte's media flag/texgen (the media
 * byte was parsed and discarded until this chunk), and the light extra
 * param (0x20).
 */
class TextureEntryFlagsTest {

    private val tex = Uuid(77L, 88L)

    @Test
    fun materialAndMediaBytesAreRetained() {
        val bytes = Wire.textureEntry(
            FaceSpec(textureId = tex, bump = 3, shiny = 2, hasMedia = true, texGen = 1, glow = 0.5f, fullbright = true),
            mapOf(2 to FaceSpec(textureId = tex, bump = 0, shiny = 0, hasMedia = false, texGen = 0)),
        )
        val te = TextureEntry.parse(bytes)!!
        val default = te.face(0)
        assertEquals(tex, default.textureId)
        assertEquals(3, default.bump)
        assertEquals(2, default.shiny)
        assertTrue(default.hasMedia)
        assertEquals(1, default.texGen)
        assertEquals(0.5f, default.glow, 0.01f)
        assertTrue(default.fullbright)
        val face2 = te.face(2)
        assertEquals(0, face2.bump)
        assertEquals(0, face2.shiny)
        assertFalse(face2.hasMedia)
        assertEquals(0, face2.texGen)
    }

    @Test
    fun lightExtraParamSetsHasLight() {
        val scene = SceneStore()
        scene.process(Received(Msg.ObjectUpdate, ObjectPackets.full(ObjectSpec(42, position = Vec3(0f, 0f, 0f), hasLight = true))))
        val lit = scene.get(42)!!
        assertTrue(lit.hasLight)
        scene.process(Received(Msg.ObjectUpdate, ObjectPackets.full(ObjectSpec(43, position = Vec3(0f, 0f, 0f), hasLight = false))))
        assertFalse(scene.get(43)!!.hasLight)
    }
}
