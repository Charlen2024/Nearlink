package com.charlen2024.nearlink

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/** Durable receiver-side state for resumable phone-to-phone LAN transfers. */
internal class PhoneTransferStore(
    private val root: File,
    private val onInvalidPayload: (Transfer) -> Unit = {},
    private val nowMillis: () -> Long = System::currentTimeMillis
) {
    private val resumeRetentionMs = 7L * 24 * 60 * 60 * 1000
    private val resumeMaintenanceIntervalMs = 60L * 60 * 1000
    private val resumeMaintenanceLock = Any()
    @Volatile private var lastResumeMaintenanceMs = Long.MIN_VALUE
    // Fixed stripes retain per-transfer serialization without keeping one lock
    // object forever for every transfer ID in the durable history.
    private val transferLocks = Array(64) { Any() }
    data class Transfer(
        val id: String,
        val senderId: String,
        val name: String,
        val contentType: String,
        val size: Long,
        val sha256: String,
        val time: Long
    )

    data class Completed(val transfer: Transfer, val path: String)
    data class Status(val offset: Long, val completed: Boolean)

    init {
        if (!root.exists() && !root.mkdirs()) throw IOException("无法创建手机传输目录")
        pruneExpiredResumeData(nowMillis())
        lastResumeMaintenanceMs = nowMillis()
    }

    fun begin(transfer: Transfer): Long {
        validate(transfer)
        pruneExpiredResumeDataIfDue()
        return synchronized(lockFor(transfer.id)) {
            val manifest = manifestFile(transfer.id)
            val part = partialFile(transfer.id)
            val existing = if (manifest.isFile) {
                try {
                    readTransfer(manifest)
                } catch (_: org.json.JSONException) {
                    // A valid final payload can repair a damaged completion marker.
                    // Otherwise the partial bytes cannot be safely associated with
                    // this transfer, so discard them and allow a clean retry.
                    if (recoverCompleted(transfer) != null) return@synchronized transfer.size
                    deletePartialOrThrow(part, "无法清理损坏的断点文件")
                    if (!manifest.delete() && manifest.exists()) throw IOException("无法清理损坏的传输记录")
                    null
                }
            } else null
            if (existing != null && !sameTransferIdentity(existing, transfer)) throw IOException("传输编号已被其他文件占用")
            if (existing == null) {
                // Never attach an orphaned partial file to a new manifest: without
                // its original metadata its bytes have no trustworthy owner.
                deletePartialOrThrow(part, "无法清理无效的断点文件")
                writeManifest(transfer, completed = false)
            }
            val canonical = existing ?: transfer
            if (recoverCompleted(canonical) != null) return@synchronized canonical.size
            if (canonical.size == 0L && !part.exists()) {
                FileOutputStream(part).use { it.fd.sync() }
            }
            return@synchronized partialLengthOrReset(canonical)
        }
    }

    fun status(transfer: Transfer): Long = statusDetails(transfer).offset

    fun statusDetails(transfer: Transfer): Status = synchronized(lockFor(transfer.id)) {
        val canonical = requireExisting(transfer)
        if (recoverCompleted(canonical) != null) return Status(canonical.size, completed = true)
        return Status(partialLengthOrReset(canonical), completed = false)
    }

    fun append(transfer: Transfer, offset: Long, bytes: ByteArray): Long = synchronized(lockFor(transfer.id)) {
        val canonical = requireExisting(transfer)
        // A delayed duplicate chunk can arrive after the sender has retried
        // completion. Keep the completed transfer immutable and acknowledge its
        // full durable offset instead of recreating a partial file beside it.
        if (recoverCompleted(canonical) != null) return canonical.size
        if (bytes.isEmpty() || bytes.size > chunkLimit || offset < 0 ||
            offset > transfer.size - bytes.size.toLong())
            throw IOException("数据块大小或位置无效")
        val part = partialFile(canonical.id)
        val current = part.length()
        if (current > canonical.size) {
            deletePartialOrThrow(part, "损坏的断点文件无法清理")
            throw IOException("断点数据超出文件大小，已清除；请重新查询断点")
        }
        if (offset < current) {
            if (offset + bytes.size > current) throw IOException("重复数据块与当前断点不匹配")
            RandomAccessFile(part, "r").use { file ->
                file.seek(offset)
                val existing = ByteArray(bytes.size)
                file.readFully(existing)
                if (!existing.contentEquals(bytes)) throw IOException("重复数据块内容不一致")
            }
            return current
        }
        if (offset != current) throw IOException("数据块位置与当前断点不匹配")
        RandomAccessFile(part, "rw").use { file ->
            file.seek(current)
            file.write(bytes)
            file.fd.sync()
        }
        manifestFile(canonical.id).setLastModified(System.currentTimeMillis())
        return part.length()
    }

    fun complete(transfer: Transfer): Completed = synchronized(lockFor(transfer.id)) {
        val canonical = requireExisting(transfer)
        recoverCompleted(canonical)?.let { return it }
        val part = partialFile(canonical.id)
        if (part.length() != canonical.size) throw IOException("文件尚未完整接收")
        val actualHash = sha256(part)
        if (!actualHash.equals(canonical.sha256, ignoreCase = true)) {
            deletePartialOrThrow(part, "文件校验失败，且损坏断点无法清理")
            throw IOException("文件完整性校验失败，已丢弃未验证数据")
        }
        val payload = payloadFile(canonical.id)
        if (!part.renameTo(payload)) throw IOException("无法提交接收文件")
        writeManifest(canonical, completed = true)
        return Completed(canonical, payload.absolutePath)
    }

    private fun lockFor(id: String): Any = transferLocks[(id.hashCode() and Int.MAX_VALUE) % transferLocks.size]

    private fun partialLengthOrReset(transfer: Transfer): Long {
        val part = partialFile(transfer.id)
        val length = part.length()
        if (length <= transfer.size) return length
        deletePartialOrThrow(part, "损坏的断点文件无法清理")
        return 0L
    }

    private fun deletePartialOrThrow(part: File, message: String) {
        if (part.exists() && !part.delete()) throw IOException(message)
        if (part.exists()) throw IOException(message)
    }

    private fun pruneExpiredResumeDataIfDue() {
        synchronized(resumeMaintenanceLock) {
            val now = nowMillis()
            if (now - lastResumeMaintenanceMs < resumeMaintenanceIntervalMs) return
            lastResumeMaintenanceMs = now
            pruneExpiredResumeData(now)
        }
    }

    private fun pruneExpiredResumeData(now: Long) {
        val manifests = root.listFiles { file -> file.name.matches(Regex("\\.[a-fA-F0-9]{32}\\.json")) }.orEmpty()
        val knownIds = HashSet<String>(manifests.size)
        for (manifest in manifests) {
            val id = manifest.name.substring(1, manifest.name.length - 5)
            synchronized(lockFor(id)) {
                knownIds.add(id)
                if (now - manifest.lastModified() <= resumeRetentionMs) return@synchronized
                try {
                    val transfer = readTransfer(manifest)
                    // A crash after payload rename but before writing the completion
                    // marker is repaired before expiration is considered.
                    if (recoverCompleted(transfer) != null) return@synchronized
                    partialFile(id).delete()
                    manifest.delete()
                    knownIds.remove(id)
                } catch (_: Exception) {
                    if (!payloadFile(id).exists()) {
                        partialFile(id).delete()
                        manifest.delete()
                        knownIds.remove(id)
                    }
                }
            }
        }
        // Remove abandoned temp manifests and partial files left by an interrupted
        // initialization only after a grace period, preserving active resumptions.
        root.listFiles { file -> file.name.endsWith(".manifest.tmp") && now - file.lastModified() > 24 * 60 * 60 * 1000 }?.forEach { it.delete() }
        root.listFiles { file -> file.name.matches(Regex("\\.[a-fA-F0-9]{32}\\.part")) }?.forEach { part ->
            val id = part.name.substring(1, part.name.length - 5)
            if (id !in knownIds && now - part.lastModified() > 24 * 60 * 60 * 1000)
                synchronized(lockFor(id)) { if (id !in knownIds && now - part.lastModified() > 24 * 60 * 60 * 1000) part.delete() }
        }
    }

    private fun recoverCompleted(transfer: Transfer): Completed? {
        val payload = payloadFile(transfer.id)
        if (!payload.isFile) return null
        if (payload.length() != transfer.size || !sha256(payload).equals(transfer.sha256, ignoreCase = true)) {
            // A crash or storage fault may leave a payload whose commit marker was
            // not durably written. Remove only the invalid final payload and let
            // the sender resume from any still-valid partial file.
            onInvalidPayload(transfer)
            if (!payload.delete() && payload.exists()) throw IOException("损坏的提交文件无法清理")
            return null
        }
        val stalePart = partialFile(transfer.id)
        if (stalePart.exists() && !stalePart.delete()) throw IOException("已完成传输的旧断点文件无法清理")
        writeManifest(transfer, completed = true)
        return Completed(transfer, payload.absolutePath)
    }

    private fun requireExisting(transfer: Transfer): Transfer {
        validate(transfer)
        val manifest = manifestFile(transfer.id)
        if (!manifest.isFile) throw IOException("找不到匹配的传输记录")
        val stored = readTransfer(manifest)
        if (!sameTransferIdentity(stored, transfer)) throw IOException("找不到匹配的传输记录")
        return stored
    }

    /** Creation time is presentation metadata; SHA-256 hex casing is insignificant. */
    private fun sameTransferIdentity(left: Transfer, right: Transfer): Boolean =
        left.id == right.id && left.senderId == right.senderId && left.name == right.name &&
            left.contentType.equals(right.contentType, ignoreCase = true) && left.size == right.size &&
            left.sha256.equals(right.sha256, ignoreCase = true)

    private fun validate(transfer: Transfer) {
        if (!transfer.id.matches(Regex("[a-fA-F0-9]{32}")) || transfer.senderId.isBlank() ||
            transfer.name.isBlank() || transfer.size !in 0..maxFileSize ||
            !transfer.sha256.matches(Regex("[a-fA-F0-9]{64}"))) throw IOException("文件信息无效")
    }

    private fun writeManifest(transfer: Transfer, completed: Boolean) {
        val temp = File(root, ".${transfer.id}.manifest.tmp")
        val json = JSONObject()
            .put("id", transfer.id).put("senderId", transfer.senderId).put("name", transfer.name)
            .put("contentType", transfer.contentType).put("size", transfer.size)
            .put("sha256", transfer.sha256.lowercase()).put("time", transfer.time).put("completed", completed)
        FileOutputStream(temp).use { output ->
            output.write(json.toString().toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }
        val manifest = manifestFile(transfer.id)
        try {
            Files.move(temp.toPath(), manifest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            try {
                Files.move(temp.toPath(), manifest.toPath(), StandardCopyOption.REPLACE_EXISTING)
            } catch (error: Exception) {
                throw IOException("无法保存传输断点，旧断点仍已保留", error)
            }
        }
    }

    private fun readTransfer(file: File): Transfer {
        val json = JSONObject(file.readText(Charsets.UTF_8))
        return Transfer(json.getString("id"), json.getString("senderId"), json.getString("name"),
            json.getString("contentType"), json.getLong("size"), json.getString("sha256"), json.getLong("time"))
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(128 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private fun manifestFile(id: String) = File(root, ".$id.json")
    private fun partialFile(id: String) = File(root, ".$id.part")
    private fun payloadFile(id: String) = File(root, "$id.payload")

    companion object {
        const val chunkLimit = 4 * 1024 * 1024
        const val maxFileSize = 1024L * 1024 * 1024
    }
}
