import Foundation

/// Exports only recorded data. Legacy elapsed time excludes pauses and is never a UTC fix.
public enum WorkoutGPXExporter {
    public static func data(for session: WorkoutSessionSummary, name: String = "Loxis workout") -> Data? {
        let points = session.route.filter { (-90.0...90.0).contains($0.latitude) && (-180.0...180.0).contains($0.longitude) }
        guard !points.isEmpty else { return nil }
        let iso = ISO8601DateFormatter()
        iso.formatOptions = [.withInternetDateTime, .withFractionalSeconds]
        var out = #"<?xml version="1.0" encoding="UTF-8"?><gpx version="1.1" creator="Loxis" xmlns="http://www.topografix.com/GPX/1/1" xmlns:gpxtpx="http://www.garmin.com/xmlschemas/TrackPointExtension/v1"><trk><name>"# + escaped(name) + "</name>"
        // GPX latitude, longitude and elevation are xsd:decimal: exponent notation is invalid.
        func decimal(_ value: Double) -> String {
            String(format: "%.9f", locale: Locale(identifier: "en_US_POSIX"), value)
        }
        var prevSegment: Int?
        for (index, p) in points.enumerated() {
            if index == 0 { out += "<trkseg>" }
            else if p.segmentID != prevSegment { out += "</trkseg><trkseg>" }
            prevSegment = p.segmentID
            out += "<trkpt lat=\"\(decimal(p.latitude))\" lon=\"\(decimal(p.longitude))\">"
            if let alt = p.altitudeMeters, alt.isFinite { out += "<ele>\(decimal(alt))</ele>" }
            if let t = p.fixTime, p.segmentID != nil {
                out += "<time>\(iso.string(from: t))</time>"
                if let bpm = p.heartRateBpm.flatMap(Int.init(exactly:)), (30...240).contains(bpm) {
                    out += "<extensions><gpxtpx:TrackPointExtension><gpxtpx:hr>\(bpm)</gpxtpx:hr></gpxtpx:TrackPointExtension></extensions>"
                }
            }
            out += "</trkpt>"
        }
        return Data((out + "</trkseg></trk></gpx>").utf8)
    }

    private static func escaped(_ s: String) -> String {
        let clean = String(String.UnicodeScalarView(s.unicodeScalars.filter {
            let v = $0.value
            return v == 9 || v == 10 || v == 13 || (0x20...0xD7FF).contains(v) || (0xE000...0xFFFD).contains(v) || (0x10000...0x10FFFF).contains(v)
        }))
        return clean.replacingOccurrences(of: "&", with: "&amp;").replacingOccurrences(of: "<", with: "&lt;").replacingOccurrences(of: ">", with: "&gt;")
    }
}
