import Darwin
import Foundation

@_silgen_name("ridecom_configure_voice_socket_qos")
private func ridecom_configure_voice_socket_qos(_ fd: Int32)

final class UdpIntercomManager {
    private let localName: String
    private let port: UInt16
    private let senderId: UInt16 = UInt16.random(in: 1...65534)

    private var sockFd: Int32 = -1
    private var isRunning = false
    private var txVoiceSeq: UInt16 = 0
    private var txMusicSeq: UInt16 = 0
    private var recentVoiceFrames: [Data] = []
    private var recentMusicFrames: [Data] = []
    private var pendingCoalescedMusic: Data?
    private let lock = NSLock()

    private var pinnedPeerIp: String?
    private var expectedPeerName: String?
    private var learnedPeerName: String?
    private var lockedSenderId: UInt16?
    private var lastKnownSenderId: UInt16?
    private var lastKnownPeerIp: String?
    private var peerIp: String?
    private var peerPort: UInt16
    private var peerName: String = ""
    private var lastPeerRxMs: Double = 0
    private var rttMs: Int = 0
    private var lastObservedLocalIp: String?
    private var pendingSocketRebind = false
    private var roamedAtMs: Double = 0
    private var consecutiveSendErrors: Int = 0
    private var keepAliveScanTicks: Int = 0
    private var keepAliveOnlineTicks: Int = 0
    private var ipPollTicks: Int = 0
    private var lastMediaTxMs: Double = 0
    private var lastRxWakeTxMs: Double = 0

    private let rxQueue = DispatchQueue(label: "com.ridecom.udp.rx", qos: .userInteractive)
    private let keepAliveQueue = DispatchQueue(label: "com.ridecom.udp.keepalive", qos: .utility)
    private var keepAliveTimer: DispatchSourceTimer?

    init(localName: String, port: UInt16 = RideComProtocol.defaultPort) {
        self.localName = localName
        self.port = port
        self.peerPort = port
    }

    func start(
        targetHost: String?,
        targetPort: UInt16 = RideComProtocol.defaultPort,
        expectedPeerName: String? = nil,
        onAudioPacket: @escaping (RideComPacket) -> Void,
        onMusicPacket: @escaping (RideComPacket) -> Void = { _ in },
        onPeerUpdate: @escaping (_ connected: Bool, _ name: String, _ ip: String, _ rttMs: Int) -> Void
    ) throws {
        lock.lock()
        guard !isRunning else {
            lock.unlock()
            return
        }

        let fd = try createAndBindSocket()

        self.sockFd = fd
        self.isRunning = true
        self.recentVoiceFrames.removeAll(keepingCapacity: true)
        self.recentMusicFrames.removeAll(keepingCapacity: true)
        self.pendingCoalescedMusic = nil
        self.lockedSenderId = nil
        self.lastKnownSenderId = nil
        self.lastKnownPeerIp = nil
        self.pendingSocketRebind = false
        self.roamedAtMs = 0
        self.consecutiveSendErrors = 0
        self.keepAliveScanTicks = 0
        self.keepAliveOnlineTicks = 0
        self.ipPollTicks = 0
        self.lastMediaTxMs = 0
        self.lastRxWakeTxMs = 0
        self.lastObservedLocalIp = PeerDiscovery.getLocalWifiIp()
        let trimmedTarget = targetHost?.trimmingCharacters(in: .whitespacesAndNewlines)
        if let host = trimmedTarget, !host.isEmpty {
            self.pinnedPeerIp = host
            self.peerIp = host
            self.peerPort = targetPort
        } else {
            self.pinnedPeerIp = nil
            self.peerIp = nil
            self.peerPort = targetPort
        }
        let trimmedExpected = expectedPeerName?.trimmingCharacters(in: .whitespacesAndNewlines)
        let validExpected = (trimmedExpected?.isEmpty == false) ? trimmedExpected : nil
        self.expectedPeerName = validExpected
        self.learnedPeerName = validExpected
        lock.unlock()

        rxQueue.async { [weak self] in
            self?.receiveLoop(onAudioPacket: onAudioPacket, onMusicPacket: onMusicPacket, onPeerUpdate: onPeerUpdate)
        }

        let timer = DispatchSource.makeTimerSource(queue: keepAliveQueue)
        timer.schedule(deadline: .now() + .milliseconds(300), repeating: .milliseconds(1000))
        timer.setEventHandler { [weak self] in
            self?.sendKeepAliveTick()
        }
        keepAliveTimer = timer
        timer.resume()
    }

