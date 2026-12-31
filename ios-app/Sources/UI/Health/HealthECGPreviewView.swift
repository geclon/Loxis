import SwiftUI
import UIKit
import UniformTypeIdentifiers

private func permitsECGSource(_ record: HealthRecord, googleNamespace: String?) -> Bool {
    if record.source == "googleHealth" {
        guard let googleNamespace else { return false }
        return record.googleAccountNamespace == googleNamespace
    }
    return googleNamespace == nil
}

private func loadECG(_ id: String, googleNamespace: String? = nil) async throws -> ECGTrace {
    try await Task.detached(priority: .userInitiated) {
        guard let record = try HealthPhoneSync.shared.record(id: id),
              permitsECGSource(record, googleNamespace: googleNamespace) else { throw CocoaError(.fileNoSuchFile) }
        return try ECGTrace(record: record)
    }.value
}

/// One tile of paper. Both axes use the same grid unit; one second is 25 squares,
/// one millivolt is 10. A zoom or a compact preview scales both axes together.
private struct ECGPaper: View {
    let trace: ECGTrace
    let start: Double
    let seconds: Double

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
                    grid.move(to: CGPoint(x: px, y: 0))
                    grid.addLine(to: CGPoint(x: px, y: size.height))
                }
                for y in -yLimit...yLimit where y.isMultiple(of: 5) == major {
                    let py = mid + CGFloat(y) * unit
                    grid.move(to: CGPoint(x: 0, y: py))
                    grid.addLine(to: CGPoint(x: size.width, y: py))
                }
                context.stroke(
                    grid,
                    with: .color(major ? Color(red: 0.91, green: 0.64, blue: 0.67) : Color(red: 0.97, green: 0.84, blue: 0.85)),
                    lineWidth: major ? 0.8 : 0.4
                )
            }
            let range = trace.sampleRange(from: start, to: start + seconds)
            var wave = Path()
            for i in range {
                let x = CGFloat(Double(i) / trace.rate - start) * 25 * unit
                let y = mid - CGFloat(trace.samples[i]) * 0.01 * unit
                let point = CGPoint(x: x, y: y)
                if i == range.lowerBound { wave.move(to: point) } else { wave.addLine(to: point) }
            }
            context.clip(to: Path(paper))
            context.stroke(
                wave,
                with: .color(Color(red: 0.32, green: 0.09, blue: 0.13)),
                style: StrokeStyle(lineWidth: 1.25, lineCap: .round, lineJoin: .round)
            )
        }
        .accessibilityLabel(LoxisL10n.tr("health.ecg.waveform_accessibility"))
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
                ECGPaper(trace: trace, start: 0, seconds: min(6, trace.duration))
            } else if failed {
                Label(LoxisL10n.tr("health.ecg.waveform_unavailable"), systemImage: "waveform.path.ecg")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
            } else {
                ProgressView(LoxisL10n.tr("health.ecg.loading_waveform"))
            }
        }
        .frame(maxWidth: .infinity)
        .frame(height: height)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        .clipShape(RoundedRectangle(cornerRadius: 12, style: .continuous))
        .task(id: recordID) {
            trace = nil
            failed = false
            do {
                let value = try await loadECG(recordID)
                if !Task.isCancelled { trace = value }
            } catch {
                if !Task.isCancelled { failed = true }
            }
        }
        .privacySensitive()
    }
}

/// Only the native chooser selects a destination. No temporary PDF, clipboard
/// write, or preselected recipient; permission is checked again on each read.
@MainActor
private struct ECGPDFShareSheet: UIViewControllerRepresentable {
    let export: ECGPDFExport
    let finished: () -> Void

    func makeCoordinator() -> ECGPDFExport { export }

