package com.charlen2024.nearlink

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NearbyRouteFreshnessTest {
    @Test
    fun rejectsAddressLearnedBeforeWifiHandoff() {
        assertFalse(NearbyRouteFreshness.isCurrent(
            routeGeneration = 4,
            lastSeenMillis = 1_000,
            currentGeneration = 5,
            nowMillis = 1_100
        ))
    }

    @Test
    fun acceptsFreshAddressFromCurrentWifiRoute() {
        assertTrue(NearbyRouteFreshness.isCurrent(
            routeGeneration = 5,
            lastSeenMillis = 1_000,
            currentGeneration = 5,
            nowMillis = 1_100
        ))
    }

    @Test
    fun rejectsExpiredOrFutureBeacon() {
        assertFalse(NearbyRouteFreshness.isCurrent(5, 1_000, 5, 31_000))
        assertFalse(NearbyRouteFreshness.isCurrent(5, 2_000, 5, 1_000))
    }

    @Test
    fun pairedDesktopRouteIsRetainedUntilItCanBeRefreshed() {
        assertFalse(NearbyRouteFreshness.shouldPrune(lastSeenMillis = 1_000, cutoffMillis = 8_000, isPaired = true))
        assertTrue(NearbyRouteFreshness.shouldPrune(lastSeenMillis = 1_000, cutoffMillis = 8_000, isPaired = false))
    }
}
