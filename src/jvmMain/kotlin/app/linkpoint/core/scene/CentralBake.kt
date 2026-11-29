package app.linkpoint.core.scene

import app.linkpoint.base.Uuid
import app.linkpoint.core.llsd.Llsd
import app.linkpoint.core.llsd.asLlsdMap
import app.linkpoint.core.net.Http
import app.linkpoint.core.net.toJava
import java.util.UUID
import kotlin.math.pow

/**
 * The wire half of central (server-side) baking: one POST to the region's
 * `UpdateAvatarAppearance` capability. This is the only bake flow the
 * official viewer has — it composites locally for its own rendering, asks
 * the server to bake by POSTing only a COF version, receives the baked
 * texture UUIDs back (and again in the AvatarAppearance broadcast), and
 * downloads them from the appearance-service URL. There is NO viewer-side
 * baked-texture upload: `UploadBakedTexture` is a requested-but-unused cap
 * name in the official viewer (the legacy upload survives only in
 * Firestorm), so none is built here.
 *
 * Sources: avatar-kit baked-textures/avatar-bom-anim-vectors.md B5/B6 and
 * baked-textures/phase3-bake-upload-cap.md §3 (official viewer
 * `serverAppearanceUpdateCoro`, re-pinned at release 26.5.1; LibreMetaverse
 * `UpdateAvatarAppearanceAsync` mirrors it step for step).
 */
class CentralBake(private val http: Http) {

    /**
     * POST {"cof_version": cofVersion} — the request's only key, a scalar
     * S32 per B5 — and parse the reply. Never throws for a grid-side
     * failure: HTTP errors and unparseable bodies come back as
     * [BakeReply.Transport].
     */
    suspend fun requestBake(capUrl: String, cofVersion: Int): BakeReply {
        val r = try {
            http.post(
                capUrl,
                Llsd.toXml(mapOf("cof_version" to cofVersion)).toByteArray(),
                "application/llsd+xml",
                mapOf("Accept" to "application/llsd+xml"),
                30_000,
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            return BakeReply.Transport(e.message ?: "request failed")
        }
        if (!r.ok) return BakeReply.Transport("HTTP ${r.status}")
        val root = try {
            Llsd.parseXml(r.body).asLlsdMap()
        } catch (e: Exception) {
            null
        } ?: return BakeReply.Transport("unparseable reply")

        val expected = (root["expected"] as? Number)?.toInt()
        if (root["success"] as? Boolean == true) {
            val textures = (root["textures"] as? List<*>)?.mapNotNull { entry ->
                when (entry) {
                    // Since seam #4 an LLSD <uuid> parses to the common Uuid; this file
                    // still holds java.util.UUID, so convert at the boundary (UuidBridge).
                    is Uuid -> entry.toJava()
                    is String -> runCatching { UUID.fromString(entry) }.getOrNull()
                    else -> null
                }
            } ?: emptyList()
            return BakeReply.Success(
                visualParams = root["visual_params"] as? ByteArray ?: ByteArray(0),
                textures = textures,
                cofVersion = (root["cof_version"] as? Number)?.toInt() ?: cofVersion,
            )
        }
        // On failure with "expected" present, the server is reporting the
        // COF version it expects (handled by the controller's outcome).
        if (expected != null) return BakeReply.ExpectedMismatch(expected)
        return BakeReply.Refused(root["error"] as? String)
    }
}

/** One UpdateAvatarAppearance reply, parsed. */
sealed class BakeReply {
    data class Success(
        /** One byte per visual param, positional in the AV-2 transmitted order. */
        val visualParams: ByteArray,
        /** One UUID per TextureEntry face, positional over the 45 [TextureIndex] slots. */
        val textures: List<UUID>,
        val cofVersion: Int,
    ) : BakeReply() {
        /**
         * The B5 "not baked yet" check: the bake has actually happened only
         * when the head/upper/lower/eyes baked slots all carry a real
         * texture — none zero, none [IMG_DEFAULT_AVATAR]. A success reply
         * failing this is a bake that has not happened yet, not a result.
         */
        fun hasServerBakes(): Boolean = CORE_BAKES.all { bake ->
            val id = textures.getOrNull(bake.textureIndex.index)
            id != null && id != ZERO && id != IMG_DEFAULT_AVATAR
        }

        override fun equals(other: Any?): Boolean =
            other is Success && visualParams.contentEquals(other.visualParams) &&
                textures == other.textures && cofVersion == other.cofVersion

        override fun hashCode(): Int =
            (visualParams.contentHashCode() * 31 + textures.hashCode()) * 31 + cofVersion

        companion object {
            private val ZERO: UUID = UUID(0, 0)
            private val CORE_BAKES = listOf(BakedTexture.BAKED_HEAD, BakedTexture.BAKED_UPPER, BakedTexture.BAKED_LOWER, BakedTexture.BAKED_EYES)
        }
    }

