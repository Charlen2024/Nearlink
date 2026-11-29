package com.charlen2024.nearlink

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferRunGateTest {
    @Test
    fun allowsInitialStartEvenWhenUiStartsInPreparingState() {
        val gate = TransferRunGate()

        assertTrue(gate.tryStart())
        assertFalse("a second worker must not start while the first is active", gate.tryStart())
        gate.finish()
        assertTrue("a paused or failed transfer can be resumed after its worker exits", gate.tryStart())
    }
}
