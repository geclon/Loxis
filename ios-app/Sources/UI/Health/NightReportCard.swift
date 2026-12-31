import SwiftUI

struct NightReportCard: View {
    let report: SleepNightReport
    private func time(_ date: Date?) -> String {
        date.map { SleepFormat.time($0) } ?? "—"
    }
    private func onset(_ timing: SleepBoundaries?) -> String {
        if let date = timing?.onset { return time(date) }
        if let date = timing?.asleepBy { return LoxisL10n.tr("health.feature.asleep_by", time(date)) }
        return "—"
    }
    var body: some View {
        let timing = report.v4 ?? report.estimatedTiming
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Label(LoxisL10n.tr("health.feature.sleep_timing"), systemImage: "moon.stars.fill").font(.headline)
                Spacer()
                if let modelLabel = report.modelLabel {
                    Text(modelLabel).font(.caption.bold()).foregroundStyle(.secondary)
                }
            }
            HStack {
                column(LoxisL10n.tr("health.feature.fell_asleep"), onset(timing))
                column(LoxisL10n.tr("health.feature.final_wake"), time(timing?.finalWake))
            }
            if let minutes = report.v4?.latency {
                LabeledContent(LoxisL10n.tr("health.feature.time_to_sleep"), value: LoxisL10n.tr("health.sleep.ui.minutes", Int(minutes.rounded()).formatted()))
            }
            if report.completion == .recovered {
                Text(LoxisL10n.tr("health.score.recovered"))
                    .font(.caption).foregroundStyle(.secondary)
            }
            if report.v4 == nil {
                Text(LoxisL10n.tr(report.estimatedTiming == nil
                    ? "health.sleep.diagnostic.comparison_timing_coverage" : "health.feature.stage_timing"))
                    .font(.caption).foregroundStyle(.secondary)
            }
            Text(LoxisL10n.tr("health.feature.timing_explanation"))
                .font(.caption).foregroundStyle(.secondary)
            if report.multiple { Text(LoxisL10n.tr("health.feature.longest_session")).font(.caption) }
            Divider()
            Label(LoxisL10n.tr("health.sleep.diagnostic.timeline"), systemImage: "waveform.path.ecg").font(.headline)
            if report.pre > 0 {
                Text(LoxisL10n.tr("health.feature.pre_sleep_motion", (report.pre / 2).formatted()))
                    .font(.caption).foregroundStyle(.secondary)
            }
            signal(LoxisL10n.tr("health.feature.motion"), bit: 1, color: .blue)
            signal(LoxisL10n.tr("health.sleep.signal.hr_short"), bit: 2, color: .pink)
            signal("IBI", bit: 4, color: .teal)
            if let a = report.stats["batteryStart"], let b = report.stats["batteryEnd"] {
                Divider()
                Label(LoxisL10n.tr("health.feature.watch_battery"), systemImage: "battery.75percent").font(.headline)
                LabeledContent(LoxisL10n.tr("health.feature.active_recording"), value: "\(Int(a))% → \(Int(b))%")
                if report.stats["charged"] == 1 || a < b {
                    Text(LoxisL10n.tr("health.feature.charging_no_rate")).font(.caption)
                } else if report.duration > 0 {
                    LabeledContent(LoxisL10n.tr("health.feature.watch_use"), value: LoxisL10n.tr("health.sleep.ui.per_hour", ((a - b) / report.duration / 100).formatted(.percent.precision(.fractionLength(1)))))
                }
                if let ms = report.stats["lockMs"] {
                    LabeledContent(LoxisL10n.tr("health.feature.sleep_wake_lock"), value: LoxisL10n.tr("health.sleep.ui.minutes", (ms / 60_000).formatted(.number.precision(.fractionLength(1)))))
                }
                if let hz = report.stats["motionHz"], let ms = report.stats["batchMs"] {
                    LabeledContent(LoxisL10n.tr("health.feature.motion_request"), value: LoxisL10n.tr("health.sleep.ui.motion_batch", Int(hz).formatted(), Int(ms / 1000).formatted()))
                }
                if let lost = report.stats["lateIbi"] {
                    LabeledContent(LoxisL10n.tr("health.feature.late_intervals"), value: "\(Int(lost))")
                }
            }
        }
        .font(.subheadline.monospacedDigit())
        .padding(16)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 20, style: .continuous))
    }
    private func column(_ label: String, _ value: String) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(label).font(.caption).foregroundStyle(.secondary)
            Text(value).font(.title3.bold()).minimumScaleFactor(0.7).lineLimit(1)
        }.frame(maxWidth: .infinity, alignment: .leading)
    }
    private func signal(_ title: String, bit: UInt8, color: Color) -> some View {
        let flags = report.signals
        let eligible = flags.dropFirst(bit == 1 ? 0 : report.pre)
        let good = eligible.filter { $0 & bit != 0 }.count
        let percent = Int((100 * Double(good) / Double(max(1, eligible.count))).rounded())
        return HStack {
            Text(title)
                .lineLimit(1)
                .fixedSize(horizontal: true, vertical: false)
                .frame(minWidth: 68, alignment: .leading)
            Canvas { context, size in
                let width = size.width / CGFloat(max(1, flags.count))
                for i in flags.indices where flags[i] & bit != 0 {
                    let rect = CGRect(x: CGFloat(i) * width, y: 0, width: max(width, 0.5), height: size.height)
                    context.fill(Path(rect), with: .color(color))
                }
            }
            .frame(height: 12)
            .background(Color.secondary.opacity(0.12))
            .clipShape(Capsule())
            Text("\(percent)%")
                .lineLimit(1)
                .fixedSize(horizontal: true, vertical: false)
                .frame(minWidth: 44, alignment: .trailing)
        }.accessibilityElement(children: .combine)
    }
}


/// Always visible for V2, including a rejected or not-yet-hydrated session.
struct SleepDiagnosticsCard: View {
    let diagnostics: [SleepV2SessionDiagnostic]

    private func text(_ key: String) -> String { LoxisL10n.tr("health.sleep.diagnostic." + key) }
    private func count(_ value: Int?) -> String { value.map { String($0) } ?? text("unknown") }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Label(text("title"), systemImage: "waveform.path.ecg").font(.headline)
            Text(text("epoch_note")).font(.caption).foregroundStyle(.secondary)
            ForEach(Array(diagnostics.enumerated()), id: \.offset) { index, item in
                if index > 0 { Divider() }
                if diagnostics.count > 1 { Text(text("session") + " " + String(index + 1)).font(.subheadline.bold()) }
                LabeledContent(text("completion"), value: text("completion." + item.completion.rawValue))
                LabeledContent(text("expected"), value: count(item.expectedEpochs))
                LabeledContent(text("received"), value: count(item.receivedEpochs))
                LabeledContent(text("valid"), value: count(item.validEpochs))
                LabeledContent(text("motion"), value: count(item.motionEpochs))
                LabeledContent(text("ibi"), value: count(item.ibiEpochs))
                LabeledContent(text("joint"), value: count(item.jointEpochs))
                LabeledContent(text("longest_gap"), value: count(item.longestJointGap))
                Text(text("reason." + item.reason.rawValue))
                    .font(.footnote.weight(.medium)).foregroundStyle(.secondary)
                if item.includedInVisibleChart == false {
                    Text(text("not_plotted")).font(.caption).foregroundStyle(.secondary)
                }
            }
        }
        .font(.subheadline.monospacedDigit())
        .padding(16)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 20, style: .continuous))
    }
}
