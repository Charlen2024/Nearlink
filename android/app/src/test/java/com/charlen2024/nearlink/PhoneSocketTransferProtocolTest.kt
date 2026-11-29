package com.charlen2024.nearlink

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PhoneSocketTransferProtocolTest {
    @Test
    fun transfersEmptyFilesWithoutSendingAChunk() {
        val repositoryRoot = File(System.getProperty("nearlink.repositoryRoot") ?: error("missing repository root"))
        val vector = JSONObject(File(repositoryRoot, "docs/transfer-protocol-v2-vectors.json").readText(Charsets.UTF_8))
        val root = Files.createTempDirectory("nearlink-phone-empty-transfer-").toFile()
        try {
            val store = PhoneTransferStore(root)
            val protocol = PhoneSocketTransferProtocol(store)
            val transferId = vector.getString("emptyFileTransferId")
            val metadata = JSONObject().put("protocolVersion", 2).put("transferId", transferId)
                .put("fromId", vector.getString("senderId")).put("name", "empty.bin")
                .put("contentType", "application/octet-stream").put("size", 0)
                .put("sha256", vector.getString("emptyFileSha256")).put("time", 1_800_000_000_000L)
            PhoneSocketProtocolTestServer(protocol, vector.getString("senderId")).use { server ->
                val start = server.exchange(JSONObject(metadata.toString()).put("type", "file-start"))
                assertTrue(start.optString("error"), start.getBoolean("ok"))
                assertEquals(0L, start.getLong("offset"))
                val complete = server.exchange(JSONObject(metadata.toString()).put("type", "file-complete"))
                assertTrue(complete.optString("error"), complete.getBoolean("ok"))
                assertEquals(0L, complete.getLong("offset"))
            }
            assertEquals(0L, File(root, "$transferId.payload").length())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun resumesAcrossReconnectWhenSenderDisplayNameChanges() {
        val repositoryRoot = File(System.getProperty("nearlink.repositoryRoot") ?: error("missing repository root"))
        val vector = JSONObject(File(repositoryRoot, "docs/transfer-protocol-v2-vectors.json").readText(Charsets.UTF_8))
        val bytes = "resumable display name".toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02X".format(it.toInt() and 0xff) }
        val senderId = vector.getString("senderId")
        val transferId = "1234567890abcdef1234567890abcdef"
        val root = Files.createTempDirectory("nearlink-phone-display-name-resume-").toFile()
        try {
            val store = PhoneTransferStore(root)
            var completedSenderName = ""
            val protocol = PhoneSocketTransferProtocol(store) { _, _, senderName -> completedSenderName = senderName }
            val metadata = JSONObject().put("protocolVersion", 2).put("transferId", transferId)
                .put("fromId", senderId).put("name", "display-name.bin")
                .put("contentType", "application/octet-stream").put("size", bytes.size)
                .put("sha256", digest).put("time", 1_800_000_000_000L)
            val split = 7

            PhoneSocketProtocolTestServer(protocol, senderId, "Sender before rename").use { firstConnection ->
                assertTrue(firstConnection.exchange(JSONObject(metadata.toString()).put("type", "file-start"))
                    .getBoolean("ok"))
                val start = JSONObject(metadata.toString()).put("type", "file-chunk")
                    .put("offset", 0).put("chunkSize", split)
                assertEquals(split.toLong(), firstConnection.exchange(start, bytes.copyOfRange(0, split))
                    .getLong("offset"))
            }

            PhoneSocketProtocolTestServer(protocol, senderId, vector.getString("renamedSenderName")).use { reconnected ->
                val status = reconnected.exchange(JSONObject(metadata.toString()).put("type", "file-status"))
                assertTrue(status.optString("error"), status.getBoolean("ok"))
                assertEquals("renamed sender must continue from the existing durable offset", split.toLong(), status.getLong("offset"))
                val remainder = bytes.copyOfRange(split, bytes.size)
                assertEquals(bytes.size.toLong(), reconnected.exchange(JSONObject(metadata.toString())
                    .put("type", "file-chunk").put("offset", split).put("chunkSize", remainder.size), remainder)
                    .getLong("offset"))
                assertTrue(reconnected.exchange(JSONObject(metadata.toString()).put("type", "file-complete"))
                    .getBoolean("ok"))
            }
            assertEquals(vector.getString("renamedSenderName"), completedSenderName)
            assertArrayEquals(bytes, File(root, "$transferId.payload").readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun treatsTcpResetDuringChunkReadAsRetryableAndKeepsDurableOffset() {
        val root = Files.createTempDirectory("nearlink-phone-socket-reset-").toFile()
        try {
            val store = PhoneTransferStore(root)
            val protocol = PhoneSocketTransferProtocol(store)
            val bytes = ByteArray(32) { it.toByte() }
            val transfer = PhoneTransferStore.Transfer(
                id = "0123456789abcdef0123456789abcdef",
                senderId = "reset-sender",
                name = "reset.bin",
                contentType = "application/octet-stream",
                size = bytes.size.toLong(),
                sha256 = MessageDigest.getInstance("SHA-256").digest(bytes)
                    .joinToString("") { "%02x".format(it.toInt() and 0xff) },
                time = 1_800_000_000_000L
            )
            fun request(type: String, offset: Long = 0) = JSONObject()
                .put("protocolVersion", 2).put("type", type).put("transferId", transfer.id)
                .put("name", transfer.name).put("contentType", transfer.contentType)
                .put("size", transfer.size).put("sha256", transfer.sha256).put("time", transfer.time)
                .put("offset", offset)

            val start = protocol.handle(request("file-start"), DataInputStream(ByteArrayInputStream(byteArrayOf())),
                transfer.senderId, "Reset sender")
            assertTrue(start.optBoolean("ok"))

            val partialLength = 11
            val resetInput = object : InputStream() {
                private val prefix = ByteArrayInputStream(bytes, 0, partialLength)

                override fun read(): Int {
                    val value = prefix.read()
                    if (value >= 0) return value
                    throw SocketException("Connection reset")
                }

                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    val count = prefix.read(buffer, offset, minOf(length, partialLength))
                    if (count >= 0) return count
                    throw SocketException("Connection reset")
                }
            }
            val interrupted = protocol.handle(
                request("file-chunk").put("chunkSize", bytes.size),
                DataInputStream(resetInput), transfer.senderId, "Reset sender"
            )
            assertFalse("an interrupted request must not be acknowledged", interrupted.optBoolean("ok"))
            assertTrue("TCP RST should be classified as a retryable transport failure", interrupted.optBoolean("retryable"))

            val status = protocol.handle(request("file-status"), DataInputStream(ByteArrayInputStream(byteArrayOf())),
                transfer.senderId, "Reset sender")
            assertTrue(status.optBoolean("ok"))
            assertEquals("partial, uncommitted bytes must not advance the durable checkpoint", 0L, status.getLong("offset"))

            val retried = protocol.handle(
                request("file-chunk").put("chunkSize", bytes.size),
                DataInputStream(ByteArrayInputStream(bytes)), transfer.senderId, "Reset sender"
            )
            assertTrue(retried.optString("error"), retried.optBoolean("ok"))
            assertEquals(bytes.size.toLong(), retried.getLong("offset"))
            val completed = protocol.handle(request("file-complete"), DataInputStream(ByteArrayInputStream(byteArrayOf())),
                transfer.senderId, "Reset sender")
            assertTrue(completed.optString("error"), completed.optBoolean("ok"))
            assertArrayEquals(bytes, File(store.complete(transfer).path).readBytes())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun rejectsInvalidFrameLengthsBeforeReadingPayload() {
        for (length in listOf(0, -1, 16 * 1024 + 1)) {
            val input = DataInputStream(ByteArrayInputStream(ByteArray(4).also {
                java.nio.ByteBuffer.wrap(it).putInt(length)
            }))

            val error = assertThrows(IOException::class.java) { PhoneSocketFrame.readFrame(input) }

            assertTrue("invalid frame length must be rejected before payload read", error.message.orEmpty().contains("帧长度"))
            assertEquals("no payload bytes should be consumed", 0, input.available())
        }
    }

    @Test
    fun servesSharedProtocolVectorThroughProductionSocketFrames() {
        val repositoryRoot = File(System.getProperty("nearlink.repositoryRoot") ?: error("missing repository root"))
        val vector = JSONObject(File(repositoryRoot, "docs/transfer-protocol-v2-vectors.json")
            .readText(Charsets.UTF_8))
        val bytes = Base64.getDecoder().decode(vector.getString("payloadBase64"))
        val sha256 = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        assertEquals(vector.getString("sha256").lowercase(), sha256)
        val senderId = vector.getString("senderId")
        val transferId = vector.getString("id")
        val root = Files.createTempDirectory("nearlink-phone-socket-protocol-").toFile()
        var completionCallbackAttempts = 0
        var successfulCompletionCallbacks = 0
        var failNextCompletionCallback = false
        var completionTimestamp = 0L
        val completedHistoryIds = mutableSetOf<String>()
        try {
            val store = PhoneTransferStore(root)
            val protocol = PhoneSocketTransferProtocol(store) { transfer, _, _ ->
                completionCallbackAttempts++
                if (failNextCompletionCallback) {
                    failNextCompletionCallback = false
                    throw IOException("simulated history persistence failure")
                }
                successfulCompletionCallbacks++
                completedHistoryIds += transfer.id
                completionTimestamp = transfer.time
            }
            val metadata = JSONObject()
                .put("protocolVersion", 2)
                .put("transferId", transferId)
                .put("fromId", senderId)
                .put("name", vector.getString("name"))
                .put("contentType", vector.getString("contentType"))
                .put("size", bytes.size)
                .put("sha256", vector.getString("sha256"))
                .put("time", 1_800_000_000_000L)

            PhoneSocketProtocolTestServer(protocol, senderId).use { server ->
            fun exchange(base: JSONObject, command: String, offset: Long? = null,
                body: ByteArray? = null, time: Long? = null): JSONObject {
                val header = JSONObject(base.toString()).put("type", command)
                if (offset != null) header.put("offset", offset)
                if (body != null) header.put("chunkSize", body.size)
                if (time != null) header.put("time", time)
                return server.exchange(header, body)
            }

            fun request(command: String, offset: Long? = null, body: ByteArray? = null, time: Long? = null) =
                exchange(metadata, command, offset, body, time)

            val malformedDigestMetadata = JSONObject(metadata.toString())
                .put("transferId", vector.getString("malformedDigestTransferId"))
                .put("sha256", vector.getString("malformedSha256"))
            val malformedDigestStart = exchange(malformedDigestMetadata, "file-start")
            assertFalse("socket adapter must reject malformed SHA-256 before creating receiver state",
                malformedDigestStart.getBoolean("ok"))
            assertFalse("malformed SHA-256 is a permanent protocol error",
                malformedDigestStart.optBoolean("retryable"))
            assertFalse(File(root, "${malformedDigestMetadata.getString("transferId")}.json").exists())
            assertFalse(File(root, "${malformedDigestMetadata.getString("transferId")}.part").exists())

            fun assertAck(response: JSONObject, expectedOffset: Long) {
                assertTrue(response.optString("error"), response.optBoolean("ok"))
                assertEquals(2, response.getInt("protocolVersion"))
                assertEquals(expectedOffset, response.getLong("offset"))
            }

            assertAck(request("file-start"), 0)
            val initialStatus = request("file-status")
            assertFalse("a new resumable transfer is not completed", initialStatus.optBoolean("completed"))
            for (invalidChunkSize in listOf(0, -1, PhoneTransferStore.chunkLimit + 1)) {
                val invalidChunk = JSONObject(metadata.toString())
                    .put("type", "file-chunk").put("offset", 0).put("chunkSize", invalidChunkSize)
                val rejected = server.exchange(invalidChunk, timeoutMillis = 1000)
                assertFalse("chunk length $invalidChunkSize must be rejected before body read", rejected.optBoolean("ok"))
                assertFalse("invalid chunk sizes are permanent protocol errors", rejected.optBoolean("retryable"))
                assertAck(request("file-status"), 0)
            }
            val truncatedHeader = JSONObject(metadata.toString())
                .put("type", "file-chunk").put("offset", 0).put("chunkSize", 3)
            val truncatedAck = server.exchangeTruncated(truncatedHeader, byteArrayOf(1, 2))
            assertFalse("an incomplete TCP body must not be acknowledged", truncatedAck.getBoolean("ok"))
            assertTrue("an incomplete TCP body is a retryable transport failure", truncatedAck.getBoolean("retryable"))
            assertAck(request("file-status"), 0)

            val chunks = vector.getJSONArray("chunks")
            for (index in 0 until 2) {
                val chunk = chunks.getJSONObject(index)
                val offset = chunk.getInt("offset")
                val length = chunk.getInt("length")
                assertAck(request("file-chunk", offset.toLong(), bytes.copyOfRange(offset, offset + length)),
                    chunk.getLong("nextOffset"))
            }

            val incompleteOffset = vector.getLong("incompleteCompletionOffset")
            assertAck(request("file-status"), incompleteOffset)
            val conflictingMetadata = JSONObject(metadata.toString()).put("name", vector.getString("conflictingName"))
            val conflict = exchange(conflictingMetadata, "file-start")
            assertFalse("socket adapter must reject conflicting immutable metadata", conflict.getBoolean("ok"))
            val incomplete = request("file-complete")
            assertFalse("socket adapter must reject incomplete completion", incomplete.getBoolean("ok"))
            assertFalse("incomplete completion is a permanent protocol-state error", incomplete.optBoolean("retryable"))
            assertAck(request("file-status"), incompleteOffset)

            val duplicateIndex = vector.getInt("duplicateChunkIndex")
            val duplicate = chunks.getJSONObject(duplicateIndex)
            val duplicateOffset = duplicate.getInt("offset")
            val duplicateLength = duplicate.getInt("length")
            assertAck(request("file-chunk", duplicateOffset.toLong(),
                bytes.copyOfRange(duplicateOffset, duplicateOffset + duplicateLength)),
                vector.getLong("duplicateAckOffset"))

            val conflicting = request("file-chunk", duplicateOffset.toLong(),
                Base64.getDecoder().decode(vector.getString("mismatchedReplayBase64")))
            assertFalse("conflicting duplicate must be rejected", conflicting.getBoolean("ok"))
            val gap = request("file-chunk", vector.getLong("gapOffset"),
                Base64.getDecoder().decode(vector.getString("gapChunkBase64")))
            assertFalse("out-of-order chunk must be rejected", gap.getBoolean("ok"))

            val last = chunks.getJSONObject(2)
            val lastOffset = last.getInt("offset")
            val lastChunk = bytes.copyOfRange(lastOffset, bytes.size)
            val chunkSender = PhoneSocketChunkSender(
                networkGeneration = { 1 },
                sendChunk = { offset, chunk ->
                    server.exchangeChunkAndLoseAcknowledgement(
                        JSONObject(metadata.toString()).put("type", "file-chunk")
                            .put("offset", offset).put("chunkSize", chunk.size), chunk
                    ).getLong("offset")
                },
                queryOffset = { request("file-status").getLong("offset") },
                waitBeforeRetry = { _, _ -> }
            )
            assertEquals(last.getLong("nextOffset"), chunkSender.send(lastOffset.toLong(), lastChunk))
            failNextCompletionCallback = true
            val historyFailure = request("file-complete")
            assertFalse("history persistence failure should not be acknowledged as permanent", historyFailure.getBoolean("ok"))
            assertTrue("sender should retry completion after receiver history persistence failure", historyFailure.getBoolean("retryable"))
            val committedStatus = request("file-status")
            assertAck(committedStatus, bytes.size.toLong())
            assertTrue("receiver exposes its durable completed state separately from a full partial offset",
                committedStatus.optBoolean("completed"))
            val completeHeader = JSONObject(metadata.toString()).put("type", "file-complete")
            val completeRequests = AtomicInteger()
            val routeGeneration = AtomicInteger(1)
            val completionSender = PhoneSocketRequestSender(
                networkGeneration = { routeGeneration.get().toLong() },
                sendPacket = {
                    if (completeRequests.incrementAndGet() == 1) {
                        try { server.exchangeCompletionAndLoseAcknowledgement(completeHeader) }
                        finally { routeGeneration.incrementAndGet() }
                    } else server.exchange(completeHeader)
                },
                isPermanentFailure = { it is InvalidChunkStatusException },
                retryDelayMillis = { 0 },
                waitBeforeRetry = { _, _ -> },
                maxAttempts = 1
            )
            assertAck(completionSender.execute(), bytes.size.toLong())
            assertEquals("lost completion acknowledgement during a route handoff should retry the same request", 2, completeRequests.get())
            assertEquals(metadata.getLong("time"), completionTimestamp)
            assertAck(request("file-complete", time = metadata.getLong("time") + 60_000), bytes.size.toLong())
            assertEquals("completion retry must retain the original presentation time",
                metadata.getLong("time"), completionTimestamp)
            assertEquals("completion callback retries after persistence failure and a lost ACK", 4, completionCallbackAttempts)
            assertEquals("duplicate completion remains one history record", 1, completedHistoryIds.size)
            assertEquals("all later completion retries observe the committed file", 3, successfulCompletionCallbacks)
            val completed = File(root, "$transferId.payload")
            assertArrayEquals(bytes, completed.readBytes())

            val invalidMetadata = JSONObject(metadata.toString())
                .put("transferId", vector.getString("invalidDigestTransferId"))
                .put("sha256", vector.getString("invalidSha256"))
            assertAck(exchange(invalidMetadata, "file-start"), 0)
            assertAck(exchange(invalidMetadata, "file-chunk", 0, bytes), bytes.size.toLong())
            val invalidCompletion = exchange(invalidMetadata, "file-complete")
            assertFalse("socket adapter must reject a digest mismatch", invalidCompletion.getBoolean("ok"))
            assertAck(exchange(invalidMetadata, "file-status"), 0)
            assertFalse("socket adapter must not publish a digest-mismatched payload",
                File(root, "${invalidMetadata.getString("transferId")}.payload").exists())
            }
        } finally {
            root.deleteRecursively()
        }
    }

    private class PhoneSocketProtocolTestServer(
        private val protocol: PhoneSocketTransferProtocol,
        private val senderId: String,
        private val senderName: String = "Shared vector sender"
    ) : AutoCloseable {
        private val listener = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
        private val executor = Executors.newSingleThreadExecutor()
        private val droppedChunkReached = CountDownLatch(1)
        private val releaseDroppedResponse = CountDownLatch(1)
        private val droppedResponseFinished = CountDownLatch(1)
        @Volatile private var dropNextChunkAcknowledgement = false
        @Volatile private var dropNextCompletionAcknowledgement = false

        init {
            executor.submit {
                while (!listener.isClosed) {
                    try {
                        listener.accept().use { socket ->
                            socket.soTimeout = 5000
                            val input = DataInputStream(socket.getInputStream())
                            val output = DataOutputStream(socket.getOutputStream())
                            val header = PhoneSocketFrame.readFrame(input)
                            val response = protocol.handle(header, input, senderId, senderName)
                            if (header.optString("type") == "file-complete" && dropNextCompletionAcknowledgement) {
                                dropNextCompletionAcknowledgement = false
                                return@use
                            }
                            if (header.optString("type") == "file-chunk" && dropNextChunkAcknowledgement) {
                                dropNextChunkAcknowledgement = false
                                droppedChunkReached.countDown()
                                if (!releaseDroppedResponse.await(5, TimeUnit.SECONDS))
                                    throw java.io.IOException("test did not release dropped response")
                                droppedResponseFinished.countDown()
                                return@use
                            }
                            PhoneSocketFrame.writeFrame(output, response)
                            output.flush()
                        }
                    } catch (error: Exception) {
                        if (!listener.isClosed) throw error
                    }
                }
            }
        }

        fun exchange(header: JSONObject, body: ByteArray? = null, timeoutMillis: Int = 5000): JSONObject {
            Socket(InetAddress.getLoopbackAddress(), listener.localPort).use { socket ->
                socket.soTimeout = timeoutMillis
                val output = DataOutputStream(socket.getOutputStream())
                PhoneSocketFrame.writeFrame(output, header, 16 * 1024)
                if (body != null) output.write(body)
                output.flush()
                return PhoneSocketFrame.readFrame(DataInputStream(socket.getInputStream()), 8 * 1024)
            }
        }

        fun exchangeTruncated(header: JSONObject, partialBody: ByteArray): JSONObject {
            Socket(InetAddress.getLoopbackAddress(), listener.localPort).use { socket ->
                socket.soTimeout = 5000
                val output = DataOutputStream(socket.getOutputStream())
                PhoneSocketFrame.writeFrame(output, header, 16 * 1024)
                output.write(partialBody)
                output.flush()
                socket.shutdownOutput()
                return PhoneSocketFrame.readFrame(DataInputStream(socket.getInputStream()), 8 * 1024)
            }
        }

        fun exchangeChunkAndLoseAcknowledgement(header: JSONObject, body: ByteArray): JSONObject {
            dropNextChunkAcknowledgement = true
            try {
                Socket(InetAddress.getLoopbackAddress(), listener.localPort).use { socket ->
                socket.soTimeout = 5000
                val output = DataOutputStream(socket.getOutputStream())
                PhoneSocketFrame.writeFrame(output, header, 16 * 1024)
                output.write(body)
                output.flush()
                assertTrue("receiver must persist the chunk before its acknowledgement is dropped",
                    droppedChunkReached.await(5, TimeUnit.SECONDS))
                    releaseDroppedResponse.countDown()
                    assertTrue("server should close the response path before retry", droppedResponseFinished.await(5, TimeUnit.SECONDS))
                    return PhoneSocketFrame.readFrame(DataInputStream(socket.getInputStream()), 8 * 1024)
                }
            } finally {
                releaseDroppedResponse.countDown()
            }
        }

        fun exchangeCompletionAndLoseAcknowledgement(header: JSONObject): JSONObject {
            dropNextCompletionAcknowledgement = true
            return exchange(header)
        }

        override fun close() {
            listener.close()
            executor.shutdownNow()
            executor.awaitTermination(5, TimeUnit.SECONDS)
        }
    }
}
