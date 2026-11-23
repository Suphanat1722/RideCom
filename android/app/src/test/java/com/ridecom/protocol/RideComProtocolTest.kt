package com.ridecom.protocol

import com.ridecom.audio.VoxGate
import com.ridecom.audio.WindMode
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RideComProtocolTest {

    @Test
    fun packetEncodeDecodeRoundTripAndMusicType() {
        val samplePayload = byteArrayOf(0x11, 0x22, 0x33, 0x44, 0x55)
        val flags = RideComProtocol.FLAG_VOICE_ACTIVE or
            RideComProtocol.FLAG_PTT_ACTIVE or
            RideComProtocol.FLAG_TALKSPURT_END
        val original = RideComPacket(
            type = PacketType.MUSIC,
            flags = flags,
            sequence = 65534,
            senderId = 4242,
            timestampMs = 0x9ABCDEF0L,
            payload = samplePayload
        )

        val wireBytes = original.encode()
        assertEquals(RideComProtocol.HEADER_SIZE + samplePayload.size, wireBytes.size)

        val decoded = RideComPacket.decode(wireBytes)
        assertNotNull(decoded)
        decoded!!
        assertEquals(PacketType.MUSIC, decoded.type)
        assertEquals(flags, decoded.flags)
        assertEquals(65534, decoded.sequence)
        assertEquals(4242, decoded.senderId)
        assertEquals(0x9ABCDEF0L, decoded.timestampMs)
        assertArrayEquals(samplePayload, decoded.payload)
    }

    @Test
    fun dualFrameRedundancyPackAndUnpackRecoversDroppedPacket() {
        val frame10 = byteArrayOf(10, 20, 30)
        val frame11 = byteArrayOf(40, 50, 60, 70)

        val (packed, hasRedundant) = RideComProtocol.packDualFrame(frame11, frame10)
        assertTrue(hasRedundant)

        val flags = RideComProtocol.FLAG_VOICE_ACTIVE or RideComProtocol.FLAG_FEC_PRESENT
        val (unpackedCurr, unpackedPrev) = RideComProtocol.unpackDualFrame(packed, flags)
        assertArrayEquals(frame11, unpackedCurr)
        assertNotNull(unpackedPrev)
        assertArrayEquals(frame10, unpackedPrev)

        // Verify JitterBuffer recovers dropped seq 10 from seq 11's piggybacked previous frame with 0 loss!
        val jb = JitterBuffer(JitterPreset.BALANCED)
        jb.push(9, byteArrayOf(9), RideComProtocol.FLAG_VOICE_ACTIVE)
        // Seq 10 was dropped on Wi-Fi, then Seq 11 arrives carrying Seq 10
        jb.push(10, unpackedPrev!!, RideComProtocol.FLAG_VOICE_ACTIVE)
        jb.push(11, unpackedCurr, flags)

        assertTrue(jb.pop() is PopResult.Frame) // 9
        val r10 = jb.pop()
        assertTrue(r10 is PopResult.Frame)
        assertArrayEquals(frame10, (r10 as PopResult.Frame).payload)
        assertEquals(0L, jb.totalLost)
    }

    @Test
    fun jitterBufferDoesNotCountFakeLossOrInflateBufferOnTalkspurtPause() {
        val jb = JitterBuffer(JitterPreset.AUTO)
        val initialBufferMs = jb.currentBufferMs()

        for (seq in 100..103) {
            jb.push(seq, byteArrayOf(seq.toByte()), RideComProtocol.FLAG_VOICE_ACTIVE)
        }
        jb.push(104, byteArrayOf(0), RideComProtocol.FLAG_TALKSPURT_END)

        for (i in 0 until 5) {
            val res = jb.pop()
            assertTrue("Expected Frame at index $i but got $res", res is PopResult.Frame)
        }

        assertEquals(PopResult.Buffering, jb.pop())
        assertEquals(0L, jb.totalLost)
        assertEquals(0f, jb.packetLossPercent(), 0.001f)
        assertEquals(initialBufferMs, jb.currentBufferMs())

        for (seq in 200..202) {
            jb.push(seq, byteArrayOf(seq.toByte()), RideComProtocol.FLAG_VOICE_ACTIVE)
        }
        for (i in 0 until 3) {
            assertTrue(jb.pop() is PopResult.Frame)
        }
        for (i in 0 until 6) {
            jb.pop()
        }
        assertEquals(0L, jb.totalLost)
        assertEquals(initialBufferMs, jb.currentBufferMs())
    }

    @Test
    fun jitterBufferDetectsGenuineMidStreamLossAndTriggersFecRecovery() {
        val jb = JitterBuffer(JitterPreset.BALANCED)
        jb.push(10, byteArrayOf(10), RideComProtocol.FLAG_VOICE_ACTIVE)
        jb.push(12, byteArrayOf(12), RideComProtocol.FLAG_VOICE_ACTIVE)
        jb.push(13, byteArrayOf(13), RideComProtocol.FLAG_VOICE_ACTIVE)

        val r10 = jb.pop()
        assertTrue(r10 is PopResult.Frame)

        val r11 = jb.pop()
        assertTrue("Expected FecRecovery for seq 11 but got $r11", r11 is PopResult.FecRecovery)
        assertArrayEquals(byteArrayOf(12), (r11 as PopResult.FecRecovery).nextPayload)
        assertEquals(1L, jb.totalLost)

        val r12 = jb.pop()
        assertTrue(r12 is PopResult.Frame)
        assertArrayEquals(byteArrayOf(12), (r12 as PopResult.Frame).payload)
    }

    @Test
    fun jitterBufferHandlesUint16WrapAround() {
        val jb = JitterBuffer(JitterPreset.BALANCED)
        val seqs = listOf(65534, 65535, 0, 1)
        for (s in seqs) {
            jb.push(s, byteArrayOf((s and 0xFF).toByte()), RideComProtocol.FLAG_VOICE_ACTIVE)
        }
        for (s in seqs) {
            val res = jb.pop()
            assertTrue(res is PopResult.Frame)
            assertEquals((s and 0xFF).toByte(), (res as PopResult.Frame).payload[0])
        }
        assertEquals(0L, jb.totalLost)
    }

    @Test
    fun adaptiveVoxOpensOnSpeechInFanAndSupportsAlwaysOpen() {
        val gate = VoxGate(thresholdDb = -54f, hangoverMs = 400L)

        // Quiet wind (-45dB) below floor+margin should not open gate
        val openOnWind = gate.processWithDsp(
            filteredDb = -45f,
            noiseFloorDb = -46f,
            windMode = WindMode.HIGHWAY,
            nowMs = 1000L
        )
        assertFalse(openOnWind)

        // Even in direct fan wind, normal speech (-34dB) easily crosses the -40.3dB protective ceiling
        val openOnSpeechInFan = gate.processWithDsp(
            filteredDb = -34f,
            noiseFloorDb = -20f,
            windMode = WindMode.HIGHWAY,
            nowMs = 1020L
        )
        assertTrue(openOnSpeechInFan)

        // Always-Open mode when slider is at <= -68dB
        gate.thresholdDb = -70f
        assertTrue(gate.isAlwaysOpen())
        assertTrue(gate.processWithDsp(-85f, -50f, WindMode.HIGHWAY, 2000L))
    }
}
