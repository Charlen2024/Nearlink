package com.charlen2024.nearlink

import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/** Resumes a LAN download into app-private storage and exposes it only after validation. */
internal object ResumableDownload {
    private const val maxFileSize = 1024L * 1024 * 1024
    private const val maxAttempts = 8
    private const val partialRetentionMs = 7L * 24 * 60 * 60 * 1000
    // A download identity owns one partial file; serialize only matching (or striped) identities.
    private val downloadLocks = Array(64) { Any() }
    private val activePartialPaths = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun download(
        clientProvider: () -> OkHttpClient,
        urlProvider: () -> String,
        resumeIdentity: String,
        legacyUrls: List<String> = emptyList(),
        storageDirectory: File,
        expectedSize: Long,
        openDestination: () -> OutputStream,
        rollbackDestination: () -> Unit = {},
        activeCalls: MutableSet<okhttp3.Call>? = null,
        networkGeneration: (() -> Long)? = null,
        onProgress: (Long, Long) -> Unit = { _, _ -> },
        retryWait: ((Long) -> Unit)? = null
    ) {
        require(expectedSize in 0..maxFileSize) { "文件大小无效或超过 1 GB" }
        val lock = downloadLocks[(resumeIdentity.hashCode() and Int.MAX_VALUE) % downloadLocks.size]
        synchronized(lock) {
            if (!storageDirectory.exists() && !storageDirectory.mkdirs()) throw IOException("无法创建下载缓存目录")
            val digest = MessageDigest.getInstance("SHA-256")
            val key = digest.digest(resumeIdentity.toByteArray(Charsets.UTF_8))
                .take(12).joinToString("") { "%02x".format(it.toInt() and 0xff) }
            val activePath = File(storageDirectory, "$key.part").absolutePath
            activePartialPaths.add(activePath)
            try {
                pruneExpiredPartials(storageDirectory)
                downloadLocked(clientProvider, urlProvider, resumeIdentity, legacyUrls, storageDirectory,
                    expectedSize, openDestination, rollbackDestination, activeCalls, networkGeneration, onProgress, retryWait)
            } finally {
                activePartialPaths.remove(activePath)
            }
        }
    }

    /** Discard abandoned cache files after the same seven-day window as receiver checkpoints. */
    private fun pruneExpiredPartials(storageDirectory: File) {
        val cutoff = System.currentTimeMillis() - partialRetentionMs
        storageDirectory.listFiles { file -> file.isFile && file.name.endsWith(".part") }
            ?.forEach { file ->
                if (file.lastModified() < cutoff && file.absolutePath !in activePartialPaths) file.delete()
            }
    }

