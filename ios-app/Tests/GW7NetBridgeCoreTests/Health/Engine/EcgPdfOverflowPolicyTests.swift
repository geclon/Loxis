import Foundation
import XCTest
@testable import WearProxy

#if canImport(CoreGraphics) && canImport(CoreText) && canImport(PDFKit)
import CoreGraphics
import PDFKit

final class EcgPdfOverflowPolicyTests: XCTestCase {
    private func continuation(_ lower: Int, _ upper: Int) -> String {
        let range = LoxisL10n.tr("health.feature.ecg_pdf_voltage_values", lower.formatted(), upper.formatted())
        return LoxisL10n.tr("health.feature.ecg_pdf_continuation") + ": " + range
    }

    private func record(seconds: Int = 25, rate: Int = 500,
                        quality: Double? = nil, bad: Double? = nil,
                        sample: (Int) -> Int16) -> HealthRecord {
        var bytes = Data()
        for i in 0..<(seconds * rate) {
            let word = UInt16(bitPattern: sample(i))
            bytes.append(UInt8(truncatingIfNeeded: word))
            bytes.append(UInt8(truncatingIfNeeded: word >> 8))
        }
        var values: [String: Double] = ["sampleRateHz": Double(rate), "durationSec": Double(seconds), "bpm": 72]
        if let grade = quality, let pct = bad {
            values["signalQuality"] = grade
            values["badSqiPct"] = pct
        }
        return HealthRecord(id: UUID().uuidString.lowercased(), kind: "ecg",
                            startMs: 100_000, endMs: 100_000 + Int64(seconds * 1000),
                            values: values, source: "wear", quality: "measured",
                            payloadBase64: bytes.base64EncodedString())
    }

    func testNative25BriefSpikeClipsOnlyDrawingAndDisclosesActualRangeWithFairQuality() throws {
        // Exactly 0.15s at +2.5mV; neither threshold nor repeated runs is met.
        let input = record(quality: 1, bad: 12.5) { (1000..<1075).contains($0) ? 2500 : 0 }
        let original = try ECGTrace(record: input)
        XCTAssertEqual(original.samples.count, 12_500)
        XCTAssertEqual(original.samples.max(), 2500)
        let document = try XCTUnwrap(PDFDocument(data: ECGWellnessPDF.make(record: input)))
        XCTAssertEqual(document.pageCount, 1)
        let page = try XCTUnwrap(document.page(at: 0))
        let text = try XCTUnwrap(page.string)
        let quality = LoxisL10n.tr("health.ecg.quality.summary", LoxisL10n.tr("health.ecg.quality.fair"))
        let percent = 0.125.formatted(.percent.precision(.fractionLength(1)))
        let range = LoxisL10n.tr("health.feature.ecg_pdf_voltage_values", "+0.000", "+2.500")
        for expected in ["25.00 s", "500 Hz", "25 mm/s", "10 mm/mV", quality,
                         LoxisL10n.tr("health.feature.ecg_pdf_flagged", percent),
                         LoxisL10n.tr("health.feature.ecg_pdf_clipped", range),
                         LoxisL10n.tr("health.feature.ecg_pdf_disclaimer")] {
            XCTAssertTrue(text.contains(expected), expected)
        }
        XCTAssertFalse(text.contains(LoxisL10n.tr("health.feature.ecg_pdf_continuation")))
        XCTAssertEqual(try ECGTrace(record: input).samples, original.samples)

        // Actual rendered ink at the upper +2mV boundary on the first row;
        // the center of the positive run is just over 2s.
        let pdf = try XCTUnwrap(page.pageRef)
        let mm = ECGWellnessPDF.pointsPerMM
        func ink(x: CGFloat, y: CGFloat) throws -> UInt8 {
            let g = try XCTUnwrap(CGContext(data: nil, width: 9, height: 9,
                                            bitsPerComponent: 8, bytesPerRow: 16,
                                            space: CGColorSpaceCreateDeviceGray(),
                                            bitmapInfo: CGImageAlphaInfo.none.rawValue))
            g.setFillColor(gray: 1, alpha: 1)
            g.fill(CGRect(x: 0, y: 0, width: 9, height: 9))
            g.translateBy(x: 4.5, y: 4.5)
            g.scaleBy(x: 8, y: 8)
            g.translateBy(x: -x * mm, y: -y * mm)
            g.drawPDFPage(pdf)
            return try XCTUnwrap(g.data).assumingMemoryBound(to: UInt8.self)[4 * g.bytesPerRow + 4]
        }
        let x: CGFloat = 24 + 2.075 * 25
        XCTAssertLessThan(try ink(x: x, y: 170.95), 100)
        XCTAssertGreaterThan(try ink(x: x, y: 151), 140)
    }

