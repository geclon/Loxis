import Foundation
import XCTest
@testable import WearProxy

final class Phase1AnalyticsTests: XCTestCase {
    private let id1 = "00000000-0000-4000-8000-000000000101"
    private let id2 = "00000000-0000-4000-8000-000000000102"
    private let id3 = "00000000-0000-4000-8000-000000000103"

    // MARK: - WatchCapabilitiesStore

    func testManualTemperatureDoesNotAdvertiseNightTemperature() {
        let spotOnly = WatchCapabilities(manufacturer: "samsung", model: "SM-L300",
            device: "freshbl", osVersion: "14", sdkInt: 34, supportedMeasures: ["skinTemp"],
            supportedSensors: [], samsungTrackers: ["SKIN_TEMPERATURE_ON_DEMAND"])
        XCTAssertTrue(spotOnly.supportsVitalKind("skinTemp"))
        XCTAssertFalse(spotOnly.supportsNightSkinTemp)
        XCTAssertFalse(spotOnly.supportsVitalKind("overnightTemperature"))
    }

    func testWatchCapabilitiesDisplayNameAndFiltering() throws {
        let gw7 = WatchCapabilities(
            manufacturer: "samsung",
            model: "SM-L300",
            device: "freshbl",
            osVersion: "14",
            sdkInt: 34,
            supportedMeasures: ["heartRate", "spo2", "skinTemp", "hrv", "stress", "bia", "mfbia", "ecg", "breathing", "sweatLoss", "ppgOnDemand"],
            supportedSensors: ["accelerometer", "heartRate", "barometer", "ambientLight", "gps", "dualFreqGps", "skinTempContinuous"],
            samsungTrackers: ["BIA", "MF_BIA", "ECG"],
            samsungPolicyBlocked: false
        )
        XCTAssertEqual(gw7.displayName, "Galaxy Watch7")
        XCTAssertTrue(gw7.supportsDaylight)
        XCTAssertTrue(gw7.supportsBarometer)
        XCTAssertTrue(gw7.supportsGPS)
        XCTAssertTrue(gw7.supportsPpgOnDemand)
        XCTAssertTrue(gw7.supportsNightSkinTemp)
        XCTAssertTrue(gw7.supportsVitalKind("mfbia"))
        XCTAssertTrue(gw7.supportsVitalKind("daylight"))
        XCTAssertTrue(gw7.supportsVitalKind("ecg"))

        let pixel = WatchCapabilities(
            manufacturer: "Google",
            model: "Pixel Watch 3",
            device: "solis",
            osVersion: "14",
            sdkInt: 34,
            supportedMeasures: ["heartRate", "spo2", "hrv", "stress", "breathing"],
            supportedSensors: ["accelerometer", "heartRate", "barometer", "gps"]
        )
        XCTAssertEqual(pixel.displayName, "Pixel Watch 3")
        XCTAssertFalse(pixel.supportsDaylight)
        XCTAssertFalse(pixel.supportsVitalKind("daylight"))
        XCTAssertFalse(pixel.supportsVitalKind("mfbia"))
        XCTAssertFalse(pixel.supportsVitalKind("ecg"))
        XCTAssertFalse(pixel.supportsVitalKind("skinTemp"))
        XCTAssertTrue(pixel.supportsVitalKind("heartRate"))
        XCTAssertTrue(pixel.supportsVitalKind("spo2"))

        // Legacy fallback when no capabilities have been received yet.
        XCTAssertTrue(WatchCapabilitiesStore.supportsVitalKind("mfbia", capabilities: nil))
        XCTAssertTrue(WatchCapabilitiesStore.supportsVitalKind("daylight", capabilities: nil))

        // Friendly model mappings.
        XCTAssertEqual(
            WatchCapabilities(manufacturer: "samsung", model: "SM-L705U", device: "d", osVersion: "14", sdkInt: 34, supportedMeasures: [], supportedSensors: []).displayName,
            "Galaxy Watch Ultra"
        )
        XCTAssertEqual(
            WatchCapabilities(manufacturer: "samsung", model: "SM-R940", device: "d", osVersion: "14", sdkInt: 34, supportedMeasures: [], supportedSensors: []).displayName,
            "Galaxy Watch6"
        )
        XCTAssertEqual(
            WatchCapabilities(manufacturer: "OnePlus", model: "Watch 2", device: "d", osVersion: "14", sdkInt: 34, supportedMeasures: [], supportedSensors: []).displayName,
            "OnePlus Watch 2"
        )
    }

