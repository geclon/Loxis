import Foundation

enum ECGTraceError: Error { case invalidRecording, couldNotRender }

struct ECGTrace {
    let rate: Double
    let samples: [Int16]
    let bpm: Double?
    let signalQuality: ECGSignalQuality?
    let badSqiPct: Double?
    let fromFileImport: Bool
    let fromGoogleHealth: Bool
    let googleProviderBPM: Double?

    var duration: Double { Double(samples.count) / rate }
    var processingDescription: String? {
        if fromFileImport { return LoxisL10n.tr("health.import.processing") }
        if fromGoogleHealth { return LoxisL10n.tr("health.ecg.pdf.google_processing") }
        return rate == 500 ? LoxisL10n.tr("health.feature.ecg_pdf_filtered") : nil
    }

    // Half-open intervals: a sample at exactly 10 s belongs only to the next strip.
    func sampleRange(from start: Double, to end: Double) -> Range<Int> {
        let first = min(samples.count, max(0, Int(ceil(start * rate))))
        let last = min(samples.count, max(first, Int(ceil(end * rate))))
        return first..<last
    }

    init(record: HealthRecord) throws {
        guard (try? record.validate()) != nil, record.kind == "ecg", record.quality == "measured", ["wear", "samsung", GoogleHealthMapper.source, "fileImport"].contains(record.source),
              record.startMs >= 0, record.endMs > record.startMs,
              record.source != GoogleHealthMapper.source || record.googleAccountNamespace != nil,
              let rate = record.values["sampleRateHz"], rate.isFinite, (50...1000).contains(rate),
              let seconds = record.values["durationSec"], seconds.isFinite, (1...60).contains(seconds),
              seconds <= Double(record.endMs - record.startMs) / 1000 + 0.05,
              let encoded = record.payloadBase64, let bytes = Data(base64Encoded: encoded), bytes.count.isMultiple(of: 2),
              abs(Double(bytes.count / 2) / rate - seconds) <= 1.01 / rate else {
            throw ECGTraceError.invalidRecording
        }
        self.rate = rate
        fromFileImport = record.source == "fileImport"
        fromGoogleHealth = record.source == GoogleHealthMapper.source
        googleProviderBPM = fromGoogleHealth && record.values["googleNormalRhythmEligible"] == 1 ? record.values["providerBpm"] : nil
        bpm = (fromGoogleHealth || fromFileImport) ? nil : record.ecgBPM
        signalQuality = record.ecgSignalQuality
        badSqiPct = record.ecgBadSqiPct
        // Int16 microvolts on the wire are little-endian, not aligned host-endian words.
        var values = [Int16]()
        values.reserveCapacity(bytes.count / 2)
        var it = bytes.makeIterator()
        while let lo = it.next(), let hi = it.next() {
            values.append(Int16(bitPattern: UInt16(lo) | (UInt16(hi) << 8)))
        }
        samples = values
    }
}

#if canImport(CoreGraphics) && canImport(CoreText)
import CoreGraphics
import CoreText

enum ECGWellnessPDF {
    static var disclaimer: String { LoxisL10n.tr("health.feature.ecg_pdf_disclaimer") }
    static let pointsPerMM: CGFloat = 72 / 25.4

    private enum OverflowPolicy: Equatable { case none, transient, continuation }

    // The whole record decides whether overflow is substantial: either at
    // least half a second OR at least two percent of actual samples. Two
    // distinct >=20 ms runs also merit true-gain continuation pages.
    // Isolated individual samples are not recurrent complexes.
    private static func overflowPolicy(for trace: ECGTrace) -> OverflowPolicy {
        let meaningfulRun = max(1, Int(ceil(trace.rate * 0.020)))
        var outside = 0, run = 0, runs = 0
        for value in trace.samples {
            if abs(Int(value)) > 2_000 {
                outside += 1; run += 1
            } else {
                if run >= meaningfulRun { runs += 1 }
                run = 0
            }
        }
        if run >= meaningfulRun { runs += 1 }
        if outside == 0 { return .none }
        if Double(outside) / trace.rate >= 0.5 ||
            Double(outside) / Double(trace.samples.count) >= 0.02 ||
            runs >= 2 { return .continuation }
        return .transient
    }