    func testHistoricalZeroDoesNotBecomeAnArtifactFreeClaimInPDF() throws {
        let input = record(quality: 0, bad: 0) { _ in 0 }
        let document = try XCTUnwrap(PDFDocument(data: ECGWellnessPDF.make(record: input)))
        let text = try XCTUnwrap(document.page(at: 0)?.string)
        let grade = LoxisL10n.tr("health.ecg.quality.summary", LoxisL10n.tr("health.ecg.quality.good"))
        let zero = Double.zero.formatted(.percent)
        XCTAssertTrue(text.contains(grade))
        XCTAssertFalse(text.contains(LoxisL10n.tr("health.feature.ecg_pdf_flagged", zero)))
        XCTAssertTrue(text.contains(ECGWellnessPDF.disclaimer))
        XCTAssertEqual(input.ecgBadSqiPct, 0)
    }

    func testEitherSubstantialThresholdUsesTrueGainContinuation() throws {
        // Duration alone: 0.5s out of 30s is less than 2%.
        let durationOnly = record(seconds: 30) { (1000..<1250).contains($0) ? 2500 : 0 }
        let a = try XCTUnwrap(PDFDocument(data: ECGWellnessPDF.make(record: durationOnly)))
        XCTAssertEqual(a.pageCount, 2)
        XCTAssertTrue(try XCTUnwrap(a.page(at: 1)?.string).contains(continuation(2, 6)))
        XCTAssertFalse(try XCTUnwrap(a.page(at: 0)?.string).contains(LoxisL10n.tr("health.feature.ecg_pdf_clipped").components(separatedBy: "%@")[0]))

        // Fraction alone on a legacy 10s/250Hz record: 50 samples is 2%
        // but only 0.2s. Old unknown quality must not become a new grade.
        let fractionOnly = record(seconds: 10, rate: 250) { (100..<150).contains($0) ? -2500 : 0 }
        let b = try XCTUnwrap(PDFDocument(data: ECGWellnessPDF.make(record: fractionOnly)))
        XCTAssertEqual(b.pageCount, 2)
        XCTAssertTrue(try XCTUnwrap(b.page(at: 1)?.string).contains(continuation(-6, -2)))
        XCTAssertFalse(try XCTUnwrap(b.page(at: 0)?.string).contains(LoxisL10n.tr("health.ecg.quality.summary", "").trimmingCharacters(in: .whitespaces)))
        XCTAssertNil(try ECGTrace(record: fractionOnly).signalQuality)
    }

    func testRepeatedMeaningfulRunsUseSignedInPageAmplitudeLabelsOnBothContinuations() throws {
        // Two distinct 30ms excursions, only 0.06s total: recurrent runs
        // must still appear at true gain on their respective bands.
        let input = record { i in
            if (1000..<1015).contains(i) { return 2500 }
            if (3000..<3015).contains(i) { return -2500 }
            return 0
        }
        let doc = try XCTUnwrap(PDFDocument(data: ECGWellnessPDF.make(record: input)))
        XCTAssertEqual(doc.pageCount, 3)
        let negative = try XCTUnwrap(doc.page(at: 1))
        let positive = try XCTUnwrap(doc.page(at: 2))
        XCTAssertTrue(try XCTUnwrap(negative.string).contains(continuation(-6, -2)))
        XCTAssertTrue(try XCTUnwrap(positive.string).contains(continuation(2, 6)))

        let mm = ECGWellnessPDF.pointsPerMM
        for (page, labels) in [(negative, ["-6 mV", "-4 mV", "-2 mV"]),
                               (positive, ["+2 mV", "+4 mV", "+6 mV"])] {
            for label in labels {
                // PDFKit measures actual rendered text, not an inferred label origin.
                // Ignore the unsigned range in the header (above the strip area).
                let bounds = doc.findString(label, withOptions: []).compactMap { selection -> CGRect? in
                    guard selection.pages.contains(where: { $0 === page }) else { return nil }
                    let rect = selection.bounds(for: page)
                    return rect.midY < 175 * mm ? rect : nil
                }
                XCTAssertEqual(bounds.count, 3, label)
                for rect in bounds {
                    XCTAssertGreaterThanOrEqual(rect.minX, 0, label)
                    XCTAssertLessThanOrEqual(rect.maxX, 24 * mm, label)
                    XCTAssertGreaterThanOrEqual(rect.minY, 0, label)
                    XCTAssertLessThanOrEqual(rect.maxY, 210 * mm, label)
                }
            }
        }
    }
}
#endif
