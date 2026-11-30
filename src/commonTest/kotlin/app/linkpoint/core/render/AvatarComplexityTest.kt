package app.linkpoint.core.render

import app.linkpoint.base.Uuid
import app.linkpoint.core.scene.BakedTexture
import app.linkpoint.core.scene.ParticleParams
import app.linkpoint.core.scene.SculptKind
import app.linkpoint.core.scene.Vec3
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * U-57: the ARC formula, pinned verbatim from the official viewer @
 * cf586871 (llvoavatar.cpp / llvovolume.cpp / llmeshrepository.cpp).
 * Goldens are hand-computed from the formula, not from the code under
 * test — except where noted, where one function's own golden pins the
 * math and the test pins the wiring between functions.
 */
class AvatarComplexityTest {

    private val texA = Uuid(1L, 1L)
    private val texB = Uuid(2L, 2L)

    // ---- MeshCostData ----

    @Test
    fun fromLodSizesAppliesDiscountAndMinimum() {
        val costs = MeshCostData.fromLodSizes(intArrayOf(16000, 32000, 64000, 128000))!!
        assertEquals(976f, costs.estTrisByLOD[0])
        assertEquals(1976f, costs.estTrisByLOD[1])
        assertEquals(3976f, costs.estTrisByLOD[2])
        assertEquals(7976f, costs.estTrisByLOD[3])
    }

    @Test
    fun fromLodSizesFillsMissingLodsFromHigher() {
        val costs = MeshCostData.fromLodSizes(intArrayOf(16000, 0, 0, 128000))!!
        assertEquals(976f, costs.estTrisByLOD[0])
        assertEquals(7976f, costs.estTrisByLOD[1])
        assertEquals(7976f, costs.estTrisByLOD[2])
        assertEquals(7976f, costs.estTrisByLOD[3])
    }

    @Test
    fun fromLodSizesNullWithoutHighLod() {
        assertNull(MeshCostData.fromLodSizes(intArrayOf(16000, 32000, 64000, 0)))
        assertNull(MeshCostData.fromLodSizes(intArrayOf(0, 0, 0, 0)))
    }

    @Test
    fun radiusWeightedTrisIsFlatForEqualLods() {
        val costs = MeshCostData(floatArrayOf(100f, 100f, 100f, 100f))
        assertEquals(100f, costs.radiusWeightedTris(1f), 0.01f)
        assertEquals(100f, costs.radiusWeightedTris(100f), 0.01f)
    }

    @Test
    fun radiusWeightedTrisGolden() {
        // Hand-computed from the viewer's area weights at radius 1:
        // dlowest 33.33, dlow 16.67, dmid 4.17; areas 54.54 / 818.12 /
        // 2618.0 / 99453.34 of 102944 total; tris lowest..high
        // 1000/800/600/400 -> ~991.4.
        val costs = MeshCostData(floatArrayOf(1000f, 800f, 600f, 400f))
        assertEquals(991.4f, costs.radiusWeightedTris(1f), 1.0f)
    }

    @Test
    fun estTrisForStreamingCostGolden() {
        // charged 400; i=2: allowed 200, excess 400 -> 800; i=1:
        // allowed 100, excess 700 -> 1500; i=0: allowed 64 (floor),
        // excess 936 -> 2436.
        val costs = MeshCostData(floatArrayOf(1000f, 800f, 600f, 400f))
        assertEquals(2436f, costs.estTrisForStreamingCost(), 0.01f)
    }

    // ---- textureCost ----

    @Test
    fun textureCostFormula() {
        assertEquals(320, textureCost(texA, 256, 256))
        assertEquals(384, textureCost(texA, 512, 512))
        assertEquals(280, textureCost(texA, 128, 64))
        assertEquals(256, textureCost(texA, 0, 0))
    }

    @Test
    fun textureCostAlphaGradHardcodes320() {
        assertEquals(320, textureCost(IMG_ALPHA_GRAD_ID, 4, 256))
        assertEquals(320, textureCost(IMG_ALPHA_GRAD_2D_ID, 256, 256))
        assertEquals(320, textureCost(IMG_ALPHA_GRAD_ID, 0, 0))
    }

    // ---- volumeRenderCost ----

