package com.charlen2024.nearlink

/** Shared bounds for sender-side reconciliation after an ambiguous response. */
internal object TransferOffsetRules {
    /** Older v2 phone receivers omitted `completed`; a full durable offset is their only signal. */
    fun isCompletedStatus(offset: Long, completedFieldPresent: Boolean, completed: Boolean, size: Long): Boolean =
        if (completedFieldPresent) completed && offset == size else size > 0 && offset == size

    fun isValidStatus(offset: Long, completed: Boolean, size: Long): Boolean =
        size >= 0 && offset in 0..size && (!completed || offset == size)

    fun isValidRetryOffset(offset: Long, currentOffset: Long, chunkEnd: Long): Boolean =
        currentOffset >= 0 && chunkEnd >= currentOffset && offset in currentOffset..chunkEnd
}
