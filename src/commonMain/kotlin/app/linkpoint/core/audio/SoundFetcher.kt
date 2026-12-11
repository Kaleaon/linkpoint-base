package app.linkpoint.core.audio

import app.linkpoint.core.net.Http
import app.linkpoint.core.net.HttpException
import app.linkpoint.base.Uuid
import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.datetime.Clock

/** A downloaded sound: the Ogg Vorbis file itself (for the platform's decoder) and what we learned from its headers. */
class Sound(val id: Uuid, val bytes: ByteArray, val info: OggInfo)

/**
 * Downloads sound assets through the region's ViewerAsset capability (`?sound_id=<uuid>`), checks they are Ogg Vorbis and
 * keeps them in a size-limited cache (least recently used first out). [request] is cheap to call every tick.
 * A failed download is remembered for [retryAfterMs] so a missing asset is not hammered, then tried again.
 */
class SoundFetcher(
    private val http: Http,
    private val scope: CoroutineScope,
    private val capability: () -> String?,
    private val enabled: () -> Boolean = { true },
    private val maxCacheBytes: Long = 24L * 1024 * 1024,
    private val maxBytesPerSound: Int = 4 * 1024 * 1024,
    private val retryAfterMs: Long = 30_000,
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    maxConcurrent: Int = 4,
) : SoundAssets {
    private val gate = Semaphore(maxConcurrent)
    // Seam #8's lock form (docs/CONCURRENCY-SEAM-DESIGN.md §3), applied
    // in place, and seam #7's clock default above
    // (docs/DATETIME-SEAM-DESIGN.md §4 rule 1): this file's move to
    // commonMain now waits only on the SoundAssets interface's home
    // (SoundScene, gated on the jvmMain scene model).
    private val lock = SynchronizedObject()
    private class Entry(val result: CompletableDeferred<Result<Sound>>, var at: Long = 0L)
    // The cache used to be an access-ordered LinkedHashMap, and eviction
    // below walks it eldest-first. That shape does not exist on
    // Kotlin/Native: there LinkedHashMap is a typealias for HashMap,
    // with neither an ordering nor a (capacity, loadFactor,
    // accessOrder) constructor, and it is final besides. Recency is
    // therefore tracked explicitly — a plain map for lookup plus an
    // access-order deque, eldest first. Every get touches its id, so
    // eviction order is the same LRU order the JVM map gave. All
    // touches happen under [lock]; [order] never escapes this class.
    private val entries = HashMap<Uuid, Entry>()
    private val order = ArrayDeque<Uuid>()
    private var cachedBytes = 0L

    private fun touch(id: Uuid) {
        order.remove(id)
        order.addLast(id)
    }

    fun peek(id: Uuid): Sound? {
        val entry = synchronized(lock) { entries[id]?.also { touch(id) } }
        return entry?.result?.let { if (it.isCompleted) it.getCompleted().getOrNull() else null }
    }

    fun failure(id: Uuid): Throwable? {
        val entry = synchronized(lock) { entries[id]?.also { touch(id) } }
        return entry?.result?.let { if (it.isCompleted) it.getCompleted().exceptionOrNull() else null }
    }

    override fun isReady(soundId: Uuid) = peek(soundId) != null

    override fun request(soundId: Uuid) {
        if (!enabled()) return // D60.4: no-asset-fetch — no download, no cache entry.
        val cap = capability() ?: return
        val mine = CompletableDeferred<Result<Sound>>()
        // The entry is the block's return value, not an outer val
        // assigned inside it: atomicfu's synchronized carries no
        // callsInPlace contract, so definite assignment through the
        // lambda is not provable (seam #8 — semantics identical).
        val entry: Entry = synchronized(lock) {
            val existing = entries[soundId]?.also { touch(soundId) }
            val keep = existing != null && run {
                val done = existing.result.isCompleted
                val failed = done && existing.result.getCompleted().isFailure
                !failed || clock() - existing.at < retryAfterMs
            }
            if (keep) {
                null // cached, in flight, or failed too recently to retry
            } else {
                Entry(mine, clock()).also { entries[soundId] = it; touch(soundId) }
            }
        } ?: return
        scope.async {
            val result = gate.withPermit {
                runCatching {
                    val sep = if (cap.contains('?')) '&' else '?'
                    val r = http.get(
                        "$cap${sep}sound_id=$soundId",
                        mapOf("Accept" to "application/ogg"),
                        30_000,
                        maxResponseBytes = maxBytesPerSound,
                    )
                    if (!r.ok) throw HttpException("Sound $soundId: HTTP ${r.status}", r.status)
                    if (r.body.size > maxBytesPerSound) throw HttpException("Sound $soundId is ${r.body.size} bytes, more than the $maxBytesPerSound limit")
                    Sound(soundId, r.body, OggInfo.parse(r.body))
                }
            }
            synchronized(lock) {
                entry.at = clock()
                result.getOrNull()?.let { cachedBytes += it.bytes.size; evict(keep = soundId) }
            }
            mine.complete(result)
        }
    }

    private fun evict(keep: Uuid) {
        val it = order.iterator()
        while (cachedBytes > maxCacheBytes && it.hasNext()) {
            val id = it.next()
            val e = entries[id] ?: run { it.remove(); continue }
            if (id == keep || !e.result.isCompleted) continue
            val s = e.result.getCompleted().getOrNull()
            if (s != null) { cachedBytes -= s.bytes.size; it.remove(); entries.remove(id) }
        }
    }

    fun clear() = synchronized(lock) { entries.clear(); order.clear(); cachedBytes = 0 }
}
