package com.ridecom.protocol

import com.ridecom.audio.SystemAudioSharer
import com.ridecom.audio.VoxGate
import com.ridecom.audio.WindMode
import com.ridecom.network.PeerSessionFilter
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
    fun harmonicVoxRejectsLoudTrafficEvenOnLevelBurstAndOpensOnThreeFrameSpeech() {
        val gate = VoxGate(thresholdDb = -46f, hangoverMs = 280L)

        // 1. Loud red-light traffic: ambient floor at -28 dB, exhaust/brake rumble at -22 dB with low speech confidence
        assertFalse(
            gate.processWithDsp(
                filteredDb = -22f,
                noiseFloorDb = -28f,
                windMode = WindMode.CRUISE,
                speechConfidence = 0.18f,
                nowMs = 1000L
            )
        )
        assertFalse(
            gate.processWithDsp(
                filteredDb = -21f,
                noiseFloorDb = -28f,
                windMode = WindMode.CRUISE,
                speechConfidence = 0.22f,
                nowMs = 1020L
            )
        )

        // 1b. +15 dB non-harmonic wind/traffic gust above activeThreshold in CRUISE MUST be rejected (no level bypass)
        for (frameIdx in 0..4) {
            assertFalse(
                gate.processWithDsp(
                    filteredDb = -4f,
                    noiseFloorDb = -28f,
                    windMode = WindMode.CRUISE,
                    speechConfidence = 0.20f,
                    nowMs = 1030L + frameIdx * 20L
                )
            )
        }

        // 2. Brief 2-frame (40ms) roadside horn/visor tap is rejected by 3-frame onset confirmation
        assertFalse(
            gate.processWithDsp(
                filteredDb = -12f,
                noiseFloorDb = -28f,
                windMode = WindMode.CRUISE,
                speechConfidence = 0.70f,
                nowMs = 1200L
            )
        )
        assertFalse(
            gate.processWithDsp(
                filteredDb = -13f,
                noiseFloorDb = -28f,
                windMode = WindMode.CRUISE,
                speechConfidence = 0.68f,
                nowMs = 1220L
            )
        )
        assertFalse(
            gate.processWithDsp(
                filteredDb = -26f,
                noiseFloorDb = -28f,
                windMode = WindMode.CRUISE,
                speechConfidence = 0.10f,
                nowMs = 1240L
            )
        )

        // 3. Genuine 3-frame (60ms) human speech above adaptive gate opens cleanly on the 3rd frame
        assertFalse(
            gate.processWithDsp(
                filteredDb = -16f,
                noiseFloorDb = -28f,
                windMode = WindMode.HIGHWAY,
                speechConfidence = 0.68f,
                nowMs = 1300L
            )
        )
        assertFalse(
            gate.processWithDsp(
                filteredDb = -15f,
                noiseFloorDb = -28f,
                windMode = WindMode.HIGHWAY,
                speechConfidence = 0.72f,
                nowMs = 1320L
            )
        )
        assertTrue(
            gate.processWithDsp(
                filteredDb = -15f,
                noiseFloorDb = -28f,
                windMode = WindMode.HIGHWAY,
                speechConfidence = 0.74f,
                nowMs = 1340L
            )
        )

        // 4. Slider is no longer artificially capped at -40 dB: setting -18 dB raises gate to >= -18 dB
        gate.reset()
        gate.thresholdDb = -18f
        assertTrue(gate.effectiveThresholdDb(WindMode.CRUISE, noiseFloorDb = -55f) >= -18f)

        // 5. Always-Open mode when slider is at <= -68 dB
        gate.thresholdDb = -70f
        assertTrue(gate.isAlwaysOpen())
        assertTrue(gate.processWithDsp(-85f, -50f, WindMode.HIGHWAY, speechConfidence = 0f, nowMs = 2000L))
    }

    @Test
    fun peerSessionFilterBlocksThirdPartyHijackAndAllowsPartnerRoam() {
        val filter = PeerSessionFilter(localSenderId = 100)

        // Rider B connects in Zero-Touch mode
        assertTrue(filter.shouldAccept("192.168.43.20", 200, PacketType.HELLO, "RiderB", 1000L))
        assertEquals(200, filter.lockedSenderId)

        // Rider C broadcasts HELLO on the same Hotspot while Rider B is active -> MUST BE BLOCKED
        assertFalse(filter.shouldAccept("192.168.43.30", 300, PacketType.HELLO, "RiderC", 1500L))
        assertFalse(filter.shouldAccept("192.168.43.30", 300, PacketType.AUDIO, null, 1520L))
        assertEquals(200, filter.lockedSenderId)

        // Rider B roams to a new IP with the same senderId -> ALLOWED
        assertTrue(filter.shouldAccept("192.168.43.25", 200, PacketType.AUDIO, null, 2000L))

        // Rider B sends BYE -> releases lock so Rider C can connect afterward
        assertTrue(filter.shouldAccept("192.168.43.25", 200, PacketType.BYE, null, 2500L))
        assertEquals(null, filter.lockedSenderId)
        assertTrue(filter.shouldAccept("192.168.43.30", 300, PacketType.HELLO, "RiderC", 2600L))
        assertEquals(300, filter.lockedSenderId)
    }

    @Test
    fun peerSessionFilterSmartReconnectMatchesExpectedNameOnRandomizedSubnet() {
        val filter = PeerSessionFilter(
            localSenderId = 100,
            pinnedHost = "192.168.187.142",
            expectedPeerName = "Galaxy A12"
        )

        // Unrelated 3rd rider on new subnet is rejected
        assertFalse(filter.shouldAccept("192.168.99.55", 300, PacketType.HELLO, "RandomRider", 1000L))

        // Saved partner appears on a newly randomized Android 11+ Hotspot subnet with matching name -> ACCEPTED
        assertTrue(filter.shouldAccept("192.168.99.210", 200, PacketType.HELLO, "Galaxy A12", 2500L))
        assertEquals(200, filter.lockedSenderId)
    }

    @Test
    fun coalescedMusicFramesUnpackCleanlyWithZeroLoss() {
        val jb = JitterBuffer(JitterPreset.STABLE)
        val frames = (0 until 6).map { byteArrayOf((it + 10).toByte()) }

        // Simulate 25 pps coalesced transmission: packets sent on odd sequences (1, 3, 5) carrying (prev, curr)
        for (odd in listOf(1, 3, 5)) {
            val (wire, hasRedundant) = RideComProtocol.packDualFrame(frames[odd], frames[odd - 1])
            assertTrue(hasRedundant)
            val flags = RideComProtocol.FLAG_FEC_PRESENT
            val (primary, prev) = RideComProtocol.unpackDualFrame(wire, flags)
            assertNotNull(prev)
            jb.push(odd - 1, prev!!, flags and RideComProtocol.FLAG_TALKSPURT_END.inv())
            jb.push(odd, primary, flags)
        }

        for (i in 0 until 6) {
            val res = jb.pop()
            assertTrue("Expected Frame at $i but got $res", res is PopResult.Frame)
            assertArrayEquals(frames[i], (res as PopResult.Frame).payload)
        }
        assertEquals(0L, jb.totalLost)
    }

    @Test
    fun peerSessionFilterHoldsAcrossScreenOffSilenceAndExpiresAfterTimeout() {
        val filter = PeerSessionFilter(localSenderId = 100)
        assertTrue(filter.shouldAccept("172.20.10.1", 200, PacketType.HELLO, "iPhone", 1000L))
        // Still alive after 6,000 ms of quiet riding (8,000 ms Hotspot screen-off timeout)
        assertTrue(filter.isSessionAlive(7000L))
        assertFalse(filter.shouldAccept("172.20.10.5", 300, PacketType.HELLO, "Intruder", 7000L))
        // Expires cleanly after > 8,000 ms without any packet
        assertFalse(filter.isSessionAlive(9500L))
    }

    @Test
    fun systemAudioSoftLimiterPreventsClippingAboveKnee() {
        assertEquals(18000.toShort(), SystemAudioSharer.softLimitPcm16(18000))
        val limited = SystemAudioSharer.softLimitPcm16(60000).toInt()
        assertTrue("Expected ceiling in 26000..27300 but got $limited", limited in 26000..27300)
        val negLimited = SystemAudioSharer.softLimitPcm16(-60000).toInt()
        assertTrue("Expected floor in -27300..-26000 but got $negLimited", negLimited in -27300..-26000)
    }

    @Test
    fun sixOrderAntiAliasingDecimatorSuppresses12kHzFoldbackOver35dB() {
        fun renderToneRms16k(freqHz: Double): Double {
            val sharer = SystemAudioSharer()
            val total48kFrames = 4800 // 100ms @ 48kHz -> 1600 samples @ 16kHz
            val stereoRaw = ShortArray(total48kFrames * 2)
            for (n in 0 until total48kFrames) {
                val sample = (kotlin.math.sin(2.0 * Math.PI * freqHz * n / 48000.0) * 16384.0).toInt().toShort()
                stereoRaw[n * 2] = sample
                stereoRaw[n * 2 + 1] = sample
            }
            val out16k = FloatArray(total48kFrames / 3)
            val count = sharer.downconvertTo16kMonoFloat(
                raw = stereoRaw,
                readShorts = stereoRaw.size,
                channels = 2,
                decimation = 3,
                out16k = out16k
            )
            assertEquals(1600, count)
            var sumSq = 0.0
            val steadyStart = 320 // skip initial 20ms filter settle
            for (i in steadyStart until count) {
                val v = out16k[i].toDouble()
                sumSq += v * v
            }
            return kotlin.math.sqrt(sumSq / (count - steadyStart))
        }

        val passbandRms = renderToneRms16k(1000.0)
        val aliasRms = renderToneRms16k(12000.0)
        assertTrue("Passband 1kHz RMS should stay strong, got $passbandRms", passbandRms > 0.25)
        val attenuationDb = 20.0 * kotlin.math.log10(passbandRms / aliasRms.coerceAtLeast(1e-9))
        assertTrue("Expected > 35 dB rejection of 12kHz foldback, got $attenuationDb dB", attenuationDb > 35.0)
    }

    @Test
    fun multiFrameMusicCoalescingRecoversDropped40msPacketInRealTime() {
        val jb = JitterBuffer(JitterPreset.STABLE, isMusicStream = true)
        val totalFrames = 24
        val allFrames = (0 until totalFrames).map { byteArrayOf((it + 1).toByte(), 0x55) }
        val history = ArrayDeque<ByteArray>(4)
        val decodedOrder = ArrayList<ByteArray>()

        // Simulate 25 pps transmission (1 UDP packet every 2 frames = 40ms) while RX pops every 20ms
        for (seq in 0 until totalFrames) {
            if (history.size >= 4) history.removeLast()
            history.addFirst(allFrames[seq])

            if (seq % 2 == 1) {
                val (wire, isMulti) = RideComProtocol.packMultiFrame(history.toList())
                assertTrue(isMulti)
                val flags = RideComProtocol.FLAG_MULTI_FRAME

                // Drop an entire 40ms UDP packet at seq == 15 cleanly; seq == 17 carries [17, 16, 15, 14]!
                if (seq != 15) {
                    val unpacked = RideComProtocol.unpackFrames(wire, flags)
                    assertEquals(minOf(4, seq + 1), unpacked.size)
                    for (i in unpacked.size - 1 downTo 0) {
                        val fSeq = (seq - i) and 0xFFFF
                        val fFlags = if (i > 0) (flags and RideComProtocol.FLAG_TALKSPURT_END.inv()) else flags
                        jb.push(fSeq, unpacked[i], fFlags)
                    }
                }
            }

            // Receiver 20ms playback clock tick: must NOT prematurely rearm before 12 frames (0..11) finish buffering!
            val pop = jb.pop()
            if (seq < 11) {
                assertEquals("Should still be buffering at frame $seq", PopResult.Buffering, pop)
            } else if (pop is PopResult.Frame) {
                decodedOrder.add(pop.payload)
            } else {
                throw AssertionError("Expected Frame at seq=$seq once 12 frames arrived, got $pop")
            }
        }

        // Drain the remaining frames buffered in the 240ms music jitter buffer
        while (decodedOrder.size < totalFrames) {
            when (val res = jb.pop()) {
                is PopResult.Frame -> decodedOrder.add(res.payload)
                is PopResult.Buffering -> break
                else -> throw AssertionError("Unexpected $res after coalesced packet recovery")
            }
        }

        assertEquals(totalFrames, decodedOrder.size)
        for (i in 0 until totalFrames) {
            assertArrayEquals("Mismatch at frame $i", allFrames[i], decodedOrder[i])
        }
        assertEquals(0L, jb.totalLost)
    }

    @Test
    fun musicJitterBufferAbsorbs200msWifiStallAndBurstWithoutDropout() {
        val jb = JitterBuffer(JitterPreset.STABLE, isMusicStream = true)
        val prebufferCount = 12
        for (s in 0 until prebufferCount) {
            jb.push(s, byteArrayOf((s and 0xFF).toByte()), 0)
        }

        // Simulate 200ms Wi-Fi/BT 2.4GHz coexistence stall: 10 consecutive 20ms pops with zero arrivals
        val played = ArrayList<Int>()
        for (tick in 0 until 10) {
            val res = jb.pop()
            assertTrue("Expected smooth Frame during 200ms Wi-Fi stall at tick $tick, got $res", res is PopResult.Frame)
            played.add((res as PopResult.Frame).payload[0].toInt() and 0xFF)
        }

        // Bursty Wi-Fi catch-up delivers frames 12..21 all at once
        for (s in prebufferCount until 22) {
            jb.push(s, byteArrayOf((s and 0xFF).toByte()), 0)
        }
        for (tick in 10 until 22) {
            val res = jb.pop()
            assertTrue("Expected Frame at $tick after burst arrival, got $res", res is PopResult.Frame)
            played.add((res as PopResult.Frame).payload[0].toInt() and 0xFF)
        }

        assertEquals((0 until 22).toList(), played)
        assertEquals(0L, jb.totalLost)
    }

    @Test
    fun voiceAutoJitterBufferSurvives160msYoutubeHotspotStallAndAdaptsUp() {
        val jb = JitterBuffer(JitterPreset.AUTO)
        assertEquals(60, jb.currentBufferMs())

        // Initial 4-frame voice burst opens buffer (60ms -> 3 frames)
        for (s in 0 until 4) {
            jb.push(s, byteArrayOf((s + 1).toByte()), RideComProtocol.FLAG_VOICE_ACTIVE)
        }
        for (s in 0 until 4) {
            val res = jb.pop()
            assertTrue("Expected Frame at $s", res is PopResult.Frame)
        }

        // Simulate 160ms (8 frames) YouTube/browser downlink stall mid-sentence: must NOT wipe/rearm (limit is 220ms)
        for (missingIdx in 4 until 12) {
            val res = jb.pop()
            assertEquals("Expected Missing (PLC) during 160ms stall at seq=$missingIdx", PopResult.Missing, res)
        }

        // Delayed Hotspot burst arrives all at once (frames 12..19)
        for (s in 12 until 20) {
            jb.push(s, byteArrayOf((s + 1).toByte()), RideComProtocol.FLAG_VOICE_ACTIVE)
        }
        assertTrue(
            "Expected AUTO voice buffer to adapt above 60ms after 160ms Hotspot stall, got ${jb.currentBufferMs()}ms",
            jb.currentBufferMs() > 60
        )

        val playedBurst = ArrayList<Int>()
        for (tick in 12 until 20) {
            val res = jb.pop()
            assertTrue("Expected Frame at $tick after burst arrival, got $res", res is PopResult.Frame)
            playedBurst.add((res as PopResult.Frame).payload[0].toInt() and 0xFF)
        }
        assertEquals((13..20).toList(), playedBurst)
    }

    @Test
    fun threeFrameVoiceRedundancyRecoversTwoConsecutiveDroppedPackets() {
        val jb = JitterBuffer(JitterPreset.AUTO)
        val frames = (0 until 8).map { byteArrayOf((it + 10).toByte()) }
        val history = ArrayDeque<ByteArray>(3)

        for (seq in frames.indices) {
            if (history.size >= 3) history.removeLast()
            history.addFirst(frames[seq])
            val (wire, isMulti) = RideComProtocol.packMultiFrame(history.toList())
            val flags = RideComProtocol.FLAG_VOICE_ACTIVE or if (isMulti) RideComProtocol.FLAG_MULTI_FRAME else 0

            // Drop 2 consecutive voice UDP packets (seq 3 and seq 4 = 40ms loss)
            if (seq == 3 || seq == 4) continue

            val unpacked = RideComProtocol.unpackFrames(wire, flags)
            for (i in unpacked.size - 1 downTo 0) {
                val fSeq = (seq - i) and 0xFFFF
                val fFlags = if (i > 0) (flags and RideComProtocol.FLAG_TALKSPURT_END.inv()) else flags
                jb.push(fSeq, unpacked[i], fFlags)
            }
        }

        for (i in frames.indices) {
            val res = jb.pop()
            assertTrue("Expected recovered Frame at $i but got $res", res is PopResult.Frame)
            assertArrayEquals(frames[i], (res as PopResult.Frame).payload)
        }
        assertEquals(0L, jb.totalLost)
    }

    @Test
    fun peerSessionFilterRecoversAcrossWifiDropNewDhcpIpAndSameIpAppRestart() {
        val filter = PeerSessionFilter(
            localSenderId = 100,
            pinnedHost = "172.20.10.2",
            expectedPeerName = null
        )

        // Initial connect via Direct IP / Join Host without expectedPeerName
        assertTrue(filter.shouldAccept("172.20.10.2", 200, PacketType.HELLO, "Galaxy A12", 1000L))
        assertEquals(200, filter.lockedSenderId)

        // Partner restarts RideCom on the same IP within 2s (before 8s timeout) -> immediately re-linked
        assertTrue(filter.shouldAccept("172.20.10.2", 205, PacketType.HELLO, "Galaxy A12", 3000L))
        assertEquals(205, filter.lockedSenderId)

        // Unrelated 3rd-party device on Hotspot is still blocked while alive
        assertFalse(filter.shouldAccept("172.20.10.9", 999, PacketType.HELLO, "Intruder", 3500L))

        // Simulate >8s Wi-Fi drop (nowMs = 15000L) where Hotspot DHCP assigns a brand-new IP 172.20.10.3:
        // 1. Intruder on 172.20.10.9 is still rejected
        assertFalse(filter.shouldAccept("172.20.10.9", 999, PacketType.HELLO, "Intruder", 15000L))
        // 2. Partner sending AUDIO/PING with same senderId=205 from new IP 172.20.10.3 is immediately accepted!
        assertTrue(filter.shouldAccept("172.20.10.3", 205, PacketType.AUDIO, null, 15100L))
        assertEquals(205, filter.lockedSenderId)

        // Simulate another >8s Wi-Fi drop + partner app restart (new senderId=210) on new IP 172.20.10.4:
        // Accepted via learnedPeerName ("Galaxy A12")!
        assertTrue(filter.shouldAccept("172.20.10.4", 210, PacketType.HELLO, "Galaxy A12", 26000L))
        assertEquals(210, filter.lockedSenderId)
    }

    @Test
    fun jitterBufferAbsorbsIosInstallTapBurstsWithZeroDroppedFrames() {
        fun verifyTapCadence(burstSize: Int, burstCount: Int) {
            val jb = JitterBuffer(JitterPreset.AUTO)
            val totalFrames = burstSize * burstCount
            val played = ArrayList<Int>(totalFrames)
            var lateMissingAfterSecondBurst = 0

            // Simulate receiver popping strictly every 20ms while iOS delivers burstSize frames
            // every (burstSize * 20ms), with Burst 1 arriving slightly early and Burst 2 arriving 1 tick late.
            for (b in 0 until burstCount) {
                val baseSeq = b * burstSize
                if (b == 1) {
                    // Simulate 1-tick (20ms) tail stall before Burst 2 lands
                    val stallPop = jb.pop()
                    assertEquals(PopResult.Missing, stallPop)
                }
                for (i in 0 until burstSize) {
                    val seq = baseSeq + i
                    jb.push(seq, byteArrayOf((seq and 0xFF).toByte(), (seq ushr 8).toByte()), RideComProtocol.FLAG_VOICE_ACTIVE)
                }
                for (tick in 0 until burstSize) {
                    when (val res = jb.pop()) {
                        is PopResult.Frame -> {
                            val seq = (res.payload[0].toInt() and 0xFF) or ((res.payload[1].toInt() and 0xFF) shl 8)
                            played.add(seq)
                        }
                        is PopResult.Buffering -> Unit
                        else -> if (b >= 2) lateMissingAfterSecondBurst++
                    }
                }
            }

            while (played.size < totalFrames) {
                val res = jb.pop()
                if (res is PopResult.Frame) {
                    val seq = (res.payload[0].toInt() and 0xFF) or ((res.payload[1].toInt() and 0xFF) shl 8)
                    played.add(seq)
                } else {
                    break
                }
            }

            assertEquals("Zero frames may be dropped for burstSize=$burstSize", (0 until totalFrames).toList(), played)
            assertEquals("Total lost must remain 0 for burstSize=$burstSize", 0L, jb.totalLost)
            assertEquals("Bursts 3..N must have zero starvation misses once cushioned", 0, lateMissingAfterSecondBurst)
        }

        // Standard 200ms tap bursts (10 frames) and 16kHz BT HFP 260ms tap bursts (13 frames)
        verifyTapCadence(burstSize = 10, burstCount = 12)
        verifyTapCadence(burstSize = 13, burstCount = 10)
    }
}
