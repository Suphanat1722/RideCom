package com.ridecom.network

import android.os.SystemClock
import com.ridecom.protocol.PacketType
import com.ridecom.protocol.RideComPacket
import com.ridecom.protocol.RideComProtocol
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * Pure, testable session-pinning filter that prevents 3rd-party broadcast HELLO/AUDIO packets
 * from hijacking an active 1-to-1 intercom call while still allowing the locked partner to roam
 * across IP/port changes or reconnect by name if an Android 11+ Hotspot randomized its subnet.
 */
internal class PeerSessionFilter(
    private val localSenderId: Int,
    val pinnedHost: String? = null,
    val expectedPeerName: String? = null,
    private val sessionTimeoutMs: Long = 8000L
) {
    var lockedSenderId: Int? = null
        private set
    var lastPeerRxMs: Long = 0L
        private set
    private var lastKnownSenderId: Int? = null
    private var lastKnownPeerIp: String? = null
    private var learnedPeerName: String? = expectedPeerName?.trim()?.takeIf { it.isNotEmpty() }

    fun isSessionAlive(nowMs: Long): Boolean =
        lockedSenderId != null && lastPeerRxMs > 0L && (nowMs - lastPeerRxMs) < sessionTimeoutMs

    fun shouldAccept(
        srcIp: String,
        pktSenderId: Int,
        pktType: PacketType,
        pktPeerName: String?,
        nowMs: Long
    ): Boolean {
        if (pktSenderId == localSenderId) return false

        val cleanPeerName = pktPeerName?.trim()?.takeIf { it.isNotEmpty() }
        val targetExpectedName = learnedPeerName ?: expectedPeerName?.trim()?.takeIf { it.isNotEmpty() }

        val alive = isSessionAlive(nowMs)
        if (alive) {
            if (pktSenderId != lockedSenderId) {
                // Allow immediate re-handshake if our already-locked partner restarted their app on the same IP/name
                val isKnownPartnerRestart = pktType == PacketType.HELLO &&
                    lastKnownPeerIp != null && srcIp == lastKnownPeerIp &&
                    (targetExpectedName == null || (cleanPeerName != null && cleanPeerName.equals(targetExpectedName, ignoreCase = true)))
                if (!isKnownPartnerRestart) {
                    return false
                }
                lockedSenderId = pktSenderId
                lastKnownSenderId = pktSenderId
            }
            if (pktType == PacketType.BYE) {
                lockedSenderId = null
                lastKnownSenderId = null
                lastKnownPeerIp = null
                lastPeerRxMs = 0L
            } else {
                lastPeerRxMs = nowMs
                if (srcIp.isNotBlank()) lastKnownPeerIp = srcIp
                if (cleanPeerName != null) learnedPeerName = cleanPeerName
            }
            return true
        }

        // Not currently in an active session (initial connect or timed out after Wi-Fi drop)
        val matchesPreviousSessionSender = (lastKnownSenderId != null && pktSenderId == lastKnownSenderId)
        if (!pinnedHost.isNullOrBlank() && !matchesPreviousSessionSender) {
            val matchesPinnedIp = (srcIp == pinnedHost) || (lastKnownPeerIp != null && srcIp == lastKnownPeerIp)
            val matchesExpectedName = !targetExpectedName.isNullOrBlank() &&
                (pktType == PacketType.HELLO || pktType == PacketType.HELLO_ACK) &&
                cleanPeerName != null &&
                cleanPeerName.equals(targetExpectedName, ignoreCase = true)
            if (!matchesPinnedIp && !matchesExpectedName) {
                return false
            }
        }

        if (pktType == PacketType.BYE) {
            lockedSenderId = null
            lastKnownSenderId = null
            lastKnownPeerIp = null
            lastPeerRxMs = 0L
            return true
        }

        lockedSenderId = pktSenderId
        lastKnownSenderId = pktSenderId
        if (srcIp.isNotBlank()) lastKnownPeerIp = srcIp
        if (cleanPeerName != null) learnedPeerName = cleanPeerName
        lastPeerRxMs = nowMs
        return true
    }

    fun reset() {
        lockedSenderId = null
        lastKnownSenderId = null
        lastKnownPeerIp = null
        learnedPeerName = expectedPeerName?.trim()?.takeIf { it.isNotEmpty() }
        lastPeerRxMs = 0L
    }
}