    private fun plainPrim(
        scale: Vec3 = Vec3(1f, 1f, 1f),
        faces: List<VolumeFace> = emptyList(),
        sculptKind: SculptKind = SculptKind.NONE,
        meshCostData: MeshCostData? = null,
        meshKnown: Boolean = true,
        isRiggedMesh: Boolean = false,
        isAnimatedObject: Boolean = false,
        isAnimatedObjectRoot: Boolean = false,
        isFlexible: Boolean = false,
        particles: ParticleParams? = null,
        producesLight: Boolean = false,
    ) = VolumeCostInputs(
        scale = scale, sculptKind = sculptKind, meshCostData = meshCostData, meshKnown = meshKnown,
        isRiggedMesh = isRiggedMesh, isAnimatedObject = isAnimatedObject,
        isAnimatedObjectRoot = isAnimatedObjectRoot, isFlexible = isFlexible,
        particles = particles, producesLight = producesLight, faces = faces,
    )

    @Test
    fun plainPrimCostsFourTriangles() {
        // No cost data -> 4 triangles -> shame max(5*4, 2) = 20.
        assertEquals(20, volumeRenderCost(plainPrim(), LinkedHashSet()))
    }

    @Test
    fun multipliersApplyInViewerOrder() {
        val glow = VolumeFace(texA, glow = 1f)
        assertEquals(30, volumeRenderCost(plainPrim(faces = listOf(glow)), LinkedHashSet()))
        val bumpShiny = VolumeFace(texA, bump = 1, shiny = 2)
        assertEquals(40, volumeRenderCost(plainPrim(faces = listOf(bumpShiny)), LinkedHashSet()))
        val flexi = plainPrim(isFlexible = true)
        assertEquals(100, volumeRenderCost(flexi, LinkedHashSet()))
    }

    @Test
    fun lightAndMediaAdd() {
        assertEquals(520, volumeRenderCost(plainPrim(producesLight = true), LinkedHashSet()))
        val media = VolumeFace(texA, hasMedia = true)
        assertEquals(1520, volumeRenderCost(plainPrim(faces = listOf(media)), LinkedHashSet()))
    }

    @Test
    fun particlesGolden() {
        // burstCount 4 * ceil(partMaxAge 3 / burstRate 0.1) = 120
        // particles, part size (0.5 + 0.5) / 2 = 0.5 -> +60 on the 20 base.
        val params = particleParams(burstPartCount = 4, partMaxAge = 3f, burstRate = 0.1f)
        assertEquals(80, volumeRenderCost(plainPrim(particles = params), LinkedHashSet()))
    }

    @Test
    fun particlesCapAt2048() {
        val params = particleParams(
            burstPartCount = 2048, partMaxAge = 100f, burstRate = 0.01f,
            startScaleX = 1f, startScaleY = 1f, endScaleX = 1f, endScaleY = 1f,
        )
        // 2048 particles * 1.0 + 20 base = 2068.
        assertEquals(2068, volumeRenderCost(plainPrim(particles = params), LinkedHashSet()))
    }

    private fun particleParams(
        burstPartCount: Int,
        partMaxAge: Float,
        burstRate: Float,
        startScaleX: Float = 0.5f,
        startScaleY: Float = 0.5f,
        endScaleX: Float = 0.5f,
        endScaleY: Float = 0.5f,
    ) = ParticleParams(
        partFlags = 0, pattern = 0, maxAge = 0f, startAge = 0f,
        innerAngle = 0f, outerAngle = 0f, burstRate = burstRate, burstRadius = 0f,
        burstSpeedMin = 0f, burstSpeedMax = 0f, burstPartCount = burstPartCount,
        angularVelocity = Vec3.ZERO, partAcceleration = Vec3.ZERO,
        textureId = Uuid.ZERO, targetId = Uuid.ZERO, dataFlags = 0, partMaxAge = partMaxAge,
        startColor = floatArrayOf(1f, 1f, 1f, 1f), endColor = floatArrayOf(1f, 1f, 1f, 1f),
        startScaleX = startScaleX, startScaleY = startScaleY, endScaleX = endScaleX, endScaleY = endScaleY,
    )

    @Test
    fun meshSculptWithoutMeshSizeCostsZero() {
        val inputs = plainPrim(sculptKind = SculptKind.MESH, meshKnown = false)
        assertEquals(0, volumeRenderCost(inputs, LinkedHashSet()))
    }

