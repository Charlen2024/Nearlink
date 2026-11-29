package com.charlen2024.nearlink

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LanRouteSnapshotTest {
    @Test
    fun rejectsSocketRegisteredAfterRouteCallbackMissedIt() {
        val captured = LanRouteSnapshot("wifi-a", 7)
        // Route is already different when the socket joins the active-call set.
        assertFalse(captured.isCurrent("wifi-b", 8))
    }

    @Test
    fun rejectsAbaRouteChangeEvenWhenEndpointReturnsToSameValue() {
        val captured = LanRouteSnapshot("wifi-a", 7)
        // Comparing only the Network object would miss A -> B -> A handoffs.
        assertFalse(captured.isCurrent("wifi-a", 9))
    }

    @Test
    fun acceptsUnchangedRoute() {
        assertTrue(LanRouteSnapshot("wifi-a", 7).isCurrent("wifi-a", 7))
    }
}
