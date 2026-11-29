package com.charlen2024.nearlink

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferOffsetRulesTest {
    @Test
    fun validatesStatusBoundsAndCompletionConsistency() {
        assertTrue(TransferOffsetRules.isValidStatus(0, completed = false, size = 10))
        assertTrue(TransferOffsetRules.isValidStatus(10, completed = false, size = 10))
        assertTrue(TransferOffsetRules.isValidStatus(10, completed = true, size = 10))
        assertFalse(TransferOffsetRules.isValidStatus(-1, completed = false, size = 10))
        assertFalse(TransferOffsetRules.isValidStatus(11, completed = false, size = 10))
        assertFalse(TransferOffsetRules.isValidStatus(9, completed = true, size = 10))
        assertTrue(TransferOffsetRules.isValidStatus(0, completed = false, size = 0))
        assertTrue(TransferOffsetRules.isValidStatus(0, completed = true, size = 0))
        assertFalse(TransferOffsetRules.isValidStatus(1, completed = true, size = 0))
    }

    @Test
    fun supportsCompletedStatusFromOldAndNewPhoneReceivers() {
        assertTrue("old v2 peers signal completion with a full offset",
            TransferOffsetRules.isCompletedStatus(10, completedFieldPresent = false, completed = false, size = 10))
        assertFalse("old v2 peers with a partial offset are still resumable",
            TransferOffsetRules.isCompletedStatus(9, completedFieldPresent = false, completed = false, size = 10))
        assertFalse("new peers can distinguish a full but uncommitted partial file",
            TransferOffsetRules.isCompletedStatus(10, completedFieldPresent = true, completed = false, size = 10))
        assertTrue(TransferOffsetRules.isCompletedStatus(10, completedFieldPresent = true, completed = true, size = 10))
        assertTrue(TransferOffsetRules.isCompletedStatus(0, completedFieldPresent = true, completed = true, size = 0))
        assertFalse(TransferOffsetRules.isCompletedStatus(0, completedFieldPresent = true, completed = false, size = 0))
        assertFalse("older peers cannot reliably signal empty-file completion without the flag",
            TransferOffsetRules.isCompletedStatus(0, completedFieldPresent = false, completed = false, size = 0))
    }

    @Test
    fun retryOffsetCannotMoveBackOrPastCurrentChunk() {
        assertTrue(TransferOffsetRules.isValidRetryOffset(4, currentOffset = 4, chunkEnd = 10))
        assertTrue(TransferOffsetRules.isValidRetryOffset(7, currentOffset = 4, chunkEnd = 10))
        assertTrue(TransferOffsetRules.isValidRetryOffset(10, currentOffset = 4, chunkEnd = 10))
        assertFalse(TransferOffsetRules.isValidRetryOffset(3, currentOffset = 4, chunkEnd = 10))
        assertFalse(TransferOffsetRules.isValidRetryOffset(11, currentOffset = 4, chunkEnd = 10))
    }
}
