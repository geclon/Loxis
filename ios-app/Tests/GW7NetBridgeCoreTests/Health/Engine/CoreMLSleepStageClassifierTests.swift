import Foundation
import XCTest
@testable import WearProxy

final class CoreMLSleepStageClassifierTests: XCTestCase {
    struct Fixture: Decodable {
        struct Window: Decodable {
            let recordID: String
            let start, end: Double
            let motionVariance, hr, sdnn, rmssd, respiratoryEstimate, wristTemperature: Double?
            var input: HealthSleepFeatures {
                HealthSleepFeatures(recordID: recordID, start: Date(timeIntervalSince1970: start),
                    end: Date(timeIntervalSince1970: end), motionVariance: motionVariance, hr: hr,
                    sdnn: sdnn, rmssd: rmssd, respiratoryEstimate: respiratoryEstimate,
                    wristTemperature: wristTemperature)
            }
        }
        let windows: [Window]
        let features, stage_probs: [[Float]]
    }

    private var root: URL {
        var url = URL(fileURLWithPath: #filePath)
        for _ in 0..<6 { url.deleteLastPathComponent() }
        return url
    }

    private func fixture() throws -> Fixture {
        let url = root.appendingPathComponent("ml/sleep_stage/golden_vectors.json")
        return try JSONDecoder().decode(Fixture.self, from: Data(contentsOf: url))
    }

    func testPythonParity() throws {
        let data = try fixture()
        let rows = SleepFeatureExtractor.extract(data.windows.map(\.input))
        XCTAssertEqual(rows.count, data.features.count)
        for (row, ref) in zip(rows, data.features) {
            XCTAssertEqual(row.count, ref.count)
            for (a, b) in zip(row, ref) { XCTAssertEqual(a, b, accuracy: 1e-6) }
        }
    }

    func testMissingAndNonFinite() {
        let start = Date(timeIntervalSince1970: 0)
        let window = HealthSleepFeatures(recordID: "pixel", start: start, end: start.addingTimeInterval(120),
            motionVariance: .nan, hr: 58, sdnn: .infinity, rmssd: nil,
            respiratoryEstimate: nil, wristTemperature: nil)
        let row = SleepFeatureExtractor.extract([window])[0]
        XCTAssertTrue(row.allSatisfy(\.isFinite))
        XCTAssertEqual(row[4], 1)
        for i in [0,1,5,6,7,8,9,10,11,12,13,14,15,16,17] { XCTAssertEqual(row[i], 0) }
        XCTAssertEqual(row[18], 0.4, accuracy: 1e-6)
        XCTAssertTrue(SleepFeatureExtractor.extract([]).isEmpty)
    }

    func testFallback() throws {
        let input = try fixture().windows.map(\.input)
        let expected = HeuristicSleepStageClassifier().classify(input)
        XCTAssertEqual(CoreMLSleepStageClassifier(predict: { _ in nil }).classify(input), expected)
        XCTAssertEqual(CoreMLSleepStageClassifier(predict: { _ in [] }).classify(input), expected)
        let bad = CoreMLSleepStageClassifier { _ in throw CocoaError(.fileReadCorruptFile) }
        XCTAssertEqual(bad.classify(input), expected)
        let short = Array(input.prefix(3))
        let unused = CoreMLSleepStageClassifier { _ in XCTFail("Should bypass model"); return nil }
        XCTAssertEqual(unused.classify(short), HeuristicSleepStageClassifier().classify(short))
    }

    func testUnknownAndOrder() throws {
        var input = Array(try fixture().windows.prefix(5).map(\.input))
        let date = input.last!.end
        for duration in [20.0, 120.0] {
            input.append(.init(recordID: "invalid", start: date, end: date.addingTimeInterval(duration),
                motionVariance: duration < 30 ? 0 : nil, hr: nil, sdnn: nil, rmssd: nil,
                respiratoryEstimate: nil, wristTemperature: nil))
        }
        let classifier = CoreMLSleepStageClassifier { rows in
            XCTAssertEqual(rows.count, 5)
            return [[1,0,0,0], [0,1,0,0], [0,0,1,0], [0,0,0,1], [0.3,0.3,0.2,0.2]]
        }
        XCTAssertEqual(classifier.classify(input), [.awake,.light,.deep,.rem,.unknown,.unknown,.unknown])
    }
}
