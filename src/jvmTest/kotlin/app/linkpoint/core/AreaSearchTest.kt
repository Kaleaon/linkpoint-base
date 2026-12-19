package app.linkpoint.core

import app.linkpoint.base.Uuid
import app.linkpoint.core.scene.AreaQuery
import app.linkpoint.core.scene.AssetBlacklist
import app.linkpoint.core.scene.DerenderStore
import app.linkpoint.core.scene.FaceAppearance
import app.linkpoint.core.scene.ObjectProperties
import app.linkpoint.core.scene.ObjectPropertiesStore
import app.linkpoint.core.scene.PCode
import app.linkpoint.core.scene.SculptInfo
import app.linkpoint.core.scene.SimObject
import app.linkpoint.core.scene.TextureEntry
import app.linkpoint.core.scene.Vec3
import app.linkpoint.core.scene.candidateAssets
import app.linkpoint.core.scene.isAreaCandidate
import app.linkpoint.core.scene.searchArea
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * U-51 Area Search, pure half: the query over a snapshot joined
 * to the properties store (name/owner/description/distance,
 * roots/children, avatars, attachments), the temporary derender
 * set, the permanent asset blacklist and its persisted form, and
 * the per-object asset candidates. Firestorm behaviour pinned
 * from its source (fsareasearch.cpp, fetched 2026-11-30):
 * avatars are not searchable objects, roots are the default,
 * distance runs min/max, and the blacklist is keyed by asset.
 */
class AreaSearchTest {
    private val ownerA = Uuid(11L, 22L)
    private val ownerB = Uuid(33L, 44L)
    private val boxId = Uuid(55L, 66L)
    private val childId = Uuid(77L, 88L)
    private val signId = Uuid(99L, 111L)
    private val avatarId = Uuid(121L, 131L)
    private val meshId = Uuid(141L, 151L)
    private val texId = Uuid(161L, 171L)
    private val matId = Uuid(181L, 191L)

    private fun props(
        fullId: Uuid,
        ownerId: Uuid,
        name: String,
        description: String,
    ) = ObjectProperties(
        fullId = fullId,
        ownerId = ownerId,
        groupId = Uuid.ZERO,
        baseMask = 0x7FFFFFFFL,
        ownerMask = 0x7FFFFFFFL,
        groupMask = 0,
        everyoneMask = 0,
        nextOwnerMask = 0,
        ownershipCost = 0,
        saleType = 0,
        salePrice = 0,
        category = 0,
        lastOwnerId = Uuid.ZERO,
        name = name,
        description = description,
    )

    private fun store(vararg p: ObjectProperties): ObjectPropertiesStore {
        val s = ObjectPropertiesStore()
        p.forEach { s.put(it) }
        return s
    }

    private fun obj(
        localId: Long,
        fullId: Uuid,
        position: Vec3 = Vec3.ZERO,
        parentId: Long = 0,
        pcode: Int = PCode.PRIM,
    ) = SimObject(localId = localId, fullId = fullId, parentId = parentId, pcode = pcode, position = position)

    private val box = obj(1, boxId, Vec3(10f, 0f, 0f))
    private val child = obj(2, childId, Vec3(1f, 0f, 0f), parentId = 1)
    private val sign = obj(3, signId, Vec3(0f, 30f, 0f))
    private val avatar = obj(4, avatarId, Vec3(0f, 0f, 0f), pcode = PCode.AVATAR)
    private val all = listOf(box, child, sign, avatar)

    private val properties =
        store(
            props(boxId, ownerA, "Wooden Box", "A plain box"),
            props(childId, ownerA, "Box Lid", "The lid"),
            props(signId, ownerB, "Grief Sign", "A sign worth hiding"),
        )

    private fun names(id: Uuid): String? =
        when (id) {
            ownerA -> "Alice Resident"
            ownerB -> "Bob Resident"
            else -> null
        }

    @Test fun nameSubstringMatchesCaseInsensitively() {
        val hits = searchArea(all, properties, Vec3.ZERO, AreaQuery(name = "BOX"), ownerNameOf = ::names)
        assertEquals(listOf(boxId), hits.map { it.obj.fullId })
        assertEquals("Wooden Box", hits[0].properties?.name)
    }

