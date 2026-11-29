package com.charlen2024.nearlink

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TransferJournalStoreTest {
    @Test
    fun recoversFromBackupWhenPrimaryJsonIsDamaged() {
        val backup = "{\"transfer-key\":{\"id\":\"0123456789abcdef0123456789abcdef\"}}"
        val snapshot = TransferJournalStore.read("{ damaged", backup)

        assertEquals("0123456789abcdef0123456789abcdef",
            snapshot.journal.getJSONObject("transfer-key").getString("id"))
        val write = TransferJournalStore.prepareWrite(snapshot.journal.toString())
        assertEquals("repaired primary should also repair backup", write.primary, write.backup)
    }

    @Test
    fun writesTheSameCommittedJournalToPrimaryAndBackup() {
        val primary = "{\"transfer-key\":{\"id\":\"0123456789abcdef0123456789abcdef\"}}"
        val snapshot = TransferJournalStore.read(primary, "{}")
        val updated = JSONObject(snapshot.journal.toString()).put("new", JSONObject().put("id", "fedcba9876543210fedcba9876543210"))

        val write = TransferJournalStore.prepareWrite(updated.toString())
        assertEquals(updated.toString(), write.primary)
        assertEquals("backup must not lag behind the primary", write.primary, write.backup)
    }

    @Test
    fun removedTransferDoesNotReappearWhenPrimaryNeedsBackupRecovery() {
        val primary = "{\"completed-transfer\":{\"id\":\"0123456789abcdef0123456789abcdef\"}}"
        val snapshot = TransferJournalStore.read(primary, primary)
        val updated = JSONObject(snapshot.journal.toString()).also { it.remove("completed-transfer") }

        val write = TransferJournalStore.prepareWrite(updated.toString())
        val recovered = TransferJournalStore.read("{ damaged", write.backup)

        assertFalse(recovered.journal.has("completed-transfer"))
    }

    @Test
    fun recognizesOnlyProtocolCompatibleTransferIds() {
        assertTrue(TransferJournalStore.isValidTransferId("0123456789abcdef0123456789abcdef"))
        assertTrue(TransferJournalStore.isValidTransferId("ABCDEF0123456789ABCDEF0123456789"))
        assertFalse(TransferJournalStore.isValidTransferId("not-a-guid"))
        assertFalse(TransferJournalStore.isValidTransferId("0123456789abcdef"))
    }

    @Test
    fun reportsJournalRemovalFailureInsteadOfClaimingItWasCommitted() {
        val journal = JSONObject().put("transfer-key", JSONObject().put("id", "0123456789abcdef0123456789abcdef"))
        var persisted: String? = null

        val removed = TransferJournalStore.removeIfMatches(
            journal, "transfer-key", "0123456789abcdef0123456789abcdef"
        ) { serialized -> persisted = serialized; false }

        assertFalse(removed)
        assertFalse("the attempted next generation removes the completed transfer", JSONObject(persisted!!).has("transfer-key"))
        assertTrue("failed persistence must retain the in-memory recovery entry", journal.has("transfer-key"))
    }

    @Test
    fun doesNotPersistWhenRemovalTargetsAnotherTransferId() {
        val journal = JSONObject().put("transfer-key", JSONObject().put("id", "0123456789abcdef0123456789abcdef"))
        var persistenceCalled = false

        val removed = TransferJournalStore.removeIfMatches(
            journal, "transfer-key", "fedcba9876543210fedcba9876543210"
        ) { persistenceCalled = true; true }

        assertTrue(removed)
        assertFalse(persistenceCalled)
        assertTrue(journal.has("transfer-key"))
    }
}
