package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import app.linkpoint.core.concurrent.SynchronizedMap

/**
 * The region's live particle systems, driven from a [SceneStore]: one
 * [ParticleEmitter] per object that carries a particle system, ticked
 * by the shell's frame loop. This is the core's half of the official
 * viewer's LLViewerPartSim — the bookkeeping and the simulation; the
 * actual drawing of the returned [ParticleSprite]s (Filament quads
 * batched by texture + blend pair, ribbon strips chained per source)
 * is the shell's half.
 *
 * Behaviour follows the viewer's source lifecycle:
 * - A system that appears gets a source; a system whose parameters
 *   change keeps its source (and its in-flight particles, which hold
 *   their birth data) with the new parameters — and restarts the
 *   source clock when max age or start age changed, the viewer's
 *   unpackPSS rule.
 * - A source whose object is killed, leaves, or loses its system
 *   stops emitting; its particles live out their own ages at the last
 *   known transform and the source is dropped once the last one dies.
 *   (If the object gains a system again while the old one is still
 *   draining, a fresh source replaces the draining one.)
 * - Emission stops globally at [maxParticles] live sprites — the
 *   viewer's hard cap (LLViewerPartSim::MAX_PART_COUNT) — applied
 *   here at collection; per-source admission is [maxPerSource].
 *
 * The region wind the WIND flag blends toward is sampled through
 * [windAt]; the core has no wind model of its own yet, so the default
 * is still air and WIND particles are unaffected until a shell (or a
 * future core wind field) supplies one.
 */
class ParticleScene(
    var maxParticles: Int = MAX_PARTICLES,
    var maxPerSource: Int = 4096,
) {
    /** Samples the region wind (m/s) at a region position. */
    var windAt: (Vec3) -> Vec3 = { Vec3.ZERO }

    private class Source(
        val emitter: ParticleEmitter,
    ) {
        var origin: Vec3 = Vec3.ZERO
        var rotation: Quat = Quat.IDENTITY
        var target: Vec3? = null
        var orphaned: Boolean = false
        var lastSeenFrame: Long = 0L
    }

    private val sources = SynchronizedMap<Long, Source>()
    private var frameCounter: Long = 0L

    val sourceCount: Int get() = sources.size
    val particleCount: Int get() = sources.valuesSnapshot().sumOf { it.emitter.count }

    fun clear() {
        sources.clear()
    }

    /**
     * Reconcile the sources with [scene] and advance every simulation
     * by [dt] seconds; returns the frame's sprites, in source order.
     */
    fun step(
        dt: Float,
        scene: SceneStore,
    ): List<ParticleSprite> {
        val frame = ++frameCounter
        reconcileActiveSources(scene, frame)
        val snapshot = sources.entriesSnapshot()
        var estimated = 0
        for ((_, src) in snapshot) {
            if (src.lastSeenFrame != frame && !src.orphaned) {
                src.orphaned = true
                src.emitter.stopEmitting()
            }
            estimated += src.emitter.count
        }
        val cap = maxParticles.coerceAtLeast(0)
        val out = ArrayList<ParticleSprite>(estimated.coerceAtMost(cap))
        for ((id, src) in snapshot) {
            src.emitter.step(dt, src.origin, src.rotation, src.target, windAt)
            if (src.orphaned && src.emitter.count == 0) {
                sources.remove(id, src)
                continue
            }
            if (out.size < cap) {
                src.emitter.appendSprites(out, sourceId = id, maxTotal = cap)
            }
        }
        return out
    }

    private fun reconcileActiveSources(
        scene: SceneStore,
        frame: Long,
    ) {
        for (o in scene.withParticles()) {
            val p = o.particles ?: continue
            val wt = scene.worldTransform(o) ?: continue
            val targetPos =
                if (p.targetId == Uuid.ZERO) {
                    null
                } else {
                    scene.findByFullId(p.targetId)?.let { scene.worldTransform(it)?.first }
                }
            upsertSource(o.localId, p, wt, targetPos, frame)
        }
    }

    private fun upsertSource(
        localId: Long,
        p: ParticleParams,
        wt: Pair<Vec3, Quat>,
        targetPos: Vec3?,
        frame: Long,
    ) {
        val cur = sources[localId]
        if (cur == null || cur.orphaned) {
            sources[localId] =
                Source(ParticleEmitter(p, maxLive = maxPerSource)).also {
                    it.origin = wt.first
                    it.rotation = wt.second
                    it.target = targetPos
                    it.lastSeenFrame = frame
                }
            return
        }
        if (cur.emitter.params != p) {
            val old = cur.emitter.params
            cur.emitter.params = p
            val timingChanged = p.maxAge != old.maxAge || p.startAge != old.startAge
            if (p.maxAge > 0f && timingChanged) {
                cur.emitter.resetTiming()
            }
        }
        cur.origin = wt.first
        cur.rotation = wt.second
        cur.target = targetPos
        cur.lastSeenFrame = frame
    }

    companion object {
        /** The viewer's global live-particle cap (LLViewerPartSim::MAX_PART_COUNT). */
        const val MAX_PARTICLES = 8192
    }
}
