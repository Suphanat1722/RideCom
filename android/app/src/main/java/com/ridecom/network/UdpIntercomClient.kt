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

class UdpIntercomClient(
    private val localName: String,
    private val bindPort: Int = RideComProtocol.DEFAULT_PORT
) {
    private val senderId: Int = Random.nextInt(1, 65535)
    private val txVoiceSeq = AtomicInteger(0)
    private val txMusicSeq = AtomicInteger(0)
    private val running = AtomicBoolean(false)

    private var socket: DatagramSocket? = null
    private var rxThread: Thread? = null
    private var keepAliveThread: Thread? = null

    @Volatile
    private var prevVoiceOpus: ByteArray? = null

    @Volatile
    private var prevMusicOpus: ByteArray? = null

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

    fun start(
        targetHost: String?,
        targetPort: Int = bindPort,
        onAudioPacket: (RideComPacket) -> Unit,
        onMusicPacket: (RideComPacket) -> Unit = {},
        onPeerUpdate: (connected: Boolean, name: String, ip: String, rttMs: Int) -> Unit
    ) {
        if (!running.compareAndSet(false, true)) return

        val sock = DatagramSocket(null)
        sock.reuseAddress = true
        sock.broadcast = true
        sock.soTimeout = 500
        sock.sendBufferSize = 131072
        sock.receiveBufferSize = 131072
        sock.trafficClass = 0xB8 // DSCP EF (Expedited Forwarding for VoIP)
        sock.bind(InetSocketAddress(this.bindPort))
        socket = sock
        peerPort = targetPort
        prevVoiceOpus = null
        prevMusicOpus = null

        rxThread = Thread({
            val buf = ByteArray(1500)
            val dgram = DatagramPacket(buf, buf.size)
            while (running.get()) {
                try {
                    sock.receive(dgram)
                    val packet = RideComPacket.decode(dgram.data, dgram.length) ?: continue
                    if (packet.senderId == senderId) continue

                    val srcAddr = dgram.address
                    val srcPort = dgram.port
                    val now = SystemClock.elapsedRealtime()
                    val wasAlive = lastPeerRxMs > 0L && (now - lastPeerRxMs) < 3500L
                    lastPeerRxMs = now

                    if (peerAddress == null || peerAddress != srcAddr || peerPort != srcPort) {
                        peerAddress = srcAddr
                        peerPort = srcPort
                    }

                    when (packet.type) {
                        PacketType.AUDIO -> {
                            onAudioPacket(packet)
                            if (!wasAlive) {
                                val resolved = peerName.ifBlank { srcAddr.hostAddress ?: "Peer" }
                                onPeerUpdate(true, resolved, srcAddr.hostAddress ?: "", rttMs)
                            }
                        }
                        PacketType.MUSIC -> {
                            onMusicPacket(packet)
                            if (!wasAlive) {
                                val resolved = peerName.ifBlank { srcAddr.hostAddress ?: "Peer" }
                                onPeerUpdate(true, resolved, srcAddr.hostAddress ?: "", rttMs)
                            }
                        }
                        PacketType.HELLO -> {
                            peerName = packet.payload.toString(Charsets.UTF_8).ifBlank { srcAddr.hostAddress ?: "Peer" }
                            sendControlTo(PacketType.HELLO_ACK, localName.toByteArray(Charsets.UTF_8), srcAddr, srcPort)
                            onPeerUpdate(true, peerName, srcAddr.hostAddress ?: "", rttMs)
                        }
                        PacketType.HELLO_ACK -> {
                            peerName = packet.payload.toString(Charsets.UTF_8).ifBlank { srcAddr.hostAddress ?: "Peer" }
                            onPeerUpdate(true, peerName, srcAddr.hostAddress ?: "", rttMs)
                        }
                        PacketType.PING -> {
                            sendControl(PacketType.PONG, packet.payload)
                        }
                        PacketType.PONG -> {
                            if (packet.payload.size >= 8) {
                                val sent = ByteBuffer.wrap(packet.payload).order(ByteOrder.BIG_ENDIAN).long
                                rttMs = (now - sent).coerceIn(0L, 9999L).toInt()
                                onPeerUpdate(true, peerName.ifBlank { srcAddr.hostAddress ?: "Peer" }, srcAddr.hostAddress ?: "", rttMs)
                            }
                        }
                        PacketType.BYE -> {
                            lastPeerRxMs = 0L
                            rttMs = 0
                            onPeerUpdate(false, peerName, srcAddr.hostAddress ?: "", 0)
                        }
                    }
                } catch (_: java.net.SocketTimeoutException) {
                    val alive = lastPeerRxMs > 0L && (SystemClock.elapsedRealtime() - lastPeerRxMs) < 3500L
                    onPeerUpdate(alive, peerName, peerAddress?.hostAddress ?: "", if (alive) rttMs else 0)
                } catch (_: Throwable) {
                    if (!running.get()) break
                }
            }
        }, "RideCom-UdpRx").apply { start() }

        keepAliveThread = Thread({
            if (!targetHost.isNullOrBlank()) {
                try {
                    peerAddress = InetAddress.getByName(targetHost.trim())
                } catch (_: Throwable) {}
            }
            val helloBytes = localName.toByteArray(Charsets.UTF_8)
            while (running.get()) {
                val alive = lastPeerRxMs > 0L && (SystemClock.elapsedRealtime() - lastPeerRxMs) < 3500L
                val target = peerAddress
                if (!alive) {
                    if (target != null) {
                        sendControlTo(PacketType.HELLO, helloBytes, target, peerPort)
                    }
                    // Zero-Touch Auto-Connect: broadcast HELLO across active Wi-Fi/Hotspot subnet & gateway
                    for (bcastAddr in discoverBroadcastTargets()) {
                        sendControlTo(PacketType.HELLO, helloBytes, bcastAddr, bindPort)
                    }
                } else if (target != null) {
                    val pingPayload = ByteBuffer.allocate(8)
                        .order(ByteOrder.BIG_ENDIAN)
                        .putLong(SystemClock.elapsedRealtime())
                        .array()
                    sendControl(PacketType.PING, pingPayload)
                }
                try { Thread.sleep(1000L) } catch (_: InterruptedException) { break }
            }
        }, "RideCom-KeepAlive").apply { start() }
    }

    fun sendAudio(opusPayload: ByteArray, flags: Int) {
        val target = peerAddress ?: return
        val sock = socket ?: return
        val seq = txVoiceSeq.getAndIncrement() and 0xFFFF
        val isEnd = (flags and RideComProtocol.FLAG_TALKSPURT_END) != 0

        val (wirePayload, hasRedundant) = RideComProtocol.packDualFrame(opusPayload, prevVoiceOpus)
        prevVoiceOpus = if (isEnd) null else opusPayload
        val finalFlags = if (hasRedundant) (flags or RideComProtocol.FLAG_FEC_PRESENT) else flags

        val packet = RideComPacket(
            type = PacketType.AUDIO,
            flags = finalFlags,
            sequence = seq,
            senderId = senderId,
            timestampMs = SystemClock.elapsedRealtime(),
            payload = wirePayload
        ).encode()
        try {
            sock.send(DatagramPacket(packet, packet.size, target, peerPort))
        } catch (_: Throwable) {}
    }

    fun sendMusic(opusPayload: ByteArray, flags: Int) {
        val target = peerAddress ?: return
        val sock = socket ?: return
        val seq = txMusicSeq.getAndIncrement() and 0xFFFF
        val isEnd = (flags and RideComProtocol.FLAG_TALKSPURT_END) != 0

        val (wirePayload, hasRedundant) = RideComProtocol.packDualFrame(opusPayload, prevMusicOpus)
        prevMusicOpus = if (isEnd) null else opusPayload
        val finalFlags = if (hasRedundant) (flags or RideComProtocol.FLAG_FEC_PRESENT) else flags

        val packet = RideComPacket(
            type = PacketType.MUSIC,
            flags = finalFlags,
            sequence = seq,
            senderId = senderId,
            timestampMs = SystemClock.elapsedRealtime(),
            payload = wirePayload
        ).encode()
        try {
            sock.send(DatagramPacket(packet, packet.size, target, peerPort))
        } catch (_: Throwable) {}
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
        } catch (_: Throwable) {}
    }

    private fun discoverBroadcastTargets(): List<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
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
        prevVoiceOpus = null
        prevMusicOpus = null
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