    private fun downloadLocked(
        clientProvider: () -> OkHttpClient,
        urlProvider: () -> String,
        resumeIdentity: String,
        legacyUrls: List<String>,
        storageDirectory: File,
        expectedSize: Long,
        openDestination: () -> OutputStream,
        rollbackDestination: () -> Unit,
        activeCalls: MutableSet<okhttp3.Call>?,
        networkGeneration: (() -> Long)?,
        onProgress: (Long, Long) -> Unit,
        retryWait: ((Long) -> Unit)?
    ) {
        require(expectedSize in 0..maxFileSize) { "文件大小无效或超过 1 GB" }
        // Refresh the client on every retry so a Wi-Fi handoff uses the new Network socket factory.
        if (!storageDirectory.exists() && !storageDirectory.mkdirs()) throw IOException("无法创建下载缓存目录")
        val digest = MessageDigest.getInstance("SHA-256")
        val key = digest.digest(resumeIdentity.toByteArray(Charsets.UTF_8))
            .take(12).joinToString("") { "%02x".format(it.toInt() and 0xff) }
        val partial = File(storageDirectory, "$key.part")
        if (!partial.exists()) {
            for (legacyUrl in legacyUrls.distinct()) {
                val legacyKey = digest.digest(legacyUrl.toByteArray(Charsets.UTF_8))
                    .take(12).joinToString("") { "%02x".format(it.toInt() and 0xff) }
                val legacyPartial = File(storageDirectory, "$legacyKey.part")
                if (legacyPartial.isFile) {
                    if (!legacyPartial.renameTo(partial)) throw IOException("无法迁移已有的下载断点")
                    break
                }
            }
        }
        var lastError: IOException? = null
        val retryBudget = RouteRetryBudget(maxAttempts, networkGeneration?.invoke())

        while (true) {
            val generationAtAttemptStart = networkGeneration?.invoke()
            val attempt = retryBudget.beginAttempt(generationAtAttemptStart) ?: break
            var retryAfter: String? = null
            var offset = if (partial.isFile) partial.length() else 0L
            if (offset > expectedSize) {
                deletePartialOrThrow(partial, "超出预期大小的下载断点无法清理")
                offset = 0
            }

            var startingNetworkGeneration: Long? = null
            try {
                val request = Request.Builder().url(urlProvider()).apply {
                    if (offset > 0) header("Range", "bytes=$offset-")
                }.build()
                startingNetworkGeneration = networkGeneration?.invoke()
                val call = clientProvider().newBuilder().readTimeout(45, TimeUnit.SECONDS).build().newCall(request)
                activeCalls?.add(call)
                // Close the race where a network callback cancels the active-call
                // set just before this request is added to it.
                if (startingNetworkGeneration != null && networkGeneration?.invoke() != startingNetworkGeneration)
                    call.cancel()
                try {
                call.execute().use { response ->
                    if (response.code == 416 && offset == expectedSize) {
                        val total = Regex("bytes \\*/(\\d+)").find(response.header("Content-Range").orEmpty())
                            ?.groupValues?.get(1)?.toLongOrNull()
                        if (total == expectedSize && isHashValid(partial, response.header("X-Nearlink-SHA256"))) {
                            commit(partial, openDestination, rollbackDestination)
                            return
                        }
                    }

                    if (response.code in listOf(408, 429, 500, 502, 503, 504)) {
                        retryAfter = response.header("Retry-After")
                        throw IOException("临时传输错误：HTTP ${response.code}")
                    }
                    if (response.code == 416) {
                        deletePartialOrThrow(partial, "服务端拒绝断点后，旧数据无法清理")
                        throw RetryFromStartException()
                    }
                    if (!response.isSuccessful) {
                        val failure = "下载失败：HTTP ${response.code}"
                        if (response.code in 400..499) throw NonRetryableDownloadException(failure)
                        throw IOException(failure)
                    }

                    val partialResponse = response.code == 206
                    val append = offset > 0 && partialResponse
                    if (partialResponse) {
                        val range = Regex("bytes (\\d+)-(\\d+)/(\\d+)")
                            .matchEntire(response.header("Content-Range").orEmpty())
                            ?: run {
                                deletePartialOrThrow(partial, "无效分段响应对应的旧数据无法清理")
                                throw NonRetryableDownloadException("服务端返回的文件分段范围无效")
                            }
                        val start = range.groupValues[1].toLong()
                        val end = range.groupValues[2].toLong()
                        val total = range.groupValues[3].toLong()
                        if (start != offset || end < start || end != total - 1 || total != expectedSize) {
                            deletePartialOrThrow(partial, "分段范围不匹配时，旧数据无法清理")
                            throw NonRetryableDownloadException("服务端返回的文件分段位置不匹配")
                        }
                    } else {
                        offset = 0
                    }

                    val body = response.body ?: throw IOException("文件内容为空")
                    if (body.contentLength() > expectedSize - offset) throw IOException("服务端返回的文件长度超出预期")
                    body.byteStream().use { input ->
                        FileOutputStream(partial, append).use { output ->
                            try {
                                val buffer = ByteArray(128 * 1024)
                                var totalWritten = offset
                                while (true) {
                                    val count = input.read(buffer)
                                    if (count < 0) break
                                    totalWritten += count
                                    if (totalWritten > expectedSize) throw IOException("下载内容超过预期大小")
                                    output.write(buffer, 0, count)
                                    onProgress(totalWritten, expectedSize)
                                }
                            } finally {
                                // Keep the acknowledged resume offset durable even when a read fails
                                // halfway through a response or the app is interrupted.
                                output.fd.sync()
                            }
                        }
                    }

                    if (partial.length() != expectedSize) throw IOException("文件长度不完整，可安全续传")
                    val expectedHash = response.header("X-Nearlink-SHA256")
                    if (!isHashValid(partial, expectedHash)) {
                        deletePartialOrThrow(partial, "文件校验失败后，未验证数据无法清理")
                        if (append) {
                            // A resumed range can come from a newer representation
                            // after a route change. The mixed bytes are rejected by
                            // the whole-file digest; retry once from byte zero.
                            throw RetryFromStartException()
                        }
                        throw IntegrityException("文件校验值缺失或不匹配，已丢弃未验证数据")
                    }
                    commit(partial, openDestination, rollbackDestination)
                    return
                }
                } finally {
                    activeCalls?.remove(call)
                }
            } catch (retry: RetryFromStartException) {
                lastError = retry
            } catch (integrity: IntegrityException) {
                throw integrity
            } catch (permanent: NonRetryableDownloadException) {
                throw permanent
            } catch (error: IOException) {
                lastError = error
            }

            // A route handoff is not a normal failed attempt. Reset the bounded
            // retry budget when the active LAN route changes so repeated Wi-Fi
            // roams do not exhaust all retries before a stable route returns.
            val generationAfterAttempt = networkGeneration?.invoke()
            retryBudget.observeAfterAttempt(startingNetworkGeneration, generationAfterAttempt)
            if (attempt < maxAttempts && generationAfterAttempt == startingNetworkGeneration)
                waitForRetry(retryDelayMillis(attempt, retryAfter), generationAfterAttempt, networkGeneration, retryWait)
        }
        throw IOException("下载重试后仍未成功；已保留可续传的数据", lastError)
    }

