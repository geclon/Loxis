import CryptoKit
import Foundation

/// One bounded, user-selected CSV recording. No guessing of timestamp, sample clock or scale.
enum LocalHealthArchiveImporter {
    enum Failure: Error { case invalidCSV, unsupported, tooLarge }
    static let maxBytes = 2 * 1024 * 1024
    private static let count = 7_500
    private static let rate = 250

    struct Preview: Sendable {
        let records: [HealthRecord]
        let sourceBundles: [String]
    }

    static func preview(_ data: Data, fileExtension suffix: String) throws -> Preview {
        switch suffix {
        case "json": return try vitalsPreview(AppleHealthImportSchema.decodeSamples(data))
        case "csv":
            guard data.count <= maxBytes else { throw Failure.tooLarge }
            var csv = try CSV(data)
            if try csv.next() == ["kind", "sourceBundle", "startMs", "endMs", "value", "unit"] {
                guard data.count <= AppleHealthImportSchema.maxBytes else { throw Failure.tooLarge }
                var samples: [AppleHealthImportSchema.Sample] = []
                while let row = try csv.next() {
                    guard samples.count < AppleHealthImportSchema.maxSamples else { throw Failure.tooLarge }
                    guard row.count == 6, let start = Int64(row[2]), let end = Int64(row[3]), let value = Double(row[4])
                    else { throw Failure.invalidCSV }
                    samples.append(.init(kind: row[0], sourceBundle: row[1], startMs: start, endMs: end,
                                         value: value, unit: row[5], uuid: nil))
                }
                return try vitalsPreview(samples)
            }
            return Preview(records: [try parse(data)], sourceBundles: [])
        default: throw Failure.unsupported
        }
    }

    private static func vitalsPreview(_ samples: [AppleHealthImportSchema.Sample]) throws -> Preview {
        let bundles = Set(samples.map(\.sourceBundle))
        guard !samples.isEmpty, bundles.count <= 32 else { throw Failure.unsupported }
        let records = try samples.map { sample in
            guard HealthLocalImportPolicy.archivedVitals.contains(sample.kind) else { throw Failure.unsupported }
            let normalized = try AppleHealthImportSchema.record(sample, allowed: bundles)
            let record = HealthRecord(id: AppleHealthImportSchema.sourceID("file-vitals:" + normalized.id),
                                      kind: normalized.kind, startMs: normalized.startMs, endMs: normalized.endMs,
                                      values: normalized.values, source: "fileImport", quality: normalized.quality,
                                      importSourceID: normalized.importSourceID)
            try record.validate()
            return record
        }
        return Preview(records: records, sourceBundles: bundles.sorted())
    }

