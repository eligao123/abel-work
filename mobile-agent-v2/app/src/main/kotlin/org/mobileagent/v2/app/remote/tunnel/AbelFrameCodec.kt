package org.mobileagent.v2.app.remote.tunnel

import java.io.IOException
import java.io.InputStream

/** Length-prefixed JSON frame codec: 4-byte big-endian unsigned length plus UTF-8 payload. */
internal object AbelFrameCodec {
    fun encode(payload: ByteArray): ByteArray {
        if (payload.isEmpty()) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "帧内容不能为空")
        }
        if (payload.size > AbelTunnelProtocol.MAX_FRAME_BYTES) {
            throw AbelTunnelException(AbelTunnelErrors.FRAME_TOO_LARGE, "帧长度超过上限")
        }
        val frame = ByteArray(HEADER_BYTES + payload.size)
        val length = payload.size
        frame[0] = ((length ushr 24) and 0xFF).toByte()
        frame[1] = ((length ushr 16) and 0xFF).toByte()
        frame[2] = ((length ushr 8) and 0xFF).toByte()
        frame[3] = (length and 0xFF).toByte()
        System.arraycopy(payload, 0, frame, HEADER_BYTES, payload.size)
        return frame
    }

    fun encodeUtf8(json: String): ByteArray = encode(json.toByteArray(Charsets.UTF_8))

    /**
     * Reads one frame from [input]. The declared length is validated before any payload buffer is
     * allocated, so an oversized header cannot trigger a large allocation or OOM.
     */
    fun decode(input: InputStream): ByteArray {
        val header = ByteArray(HEADER_BYTES)
        readFully(input, header, "帧头")
        val length = ((header[0].toLong() and 0xFFL) shl 24) or
            ((header[1].toLong() and 0xFFL) shl 16) or
            ((header[2].toLong() and 0xFFL) shl 8) or
            (header[3].toLong() and 0xFFL)
        if (length == 0L) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "帧内容不能为空")
        }
        if (length > AbelTunnelProtocol.MAX_FRAME_BYTES.toLong()) {
            throw AbelTunnelException(AbelTunnelErrors.FRAME_TOO_LARGE, "帧长度超过上限")
        }
        val payload = ByteArray(length.toInt())
        readFully(input, payload, "帧内容")
        return payload
    }

    fun decodeUtf8(input: InputStream): String {
        val payload = decode(input)
        return try {
            payload.decodeToString(throwOnInvalidSequence = true)
        } catch (e: Exception) {
            throw AbelTunnelException(AbelTunnelErrors.INVALID_REQUEST, "帧内容不是有效 UTF-8", e)
        }
    }

    private fun readFully(input: InputStream, target: ByteArray, label: String) {
        var offset = 0
        while (offset < target.size) {
            val read = try {
                input.read(target, offset, target.size - offset)
            } catch (e: IOException) {
                throw AbelTunnelException(AbelTunnelErrors.STREAM_RESET, "$label 读取中断", e)
            }
            if (read < 0) {
                throw AbelTunnelException(AbelTunnelErrors.STREAM_RESET, "$label 不完整")
            }
            if (read == 0) continue
            offset += read
        }
    }

    private const val HEADER_BYTES = 4
}
