package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Linden grass, the core's half of the official viewer's LLVOGrass: the
 * species table, the shared blade-distribution tables, and the blade
 * geometry generation. The Filament draw itself (two crossed,
 * alpha-tested quads per blade, batched by species texture) is the
 * shell's half; [GrassScene] hands shells the finished corners.
 *
 * How grass reaches a viewer (established from the message template,
 * the viewer, LibreMetaverse and OpenSimulator, Nov 29, 2026): there
 * is no grass layer in the terrain data. A grass clump is an ordinary
 * object (PCode 95) in ObjectUpdate / ObjectUpdateCompressed whose
 * ObjectData State byte is the species id — LibreMetaverse's AddGrass
 * writes it, OpenSim's LLClientView sends `part.Shape.State`, and the
 * viewer's LLVOGrass::updateSpecies reads it back via
 * getAttachmentState(). The clump's scale sets the patch footprint;
 * the blade size comes from the species, not the object.
 */

/** One grass species: its blade texture and blade size, from the viewer's grass.xml. */
data class GrassSpecies(
    val id: Int,
    val name: String,
    val textureId: Uuid,
    /** Blade width factor (the blade's half-width is 0.25 x this x the blade's wind factor). */
    val bladeSizeX: Float,
    /** Blade height factor (the blade's height is 0.5 x this x the blade's wind factor). */
    val bladeSizeY: Float,
)

/**
 * The species table, transcribed from the official viewer's
 * app_settings/grass.xml (fetched 2026-11-29) — the same file
 * LibreMetaverse generates its Grass enum from. The viewer loads it
 * at startup into LLVOGrass::sSpeciesTable; an object whose species
 * is not in the table gets the table's first entry substituted
 * (LLVOGrass::updateSpecies), which [resolve] mirrors.
 */
object GrassSpeciesTable {
    val all: List<GrassSpecies> = listOf(
        GrassSpecies(0, "Grass 0", Uuid.parse("6c4727b8-ac79-ba44-3b81-f9aa887b47eb")!!, 1.35f, 1.35f),
        GrassSpecies(1, "Grass 1", Uuid.parse("79504bf5-c3ec-0763-6563-d843de66d0a1")!!, 1.0f, 0.66f),
        GrassSpecies(2, "Grass 2", Uuid.parse("6c4727b8-ac79-ba44-3b81-f9aa887b47eb")!!, 1.8f, 1.8f),
        GrassSpecies(3, "Grass 3", Uuid.parse("99bd60a2-3250-efc9-2e39-2fbcadefbecc")!!, 1.0f, 1.0f),
        GrassSpecies(4, "Grass 4", Uuid.parse("7a2b3a4a-53c2-53ac-5716-aac7d743c020")!!, 2.25f, 2.25f),
        GrassSpecies(5, "undergrowth_1", Uuid.parse("8f458549-173b-23ff-d4ff-bfaa5ea2371b")!!, 2.0f, 2.0f),
    )

    private val byId: Map<Int, GrassSpecies> = all.associateBy { it.id }

    /** One past the highest defined species id (the viewer's sMaxGrassSpecies). */
    val maxSpecies: Int = (all.maxOfOrNull { it.id } ?: 0) + 1

    fun isDefined(id: Int): Boolean = id in byId

    /** The species for [id]; an undefined id resolves to the first defined species, as the viewer substitutes. */
    fun resolve(id: Int): GrassSpecies = byId[id] ?: all.first()
}

/**
 * The per-blade distribution tables every grass clump shares
 * (LLVOGrass's file-static exp_x/exp_y/rot_x/rot_y/dz_x/dz_y/w_mod,
 * rolled once in initClass). Offsets are a gaussian (Box-Muller,
 * standard deviation [DISTRIBUTION_SD]) so blades cluster at the
 * clump's centre; rot is the blade's facing; dz leans the blade's
 * top; wMod scales both its width and height and is named for the
 * wind modulation it was originally rolled for.
 *
 * One deliberate divergence from the viewer: it rolls these tables
 * from ll_frand() at process start, so the exact values differ
 * between viewer runs and are not a cross-viewer property. The core
 * rolls them once from a fixed seed ([TABLE_SEED]) so every client
 * of the core — and every test — sees the same field. The formulas,
 * the draw order (u, v, rot, dzX, dzY, wMod per blade) and the
 * distribution are the viewer's.
 */
object GrassBladeTables {
    const val MAX_BLADES = 32
    const val BLADE_BASE = 0.25f
    const val BLADE_HEIGHT = 0.5f
    const val DISTRIBUTION_SD = 0.15f
    const val TABLE_SEED = 0x6A5EED

    val expX = FloatArray(MAX_BLADES)
    val expY = FloatArray(MAX_BLADES)
    val rotX = FloatArray(MAX_BLADES)
    val rotY = FloatArray(MAX_BLADES)
    val dzX = FloatArray(MAX_BLADES)
    val dzY = FloatArray(MAX_BLADES)
    val wMod = FloatArray(MAX_BLADES)

