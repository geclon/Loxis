import SwiftUI
import CoreTransferable
import UniformTypeIdentifiers

private func loadECG(_ id: String) async throws -> ECGTrace {
    try await Task.detached(priority: .userInitiated) {
        guard let record = try HealthPhoneSync.shared.record(id: id) else { throw CocoaError(.fileNoSuchFile) }
        return try ECGTrace(record: record)
    }.value
}

/// One tile of paper. Both axes use the same grid unit; one second is 25 squares,
/// one millivolt is 10. A zoom or a compact preview scales both axes together.
private struct ECGPaper: View {
    let trace: ECGTrace
    let start: Double
    let seconds: Double
    @Environment(\.displayScale) private var pixelScale

    var body: some View {
        Canvas(opaque: true, rendersAsynchronously: true) { context, size in
            guard size.width > 0, size.height > 0, seconds > 0 else { return }
            let unit = size.width / CGFloat(seconds * 25)
            let mid = size.height / 2
            let paper = CGRect(origin: .zero, size: size)
            context.fill(Path(paper), with: .color(Color(red: 1, green: 0.974, blue: 0.974)))
            for major in [false, true] {
                var grid = Path()
                let yLimit = Int(ceil(mid / unit))
                for x in 0...Int(floor(size.width / unit)) where x.isMultiple(of: 5) == major {
                    let px = CGFloat(x) * unit
                    grid.move(to: CGPoint(x: px, y: 0)); grid.addLine(to: CGPoint(x: px, y: size.height))
                }
                for y in -yLimit...yLimit where y.isMultiple(of: 5) == major {
                    let py = mid + CGFloat(y) * unit
                    grid.move(to: CGPoint(x: 0, y: py)); grid.addLine(to: CGPoint(x: size.width, y: py))
                }
                context.stroke(grid, with: .color(major ? Color(red: 0.91, green: 0.64, blue: 0.67) : Color(red: 0.97, green: 0.84, blue: 0.85)),
                               lineWidth: major ? 0.8 : 0.4)
            }
            let first = min(trace.samples.count, Int(ceil(start * trace.rate)))
            let hi = min(trace.samples.count, Int(ceil((start + seconds) * trace.rate)) + 1)
            guard first < hi else { return }
            // Keep first/last and both extrema, in acquisition order, per display column.
            // Do not interpolate across absent data or normalize amplitude to fit.
            let pxPerSample = Double(size.width * pixelScale) / (trace.rate * seconds)
            let bucket = max(1, Int(floor(1 / pxPerSample)))
            var wave = Path(), started = false
            func plot(_ i: Int) {
                let x = CGFloat(Double(i) / trace.rate - start) * 25 * unit
                let y = mid - CGFloat(trace.samples[i]) * 0.01 * unit // Int16 µV
                if started { wave.addLine(to: CGPoint(x:x, y:y)) }
                else { wave.move(to: CGPoint(x:x, y:y)); started = true }
            }
            for i in stride(from: first, to: hi, by: bucket) {
                let end = min(i + bucket, hi) - 1
                if end == i { plot(i); continue }
                var minIndex = i, maxIndex = i
                for j in (i + 1)...end {
                    if trace.samples[j] < trace.samples[minIndex] { minIndex = j }
                    if trace.samples[j] > trace.samples[maxIndex] { maxIndex = j }
                }
                plot(i)
                for j in [min(minIndex,maxIndex), max(minIndex,maxIndex)] where j > i && j < end { plot(j) }
                plot(end)
            }
            context.clip(to: Path(paper))
            context.stroke(wave, with: .color(Color(red:0.32, green:0.09, blue:0.13)),
                           style: StrokeStyle(lineWidth:1.25, lineCap:.round, lineJoin:.round))
        }
        .accessibilityLabel("ECG waveform")
    }
}

@MainActor
struct HealthECGStripPreview: View {
    let recordID: String
    let height: CGFloat
    @State private var trace: ECGTrace?
    @State private var failed = false

    init(recordID: String, height: CGFloat = 110) {
        self.recordID = recordID
        self.height = height
    }
    var body: some View {
        Group {
            if let trace {
                ECGPaper(trace:trace, start:0, seconds:min(6, Double(trace.samples.count) / trace.rate))
            } else if failed {
                Label("Waveform unavailable", systemImage:"waveform.path.ecg").foregroundStyle(.secondary)
            } else { ProgressView("Loading waveform") }
        }
        .frame(maxWidth:.infinity).frame(height:height)
        .background(Color(uiColor:.secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius:12))
        .clipShape(RoundedRectangle(cornerRadius:12))
        .task(id:recordID) {
            trace = nil; failed = false
            do { let value = try await loadECG(recordID); if !Task.isCancelled { trace = value } }
            catch { if !Task.isCancelled { failed = true } }
        }
        .privacySensitive()
    }
}

private struct ECGShareDocument: Transferable {
    let data: Data
    static var transferRepresentation: some TransferRepresentation {
        DataRepresentation(exportedContentType:.pdf) { $0.data }.suggestedFileName("Loxis-Wellness-ECG.pdf")
    }
}

@MainActor
struct HealthECGPreviewView: View {
    let summary: HealthRecord
    let onDelete: (() -> Void)?
    @Environment(\.dismiss) private var dismiss
    @State private var trace: ECGTrace?
    @State private var zoom = 1
    @State private var error: String?
    @State private var confirmDelete = false
    @State private var busy = false
    @State private var share: ECGShareDocument?