    @Test fun objectWithoutPropertiesCannotMatchANameFilter() {
        // An object the sim never answered for is invisible to a
        // name search — the filter cannot verify it — rather than
        // showing up unnamed.
        val unknown = obj(5, Uuid(201L, 211L), Vec3(5f, 0f, 0f))
        val hits = searchArea(all + unknown, properties, Vec3.ZERO, AreaQuery(name = "box"))
        assertEquals(listOf(boxId), hits.map { it.obj.fullId })
    }

    @Test fun blankSearchReturnsRootsWithNullProperties() {
        val hits = searchArea(all, ObjectPropertiesStore(), Vec3.ZERO, AreaQuery())
        assertEquals(listOf(boxId, signId), hits.map { it.obj.fullId })
        assertTrue(hits.all { it.properties == null })
    }

    @Test fun ownerIdIsExactAndOwnerNameIsASubstring() {
        assertEquals(
            listOf(boxId),
            searchArea(all, properties, Vec3.ZERO, AreaQuery(ownerId = ownerA)).map { it.obj.fullId },
        )
        assertEquals(
            listOf(signId),
            searchArea(
                all,
                properties,
                Vec3.ZERO,
                AreaQuery(ownerName = "bob"),
                ownerNameOf = ::names,
            ).map { it.obj.fullId },
        )
        assertEquals(
            emptyList<Uuid>(),
            searchArea(all, properties, Vec3.ZERO, AreaQuery(ownerName = "carol"), ownerNameOf = ::names).mapNotNull {
                it.obj.fullId
            },
        )
    }

    @Test fun descriptionSubstringFilters() {
        val hits = searchArea(all, properties, Vec3.ZERO, AreaQuery(description = "HIDING"))
        assertEquals(listOf(signId), hits.map { it.obj.fullId })
    }

    @Test fun distanceBoundsUseWorldPositions() {
        // The child sits 1 m from its parent at (10,0,0): its
        // world position is (11,0,0), not its local (1,0,0).
        val worldOf: (SimObject) -> Vec3? = { o -> if (o == child) Vec3(11f, 0f, 0f) else o.position }
        val hits =
            searchArea(
                all,
                properties,
                Vec3.ZERO,
                AreaQuery(maxDistance = 10.5f, rootOnly = false),
                worldPositionOf = worldOf,
            )
        assertEquals(listOf(boxId), hits.map { it.obj.fullId })
        assertEquals(10f, hits[0].distance!!, 1e-6f)
        val near =
            searchArea(
                all,
                properties,
                Vec3.ZERO,
                AreaQuery(minDistance = 10.5f, rootOnly = false),
                worldPositionOf = worldOf,
            )
        assertEquals(listOf(childId, signId), near.map { it.obj.fullId })
    }

    @Test fun unknownDistanceDropsOnlyWhenADistanceBoundIsSet() {
        val far = obj(6, Uuid(221L, 231L), Vec3(100f, 0f, 0f))
        val hits = searchArea(listOf(far), properties, null, AreaQuery())
        assertEquals(1, hits.size)
        assertNull(hits[0].distance)
        assertTrue(searchArea(listOf(far), properties, null, AreaQuery(maxDistance = 10f)).isEmpty())
    }

    @Test fun rootOnlyDefaultExcludesChildrenAndAttachments() {
        assertEquals(listOf(boxId, signId), searchArea(all, properties, Vec3.ZERO, AreaQuery()).map { it.obj.fullId })
        assertEquals(
            listOf(boxId, childId, signId),
            searchArea(all, properties, Vec3.ZERO, AreaQuery(rootOnly = false)).map { it.obj.fullId },
        )
        val attached = obj(7, Uuid(241L, 251L), Vec3.ZERO, parentId = 4)
        assertTrue(
            searchArea(
                listOf(attached),
                properties,
                Vec3.ZERO,
                AreaQuery(rootOnly = false),
                isAttachment = { it == attached },
            ).isEmpty(),
        )
        assertEquals(
            listOf(attached.fullId),
            searchArea(
                listOf(attached),
                properties,
                Vec3.ZERO,
                AreaQuery(rootOnly = false, includeAttachments = true),
                isAttachment = { it == attached },
            ).map { it.obj.fullId },
        )
    }