    private func createAndBindSocket() throws -> Int32 {
        let fd = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
        guard fd >= 0 else {
            throw NSError(domain: "RideCom.UDP", code: Int(errno), userInfo: [NSLocalizedDescriptionKey: "Failed to create UDP socket"])
        }

        var reuse: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &reuse, socklen_t(MemoryLayout<Int32>.size))
        setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, &reuse, socklen_t(MemoryLayout<Int32>.size))
        setsockopt(fd, SOL_SOCKET, SO_BROADCAST, &reuse, socklen_t(MemoryLayout<Int32>.size))

        ridecom_configure_voice_socket_qos(fd)

        var tv = timeval(tv_sec: 0, tv_usec: 500_000)
        setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = port.bigEndian
        addr.sin_addr = in_addr(s_addr: INADDR_ANY.bigEndian)

        let bindRes = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bindRes == 0 else {
            Darwin.close(fd)
            throw NSError(domain: "RideCom.UDP", code: Int(errno), userInfo: [NSLocalizedDescriptionKey: "Failed to bind UDP port \(port)"])
        }
        return fd
    }

    private func rebindSocketIfNeeded() {
        lock.lock()
        guard isRunning else {
            lock.unlock()
            return
        }
        let oldFd = sockFd
        if let newFd = try? createAndBindSocket() {
            sockFd = newFd
            consecutiveSendErrors = 0
            lock.unlock()
            if oldFd >= 0 {
                Darwin.close(oldFd)
            }
        } else {
            lock.unlock()
        }
    }

    func sendAudio(opusPayload: Data, flags: UInt8) {
        lock.lock()
        guard isRunning, sockFd >= 0, let ip = peerIp else {
            lock.unlock()
            return
        }
        let seq = txVoiceSeq
        txVoiceSeq = txVoiceSeq &+ 1
        let isEnd = (flags & RideComProtocol.flagTalkspurtEnd) != 0
        recentVoiceFrames.insert(opusPayload, at: 0)
        if recentVoiceFrames.count > 3 {
            recentVoiceFrames.removeLast()
        }
        let framesToPack = recentVoiceFrames
        if isEnd {
            recentVoiceFrames.removeAll(keepingCapacity: true)
        }
        let portToUse = peerPort
        let fd = sockFd
        lastMediaTxMs = ProcessInfo.processInfo.systemUptime * 1000.0
        lock.unlock()

        let (wirePayload, isMulti) = RideComProtocol.packMultiFrame(framesToPack)
        let finalFlags = isMulti ? (flags | RideComProtocol.flagMultiFrame) : flags

        let packet = RideComPacket(
            type: .audio,
            flags: finalFlags,
            sequence: seq,
            senderId: senderId,
            timestampMs: currentUptimeMs32(),
            payload: wirePayload
        ).encode()

        sendRaw(packet, toIp: ip, port: portToUse, fd: fd)
    }

    func sendMusic(opusPayload: Data, flags: UInt8, coalesce: Bool = true) {
        lock.lock()
        guard isRunning, sockFd >= 0, let ip = peerIp else {
            lock.unlock()
            return
        }
        let isEnd = (flags & RideComProtocol.flagTalkspurtEnd) != 0
        recentMusicFrames.insert(opusPayload, at: 0)
        if recentMusicFrames.count > 4 {
            recentMusicFrames.removeLast()
        }

        if coalesce && !isEnd && pendingCoalescedMusic == nil {
            // Hold odd frame for 20ms so two consecutive music frames + 2 history frames travel in 1 UDP packet (25 pps)
            txMusicSeq = txMusicSeq &+ 1
            pendingCoalescedMusic = opusPayload
            lock.unlock()
            return
        }

        let seq = txMusicSeq
        txMusicSeq = txMusicSeq &+ 1
        pendingCoalescedMusic = nil
        let framesToPack = recentMusicFrames
        if isEnd {
            recentMusicFrames.removeAll(keepingCapacity: true)
        }
        let portToUse = peerPort
        let fd = sockFd
        lastMediaTxMs = ProcessInfo.processInfo.systemUptime * 1000.0
        lock.unlock()

        let (wirePayload, isMulti) = RideComProtocol.packMultiFrame(framesToPack)
        let finalFlags = isMulti ? (flags | RideComProtocol.flagMultiFrame) : flags

        let packet = RideComPacket(
            type: .music,
            flags: finalFlags,
            sequence: seq,
            senderId: senderId,
            timestampMs: currentUptimeMs32(),
            payload: wirePayload
        ).encode()

        sendRaw(packet, toIp: ip, port: portToUse, fd: fd)
    }

    func stop() {
        lock.lock()
        guard isRunning else {
            lock.unlock()
            return
        }
        isRunning = false
        let fd = sockFd
        let ip = peerIp
        let portToUse = peerPort
        sockFd = -1
        recentVoiceFrames.removeAll(keepingCapacity: false)
        recentMusicFrames.removeAll(keepingCapacity: false)
        pendingCoalescedMusic = nil
        lockedSenderId = nil
        lastKnownSenderId = nil
        lastKnownPeerIp = nil
        learnedPeerName = nil
        pendingSocketRebind = false
        roamedAtMs = 0
        lock.unlock()

        keepAliveTimer?.cancel()
        keepAliveTimer = nil

        if fd >= 0 {
            if let ip = ip {
                let bye = RideComPacket(
                    type: .bye,
                    senderId: senderId,
                    timestampMs: currentUptimeMs32()
                ).encode()
                sendRaw(bye, toIp: ip, port: portToUse, fd: fd)
            }
            Darwin.close(fd)
        }
    }

    private func receiveLoop(
        onAudioPacket: @escaping (RideComPacket) -> Void,
        onMusicPacket: @escaping (RideComPacket) -> Void,
        onPeerUpdate: @escaping (_ connected: Bool, _ name: String, _ ip: String, _ rttMs: Int) -> Void
    ) {
        var buffer = [UInt8](repeating: 0, count: 1500)
        while true {
            lock.lock()
            let running = isRunning
            let fd = sockFd
            lock.unlock()
            guard running, fd >= 0 else { break }

            var srcAddr = sockaddr_in()
            var addrLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let received = withUnsafeMutablePointer(to: &srcAddr) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    recvfrom(fd, &buffer, buffer.count, 0, $0, &addrLen)
                }
            }

            let nowMs = ProcessInfo.processInfo.systemUptime * 1000.0
            if received <= 0 {
                lock.lock()
                let alive = lockedSenderId != nil && lastPeerRxMs > 0 && (nowMs - lastPeerRxMs) < 8000.0
                let name = peerName
                let ip = peerIp ?? ""
                let rtt = alive ? rttMs : 0
                lock.unlock()
                onPeerUpdate(alive, name, ip, rtt)
                continue
            }

            let data = Data(bytes: buffer, count: received)
            guard let packet = RideComPacket.decode(data), packet.senderId != senderId else { continue }

            var ipBuf = [CChar](repeating: 0, count: Int(INET_ADDRSTRLEN))
            var sinAddr = srcAddr.sin_addr
            inet_ntop(AF_INET, &sinAddr, &ipBuf, socklen_t(INET_ADDRSTRLEN))
            let srcIp = String(cString: ipBuf)
            let srcPort = UInt16(bigEndian: srcAddr.sin_port)

            let pktPeerName: String? = (packet.type == .hello || packet.type == .helloAck)
                ? String(data: packet.payload, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines)
                : nil

            let cleanPeerName = pktPeerName?.isEmpty == false ? pktPeerName : nil

            lock.lock()
            let targetExpectedName = learnedPeerName ?? expectedPeerName
            let wasAlive = lockedSenderId != nil && lastPeerRxMs > 0 && (nowMs - lastPeerRxMs) < 8000.0
            var accepted = false
            if wasAlive {
                if packet.senderId == lockedSenderId {
                    accepted = true
                } else if packet.type == .hello,
                          let knownIp = lastKnownPeerIp,
                          srcIp == knownIp,
                          (targetExpectedName == nil || (cleanPeerName != nil && cleanPeerName!.caseInsensitiveCompare(targetExpectedName!) == .orderedSame)) {
                    lockedSenderId = packet.senderId
                    lastKnownSenderId = packet.senderId
                    accepted = true
                }
                if accepted {
                    if packet.type == .bye {
                        lockedSenderId = nil
                        lastKnownSenderId = nil
                        lastKnownPeerIp = nil
                        lastPeerRxMs = 0
                    } else {
                        lastPeerRxMs = nowMs
                        if !srcIp.isEmpty { lastKnownPeerIp = srcIp }
                        if let cn = cleanPeerName { learnedPeerName = cn }
                        if peerIp == nil || peerIp != srcIp || peerPort != srcPort {
                            peerIp = srcIp
                            peerPort = srcPort
                        }
                    }
                }
            } else {
                let matchesPreviousSender = (lastKnownSenderId != nil && packet.senderId == lastKnownSenderId)
                var matchesPin = true
                if let pinned = pinnedPeerIp, !pinned.isEmpty, !matchesPreviousSender {
                    let sameIp = (srcIp == pinned) || (lastKnownPeerIp != nil && srcIp == lastKnownPeerIp)
                    let sameExpectedName: Bool
                    if let expected = targetExpectedName,
                       !expected.isEmpty,
                       let incomingName = cleanPeerName,
                       (packet.type == .hello || packet.type == .helloAck) {
                        sameExpectedName = incomingName.caseInsensitiveCompare(expected) == .orderedSame
                    } else {
                        sameExpectedName = false
                    }
                    matchesPin = sameIp || sameExpectedName
                }
                if matchesPin {
                    accepted = true
                    if packet.type == .bye {
                        lockedSenderId = nil
                        lastKnownSenderId = nil
                        lastKnownPeerIp = nil
                        lastPeerRxMs = 0
                    } else {
                        lockedSenderId = packet.senderId
                        lastKnownSenderId = packet.senderId
                        if !srcIp.isEmpty { lastKnownPeerIp = srcIp }
                        if let cn = cleanPeerName { learnedPeerName = cn }
                        lastPeerRxMs = nowMs
                        peerIp = srcIp
                        peerPort = srcPort
                    }
                }
            }
            let currentName = peerName.isEmpty ? srcIp : peerName
            let currentRtt = rttMs
            lock.unlock()

            guard accepted else { continue }

            switch packet.type {
            case .audio:
                lock.lock()
                let wakeAudio = (nowMs - lastMediaTxMs) >= 150.0 && (nowMs - lastRxWakeTxMs) >= 160.0
                if wakeAudio { lastRxWakeTxMs = nowMs }
                lock.unlock()
                if wakeAudio {
                    keepAliveQueue.async { [weak self] in
                        self?.sendControl(type: .pong, payload: Data())
                    }
                }
                onAudioPacket(packet)
                if !wasAlive {
                    onPeerUpdate(true, currentName, srcIp, currentRtt)
                }
            case .music:
                lock.lock()
                let wakeMusic = (nowMs - lastMediaTxMs) >= 150.0 && (nowMs - lastRxWakeTxMs) >= 160.0
                if wakeMusic { lastRxWakeTxMs = nowMs }
                lock.unlock()
                if wakeMusic {
                    keepAliveQueue.async { [weak self] in
                        self?.sendControl(type: .pong, payload: Data())
                    }
                }
                onMusicPacket(packet)
                if !wasAlive {
                    onPeerUpdate(true, currentName, srcIp, currentRtt)
                }
            case .hello:
                let name = String(data: packet.payload, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines)
                let resolvedName = (name?.isEmpty == false) ? name! : srcIp
                lock.lock()
                peerName = resolvedName
                let rtt = rttMs
                lock.unlock()
                sendControl(type: .helloAck, payload: Data(localName.utf8))
                onPeerUpdate(true, resolvedName, srcIp, rtt)
            case .helloAck:
                let name = String(data: packet.payload, encoding: .utf8)?.trimmingCharacters(in: .whitespacesAndNewlines)
                let resolvedName = (name?.isEmpty == false) ? name! : srcIp
                lock.lock()
                peerName = resolvedName
                let rtt = rttMs
                lock.unlock()
                onPeerUpdate(true, resolvedName, srcIp, rtt)
            case .ping:
                sendControl(type: .pong, payload: packet.payload)
            case .pong:
                if packet.payload.count >= 8 {
                    // Decode big-endian Int64 byte-by-byte to avoid ARM64 unaligned pointer traps
                    // (packet.payload is sliced from header offset 12, which is 4-byte aligned).
                    var rawU64: UInt64 = 0
                    let start = packet.payload.startIndex
                    for i in 0..<8 {
                        rawU64 = (rawU64 << 8) | UInt64(packet.payload[start + i])
                    }
                    let sentMs = Int64(bitPattern: rawU64)
                    let measured = max(0, min(9999, Int(Int64(nowMs) - sentMs)))
                    lock.lock()
                    rttMs = measured
                    let name = peerName.isEmpty ? srcIp : peerName
                    lock.unlock()
                    onPeerUpdate(true, name, srcIp, measured)
                }
            case .bye:
                lock.lock()
                lastPeerRxMs = 0
                rttMs = 0
                let name = peerName
                lock.unlock()
                onPeerUpdate(false, name, srcIp, 0)
            }
        }
    }

    private func sendKeepAliveTick() {
        lock.lock()
        guard isRunning, sockFd >= 0 else {
            lock.unlock()
            return
        }
        ipPollTicks += 1
        let nowCheck = ProcessInfo.processInfo.systemUptime * 1000.0
        let currentlyAlive = lockedSenderId != nil && lastPeerRxMs > 0 && (nowCheck - lastPeerRxMs) < 8000.0
        let rxSilenceMs = (lastPeerRxMs > 0) ? (nowCheck - lastPeerRxMs) : Double.greatestFiniteMagnitude
        let rxHealthy = currentlyAlive && rxSilenceMs < 2500.0 && consecutiveSendErrors < 2
        let shouldPollIp = pendingSocketRebind || !currentlyAlive || (ipPollTicks % 2 == 0)
        lock.unlock()

        var ipJustRoamed = false
        if shouldPollIp {
            let currentLocalIp = PeerDiscovery.getLocalWifiIp()
            lock.lock()
            if currentLocalIp != lastObservedLocalIp {
                let regainedOrRoamed = (currentLocalIp != nil && currentLocalIp != lastObservedLocalIp)
                lastObservedLocalIp = currentLocalIp
                if regainedOrRoamed {
                    pendingSocketRebind = true
                    roamedAtMs = nowCheck
                    ipJustRoamed = true
                }
            }
            lock.unlock()
        }

        lock.lock()
        var forceRebind = false
        if pendingSocketRebind {
            if !rxHealthy {
                pendingSocketRebind = false
                forceRebind = true
            } else if (nowCheck - roamedAtMs) >= 3000.0 {
                pendingSocketRebind = false
            }
        }
        let needsRebind = forceRebind || (!currentlyAlive && consecutiveSendErrors >= 3) || (consecutiveSendErrors >= 4)
        lock.unlock()

        if needsRebind {
            rebindSocketIfNeeded()
        }
        if needsRebind || ipJustRoamed {
            lock.lock()
            let helloIp = peerIp
            let helloFd = sockFd
            lock.unlock()
            let helloData = Data(localName.utf8)
            if helloIp != nil {
                sendControl(type: .hello, payload: helloData)
            }
            let helloTargets = PeerDiscovery.getBroadcastTargets()
            if helloFd >= 0 && !helloTargets.isEmpty {
                let pkt = RideComPacket(
                    type: .hello,
                    senderId: senderId,
                    timestampMs: currentUptimeMs32(),
                    payload: helloData
                ).encode()
                for targetIp in helloTargets where targetIp != helloIp {
                    sendRaw(pkt, toIp: targetIp, port: port, fd: helloFd)
                }
            }
        }

        lock.lock()
        guard isRunning, sockFd >= 0 else {
            lock.unlock()
            return
        }
        let nowMs = ProcessInfo.processInfo.systemUptime * 1000.0
        let alive = lockedSenderId != nil && lastPeerRxMs > 0 && (nowMs - lastPeerRxMs) < 8000.0
        let currentPeerIp = peerIp
        let hasPinnedIp = (pinnedPeerIp != nil && !(pinnedPeerIp?.isEmpty ?? true))
        let fd = sockFd
        let scanTicks = keepAliveScanTicks
        let onlineTicks = keepAliveOnlineTicks
        let isIdleSilence = (nowMs - lastMediaTxMs) >= 1800.0
        if !alive {
            keepAliveScanTicks += 1
            keepAliveOnlineTicks = 0
        } else {
            keepAliveScanTicks = 0
            keepAliveOnlineTicks += 1
        }
        lock.unlock()

        if !alive {
            let helloData = Data(localName.utf8)
            if let ip = currentPeerIp, !ip.isEmpty {
                sendControl(type: .hello, payload: helloData)
            }
            let allowBroadcast = !hasPinnedIp || scanTicks >= 2
            if allowBroadcast {
                let targets = PeerDiscovery.getBroadcastTargets()
                if !targets.isEmpty {
                    let pkt = RideComPacket(
                        type: .hello,
                        senderId: senderId,
                        timestampMs: currentUptimeMs32(),
                        payload: helloData
                    ).encode()
                    for targetIp in targets where targetIp != currentPeerIp {
                        sendRaw(pkt, toIp: targetIp, port: port, fd: fd)
                    }
                }
            }
        } else if currentPeerIp != nil && ((isIdleSilence && onlineTicks % 2 == 0) || onlineTicks % 6 == 0) {
            var nowBE = Int64(nowMs).bigEndian
            let payload = withUnsafeBytes(of: &nowBE) { Data($0) }
            sendControl(type: .ping, payload: payload)
        }
    }

    private func sendControl(type: PacketType, payload: Data) {
        lock.lock()
        guard isRunning, sockFd >= 0, let ip = peerIp else {
            lock.unlock()
            return
        }
        let portToUse = peerPort
        let fd = sockFd
        lock.unlock()

        let packet = RideComPacket(
            type: type,
            senderId: senderId,
            timestampMs: currentUptimeMs32(),
            payload: payload
        ).encode()

        sendRaw(packet, toIp: ip, port: portToUse, fd: fd)
    }

    private func sendRaw(_ data: Data, toIp: String, port: UInt16, fd: Int32) {
        var dest = sockaddr_in()
        dest.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        dest.sin_family = sa_family_t(AF_INET)
        dest.sin_port = port.bigEndian
        guard inet_pton(AF_INET, toIp, &dest.sin_addr) == 1 else { return }

        data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress else { return }
            let sent = withUnsafePointer(to: &dest) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    sendto(fd, base, data.count, 0, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
            if sent < 0 {
                let err = errno
                if err == ENETDOWN || err == ENETUNREACH || err == EHOSTUNREACH || err == EADDRNOTAVAIL || err == EBADF {
                    lock.lock()
                    consecutiveSendErrors += 1
                    lock.unlock()
                }
            } else {
                lock.lock()
                if consecutiveSendErrors > 0 { consecutiveSendErrors = 0 }
                lock.unlock()
            }
        }
    }

    private func currentUptimeMs32() -> UInt32 {
        UInt32(truncatingIfNeeded: UInt64(ProcessInfo.processInfo.systemUptime * 1000.0))
    }
}
