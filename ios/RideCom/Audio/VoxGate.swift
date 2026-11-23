import Foundation

/// Dual-mode VOX gate matching Android:
///  - When WindMode is .off: uses manual thresholdDb directly.
///  - When WindMode is .cruise / .highway: uses Adaptive SNR VOX above the tracked wind noise floor.
final class VoxGate {
    var thresholdDb: Float = -54.0
    var hangoverMs: Double = 480.0
    private(set) var lastLevelDb: Float = -90.0
    private(set) var lastNoiseFloorDb: Float = -62.0
    private var lastOpenTimeMs: Double = 0.0

    func isAlwaysOpen() -> Bool {
        thresholdDb <= -68.0
    }

    func effectiveThresholdDb(windMode: WindMode, noiseFloorDb: Float) -> Float {
        if thresholdDb <= -68.0 { return -90.0 }
        switch windMode {
        case .off:
            return thresholdDb
        case .cruise, .highway:
            let normalized = min(max((thresholdDb + 70.0) / 60.0, 0.0), 1.0)
            let requiredSnrDb: Float = 1.0 + normalized * 5.0
            let ceilingDb: Float = -44.0 + normalized * 14.0
            let clampedFloor = min(max(noiseFloorDb, -72.0), -40.0)
            return min(max(clampedFloor + requiredSnrDb, -64.0), ceilingDb)
        }
    }

    func processWithDsp(
        filteredDb: Float,
        noiseFloorDb: Float,
        windMode: WindMode,
        nowMs: Double = ProcessInfo.processInfo.systemUptime * 1000.0
    ) -> Bool {
        lastLevelDb = filteredDb
        lastNoiseFloorDb = noiseFloorDb

        if thresholdDb <= -68.0 {
            lastOpenTimeMs = nowMs
            return true
        }

        let activeThreshold = effectiveThresholdDb(windMode: windMode, noiseFloorDb: noiseFloorDb)
        if filteredDb >= activeThreshold {
            lastOpenTimeMs = nowMs
            return true
        }
        return (nowMs - lastOpenTimeMs) <= hangoverMs
    }
}
