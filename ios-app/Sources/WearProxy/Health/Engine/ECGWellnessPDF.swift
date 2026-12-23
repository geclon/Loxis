import Foundation

enum ECGTraceError: Error { case invalidRecording, couldNotRender }

struct ECGTrace {
    let rate: Double
    let samples: [Int16]

    init(record: HealthRecord) throws {
        guard (try? record.validate()) != nil, record.kind == "ecg", record.quality == "measured", ["wear", "samsung"].contains(record.source),
              record.startMs >= 0, record.endMs > record.startMs,
              let rate = record.values["sampleRateHz"], rate.isFinite, (50...1000).contains(rate),
              let seconds = record.values["durationSec"], seconds.isFinite, (1...60).contains(seconds),
              seconds <= Double(record.endMs - record.startMs) / 1000 + 0.05,
              let encoded = record.payloadBase64, encoded.utf8.count <= 32_768,
              let bytes = Data(base64Encoded: encoded), bytes.count.isMultiple(of: 2),
              abs(Double(bytes.count / 2) / rate - seconds) <= 1.01 / rate else {
            throw ECGTraceError.invalidRecording
        }
        self.rate = rate
        // The wire format guarantees little-endian Int16 microvolts, not aligned host-endian words.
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
    static let disclaimer = "For fitness and wellness only; not a medical device; does not diagnose AFib or any heart condition."
    static let pointsPerMM: CGFloat = 72 / 25.4

    static func make(record: HealthRecord) throws -> Data {
        let trace = try ECGTrace(record: record)
        guard let buffer = CFDataCreateMutable(nil, 0), let consumer = CGDataConsumer(data: buffer) else {
            throw ECGTraceError.couldNotRender
        }
        let mm = pointsPerMM
        var page = CGRect(x: 0, y: 0, width: 210 * mm, height: 297 * mm)
        guard let g = CGContext(consumer: consumer, mediaBox: &page, nil) else { throw ECGTraceError.couldNotRender }
        let secondsPerStrip = 6.0, stripsPerPage = 5
        let duration = Double(trace.samples.count) / trace.rate
        let strips = Int(ceil(duration / secondsPerStrip))
        let pages = (strips + stripsPerPage - 1) / stripsPerPage
        let stamp = ISO8601DateFormatter().string(from: Date(timeIntervalSince1970: Double(record.startMs) / 1000))

        func label(_ text: String, x: CGFloat, y: CGFloat, size: CGFloat = 10) {
            let attrs: [NSAttributedString.Key: Any] = [
                NSAttributedString.Key(kCTFontAttributeName as String): CTFontCreateWithName("Helvetica" as CFString, size, nil)
            ]
            g.setFillColor(gray: 0.12, alpha: 1)
            g.textPosition = CGPoint(x: x, y: y)
            CTLineDraw(CTLineCreateWithAttributedString(NSAttributedString(string: text, attributes: attrs) as CFAttributedString), g)
        }

        for p in 0..<pages {
            g.beginPDFPage(nil)
            label("Loxis Health | ECG recording", x: 18 * mm, y: 278 * mm, size: 18)
            label("Session \(stamp)  |  \(Int(trace.rate.rounded())) Hz  |  \(String(format: "%.2f", duration)) s  |  Page \(p + 1)/\(pages)",
                  x: 18 * mm, y: 269 * mm)
            label("25 mm/s  |  10 mm/mV  |  1 mm grid  |  Print at actual size (100%).",
                  x: 18 * mm, y: 262 * mm)
            label("Trace time is relative to the first retained sample. Signals beyond a strip's height are clipped.",
                  x: 18 * mm, y: 255 * mm, size: 9)
            for row in 0..<stripsPerPage {
                let strip = p * stripsPerPage + row
                guard strip < strips else { break }
                let t0 = Double(strip) * secondsPerStrip
                let t1 = t0 + secondsPerStrip
                let lo = Int(ceil(t0 * trace.rate)), hi = min(trace.samples.count, Int(ceil(t1 * trace.rate)))
                let left = 30 * mm, bottom = (209 - CGFloat(row) * 44) * mm
                let box = CGRect(x: left, y: bottom, width: 150 * mm, height: 34 * mm)
                label("\(Int(t0)) s", x: 18 * mm, y: box.midY, size: 9)
                for major in [false, true] {
                    let color = major ? CGFloat(0.65) : 0.87
                    g.setStrokeColor(red: 1, green: color, blue: color, alpha: 1)
                    g.setLineWidth(major ? 0.48 : 0.22)
                    g.beginPath()
                    for x in 0...150 where x.isMultiple(of: 5) == major {
                        let xx = left + CGFloat(x) * mm
                        g.move(to: .init(x: xx, y: bottom)); g.addLine(to: .init(x: xx, y: box.maxY))
                    }
                    for y in -17...17 where y.isMultiple(of: 5) == major {
                        let yy = box.midY + CGFloat(y) * mm
                        g.move(to: .init(x: left, y: yy)); g.addLine(to: .init(x: box.maxX, y: yy))
                    }
                    g.strokePath()
                }
                g.saveGState()
                g.clip(to: box)
                g.setStrokeColor(gray: 0.1, alpha: 1); g.setLineWidth(0.65); g.beginPath()
                for i in lo..<hi {
                    let x = left + CGFloat((Double(i) / trace.rate - t0) * 25) * mm
                    let y = box.midY + CGFloat(trace.samples[i]) * 0.01 * mm
                    if i == lo { g.move(to: .init(x: x, y: y)) } else { g.addLine(to: .init(x: x, y: y)) }
                }
                g.strokePath(); g.restoreGState()
            }
            label(disclaimer, x: 18 * mm, y: 15 * mm, size: 9)
            g.endPDFPage()
        }
        g.closePDF()
        return buffer as Data
    }
}
#endif
