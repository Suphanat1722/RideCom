import AVFoundation
import Copus
import Foundation
import Opus

@_silgen_name("ridecom_opus_configure_encoder")
private func ridecom_opus_configure_encoder(_ enc: OpaquePointer, _ bitrateBps: Int32, _ musicMode: Int32)

final class OpusCodec {
    let format: AVAudioFormat
    private let encoder: OpaquePointer
    private let decoder: OpaquePointer
    private let encodeLock = NSLock()
    private let decodeLock = NSLock()

    private var encodeScratch = [UInt8](repeating: 0, count: 1276)
    private let silenceSamples = [Float](repeating: 0, count: RideComProtocol.frameSamples)
    private var baseBitrateBps: Int32
    private var isMusicMode: Bool = false

    init(bitrateBps: Int = 24000, isMusic: Bool = false) throws {
        guard let fmt = AVAudioFormat(
            standardFormatWithSampleRate: RideComProtocol.sampleRate,
            channels: RideComProtocol.channels
        ) else {
            throw NSError(domain: "RideCom.OpusCodec", code: -1, userInfo: [NSLocalizedDescriptionKey: "Invalid audio format"])
        }
        self.format = fmt
        self.baseBitrateBps = Int32(min(max(bitrateBps, 12000), 48000))
        self.isMusicMode = isMusic

        var encErr: Int32 = 0
        let appMode: Int32 = isMusic ? 2049 : 2048 // OPUS_APPLICATION_AUDIO (2049) vs OPUS_APPLICATION_VOIP (2048)
        guard let enc = opus_encoder_create(
            Int32(RideComProtocol.sampleRate),
            Int32(RideComProtocol.channels),
            appMode,
            &encErr
        ), encErr == 0 else {
            throw NSError(domain: "RideCom.OpusCodec", code: Int(encErr), userInfo: [NSLocalizedDescriptionKey: "Failed to create Opus encoder"])
        }
        self.encoder = enc
        ridecom_opus_configure_encoder(enc, self.baseBitrateBps, isMusic ? 1 : 0)

        var decErr: Int32 = 0
        guard let dec = opus_decoder_create(
            Int32(RideComProtocol.sampleRate),
            Int32(RideComProtocol.channels),
            &decErr
        ), decErr == 0 else {
            opus_encoder_destroy(enc)
            throw NSError(domain: "RideCom.OpusCodec", code: Int(decErr), userInfo: [NSLocalizedDescriptionKey: "Failed to create Opus decoder"])
        }
        self.decoder = dec
    }

    deinit {
        opus_encoder_destroy(encoder)
        opus_decoder_destroy(decoder)
    }

    func setBitrate(_ bitrateBps: Int) {
        encodeLock.lock()
        defer { encodeLock.unlock() }
        baseBitrateBps = Int32(min(max(bitrateBps, 12000), 48000))
        if !isMusicMode {
            ridecom_opus_configure_encoder(encoder, baseBitrateBps, 0)
        }
    }

    func setMusicMode(_ enabled: Bool) {
        encodeLock.lock()
        defer { encodeLock.unlock() }
        guard isMusicMode != enabled else { return }
        isMusicMode = enabled
        ridecom_opus_configure_encoder(encoder, baseBitrateBps, enabled ? 1 : 0)
    }

    func encode(_ buffer: AVAudioPCMBuffer) -> Data? {
        encodeLock.lock()
        defer { encodeLock.unlock() }
        guard let pcmPtr = buffer.floatChannelData?[0],
              Int(buffer.frameLength) >= RideComProtocol.frameSamples else {
            return nil
        }
        let encodedBytes = encodeScratch.withUnsafeMutableBufferPointer { outBuf -> Int32 in
            opus_encode_float(
                encoder,
                pcmPtr,
                Int32(RideComProtocol.frameSamples),
                outBuf.baseAddress!,
                Int32(outBuf.count)
            )
        }
        guard encodedBytes > 0 else { return nil }
        return Data(bytes: encodeScratch, count: Int(encodedBytes))
    }

    func encode(samples: [Float]) -> Data? {
        encodeLock.lock()
        defer { encodeLock.unlock() }
        guard samples.count >= RideComProtocol.frameSamples else { return nil }
        let encodedBytes = samples.withUnsafeBufferPointer { inBuf -> Int32 in
            encodeScratch.withUnsafeMutableBufferPointer { outBuf -> Int32 in
                opus_encode_float(
                    encoder,
                    inBuf.baseAddress!,
                    Int32(RideComProtocol.frameSamples),
                    outBuf.baseAddress!,
                    Int32(outBuf.count)
                )
            }
        }
        guard encodedBytes > 0 else { return nil }
        return Data(bytes: encodeScratch, count: Int(encodedBytes))
    }

    func encodeSilence() -> Data? {
        encode(samples: silenceSamples)
    }

    func decode(_ packet: Data, into outSamples: inout [Float]) -> Bool {
        decodeInternal(packet: packet, decodeFec: false, into: &outSamples)
    }

    func decodeFec(_ nextPacket: Data, into outSamples: inout [Float]) -> Bool {
        decodeInternal(packet: nextPacket, decodeFec: true, into: &outSamples)
    }

    func decodePlc(into outSamples: inout [Float]) -> Bool {
        decodeInternal(packet: nil, decodeFec: false, into: &outSamples)
    }

    private func decodeInternal(packet: Data?, decodeFec: Bool, into outSamples: inout [Float]) -> Bool {
        decodeLock.lock()
        defer { decodeLock.unlock() }
        if outSamples.count < RideComProtocol.frameSamples {
            outSamples = [Float](repeating: 0, count: RideComProtocol.frameSamples)
        }

        let decodedSamples: Int32 = outSamples.withUnsafeMutableBufferPointer { outBuf in
            guard let outPtr = outBuf.baseAddress else { return -1 }
            if let pkt = packet, !pkt.isEmpty {
                return pkt.withUnsafeBytes { raw -> Int32 in
                    let ptr = raw.bindMemory(to: UInt8.self).baseAddress
                    return opus_decode_float(
                        decoder,
                        ptr,
                        Int32(pkt.count),
                        outPtr,
                        Int32(RideComProtocol.frameSamples),
                        decodeFec ? 1 : 0
                    )
                }
            } else {
                return opus_decode_float(
                    decoder,
                    nil,
                    0,
                    outPtr,
                    Int32(RideComProtocol.frameSamples),
                    0
                )
            }
        }

        guard decodedSamples > 0 else { return false }
        let n = min(Int(decodedSamples), RideComProtocol.frameSamples)
        if n < outSamples.count {
            for i in n..<outSamples.count {
                outSamples[i] = 0
            }
        }
        return true
    }

    func makeSilenceBuffer() -> AVAudioPCMBuffer {
        let frameCap = AVAudioFrameCount(RideComProtocol.frameSamples)
        let buf = AVAudioPCMBuffer(pcmFormat: format, frameCapacity: frameCap)!
        buf.frameLength = frameCap
        if let ch = buf.floatChannelData?[0] {
            ch.initialize(repeating: 0, count: RideComProtocol.frameSamples)
        }
        return buf
    }
}
