package com.charlen2024.nearlink

import java.io.IOException

/** Reconciles one phone-to-phone chunk after an ambiguous socket result. */
internal class PhoneSocketChunkSender(
    private val networkGeneration: () -> Long,
    private val sendChunk: (Long, ByteArray) -> Long,
    private val queryOffset: () -> Long,
    private val ensureActive: () -> Unit = {},
    private val isPermanentFailure: (Exception) -> Boolean = { false },
    private val waitBeforeRetry: (Long, Long) -> Unit = { _, _ -> },
    private val onOffsetAdvanced: (Long) -> Unit = {}
) {
    fun send(offset: Long, bytes: ByteArray): Long {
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
                    throw IOException("接收设备确认了当前数据块范围之外的位置")
                onOffsetAdvanced(next)
                return next
            } catch (error: Exception) {
                if (isPermanentFailure(error)) throw error
                ensureActive()
                lastError = error

                val generationAfterRequest = networkGeneration()
                try {
                    val durableOffset = queryOffset()
                    if (!TransferOffsetRules.isValidRetryOffset(durableOffset, offset, chunkEnd))
                        throw InvalidChunkStatusException("接收设备返回了当前数据块范围之外或已经回退的断点位置")
                    if (durableOffset != offset) {
                        onOffsetAdvanced(durableOffset)
                        return durableOffset
                    }
                } catch (statusError: Exception) {
                    if (isPermanentFailure(statusError) || statusError is InvalidChunkStatusException ||
                        statusError is java.util.concurrent.CancellationException) throw statusError
                    ensureActive()
                    lastError = statusError
                }

                val generationAfterAttempt = networkGeneration()
                retryBudget.observeAfterAttempt(generationAtStart, generationAfterAttempt)
                if (attempt < maxAttempts && generationAfterAttempt == generationAtStart) {
                    val delay = minOf(15_000L, 500L * (1L shl (attempt - 1))) +
                        java.util.concurrent.ThreadLocalRandom.current().nextLong(400L)
                    waitBeforeRetry(delay, generationAfterAttempt)
                }
            }
        }
        throw IOException("数据块发送失败，可稍后续传", lastError)
    }

    companion object {
        private const val maxAttempts = 8
    }
}
