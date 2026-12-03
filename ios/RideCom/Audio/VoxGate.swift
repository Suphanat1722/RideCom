import Foundation

/// Dual-mode Harmonic-Aware VOX Gate matching Android:
///  - Slider at <= -68 dB: Always-Open Mic mode.
///  - WindMode.off: manual thresholdDb with 2-frame (40ms) transient click rejection.
///  - WindMode.cruise / .highway: full-range Adaptive SNR VOX (-62..-12 dBFS) requiring vocal harmonic
///    confidence over 3 consecutive frames (paired with 60ms Pre-Roll buffer in IntercomController).
final class VoxGate {
    var thresholdDb: Float = -46.0
    var hangoverMs: Double = 340.0
    private(set) var lastLevelDb: Float = -90.0
    private(set) var lastNoiseFloorDb: Float = -50.0
    private var lastOpenTimeMs: Double = 0.0
    private var consecutiveOnsetFrames: Int = 0
    private var currentlyOpen: Bool = false

    func isAlwaysOpen() -> Bool {
        thresholdDb <= -68.0
    }

    func effectiveThresholdDb(
        windMode: WindMode,
        noiseFloorDb: Float,
        remoteSpeaking: Bool = false
    ) -> Float {
        if thresholdDb <= -68.0 { return -90.0 }
        let echoGuardDb: Float = (remoteSpeaking && !currentlyOpen) ? 5.5 : 0.0
        switch windMode {
        case .off:
            return min(max(thresholdDb + echoGuardDb, -67.0), -10.0)
        case .cruise, .highway:
            let normalized = min(max((thresholdDb + 68.0) / 58.0, 0.0), 1.0)
            let baseSnrDb: Float = (windMode == .highway) ? 6.5 : 6.0
            let requiredSnrDb: Float = baseSnrDb + normalized * 8.5
            let clampedFloor = min(max(noiseFloorDb, -68.0), -14.0)
            let adaptiveGate = clampedFloor + requiredSnrDb
            return min(max(max(thresholdDb, adaptiveGate) + echoGuardDb, -62.0), -12.0)
        }
    }

    func processWithDsp(
        filteredDb: Float,
        noiseFloorDb: Float,
        windMode: WindMode,
        speechConfidence: Float = 1.0,
        remoteSpeaking: Bool = false,
        nowMs: Double = ProcessInfo.processInfo.systemUptime * 1000.0
    ) -> Bool {
        lastLevelDb = filteredDb
        lastNoiseFloorDb = noiseFloorDb

        if thresholdDb <= -68.0 {
            lastOpenTimeMs = nowMs
            currentlyOpen = true
            consecutiveOnsetFrames = 2
            return true
        }

        if filteredDb <= -80.0 {
            if currentlyOpen && lastOpenTimeMs > 0.0 && (nowMs - lastOpenTimeMs) <= hangoverMs {
                return true
            }
            currentlyOpen = false
            consecutiveOnsetFrames = 0
            return false
        }

        let activeThreshold = effectiveThresholdDb(
            windMode: windMode,
            noiseFloorDb: noiseFloorDb,
            remoteSpeaking: remoteSpeaking
        )
        let quietAmbient = noiseFloorDb <= -45.0
        let hasVoiceStructure: Bool
        switch windMode {
        case .off:
            hasVoiceStructure = true
        case .cruise, .highway:
            hasVoiceStructure = speechConfidence >= (quietAmbient ? 0.22 : 0.38)
        }
        let requiredOnsetFrames = (windMode == .off || quietAmbient) ? 2 : 3

        if currentlyOpen {
            let sustainMargin: Float = quietAmbient ? 3.0 : 2.5
            let minSustainConf: Float = quietAmbient ? 0.14 : 0.22
            let sustain = filteredDb >= (activeThreshold - sustainMargin) &&
                (windMode == .off || speechConfidence >= minSustainConf)
            if sustain {
                lastOpenTimeMs = nowMs
                return true
            }
            if lastOpenTimeMs > 0.0 && (nowMs - lastOpenTimeMs) <= hangoverMs {
                return true
            }
            currentlyOpen = false
            consecutiveOnsetFrames = 0
            return false
        } else {
            if filteredDb >= activeThreshold && hasVoiceStructure {
                consecutiveOnsetFrames += 1
                if consecutiveOnsetFrames >= requiredOnsetFrames {
                    currentlyOpen = true
                    lastOpenTimeMs = nowMs
                    return true
                }
            } else {
                consecutiveOnsetFrames = 0
            }
            return false
        }
    }

    func reset() {
        lastOpenTimeMs = 0.0
        consecutiveOnsetFrames = 0
        currentlyOpen = false
    }
}
