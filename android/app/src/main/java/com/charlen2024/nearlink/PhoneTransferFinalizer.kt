package com.charlen2024.nearlink

/** Identity retained until receiver confirmation and local completion are both committed. */
internal data class PhoneTransferReceipt(
    val transferId: String,
    val time: Long,
    val resumeJournalKey: String? = null
)

/** Commits the sender's durable record before removing the only resumable recovery state. */
internal class PhoneTransferFinalizer(
    private val persistOutgoingHistory: () -> Unit,
    private val removeResumeJournal: () -> Unit,
    private val markCompleted: () -> Unit
) {
    fun commit() {
        persistOutgoingHistory()
        removeResumeJournal()
        markCompleted()
    }
}