    /// Fitbit data dictionary: mV = raw count / scalingFactor. Files using already-
    /// calibrated voltages must name the unit. Filename and provider classifications are ignored.
    static func parse(_ data: Data) throws -> HealthRecord {
        guard data.count <= maxBytes else { throw Failure.tooLarge }
        var csv = try CSV(data)
        guard let rawHeader = try csv.next(), !rawHeader.isEmpty else { throw Failure.invalidCSV }
        let headers = rawHeader.map { $0.lowercased().filter { !$0.isWhitespace && $0 != "_" && $0 != "-" } }
        guard !headers.contains(""), Set(headers).count == headers.count else { throw Failure.invalidCSV }
        func index(_ names: [String]) throws -> Int? {
            let matches = headers.indices.filter { names.contains(headers[$0]) }
            guard matches.count <= 1 else { throw Failure.invalidCSV }
            return matches.first
        }
        guard let start = try index(["starttime","startdatetime","recordingstarttime"]),
              let frequency = try index(["samplingfrequencyhz","samplingfrequencyhertz","sampleratehz"]) else { throw Failure.unsupported }
        let vector = try index(["waveformsamples","samples"])
        let scalar = try index(["voltage","sample","voltageuv","voltagemv"])
        guard (vector == nil) != (scalar == nil) else { throw Failure.unsupported }
        let scale = try index(["scalingfactor","millivoltsscalingfactor"])
        let unit = try index(["unit","voltageunit","sampleunit"])
        let declaredCount = try index(["numberofwaveformsamples","samplecount"])
        let indexColumn = try index(["sampleindex", "index"])
        let lead = try index(["leadnumber"])
        let recordingID = try index(["fitbitecgkey", "recordingid", "sessionid"])
        // A row-specific clock needs independent gap validation; never silently invent its timeline.
        guard try index(["sampletime", "sampletimestamp", "timestamp", "sampleoffsetms", "elapsedms", "offsetms"]) == nil else { throw Failure.unsupported }
        guard let first = try csv.next(), first.count == headers.count,
              Double(first[frequency]) == Double(rate) else { throw Failure.unsupported }
        let stamp = try timestamp(first[start])
        if let lead, Double(first[lead]) != 1 { throw Failure.unsupported }
        let initialIndex: Int?
        if let indexColumn {
            guard scalar != nil, let firstIndex = Int(first[indexColumn]), (0...1).contains(firstIndex) else { throw Failure.invalidCSV }
            initialIndex = firstIndex
        } else { initialIndex = nil }
        var namedUnit = unit.map { first[$0].lowercased() }
        if let scalar, ["voltageuv", "voltagemv"].contains(headers[scalar]) {
            let fromHeader = headers[scalar] == "voltageuv" ? "uv" : "mv"
            if let namedUnit, canonicalUnit(namedUnit) != fromHeader { throw Failure.invalidCSV }
            namedUnit = fromHeader
        }
        let normalized = namedUnit.map(canonicalUnit)
        let multiplier: Double
        if let scale {
            guard scalar.map({ headers[$0] != "voltage" || normalized == "counts" }) ?? true,
                  normalized == nil || normalized == "counts", let rawScale = Double(first[scale]), let factor = Int32(exactly: rawScale), factor > 0 else { throw Failure.unsupported }
            multiplier = 1000 / Double(factor)
        } else {
            switch normalized {
            case "uv": multiplier = 1
            case "mv": multiplier = 1000
            default: throw Failure.unsupported
            }
        }
        if let declaredCount, Double(first[declaredCount]) != Double(count) { throw Failure.invalidCSV }
        var bytes = Data(capacity: count * 2)
        func append(_ field: Substring) throws {
            let token = field.trimmingCharacters(in: .whitespacesAndNewlines)
            guard bytes.count < count * 2, !token.isEmpty, token.utf8.count <= 48,
                  token.utf8.allSatisfy({ (48...57).contains($0) || [43,45,46,69,101].contains($0) }),
                  let input = Double(token), input.isFinite,
                  scale == nil || Int32(exactly: input) != nil,
                  let sample = Int16(exactly: (input * multiplier).rounded()) else { throw Failure.invalidCSV }
            let bits = UInt16(bitPattern: sample)
            bytes.append(UInt8(truncatingIfNeeded: bits))
            bytes.append(UInt8(truncatingIfNeeded: bits >> 8))
        }
        if let vector {
            let text = first[vector].trimmingCharacters(in: .whitespacesAndNewlines)
            guard text.first == "[", text.last == "]", try csv.next() == nil else { throw Failure.invalidCSV }
            // maxSplits bounds auxiliary allocations even on a malicious comma-only input.
            let tokens = text.dropFirst().dropLast().split(separator: ",", maxSplits: count, omittingEmptySubsequences: false)
            guard tokens.count == count else { throw Failure.invalidCSV }
            for token in tokens { try append(token) }
        } else if let scalar {
            try append(first[scalar][...])
            while let row = try csv.next() {
                guard row.count == first.count, row[start] == first[start], row[frequency] == first[frequency],
                      [scale, unit, declaredCount, lead, recordingID].compactMap({ $0 }).allSatisfy({ row[$0] == first[$0] }) else { throw Failure.invalidCSV }
                if let initialIndex, let indexColumn, Int(row[indexColumn]) != initialIndex + bytes.count / 2 { throw Failure.invalidCSV }
                try append(row[scalar][...])
            }
        }
        guard bytes.count == count * 2 else { throw Failure.invalidCSV }
        var identity = Data("loxis:fileImport:ecg:1:\(stamp):250:uV-i16le:".utf8)
        identity.append(bytes)
        var digest = Array(SHA256.hash(data: identity).prefix(16))
        digest[6] = (digest[6] & 0x0f) | 0x80
        digest[8] = (digest[8] & 0x3f) | 0x80
        let id = UUID(uuid: (digest[0],digest[1],digest[2],digest[3],digest[4],digest[5],digest[6],digest[7],
                             digest[8],digest[9],digest[10],digest[11],digest[12],digest[13],digest[14],digest[15]))
        let result = HealthRecord(id: id.uuidString.lowercased(), kind: "ecg", startMs: stamp, endMs: stamp + 30_000,
                                  values: ["sampleRateHz":250,"durationSec":30], source:"fileImport",
                                  quality:"measured", payloadBase64:bytes.base64EncodedString())
        try result.validate()
        return result
    }

