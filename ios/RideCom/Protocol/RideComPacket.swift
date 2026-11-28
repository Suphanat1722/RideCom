import Foundation

enum RideComProtocol {
    static let magic0: UInt8 = 0x52 // 'R'
    static let magic1: UInt8 = 0x43 // 'C'
    static let version: UInt8 = 1
    static let headerSize: Int = 12
    static let defaultPort: UInt16 = 50000
    static let serviceType: String = "_ridecom._udp"

    static let sampleRate: Double = 16000
    static let channels: UInt32 = 1
    static let frameMs: Int = 20
    static let frameSamples: Int = 320 // 16000 * 20 / 1000

    static let flagVoiceActive: UInt8 = 1 << 0
    static let flagPttActive: UInt8 = 1 << 1
    static let flagFecPresent: UInt8 = 1 << 2
    static let flagTalkspurtEnd: UInt8 = 1 << 3
    static let flagMultiFrame: UInt8 = 1 << 4

    static func packDualFrame(current: Data, previous: Data?) -> (Data, Bool) {
        guard let prev = previous, !prev.isEmpty, current.count + prev.count + 2 <= 1200 else {
            return (current, false)
        }
        var out = Data(capacity: 2 + current.count + prev.count)
        let len = UInt16(current.count & 0xFFFF)
        out.append(UInt8((len >> 8) & 0xFF))
        out.append(UInt8(len & 0xFF))
        out.append(current)
        out.append(prev)
        return (out, true)
    }

    static func unpackDualFrame(payload: Data, flags: UInt8) -> (Data, Data?) {
        if (flags & flagFecPresent) != 0, payload.count >= 4 {
            let s = payload.startIndex
            let currLen = (Int(payload[s]) << 8) | Int(payload[s + 1])
            if currLen >= 1 && currLen <= payload.count - 2 {
                let curr = payload.subdata(in: (s + 2)..<(s + 2 + currLen))
                let prev: Data? = (2 + currLen < payload.count)
                    ? payload.subdata(in: (s + 2 + currLen)..<(s + payload.count))
                    : nil
                return (curr, prev)
            }
        }
        return (payload, nil)
    }

    static func packMultiFrame(_ framesNewestFirst: [Data]) -> (Data, Bool) {
        var valid: [Data] = []
        valid.reserveCapacity(4)
        var totalPayload = 1
        for frame in framesNewestFirst {
            if frame.isEmpty { continue }
            if valid.count >= 4 { break }
            let added = 2 + frame.count
            if totalPayload + added > 1200 { break }
            valid.append(frame)
            totalPayload += added
        }
        guard let first = valid.first else { return (Data(), false) }
        guard valid.count >= 2 else { return (first, false) }

        var out = Data(capacity: totalPayload)
        out.append(UInt8(valid.count & 0xFF))
        for frame in valid {
            let len = UInt16(frame.count & 0xFFFF)
            out.append(UInt8((len >> 8) & 0xFF))
            out.append(UInt8(len & 0xFF))
            out.append(frame)
        }
        return (out, true)
    }

    static func unpackFrames(payload: Data, flags: UInt8) -> [Data] {
        if (flags & flagMultiFrame) != 0, payload.count >= 4 {
            let s = payload.startIndex
            let end = s + payload.count
            let count = Int(payload[s])
            if count >= 1 && count <= 8 {
                var out: [Data] = []
                out.reserveCapacity(count)
                var offset = s + 1
                var ok = true
                for _ in 0..<count {
                    if offset + 2 > end {
                        ok = false
                        break
                    }
                    let len = (Int(payload[offset]) << 8) | Int(payload[offset + 1])
                    offset += 2
                    if len < 1 || offset + len > end {
                        ok = false
                        break
                    }
                    out.append(payload.subdata(in: offset..<(offset + len)))
                    offset += len
                }
                if ok && !out.isEmpty {
                    return out
                }
            }
        }
        if (flags & flagFecPresent) != 0 {
            let (curr, prev) = unpackDualFrame(payload: payload, flags: flags)
            if let p = prev, !p.isEmpty {
                return [curr, p]
            }
            return curr.isEmpty ? [] : [curr]
        }
        return payload.isEmpty ? [] : [payload]
    }
}

enum PacketType: UInt8 {
    case audio = 0x1
    case hello = 0x2
    case helloAck = 0x3
    case ping = 0x4
    case pong = 0x5
    case bye = 0x6
    case music = 0x7
}

struct RideComPacket {
    let type: PacketType
    let flags: UInt8
    let sequence: UInt16
    let senderId: UInt16
    let timestampMs: UInt32
    let payload: Data

    init(
        type: PacketType,
        flags: UInt8 = 0,
        sequence: UInt16 = 0,
        senderId: UInt16 = 0,
        timestampMs: UInt32 = 0,
        payload: Data = Data()
    ) {
        self.type = type
        self.flags = flags
        self.sequence = sequence
        self.senderId = senderId
        self.timestampMs = timestampMs
        self.payload = payload
    }

    func encode() -> Data {
        var data = Data(capacity: RideComProtocol.headerSize + payload.count)
        data.append(RideComProtocol.magic0)
        data.append(RideComProtocol.magic1)
        let verType = ((RideComProtocol.version & 0x0F) << 4) | (type.rawValue & 0x0F)
        data.append(verType)
        data.append(flags)

        var seqBE = sequence.bigEndian
        var senderBE = senderId.bigEndian
        var tsBE = timestampMs.bigEndian
        withUnsafeBytes(of: &seqBE) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: &senderBE) { data.append(contentsOf: $0) }
        withUnsafeBytes(of: &tsBE) { data.append(contentsOf: $0) }

        if !payload.isEmpty {
            data.append(payload)
        }
        return data
    }

    static func decode(_ data: Data) -> RideComPacket? {
        guard data.count >= RideComProtocol.headerSize else { return nil }
        return data.withUnsafeBytes { raw -> RideComPacket? in
            let bytes = raw.bindMemory(to: UInt8.self)
            guard bytes[0] == RideComProtocol.magic0,
                  bytes[1] == RideComProtocol.magic1 else { return nil }

            let verType = bytes[2]
            let version = (verType >> 4) & 0x0F
            guard version == RideComProtocol.version else { return nil }
            guard let type = PacketType(rawValue: verType & 0x0F) else { return nil }

            let flags = bytes[3]
            let seq = (UInt16(bytes[4]) << 8) | UInt16(bytes[5])
            let sender = (UInt16(bytes[6]) << 8) | UInt16(bytes[7])
            let ts = (UInt32(bytes[8]) << 24)
                | (UInt32(bytes[9]) << 16)
                | (UInt32(bytes[10]) << 8)
                | UInt32(bytes[11])

            let payload = data.count > RideComProtocol.headerSize
                ? data.subdata(in: RideComProtocol.headerSize..<data.count)
                : Data()

            return RideComPacket(
                type: type,
                flags: flags,
                sequence: seq,
                senderId: sender,
                timestampMs: ts,
                payload: payload
            )
        }
    }
}