    func makeUIViewController(context: Context) -> UIActivityViewController {
        let item = NSItemProvider()
        item.suggestedName = "Loxis-Wellness-ECG.pdf"
        let payload = export
        item.registerDataRepresentation(forTypeIdentifier: UTType.pdf.identifier, visibility: .all) { completion in
            Task { @MainActor in
                do { completion(try payload.read(), nil) }
                catch { completion(nil, error) }
            }
            return nil
        }
        let sheet = UIActivityViewController(activityItemsConfiguration: UIActivityItemsConfiguration(itemProviders: [item]))
        sheet.completionWithItemsHandler = { _, _, _, _ in
            Task { @MainActor in finished() }
        }
        return sheet
    }

    func updateUIViewController(_ controller: UIActivityViewController, context: Context) {}

    static func dismantleUIViewController(_ controller: UIActivityViewController, coordinator: ECGPDFExport) {
        coordinator.revoke()
        controller.completionWithItemsHandler = nil
    }
}

@MainActor
struct HealthECGPreviewView: View {
    let summary: HealthRecord
    let onDelete: (() -> Void)?
    @ObservedObject private var googleSettings = GoogleHealthSettingsModel.shared
    @Environment(\.dismiss) private var dismiss
    @State private var trace: ECGTrace?
    @State private var fileRhythm: EcgRhythmSummary?
    @State private var zoom = 1
    @State private var strip = 0
    @State private var error: String?
    @State private var confirmDelete = false
    @State private var busy = false
    @State private var pdfFlow = ECGPDFShareFlow()
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @State private var protectedDataLocked = !UIApplication.shared.isProtectedDataAvailable

    init(summary: HealthRecord, onDelete: (() -> Void)? = nil) {
        self.summary = summary
        self.onDelete = onDelete
    }

    private var recordedDate: Date {
        Date(timeIntervalSince1970: Double(summary.startMs) / 1000)
    }

    private var isGoogle: Bool { summary.source == "googleHealth" }
    private var expectedGoogleNamespace: String? { isGoogle ? summary.googleAccountNamespace : nil }
    private var accountVisible: Bool {
        !isGoogle || (expectedGoogleNamespace != nil && expectedGoogleNamespace == googleSettings.verifiedNamespace)
    }
    private func accountStillVerified() -> Bool {
        !isGoogle || googleSettings.isCurrentNamespace(expectedGoogleNamespace)
    }
    private var waveformLoadID: String {
        summary.id + ":" + (isGoogle ? (googleSettings.verifiedNamespace ?? "-") : "local") + (protectedDataLocked ? ":locked" : ":unlocked")
    }

