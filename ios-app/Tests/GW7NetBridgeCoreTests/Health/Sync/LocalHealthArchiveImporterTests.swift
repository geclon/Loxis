import Foundation
import XCTest
@testable import WearProxy

final class LocalHealthArchiveImporterTests: XCTestCase {
    private let header = "startTime,samplingFrequencyHz,numberOfWaveformSamples,scalingFactor,waveformSamples"
    private let time = "2026-12-25T22:34:56Z"
    private func vector(_ samples: [String], time: String? = nil, fs: Int = 250, factor: String = "1000") -> Data {
        Data("\(header)\r\n\(time ?? self.time),\(fs),\(samples.count),\(factor),\"[\(samples.joined(separator:","))]\"\r\n".utf8)
    }

    func testOfflineVitalsCSVAndJSONUseTheSameLocalIdentity() throws {
        let bundle = "com.fitbit.FitbitMobile"
        let start: Int64 = 1_790_000_000_000
        let samples: [AppleHealthImportSchema.Sample] = [
            .init(kind: "hrv", sourceBundle: bundle, startMs: start, endMs: start, value: 44, unit: "ms", uuid: nil),
            .init(kind: "spo2", sourceBundle: bundle, startMs: start, endMs: start, value: 97, unit: "percent", uuid: nil),
            .init(kind: "vo2Max", sourceBundle: bundle, startMs: start, endMs: start, value: 38, unit: "ml/kg/min", uuid: nil)
        ]
        struct Envelope: Encodable { let v = 1; let samples: [AppleHealthImportSchema.Sample] }
        let data = try JSONEncoder().encode(Envelope(samples: samples))
        let csv = "kind,sourceBundle,startMs,endMs,value,unit\n" + samples.map {
            "\($0.kind),\($0.sourceBundle),\($0.startMs),\($0.endMs),\($0.value),\($0.unit)"
        }.joined(separator: "\n")
        let json = try LocalHealthArchiveImporter.preview(data, fileExtension: "json")
        let spreadsheet = try LocalHealthArchiveImporter.preview(Data(csv.utf8), fileExtension: "csv")
        XCTAssertEqual(json.sourceBundles, [bundle])
        XCTAssertEqual(spreadsheet.records, json.records)
        XCTAssertEqual(json.records.map(\.values), [["sdnnMs": 44], ["percent": 97], ["mlKgMin": 38]])
        XCTAssertTrue(json.records.allSatisfy { $0.source == "fileImport" && HealthExportPlan.samples($0).isEmpty })
        XCTAssertEqual(try AppleHealthImportSchema.sourceCandidates(data), [bundle])
        XCTAssertThrowsError(try AppleHealthImportSchema.parse(data, allowed: []))
    }

    func testVitalsArchiveRejectsWrongUnitsAndMissingSource() {
        let header = "kind,sourceBundle,startMs,endMs,value,unit\n"
        let invalidRows = [
            "hrv,com.fitbit.FitbitMobile,1000,1000,44,rmssd",
            "vo2Max,,1000,1000,38,ml/kg/min",
            "spo2,com.fitbit.FitbitMobile,1000,1000,0.97,fraction"
        ]
        for row in invalidRows {
            XCTAssertThrowsError(try LocalHealthArchiveImporter.preview(Data((header + row).utf8), fileExtension: "csv"))
        }
    }

    func testRecordingPixelModelRequiresNativeMeasuredData() throws {
        let id = "00000000-0000-4000-8000-000000000001"
        func sample(_ model: Double?, source: String = "wear") -> HealthRecord {
            var values: [String: Double] = ["bpm": 72]
            values["pixelWatchGeneration"] = model
            return HealthRecord(id: id, kind: "heartRate", startMs: 1, endMs: 2,
                                values: values, source: source, quality: "measured")
        }
        XCTAssertNil(sample(nil).recordingPixelWatchModel)
        XCTAssertEqual(sample(2).recordingPixelWatchModel, "Pixel Watch 2")
        XCTAssertNoThrow(try sample(2).validate())
        XCTAssertThrowsError(try sample(2.5).validate())
        XCTAssertThrowsError(try sample(2, source: "fileImport").validate())
    }

