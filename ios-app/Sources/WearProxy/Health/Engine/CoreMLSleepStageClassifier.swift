import Foundation
#if canImport(CoreML)
import CoreML
#endif

/// Local wellness estimates only. Never interpolate the unobserved part of a duty cycle.
struct CoreMLSleepStageClassifier: HealthSleepStageClassifying {
    typealias Predictor = ([[Float]]) throws -> [[Float]]?
    private let predict: Predictor

    init(predict: @escaping Predictor) { self.predict = predict }

    func classify(_ windows: [HealthSleepFeatures]) -> [HealthSleepStage] {
        let spec = SleepFeatureExtractor.spec
        func fallback() -> [HealthSleepStage] { HeuristicSleepStageClassifier().classify(windows) }
        let indices = windows.indices.filter { SleepFeatureExtractor.valid(windows[$0]) }
        guard indices.count >= spec.min_windows, indices.count <= spec.max_windows else { return fallback() }
        let features = SleepFeatureExtractor.extract(indices.map { windows[$0] })
        guard let rows = try? predict(features), rows.count == indices.count else { return fallback() }
        var result = [HealthSleepStage](repeating: .unknown, count: windows.count)
        for (i, row) in zip(indices, rows) {
            guard row.count == spec.classes.count, row.allSatisfy({ $0.isFinite && (0...1).contains($0) }),
                  abs(row.reduce(0, +) - 1) < 0.005,
                  let best = row.max(), let index = row.firstIndex(of: best),
                  let stage = HealthSleepStage(rawValue: spec.classes[index]) else { return fallback() }
            if best >= Float(spec.threshold) { result[i] = stage }
        }
        return result
    }

    #if canImport(CoreML)
    static func probabilities(_ rows: [[Float]], model: MLModel,
                              width: Int = SleepFeatureExtractor.spec.features.count) throws -> [[Float]]? {
        let n = rows.count
        guard n > 0, width > 0, rows.allSatisfy({ $0.count == width && $0.allSatisfy(\.isFinite) })
        else { return nil }
        let input = try MLMultiArray(shape: [1, NSNumber(value: n), NSNumber(value: width)], dataType: .float32)
        let filled = input.withUnsafeMutableBufferPointer(ofType: Float.self) { values, strides -> Bool in
            guard strides.count == 3, strides[1] > 0, strides[2] > 0,
                  (n - 1) * strides[1] + (width - 1) * strides[2] < values.count else { return false }
            for (i, row) in rows.enumerated() {
                for (j, x) in row.enumerated() { values[i * strides[1] + j * strides[2]] = x }
            }
            return true
        }
        guard filled else { return nil }
        let provider = try MLDictionaryFeatureProvider(dictionary: ["features": MLFeatureValue(multiArray: input)])
        let prediction = try model.prediction(from: provider)
        guard let output = prediction.featureValue(for: "stage_probs")?.multiArrayValue,
              output.dataType == .float32 else { return nil }
        let shape = output.shape.map(\.intValue)
        guard shape == [1, n, 4] || (width == 42 && shape == [n, 4]) else { return nil }
        return output.withUnsafeBufferPointer(ofType: Float.self) { values -> [[Float]]? in
            let strides = output.strides.map(\.intValue)
            guard strides.count == shape.count, let classStride = strides.last else { return nil }
            let epochStride = strides[strides.count - 2]
            guard epochStride > 0, classStride > 0,
                  (n - 1) * epochStride + 3 * classStride < values.count else { return nil }
            return (0..<n).map { i in
                (0..<4).map { j in values[i * epochStride + j * classStride] }
            }
        }
    }
    #endif
}