    private static func canonicalUnit(_ s: String) -> String {
        switch s.lowercased() {
        case "uv", "µv", "μv", "microvolts": return "uv"
        case "mv", "millivolts": return "mv"
        case "counts", "count": return "counts"
        default: return "unsupported"
        }
    }

    private static func timestamp(_ s: String) throws -> Int64 {
        let pattern = #"^(?:19[7-9]\d|20\d{2})-(?:0[1-9]|1[0-2])-(?:0[1-9]|[12]\d|3[01])T(?:[01]\d|2[0-3]):[0-5]\d:[0-5]\d(?:\.\d{1,3})?(?:Z|[+-](?:[01]\d|2[0-3]):[0-5]\d)$"#
        guard s.utf8.count <= 30, s.range(of: pattern, options: .regularExpression) != nil else { throw Failure.invalidCSV }
        let formatter = ISO8601DateFormatter()
        if s.contains(".") { formatter.formatOptions = [.withInternetDateTime, .withFractionalSeconds] }
        guard let date = formatter.date(from:s), date.timeIntervalSince1970 >= 0 else { throw Failure.invalidCSV }
        // Reject invalid civil dates even if an OS formatter normalizes e.g. February 30.
        let day = String(s.prefix(10))
        let dayParser = DateFormatter()
        dayParser.locale = Locale(identifier:"en_US_POSIX")
        dayParser.timeZone = TimeZone(secondsFromGMT:0)
        dayParser.dateFormat = "yyyy-MM-dd"
        dayParser.isLenient = false
        guard let checked = dayParser.date(from:day), dayParser.string(from:checked) == day else { throw Failure.invalidCSV }
        return Int64((date.timeIntervalSince1970 * 1000).rounded())
    }

    /// RFC-4180 quoting/escaped quotes, UTF-8 BOM and LF/CRLF. One bounded row at a time.
    private struct CSV {
        let input: [UInt8]
        var cursor: Int
        init(_ data: Data) throws {
            guard !data.isEmpty else { throw Failure.invalidCSV }
            input = Array(data); cursor = data.starts(with: [0xef,0xbb,0xbf]) ? 3 : 0
        }
        mutating func next() throws -> [String]? {
            guard cursor < input.count else { return nil }
            var result: [String] = []
            while true {
                guard result.count < 32 else { throw Failure.invalidCSV }
                var field: [UInt8] = []
                if cursor < input.count && input[cursor] == 34 {
                    cursor += 1
                    var closed = false
                    while cursor < input.count {
                        let c = input[cursor]; cursor += 1
                        if c == 34 {
                            if cursor < input.count && input[cursor] == 34 { field.append(34); cursor += 1 }
                            else { closed = true; break }
                        } else { field.append(c) }
                    }
                    guard closed else { throw Failure.invalidCSV }
                } else {
                    while cursor < input.count && ![44,10,13].contains(input[cursor]) {
                        guard input[cursor] != 34 else { throw Failure.invalidCSV }
                        field.append(input[cursor]); cursor += 1
                    }
                }
                guard !field.contains(0), let string = String(bytes:field, encoding:.utf8) else { throw Failure.invalidCSV }
                result.append(string.trimmingCharacters(in:.whitespaces))
                if cursor == input.count { return result }
                let sep = input[cursor]; cursor += 1
                if sep == 44 { continue }
                if sep == 13 {
                    guard cursor < input.count && input[cursor] == 10 else { throw Failure.invalidCSV }
                    cursor += 1
                } else if sep != 10 { throw Failure.invalidCSV }
                return result
            }
        }
    }
}
