package com.charlen2024.nearlink

import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PhoneSocketChunkSenderTest {
    @Test
    fun lostAcknowledgementResumesAtReceiverDurableOffset() {
        val bytes = byteArrayOf(1, 2, 3, 4)
        var durableOffset = 0L
        val sendCount = AtomicInteger()
        val progress = mutableListOf<Long>()
        val sender = PhoneSocketChunkSender(
            networkGeneration = { 1 },
            sendChunk = { offset, chunk ->
                sendCount.incrementAndGet()
                durableOffset = offset + chunk.size
                throw IOException("receiver stored bytes but ack was lost")
            },
            queryOffset = { durableOffset },
            onOffsetAdvanced = progress::add
        )

        assertEquals(4L, sender.send(0, bytes))
        assertEquals(1, sendCount.get())
        assertEquals(listOf(4L), progress)
    }

    @Test
    fun resumesFromPartialDurableProgressWithinChunk() {
        val bytes = ByteArray(16) { it.toByte() }
        val progress = mutableListOf<Long>()
        val sender = PhoneSocketChunkSender(
            networkGeneration = { 2 },
            sendChunk = { _, _ -> throw IOException("connection ended during chunk") },
            queryOffset = { 11 },
            onOffsetAdvanced = progress::add
        )

        assertEquals(11L, sender.send(4, bytes))
        assertEquals(listOf(11L), progress)
    }

    @Test
    fun retriesSameChunkWhenReceiverDidNotAdvance() {
        val bytes = byteArrayOf(8, 7, 6)
        val sends = AtomicInteger()
        val statuses = AtomicInteger()
        val sender = PhoneSocketChunkSender(
            networkGeneration = { 3 },
            sendChunk = { offset, chunk ->
                if (sends.incrementAndGet() == 1) throw IOException("connection failed before write")
                offset + chunk.size
            },
            queryOffset = { statuses.incrementAndGet(); 5 },
            waitBeforeRetry = { _, _ -> }
        )

        assertEquals(8L, sender.send(5, bytes))
        assertEquals(2, sends.get())
        assertEquals(1, statuses.get())
    }

    @Test
    fun routeChangesResetTheBoundedRetryBudget() {
        val generation = AtomicLong(1)
        val sends = AtomicInteger()
        val sender = PhoneSocketChunkSender(
            networkGeneration = generation::get,
            sendChunk = { offset, chunk ->
                val attempt = sends.incrementAndGet()
                if (attempt <= 9) {
                    generation.incrementAndGet()
                    throw IOException("route changed")
                }
                offset + chunk.size
            },
            queryOffset = { 0 },
            waitBeforeRetry = { _, _ -> }
        )

        assertEquals(4L, sender.send(0, byteArrayOf(1, 2, 3, 4)))
        assertEquals("more than eight route handoffs should not exhaust the stable-route budget", 10, sends.get())
    }

    @Test
    fun reconcilesDurableChunkAfterFinalAcknowledgementIsLost() {
        val sends = AtomicInteger()
        val statuses = AtomicInteger()
        val sender = PhoneSocketChunkSender(
            networkGeneration = { 1 },
            sendChunk = { _, _ -> sends.incrementAndGet(); throw IOException("acknowledgement lost") },
            queryOffset = {
                statuses.incrementAndGet()
                if (statuses.get() == 8) 4 else 0
            },
            waitBeforeRetry = { _, _ -> }
        )

        assertEquals(4L, sender.send(0, byteArrayOf(1, 2, 3, 4)))
        assertEquals(8, sends.get())
        assertEquals("every ambiguous attempt, including the final one, must reconcile", 8, statuses.get())
    }

    @Test
    fun rejectsStatusOutsideCurrentChunkAndDoesNotAcceptPermanentFailure() {
        val invalidOffsetSender = PhoneSocketChunkSender(
            networkGeneration = { 1 },
            sendChunk = { _, _ -> throw IOException("ambiguous failure") },
            queryOffset = { 5 },
            waitBeforeRetry = { _, _ -> }
        )
        assertThrows(IOException::class.java) { invalidOffsetSender.send(0, byteArrayOf(1, 2, 3, 4)) }

        val permanentFailure = IOException("invalid transfer metadata")
        val statusRequests = AtomicInteger()
        val permanentSender = PhoneSocketChunkSender(
            networkGeneration = { 1 },
            sendChunk = { _, _ -> throw permanentFailure },
            queryOffset = { statusRequests.incrementAndGet(); 0 },
            isPermanentFailure = { it === permanentFailure }
        )
        assertThrows(IOException::class.java) { permanentSender.send(0, byteArrayOf(1)) }
        assertEquals("permanent receiver rejection must not trigger a status retry", 0, statusRequests.get())
    }

    @Test
    fun doesNotRetryWhenStatusQueryReturnsPermanentRejection() {
        val permanentStatusFailure = IOException("receiver rejected transfer status")
        val statusRequests = AtomicInteger()
        val sends = AtomicInteger()
        val sender = PhoneSocketChunkSender(
            networkGeneration = { 1 },
            sendChunk = { _, _ -> sends.incrementAndGet(); throw IOException("chunk acknowledgement lost") },
            queryOffset = { statusRequests.incrementAndGet(); throw permanentStatusFailure },
            isPermanentFailure = { it === permanentStatusFailure },
            waitBeforeRetry = { _, _ -> }
        )

        val error = assertThrows(IOException::class.java) { sender.send(0, byteArrayOf(1, 2, 3)) }

        assertEquals("status rejection should be surfaced directly", permanentStatusFailure, error)
        assertEquals("do not resend a chunk after a permanent status rejection", 1, sends.get())
        assertEquals(1, statusRequests.get())
    }

    @Test
    fun doesNotRetryWhenStatusOffsetIsOutsideCurrentChunk() {
        val statusRequests = AtomicInteger()
        val sends = AtomicInteger()
        val sender = PhoneSocketChunkSender(
            networkGeneration = { 1 },
            sendChunk = { _, _ -> sends.incrementAndGet(); throw IOException("chunk acknowledgement lost") },
            queryOffset = { statusRequests.incrementAndGet(); 99 },
            waitBeforeRetry = { _, _ -> }
        )

        assertThrows(InvalidChunkStatusException::class.java) {
            sender.send(0, byteArrayOf(1, 2, 3))
        }

        assertEquals("an invalid durable offset must fail immediately", 1, statusRequests.get())
        assertEquals(1, sends.get())
    }

    @Test
    fun propagatesCancellationDuringStatusReconciliationWithoutResending() {
        val statusRequests = AtomicInteger()
        val sends = AtomicInteger()
        val cancellation = CancellationException("transfer cancelled")
        val sender = PhoneSocketChunkSender(
            networkGeneration = { 1 },
            sendChunk = { _, _ -> sends.incrementAndGet(); throw IOException("chunk acknowledgement lost") },
            queryOffset = { statusRequests.incrementAndGet(); throw cancellation },
            waitBeforeRetry = { _, _ -> }
        )

        val error = assertThrows(CancellationException::class.java) {
            sender.send(0, byteArrayOf(1, 2, 3))
        }

        assertEquals(cancellation, error)
        assertEquals("cancellation should stop status retries", 1, statusRequests.get())
        assertEquals("cancellation should stop chunk retries", 1, sends.get())
    }
}
