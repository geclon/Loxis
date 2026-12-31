import Foundation
import XCTest
@testable import WearProxy

final class ECGExportPresentationTests: XCTestCase {
    @MainActor
    func testSingleTapBecomesPresentableAndRepeatTapDoesNotRenderAgain() async throws {
        var flow = ECGPDFShareFlow()
        let press = try XCTUnwrap(flow.begin())
        XCTAssertNil(flow.begin())
        let synthetic = Data("%PDF-synthetic".utf8)
        flow.finish(press, bytes: synthetic, authorized: { true })
        let sheet = try XCTUnwrap(flow.ready) // sheet(item:) observes this state directly
        XCTAssertNil(flow.pending)
        XCTAssertNil(flow.begin())
        XCTAssertEqual(try sheet.read(), synthetic)
        flow.cancel()
        XCTAssertThrowsError(try sheet.read())
        XCTAssertNotNil(flow.begin())
    }

    @MainActor
    func testCancelOrAuthorizationLossDuringRenderCannotOpenSheet() async throws {
        var flow = ECGPDFShareFlow()
        let stale = try XCTUnwrap(flow.begin())
        flow.cancel()
        let current = try XCTUnwrap(flow.begin())
        flow.finish(stale, bytes: Data([1]), authorized: { true })
        XCTAssertNil(flow.ready)
        XCTAssertEqual(flow.pending, current)
        flow.finish(current, bytes: Data([2]), authorized: { false })
        XCTAssertNil(flow.ready)
        XCTAssertNil(flow.pending)
    }

    @MainActor
    func testLockOrAccountChangeBeforeTransferPermanentlyRevokesPayload() async throws {
        var allowed = true
        let item = ECGPDFExport(bytes: Data([1]), authorized: { allowed })
        allowed = false
        XCTAssertThrowsError(try item.read())
        allowed = true
        XCTAssertThrowsError(try item.read())
    }

    func testZeroAndMissingAreNotReportedAsMeasuredPercentages() {
        func record(_ pct: Double?) -> HealthRecord {
            var values: [String: Double] = ["sampleRateHz": 500, "bpm": 70]
            if let pct { values["signalQuality"] = 0; values["badSqiPct"] = pct }
            return HealthRecord(id: UUID().uuidString, kind: "ecg", startMs: 0, endMs: 25_000,
                                values: values, source: "wear", quality: "measured")
        }
        XCTAssertNil(record(nil).ecgReportableBadSqiText)
        XCTAssertNil(record(0).ecgReportableBadSqiText)
        XCTAssertEqual(record(0).ecgBadSqiPct, 0) // preserve source and existing grade
        XCTAssertEqual(record(0).ecgSignalQuality, .good)
        XCTAssertEqual(record(2).ecgReportableBadSqiPct, 2)
        XCTAssertEqual(record(2).ecgReportableBadSqiText, 0.02.formatted(.percent))
        XCTAssertTrue(record(0.001).ecgReportableBadSqiText?.hasPrefix("<") == true)
    }
}
