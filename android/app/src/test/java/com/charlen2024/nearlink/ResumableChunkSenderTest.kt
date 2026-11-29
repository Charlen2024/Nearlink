package com.charlen2024.nearlink

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ResumableChunkSenderTest {
    @Test
    fun lostAcknowledgementUsesReceiverDurableOffset() {
        val sends = AtomicInteger()
        var durableOffset = 0L
        val progress = mutableListOf<Long>()
        val sender = sender(
            send = { offset, bytes ->
                sends.incrementAndGet()
                durableOffset = offset + bytes.size
                throw IOException("acknowledgement lost after durable write")
            },
            status = { ResumableChunkSender.Status(durableOffset) },
            progress = progress::add
        )

        val result = sender.send(0, byteArrayOf(1, 2, 3, 4))

        assertEquals(ResumableChunkSender.Status(4), result)
        assertEquals(1, sends.get())
        assertEquals(listOf(4L), progress)
    }

    @Test
    fun resumesFromPartialProgressInsideChunk() {
        val result = sender(
            send = { _, _ -> throw IOException("connection closed during chunk") },
            status = { ResumableChunkSender.Status(11) }
        ).send(4, ByteArray(16))

        assertEquals(ResumableChunkSender.Status(11), result)
    }

    @Test
    fun retriesSameChunkWhenReceiverHasNoDurableProgress() {
        val sends = AtomicInteger()
        val statuses = AtomicInteger()
        val result = sender(
            send = { offset, bytes ->
                if (sends.incrementAndGet() == 1) throw IOException("failed before write")
                offset + bytes.size
            },
            status = { statuses.incrementAndGet(); ResumableChunkSender.Status(5) }
        ).send(5, byteArrayOf(8, 7, 6))

        assertEquals(ResumableChunkSender.Status(8), result)
        assertEquals(2, sends.get())
        assertEquals(1, statuses.get())
    }

    @Test
    fun reportsCompletedTransferAfterAmbiguousChunkResponse() {
        val result = sender(
            send = { _, _ -> throw IOException("receiver committed before disconnect") },
            status = { ResumableChunkSender.Status(4, completed = true) }
        ).send(0, byteArrayOf(1, 2, 3, 4))

        assertEquals(ResumableChunkSender.Status(4, completed = true), result)
    }

    @Test
    fun reconcilesDurableChunkAfterFinalAcknowledgementIsLost() {
        val sends = AtomicInteger()
        val statuses = AtomicInteger()
        val result = sender(
            send = { _, _ -> sends.incrementAndGet(); throw IOException("acknowledgement lost") },
            status = {
                if (statuses.incrementAndGet() == 8) ResumableChunkSender.Status(4)
                else ResumableChunkSender.Status(0)
            }
        ).send(0, byteArrayOf(1, 2, 3, 4))

        assertEquals(ResumableChunkSender.Status(4), result)
        assertEquals(8, sends.get())
        assertEquals("the final ambiguous attempt must reconcile the durable offset", 8, statuses.get())
    }

    @Test
    fun resetsRetryBudgetWhenRouteChangesRepeatedly() {
        val generation = AtomicLong(1)
        val sends = AtomicInteger()
        val result = sender(
            generation = generation::get,
            send = { offset, bytes ->
                if (sends.incrementAndGet() <= 9) {
                    generation.incrementAndGet()
                    throw IOException("route changed")
                }
                offset + bytes.size
            },
            status = { ResumableChunkSender.Status(0) }
        ).send(0, byteArrayOf(1, 2, 3, 4))

        assertEquals(ResumableChunkSender.Status(4), result)
        assertEquals(10, sends.get())
    }

    @Test
    fun rejectsInvalidAcknowledgementAndPermanentErrorsWithoutStatusRetry() {
        assertThrows(InvalidChunkStatusException::class.java) {
            sender(
                send = { _, _ -> 9 },
                status = { ResumableChunkSender.Status(0) },
                permanent = { it is InvalidChunkStatusException }
            ).send(0, byteArrayOf(1, 2, 3, 4))
        }

        val failure = IOException("permanent receiver rejection")
        val statuses = AtomicInteger()
        assertThrows(IOException::class.java) {
            sender(
                send = { _, _ -> throw failure },
                status = { statuses.incrementAndGet(); ResumableChunkSender.Status(0) },
                permanent = { it === failure }
            ).send(0, byteArrayOf(1))
        }
        assertEquals(0, statuses.get())
    }

    @Test
    fun doesNotRetryPermanentStatusRejection() {
        val rejection = IOException("transfer metadata rejected")
        val statuses = AtomicInteger()
        val sender = sender(
            send = { _, _ -> throw IOException("acknowledgement lost") },
            status = { statuses.incrementAndGet(); throw rejection },
            permanent = { it === rejection }
        )

        val observed = assertThrows(IOException::class.java) {
            sender.send(0, byteArrayOf(1, 2, 3, 4))
        }

        assertEquals(rejection, observed)
        assertEquals("permanent status rejection must not be retried", 1, statuses.get())
    }

    private fun sender(
        generation: () -> Long = { 1 },
        send: (Long, ByteArray) -> Long,
        status: () -> ResumableChunkSender.Status,
        progress: (Long) -> Unit = {},
        permanent: (Exception) -> Boolean = { false }
    ) = ResumableChunkSender(
        networkGeneration = generation,
        sendChunk = send,
        queryStatus = status,
        isPermanentFailure = permanent,
        waitBeforeRetry = { _, _ -> },
        onOffsetAdvanced = progress
    )
}
