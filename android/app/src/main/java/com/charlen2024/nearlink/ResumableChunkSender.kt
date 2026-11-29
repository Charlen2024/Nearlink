package com.charlen2024.nearlink

import java.io.IOException

/** Reconciles a chunk after a lost or ambiguous acknowledgement from any receiver. */
internal class ResumableChunkSender(
    private val networkGeneration: () -> Long,
    private val sendChunk: (Long, ByteArray) -> Long,
    private val queryStatus: () -> Status,
    private val ensureActive: () -> Unit = {},
    private val isPermanentFailure: (Exception) -> Boolean = { false },
    private val retryDelayMillis: (Int, Exception) -> Long = { attempt, _ ->
        minOf(15_000L, 500L * (1L shl (attempt - 1))) +
            java.util.concurrent.ThreadLocalRandom.current().nextLong(400L)
    },
    private val waitBeforeRetry: (Long, Long) -> Unit = { _, _ -> },
    private val onOffsetAdvanced: (Long) -> Unit = {}
) {
    data class Status(val offset: Long, val completed: Boolean = false)

    fun send(offset: Long, bytes: ByteArray): Status {
        require(offset >= 0 && bytes.isNotEmpty()) { "分块位置或数据无效" }
        val chunkEnd = offset + bytes.size
        if (chunkEnd < offset) throw IOException("数据块位置溢出")

        var lastError: Exception? = null
        val retryBudget = RouteRetryBudget(maxAttempts, networkGeneration())
        while (true) {
            ensureActive()
            val generationAtStart = networkGeneration()
            val attempt = retryBudget.beginAttempt(generationAtStart) ?: break
            try {
                val next = sendChunk(offset, bytes)
                if (next !in (offset + 1)..chunkEnd)
                    throw InvalidChunkStatusException("接收设备确认了当前数据块范围之外的位置")
                onOffsetAdvanced(next)
                return Status(next)
            } catch (error: Exception) {
                if (isPermanentFailure(error)) throw error
                ensureActive()
                lastError = error

                val generationAfterRequest = networkGeneration()
                if (attempt < maxAttempts || generationAfterRequest != generationAtStart) {
                    waitBeforeRetry(retryDelayMillis(attempt, error), generationAtStart)
                }

                // Reconcile even after the final chunk attempt. The receiver may
                // have durably accepted the chunk while its acknowledgement was
                // lost; skipping this status check would report a false failure.
                try {
                    val state = queryStatus()
                    if (state.completed) return state
                    if (!TransferOffsetRules.isValidRetryOffset(state.offset, offset, chunkEnd))
                        throw InvalidChunkStatusException("接收设备返回了当前数据块范围之外或已经回退的断点位置")
                    if (state.offset != offset) {
                        onOffsetAdvanced(state.offset)
                        return state
                    }
                } catch (statusError: Exception) {
                    if (isPermanentFailure(statusError) || statusError is InvalidChunkStatusException ||
                        statusError is java.util.concurrent.CancellationException) throw statusError
                    ensureActive()
                    lastError = statusError
                }

                val generationAfterAttempt = networkGeneration()
                retryBudget.observeAfterAttempt(generationAtStart, generationAfterAttempt)
            }
        }
        throw IOException("数据块发送失败，可稍后续传", lastError)
    }

    companion object {
        private const val maxAttempts = 8
    }
}

/** Carries the receiver's backoff hint through the shared retry state machine. */
internal class RetryableTransferException(
    message: String,
    val retryAfter: String? = null,
    cause: Throwable? = null
) : IOException(message, cause)

internal class InvalidChunkStatusException(message: String) : IOException(message)