    init {
        val rng = Random(TABLE_SEED)
        for (i in 0 until MAX_BLADES) {
            val u = sqrt(-2.0f * ln(rng.nextFloat()))
            val v = 2.0f * PI.toFloat() * rng.nextFloat()
            expX[i] = u * sin(v) * DISTRIBUTION_SD
            expY[i] = u * cos(v) * DISTRIBUTION_SD
            val rot = rng.nextFloat() * PI.toFloat()
            rotX[i] = sin(rot)
            rotY[i] = cos(rot)
            dzX[i] = rng.nextFloat() * (BLADE_BASE * 0.25f)
            dzY[i] = rng.nextFloat() * (BLADE_BASE * 0.25f)
            wMod[i] = 0.5f + rng.nextFloat()
        }
    }
}

/**
 * One generated blade: a quad in region space, ready for a shell to
 * expand into the viewer's two-sided pair (8 vertices, 12 indices).
 * [bottomPlus] / [topPlus] are the +f edge, [bottomMinus] /
 * [topMinus] the -f edge, where f is the blade's rotated half-width
 * direction. Texture coordinates follow the viewer's assignment:
 * bottomPlus (0, 0), topPlus (0, [GrassGeometry.TOP_V]), bottomMinus
 * (1, 0), topMinus (1, [GrassGeometry.TOP_V]). [normal] shades the
 * front quad; [normalBack] — its x/y negated, z kept — shades the
 * back quad, exactly as LLVOGrass::getGeometry emits them.
 */
data class GrassBlade(
    val bottomPlus: Vec3,
    val topPlus: Vec3,
    val bottomMinus: Vec3,
    val topMinus: Vec3,
    val normal: Vec3,
    val normalBack: Vec3,
)

/** Blade placement and level-of-detail math, at LLVOGrass parity. */
object GrassGeometry {
    /** The v coordinate of a blade's top corners (the viewer's 0.98, leaving the texture's edge row unsampled). */
    const val TOP_V = 0.98f

    /**
     * The viewer's LOD target for a clump (LLVOGrass::updateLOD):
     * trunc((scaleX x scaleY / distance) x 5), clamped to
     * 1..[GrassBladeTables.MAX_BLADES].
     */
    fun bladeCountTarget(scaleX: Float, scaleY: Float, distanceToCamera: Float): Int {
        val raw = (scaleX * scaleY) / distanceToCamera * 5f
        if (raw.isNaN()) return 1
        return minOf(GrassBladeTables.MAX_BLADES, raw.toInt()).coerceAtLeast(1)
    }

    /**
     * One step of the viewer's LOD hysteresis: the live count only
     * moves when the target at least doubles or at most halves it,
     * and then by powers of two — so it can settle one step off the
     * target (a target of 5 settles at 4 from above, 32 from below
     * is reached exactly). A fresh clump starts at
     * [GrassBladeTables.MAX_BLADES].
     */
    fun stepBladeCount(current: Int, target: Int): Int {
        var n = current
        if (target >= (n shl 1)) {
            while (n < target) n = n shl 1
        } else if (target <= (n shr 1)) {
            while (n > target) n = n shr 1
        }
        return n
    }

    /**
     * Generate [count] blades for a clump centred at [origin] (region
     * space) with footprint [scale] and the resolved [species].
     * [heightAt] samples the terrain height at a region x/y — the
     * viewer resolves each base corner against the land, so blades
     * follow slopes. Blade z is absolute (terrain height), not
     * origin-relative.
     *
     * Viewer quirk, kept deliberately: the minus corner's y subtracts
     * xf, not yf (LLVOGrass::getGeometry and lineSegmentIntersect
     * both do this) — blades are very slightly sheared versus the
     * symmetric form, and matching the viewer matters more than the
     * symmetry.
     *
     * Wind: LLVOGrass carries bend/velocity fields, but at this
     * viewer pin getGeometry applies no wind displacement to the
     * vertices, so none is applied here.
     */
    fun generate(origin: Vec3, scale: Vec3, species: GrassSpecies, heightAt: (Float, Float) -> Float, count: Int): List<GrassBlade> {
        val n = count.coerceIn(0, GrassBladeTables.MAX_BLADES)
        val out = ArrayList<GrassBlade>(n)
        for (i in 0 until n) {
            val x = GrassBladeTables.expX[i] * scale.x
            val y = GrassBladeTables.expY[i] * scale.y
            val xf = GrassBladeTables.rotX[i] * GrassBladeTables.BLADE_BASE * species.bladeSizeX * GrassBladeTables.wMod[i]
            val yf = GrassBladeTables.rotY[i] * GrassBladeTables.BLADE_BASE * species.bladeSizeX * GrassBladeTables.wMod[i]
            val dzx = GrassBladeTables.dzX[i]
            val dzy = GrassBladeTables.dzY[i]
            val bladeHeight = GrassBladeTables.BLADE_HEIGHT * species.bladeSizeY * GrassBladeTables.wMod[i]

            val ax = origin.x + x + xf
            val ay = origin.y + y + yf
            val a = Vec3(ax, ay, heightAt(ax, ay))
            val b = Vec3(a.x + dzx, a.y + dzy, a.z + bladeHeight)
            val cx = origin.x + x - xf
            val cy = origin.y + y - xf // viewer quirk: xf, not yf (see KDoc)
            val c = Vec3(cx, cy, heightAt(cx, cy))
            val d = Vec3(c.x + dzx, c.y + dzy, c.z + bladeHeight)

            val cross = (a - b).cross(b - c)
            val normal = Vec3(cross.x, cross.y, 0.75f).normalized()
            out += GrassBlade(a, b, c, d, normal, Vec3(-normal.x, -normal.y, normal.z))
        }
        return out
    }
}
