import XCTest
@testable import NepaliKeyboardTLM

final class DictationAudioLevelGateTests: XCTestCase {
    func testThrottles47HzSpeechStreamByRoughly75PercentAndSkipsComputeDuringWindow() {
        var gate = DictationAudioLevelGate(minIntervalSeconds: 0.08, minDelta: 0.02)
        let bufferPeriod: TimeInterval = 1024.0 / 48_000.0 // ~21.33 ms (~46.875 Hz)

        var emittedLevels: [Float] = []
        var computeCalls = 0

        for i in 0..<47 {
            let timestamp = Double(i) * bufferPeriod
            // Varying speech level whose 4-buffer delta (~0.07) exceeds minDelta (0.02).
            let simulatedLevel = Float(0.15 + 0.80 * Double(i) / 46.0)
            if let emitted = gate.evaluateIfDue(at: timestamp, computeLevel: {
                computeCalls += 1
                return simulatedLevel
            }) {
                emittedLevels.append(emitted)
            }
        }

        // At 46.875 Hz with an 80 ms throttle window, every 4th buffer emits -> 12 emissions (~74.5% fewer).
        XCTAssertEqual(emittedLevels.count, 12)
        XCTAssertEqual(computeCalls, 12, "computeLevel should only run when the throttle window is open")
        XCTAssertLessThanOrEqual(emittedLevels.count, 13)
        XCTAssertGreaterThanOrEqual(emittedLevels.count, 10)
    }

    func testSilenceDeduplicationAndSingleReturnToZero() {
        var gate = DictationAudioLevelGate(minIntervalSeconds: 0.08, minDelta: 0.02)

        // Initial silence should not emit.
        XCTAssertNil(gate.nextLevel(for: 0.0, at: 0.00))
        XCTAssertNil(gate.nextLevel(for: 0.0, at: 0.10))
        XCTAssertNil(gate.nextLevel(for: 0.01, at: 0.20))

        // Speech starts -> emits immediately because no prior emission occurred.
        XCTAssertEqual(gate.nextLevel(for: 0.50, at: 0.22), 0.50)

        // Silence within throttle window is suppressed.
        XCTAssertNil(gate.nextLevel(for: 0.0, at: 0.26))

        // Silence after throttle window emits 0 once so the pulsing ring contracts.
        XCTAssertEqual(gate.nextLevel(for: 0.0, at: 0.30), 0.0)

        // Subsequent silence ticks are deduplicated.
        XCTAssertNil(gate.nextLevel(for: 0.0, at: 0.40))
        XCTAssertNil(gate.nextLevel(for: 0.0, at: 0.50))

        // Return to 0 still emits even when last emitted level was smaller than minDelta.
        XCTAssertEqual(gate.nextLevel(for: 0.40, at: 0.60), 0.40)
        XCTAssertEqual(gate.nextLevel(for: 0.015, at: 0.68), 0.015)
        XCTAssertEqual(gate.nextLevel(for: 0.0, at: 0.76), 0.0)
        XCTAssertNil(gate.nextLevel(for: 0.0, at: 0.84))
    }

    func testSuppressesSubThresholdJitterAndEmitsRapidSpikesAfterWindow() {
        var gate = DictationAudioLevelGate(minIntervalSeconds: 0.08, minDelta: 0.02)

        XCTAssertEqual(gate.nextLevel(for: 0.30, at: 1.00), 0.30)

        // Rapid spikes inside 80 ms window are throttled.
        XCTAssertNil(gate.nextLevel(for: 0.95, at: 1.02))
        XCTAssertNil(gate.nextLevel(for: 0.10, at: 1.06))

        // After 80 ms, sub-threshold jitter (< 0.02) is suppressed without locking the window.
        XCTAssertNil(gate.nextLevel(for: 0.315, at: 1.08))
        XCTAssertNil(gate.nextLevel(for: 0.285, at: 1.10))

        // Immediately on the next buffer with a real spike (>= 0.02), it emits without waiting another 80 ms.
        XCTAssertEqual(gate.nextLevel(for: 0.90, at: 1.12), 0.90)

        // Exact minDelta (0.02) after 80 ms emits cleanly despite Float precision.
        XCTAssertEqual(gate.nextLevel(for: 0.92, at: 1.20), 0.92)
    }

    func testResetClearsWindowAndLevelState() {
        var gate = DictationAudioLevelGate(minIntervalSeconds: 0.08, minDelta: 0.02)

        XCTAssertEqual(gate.nextLevel(for: 0.65, at: 10.00), 0.65)
        XCTAssertNil(gate.nextLevel(for: 0.20, at: 10.02))

        gate.reset()
        XCTAssertNil(gate.lastEmittedTimestamp)
        XCTAssertEqual(gate.lastEmittedLevel, 0)

        // After reset, silence is deduplicated and non-silent speech emits immediately even at a nearby timestamp.
        XCTAssertNil(gate.nextLevel(for: 0.0, at: 10.03))
        XCTAssertEqual(gate.nextLevel(for: 0.25, at: 10.04), 0.25)
    }

    func testClampsOutOfRangeAndNonFiniteLevels() {
        var gate = DictationAudioLevelGate(minIntervalSeconds: 0.08, minDelta: 0.02)

        XCTAssertEqual(gate.nextLevel(for: 1.5, at: 0.00), 1.0)
        XCTAssertEqual(gate.nextLevel(for: -0.4, at: 0.08), 0.0)
        XCTAssertEqual(gate.nextLevel(for: 0.5, at: 0.16), 0.5)
        XCTAssertEqual(gate.nextLevel(for: .nan, at: 0.24), 0.0)
        XCTAssertNil(gate.nextLevel(for: 0.8, at: .nan))
    }
}