    func testWatchCapabilitiesDecodePersistenceAndWireRoundTrip() throws {
        let suiteName = "Phase1Caps-\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suiteName))
        defer { defaults.removePersistentDomain(forName: suiteName) }

        let caps = WatchCapabilities(
            manufacturer: "samsung",
            model: "SM-L310",
            device: "freshbl",
            osVersion: "14",
            sdkInt: 34,
            supportedMeasures: ["heartRate", "mfbia", "ecg"],
            supportedSensors: ["ambientLight", "gps"]
        )
        let payload = try JSONEncoder().encode(caps).base64EncodedString()
        let record = HealthRecord(
            id: id1,
            kind: "watchCapabilitiesV1",
            startMs: 1_700_000_000_000,
            endMs: 1_700_000_000_000,
            values: ["version": 1],
            source: "wear",
            quality: "measured",
            payloadBase64: payload
        )
        XCTAssertNoThrow(try record.validate())
        let wire = try HealthWire.records(record)
        XCTAssertEqual(try HealthWire.decodeRecords(wire), [record])

        let decoded = try XCTUnwrap(WatchCapabilitiesStore.decode(from: record))
        XCTAssertEqual(decoded, caps)

        WatchCapabilitiesStore.save(decoded, defaults: defaults)
        XCTAssertEqual(WatchCapabilitiesStore.load(defaults: defaults), caps)
        XCTAssertEqual(WatchCapabilitiesStore.latest(from: [], defaults: defaults), caps)

        WatchCapabilitiesStore.clear(defaults: defaults)
        XCTAssertNil(WatchCapabilitiesStore.load(defaults: defaults))
    }

    // MARK: - WorkoutSessionSummary

    func testWorkoutSessionSummaryParseWithAndWithoutPayload() throws {
        let startMs: Int64 = 1_700_000_000_000
        let endMs: Int64 = startMs + 1_800_000 // 30 min
        let payloadDict: [String: Any] = [
            "route": [
                [37.7749, -122.4194, 15.0, 0.0, 128.0],
                [37.7760, -122.4180, 18.5, 60.0, 145.0]
            ],
            "splits": [
                ["km": 1, "durationSec": 360.0, "avgHrBpm": 142.0, "elevationDeltaM": 4.0],
                ["km": 2, "durationSec": 355.0, "avgHrBpm": 148.0, "elevationDeltaM": -2.0]
            ]
        ]
        let payloadData = try JSONSerialization.data(withJSONObject: payloadDict, options: [])
        let record = HealthRecord(
            id: id1,
            kind: "workoutSessionV1",
            startMs: startMs,
            endMs: endMs,
            values: [
                "workoutType": 1,
                "durationSec": 1800,
                "activeDurationMs": 1_780_000,
                "distanceMeters": 5000,
                "elevationGainMeters": 42,
                "avgHrBpm": 146,
                "maxHrBpm": 172,
                "caloriesKcal": 360,
                "steps": 5200,
                "sweatLossMl": 410,
                "zone1Sec": 100,
                "zone2Sec": 400,
                "zone3Sec": 700,
                "zone4Sec": 500,
                "zone5Sec": 100,
                "gpsPoints": 2
            ],
            source: "wear",
            quality: "measured",
            payloadBase64: payloadData.base64EncodedString()
        )
        XCTAssertNoThrow(try record.validate())
        let wire = try HealthWire.records(record)
        XCTAssertEqual(try HealthWire.decodeRecords(wire), [record])

        let raw = record.payloadBase64 ?? ""
        XCTAssertNotNil(raw.data(using: .utf8))
        let summary = try XCTUnwrap(WorkoutSessionSummary.parse(record))
        XCTAssertEqual(summary.mode, .run)
        XCTAssertEqual(summary.paceSecondsPerKm ?? 0, 360.0, accuracy: 0.01)
        XCTAssertEqual(summary.averageSpeedKmh ?? 0, 10.0, accuracy: 0.01)
        XCTAssertEqual(summary.zones.totalSec, 1800, accuracy: 0.01)
        XCTAssertEqual(summary.zones.fractions.reduce(0, +), 1.0, accuracy: 1e-6)
        XCTAssertEqual(summary.route.count, 2)
        XCTAssertEqual(summary.splits.count, 2)
        XCTAssertEqual(summary.splits[0].km, 1)

        // Exact Wear WorkoutSessionTracker JSON shape with null alt/hr values and Int split fields.
        let wearPayload = """
        {"v":1,"mode":"run","splits":[{"km":1,"durationSec":300,"avgHrBpm":143,"elevationDeltaM":12.5}],"route":[[50.4501,30.5234,null,0,null],[50.4512,30.5248,162.3,45,148]]}
        """
        let wearRecord = HealthRecord(
            id: id2,
            kind: "workoutSessionV1",
            startMs: startMs,
            endMs: endMs,
            values: ["workoutType": 1, "durationSec": 300, "distanceMeters": 1000, "gpsPoints": 2],
            source: "wear",
            quality: "measured",
            payloadBase64: Data(wearPayload.utf8).base64EncodedString()
        )
        let wearSummary = try XCTUnwrap(WorkoutSessionSummary.parse(wearRecord))
        XCTAssertEqual(wearSummary.splits.count, 1)
        XCTAssertEqual(wearSummary.splits[0], WorkoutSplit(km: 1, durationSec: 300, avgHrBpm: 143, elevationDeltaM: 12.5))
        XCTAssertEqual(wearSummary.route.count, 2)
        XCTAssertNil(wearSummary.route[0].altitudeMeters)
        XCTAssertNil(wearSummary.route[0].heartRateBpm)
        XCTAssertEqual(wearSummary.route[1].altitudeMeters ?? 0, 162.3, accuracy: 0.01)
        XCTAssertEqual(wearSummary.route[1].heartRateBpm, 148)

        // Header-only parse without payload still succeeds.
        let headerOnly = try XCTUnwrap(WorkoutSessionSummary.parse(record.withoutPayload))
        XCTAssertTrue(headerOnly.route.isEmpty)
        XCTAssertTrue(headerOnly.splits.isEmpty)
        XCTAssertEqual(headerOnly.gpsPointsCount, 2)
        XCTAssertEqual(headerOnly.distanceMeters, 5000)
    }