    private fun isHashValid(file: File, expectedHash: String?): Boolean {
        if (expectedHash == null || expectedHash.length != 64 || expectedHash.any { it.digitToIntOrNull(16) == null }) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        return actual.equals(expectedHash, ignoreCase = true)
    }

    internal fun waitForRetry(
        delayMillis: Long,
        expectedGeneration: Long?,
        networkGeneration: (() -> Long)?,
        retryWaitOverride: ((Long) -> Unit)?
    ) {
        if (retryWaitOverride != null) {
            retryWaitOverride(delayMillis)
            return
        }
        if (expectedGeneration == null || networkGeneration == null) {
            Thread.sleep(delayMillis)
            return
        }

        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMillis)
        while (true) {
            if (networkGeneration() != expectedGeneration) return
            val remainingNanos = deadline - System.nanoTime()
            if (remainingNanos <= 0) return
            val sliceMillis = minOf(250L, TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L))
            Thread.sleep(sliceMillis)
        }
    }

    private fun retryDelayMillis(attempt: Int, retryAfter: String?): Long {
        val retryValue = retryAfter?.trim()
        val requestedMs = retryValue?.toLongOrNull()?.coerceIn(1L, 10L)?.times(1000L)
            ?: retryValue?.let {
                try {
                    val retryAt = java.time.ZonedDateTime.parse(it, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME)
                    java.time.Duration.between(java.time.Instant.now(), retryAt.toInstant()).toMillis()
                } catch (_: Exception) { null }
            }
        val delay = requestedMs?.coerceIn(250L, 10_000L) ?: minOf(15_000L, 500L shl (attempt - 1))
        return delay + java.util.concurrent.ThreadLocalRandom.current().nextLong(400L)
    }

    private fun commit(partial: File, openDestination: () -> OutputStream, rollbackDestination: () -> Unit) {
        try {
            openDestination().use { output ->
                partial.inputStream().buffered().use { it.copyTo(output, 128 * 1024) }
                output.flush()
            }
        } catch (error: Exception) {
            try { rollbackDestination() } catch (rollbackError: Exception) { error.addSuppressed(rollbackError) }
            throw error
        }
        partial.delete()
    }

    private fun deletePartialOrThrow(partial: File, message: String) {
        if (partial.exists() && !partial.delete()) throw NonRetryableDownloadException(message)
        if (partial.exists()) throw NonRetryableDownloadException(message)
    }

    private class RetryFromStartException : IOException("服务端不支持续传，重新开始下载")
    private class IntegrityException(message: String) : IOException(message)
    private class NonRetryableDownloadException(message: String) : IOException(message)
}