    @Test fun avatarsAreExcludedUnlessIncluded() {
        assertTrue(searchArea(all, properties, Vec3.ZERO, AreaQuery()).none { it.obj.isAvatar })
        val hits = searchArea(all, properties, Vec3.ZERO, AreaQuery(includeAvatars = true))
        assertEquals(listOf(boxId, signId, avatarId), hits.map { it.obj.fullId })
        assertNull(hits.first { it.obj.isAvatar }.properties)
        assertTrue(isAreaCandidate(avatar, AreaQuery(includeAvatars = true)))
        assertFalse(isAreaCandidate(avatar, AreaQuery()))
    }

    @Test fun hitsCarryDistanceAndOwnerName() {
        val hits = searchArea(all, properties, Vec3.ZERO, AreaQuery(name = "sign"), ownerNameOf = ::names)
        assertEquals(1, hits.size)
        assertEquals(30f, hits[0].distance!!, 1e-6f)
        assertEquals("Bob Resident", hits[0].ownerName)
    }

    @Test fun derenderStoreIsASessionSet() {
        val store = DerenderStore()
        assertFalse(store.isDerendered(boxId))
        store.derender(boxId)
        assertTrue(store.isDerendered(boxId))
        assertEquals(listOf(boxId), store.snapshot())
        store.underender(boxId)
        assertFalse(store.isDerendered(boxId))
        store.derender(boxId)
        store.clear()
        assertFalse(store.isDerendered(boxId))
    }

    @Test fun blacklistSerializesAndReadsBack() {
        val list = AssetBlacklist()
        list.add(meshId)
        list.add(texId)
        val text = list.serialize()
        assertTrue(text.startsWith("# linkpoint-asset-blacklist v1\n"))
        val back = AssetBlacklist.deserialize(text)
        assertTrue(back.isBlacklisted(meshId))
        assertTrue(back.isBlacklisted(texId))
        assertEquals(setOf(meshId, texId), back.snapshot().toSet())
        back.remove(meshId)
        assertFalse(back.isBlacklisted(meshId))
    }

    @Test fun blacklistDeserializeIsTolerant() {
        val text =
            """
            # linkpoint-asset-blacklist v1

            # a comment
            $meshId
            not-a-uuid
            $texId
            """.trimIndent()
        val back = AssetBlacklist.deserialize(text)
        assertEquals(setOf(meshId, texId), back.snapshot().toSet())
        // A foreign file (Firestorm's LLSD-XML, whose lines are not
        // bare UUIDs) yields an empty set, not an error.
        assertTrue(AssetBlacklist.deserialize("<llsd><map></map></llsd>").snapshot().isEmpty())
        assertTrue(AssetBlacklist.deserialize("").snapshot().isEmpty())
    }

    @Test fun candidateAssetsAreSculptThenTexturesThenMaterials() {
        val texFace = FaceAppearance(texId, floatArrayOf(1f, 1f, 1f, 1f), 1f, 1f, 0f)
        val blankFace =
            FaceAppearance(
                FaceAppearance.BLANK_ID,
                floatArrayOf(1f, 1f, 1f, 1f),
                1f,
                1f,
                0f,
            )
        val entry = TextureEntry(texFace, mapOf(1 to texFace, 2 to blankFace))
        val o =
            SimObject(
                localId = 9,
                fullId = boxId,
                sculpt = SculptInfo(meshId, 5),
                textures = entry,
                materialIds = mapOf(0 to matId, 1 to texId),
            )
        // Sculpt first, then the texture (deduped across default +
        // face 1 + the material map), then the material; the blank
        // white texture never appears.
        assertEquals(listOf(meshId, texId, matId), candidateAssets(o))
        // No assets at all: an empty list, never a null id.
        assertEquals(emptyList<Uuid>(), candidateAssets(obj(10, Uuid(261L, 271L))))
        // A null texture id is not a candidate either.
        val nullTex = SimObject(localId = 11, fullId = signId, textures = TextureEntry(blankFace, emptyMap()))
        assertEquals(emptyList<Uuid>(), candidateAssets(nullTex))
    }
}