    // MARK: - MfBiaAnalytics

    func testMfBiaAnalyticsEcwTbwAndTrends() throws {
        let r1 = HealthRecord(
            id: id1,
            kind: "mfbia",
            startMs: 1_700_000_000_000,
            endMs: 1_700_000_010_000,
            values: [
                "impedance5KOhm": 600,
                "impedance50KOhm": 520,
                "impedance250KOhm": 456, // ratio = 0.76 -> ECW/TBW = 0.380
                "impedance50KDegrees": 6.2
            ],
            source: "samsung",
            quality: "measured"
        )
        let r2 = HealthRecord(
            id: id2,
            kind: "mfbia",
            startMs: 1_700_100_000_000,
            endMs: 1_700_100_010_000,
            values: [
                "impedance5KOhm": 600,
                "impedance250KOhm": 468, // ratio = 0.78 -> ECW/TBW = 0.390
                "impedance50KDegrees": 7.2
            ],
            source: "samsung",
            quality: "measured"
        )

        let single = try XCTUnwrap(MfBiaTrendSummary.analyze(records: [r1]))
        XCTAssertNil(single.phaseAngle50kDeltaDeg)
        XCTAssertNil(single.ecwTbwDelta)
        XCTAssertEqual(single.latest.impedanceRatio250To5, 0.76, accuracy: 1e-6)
        XCTAssertEqual(single.latest.estimatedEcwTbwRatio, 0.380, accuracy: 1e-6)
        XCTAssertEqual(single.latest.ecwTbwBand, .balanced)
        XCTAssertEqual(single.phaseAngleBand, .typical)

        let trend = try XCTUnwrap(MfBiaTrendSummary.analyze(records: [r2, r1]))
        XCTAssertEqual(trend.history.count, 2)
        XCTAssertEqual(trend.latest.id, id2)
        XCTAssertEqual(trend.phaseAngle50kDeltaDeg ?? 0, 1.0, accuracy: 1e-6)
        XCTAssertEqual(trend.ecwTbwDelta ?? 0, 0.010, accuracy: 1e-6)
        XCTAssertEqual(trend.phaseAngleBand, .strong)
    }

    // MARK: - EcgRhythmSummary

