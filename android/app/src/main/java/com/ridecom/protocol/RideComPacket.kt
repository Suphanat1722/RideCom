package com.ridecom.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder

object RideComProtocol {
    const val MAGIC_0: Byte = 0x52 // 'R'
    const val MAGIC_1: Byte = 0x43 // 'C'
    const val VERSION: Int = 1
    const val HEADER_SIZE: Int = 12
    const val DEFAULT_PORT: Int = 50000
    const val SERVICE_TYPE: String = "_ridecom._udp."

    const val SAMPLE_RATE: Int = 16000
    const val CHANNELS: Int = 1
    const val FRAME_MS: Int = 20
    const val FRAME_SAMPLES: Int = SAMPLE_RATE * FRAME_MS / 1000 // 320 samples

    const val FLAG_VOICE_ACTIVE: Int = 1 shl 0
    const val FLAG_PTT_ACTIVE: Int = 1 shl 1
    const val FLAG_FEC_PRESENT: Int = 1 shl 2
    const val FLAG_TALKSPURT_END: Int = 1 shl 3
    const val FLAG_MULTI_FRAME: Int = 1 shl 4

    /**
     * Packs [currentOpus] along with an optional [previousOpus] (seq - 1) for 100% single-packet-loss
     * recovery on 2.4GHz Wi-Fi when FLAG_FEC_PRESENT is set.
     */
    fun packDualFrame(currentOpus: ByteArray, previousOpus: ByteArray?): Pair<ByteArray, Boolean> {
        if (previousOpus == null || previousOpus.isEmpty() || currentOpus.size + previousOpus.size + 2 > 1200) {
            return currentOpus to false
        }
        val buf = ByteBuffer.allocate(2 + currentOpus.size + previousOpus.size).order(ByteOrder.BIG_ENDIAN)
        buf.putShort((currentOpus.size and 0xFFFF).toShort())
        buf.put(currentOpus)
        buf.put(previousOpus)
        return buf.array() to true
    }

    /**
     * Unpacks a payload that may carry a piggybacked (seq - 1) frame when FLAG_FEC_PRESENT is set.
     * Returns (primaryOpusFrame, redundantPreviousOpusFrame?).
     */
    fun unpackDualFrame(payload: ByteArray, flags: Int): Pair<ByteArray, ByteArray?> {
        if ((flags and FLAG_FEC_PRESENT) != 0 && payload.size >= 4) {
            val currLen = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
            if (currLen in 1..(payload.size - 2)) {
                val curr = payload.copyOfRange(2, 2 + currLen)
                val prev = if (2 + currLen < payload.size) {
                    payload.copyOfRange(2 + currLen, payload.size)
                } else null
                return curr to prev
            }
        }
        return payload to null
    }

    /**
     * Packs up to 4 newest-first consecutive Opus frames ([seq, seq-1, seq-2, seq-3]) into a
     * single UDP datagram so 25 pps transmission survives single- and double-packet 2.4GHz drops.
     */
    fun packMultiFrame(framesNewestFirst: List<ByteArray>): Pair<ByteArray, Boolean> {
        val valid = ArrayList<ByteArray>(4)
        var totalPayload = 1
        for (frame in framesNewestFirst) {
            if (frame.isEmpty()) continue
            if (valid.size >= 4) break
            val added = 2 + frame.size
            if (totalPayload + added > 1200) break
            valid.add(frame)
            totalPayload += added
        }
        if (valid.isEmpty()) return ByteArray(0) to false
        if (valid.size == 1) return valid[0] to false

        val buf = ByteBuffer.allocate(totalPayload).order(ByteOrder.BIG_ENDIAN)
        buf.put(valid.size.toByte())
        for (frame in valid) {
            buf.putShort((frame.size and 0xFFFF).toShort())
            buf.put(frame)
        }
        return buf.array() to true
    }

