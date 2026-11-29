package com.charlen2024.nearlink

import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ThreadLocalRandom

/** Retries idempotent phone socket control requests after ambiguous connection failures. */
internal class PhoneSocketRequestSender(
    private val networkGeneration: () -> Long,
    private val sendPacket: () -> JSONObject,
    private val ensureActive: () -> Unit = {},
    private val isPermanentFailure: (Exception) -> Boolean = { false },
    private val waitBeforeRetry: (Long, Long) -> Unit = { _, _ -> },
    private val retryDelayMillis: (Int) -> Long = { attempt ->
        minOf(15_000L, 500L * (1L shl (attempt - 1))) + ThreadLocalRandom.current().nextLong(400L)
    },
    private val maxAttempts: Int = 8
) {
    init { require(maxAttempts > 0) { "maxAttempts must be positive" } }

    fun execute(): JSONObject {
        var lastError: Exception? = null
        val retryBudget = RouteRetryBudget(maxAttempts, networkGeneration())
        while (true) {
            ensureActive()
            val generationAtStart = networkGeneration()
            val attempt = retryBudget.beginAttempt(generationAtStart) ?: break
            try {
                return sendPacket()
            } catch (error: Exception) {
                if (isPermanentFailure(error)) throw error
                ensureActive()
                lastError = error
                val generationAfterAttempt = networkGeneration()
                retryBudget.observeAfterAttempt(generationAtStart, generationAfterAttempt)
                if (attempt < maxAttempts && generationAfterAttempt == generationAtStart)
                    waitBeforeRetry(retryDelayMillis(attempt), generationAfterAttempt)
            }
        }
        throw IOException("无法联系接收设备", lastError)
    }
}