class UdpIntercomClient(
    private val localName: String,
    private val bindPort: Int = RideComProtocol.DEFAULT_PORT
) {
    private val senderId: Int = Random.nextInt(1, 65535)
    private val txVoiceSeq = AtomicInteger(0)
    private val txMusicSeq = AtomicInteger(0)
    private val running = AtomicBoolean(false)

    @Volatile
    private var socket: DatagramSocket? = null
    private val socketSwapLock = Any()
    private var rxThread: Thread? = null
    private var keepAliveThread: Thread? = null
    private var sessionFilter: PeerSessionFilter = PeerSessionFilter(senderId)
    @Volatile
    private var realGatewayIp: String? = null
    private var lastObservedLocalIp: String? = null
    private val pendingSocketRebind = AtomicBoolean(false)
    @Volatile
    private var roamedAtMs: Long = 0L
    private val consecutiveSendErrors = AtomicInteger(0)
    @Volatile
    private var lastMediaTxMs: Long = 0L
    @Volatile
    private var lastRemoteMediaRxMs: Long = 0L
    @Volatile
    private var lastRxWakeTxMs: Long = 0L
    private val keepAliveMonitor = Object()

    private val recentVoiceFrames = ArrayDeque<ByteArray>(3)
    private val voiceTxLock = Any()

    private val recentMusicFrames = ArrayDeque<ByteArray>(4)
    private var pendingCoalescedMusic: ByteArray? = null
    private val musicTxLock = Any()

    @Volatile
    var peerAddress: InetAddress? = null
        private set

    @Volatile
    var peerPort: Int = bindPort
        private set

    @Volatile
    var peerName: String = ""
        private set

    @Volatile
    var lastPeerRxMs: Long = 0L
        private set

    @Volatile
    var rttMs: Int = 0
        private set

    private fun createAndBindSocket(): DatagramSocket {
        val sock = DatagramSocket(null)
        sock.reuseAddress = true
        sock.broadcast = true
        sock.soTimeout = 500
        sock.sendBufferSize = 262144
        sock.receiveBufferSize = 262144
        // Keep default Best-Effort IP_TOS (0x00 / WMM AC_BE, TXOP=0) so 2.4GHz Wi-Fi never enters
        // WMM U-APSD/TXOP bursts or interferes with 10-minute WPA2 GTK rekeys during BT SCO calls.
        sock.bind(InetSocketAddress(this.bindPort))
        return sock
    }

    fun updateGatewayHint(gwIp: String?) {
        val trimmed = gwIp?.trim()?.takeIf { it.isNotEmpty() } ?: return
        realGatewayIp = trimmed
    }

    fun onWifiReconnected(gwIp: String?) {
        updateGatewayHint(gwIp)
        roamedAtMs = SystemClock.elapsedRealtime()
        pendingSocketRebind.set(true)
    }

    private fun rebindSocketLockedOrSwap(): Boolean {
        synchronized(socketSwapLock) {
            if (!running.get()) return false
            val oldSock = socket
            socket = null
            try {
                oldSock?.close()
            } catch (_: Throwable) {}
            for (attempt in 0 until 3) {
                if (!running.get()) return false
                try {
                    socket = createAndBindSocket()
                    consecutiveSendErrors.set(0)
                    return true
                } catch (_: Throwable) {
                    try { Thread.sleep(60L) } catch (_: InterruptedException) { return false }
                }
            }
            return false
        }
    }

    fun start(
        targetHost: String?,
        targetPort: Int = bindPort,
        expectedPeerName: String? = null,
        gatewayHintIp: String? = null,
        onAudioPacket: (RideComPacket) -> Unit,
        onMusicPacket: (RideComPacket) -> Unit = {},
        onPeerUpdate: (connected: Boolean, name: String, ip: String, rttMs: Int) -> Unit
    ) {
        if (!running.compareAndSet(false, true)) return

        socket = createAndBindSocket()
        peerPort = targetPort
        synchronized(voiceTxLock) { recentVoiceFrames.clear() }
        consecutiveSendErrors.set(0)
        pendingSocketRebind.set(false)
        roamedAtMs = 0L
        lastMediaTxMs = 0L
        lastRemoteMediaRxMs = 0L
        lastRxWakeTxMs = 0L
        lastObservedLocalIp = PeerDiscovery.getLocalWifiIp()
        synchronized(musicTxLock) {
            pendingCoalescedMusic = null
            recentMusicFrames.clear()
        }
        realGatewayIp = gatewayHintIp?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedTarget = targetHost?.trim()?.takeIf { it.isNotEmpty() }
        sessionFilter = PeerSessionFilter(
            localSenderId = senderId,
            pinnedHost = normalizedTarget,
            expectedPeerName = expectedPeerName?.trim()?.takeIf { it.isNotEmpty() }
        )

        rxThread = Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            val buf = ByteArray(1500)
            val dgram = DatagramPacket(buf, buf.size)
            while (running.get()) {
                val activeSock = socket
                if (activeSock == null || activeSock.isClosed) {
                    if (!running.get()) break
                    try { Thread.sleep(40L) } catch (_: InterruptedException) { break }
                    continue
                }
                try {
                    activeSock.receive(dgram)
                    val packet = RideComPacket.decode(dgram.data, dgram.length) ?: continue
                    if (packet.senderId == senderId) continue

                    val srcAddr = dgram.address
                    val srcIp = srcAddr.hostAddress ?: ""
                    val srcPort = dgram.port
                    val now = SystemClock.elapsedRealtime()
                    val wasAlive = sessionFilter.isSessionAlive(now)

                    val pktPeerName = if (packet.type == PacketType.HELLO || packet.type == PacketType.HELLO_ACK) {
                        packet.payload.toString(Charsets.UTF_8).trim().ifBlank { null }
                    } else null

                    if (!sessionFilter.shouldAccept(srcIp, packet.senderId, packet.type, pktPeerName, now)) {
                        continue
                    }

                    lastPeerRxMs = sessionFilter.lastPeerRxMs

                    if (packet.type != PacketType.BYE && (peerAddress == null || peerAddress != srcAddr || peerPort != srcPort)) {
                        peerAddress = srcAddr
                        peerPort = srcPort
                    }

                    when (packet.type) {
                        PacketType.AUDIO -> {
                            val prevRemoteMedia = lastRemoteMediaRxMs
                            lastRemoteMediaRxMs = now
                            if ((now - prevRemoteMedia) >= 180L && (now - lastMediaTxMs) >= 150L) {
                                synchronized(keepAliveMonitor) { keepAliveMonitor.notifyAll() }
                            }
                            onAudioPacket(packet)
                            if (!wasAlive) {
                                val resolved = peerName.ifBlank { srcIp.ifBlank { "Peer" } }
                                onPeerUpdate(true, resolved, srcIp, rttMs)
                            }
                        }
                        PacketType.MUSIC -> {
                            val prevRemoteMedia = lastRemoteMediaRxMs
                            lastRemoteMediaRxMs = now
                            if ((now - prevRemoteMedia) >= 180L && (now - lastMediaTxMs) >= 150L) {
                                synchronized(keepAliveMonitor) { keepAliveMonitor.notifyAll() }
                            }
                            onMusicPacket(packet)
                            if (!wasAlive) {
                                val resolved = peerName.ifBlank { srcIp.ifBlank { "Peer" } }
                                onPeerUpdate(true, resolved, srcIp, rttMs)
                            }
                        }
                        PacketType.HELLO -> {
                            peerName = pktPeerName ?: srcIp.ifBlank { "Peer" }
                            sendControlTo(PacketType.HELLO_ACK, localName.toByteArray(Charsets.UTF_8), srcAddr, srcPort)
                            onPeerUpdate(true, peerName, srcIp, rttMs)
                        }
                        PacketType.HELLO_ACK -> {
                            peerName = pktPeerName ?: srcIp.ifBlank { "Peer" }
                            onPeerUpdate(true, peerName, srcIp, rttMs)
                        }
                        PacketType.PING -> {
                            sendControl(PacketType.PONG, packet.payload)
                        }
                        PacketType.PONG -> {
                            if (packet.payload.size >= 8) {
                                val sent = ByteBuffer.wrap(packet.payload).order(ByteOrder.BIG_ENDIAN).long
                                rttMs = (now - sent).coerceIn(0L, 9999L).toInt()
                                onPeerUpdate(true, peerName.ifBlank { srcIp.ifBlank { "Peer" } }, srcIp, rttMs)
                            }
                        }
                        PacketType.BYE -> {
                            lastPeerRxMs = 0L
                            rttMs = 0
                            onPeerUpdate(false, peerName, srcIp, 0)
                        }
                    }
                } catch (_: java.net.SocketTimeoutException) {
                    val alive = sessionFilter.isSessionAlive(SystemClock.elapsedRealtime())
                    onPeerUpdate(alive, peerName, peerAddress?.hostAddress ?: "", if (alive) rttMs else 0)
                } catch (_: Throwable) {
                    if (!running.get()) break
                    try { Thread.sleep(25L) } catch (_: InterruptedException) { break }
                }
            }
        }, "RideCom-UdpRx").apply { start() }

        keepAliveThread = Thread({
            if (normalizedTarget != null) {
                try {
                    peerAddress = InetAddress.getByName(normalizedTarget)
                } catch (_: Throwable) {}
            }
            val helloBytes = localName.toByteArray(Charsets.UTF_8)
            val emptyBytes = ByteArray(0)
            var scanTicks = 0
            var lastPingTxMs = 0L
            var ipPollTick = 0
            while (running.get()) {
                val now = SystemClock.elapsedRealtime()
                val alive = sessionFilter.isSessionAlive(now)
                val rxSilenceMs = if (lastPeerRxMs > 0L) (now - lastPeerRxMs) else Long.MAX_VALUE
                val rxHealthy = alive && rxSilenceMs < 2500L && consecutiveSendErrors.get() < 2
                val target = peerAddress
                var ipJustRoamed = false

                ipPollTick++
                val shouldPollIp = pendingSocketRebind.get() || (if (alive) (ipPollTick % 4 == 0) else (ipPollTick % 2 == 0))
                if (shouldPollIp) {
                    val currentLocalIp = PeerDiscovery.getLocalWifiIp()
                    if (currentLocalIp != lastObservedLocalIp) {
                        val regainedOrRoamed = (currentLocalIp != null && currentLocalIp != lastObservedLocalIp)
                        lastObservedLocalIp = currentLocalIp
                        if (regainedOrRoamed) {
                            roamedAtMs = now
                            pendingSocketRebind.set(true)
                            ipJustRoamed = true
                        }
                    }
                }

                var forceRebind = false
                if (pendingSocketRebind.get()) {
                    if (!rxHealthy) {
                        forceRebind = pendingSocketRebind.compareAndSet(true, false)
                    } else if (roamedAtMs > 0L && (now - roamedAtMs) >= 3000L) {
                        pendingSocketRebind.set(false)
                    }
                }
                val sockClosed = (socket == null || socket?.isClosed == true)
                val needsRebind = forceRebind || (!alive && (sockClosed || consecutiveSendErrors.get() >= 3)) || consecutiveSendErrors.get() >= 4
                val didRebind = if (needsRebind) rebindSocketLockedOrSwap() else false
                if (didRebind || ipJustRoamed) {
                    if (target != null) {
                        sendControlTo(PacketType.HELLO, helloBytes, target, peerPort)
                    }
                    for (bcastAddr in discoverBroadcastTargets()) {
                        sendControlTo(PacketType.HELLO, helloBytes, bcastAddr, bindPort)
                    }
                }

                if (!alive) {
                    lastPingTxMs = 0L
                    if (scanTicks % 2 == 0) {
                        if (target != null) {
                            sendControlTo(PacketType.HELLO, helloBytes, target, peerPort)
                        }
                        val allowSubnetBroadcast = (normalizedTarget == null) || (scanTicks >= 4)
                        if (allowSubnetBroadcast) {
                            for (bcastAddr in discoverBroadcastTargets()) {
                                sendControlTo(PacketType.HELLO, helloBytes, bcastAddr, bindPort)
                            }
                        }
                    }
                    scanTicks++
                } else if (target != null) {
                    scanTicks = 0
                    // Prevent Android 10+ screen-off 802.11 Power-Save DTIM sleep while partner is speaking:
                    // transmit a 12-byte PM=0 PONG pulse every ~160ms ONLY while incoming media is active.
                    val remoteMediaActive = lastRemoteMediaRxMs > 0L && (now - lastRemoteMediaRxMs) < 900L
                    if (remoteMediaActive && (now - lastMediaTxMs) >= 150L && (now - lastRxWakeTxMs) >= 150L) {
                        lastRxWakeTxMs = now
                        sendControl(PacketType.PONG, emptyBytes)
                    }

                    // Low-overhead 2.0s idle Ping keeps NAT/ARP alive while minimizing 2.4GHz Wi-Fi/BT SCO airtime
                    val isIdleSilence = (now - lastMediaTxMs) >= 1800L
                    val pingIntervalMs = if (isIdleSilence) 2000L else 6000L
                    if (lastPingTxMs == 0L || (now - lastPingTxMs) >= pingIntervalMs) {
                        lastPingTxMs = now
                        val pingPayload = ByteBuffer.allocate(8)
                            .order(ByteOrder.BIG_ENDIAN)
                            .putLong(now)
                            .array()
                        sendControl(PacketType.PING, pingPayload)
                    }
                }
                val afterMs = SystemClock.elapsedRealtime()
                val sleepMs = if (alive && lastRemoteMediaRxMs > 0L && (afterMs - lastRemoteMediaRxMs) < 900L) 160L else 500L
                try {
                    synchronized(keepAliveMonitor) {
                        if (running.get()) keepAliveMonitor.wait(sleepMs)
                    }
                } catch (_: InterruptedException) {
                    break
                }
            }
        }, "RideCom-KeepAlive").apply { start() }
    }

    fun sendAudio(opusPayload: ByteArray, flags: Int) {
        val target = peerAddress ?: return
        val sock = socket ?: return
        val isEnd = (flags and RideComProtocol.FLAG_TALKSPURT_END) != 0

        val seq: Int
        val wirePayload: ByteArray
        val finalFlags: Int
        synchronized(voiceTxLock) {
            seq = txVoiceSeq.getAndIncrement() and 0xFFFF
            if (recentVoiceFrames.size >= 3) {
                recentVoiceFrames.removeLast()
            }
            recentVoiceFrames.addFirst(opusPayload)
            val (packed, isMulti) = RideComProtocol.packMultiFrame(recentVoiceFrames.toList())
            if (isEnd) {
                recentVoiceFrames.clear()
            }
            wirePayload = packed
            finalFlags = if (isMulti) (flags or RideComProtocol.FLAG_MULTI_FRAME) else flags
        }

        val now = SystemClock.elapsedRealtime()
        lastMediaTxMs = now
        val packet = RideComPacket(
            type = PacketType.AUDIO,
            flags = finalFlags,
            sequence = seq,
            senderId = senderId,
            timestampMs = now,
            payload = wirePayload
        ).encode()
        try {
            sock.send(DatagramPacket(packet, packet.size, target, peerPort))
            consecutiveSendErrors.set(0)
        } catch (_: Throwable) {
            consecutiveSendErrors.incrementAndGet()
        }
    }

    fun sendMusic(opusPayload: ByteArray, flags: Int, coalesce: Boolean = true) {
        val target = peerAddress ?: return
        val sock = socket ?: return
        val isEnd = (flags and RideComProtocol.FLAG_TALKSPURT_END) != 0

        val seq: Int
        val wirePayload: ByteArray
        val finalFlags: Int

        synchronized(musicTxLock) {
            if (recentMusicFrames.size >= 4) {
                recentMusicFrames.removeLast()
            }
            recentMusicFrames.addFirst(opusPayload)

            if (coalesce && !isEnd && pendingCoalescedMusic == null) {
                // Hold odd frame for 20ms so two new music frames (plus 2 redundant history frames)
                // travel in 1 UDP packet at 25 pps, halving 2.4 GHz Wi-Fi / BT HFP contention.
                txMusicSeq.getAndIncrement()
                pendingCoalescedMusic = opusPayload
                return
            }

            seq = txMusicSeq.getAndIncrement() and 0xFFFF
            pendingCoalescedMusic = null
            val (packed, isMulti) = RideComProtocol.packMultiFrame(recentMusicFrames.toList())
            if (isEnd) {
                recentMusicFrames.clear()
            }
            wirePayload = packed
            finalFlags = if (isMulti) (flags or RideComProtocol.FLAG_MULTI_FRAME) else flags
        }

        val now = SystemClock.elapsedRealtime()
        lastMediaTxMs = now
        val packet = RideComPacket(
            type = PacketType.MUSIC,
            flags = finalFlags,
            sequence = seq,
            senderId = senderId,
            timestampMs = now,
            payload = wirePayload
        ).encode()
        try {
            sock.send(DatagramPacket(packet, packet.size, target, peerPort))
            consecutiveSendErrors.set(0)
        } catch (_: Throwable) {
            consecutiveSendErrors.incrementAndGet()
        }
    }

    private fun sendControl(type: PacketType, payload: ByteArray) {
        val target = peerAddress ?: return
        sendControlTo(type, payload, target, peerPort)
    }

    private fun sendControlTo(type: PacketType, payload: ByteArray, target: InetAddress, port: Int) {
        val sock = socket ?: return
        val packet = RideComPacket(
            type = type,
            senderId = senderId,
            timestampMs = SystemClock.elapsedRealtime(),
            payload = payload
        ).encode()
        try {
            sock.send(DatagramPacket(packet, packet.size, target, port))
            consecutiveSendErrors.set(0)
        } catch (_: Throwable) {
            consecutiveSendErrors.incrementAndGet()
        }
    }

    private fun discoverBroadcastTargets(): List<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
        realGatewayIp?.let { gw ->
            try { targets.add(InetAddress.getByName(gw)) } catch (_: Throwable) {}
        }
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return emptyList()
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                val ifName = iface.name.lowercase()
                if (ifName.startsWith("rmnet") || ifName.startsWith("ccmni") || ifName.startsWith("dummy")) continue
                for (ia in iface.interfaceAddresses) {
                    val addr = ia.address
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        ia.broadcast?.let { targets.add(it) }
                        val rawBytes = addr.address
                        val prefix = ia.networkPrefixLength.toInt()
                        if (rawBytes.size == 4 && prefix in 8..30) {
                            val ipInt = ((rawBytes[0].toInt() and 0xFF) shl 24) or
                                ((rawBytes[1].toInt() and 0xFF) shl 16) or
                                ((rawBytes[2].toInt() and 0xFF) shl 8) or
                                (rawBytes[3].toInt() and 0xFF)
                            val mask = (-1) shl (32 - prefix)
                            val bcastInt = ipInt or mask.inv()
                            val bcastBytes = byteArrayOf(
                                ((bcastInt ushr 24) and 0xFF).toByte(),
                                ((bcastInt ushr 16) and 0xFF).toByte(),
                                ((bcastInt ushr 8) and 0xFF).toByte(),
                                (bcastInt and 0xFF).toByte()
                            )
                            try { targets.add(InetAddress.getByAddress(bcastBytes)) } catch (_: Throwable) {}
                        }
                        val ip = addr.hostAddress ?: continue
                        val parts = ip.split(".")
                        if (parts.size == 4) {
                            try {
                                targets.add(InetAddress.getByName("${parts[0]}.${parts[1]}.${parts[2]}.255"))
                                if (ip.startsWith("172.20.10.")) {
                                    // iPhone Personal Hotspot uses 172.20.10.0/28 (broadcast 172.20.10.15, host 172.20.10.1)
                                    targets.add(InetAddress.getByName("172.20.10.15"))
                                }
                                val gw = "${parts[0]}.${parts[1]}.${parts[2]}.1"
                                if (gw != ip) targets.add(InetAddress.getByName(gw))
                            } catch (_: Throwable) {}
                        }
                    }
                }
            }
        } catch (_: Throwable) {}
        return targets.toList()
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        val sockToClose = socket
        val target = peerAddress
        val targetPort = peerPort
        socket = null
        synchronized(voiceTxLock) { recentVoiceFrames.clear() }
        synchronized(musicTxLock) {
            pendingCoalescedMusic = null
            recentMusicFrames.clear()
        }
        sessionFilter.reset()
        synchronized(keepAliveMonitor) { keepAliveMonitor.notifyAll() }
        keepAliveThread?.interrupt()

        val closeJob = Thread({
            if (sockToClose != null && target != null) {
                try {
                    val bye = RideComPacket(
                        type = PacketType.BYE,
                        senderId = senderId,
                        timestampMs = SystemClock.elapsedRealtime()
                    ).encode()
                    sockToClose.send(DatagramPacket(bye, bye.size, target, targetPort))
                } catch (_: Throwable) {}
            }
            try { sockToClose?.close() } catch (_: Throwable) {}
        }, "RideCom-UdpClose").apply { start() }

        closeJob.join(150)
        rxThread?.join(200)
        keepAliveThread?.join(150)
        rxThread = null
        keepAliveThread = null
    }
}