    /**
     * Unpacks newest-first frames [seq, seq-1, ...] from FLAG_MULTI_FRAME, FLAG_FEC_PRESENT, or raw payload.
     */
    fun unpackFrames(payload: ByteArray, flags: Int): List<ByteArray> {
        if ((flags and FLAG_MULTI_FRAME) != 0 && payload.size >= 4) {
            val count = payload[0].toInt() and 0xFF
            if (count in 1..8) {
                val out = ArrayList<ByteArray>(count)
                var offset = 1
                var ok = true
                for (i in 0 until count) {
                    if (offset + 2 > payload.size) {
                        ok = false
                        break
                    }
                    val len = ((payload[offset].toInt() and 0xFF) shl 8) or (payload[offset + 1].toInt() and 0xFF)
                    offset += 2
                    if (len < 1 || offset + len > payload.size) {
                        ok = false
                        break
                    }
                    out.add(payload.copyOfRange(offset, offset + len))
                    offset += len
                }
                if (ok && out.isNotEmpty()) return out
            }
        }
        if ((flags and FLAG_FEC_PRESENT) != 0) {
            val (curr, prev) = unpackDualFrame(payload, flags)
            return if (prev != null && prev.isNotEmpty()) listOf(curr, prev) else if (curr.isNotEmpty()) listOf(curr) else emptyList()
        }
        return if (payload.isNotEmpty()) listOf(payload) else emptyList()
    }
}

enum class PacketType(val code: Int) {
    AUDIO(0x1),
    HELLO(0x2),
    HELLO_ACK(0x3),
    PING(0x4),
    PONG(0x5),
    BYE(0x6),
    MUSIC(0x7);

    companion object {
        fun fromCode(code: Int): PacketType? = entries.firstOrNull { it.code == code }
    }
}

data class RideComPacket(
    val type: PacketType,
    val flags: Int = 0,
    val sequence: Int = 0,
    val senderId: Int = 0,
    val timestampMs: Long = 0L,
    val payload: ByteArray = ByteArray(0)
) {
    fun encode(): ByteArray {
        val buf = ByteBuffer.allocate(RideComProtocol.HEADER_SIZE + payload.size)
            .order(ByteOrder.BIG_ENDIAN)
        buf.put(RideComProtocol.MAGIC_0)
        buf.put(RideComProtocol.MAGIC_1)
        val verType = ((RideComProtocol.VERSION and 0x0F) shl 4) or (type.code and 0x0F)
        buf.put(verType.toByte())
        buf.put((flags and 0xFF).toByte())
        buf.putShort((sequence and 0xFFFF).toShort())
        buf.putShort((senderId and 0xFFFF).toShort())
        buf.putInt((timestampMs and 0xFFFFFFFFL).toInt())
        if (payload.isNotEmpty()) {
            buf.put(payload)
        }
        return buf.array()
    }

    companion object {
        fun decode(bytes: ByteArray, length: Int = bytes.size): RideComPacket? {
            if (length < RideComProtocol.HEADER_SIZE) return null
            if (bytes[0] != RideComProtocol.MAGIC_0 || bytes[1] != RideComProtocol.MAGIC_1) return null

            val verType = bytes[2].toInt() and 0xFF
            val version = (verType ushr 4) and 0x0F
            if (version != RideComProtocol.VERSION) return null

            val type = PacketType.fromCode(verType and 0x0F) ?: return null
            val flags = bytes[3].toInt() and 0xFF

            val buf = ByteBuffer.wrap(bytes, 4, length - 4).order(ByteOrder.BIG_ENDIAN)
            val sequence = buf.short.toInt() and 0xFFFF
            val senderId = buf.short.toInt() and 0xFFFF
            val timestampMs = buf.int.toLong() and 0xFFFFFFFFL

            val payloadLen = length - RideComProtocol.HEADER_SIZE
            val payload = if (payloadLen > 0) {
                bytes.copyOfRange(RideComProtocol.HEADER_SIZE, length)
            } else {
                ByteArray(0)
            }

            return RideComPacket(
                type = type,
                flags = flags,
                sequence = sequence,
                senderId = senderId,
                timestampMs = timestampMs,
                payload = payload
            )
        }
    }
}