    var body: some View {
        ScrollView {
            if protectedDataLocked {
                Label(LoxisL10n.tr("health.history.unlock_retry"), systemImage: "lock")
                    .foregroundStyle(.secondary).padding()
            } else if accountVisible {
                VStack(alignment: .leading, spacing: 12) {
                    summaryCard
                    waveformCard
                    if let trace {
                        if trace.fromFileImport {
                            if let fileRhythm {
                                EcgRhythmCard(trace: trace, providedSummary: fileRhythm)
                            }
                        } else if !trace.fromGoogleHealth {
                            EcgRhythmCard(trace: trace)
                        } else {
                            let rhythm = EcgRhythmSummary.analyze(trace: trace)
                            if rhythm.band != .inconclusive && rhythm.meanBPM != nil {
                                EcgRhythmCard(trace: trace, providedSummary: rhythm)
                            }
                        }
                    }
                    if let error {
                        Label(error, systemImage: "exclamationmark.triangle.fill")
                            .font(.subheadline)
                            .foregroundStyle(.primary)
                            .healthCard()
                    }
                    actionButtons
                    Text(ECGWellnessPDF.disclaimer)
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .padding(.horizontal, 4)
                }
                .padding(16)
                .frame(maxWidth: .infinity, alignment: .leading)
            } else {
                Text(LoxisL10n.tr("health.google.historyAccountScope"))
                    .font(.subheadline).foregroundStyle(.secondary).padding()
            }
        }
        .background(Color(uiColor: .systemGroupedBackground).ignoresSafeArea())
        .softTopScrollEdge()
        .navigationTitle(LoxisL10n.tr("health.ecg.recording_title"))
        .navigationBarTitleDisplayMode(.inline)
        .privacySensitive()
        .task(id: waveformLoadID) {
            trace = nil
            fileRhythm = nil
            error = nil
            cancelExport()
            strip = 0
            zoom = 1
            guard !protectedDataLocked, accountVisible, accountStillVerified() else { return }
            do {
                let loaded = try await loadECG(summary.id, googleNamespace: expectedGoogleNamespace)
                if !Task.isCancelled, !protectedDataLocked, accountStillVerified() {
                    trace = loaded
                    if loaded.fromFileImport {
                        let estimate = await Task.detached(priority: .utility) { EcgRhythmSummary.analyze(trace: loaded) }.value
                        if !Task.isCancelled, !protectedDataLocked, accountStillVerified() { fileRhythm = estimate }
                    }
                }
            } catch {
                if !Task.isCancelled, accountStillVerified() { self.error = LoxisL10n.tr("health.ecg.recording_waveform_unavailable") }
            }
        }
        .onChange(of: googleSettings.verifiedNamespace) { _ in
            if isGoogle && !accountVisible {
                trace = nil; fileRhythm = nil; cancelExport(); error = nil; confirmDelete = false
            }
        }
        // A switch through another Google account must invalidate the old
        // chooser even if a second switch restores the same namespace.
        .onReceive(NotificationCenter.default.publisher(for: HealthPhoneSync.googleAccountVisibilityDidChange)) { _ in
            if isGoogle { cancelExport() }
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataWillBecomeUnavailableNotification)) { _ in
            protectedDataLocked = true
            trace = nil; fileRhythm = nil; cancelExport(); error = nil; confirmDelete = false
        }
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in
            protectedDataLocked = false
        }
        .onDisappear { cancelExport() }
        // Present the native chooser modally on iPhone; iPad attaches it
        // to the export action using a popover rather than a full-screen sheet.
        .sheet(item: shareBinding(forPad: false), content: shareChooser)
        .confirmationDialog(LoxisL10n.tr("health.ecg.delete_confirmation"), isPresented: $confirmDelete, titleVisibility: .visible) {
            Button(LoxisL10n.tr("common.delete"), role: .destructive) { deleteRecording() }
            Button(LoxisL10n.tr("common.cancel"), role: .cancel) {}
        } message: {
            Text(LoxisL10n.tr("health.ecg.delete_message"))
        }
    }

    private var summaryCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack(spacing: 12) {
                ZStack {
                    Circle().fill(Color.pink.opacity(0.12))
                    Image(systemName: "waveform.path.ecg")
                        .font(.title3.weight(.semibold))
                        .foregroundStyle(.pink)
                }
                .frame(width: 44, height: 44)
                VStack(alignment: .leading, spacing: 2) {
                    Text(recordedDate.formatted(date: .long, time: .omitted))
                        .font(.headline)
                        .foregroundStyle(.primary)
                    Text(recordedDate.formatted(date: .omitted, time: .standard))
                        .font(.subheadline.monospacedDigit())
                        .foregroundStyle(.secondary)
                }
                Spacer(minLength: 0)
            }
            Divider()
            if let trace {
                let layout = dynamicTypeSize.isAccessibilitySize
                    ? AnyLayout(VStackLayout(alignment: .leading, spacing: 12))
                    : AnyLayout(HStackLayout(alignment: .top, spacing: 12))
                layout { metricsItems(trace) }
            } else if error == nil {
                HStack(spacing: 8) {
                    ProgressView().controlSize(.small)
                    Text(LoxisL10n.tr("health.ecg.loading_recording"))
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
            }
            if summary.source == "fileImport" {
                Label(LoxisL10n.tr("health.import.fileSource"), systemImage: "doc")
                    .font(.subheadline).foregroundStyle(.secondary)
                Text(LoxisL10n.tr("health.import.processing")).font(.footnote).foregroundStyle(.secondary)
            } else if summary.source == "googleHealth" {
                Label(LoxisL10n.tr("health.google.source"), systemImage: "icloud")
                    .font(.subheadline).foregroundStyle(.secondary)
            } else {
                signalQualityDetails
            }
        }
        .healthCard()
    }

    private var signalQualityDetails: some View {
        let grade = summary.ecgSignalQuality
        let caution = grade == .fair || grade == .poor
        return VStack(alignment: .leading, spacing: 3) {
            Label(summary.ecgSignalQualityText,
                  systemImage: caution ? "exclamationmark.triangle.fill" : "waveform.path.ecg")
                .font(.subheadline.weight(.medium))
                .foregroundStyle(caution ? Color.orange : Color.secondary)
            if let percent = summary.ecgReportableBadSqiText {
                Text(LoxisL10n.tr("health.ecg.quality.bad_windows", percent))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            } else if summary.ecgBadSqiPct == 0 {
                Text(LoxisL10n.tr("health.ecg.quality.artifact_fraction_unavailable"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
    }

    @ViewBuilder
    private func metricsItems(_ trace: ECGTrace) -> some View {
        if trace.fromFileImport, let estimate = fileRhythm?.meanBPM {
            metricColumn(title: LoxisL10n.tr("health.import.ecgEstimatedBpm"),
                         value: estimate.formatted(.number.precision(.fractionLength(0))),
                         unit: "bpm")
        }
        if let bpm = trace.bpm {
            metricColumn(
                title: LoxisL10n.tr("health.feature.heart_rate"),
                value: bpm.formatted(.number.precision(.fractionLength(0))),
                unit: "bpm"
            )
        }
        metricColumn(
            title: LoxisL10n.tr("health.workout.duration"),
            value: trace.duration.formatted(.number.precision(.fractionLength(1))),
            unit: "s"
        )
        metricColumn(
            title: LoxisL10n.tr("health.ecg.sample_rate"),
            value: trace.rate.formatted(.number.precision(.fractionLength(0...2))),
            unit: "Hz"
        )
    }

    private func metricColumn(title: String, value: String, unit: String) -> some View {
        VStack(alignment: .leading, spacing: 3) {
            Text(title)
                .font(.caption.weight(.medium))
                .foregroundStyle(.secondary)
            HStack(alignment: .firstTextBaseline, spacing: 3) {
                Text(value)
                    .font(.title3.weight(.semibold))
                    .monospacedDigit()
                    .foregroundStyle(.primary)
                Text(HealthVitalFormat.unit(unit))
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.secondary)
            }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .accessibilityElement(children: .combine)
    }

    private var waveformCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            let layout = dynamicTypeSize.isAccessibilitySize
                ? AnyLayout(VStackLayout(alignment: .leading, spacing: 8))
                : AnyLayout(HStackLayout(spacing: 12))
            layout {
                Text(LoxisL10n.tr("health.ecg.waveform"))
                    .font(.headline)
                if !dynamicTypeSize.isAccessibilitySize { Spacer() }
                if trace != nil {
                    Picker(LoxisL10n.tr("health.ecg.zoom"), selection: $zoom) {
                        Text("1×").tag(1)
                        Text("2×").tag(2)
                        Text("4×").tag(4)
                    }
                    .pickerStyle(.segmented)
                    .fixedSize(horizontal: true, vertical: false)
                    .accessibilityLabel(LoxisL10n.tr("health.ecg.waveform_zoom"))
                }
            }
            if let trace {
                waveform(trace)
                if let processing = trace.processingDescription {
                    Text(processing)
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                HStack(spacing: 6) {
                    Image(systemName: "ruler")
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                    Text(LoxisL10n.tr("health.feature.ecg_grid_help"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
            } else if error == nil {
                VStack(spacing: 10) {
                    ProgressView()
                    Text(LoxisL10n.tr("health.ecg.loading_waveform"))
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
                .frame(maxWidth: .infinity, minHeight: 150)
            } else {
                Label(LoxisL10n.tr("health.ecg.waveform_unavailable"), systemImage: "waveform.path.ecg")
                    .font(.subheadline)
                    .foregroundStyle(.secondary)
                    .frame(maxWidth: .infinity, minHeight: 120)
            }
        }
        .healthCard()
    }

    private func waveform(_ trace: ECGTrace) -> some View {
        let count = Int(ceil(trace.duration / 10))
        let index = min(strip, count - 1)
        let start = Double(index * 10)
        let end = min(start + 10, trace.duration)
        return VStack(spacing: 8) {
            HStack {
                Button { strip -= 1 } label: { Image(systemName: "chevron.left").frame(width: 44, height: 44) }
                    .disabled(index == 0)
                    .accessibilityLabel(LoxisL10n.tr("health.feature.previous_strip"))
                Spacer()
                VStack(spacing: 2) {
                    Text(LoxisL10n.tr("health.feature.strip_position", (index + 1).formatted(), count.formatted())).font(.caption.weight(.semibold)).foregroundStyle(.secondary)
                    Text("\(Int(start))–\(end.formatted(.number.precision(.fractionLength(0...2)))) \(HealthVitalFormat.unit("s"))")
                        .font(.subheadline.monospacedDigit())
                }
                .accessibilityElement(children: .combine)
                Spacer()
                Button { strip += 1 } label: { Image(systemName: "chevron.right").frame(width: 44, height: 44) }
                    .disabled(index + 1 == count)
                    .accessibilityLabel(LoxisL10n.tr("health.feature.next_strip"))
            }
            GeometryReader { geometry in
                let width = max(1, geometry.size.width) * CGFloat(zoom)
                ScrollView(.horizontal, showsIndicators: zoom > 1) {
                    VStack(alignment: .leading, spacing: 3) {
                        // Even a short final strip uses the same 10-second paper scale.
                        ECGPaper(trace: trace, start: start, seconds: 10)
                            .frame(width: width, height: 148)
                        ZStack(alignment: .topLeading) {
                            ForEach(0...Int(floor(end - start)), id: \.self) { second in
                                if zoom > 1 || second.isMultiple(of: 2) {
                                    Text("\(Int(start) + second) \(HealthVitalFormat.unit("s"))")
                                        .font(.caption2.monospacedDigit()).foregroundStyle(.secondary)
                                        .fixedSize()
                                        .position(x: min(max(CGFloat(second) / 10 * width, 14), width - 14), y: 9)
                                }
                            }
                        }
                        .frame(width: width, height: 18)
                        .accessibilityHidden(true)
                    }
                }
                .id(index)
                .clipShape(RoundedRectangle(cornerRadius: 8, style: .continuous))
            }
            .frame(height: 178)
            if zoom > 1 {
                Text(LoxisL10n.tr("health.feature.swipe_strip"))
                    .font(.caption).foregroundStyle(.secondary)
            }
        }
    }

    @ViewBuilder
    private var actionButtons: some View {
        #if compiler(>=6.2)
        if #available(iOS 26, *) {
            GlassEffectContainer(spacing: 10) {
                VStack(spacing: 12) {
                    primaryActionButton
                        .buttonStyle(.glassProminent)
                        .buttonBorderShape(.capsule)
                        .controlSize(.large)
                        .tint(.blue)
                    deleteActionButton
                        .buttonStyle(.glass)
                        .buttonBorderShape(.capsule)
                        .controlSize(.large)
                        .tint(.red)
                }
            }
        } else {
            fallbackActionButtons
        }
        #else
        fallbackActionButtons
        #endif
    }

    private var fallbackActionButtons: some View {
        VStack(spacing: 12) {
            primaryActionButton
                .buttonStyle(.borderedProminent)
                .buttonBorderShape(.capsule)
                .controlSize(.large)
                .tint(.blue)
            deleteActionButton
                .buttonStyle(.bordered)
                .buttonBorderShape(.capsule)
                .controlSize(.large)
                .tint(.red)
        }
    }

    private var primaryActionButton: some View {
        Button { preparePDF() } label: {
            HStack(spacing: 8) {
                if pdfFlow.pending != nil {
                    ProgressView().controlSize(.small)
                } else {
                    Image(systemName: "square.and.arrow.up")
                }
                Text(LoxisL10n.tr(pdfFlow.pending != nil ? "health.ecg.preparing_pdf" : "health.ecg.share_pdf"))
            }
            .font(.headline)
            .frame(maxWidth: .infinity)
        }
        .disabled(trace == nil || busy || pdfFlow.pending != nil || pdfFlow.ready != nil)
        .popover(item: shareBinding(forPad: true), attachmentAnchor: .rect(.bounds), arrowEdge: .bottom, content: shareChooser)
    }

    private func shareBinding(forPad: Bool) -> Binding<ECGPDFExport?> {
        Binding(
            get: { (UIDevice.current.userInterfaceIdiom == .pad) == forPad ? pdfFlow.ready : nil },
            set: { value in
                if value == nil && (UIDevice.current.userInterfaceIdiom == .pad) == forPad { cancelExport() }
            }
        )
    }

    private func shareChooser(_ export: ECGPDFExport) -> some View {
        ECGPDFShareSheet(export: export) {
            // A late dismissal must not cancel a subsequent share request.
            if pdfFlow.ready?.id == export.id { cancelExport() }
        }
    }

    private var deleteActionButton: some View {
        Button(role: .destructive) { confirmDelete = true } label: {
            Label(LoxisL10n.tr("health.ecg.delete_recording"), systemImage: "trash")
                .font(.headline)
                .foregroundStyle(.red)
                .frame(maxWidth: .infinity)
        }
        .disabled(busy || pdfFlow.pending != nil || pdfFlow.ready != nil)
    }

    private func cancelExport() {
        pdfFlow.cancel()
    }

    private func preparePDF() {
        guard trace != nil, !busy,
              !protectedDataLocked, accountVisible, accountStillVerified() else { return }
        let id = summary.id, owner = expectedGoogleNamespace, google = isGoogle
        let revision = HealthPhoneSync.shared.dashboardAuthorization
        let permitted: @MainActor () -> Bool = {
            UIApplication.shared.isProtectedDataAvailable &&
            HealthPhoneSync.shared.isProtectedHealthDataAvailable &&
            HealthPhoneSync.shared.dashboardAuthorization == revision &&
            (!google || GoogleHealthSettingsModel.shared.isCurrentNamespace(owner))
        }
        guard permitted(), let request = pdfFlow.begin() else { return }
        error = nil
        Task {
            do {
                let data = try await Task.detached(priority: .userInitiated) {
                    guard let record = try HealthPhoneSync.shared.record(id: id),
                          permitsECGSource(record, googleNamespace: owner) else { throw CocoaError(.fileNoSuchFile) }
                    return try ECGWellnessPDF.make(record: record)
                }.value
                pdfFlow.finish(request, bytes: data, authorized: permitted)
            } catch {
                guard pdfFlow.pending == request else { return }
                cancelExport()
                if !protectedDataLocked, permitted() { self.error = LoxisL10n.tr("health.ecg.export_failure") }
            }
        }
    }

    private func deleteRecording() {
        guard accountVisible, accountStillVerified() else { return }
        busy = true
        let id = summary.id
        Task {
            defer { busy = false }
            do {
                try await Task.detached(priority: .userInitiated) {
                    try HealthPhoneSync.shared.deleteRecord(id: id)
                }.value
                cancelExport()
                trace = nil
                onDelete?()
                dismiss()
            } catch {
                self.error = LoxisL10n.tr("health.ecg.delete_failure")
            }
        }
    }
}