    @Test
    fun animatedObjectUsesStreamingCostForm() {
        // Streaming tris 2436 -> (1.5 * 0.001 * 2436) / 0.06 = 60.9 ->
        // 60 triangles -> 300, times the weighted-mesh 1.2 (a rigged
        // mesh is weighted whether or not it is animated:
        // llvovolume.cpp:4179 sets weighted_mesh for any rigged mesh
        // with size > 0, and :4313 applies ARC_WEIGHTED_MESH
        // unconditionally) -> 360, plus the animated-root charge
        // (15 / 0.06) * 5 = 1250 -> 1610.
        val costs = MeshCostData(floatArrayOf(1000f, 800f, 600f, 400f))
        val inputs = plainPrim(
            sculptKind = SculptKind.MESH, meshCostData = costs,
            isRiggedMesh = true, isAnimatedObject = true, isAnimatedObjectRoot = true,
        )
        assertEquals(1610, volumeRenderCost(inputs, LinkedHashSet()))
    }

    @Test
    fun meshVolumeUsesRadiusWeightedTris() {
        val costs = MeshCostData(floatArrayOf(1000f, 800f, 600f, 400f))
        val inputs = plainPrim(sculptKind = SculptKind.MESH, meshCostData = costs)
        val radius = Vec3(1f, 1f, 1f).length() * 0.5f
        val expected = maxOf(5 * costs.radiusWeightedTris(radius).toInt(), 2)
        assertEquals(expected, volumeRenderCost(inputs, LinkedHashSet()))
    }

    @Test
    fun sculptTextureJoinsTextureSet() {
        val sculptId = Uuid(9L, 9L)
        val inputs = plainPrim(sculptKind = SculptKind.SCULPT).copy(sculptTextureId = sculptId)
        val textures = LinkedHashSet<Uuid>()
        volumeRenderCost(inputs, textures)
        assertEquals(setOf(sculptId), textures)
    }

    // ---- attachmentCost ----

    @Test
    fun attachmentCostDedupesTexturesAcrossLinkset() {
        val face = VolumeFace(texA)
        val root = plainPrim(faces = listOf(face))
        val child = plainPrim(faces = listOf(face))
        val cost = attachmentCost(root, listOf(child), LinkedHashSet(), textureSizes = { 256 to 256 })
        // 20 + 320 (one 256x256 texture, priced once) + 20 = 360.
        assertEquals(360, cost.cost)
        assertEquals(360f, cost.unclampedTotal)
        assertEquals(20, cost.volumeCost)
        assertEquals(320, cost.textureCost)
        assertEquals(20, cost.childrenCost)
    }

    @Test
    fun attachmentCostClampsPerAttachment() {
        // 700 media faces: 20 + 700*1500 = 1,050,020 volume cost, plus
        // one 256 texture (256) -> 1,050,276 unclamped, clamped to 1e6.
        val faces = List(700) { VolumeFace(texA, hasMedia = true) }
        val cost = attachmentCost(plainPrim(faces = faces), emptyList(), LinkedHashSet(), textureSizes = { null })
        assertEquals(1_000_000, cost.cost)
        assertEquals(1_050_276f, cost.unclampedTotal)
    }

    @Test
    fun animatedObjectRootSurchargeAppliesOnce() {
        val root = plainPrim(isAnimatedObject = true)
        val cost = attachmentCost(root, emptyList(), LinkedHashSet(), textureSizes = { null })
        // 1000 surcharge + 20 volume + 0 textures = 1020.
        assertEquals(1020, cost.cost)
    }

    @Test
    fun hudCostExcludesSurchargeAndIsUnclamped() {
        val root = plainPrim(isAnimatedObject = true)
        val cost = hudAttachmentCost(root, emptyList(), LinkedHashSet()) { null }
        assertEquals(20, cost.objectsCost)
        assertEquals(0, cost.texturesCost)
        assertEquals(0, cost.texturesCount)
        assertEquals(false, cost.riggedMeshOnHud)
    }

    // ---- body parts + total ----

    @Test
    fun bodyPartsCostGolden() {
        val all = BakedTexture.entries.toSet()
        assertEquals(2200, bodyPartsCost(all, wearingSkirt = true))
        assertEquals(2000, bodyPartsCost(all, wearingSkirt = false))
        assertEquals(0, bodyPartsCost(setOf(BakedTexture.BAKED_SKIRT), wearingSkirt = false))
        assertEquals(200, bodyPartsCost(setOf(BakedTexture.BAKED_SKIRT), wearingSkirt = true))
        assertEquals(0, bodyPartsCost(emptySet(), wearingSkirt = true))
    }

    @Test
    fun avatarComplexitySums() {
        assertEquals(2500L, avatarComplexity(2200, listOf(100, 200)))
        assertEquals(0L, avatarComplexity(0, emptyList()))
    }
}