    private func syntheticECG(rrIntervalsSec: [Double], sampleRate: Double = 500.0, durationSec: Double = 25.0) -> [Int16] {
        let count = Int(sampleRate * durationSec)
        var samples = [Int16](repeating: 0, count: count)
        var t = 0.5
        var idx = 0
        while t < durationSec - 0.3 {
            let center = Int((t * sampleRate).rounded())
            for offset in -12...12 {
                let pos = center + offset
                guard pos >= 0 && pos < count else { continue }
                let x = Double(offset) / 3.5
                let val = 1200.0 * exp(-0.5 * x * x)
                samples[pos] = Int16(max(-30_000, min(30_000, Int(val.rounded()))))
            }
            let rr = rrIntervalsSec[idx % rrIntervalsSec.count]
            t += rr
            idx += 1
        }
        return samples
    }

    func testEcgRhythmSummaryRegularVariableAndInconclusive() {
        // 70 bpm regular sinus-like synthetic trace (~857 ms R-R).
        let regularSamples = syntheticECG(rrIntervalsSec: [0.857])
        let regular = EcgRhythmSummary.analyze(samples: regularSamples, sampleRateHz: 500, signalQuality: .good)
        XCTAssertEqual(regular.band, .regular)
        XCTAssertGreaterThanOrEqual(regular.validRRCount, 20)
        XCTAssertEqual(regular.meanBPM ?? 0, 70.0, accuracy: 2.0)
        XCTAssertLessThan(regular.cvPercent ?? 100, 3.0)

        // Strongly variable R-R intervals.
        let variableSamples = syntheticECG(rrIntervalsSec: [0.58, 1.05, 0.64, 1.18, 0.72, 0.52, 1.10])
        let variable = EcgRhythmSummary.analyze(samples: variableSamples, sampleRateHz: 500, signalQuality: .fair)
        XCTAssertEqual(variable.band, .variable)
        XCTAssertGreaterThan(variable.cvPercent ?? 0, 15.0)
        XCTAssertGreaterThan(variable.irregularPairPercent ?? 0, 50.0)

        // Poor signal quality must always return inconclusive.
        let poor = EcgRhythmSummary.analyze(samples: regularSamples, sampleRateHz: 500, signalQuality: .poor)
        XCTAssertEqual(poor.band, .inconclusive)
        XCTAssertEqual(poor.validRRCount, 0)

        // Too-short recording (<10s) returns inconclusive.
        let short = EcgRhythmSummary.analyze(samples: Array(regularSamples.prefix(4000)), sampleRateHz: 500, signalQuality: .good)
        XCTAssertEqual(short.band, .inconclusive)
    }

    // MARK: - HealthExportPlan Daylight & HealthWorkoutExportPlan

    func testDaylightAndWorkoutExportPlans() throws {
        let now = Date(timeIntervalSince1970: 1_700_005_000)
        let daylight = HealthRecord(
            id: id1,
            kind: "daylight",
            startMs: 1_700_000_000_000,
            endMs: 1_700_003_600_000,
            values: ["daylightMinutes": 45, "luxMedian": 4200, "sampleCount": 120],
            source: "wear",
            quality: "measured"
        )
        XCTAssertNoThrow(try daylight.validate())
        let wireDaylight = try HealthWire.records(daylight)
        XCTAssertEqual(try HealthWire.decodeRecords(wireDaylight), [daylight])

        let daylightSamples = HealthExportPlan.samples(daylight, now: now)
        XCTAssertEqual(daylightSamples.count, 1)
        XCTAssertEqual(daylightSamples[0].metric, .timeInDaylightMinutes)
        XCTAssertEqual(daylightSamples[0].value, 45)
        XCTAssertEqual(daylightSamples[0].syncID, "com.loxis.health.v1.\(id1).timeInDaylightMinutes")

        let workout = HealthRecord(
            id: id2,
            kind: "workoutSessionV1",
            startMs: 1_700_000_000_000,
            endMs: 1_700_001_800_000,
            values: [
                "workoutType": 2,
                "durationSec": 1800,
                "distanceMeters": 12_500,
                "caloriesKcal": 420,
                "elevationGainMeters": 115
            ],
            source: "wear",
            quality: "measured"
        )
        let workoutSamples = HealthWorkoutExportPlan.samples([workout, workout], now: now)
        XCTAssertEqual(workoutSamples.count, 1) // deduped by syncID
        XCTAssertEqual(workoutSamples[0].mode, .cycle)
        XCTAssertEqual(workoutSamples[0].totalDistanceMeters, 12_500)
        XCTAssertEqual(workoutSamples[0].totalEnergyBurnedKcal, 420)
        XCTAssertEqual(workoutSamples[0].elevationGainMeters, 115)
        XCTAssertEqual(workoutSamples[0].syncID, "com.loxis.health.v1.\(id2).workout")
    }
}
