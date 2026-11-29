package com.charlen2024.nearlink

import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException

/** Length-prefixed JSON framing used by the direct phone socket adapter. */
internal object PhoneSocketFrame {
    private const val maxHeaderBytes = 16 * 1024
    private const val maxResponseBytes = 8 * 1024

    fun readFrame(input: DataInputStream, maximumBytes: Int = maxHeaderBytes): JSONObject {
        val length = input.readInt()
        if (length !in 1..maximumBytes) throw IOException("无效请求帧长度")
        val bytes = ByteArray(length)
        input.readFully(bytes)
        return try {
            JSONObject(String(bytes, Charsets.UTF_8))
        } catch (error: Exception) {
            throw IOException("请求帧不是有效 JSON", error)
        }
    }

    fun writeFrame(output: DataOutputStream, frame: JSONObject, maximumBytes: Int = maxResponseBytes) {
        val bytes = frame.toString().toByteArray(Charsets.UTF_8)
        if (bytes.size !in 1..maximumBytes) throw IOException("响应帧长度无效")
        output.writeInt(bytes.size)
        output.write(bytes)
    }
}

/** Production v2 phone-to-phone file command handler, separated for socket contract tests. */
internal class PhoneSocketTransferProtocol(
    private val store: PhoneTransferStore,
    private val onCompleted: (PhoneTransferStore.Transfer, PhoneTransferStore.Completed, String) -> Unit = { _, _, _ -> }
) {
    fun handle(header: JSONObject, input: DataInputStream, senderId: String, senderName: String): JSONObject {
        return try {
            val kind = header.optString("type")
            if (kind !in setOf("file-start", "file-status", "file-chunk", "file-complete"))
                throw IOException("不支持的传输类型")
            if (header.optInt("protocolVersion", -1) != 2)
                throw IOException("不支持的手机传输协议版本")

            val transfer = PhoneTransferStore.Transfer(
                header.optString("transferId"), senderId,
                java.io.File(header.optString("name", "文件")).name.take(180).ifBlank { "文件" },
                header.optString("contentType", "application/octet-stream").ifBlank { "application/octet-stream" },
                header.optLong("size", -1), header.optString("sha256"), header.optLong("time", 0)
            )
            val result = when (kind) {
                "file-start" -> JSONObject().put("offset", store.begin(transfer))
                "file-status" -> store.statusDetails(transfer).let { status ->
                    JSONObject().put("offset", status.offset).put("completed", status.completed)
                }
                "file-chunk" -> {
                    val chunkSize = header.optInt("chunkSize", -1)
                    if (chunkSize !in 1..PhoneTransferStore.chunkLimit) throw IOException("数据块大小无效")
                    val chunk = ByteArray(chunkSize)
                    try {
                        input.readFully(chunk)
                    } catch (error: IOException) {
                        throw RetryablePhoneTransferException("数据块连接中断，接收端未确认该数据块", error)
                    }
                    JSONObject().put("offset", store.append(transfer, header.optLong("offset", -1), chunk))
                }
                "file-complete" -> {
                    val completed = store.complete(transfer)
                    // Report the receiver's canonical metadata so a retry with a
                    // changed presentation timestamp does not rewrite history.
                    try {
                        onCompleted(completed.transfer, completed, senderName)
                    } catch (error: Exception) {
                        // The payload is already durable. Ask the sender to retry
                        // the idempotent completion so history persistence can be
                        // repaired before acknowledging the transfer as finished.
                        throw RetryablePhoneTransferException("文件已接收，正在重试同步传输记录", error)
                    }
                    JSONObject().put("offset", transfer.size)
                }
                else -> throw IOException("不支持的传输类型")
            }
            JSONObject(result.toString()).put("ok", true).put("protocolVersion", 2)
        } catch (error: Exception) {
            JSONObject().put("ok", false).put("error", error.message ?: "接收失败")
                .put("retryable", error is RetryablePhoneTransferException)
        }
    }

    private class RetryablePhoneTransferException(message: String, cause: Throwable) : IOException(message, cause)
}
