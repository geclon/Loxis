import Foundation
import XCTest
@testable import WearProxy

final class EnergyScoreKernelTests: XCTestCase {
    func testDashboardTiersFollowRoundedDisplayedScore() {
        XCTAssertEqual(EnergyTier(score: 100), .excellent)
        XCTAssertEqual(EnergyTier(score: 84.5), .excellent)
        XCTAssertEqual(EnergyTier(score: 84), .good)
        XCTAssertEqual(EnergyTier(score: 75), .good)
        XCTAssertEqual(EnergyTier(score: 74), .fair)
        XCTAssertEqual(EnergyTier(score: 60), .fair)
        XCTAssertEqual(EnergyTier(score: 59), .needsAttention)
    }

    func testScaleAndInverseAtEveryKnot() throws {
        let raw = [1.0,70,80,90,100], shown = [1.0,60,75,85,100]
        for i in raw.indices {
            XCTAssertEqual(EnergyScoreScale.b(raw[i]), shown[i])
            XCTAssertEqual(EnergyScoreScale.d(shown[i]), raw[i])
        }
        XCTAssertEqual(EnergyScoreScale.b(0), 1)
        XCTAssertEqual(EnergyScoreScale.b(-2), 1)
        for unavailable in [-1.0,101,.nan,.infinity,-.infinity] {
            XCTAssertNil(EnergyScoreScale.b(unavailable))
            XCTAssertNil(EnergyScoreScale.d(unavailable))
        }
        XCTAssertEqual(try XCTUnwrap(EnergyScoreScale.b(75)), 67.5, accuracy: 1e-9)
        XCTAssertEqual(try XCTUnwrap(EnergyScoreScale.d(67.5)), 75, accuracy: 1e-9)
        for value in stride(from: 1.0, through: 100, by: 0.25) {
            let mapped = try XCTUnwrap(EnergyScoreScale.b(value))
            XCTAssertEqual(try XCTUnwrap(EnergyScoreScale.d(mapped)), value, accuracy: 1e-9)
        }
    }

    func testFinalTwoMixesAndOrderedBonuses() throws {
        let without = try XCTUnwrap(EnergyScoreEngine.mix(activity: 60, sleepingHR: 75, sleepingHRV: 85,
                                                         sleepReserve: 100, temperature: nil, orderedNapDeltas: [2,5]))
        XCTAssertEqual(without.raw, 86.8, accuracy: 1e-9)
        XCTAssertEqual(without.initial, 81.8, accuracy: 1e-9)
        XCTAssertEqual(without.bonusScores[0], 85.85600545, accuracy: 1e-6)
        XCTAssertEqual(without.value, 91.27280750, accuracy: 1e-6)
        let with = try XCTUnwrap(EnergyScoreEngine.mix(activity: 60, sleepingHR: 75, sleepingHRV: 85,
                                                      sleepReserve: 100, temperature: 60, orderedNapDeltas: [2,5]))
        XCTAssertEqual(with.raw, 85, accuracy: 1e-9)
        XCTAssertEqual(with.initial, 80, accuracy: 1e-9)
        XCTAssertEqual(with.bonusScores[0], 84.17901000, accuracy: 1e-6)
        XCTAssertEqual(with.value, 89.80514765, accuracy: 1e-6)
        let capped = try XCTUnwrap(EnergyScoreEngine.mix(activity: 100, sleepingHR: 100, sleepingHRV: 100,
                                                        sleepReserve: 100, temperature: nil, orderedNapDeltas: [10,10]))
        XCTAssertEqual(capped.value, 100)
        let negativeAndCapped = try XCTUnwrap(EnergyScoreEngine.mix(activity: 60, sleepingHR: 75, sleepingHRV: 85,
                                                                     sleepReserve: 100, temperature: nil, orderedNapDeltas: [-3,100]))
        let capOnly = try XCTUnwrap(EnergyScoreEngine.mix(activity: 60, sleepingHR: 75, sleepingHRV: 85,
                                                          sleepReserve: 100, temperature: nil, orderedNapDeltas: [10]))
        XCTAssertEqual(negativeAndCapped.bonusScores[0], negativeAndCapped.initial)
        XCTAssertEqual(negativeAndCapped.value, capOnly.value)
        XCTAssertNil(EnergyScoreEngine.mix(activity: nil, sleepingHR: 75, sleepingHRV: 85, sleepReserve: 100,
                                           temperature: 60, orderedNapDeltas: []))
        XCTAssertNil(EnergyScoreEngine.mix(activity: 60, sleepingHR: 75, sleepingHRV: 85, sleepReserve: 100,
                                           temperature: nil, orderedNapDeltas: [.nan]))
    }

