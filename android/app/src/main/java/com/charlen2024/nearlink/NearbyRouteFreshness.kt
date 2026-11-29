package com.charlen2024.nearlink

/** Rejects peer addresses learned on a previous Wi-Fi route or from stale beacons. */
internal object NearbyRouteFreshness {
    private const val maxAgeMillis = 30_000L

    fun isCurrent(routeGeneration: Long, lastSeenMillis: Long, currentGeneration: Long, nowMillis: Long): Boolean =
        routeGeneration == currentGeneration &&
            nowMillis >= lastSeenMillis && nowMillis - lastSeenMillis < maxAgeMillis

    fun shouldPrune(lastSeenMillis: Long, cutoffMillis: Long, isPaired: Boolean): Boolean =
        !isPaired && lastSeenMillis < cutoffMillis
}