    static func make(record: HealthRecord) throws -> Data {
        let trace = try ECGTrace(record: record)
        guard let buffer = CFDataCreateMutable(nil, 0), let consumer = CGDataConsumer(data: buffer) else {
            throw ECGTraceError.couldNotRender
        }
        let mm = pointsPerMM
        var page = CGRect(x: 0, y: 0, width: 297 * mm, height: 210 * mm)
        guard let g = CGContext(consumer: consumer, mediaBox: &page, nil) else { throw ECGTraceError.couldNotRender }
        let stamp = ISO8601DateFormatter().string(from: Date(timeIntervalSince1970: Double(record.startMs) / 1000))
        let strips = Int(ceil(trace.duration / 10))
        let policy = overflowPolicy(for: trace)
        var pages: [(firstStrip: Int, band: Int, clipTransient: Bool)] = []
        for first in stride(from: 0, to: strips, by: 3) {
            let samples = trace.samples[trace.sampleRange(from: Double(first * 10), to: Double((first + 3) * 10))]
            let clipTransient = policy == .transient && samples.contains { abs(Int($0)) > 2_000 }
            pages.append((first, 0, clipTransient))
            // Significant or repeated excursions remain at the original gain on
            // labeled continuation sheets. Isolated brief overflow only changes
            // the drawing on the main page, never the decoded/stored samples.
            if policy == .continuation {
                let low = min(0, Int(floor((Double(samples.min() ?? 0) + 2_000) / 4_000)))
                let high = max(0, Int(ceil((Double(samples.max() ?? 0) - 2_000) / 4_000)))
                for band in low...high where band != 0 { pages.append((first, band, false)) }
            }
        }

        func label(_ text: String, x: CGFloat, y: CGFloat, size: CGFloat = 9, rightAligned: Bool = false) {
            let attrs: [NSAttributedString.Key: Any] = [
                NSAttributedString.Key(kCTFontAttributeName as String): CTFontCreateWithName("Helvetica" as CFString, size, nil)
            ]
            let line = CTLineCreateWithAttributedString(NSAttributedString(string: text, attributes: attrs) as CFAttributedString)
            let width = CGFloat(CTLineGetTypographicBounds(line, nil, nil, nil))
            let originX = rightAligned ? max(4 * mm, x * mm - width) : x * mm
            g.setFillColor(gray: 0.12, alpha: 1)
            g.textPosition = CGPoint(x: originX, y: y * mm)
            CTLineDraw(line, g)
        }
        func signedMV(_ v: Int) -> String { v > 0 ? "+" + String(v) : String(v) }
        func preciseMV(_ v: Int16) -> String { String(format: "%+.3f", Double(v) / 1000) }
        func qualityNote() -> String? {
            guard let quality = trace.signalQuality else { return nil }
            var note = LoxisL10n.tr("health.ecg.quality.summary", quality.localizedLabel)
            if let pct = trace.badSqiPct {
                let percent = (pct / 100).formatted(.percent.precision(.fractionLength(0...1)))
                note += " (" + LoxisL10n.tr("health.feature.ecg_pdf_flagged", percent) + ")"
            }
            let detail = quality == .fair ? LoxisL10n.tr("health.feature.ecg_pdf_artifacts")
                : quality == .poor ? LoxisL10n.tr("health.feature.ecg_pdf_no_pulse") : nil
            return detail.map { note + ". " + $0 } ?? note + "."
        }
        for (index, sheet) in pages.enumerated() {
            g.beginPDFPage(nil)
            label(trace.fromFileImport ? "Loxis Health | " + LoxisL10n.tr("health.import.fileSource") : (trace.fromGoogleHealth ? LoxisL10n.tr("health.ecg.pdf.google_title") : LoxisL10n.tr("health.feature.ecg_pdf_title")), x: 14, y: 195, size: 18)
            let heartRate = trace.bpm.map { "   |   \(String(format: "%.0f", $0)) bpm" } ?? ""
            let page = LoxisL10n.tr("health.feature.ecg_pdf_page", (index + 1).formatted(), pages.count.formatted())
            label("\(stamp)   |   \(String(format: "%.2f", trace.duration)) s   |   \(trace.rate.formatted()) Hz\(heartRate)   |   \(page)",
                  x: 14, y: 187, size: 10)
            let centerMV = sheet.band * 4
            let bandText = sheet.band == 0 ? LoxisL10n.tr("health.feature.ecg_pdf_voltage") : LoxisL10n.tr("health.feature.ecg_pdf_continuation")
            let voltage = LoxisL10n.tr("health.feature.ecg_pdf_voltage_values", (centerMV - 2).formatted(), (centerMV + 2).formatted())
            label("25 mm/s   |   10 mm/mV   |   \(LoxisL10n.tr("health.ecg.pdf.grid"))   |   \(bandText): \(voltage)", x: 14, y: 180)
            // A separate reference mark; it is never inserted into the measured waveform.
            g.setStrokeColor(gray: 0.12, alpha: 1); g.setLineWidth(0.75); g.beginPath()
            let ref: [CGPoint] = [.init(x: 261, y: 185), .init(x: 263, y: 185), .init(x: 263, y: 195),
                                  .init(x: 268, y: 195), .init(x: 268, y: 185), .init(x: 270, y: 185)]
            g.addLines(between: ref.map { CGPoint(x: $0.x * mm, y: $0.y * mm) })
            g.strokePath()
            label(LoxisL10n.tr("health.ecg.pdf.reference"), x: 251, y: 180, size: 8)
            if let processing = trace.processingDescription {
                label(processing, x: 14, y: 175, size: 8)
            }
            for row in 0..<3 {
                let strip = sheet.firstStrip + row
                guard strip < strips else { break }
                let t0 = Double(strip * 10), t1 = min(t0 + 10, trace.duration)
                let range = trace.sampleRange(from: t0, to: t1)
                let bottom = CGFloat(131 - row * 51)
                let box = CGRect(x: 24 * mm, y: bottom * mm, width: 250 * mm, height: 40 * mm)
                for major in [false, true] {
                    let color: CGFloat = major ? 0.70 : 0.88
                    g.setStrokeColor(red: 1, green: color, blue: color, alpha: 1)
                    g.setLineWidth(major ? 0.45 : 0.22)
                    g.beginPath()
                    for x in 0...250 where x.isMultiple(of: 5) == major {
                        let xx = box.minX + CGFloat(x) * mm
                        g.move(to: .init(x: xx, y: box.minY)); g.addLine(to: .init(x: xx, y: box.maxY))
                    }
                    for y in -20...20 where y.isMultiple(of: 5) == major {
                        let yy = box.midY + CGFloat(y) * mm
                        g.move(to: .init(x: box.minX, y: yy)); g.addLine(to: .init(x: box.maxX, y: yy))
                    }
                    g.strokePath()
                }
                // Align each signed amplitude label to the right of a fixed
                // margin, so wide negatives/continuation labels stay on-page.
                label(signedMV(centerMV + 2) + " mV", x: 22, y: bottom + 39, size: 8, rightAligned: true)
                label(signedMV(centerMV) + " mV", x: 22, y: bottom + 19, size: 8, rightAligned: true)
                label(signedMV(centerMV - 2) + " mV", x: 22, y: bottom - 1, size: 8, rightAligned: true)
                for second in 0...Int(floor(t1 - t0)) {
                    label("\(Int(t0) + second) s", x: 24 + CGFloat(second * 25), y: bottom - 4, size: 7.5)
                }
                g.saveGState(); g.clip(to: box)
                g.setStrokeColor(gray: 0.08, alpha: 1); g.setLineWidth(0.65); g.setLineJoin(.round); g.beginPath()
                for i in range {
                    let x = box.minX + CGFloat((Double(i) / trace.rate - t0) * 25) * mm
                    let actual = Int(trace.samples[i])
                    let displayed = sheet.clipTransient ? max(-2_000, min(2_000, actual)) : actual
                    let y = box.midY + CGFloat(displayed - centerMV * 1_000) * 0.01 * mm
                    if i == range.lowerBound { g.move(to: .init(x: x, y: y)) } else { g.addLine(to: .init(x: x, y: y)) }
                }
                g.strokePath(); g.restoreGState()
            }
            var notes = [String]()
            if let quality = qualityNote() { notes.append(quality) }
            if sheet.clipTransient {
                let samples = trace.samples[trace.sampleRange(from: Double(sheet.firstStrip * 10),
                                                               to: Double((sheet.firstStrip + 3) * 10))]
                let actual = LoxisL10n.tr("health.feature.ecg_pdf_voltage_values", preciseMV(samples.min() ?? 0), preciseMV(samples.max() ?? 0))
                notes.append(LoxisL10n.tr("health.feature.ecg_pdf_clipped", actual))
            }
            if !notes.isEmpty {
                // Preserve both quality and transient disclosure. Separate rows
                // leave sufficient room for the complete notes and disclaimer.
                for (i, note) in notes.enumerated() {
                    label(note, x: 14, y: CGFloat(21 - i * 4), size: 8)
                }
            }
            let printY: CGFloat = notes.count > 1 ? 12 : 15
            label(LoxisL10n.tr("health.feature.ecg_pdf_print"), x: 14, y: printY)
            label(disclaimer, x: 14, y: notes.count > 1 ? 7 : 9)
            g.endPDFPage()
        }
        g.closePDF()
        return buffer as Data
    }
}
#endif