    func testCalibratedFitbitVectorLittleEndianAndNoInterpretation() throws {
        // Synthetic dictionary-format vector; not a private patient fixture.
        var samples = Array(repeating:"10922", count:7500)
        samples[0] = "-10922"; samples[1] = "0"
        let r = try LocalHealthArchiveImporter.parse(vector(samples, factor:"10922"))
        XCTAssertEqual(r.source,"fileImport"); XCTAssertEqual(r.kind,"ecg")
        XCTAssertEqual(r.endMs-r.startMs,30_000)
        XCTAssertEqual(r.values,["sampleRateHz":250,"durationSec":30])
        let bytes = try XCTUnwrap(r.payloadBase64.flatMap { Data(base64Encoded:$0) })
        XCTAssertEqual(bytes.count,15_000); XCTAssertEqual(Array(bytes.prefix(6)),[0x18,0xfc,0,0,0xe8,0x03])
        let trace = try ECGTrace(record:r)
        XCTAssertTrue(trace.fromFileImport); XCTAssertFalse(trace.fromGoogleHealth)
        XCTAssertNil(trace.bpm); XCTAssertNil(trace.signalQuality)
        XCTAssertNil(EcgRhythmSummary.analyze(trace:trace).meanBPM)
        #if canImport(CoreGraphics) && canImport(CoreText)
        XCTAssertTrue(try ECGWellnessPDF.make(record:r).starts(with:Data("%PDF".utf8)))
        #endif
    }

    // Calibrated synthetic 75 bpm with baseline wander and distinct P/Q/R/S/T morphology.
    // Tests a local wellness estimate, not the device's classification or clinical accuracy.
    func testReadableCalibratedWaveformDerivesRateWithoutInventingProviderData() throws {
        func gaussian(_ offset: Double, _ sigma: Double) -> Double { exp(-0.5 * pow(offset / sigma, 2)) }
        let values = (0..<7500).map { i -> String in
            let t = Double(i % 200 - 80) / 250
            let baseline = 35 * sin(2 * Double.pi * Double(i) / 1770)
            let p = 65 * gaussian(t + 0.16, 0.027)
            let qrs = 650 * gaussian(t, 0.013) - 110 * gaussian(t + 0.024, 0.01) - 165 * gaussian(t - 0.032, 0.012)
            let tWave = 120 * gaussian(t - 0.23, 0.045)
            return String(Int((100 + baseline + p + qrs + tWave).rounded()))
        }
        let record = try LocalHealthArchiveImporter.parse(vector(values))
        let summary = try XCTUnwrap(EcgRhythmSummary.analyze(record: record))
        XCTAssertNotEqual(summary.band, .inconclusive)
        XCTAssertEqual(try XCTUnwrap(summary.meanBPM), 75, accuracy: 2)
        XCTAssertGreaterThanOrEqual(summary.validRRCount, 35)
        XCTAssertEqual(record.values, ["sampleRateHz":250, "durationSec":30])
        XCTAssertNil(try ECGTrace(record:record).bpm) // No provider/device BPM was imported.
    }

    func testArchiveNoiseAndRecurrentElectricalSpikesRemainWaveformOnly() throws {
        var state: UInt32 = 0x766b12c5
        let noise = (0..<7500).map { _ -> String in
            state = state &* 1_664_525 &+ 1_013_904_223
            return String(Int((state >> 16) % 801) - 400)
        }
        let impulses = (0..<7500).map { $0 % 200 == 90 ? "650" : "0" }
        for samples in [noise, impulses] {
            let r = try LocalHealthArchiveImporter.parse(vector(samples))
            let summary = try XCTUnwrap(EcgRhythmSummary.analyze(record:r))
            XCTAssertEqual(summary.band, .inconclusive)
            XCTAssertNil(summary.meanBPM)
            XCTAssertTrue(summary.rrIntervalsMs.isEmpty)
            XCTAssertNil(try ECGTrace(record:r).bpm)
        }
    }

