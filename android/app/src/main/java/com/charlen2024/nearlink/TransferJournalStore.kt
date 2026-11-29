package com.charlen2024.nearlink

import org.json.JSONObject

/** Keeps sender checkpoints recoverable if the current serialized journal is damaged. */
internal object TransferJournalStore {
    internal data class Snapshot(val journal: JSONObject)

    internal data class Write(val primary: String, val backup: String?)

    fun read(primary: String?, backup: String?): Snapshot {
        parse(primary)?.let { return Snapshot(it) }
        parse(backup)?.let { return Snapshot(it) }
        return Snapshot(JSONObject())
    }

    /**
     * Keep both preference entries on the same committed generation. Rotating the old primary
     * would let a later recovery resurrect transfers that were deliberately removed from the
     * current journal.
     */
    fun prepareWrite(newPrimary: String): Write =
        Write(newPrimary, newPrimary)

    fun isValidTransferId(id: String): Boolean = id.matches(Regex("[a-fA-F0-9]{32}"))

    /** Remove only the matching transfer and report success only after the new journal is durable. */
    fun removeIfMatches(journal: JSONObject, key: String, transferId: String, persist: (String) -> Boolean): Boolean {
        val raw = journal.opt(key)
        val storedId = (raw as? JSONObject)?.optString("id") ?: (raw as? String).orEmpty()
        if (storedId != transferId) return true
        val updated = JSONObject(journal.toString()).also { it.remove(key) }
        if (!persist(updated.toString())) return false
        journal.remove(key)
        return true
    }

    private fun parse(raw: String?): JSONObject? {
        if (raw.isNullOrBlank()) return null
        return try { JSONObject(raw) } catch (_: Exception) { null }
    }
}