    func testSHRBoundaryKernelsAndProfilePriors() throws {
        for (ratio, expected) in [(0.1,0.0),(0.9,100),(0.95,95),(1.1,65),(1.75,0)] {
            XCTAssertEqual(try XCTUnwrap(EnergyScoreSleeping.rawHR(ratio: ratio)), expected, accuracy: 1e-9)
        }
        XCTAssertEqual(EnergyScoreSleeping.rawHR(ratio: 0.1.nextDown), 0)
        XCTAssertGreaterThan(try XCTUnwrap(EnergyScoreSleeping.rawHR(ratio: 0.9.nextDown)), 79)
        XCTAssertGreaterThan(try XCTUnwrap(EnergyScoreSleeping.rawHR(ratio: 0.95.nextDown)), 94)
        XCTAssertGreaterThan(try XCTUnwrap(EnergyScoreSleeping.rawHR(ratio: 1.75.nextDown)), 0)
        XCTAssertNil(EnergyScoreSleeping.rawHR(ratio: .nan))
        for (age, female, other) in [(39,77.5,72.0),(40,74.5,72),(59,74.5,72),(60,73.5,70.5)] {
            XCTAssertEqual(EnergyScoreSleeping.hrPrior(age: age, sex: .female), female)
            XCTAssertEqual(EnergyScoreSleeping.hrPrior(age: age, sex: .other), other)
        }
    }

    func testSHRVThresholdAndDemographicPriors() throws {
        XCTAssertEqual(EnergyScoreSleeping.rawHRV(ratio: 0.75), 0)
        XCTAssertEqual(EnergyScoreSleeping.rawHRV(ratio: 0.75.nextDown), 0)
        XCTAssertEqual(EnergyScoreSleeping.rawHRV(ratio: 1), 100)
        let boundary = Double(Float(1.66666663))
        XCTAssertEqual(try XCTUnwrap(EnergyScoreSleeping.rawHRV(ratio: boundary)), 250 - 150 * boundary, accuracy: 1e-9)
        XCTAssertEqual(EnergyScoreSleeping.rawHRV(ratio: Double(Float(1.66666663).nextUp)), 0)
        for (age, female, other) in [(34,3.76,3.68),(35,3.57,3.47),(44,3.57,3.47),(45,3.27,3.14),
                                     (54,3.27,3.14),(55,3.06,2.99),(64,3.06,2.99),(65,2.95,2.95)] {
            XCTAssertEqual(EnergyScoreSleeping.hrvPrior(age: age, sex: .female), female)
            XCTAssertEqual(EnergyScoreSleeping.hrvPrior(age: age, sex: .other), other)
        }
        XCTAssertNil(EnergyScoreSleeping.hrvPrior(age: -1, sex: .other))
    }

    func testTemperatureAndQuantization() throws {
        XCTAssertEqual(try XCTUnwrap(EnergyScoreTemperature.rawScore(ratio: 0.8)), 1, accuracy: 1e-9)
        XCTAssertEqual(EnergyScoreTemperature.rawScore(ratio: 0.8.nextDown), 0)
        XCTAssertEqual(EnergyScoreTemperature.rawScore(ratio: 1), 100)
        let boundary = Double(Float(1.1594202518))
        XCTAssertEqual(try XCTUnwrap(EnergyScoreTemperature.rawScore(ratio: boundary)), max(0,721 - 621 * boundary), accuracy: 1e-9)
        XCTAssertEqual(EnergyScoreTemperature.rawScore(ratio: Double(Float(1.1594202518).nextUp)), 0)
        XCTAssertEqual(EnergyScoreTemperature.roundedScore(raw: 73.5), 65.2)
        XCTAssertEqual(EnergyScoreTemperature.roundedScore(raw: 74.5), 66.8)
        let range = try XCTUnwrap(EnergyScoreTemperature.reference(rawScore: 1, baseline: 33, bounds: 20...42, inner: false))
        XCTAssertEqual(range.lowerBound, 26.4, accuracy: 1e-9)
        XCTAssertEqual(range.upperBound, 38.3, accuracy: 1e-9)
    }

    func testTimingIntervalsAroundMidnightFollowReportDirection() throws {
        for (hour, expected) in [(23 + 59.0 / 60, 94.8333333333), (0, 95), (29.0 / 60, 99.8333333333),
                                 (0.5, 100), (31.0 / 60, 85.1666666667), (1, 90), (2, 100)] {
            let value = try XCTUnwrap(EnergyScoreSleepReserve.timingFactor(hour))
            XCTAssertEqual(value, expected, accuracy: 1e-8, "hour: \(hour)")
        }
    }

    func testSleepFactorDirectionsAndFirstInclusiveBoundary() throws {
        XCTAssertEqual(EnergyScoreSleepReserve.durationFactor(420), 85)
        XCTAssertEqual(EnergyScoreSleepReserve.durationFactor(480), 100)
        XCTAssertEqual(EnergyScoreSleepReserve.durationFactor(540), 85)
        XCTAssertEqual(EnergyScoreSleepReserve.durationFactor(300), 60)
        XCTAssertEqual(EnergyScoreSleepReserve.balanceFactor(0), 100)
        XCTAssertEqual(EnergyScoreSleepReserve.balanceFactor(1.07), 85)
        XCTAssertEqual(EnergyScoreSleepReserve.balanceFactor(2.67), 75)
        XCTAssertEqual(EnergyScoreSleepReserve.balanceFactor(4.81), 60)
        XCTAssertEqual(EnergyScoreSleepReserve.timingFactor(23), 85)
        XCTAssertEqual(EnergyScoreSleepReserve.timingFactor(2), 100)
        for (minutes, expected) in [(540.0,0.0),(540.6,10),(600,10),(600.6,20),(660,20),(660.6,30)] {
            XCTAssertEqual(EnergyScoreSleepReserve.durationPenalty(minutes: minutes), expected)
        }
    }
}
