package com.charlen2024.nearlink

/** Bounds retries per stable network route while allowing a fresh budget after handoff. */
internal class RouteRetryBudget(
    private val maxAttempts: Int,
    initialGeneration: Long? = null
) {
    private var observedGeneration = initialGeneration
    private var attemptsUsed = 0

    init {
        require(maxAttempts > 0) { "maxAttempts must be positive" }
    }

    fun beginAttempt(currentGeneration: Long?): Int? {
        observeGeneration(currentGeneration)
        if (attemptsUsed >= maxAttempts) return null
        return ++attemptsUsed
    }

    fun observeAfterAttempt(startingGeneration: Long?, currentGeneration: Long?) {
        if (startingGeneration != null && currentGeneration != startingGeneration) {
            attemptsUsed = 0
            observedGeneration = currentGeneration
        } else {
            observeGeneration(currentGeneration)
        }
    }

    private fun observeGeneration(currentGeneration: Long?) {
        if (currentGeneration != null && currentGeneration != observedGeneration) {
            attemptsUsed = 0
            observedGeneration = currentGeneration
        }
    }
}