    /** The server expected a different COF version than the one sent. */
    data class ExpectedMismatch(val expected: Int) : BakeReply()

    /** success was false (or absent) with no expected version: the server refused. */
    data class Refused(val error: String?) : BakeReply()

    /** No usable reply at all: HTTP error, transport exception, unparseable body. */
    data class Transport(val reason: String) : BakeReply()
}

/**
 * The retry policy of the bake flow (B5): at most [MAX_BAKE_RETRIES]
 * retries for reply-driven failures (not baked yet, expected mismatch),
 * with the delay before retry n at `pow(2.0, n) - 1.0` seconds
 * (BAKE_RETRY_TIMEOUT_BASE = 2.0); transport failures get
 * [MAX_TRANSPORT_FAILURES] attempts in total.
 */
object BakeRetryPolicy {
    const val MAX_BAKE_RETRIES: Int = 5
    const val MAX_TRANSPORT_FAILURES: Int = 3
    const val RETRY_TIMEOUT_BASE: Double = 2.0

    fun delaySeconds(retryCount: Int): Double = RETRY_TIMEOUT_BASE.pow(retryCount) - 1.0
    fun delayMillis(retryCount: Int): Long = (delaySeconds(retryCount) * 1000).toLong()
}

/** The outcome of a bake request, as the session/app layer consumes it. */
sealed class BakeOutcome {
    /** Baked: the server's params + textures for [cofVersion] (also broadcast via AvatarAppearance). */
    data class Baked(
        val visualParams: ByteArray,
        val textures: AppearanceTextures,
        val cofVersion: Int,
    ) : BakeOutcome() {
        override fun equals(other: Any?): Boolean =
            other is Baked && visualParams.contentEquals(other.visualParams) &&
                textures == other.textures && cofVersion == other.cofVersion

        override fun hashCode(): Int =
            (visualParams.contentHashCode() * 31 + textures.hashCode()) * 31 + cofVersion
    }

    /** The COF guard: an appearance at this version (or newer) was already received — the viewer's skip-success. */
    data object AlreadyCurrent : BakeOutcome()

    /**
     * The COF guard: this version was already requested and is unconfirmed —
     * the viewer's skip-failure. The watermark is deliberate (it is what
     * stops duplicate bake storms); it clears on disconnect.
     */
    data object AlreadyRequested : BakeOutcome()

    /** cofVersion < 0: the COF version is unknown, and the viewer refuses to send. */
    data object UnknownCofVersion : BakeOutcome()

    /** The region reports central-bake version 0 (every OpenSim region): no bake service exists there. */
    data object NotSupported : BakeOutcome()

    /** The region granted no UpdateAvatarAppearance capability. */
    data object NoCapability : BakeOutcome()

    /** A success reply whose baked slots are still empty/default: the bake has not happened yet. Retryable. */
    data class NotBakedYet(val cofVersion: Int) : BakeOutcome()

    /**
     * The server expected another COF version. The client does NOT bump its
     * own version; the viewer's next move is a GenericMessage
     * "avatartexturesrequest" to force the sim to re-push the canonical
     * appearance, then a retry — [resyncRequired] flags that step. Since
     * AV-6 the core has the sender ([app.linkpoint.core.net.Messages.avatarTexturesRequest]):
     * [BakeController] fires it through its mismatch hook on every such
     * reply, and the retry loop proceeds with the same backoff either way.
     */
    data class ExpectedMismatch(val expected: Int, val resyncRequired: Boolean = true) : BakeOutcome()

    /** The request failed: a server refusal ([transport] false) or no usable reply ([transport] true). */
    data class Failed(val reason: String?, val transport: Boolean) : BakeOutcome()
}
