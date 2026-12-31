import Foundation
import XCTest
@testable import WearProxy

final class SleepObservationWireTests: XCTestCase {
    func testRewindNegotiatesObservationOnlyInExtendedV2NightStats() {
        XCTAssertEqual(HealthReadCursor.rewind(raw: false, writeCapacity: 514, sleepV2: true,
                                              largeFrames: true, batchRecords: true, nightStats: true, sleepObservation: true),
                       Data([3, 62, 5, 2]))
        XCTAssertEqual(HealthReadCursor.rewind(raw: false, writeCapacity: 20, sleepV2: true,
                                              nightStats: true, sleepObservation: true), Data([3, 50, 23, 0]))
        XCTAssertEqual(HealthReadCursor.rewind(raw: false, writeCapacity: nil, sleepV2: true,
                                              nightStats: true, sleepObservation: true), Data([3, 2]))
        XCTAssertEqual(HealthReadCursor.rewind(raw: false, writeCapacity: 20, sleepV2: true,
                                              nightStats: false, sleepObservation: true), Data([3, 2, 23, 0]))
        XCTAssertEqual(HealthReadCursor.rewind(raw: false, writeCapacity: 20, sleepV2: false,
                                              nightStats: true, sleepObservation: true), Data([3, 0, 23, 0]))
        // Dropping only 0x20 preserves legacy flags and MTU, including old defaults.
        XCTAssertEqual(HealthReadCursor.rewind(raw: true, writeCapacity: 514, sleepV2: true,
                                              largeFrames: true, batchRecords: true, nightStats: true),
                       Data([3, 31, 5, 2]))
    }

    func testObservationFallbackNeverDowngradesAuthenticationAuthorizationOrEncryption() {
        for code in [0x06, 0x0d, 0x0e] {
            XCTAssertTrue(HealthObservationFraming.retryWithoutObservation(attCode: code))
        }
        for code in [0x05, 0x08, 0x0c, 0x0f, 0x01, 0x02, 0x03, 0x07, 0x11, 0xff, -1] {
            XCTAssertFalse(HealthObservationFraming.retryWithoutObservation(attCode: code))
        }
    }

    func testEnergyContextRewindRequiresExtendedSleepAndNightStatsAndDowngradesInOrder() {
        let request = HealthReadCursor.rewind(raw: true, writeCapacity: 514, sleepV2: true,
            largeFrames: true, batchRecords: true, nightStats: true, sleepObservation: true,
            overnightTemperature: true, energyContext: true)
        XCTAssertEqual(request, Data([3, 0xff, 5, 2]))
        for code in [0x06, 0x0d, 0x0e] {
            var flags = request[1]
            for flag in [UInt8(0x80), 0x40, 0x20] {
                XCTAssertEqual(HealthObservationFraming.downgradeFlag(in: flags, attCode: code), flag)
                flags &= ~flag
            }
            XCTAssertNil(HealthObservationFraming.downgradeFlag(in: flags, attCode: code))
        }
        for code in [0x05, 0x08, 0x0c, 0x0f] {
            XCTAssertNil(HealthObservationFraming.downgradeFlag(in: request[1], attCode: code))
        }
        XCTAssertEqual(HealthReadCursor.rewind(raw: false, writeCapacity: nil, sleepV2: true,
            nightStats: true, energyContext: true), Data([3, 2]))
        XCTAssertEqual(HealthReadCursor.rewind(raw: false, writeCapacity: 20, sleepV2: true,
            energyContext: true), Data([3, 2, 23, 0]))
        XCTAssertEqual(HealthReadCursor.rewind(raw: false, writeCapacity: 20,
            nightStats: true, energyContext: true), Data([3, 0, 23, 0]))
    }

    func testObservationGoldenMatchesAndroidAndRemainsDistinctFromCompletion() throws {
        let row = HealthRecord(id: "00000000-0000-4000-8000-000000000001", kind: "sleepObservationV1",
                               startMs: 1_800_000, endMs: 30_510_000, values: [
                                  "version": 1, "incomplete": 1, "reason": 1, "profile": 0,
                                  "sessionMs": 1_800_000, "preEpochs": 0, "bedMs": 1_800_000,
                                  "wakeMs": 30_600_000, "wakeSource": 1, "actualStopMs": 30_600_000,
                                  "prefixEndMs": 30_510_000, "committedEpochs": 957, "expectedEndMs": 30_600_000
                               ], source: "wear", quality: "unknown")
        let golden = #"{"endMs":30510000,"id":"00000000-0000-4000-8000-000000000001","kind":"sleepObservationV1","quality":"unknown","source":"wear","startMs":1800000,"values":{"actualStopMs":30600000,"bedMs":1800000,"committedEpochs":957,"expectedEndMs":30600000,"incomplete":1,"preEpochs":0,"prefixEndMs":30510000,"profile":0,"reason":1,"sessionMs":1800000,"version":1,"wakeMs":30600000,"wakeSource":1}}"#
        XCTAssertEqual(try HealthWire.encode(row), Data(golden.utf8))
        let envelope = Data((#"{"records":["# + golden + #"],"type":"records","v":1}"#).utf8)
        XCTAssertEqual(try HealthWire.records(row), envelope)
        XCTAssertEqual(try HealthWire.decodeRecords(envelope), [row])
        XCTAssertNotEqual(row.kind, "sleepSession")
    }
}