    func testRegularElectricalPulsesInCalibratedArchiveStayWaveformOnly() throws {
        // At 250 Hz, every 150 samples creates a convincing but false 100 bpm.
        // The exact regression has a level 650 µV top at offsets 60, 61 and 62.
        let cases: [(name: String, baseline: Int16, pulse: [Int16])] = [
            ("three-sample rectangle", 0, [650, 650, 650]),
            ("two-sample rectangle", 0, [650, 650]),
            ("four-sample rectangle", 0, [650, 650, 650, 650]),
            ("inverted rectangle with DC offset", 200, [-450, -450, -450]),
            ("abrupt rise, graded fall", 0, [650, 650, 650, 350, 170]),
            ("graded rise, abrupt fall", 0, [170, 350, 650, 650, 650])
        ]
        for (name, baseline, pulse) in cases {
            let samples: [Int16] = (0..<7_500).map { index in
                let offset = index % 150 - 60
                return pulse.indices.contains(offset) ? pulse[offset] : baseline
            }
            let record = try LocalHealthArchiveImporter.parse(vector(samples.map { String($0) }, fs: 250, factor: "1000"))
            let trace = try ECGTrace(record: record)
            XCTAssertTrue(trace.fromFileImport, name)
            XCTAssertTrue(trace.samples.elementsEqual(samples), name) // Calibrated µV survived import unchanged.
            XCTAssertNil(trace.bpm, name)
            let summary = try XCTUnwrap(EcgRhythmSummary.analyze(record: record), name)
            XCTAssertEqual(summary.band, .inconclusive, name)
            XCTAssertNil(summary.meanBPM, name)
            XCTAssertEqual(summary.validRRCount, 0, name)
            XCTAssertTrue(summary.rrIntervalsMs.isEmpty, name)
        }
    }

    func testPhysicalIdentityAcrossFormatsAndDifferentTimeOffsets() throws {
        var values = Array(repeating:"-2",count:7500)
        let canonical = try LocalHealthArchiveImporter.parse(vector(values))
        let header = "\u{feff}start_time,sample_rate_hz,voltage_uV\n"
        let row = "2026-12-26T00:34:56+02:00,250,-2\n"
        let rows = try LocalHealthArchiveImporter.parse(Data((header+String(repeating:row,count:7500)).utf8))
        XCTAssertEqual(rows,canonical)
        values[10] = "4"
        XCTAssertNotEqual(try LocalHealthArchiveImporter.parse(vector(values)).id,canonical.id)
    }

    func testExplicitSampleIndexCannotBeIgnored() {
        let header = "startTime,samplingFrequencyHz,index,voltage_uV\n"
        let rows = (0..<7500).map { i in "\(time),250,\(i == 22 ? 21 : i),5\n" }.joined()
        XCTAssertThrowsError(try LocalHealthArchiveImporter.parse(Data((header+rows).utf8)))
    }

    func testMalformedOrAmbiguousNeverImportsPartialRecord() {
        let values = Array(repeating:"3",count:7500)
        for invalid in [vector(Array(values.dropLast())), vector(values, time:"2026-12-25T22:34:56"),
                        vector(values,time:"2026-02-30T00:00:00Z"), vector(values,fs:500),
                        vector(values,factor:"0"), vector(values, factor:"-200")] {
            XCTAssertThrowsError(try LocalHealthArchiveImporter.parse(invalid))
        }
        let good = String(decoding:vector(values),as:UTF8.self)
        for invalid in [good.replacingOccurrences(of:"scalingFactor",with:"unverifiedScale"),
                        good.replacingOccurrences(of:"scalingFactor",with:"samplingFrequencyHz"),
                        good.replacingOccurrences(of:"\"[3,",with:"\"[nan,"),
                        good.replacingOccurrences(of:"\"[3,",with:"\"[65537,"),
                        good+"extra\n",
                        good.replacingOccurrences(of:"]\"",with:"]")] {
            XCTAssertThrowsError(try LocalHealthArchiveImporter.parse(Data(invalid.utf8)))
        }
        XCTAssertThrowsError(try LocalHealthArchiveImporter.parse(Data(repeating:0,count:LocalHealthArchiveImporter.maxBytes+1)))
    }
}
