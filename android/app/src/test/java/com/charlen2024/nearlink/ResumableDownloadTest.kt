package com.charlen2024.nearlink

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ResumableDownloadTest {
    @Test
    fun downloadsAnEmptyFileAndVerifiesItsDigest() {
        val server = MockWebServer()
        server.enqueue(MockResponse()
            .setHeader("X-Nearlink-SHA256", "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855")
            .setBody(Buffer()))
        server.start()
        val tempDirectory = Files.createTempDirectory("nearlink-empty-download-").toFile()
        val destination = File(tempDirectory, "empty.bin")
        try {
            val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
            ResumableDownload.download(
                clientProvider = { client },
                urlProvider = { server.url("/empty").toString() },
                resumeIdentity = "empty-download-vector",
                storageDirectory = File(tempDirectory, "partials"),
                expectedSize = 0,
                openDestination = { FileOutputStream(destination) },
                rollbackDestination = { destination.delete() }
            )
            assertTrue(destination.isFile)
            assertEquals(0L, destination.length())
            assertEquals(null, server.takeRequest(1, TimeUnit.SECONDS)?.getHeader("Range"))
        } finally {
            server.shutdown()
            tempDirectory.deleteRecursively()
        }
    }

    @Test
    fun replacesSavedPartialWhenServerIgnoresRange() {
        val payload = ByteArray(128 * 1024 + 37) { index -> (index * 31 + 7).toByte() }
        val stalePrefix = ByteArray(8192) { index -> (index * 13).toByte() }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(payload)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val server = MockWebServer()
        server.enqueue(MockResponse()
            .setHeader("X-Nearlink-SHA256", sha256)
            .setBody(Buffer().write(payload)))
        server.start()

        val tempDirectory = Files.createTempDirectory("nearlink-download-ignored-range-").toFile()
        val partialDirectory = File(tempDirectory, "partials")
        val destination = File(tempDirectory, "ignored-range.bin")
        val identity = "ignored-range-download-verification"
        val key = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val partial = File(partialDirectory, "$key.part")
        partialDirectory.mkdirs()
        partial.writeBytes(stalePrefix)

        try {
            val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
            ResumableDownload.download(
                clientProvider = { client },
                urlProvider = { server.url("/file").toString() },
                resumeIdentity = identity,
                storageDirectory = partialDirectory,
                expectedSize = payload.size.toLong(),
                openDestination = { FileOutputStream(destination) },
                rollbackDestination = { destination.delete() }
            )

            assertEquals("client should request the saved continuation offset", "bytes=8192-",
                server.takeRequest(1, TimeUnit.SECONDS)?.getHeader("Range"))
            assertArrayEquals("full 200 response should replace, not append to, the stale prefix",
                payload, destination.readBytes())
            assertFalse("successful full response should remove the saved partial", partial.exists())
        } finally {
            server.shutdown()
            tempDirectory.deleteRecursively()
        }
    }

    @Test
    fun serializesConcurrentDownloadsSharingOneCheckpoint() {
        val payload = ByteArray(2 * 1024 * 1024 + 71) { index -> (index * 19).toByte() }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(payload)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val requestCount = AtomicInteger()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestCount.incrementAndGet()
                return MockResponse()
                    .setHeader("X-Nearlink-SHA256", sha256)
                    .setBody(Buffer().write(payload))
                    .throttleBody(128 * 1024, 10, TimeUnit.MILLISECONDS)
            }
        }
        server.start()
        val tempDirectory = Files.createTempDirectory("nearlink-download-concurrent-checkpoint-").toFile()
        val storageDirectory = File(tempDirectory, "partials")
        val destinations = listOf(File(tempDirectory, "first.bin"), File(tempDirectory, "second.bin"))
        val ready = CountDownLatch(destinations.size)
        val start = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(destinations.size)
        try {
            val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
            val tasks = destinations.map { destination -> executor.submit {
                ready.countDown()
                assertTrue("concurrent downloads should reach the start barrier", start.await(5, TimeUnit.SECONDS))
                ResumableDownload.download(
                    clientProvider = { client },
                    urlProvider = { server.url("/same-file").toString() },
                    resumeIdentity = "same-download-checkpoint-concurrency-test",
                    storageDirectory = storageDirectory,
                    expectedSize = payload.size.toLong(),
                    openDestination = { FileOutputStream(destination) },
                    rollbackDestination = { destination.delete() }
                )
            } }
            assertTrue("both downloads should be ready before they are released", ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            tasks.forEach { it.get(30, TimeUnit.SECONDS) }

            assertEquals("each serialized operation should fetch one complete representation", 2, requestCount.get())
            destinations.forEach { assertArrayEquals("concurrent checkpoint must not corrupt ${it.name}", payload, it.readBytes()) }
            assertTrue("successful downloads should remove the shared partial checkpoint",
                storageDirectory.listFiles().orEmpty().none { it.extension == "part" })
        } finally {
            start.countDown()
            executor.shutdownNow()
            server.shutdown()
            tempDirectory.deleteRecursively()
        }
    }

    @Test
    fun retryBackoffWakesPromptlyWhenTheNetworkRouteChanges() {
        val generation = AtomicLong(1)
        val scheduler = Executors.newSingleThreadScheduledExecutor()
        val startedAt = System.nanoTime()
        try {
            scheduler.schedule({ generation.incrementAndGet() }, 50, TimeUnit.MILLISECONDS)
            ResumableDownload.waitForRetry(
                delayMillis = 10_000,
                expectedGeneration = 1,
                networkGeneration = { generation.get() },
                retryWaitOverride = null
            )

            val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt)
            assertTrue("route handoff should interrupt a long retry delay", elapsedMillis < 2_000)
        } finally {
            scheduler.shutdownNow()
        }
    }

    @Test
    fun resumesAfterInterruptedResponseAndVerifiesBeforeSaving() {
        val payload = ByteArray(2 * 1024 * 1024 + 317) { index -> (index * 31).toByte() }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(payload)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val requestCount = AtomicInteger()
        val resumedAt = AtomicLong(-1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requestCount.incrementAndGet()
                val range = request.getHeader("Range")
                if (range == null) {
                    return MockResponse()
                        .setHeader("X-Nearlink-SHA256", sha256)
                        .setBody(Buffer().write(payload))
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                }
                val offset = Regex("bytes=(\\d+)-").matchEntire(range)?.groupValues?.get(1)?.toLong()
                    ?: throw AssertionError("invalid Range header: $range")
                resumedAt.set(offset)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("X-Nearlink-SHA256", sha256)
                    .setHeader("Content-Range", "bytes $offset-${payload.lastIndex}/${payload.size}")
                    .setBody(Buffer().write(payload, offset.toInt(), payload.size - offset.toInt()))
            }
        }
        server.start()

        val tempDirectory = Files.createTempDirectory("nearlink-download-resume-test-").toFile()
        val destination = File(tempDirectory, "received.bin")
        try {
            val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
            ResumableDownload.download(
                clientProvider = { client },
                urlProvider = { server.url("/file").toString() },
                resumeIdentity = "resumable-download-interruption-test",
                storageDirectory = File(tempDirectory, "partials"),
                expectedSize = payload.size.toLong(),
                openDestination = { FileOutputStream(destination) },
                rollbackDestination = { destination.delete() }
            )

            assertTrue("server should observe an actual resumed byte range", resumedAt.get() > 0)
            assertTrue("the resumed range must stay within the file", resumedAt.get() < payload.size)
            assertTrue("the transfer should retry after the broken response", requestCount.get() >= 2)
            assertArrayEquals(payload, destination.readBytes())
        } finally {
            server.shutdown()
            tempDirectory.deleteRecursively()
        }
    }

    @Test
    fun resumesPersistedPartialOnANewDownloadInvocation() {
        val payload = ByteArray(768 * 1024 + 53) { index -> (index * 29).toByte() }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(payload)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val firstRequest = CountDownLatch(1)
        val resumedAt = AtomicLong(-1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                if (range == null) {
                    firstRequest.countDown()
                    return MockResponse()
                        .setHeader("X-Nearlink-SHA256", sha256)
                        .setBody(Buffer().write(payload))
                        .throttleBody(16 * 1024, 50, TimeUnit.MILLISECONDS)
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                }
                val offset = Regex("bytes=(\\d+)-").matchEntire(range)?.groupValues?.get(1)?.toLong()
                    ?: throw AssertionError("invalid Range header: $range")
                resumedAt.set(offset)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("X-Nearlink-SHA256", sha256)
                    .setHeader("Content-Range", "bytes $offset-${payload.lastIndex}/${payload.size}")
                    .setBody(Buffer().write(payload, offset.toInt(), payload.size - offset.toInt()))
            }
        }
        server.start()

        val tempDirectory = Files.createTempDirectory("nearlink-download-relaunch-resume-test-").toFile()
        val partialDirectory = File(tempDirectory, "partials")
        val destination = File(tempDirectory, "resumed-after-relaunch.bin")
        val activeCalls = ConcurrentHashMap.newKeySet<okhttp3.Call>()
        val receivedBytes = CountDownLatch(1)
        val workerThread = AtomicReference<Thread>()
        val executor = Executors.newSingleThreadExecutor()
        val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        val identity = "resumable-download-new-invocation-test"
        try {
            val interrupted = executor.submit {
                workerThread.set(Thread.currentThread())
                ResumableDownload.download(
                    clientProvider = { client },
                    urlProvider = { server.url("/file").toString() },
                    resumeIdentity = identity,
                    storageDirectory = partialDirectory,
                    expectedSize = payload.size.toLong(),
                    openDestination = { FileOutputStream(destination) },
                    rollbackDestination = { destination.delete() },
                    activeCalls = activeCalls,
                    onProgress = { written, _ -> if (written > 0) receivedBytes.countDown() }
                )
            }

            assertTrue("initial request should reach the server", firstRequest.await(5, TimeUnit.SECONDS))
            assertTrue("some bytes should be persisted before interruption", receivedBytes.await(5, TimeUnit.SECONDS))
            activeCalls.toList().forEach { it.cancel() }
            workerThread.get()?.interrupt()
            val failure = org.junit.Assert.assertThrows(ExecutionException::class.java) {
                interrupted.get(5, TimeUnit.SECONDS)
            }
            assertTrue("interruption should stop the invocation without discarding its checkpoint",
                failure.cause is InterruptedException)

            val partial = partialDirectory.listFiles { file -> file.extension == "part" }?.singleOrNull()
                ?: throw AssertionError("interrupted transfer should leave one resumable partial")
            assertTrue("checkpoint should contain a non-empty prefix", partial.length() in 1 until payload.size.toLong())

            ResumableDownload.download(
                clientProvider = { client },
                urlProvider = { server.url("/file").toString() },
                resumeIdentity = identity,
                storageDirectory = partialDirectory,
                expectedSize = payload.size.toLong(),
                openDestination = { FileOutputStream(destination) },
                rollbackDestination = { destination.delete() }
            )

            assertTrue("new invocation must request the persisted offset", resumedAt.get() > 0)
            assertTrue("resume must start before end of file", resumedAt.get() < payload.size)
            assertArrayEquals(payload, destination.readBytes())
        } finally {
            executor.shutdownNow()
            server.shutdown()
            tempDirectory.deleteRecursively()
        }
    }

    @Test
    fun rejectsHashMismatchAndRetriesCleanlyOnANewInvocation() {
        val payload = ByteArray(128 * 1024 + 17) { index -> (index * 13).toByte() }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(payload)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val requests = AtomicInteger()
        val retryRange = AtomicReference<String?>(null)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (requests.incrementAndGet() == 1)
                    return MockResponse().setHeader("X-Nearlink-SHA256", "0".repeat(64)).setBody(Buffer().write(payload))
                retryRange.set(request.getHeader("Range"))
                return MockResponse().setHeader("X-Nearlink-SHA256", sha256).setBody(Buffer().write(payload))
            }
        }
        server.start()
        val tempDirectory = Files.createTempDirectory("nearlink-download-hash-test-").toFile()
        val destination = File(tempDirectory, "must-not-appear.bin")
        val partialDirectory = File(tempDirectory, "partials")
        var destinationOpened = false
        val identity = "resumable-download-hash-mismatch-test"
        try {
            val error = org.junit.Assert.assertThrows(IOException::class.java) {
                ResumableDownload.download(
                    clientProvider = { OkHttpClient.Builder().retryOnConnectionFailure(false).build() },
                    urlProvider = { server.url("/file").toString() },
                    resumeIdentity = identity,
                    storageDirectory = partialDirectory,
                    expectedSize = payload.size.toLong(),
                    openDestination = {
                        destinationOpened = true
                        FileOutputStream(destination)
                    },
                    rollbackDestination = { destination.delete() }
                )
            }

            assertTrue(error.message.orEmpty().contains("校验值缺失或不匹配"))
            assertFalse("unverified bytes must not reach the selected destination", destinationOpened)
            assertFalse(destination.exists())
            assertTrue("unverified partial must be removed before retry", partialDirectory.listFiles().orEmpty().none { it.extension == "part" })

            ResumableDownload.download(
                clientProvider = { OkHttpClient.Builder().retryOnConnectionFailure(false).build() },
                urlProvider = { server.url("/file").toString() },
                resumeIdentity = identity,
                storageDirectory = partialDirectory,
                expectedSize = payload.size.toLong(),
                openDestination = {
                    destinationOpened = true
                    FileOutputStream(destination)
                },
                rollbackDestination = { destination.delete() }
            )

            assertTrue("new invocation must restart from the beginning", retryRange.get() == null)
            assertTrue(destinationOpened)
            assertArrayEquals(payload, destination.readBytes())
        } finally {
            server.shutdown()
            tempDirectory.deleteRecursively()
        }
    }

    @Test
    fun restartsFromZeroWhenResumedRangeBelongsToANewFileVersion() {
        val oldPayload = ByteArray(48 * 1024 + 7) { index -> (index * 17).toByte() }
        val newPayload = ByteArray(oldPayload.size) { index -> (index * 43 + 9).toByte() }
        val newHash = MessageDigest.getInstance("SHA-256").digest(newPayload)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val offset = 8192
        val requestCount = AtomicInteger()
        val observedRanges = mutableListOf<String?>()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                observedRanges += request.getHeader("Range")
                return if (requestCount.incrementAndGet() == 1) {
                    MockResponse()
                        .setResponseCode(206)
                        .setHeader("Content-Range", "bytes $offset-${newPayload.lastIndex}/${newPayload.size}")
                        .setHeader("X-Nearlink-SHA256", newHash)
                        .setBody(Buffer().write(newPayload, offset, newPayload.size - offset))
                } else {
                    MockResponse()
                        .setHeader("X-Nearlink-SHA256", newHash)
                        .setBody(Buffer().write(newPayload))
                }
            }
        }
        server.start()

        val tempDirectory = Files.createTempDirectory("nearlink-download-version-switch-test-").toFile()
        val partialDirectory = File(tempDirectory, "partials").apply { mkdirs() }
        val destination = File(tempDirectory, "current-version.bin")
        val identity = "resumable-download-version-switch-test"
        val key = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        File(partialDirectory, "$key.part").writeBytes(oldPayload.copyOfRange(0, offset))

        try {
            ResumableDownload.download(
                clientProvider = { OkHttpClient.Builder().retryOnConnectionFailure(false).build() },
                urlProvider = { server.url("/file").toString() },
                resumeIdentity = identity,
                storageDirectory = partialDirectory,
                expectedSize = newPayload.size.toLong(),
                openDestination = { FileOutputStream(destination) },
                rollbackDestination = { destination.delete() },
                retryWait = { }
            )

            assertEquals("first request should resume the saved old-version prefix", "bytes=$offset-", observedRanges[0])
            assertEquals("digest mismatch should trigger a clean full request", null, observedRanges[1])
            assertArrayEquals(newPayload, destination.readBytes())
        } finally {
            server.shutdown()
            tempDirectory.deleteRecursively()
        }
    }

    @Test
    fun rejectsPartialContentRangeThatDoesNotReachObjectEnd() {
        val payload = ByteArray(32 * 1024 + 5) { index -> (index * 11).toByte() }
        val prefix = payload.copyOfRange(0, 1024)
        val prefixHash = MessageDigest.getInstance("SHA-256").digest(prefix)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val server = MockWebServer()
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-${prefix.lastIndex}/${payload.size}")
                .setHeader("X-Nearlink-SHA256", prefixHash)
                .setBody(Buffer().write(prefix))
        )
        server.start()

        val tempDirectory = Files.createTempDirectory("nearlink-download-incomplete-range-test-").toFile()
        val destination = File(tempDirectory, "must-not-commit.bin")
        val partialDirectory = File(tempDirectory, "partials")
        try {
            val error = org.junit.Assert.assertThrows(IOException::class.java) {
                ResumableDownload.download(
                    clientProvider = { OkHttpClient.Builder().retryOnConnectionFailure(false).build() },
                    urlProvider = { server.url("/file").toString() },
                    resumeIdentity = "incomplete-content-range-test",
                    storageDirectory = partialDirectory,
                    expectedSize = payload.size.toLong(),
                    openDestination = { FileOutputStream(destination) }
                )
            }

            assertTrue(error.message.orEmpty().contains("分段位置不匹配"))
            assertFalse("partial response must not be exposed as a complete file", destination.exists())
            assertTrue("invalid response bytes must be removed", partialDirectory.listFiles().orEmpty().none { it.extension == "part" })
        } finally {
            server.shutdown()
            tempDirectory.deleteRecursively()
        }
    }

    @Test
    fun restartsCleanlyWhenLegacyServerIgnoresRangeRequest() {
        val payload = ByteArray(384 * 1024 + 29) { index -> (index * 37).toByte() }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(payload)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val requests = AtomicInteger()
        val secondRequestRange = AtomicReference<String?>(null)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (requests.incrementAndGet() == 1) {
                    return MockResponse()
                        .setHeader("X-Nearlink-SHA256", sha256)
                        .setBody(Buffer().write(payload))
                        .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                }
                secondRequestRange.set(request.getHeader("Range"))
                // Older peers may ignore Range and return the whole object with 200.
                return MockResponse()
                    .setHeader("X-Nearlink-SHA256", sha256)
                    .setBody(Buffer().write(payload))
            }
        }
        server.start()

        val tempDirectory = Files.createTempDirectory("nearlink-download-legacy-range-test-").toFile()
        val destination = File(tempDirectory, "received-from-legacy-peer.bin")
        try {
            ResumableDownload.download(
                clientProvider = { OkHttpClient.Builder().retryOnConnectionFailure(false).build() },
                urlProvider = { server.url("/file").toString() },
                resumeIdentity = "resumable-download-legacy-range-compat-test",
                storageDirectory = File(tempDirectory, "partials"),
                expectedSize = payload.size.toLong(),
                openDestination = { FileOutputStream(destination) }
            )

            assertTrue("the retry should first ask for the saved offset", secondRequestRange.get()?.startsWith("bytes=") == true)
            assertEquals(2, requests.get())
            assertArrayEquals("200 response must replace the old partial instead of appending", payload, destination.readBytes())
        } finally {
            server.shutdown()
            tempDirectory.deleteRecursively()
        }
    }

    @Test
    fun resumesOnNewRouteAfterWifiNetworkChanges() {
        val payload = ByteArray(2 * 1024 * 1024 + 113) { index -> (index * 23).toByte() }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(payload)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val oldRouteRequest = CountDownLatch(1)
        val oldRouteServer = MockWebServer()
        oldRouteServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                oldRouteRequest.countDown()
                return MockResponse()
                    .setHeader("X-Nearlink-SHA256", sha256)
                    .setBody(Buffer().write(payload))
                    .throttleBody(32 * 1024, 50, TimeUnit.MILLISECONDS)
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
            }
        }
        val resumedAt = AtomicLong(-1)
        val newRouteServer = MockWebServer()
        newRouteServer.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.getHeader("Range")
                    ?: throw AssertionError("new route must resume from the saved Range offset")
                val offset = Regex("bytes=(\\d+)-").matchEntire(range)?.groupValues?.get(1)?.toLong()
                    ?: throw AssertionError("invalid Range header: $range")
                resumedAt.set(offset)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("X-Nearlink-SHA256", sha256)
                    .setHeader("Content-Range", "bytes $offset-${payload.lastIndex}/${payload.size}")
                    .setBody(Buffer().write(payload, offset.toInt(), payload.size - offset.toInt()))
            }
        }
        oldRouteServer.start()
        newRouteServer.start()

        val tempDirectory = Files.createTempDirectory("nearlink-download-network-switch-test-").toFile()
        val destination = File(tempDirectory, "received-after-switch.bin")
        val activeCalls = ConcurrentHashMap.newKeySet<okhttp3.Call>()
        val route = AtomicReference(oldRouteServer.url("/file").toString())
        val networkGeneration = AtomicLong(1)
        val receivedBytes = CountDownLatch(1)
        val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val result = executor.submit {
                ResumableDownload.download(
                    clientProvider = { client },
                    urlProvider = { route.get() },
                    resumeIdentity = "resumable-download-wifi-route-switch-test",
                    storageDirectory = File(tempDirectory, "partials"),
                    expectedSize = payload.size.toLong(),
                    openDestination = { FileOutputStream(destination) },
                    rollbackDestination = { destination.delete() },
                    activeCalls = activeCalls,
                    networkGeneration = { networkGeneration.get() },
                    onProgress = { written, _ -> if (written > 0) receivedBytes.countDown() }
                )
            }

            assertTrue("old route should receive the first request", oldRouteRequest.await(5, TimeUnit.SECONDS))
            assertTrue("partial bytes should be saved before the route changes", receivedBytes.await(5, TimeUnit.SECONDS))
            route.set(newRouteServer.url("/file").toString())
            networkGeneration.incrementAndGet()
            activeCalls.toList().forEach { it.cancel() }

            result.get(20, TimeUnit.SECONDS)
            assertTrue("new route should resume after a non-zero offset", resumedAt.get() > 0)
            assertTrue("resume offset must remain within the payload", resumedAt.get() < payload.size)
            assertArrayEquals(payload, destination.readBytes())
        } finally {
            executor.shutdownNow()
            oldRouteServer.shutdown()
            newRouteServer.shutdown()
            tempDirectory.deleteRecursively()
        }
    }

    @Test
    fun repeatedWifiRouteChangesDoNotConsumeTheStableRouteRetryBudget() {
        val payload = ByteArray(1024 * 1024 + 29) { index -> (index * 19).toByte() }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(payload)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val generation = AtomicLong(1)
        val requests = AtomicInteger()
        val resumedAt = AtomicLong(-1)
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val attempt = requests.incrementAndGet()
                // Each disconnect represents a Wi-Fi route being replaced while
                // a response is in flight. Nine changes exceed the retry limit.
                generation.incrementAndGet()
                val range = request.getHeader("Range")
                val offset = range?.substringAfter("bytes=")?.substringBefore('-')?.toIntOrNull() ?: 0
                if (offset > 0) resumedAt.compareAndSet(-1, offset.toLong())
                val response = MockResponse()
                    .setResponseCode(if (offset == 0) 200 else 206)
                    .setHeader("X-Nearlink-SHA256", sha256)
                    .setBody(Buffer().write(payload, offset, payload.size - offset))
                if (offset > 0) response.setHeader("Content-Range", "bytes $offset-${payload.lastIndex}/${payload.size}")
                if (attempt <= 9) return response
                    .throttleBody(32 * 1024, 25, TimeUnit.MILLISECONDS)
                    .setSocketPolicy(SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY)
                return response
            }
        }
        server.start()

        val tempDirectory = Files.createTempDirectory("nearlink-download-repeated-roam-").toFile()
        val destination = File(tempDirectory, "received-after-repeated-roams.bin")
        try {
            ResumableDownload.download(
                clientProvider = { OkHttpClient.Builder().retryOnConnectionFailure(false).build() },
                urlProvider = { server.url("/file").toString() },
                resumeIdentity = "resumable-download-repeated-wifi-route-changes-test",
                storageDirectory = File(tempDirectory, "partials"),
                expectedSize = payload.size.toLong(),
                openDestination = { FileOutputStream(destination) },
                networkGeneration = { generation.get() }
            )

            assertTrue("route changes should reset the bounded retry budget", requests.get() > 9)
            assertTrue("the transfer must preserve a non-zero offset across route changes", resumedAt.get() > 0)
            assertArrayEquals(payload, destination.readBytes())
        } finally {
            server.shutdown()
            tempDirectory.deleteRecursively()
        }
    }

    @Test
    fun wifiRouteChangeDuringRetryBackoffResetsTheRetryBudget() {
        val payload = ByteArray(192 * 1024 + 17) { index -> (index * 23).toByte() }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(payload)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val generation = AtomicLong(1)
        val requests = AtomicInteger()
        val waits = AtomicInteger()
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val attempt = requests.incrementAndGet()
                if (attempt < 10) return MockResponse().setResponseCode(503)
                return MockResponse()
                    .setHeader("X-Nearlink-SHA256", sha256)
                    .setBody(Buffer().write(payload))
            }
        }
        server.start()

        val tempDirectory = Files.createTempDirectory("nearlink-download-backoff-roam-").toFile()
        val destination = File(tempDirectory, "received-after-backoff-roam.bin")
        try {
            ResumableDownload.download(
                clientProvider = { OkHttpClient.Builder().retryOnConnectionFailure(false).build() },
                urlProvider = { server.url("/file").toString() },
                resumeIdentity = "resumable-download-backoff-route-switch-test",
                storageDirectory = File(tempDirectory, "partials"),
                expectedSize = payload.size.toLong(),
                openDestination = { FileOutputStream(destination) },
                networkGeneration = { generation.get() },
                retryWait = {
                    if (waits.incrementAndGet() == 7) generation.incrementAndGet()
                }
            )

            assertEquals("seven failures on the old route plus two on the new route should be retried", 10, requests.get())
            assertArrayEquals(payload, destination.readBytes())
        } finally {
            server.shutdown()
            tempDirectory.deleteRecursively()
        }
    }

    @Test
    fun cancelsRequestIfNetworkChangesBeforeCallRegistrationCompletes() {
        val payload = ByteArray(96 * 1024 + 31) { index -> (index * 7).toByte() }
        val sha256 = MessageDigest.getInstance("SHA-256").digest(payload)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val server = MockWebServer()
        val generation = AtomicLong(1)
        val clientRequests = AtomicInteger()
        val servedRequests = AtomicInteger()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                servedRequests.incrementAndGet()
                return MockResponse()
                    .setHeader("X-Nearlink-SHA256", sha256)
                    .setBody(Buffer().write(payload))
            }
        }
        server.start()

        val tempDirectory = Files.createTempDirectory("nearlink-download-network-race-test-").toFile()
        val destination = File(tempDirectory, "received.bin")
        val client = OkHttpClient.Builder().retryOnConnectionFailure(false).build()
        try {
            ResumableDownload.download(
                clientProvider = {
                    if (clientRequests.incrementAndGet() == 1) {
                        // This runs after the downloader captures its starting
                        // generation and before it registers/executes the call.
                        generation.incrementAndGet()
                    }
                    client
                },
                urlProvider = { server.url("/file").toString() },
                resumeIdentity = "resumable-download-network-registration-race-test",
                storageDirectory = File(tempDirectory, "partials"),
                expectedSize = payload.size.toLong(),
                openDestination = { FileOutputStream(destination) },
                rollbackDestination = { destination.delete() },
                networkGeneration = { generation.get() }
            )

            assertTrue("the stale pre-switch call should be replaced by a new call", clientRequests.get() >= 2)
            assertEquals("only the current network route should reach the server", 1, servedRequests.get())
            assertArrayEquals(payload, destination.readBytes())
        } finally {
            server.shutdown()
            tempDirectory.deleteRecursively()
        }
    }
}
