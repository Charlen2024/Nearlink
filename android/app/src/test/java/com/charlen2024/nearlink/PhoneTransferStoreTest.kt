package com.charlen2024.nearlink

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class PhoneTransferStoreTest {
    @Test
    fun enforcesSharedFourMiBChunkBoundary() {
        val bytes = ByteArray(PhoneTransferStore.chunkLimit + 1) { index -> (index * 13).toByte() }
        val transfer = transfer(bytes, id = "abcdef0123456789abcdef0123456789")
        val root = Files.createTempDirectory("nearlink-phone-store-chunk-limit-").toFile()
        try {
            val store = PhoneTransferStore(root)
            assertEquals(0L, store.begin(transfer))
            assertThrows(java.io.IOException::class.java) {
                store.append(transfer, 0, bytes)
            }
            assertEquals("a rejected oversized chunk must not advance the checkpoint", 0L, store.status(transfer))

            assertEquals(PhoneTransferStore.chunkLimit.toLong(), store.append(transfer, 0,
                bytes.copyOfRange(0, PhoneTransferStore.chunkLimit)))
            assertEquals(bytes.size.toLong(), store.append(transfer, PhoneTransferStore.chunkLimit.toLong(),
                bytes.copyOfRange(PhoneTransferStore.chunkLimit, bytes.size)))
            assertArrayEquals(bytes, File(store.complete(transfer).path).readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun followsSharedProtocolV2ConformanceVector() {
        val repositoryRoot = File(System.getProperty("nearlink.repositoryRoot") ?: error("missing repository root"))
        val vector = JSONObject(File(repositoryRoot, "docs/transfer-protocol-v2-vectors.json")
            .readText(Charsets.UTF_8))
        val bytes = Base64.getDecoder().decode(vector.getString("payloadBase64"))
        val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        assertEquals(vector.getString("sha256").lowercase(), sha256)
        val transfer = PhoneTransferStore.Transfer(
            id = vector.getString("id"),
            senderId = vector.getString("senderId"),
            name = vector.getString("name"),
            contentType = vector.getString("contentType"),
            size = bytes.size.toLong(),
            sha256 = vector.getString("sha256"),
            time = 1_800_000_000_000L
        )
        val root = Files.createTempDirectory("nearlink-phone-shared-vector-").toFile()
        try {
            val store = PhoneTransferStore(root)
            val malformedDigestTransfer = transfer.copy(
                id = vector.getString("malformedDigestTransferId"),
                sha256 = vector.getString("malformedSha256")
            )
            assertThrows(java.io.IOException::class.java) { store.begin(malformedDigestTransfer) }
            assertFalse(File(root, "${malformedDigestTransfer.id}.json").exists())
            assertFalse(File(root, "${malformedDigestTransfer.id}.part").exists())
            assertEquals(0L, store.begin(transfer))
            val chunks = vector.getJSONArray("chunks")
            for (index in 0 until 2) {
                val chunk = chunks.getJSONObject(index)
                val offset = chunk.getInt("offset")
                val length = chunk.getInt("length")
                assertEquals(chunk.getLong("nextOffset"), store.append(transfer, offset.toLong(),
                    bytes.copyOfRange(offset, offset + length)))
            }

            val conflict = transfer.copy(name = vector.getString("conflictingName"))
            assertThrows(java.io.IOException::class.java) { store.begin(conflict) }
            val incompleteOffset = vector.getLong("incompleteCompletionOffset")
            assertEquals(chunks.getJSONObject(1).getLong("nextOffset"), incompleteOffset)
            assertEquals("conflicting immutable metadata must preserve the valid checkpoint",
                incompleteOffset, store.status(transfer))
            assertThrows(java.io.IOException::class.java) { store.complete(transfer) }
            assertEquals("incomplete completion must preserve resumable bytes", incompleteOffset, store.status(transfer))

            val duplicateIndex = vector.getInt("duplicateChunkIndex")
            val duplicate = chunks.getJSONObject(duplicateIndex)
            val duplicateOffset = duplicate.getInt("offset")
            val duplicateLength = duplicate.getInt("length")
            assertEquals(vector.getLong("duplicateAckOffset"), store.append(transfer, duplicateOffset.toLong(),
                bytes.copyOfRange(duplicateOffset, duplicateOffset + duplicateLength)))
            assertThrows(java.io.IOException::class.java) {
                store.append(transfer, duplicateOffset.toLong(), Base64.getDecoder().decode(vector.getString("mismatchedReplayBase64")))
            }
            assertThrows(java.io.IOException::class.java) {
                store.append(transfer, vector.getLong("gapOffset"), Base64.getDecoder().decode(vector.getString("gapChunkBase64")))
            }

            val last = chunks.getJSONObject(2)
            val lastOffset = last.getInt("offset")
            assertEquals(last.getLong("nextOffset"), store.append(transfer, lastOffset.toLong(),
                bytes.copyOfRange(lastOffset, bytes.size)))
            assertArrayEquals(bytes, File(store.complete(transfer).path).readBytes())

            val invalidDigestTransfer = transfer.copy(
                id = vector.getString("invalidDigestTransferId"),
                sha256 = vector.getString("invalidSha256")
            )
            assertEquals(0L, store.begin(invalidDigestTransfer))
            store.append(invalidDigestTransfer, 0, bytes)
            assertThrows(java.io.IOException::class.java) { store.complete(invalidDigestTransfer) }
            assertEquals("digest mismatch must discard unverified bytes and allow retry",
                0L, store.status(invalidDigestTransfer))
            assertFalse(File(root, "${invalidDigestTransfer.id}.payload").exists())

            val emptyTransfer = transfer.copy(
                id = vector.getString("emptyFileTransferId"),
                name = "empty.bin",
                size = 0,
                sha256 = vector.getString("emptyFileSha256")
            )
            assertEquals(0L, store.begin(emptyTransfer))
            assertEquals(0L, store.status(emptyTransfer))
            assertEquals(0L, File(store.complete(emptyTransfer).path).length())
            val restarted = PhoneTransferStore(root)
            val recoveredEmpty = restarted.statusDetails(emptyTransfer)
            assertEquals(0L, recoveredEmpty.offset)
            assertTrue("committed empty-file state must survive store restart", recoveredEmpty.completed)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun prunesExpiredResumeDataWhileStoreRemainsOpen() {
        var now = System.currentTimeMillis()
        val root = Files.createTempDirectory("nearlink-phone-runtime-prune-").toFile()
        try {
            val store = PhoneTransferStore(root, nowMillis = { now })
            val bytes = ByteArray(64) { index -> index.toByte() }
            val expired = transfer(bytes, id = "11111111111111111111111111111111")
            val recent = transfer(bytes, id = "22222222222222222222222222222222")
            assertEquals(0L, store.begin(expired))
            store.append(expired, 0, bytes.copyOfRange(0, 8))
            assertEquals(0L, store.begin(recent))
            store.append(recent, 0, bytes.copyOfRange(0, 8))
            File(root, ".${expired.id}.json").setLastModified(now - 8L * 24 * 60 * 60 * 1000)

            now += 2L * 60 * 60 * 1000
            val trigger = transfer(bytes, id = "33333333333333333333333333333333")
            assertEquals(0L, store.begin(trigger))

            assertFalse(File(root, ".${expired.id}.json").exists())
            assertFalse(File(root, ".${expired.id}.part").exists())
            assertTrue(File(root, ".${recent.id}.json").exists())
            assertTrue(File(root, ".${recent.id}.part").exists())
            assertTrue(File(root, ".${trigger.id}.json").exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun resumesAfterStoreRecreationAndCommitsOnlyOnce() {
        val root = Files.createTempDirectory("nearlink-phone-store-resume-").toFile()
        val bytes = ByteArray(96 * 1024 + 19) { index -> (index * 29).toByte() }
        val transfer = transfer(bytes)
        try {
            val firstStore = PhoneTransferStore(root)
            assertEquals(0L, firstStore.begin(transfer))

            val split = 32 * 1024
            assertEquals(split.toLong(), firstStore.append(transfer, 0, bytes.copyOfRange(0, split)))

            // A new receiver instance models process death and relaunch while the
            // sender retains its transfer journal.
            val restartedStore = PhoneTransferStore(root)
            assertEquals(split.toLong(), restartedStore.begin(transfer))
            assertEquals(split.toLong(), restartedStore.append(transfer, 0, bytes.copyOfRange(0, split)))
            assertEquals(bytes.size.toLong(), restartedStore.append(transfer, split.toLong(), bytes.copyOfRange(split, bytes.size)))

            val completed = restartedStore.complete(transfer)
            assertArrayEquals(bytes, File(completed.path).readBytes())
            assertEquals(bytes.size.toLong(), restartedStore.status(transfer))
            assertEquals(completed.path, restartedStore.complete(transfer).path)
            assertTrue(File(completed.path).isFile)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun acknowledgesDelayedChunkAfterCompletionWithoutRecreatingPartialFile() {
        val root = Files.createTempDirectory("nearlink-phone-store-late-chunk-").toFile()
        val bytes = ByteArray(32 * 1024 + 17) { index -> (index * 43).toByte() }
        val transfer = transfer(bytes)
        try {
            val store = PhoneTransferStore(root)
            assertEquals(0L, store.begin(transfer))
            assertEquals(bytes.size.toLong(), store.append(transfer, 0, bytes))
            val completed = store.complete(transfer)
            val payload = File(completed.path)
            assertArrayEquals(bytes, payload.readBytes())

            assertEquals("late duplicate chunks should receive the completed offset",
                bytes.size.toLong(), store.append(transfer, 0, bytes.copyOfRange(0, 4096)))
            assertFalse("a completed transfer must not grow a new partial file",
                File(root, ".${transfer.id}.part").exists())
            assertArrayEquals("late chunk must not modify the verified payload", bytes, payload.readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun doesNotAcknowledgeCorruptCompletedPayloadAsFullyReceived() {
        val root = Files.createTempDirectory("nearlink-phone-store-corrupt-complete-duplicate-").toFile()
        val bytes = ByteArray(32 * 1024 + 17) { index -> (index * 43).toByte() }
        val transfer = transfer(bytes)
        try {
            val store = PhoneTransferStore(root)
            assertEquals(0L, store.begin(transfer))
            assertEquals(bytes.size.toLong(), store.append(transfer, 0, bytes))
            val completed = store.complete(transfer)
            val payload = File(completed.path)
            payload.writeBytes(bytes.copyOf().also { it[0] = (it[0].toInt() xor 0xff).toByte() })

            val status = store.statusDetails(transfer)
            assertFalse("same-length corruption must not be reported as completed", status.completed)
            assertEquals("a corrupt final payload has no resumable bytes", 0L, status.offset)
            assertFalse("status reconciliation must remove the corrupt payload", payload.exists())

            val delayedChunk = bytes.copyOfRange(0, 4096)
            assertEquals("same-length corruption must not be reported as a completed file",
                delayedChunk.size.toLong(), store.append(transfer, 0, delayedChunk))
            assertFalse("the corrupt completed payload must be removed before acknowledging retry bytes", payload.exists())
            assertArrayEquals(delayedChunk, File(root, ".${transfer.id}.part").readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun resumesWhenOnlyPresentationTimeAndDigestHexCaseChange() {
        val root = Files.createTempDirectory("nearlink-phone-store-metadata-compat-").toFile()
        val bytes = ByteArray(24 * 1024 + 13) { index -> (index * 37).toByte() }
        val original = transfer(bytes)
        val resumed = original.copy(time = original.time + 60_000, sha256 = original.sha256.uppercase(),
            contentType = original.contentType.uppercase())
        try {
            val store = PhoneTransferStore(root)
            assertEquals(0L, store.begin(original))
            val split = 8192
            assertEquals(split.toLong(), store.append(original, 0, bytes.copyOfRange(0, split)))

            assertEquals("time is presentation-only and digest hex casing is insignificant",
                split.toLong(), store.begin(resumed))
            assertEquals(bytes.size.toLong(), store.append(resumed, split.toLong(), bytes.copyOfRange(split, bytes.size)))
            val completed = store.complete(resumed)
            assertArrayEquals(bytes, File(completed.path).readBytes())
            assertEquals("keep the timestamp first observed for this transfer", original.time, completed.transfer.time)
            assertEquals(original.contentType, completed.transfer.contentType)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun resetsOversizedPartialCheckpointBeforeReportingResumeOffset() {
        val root = Files.createTempDirectory("nearlink-phone-store-oversized-part-").toFile()
        val bytes = ByteArray(16 * 1024 + 9) { index -> (index * 41).toByte() }
        val transfer = transfer(bytes)
        val part = File(root, ".${transfer.id}.part")
        try {
            val store = PhoneTransferStore(root)
            assertEquals(0L, store.begin(transfer))
            part.writeBytes(ByteArray(bytes.size + 1))
            assertEquals("oversized data cannot be reported as a resume position", 0L, store.begin(transfer))
            assertFalse(part.exists())

            part.writeBytes(ByteArray(bytes.size + 1))
            assertEquals(0L, store.status(transfer))
            assertFalse(part.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsConflictingReplayAndDoesNotCommitHashMismatch() {
        val root = Files.createTempDirectory("nearlink-phone-store-integrity-").toFile()
        val bytes = ByteArray(4096) { index -> (index * 17).toByte() }
        val transfer = transfer(bytes)
        try {
            val store = PhoneTransferStore(root)
            store.begin(transfer)
            store.append(transfer, 0, bytes.copyOfRange(0, 1024))

            assertThrows(java.io.IOException::class.java) {
                store.append(transfer, 0, ByteArray(1024) { 0x5a })
            }
            assertThrows(java.io.IOException::class.java) {
                store.append(transfer, Long.MAX_VALUE, byteArrayOf(1))
            }

            val corruptTail = bytes.copyOfRange(1024, bytes.size).also { it[0] = (it[0].toInt() xor 0xff).toByte() }
            store.append(transfer, 1024, corruptTail)
            assertThrows(java.io.IOException::class.java) { store.complete(transfer) }
            assertFalse("unverified payload must not be published", File(root, "${transfer.id}.payload").exists())
            assertFalse("failed integrity validation must remove the corrupt partial", File(root, ".${transfer.id}.part").exists())

            // A failed integrity check clears partial bytes but leaves the durable
            // identity so the sender can retry the same transfer from byte zero.
            assertEquals(0L, store.begin(transfer))
            assertTrue(root.listFiles().orEmpty().any { it.name == ".${transfer.id}.json" })
            store.append(transfer, 0, bytes)
            val completed = store.complete(transfer)
            assertArrayEquals(bytes, File(completed.path).readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun recoversCommitWhenProcessStopsAfterPayloadRename() {
        val root = Files.createTempDirectory("nearlink-phone-store-commit-recovery-").toFile()
        val bytes = ByteArray(12 * 1024 + 7) { index -> (index * 11).toByte() }
        val transfer = transfer(bytes)
        try {
            // Model the durable state between renaming the complete payload and
            // persisting the completed marker in the manifest.
            File(root, ".${transfer.id}.json").writeText(
                JSONObject()
                    .put("id", transfer.id)
                    .put("senderId", transfer.senderId)
                    .put("name", transfer.name)
                    .put("contentType", transfer.contentType)
                    .put("size", transfer.size)
                    .put("sha256", transfer.sha256)
                    .put("time", transfer.time)
                    .put("completed", false)
                    .toString()
            )
            val payload = File(root, "${transfer.id}.payload")
            payload.writeBytes(bytes)

            val restartedStore = PhoneTransferStore(root)
            assertEquals(bytes.size.toLong(), restartedStore.status(transfer))
            assertArrayEquals(bytes, payload.readBytes())
            assertTrue(File(root, ".${transfer.id}.json").readText().contains("\"completed\":true"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun receivesIndependentTransfersConcurrentlyWithoutMixingBytes() {
        val root = Files.createTempDirectory("nearlink-phone-store-concurrent-").toFile()
        val store = PhoneTransferStore(root)
        val payloads = (0 until 3).map { transferIndex ->
            ByteArray(640 * 1024 + transferIndex * 17) { index -> (index * (transferIndex + 5)).toByte() }
        }
        val transfers = payloads.mapIndexed { index, bytes ->
            transfer(bytes, "%032x".format(index + 1))
        }
        val ready = CountDownLatch(transfers.size)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(transfers.size)
        try {
            val results = transfers.mapIndexed { transferIndex, transfer ->
                executor.submit<String> {
                    assertEquals(0L, store.begin(transfer))
                    ready.countDown()
                    assertTrue("concurrent transfer barrier timed out", start.await(5, TimeUnit.SECONDS))
                    val payload = payloads[transferIndex]
                    var offset = 0
                    val chunkSize = 32 * 1024
                    while (offset < payload.size) {
                        val end = minOf(payload.size, offset + chunkSize)
                        assertEquals(end.toLong(), store.append(transfer, offset.toLong(), payload.copyOfRange(offset, end)))
                        offset = end
                    }
                    store.complete(transfer).path
                }
            }

            assertTrue("all transfers should be ready before concurrent writes", ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            results.forEachIndexed { index, result ->
                assertArrayEquals(payloads[index], File(result.get(15, TimeUnit.SECONDS)).readBytes())
            }
        } finally {
            start.countDown()
            executor.shutdownNow()
            root.deleteRecursively()
        }
    }

    @Test
    fun concurrentDuplicateChunksAreCommittedOnceAndAcknowledgeTheSameOffset() {
        val root = Files.createTempDirectory("nearlink-phone-store-duplicate-chunk-").toFile()
        val store = PhoneTransferStore(root)
        val bytes = ByteArray(256 * 1024 + 31) { index -> (index * 53).toByte() }
        val transfer = transfer(bytes)
        val split = 128 * 1024
        val firstChunk = bytes.copyOfRange(0, split)
        val workerCount = 8
        val ready = CountDownLatch(workerCount)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(workerCount)
        try {
            assertEquals(0L, store.begin(transfer))
            val acknowledgements = (0 until workerCount).map {
                executor.submit<Long> {
                    ready.countDown()
                    assertTrue("duplicate chunk barrier timed out", start.await(5, TimeUnit.SECONDS))
                    store.append(transfer, 0, firstChunk)
                }
            }

            assertTrue("all duplicate sends should be ready", ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            acknowledgements.forEach { acknowledgement ->
                assertEquals("duplicate requests must report the durable next offset",
                    split.toLong(), acknowledgement.get(10, TimeUnit.SECONDS))
            }
            assertEquals(bytes.size.toLong(), store.append(transfer, split.toLong(), bytes.copyOfRange(split, bytes.size)))
            assertArrayEquals(bytes, File(store.complete(transfer).path).readBytes())
        } finally {
            start.countDown()
            executor.shutdownNow()
            root.deleteRecursively()
        }
    }

    @Test
    fun resumesIndependentTransfersConcurrentlyAfterReceiverRecreation() {
        val root = Files.createTempDirectory("nearlink-phone-store-concurrent-resume-").toFile()
        val firstStore = PhoneTransferStore(root)
        val payloads = (0 until 4).map { transferIndex ->
            ByteArray(384 * 1024 + transferIndex * 29) { index -> (index * (transferIndex + 13)).toByte() }
        }
        val transfers = payloads.mapIndexed { index, bytes ->
            transfer(bytes, "%032x".format(index + 21))
        }
        val checkpoint = 48 * 1024
        val ready = CountDownLatch(transfers.size)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(transfers.size)
        try {
            transfers.forEachIndexed { index, transfer ->
                assertEquals(0L, firstStore.begin(transfer))
                assertEquals(checkpoint.toLong(), firstStore.append(transfer, 0,
                    payloads[index].copyOfRange(0, checkpoint)))
            }

            // The sender and receiver restart between independently checkpointed transfers.
            val restartedStore = PhoneTransferStore(root)
            val results = transfers.mapIndexed { index, transfer ->
                executor.submit<String> {
                    assertEquals(checkpoint.toLong(), restartedStore.begin(transfer))
                    ready.countDown()
                    assertTrue("concurrent resume barrier timed out", start.await(5, TimeUnit.SECONDS))
                    val payload = payloads[index]
                    var offset = checkpoint
                    val chunkSize = 24 * 1024
                    while (offset < payload.size) {
                        val end = minOf(payload.size, offset + chunkSize)
                        assertEquals(end.toLong(), restartedStore.append(transfer, offset.toLong(),
                            payload.copyOfRange(offset, end)))
                        offset = end
                    }
                    restartedStore.complete(transfer).path
                }
            }

            assertTrue("all resumed transfers should reach the concurrency barrier", ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            results.forEachIndexed { index, result ->
                assertArrayEquals("resumed payload $index", payloads[index], File(result.get(15, TimeUnit.SECONDS)).readBytes())
            }
        } finally {
            start.countDown()
            executor.shutdownNow()
            root.deleteRecursively()
        }
    }

    @Test
    fun restartsSafelyWhenResumeManifestIsCorrupt() {
        val root = Files.createTempDirectory("nearlink-phone-store-corrupt-manifest-").toFile()
        val bytes = ByteArray(24 * 1024 + 5) { index -> (index * 19).toByte() }
        val transfer = transfer(bytes, "11111111111111111111111111111111")
        try {
            File(root, ".${transfer.id}.json").writeText("{ damaged json")
            File(root, ".${transfer.id}.part").writeBytes(bytes.copyOfRange(0, 4096))

            val store = PhoneTransferStore(root)
            assertEquals("unverifiable partial bytes must be discarded", 0L, store.begin(transfer))
            assertEquals(0L, File(root, ".${transfer.id}.part").length())
            store.append(transfer, 0, bytes)
            val completed = store.complete(transfer)
            assertArrayEquals(bytes, File(completed.path).readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun repairsCorruptManifestFromAValidCommittedPayload() {
        val root = Files.createTempDirectory("nearlink-phone-store-repair-manifest-").toFile()
        val bytes = ByteArray(8 * 1024 + 3) { index -> (index * 31).toByte() }
        val transfer = transfer(bytes, "22222222222222222222222222222222")
        try {
            File(root, ".${transfer.id}.json").writeText("not-json")
            val payload = File(root, "${transfer.id}.payload")
            payload.writeBytes(bytes)
            File(root, ".${transfer.id}.part").writeBytes(bytes.copyOfRange(0, 1024))

            val store = PhoneTransferStore(root)
            assertEquals("verified final bytes should be recovered as complete", bytes.size.toLong(), store.begin(transfer))
            assertEquals(bytes.size.toLong(), store.status(transfer))
            assertTrue(File(root, ".${transfer.id}.json").readText().contains("\"completed\":true"))
            assertFalse("verified completed transfer should discard stale partial bytes", File(root, ".${transfer.id}.part").exists())
            assertArrayEquals(bytes, payload.readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun discardsOrphanPartialBytesWhenManifestIsMissing() {
        val root = Files.createTempDirectory("nearlink-phone-store-orphan-part-").toFile()
        val bytes = ByteArray(18 * 1024 + 9) { index -> (index * 23).toByte() }
        val transfer = transfer(bytes, "33333333333333333333333333333333")
        try {
            // A lost manifest means there is no trustworthy way to attribute
            // these bytes to the incoming sender or file metadata.
            val orphan = File(root, ".${transfer.id}.part")
            orphan.writeBytes(bytes.copyOfRange(0, 4096))

            val store = PhoneTransferStore(root)
            assertEquals(0L, store.begin(transfer))
            assertEquals(0L, orphan.length())
            store.append(transfer, 0, bytes)
            val completed = store.complete(transfer)
            assertArrayEquals(bytes, File(completed.path).readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun prunesExpiredOrphanFilesEvenWhenNoResumeManifestExists() {
        val root = Files.createTempDirectory("nearlink-phone-store-orphan-prune-").toFile()
        val expiredId = "44444444444444444444444444444444"
        val recentId = "55555555555555555555555555555555"
        val expiredPart = File(root, ".$expiredId.part").apply { writeBytes(ByteArray(64)) }
        val recentPart = File(root, ".$recentId.part").apply { writeBytes(ByteArray(64)) }
        val expiredManifestTemp = File(root, ".$expiredId.manifest.tmp").apply { writeText("partial") }
        try {
            val oldTimestamp = System.currentTimeMillis() - 2L * 24 * 60 * 60 * 1000
            assertTrue(expiredPart.setLastModified(oldTimestamp))
            assertTrue(expiredManifestTemp.setLastModified(oldTimestamp))

            PhoneTransferStore(root)

            assertFalse("stale orphan bytes must be pruned even with an empty manifest set", expiredPart.exists())
            assertFalse("stale temporary manifests must be pruned without a completed transfer", expiredManifestTemp.exists())
            assertTrue("recent orphan bytes remain protected by the grace period", recentPart.exists())
        } finally {
            root.deleteRecursively()
        }
    }

    private fun transfer(bytes: ByteArray, id: String = "0123456789abcdef0123456789abcdef") = PhoneTransferStore.Transfer(
        id = id,
        senderId = "sender-device",
        name = "resume-check.bin",
        contentType = "application/octet-stream",
        size = bytes.size.toLong(),
        sha256 = sha256(bytes),
        time = 1_800_000_000_000L
    )

    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }
}
