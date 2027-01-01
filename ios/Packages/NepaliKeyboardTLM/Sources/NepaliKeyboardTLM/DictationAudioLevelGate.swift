import Foundation

/// Pure-Swift throttle and change-threshold gate for voice dictation audio meter updates.
///
/// Limits high-frequency `AVAudioEngine` tap callbacks (~47 Hz at 48 kHz / 1024 frames) to
/// roughly 10-12 Hz while deduplicating silence and sub-threshold jitter. Returning from speech
/// to silence (`0`) is always emitted once after the throttle window so the UI meter resets
/// cleanly even if the previous level was smaller than `minDelta`.
public struct DictationAudioLevelGate: Equatable, Sendable {
    public let minIntervalSeconds: TimeInterval
    public let minDelta: Float

    public private(set) var lastEmittedTimestamp: TimeInterval?
    public private(set) var lastEmittedLevel: Float

    private static let intervalEpsilon: TimeInterval = 1e-9
    private static let deltaEpsilon: Float = 1e-6

    public init(
        minIntervalSeconds: TimeInterval = 0.08,
        minDelta: Float = 0.02
    ) {
        self.minIntervalSeconds = max(0, minIntervalSeconds)
        self.minDelta = max(0, minDelta)
        self.lastEmittedTimestamp = nil
        self.lastEmittedLevel = 0
    }

    /// Returns `true` when the throttle window has elapsed (or no value has been emitted yet),
    /// allowing callers to skip expensive RMS computation on throttled audio buffers.
    public func canEvaluate(at timestamp: TimeInterval) -> Bool {
        guard timestamp.isFinite else { return false }
        guard let lastTimestamp = lastEmittedTimestamp else { return true }
        return (timestamp - lastTimestamp) + Self.intervalEpsilon >= minIntervalSeconds
    }

    /// Evaluates `rawLevel` against the throttle window and change threshold.
    /// Returns the clamped `0...1` level to dispatch if it should be emitted, or `nil` otherwise.
    public mutating func nextLevel(for rawLevel: Float, at timestamp: TimeInterval) -> Float? {
        guard canEvaluate(at: timestamp) else { return nil }

        let clamped: Float
        if rawLevel.isFinite {
            clamped = min(max(rawLevel, 0), 1)
        } else {
            clamped = 0
        }

        let isResetToZero = clamped == 0 && lastEmittedLevel > 0
        let hasSignificantDelta = abs(clamped - lastEmittedLevel) + Self.deltaEpsilon >= minDelta
        guard isResetToZero || hasSignificantDelta else { return nil }

        lastEmittedTimestamp = timestamp
        lastEmittedLevel = clamped
        return clamped
    }

    /// Checks the throttle window before invoking `computeLevel`, avoiding RMS work on skipped buffers.
    public mutating func evaluateIfDue(
        at timestamp: TimeInterval,
        computeLevel: () -> Float
    ) -> Float? {
        guard canEvaluate(at: timestamp) else { return nil }
        return nextLevel(for: computeLevel(), at: timestamp)
    }

    /// Resets gate state to silence with no prior emission timestamp.
    public mutating func reset() {
        lastEmittedTimestamp = nil
        lastEmittedLevel = 0
    }
}