    init(summary: HealthRecord, onDelete: (() -> Void)? = nil) {
        self.summary = summary
        self.onDelete = onDelete
    }
    var body: some View {
        ScrollView {
            VStack(alignment:.leading, spacing:22) {
                VStack(alignment:.leading, spacing:10) {
                    Text(Date(timeIntervalSince1970: Double(summary.startMs) / 1000).formatted(date:.complete, time:.complete))
                        .font(.headline)
                    if let trace {
                        ViewThatFits(in:.horizontal) {
                            HStack(spacing:20) { metrics(trace) }
                            VStack(alignment:.leading, spacing:10) { metrics(trace) }
                        }
                    }
                }.padding().frame(maxWidth:.infinity, alignment:.leading)
                    .background(Color(uiColor:.secondarySystemGroupedBackground), in:RoundedRectangle(cornerRadius:18))
                if let trace {
                    HStack {
                        Text("Waveform").font(.title3.bold())
                        Spacer()
                        Picker("Zoom", selection:$zoom) {
                            Text("1×").tag(1); Text("2×").tag(2)
                        }.pickerStyle(.segmented).frame(maxWidth:120)
                    }
                    waveform(trace)
                    Text("Paper scale: 25 mm/s · 10 mm/mV. Screen size varies by device. Use the PDF at 100% for actual-size paper.")
                        .font(.caption).foregroundStyle(.secondary)
                } else if error == nil { ProgressView("Loading recording") }
                if let error { Text(error).foregroundStyle(.secondary) }
                if let share {
                    ShareLink(item:share, preview:SharePreview("Loxis wellness ECG")) {
                        Label("Share PDF", systemImage:"square.and.arrow.up")
                    }.buttonStyle(.borderedProminent)
                } else {
                    Button { preparePDF() } label: { Label("Export / Share PDF", systemImage:"square.and.arrow.up") }
                        .buttonStyle(.borderedProminent).disabled(trace == nil || busy)
                }
                Button(role:.destructive) { confirmDelete = true } label: {
                    Label("Delete Recording", systemImage:"trash")
                }.buttonStyle(.bordered).disabled(busy)
                Text(ECGWellnessPDF.disclaimer).font(.footnote).foregroundStyle(.secondary)
            }.padding().frame(maxWidth:.infinity, alignment:.leading)
        }
        .background(Color(uiColor:.systemGroupedBackground))
        .navigationTitle("ECG recording").navigationBarTitleDisplayMode(.inline)
        .privacySensitive()
        .task(id:summary.id) {
            trace = nil; error = nil; share = nil
            do { let loaded = try await loadECG(summary.id); if !Task.isCancelled { trace = loaded } }
            catch { if !Task.isCancelled { self.error = "This recording’s waveform is unavailable." } }
        }
        .confirmationDialog("Delete this recording?", isPresented:$confirmDelete, titleVisibility:.visible) {
            Button("Delete", role:.destructive) { deleteRecording() }
            Button("Cancel", role:.cancel) {}
        } message: { Text("Remove this recording from Loxis on this iPhone.") }
    }

    @ViewBuilder private func metrics(_ trace: ECGTrace) -> some View {
        if let bpm = summary.values["bpm"] ?? summary.values["heartRateBpm"], bpm > 0 {
            Text("\(bpm.formatted(.number.precision(.fractionLength(0)))) bpm")
        }
        Text("\((Double(trace.samples.count) / trace.rate).formatted(.number.precision(.fractionLength(1)))) s")
        Text("\(trace.rate.formatted(.number.precision(.fractionLength(0...2)))) Hz")
    }

    private func waveform(_ trace: ECGTrace) -> some View {
        let duration = Double(trace.samples.count) / trace.rate
        let unit = ECGWellnessPDF.pointsPerMM * CGFloat(zoom)
        let segmentCount = Int(ceil(duration / 5))
        let height = 36 * unit
        return ScrollView(.horizontal, showsIndicators:true) {
            HStack(alignment:.top, spacing:0) {
                ForEach(0..<segmentCount, id:\.self) { index in
                    let start = Double(index * 5)
                    let seconds = min(5, duration - start)
                    VStack(alignment:.leading, spacing:4) {
                        ECGPaper(trace:trace, start:start, seconds:seconds).frame(width:CGFloat(seconds * 25) * unit, height:height)
                        Text("\(index * 5)s").font(.caption2.monospacedDigit()).fixedSize()
                    }
                    .frame(width:CGFloat(seconds * 25) * unit, alignment:.leading)
                }
                Text("\(duration.formatted(.number.precision(.fractionLength(0...1))))s")
                    .font(.caption2.monospacedDigit()).padding(.top,height+4)
            }.padding(.bottom,4)
        }
        .accessibilityLabel("Scrollable ECG trace").accessibilityHint("Swipe horizontally for the rest of the recording.")
    }

    private func preparePDF() {
        busy = true; error = nil
        let id = summary.id
        Task {
            defer { busy = false }
            do {
                let data = try await Task.detached(priority:.userInitiated) {
                    guard let full = try HealthPhoneSync.shared.record(id:id) else { throw CocoaError(.fileNoSuchFile) }
                    return try ECGWellnessPDF.make(record:full)
                }.value
                share = ECGShareDocument(data:data)
            } catch { self.error = "Could not export this recording." }
        }
    }

    private func deleteRecording() {
        busy = true
        let id = summary.id
        Task {
            defer { busy = false }
            do {
                try await Task.detached(priority:.userInitiated) { try HealthPhoneSync.shared.deleteRecord(id:id) }.value
                share = nil; trace = nil
                onDelete?(); dismiss()
            } catch { self.error = "Could not delete this recording." }
        }
    }
}
