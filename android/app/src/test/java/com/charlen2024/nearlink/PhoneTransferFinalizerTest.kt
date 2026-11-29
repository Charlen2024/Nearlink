package com.charlen2024.nearlink

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneTransferFinalizerTest {
    @Test
    fun historyPersistenceFailureKeepsResumeJournalAndDoesNotMarkComplete() {
        val failure = IOException("history commit failed")
        var journalRemoved = false
        var markedComplete = false
        val finalizer = PhoneTransferFinalizer(
            persistOutgoingHistory = { throw failure },
            removeResumeJournal = { journalRemoved = true },
            markCompleted = { markedComplete = true }
        )

        assertEquals(failure, assertThrows(IOException::class.java) { finalizer.commit() })

        assertFalse("keep the resume record until local history is durable", journalRemoved)
        assertFalse("do not show success before local history is durable", markedComplete)
    }

    @Test
    fun persistsHistoryThenRemovesJournalThenMarksComplete() {
        val steps = mutableListOf<String>()
        val finalizer = PhoneTransferFinalizer(
            persistOutgoingHistory = { steps += "history" },
            removeResumeJournal = { steps += "journal" },
            markCompleted = { steps += "complete" }
        )

        finalizer.commit()

        assertTrue("commit order must preserve a retry path until history is durable",
            steps == listOf("history", "journal", "complete"))
    }
}
