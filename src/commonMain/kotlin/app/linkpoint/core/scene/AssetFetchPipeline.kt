package app.linkpoint.core.scene

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Shared two-stage asset fetch-and-decode pipeline.
 *
 * Each request passes through three bounded gates:
 * 1. [inFlightGate] spans both stages so downloaded payloads cannot accumulate
 *    without bound when CPU decoding lags behind network speed.
 * 2. [ioGate] wraps only the HTTP download and status check, and is released
 *    before CPU decoding begins so slow downloads do not stall ready decodes
 *    and slow decodes do not block new downloads.
 * 3. [decodeGate] wraps CPU decoding on [decodeDispatcher] (defaulting to
 *    [Dispatchers.Default]) so caller coroutine dispatchers stay responsive.
 */
class AssetFetchPipeline(
    maxIoConcurrent: Int,
    maxDecodeConcurrent: Int,
    private val decodeDispatcher: CoroutineDispatcher = Dispatchers.Default,
    maxInFlight: Int = maxIoConcurrent + maxDecodeConcurrent,
) {
    init {
        require(maxIoConcurrent >= 1) { "maxIoConcurrent must be >= 1, was $maxIoConcurrent" }
        require(maxDecodeConcurrent >= 1) { "maxDecodeConcurrent must be >= 1, was $maxDecodeConcurrent" }
        require(maxInFlight >= 1) { "maxInFlight must be >= 1, was $maxInFlight" }
    }

    private val inFlightGate = Semaphore(maxInFlight)
    private val ioGate = Semaphore(maxIoConcurrent)
    private val decodeGate = Semaphore(maxDecodeConcurrent)

    suspend fun <T> execute(
        download: suspend () -> ByteArray,
        decode: suspend (ByteArray) -> T,
    ): Result<T> = inFlightGate.withPermit {
        try {
            val body = ioGate.withPermit {
                download()
            }
            val decoded = decodeGate.withPermit {
                withContext(decodeDispatcher) {
                    decode(body)
                }
            }
            Result.success(decoded)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }
}
