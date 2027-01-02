import Foundation
import SwiftUI
import UIKit

@MainActor
struct HealthSleepDetailView: View {
    @ObservedObject var host: HealthSnapshotHost
    let requestedSessionID: String?

    @State private var selectedSessionID: String?
    @State private var selectedEnd: Date?
    @State private var acceptedInitialSelection = false
    @State private var showDetails = false

    var body: some View {
        Group {
            if let snapshot = host.snapshot, host.state == .loaded {
                let dashboard = snapshot.dashboard
                let nights = snapshot.sleepNights
                if let index = nightIndex(in: nights) {
                    SleepNightContent(dashboard: dashboard,
                                      nights: nights, currentIndex: index,
                                      metrics: .init(night: nights[index], statistics: snapshot.sleepStatistics[index], dashboard: dashboard, isLatest: index == nights.count - 1),
                                      showDetails: $showDetails) { night in
                        selectedSessionID = night.scoreAssessment.sessionID
                        selectedEnd = night.end
                        showDetails = false
                    }
                } else if !dashboard.unconfirmedRecordings.isEmpty {
                    ScrollView {
                        VStack(alignment: .leading, spacing: 12) {
                            ForEach(dashboard.unconfirmedRecordings.reversed()) { recording in
                                HealthUnconfirmedRecordingCard(recording: recording)
                            }
                        }.padding(16)
                    }
                } else if snapshot.records.contains(where: { $0.source == "appleHealthImport" && $0.kind == "externalSleepStageV1" }) {
                    ScrollView {
                        if !dashboard.naps.isEmpty { SleepNapsSection(naps: dashboard.naps) }
                        NavigationLink(LoxisL10n.tr("health.import.apple.sleep")) {
                            ImportedSleepSourcesView(host: host)
                        }
                    }.padding(16)
                } else if !dashboard.naps.isEmpty {
                    ScrollView {
                        SleepNapsSection(naps: dashboard.naps)
                            .padding(16)
                    }
                } else {
                    placeholder
                }
            } else {
                placeholder
            }
        }
        .background(Color(uiColor: .systemGroupedBackground).ignoresSafeArea())
        .navigationTitle(LoxisL10n.tr("health.feature.sleep"))
        .navigationBarTitleDisplayMode(.inline)
        .softTopScrollEdge()
        .privacySensitive()
        .onAppear {
            guard !acceptedInitialSelection else { return }
            acceptedInitialSelection = true
            if let requestedSessionID { host.requestSleepSelection(requestedSessionID) }
            selectedSessionID = host.takeRequestedSleepSelection()
            rememberInitialNight()
        }
        .onChange(of: host.snapshot?.analysisID) { _ in rememberInitialNight() }
        .onChange(of: host.privacyGeneration) { _ in
            showDetails = false
            selectedSessionID = nil
            selectedEnd = nil
        }
        .onChange(of: host.state) { state in
            if state != .loaded { showDetails = false }
        }
    }

    private var placeholder: some View {
        HealthSnapshotPlaceholder(state: host.sleepPlaceholderState, emptyKey: host.sleepEmptyKey) {
            host.requestRefresh(retry: true)
        }
    }

    private func rememberInitialNight() {
        guard acceptedInitialSelection, selectedEnd == nil, let snapshot = host.snapshot else { return }
        let nights = snapshot.sleepNights
        if let index = nightIndex(in: nights) {
            selectedEnd = nights[index].end
            if selectedSessionID == nil { selectedSessionID = nights[index].scoreAssessment.sessionID }
        }
    }

    private func nightIndex(in nights: [HealthNightSummary]) -> Int? {
        if let selectedSessionID,
           let index = nights.lastIndex(where: { $0.scoreAssessment.sessionID == selectedSessionID }) {
            return index
        }
        if let selectedEnd, let index = nights.lastIndex(where: { $0.end == selectedEnd }) {
            return index
        }
        return nights.indices.last
    }
}

@MainActor
struct HealthUnconfirmedRecordingCard: View {
    let recording: HealthUnconfirmedRecording
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Label(LoxisL10n.tr("health.sleep.ui.unconfirmed_recording"), systemImage: "moon.zzz")
                .font(.headline)
            Text(recording.end.formatted(date: .abbreviated, time: .omitted))
                .font(.subheadline).foregroundStyle(.secondary)
            LabeledContent(LoxisL10n.tr("health.sleep.ui.recording_duration"), value: SleepFormat.duration(recording.durationMinutes))
            Text("\(recording.start.formatted(date: .omitted, time: .shortened)) – \(recording.end.formatted(date: .omitted, time: .shortened))")
                .font(.subheadline).monospacedDigit().foregroundStyle(.secondary)
            if let estimate = recording.estimatedStages {
                Divider()
                LabeledContent(LoxisL10n.tr("health.sleep.ui.classified_asleep"), value: SleepFormat.duration(estimate.asleep))
                LabeledContent(LoxisL10n.tr("health.feature.deep_sleep"), value: SleepFormat.duration(estimate.deep))
                LabeledContent("REM", value: SleepFormat.duration(estimate.rem))
                LabeledContent(LoxisL10n.tr("health.feature.core_sleep"), value: SleepFormat.duration(estimate.core))
                LabeledContent(LoxisL10n.tr("health.feature.awake"), value: SleepFormat.duration(estimate.awake))
                LabeledContent(LoxisL10n.tr("health.sleep.ui.stage_coverage"),
                               value: estimate.coverage.formatted(.percent.precision(.fractionLength(0))))
            }
            Text(LoxisL10n.tr("health.score.sleep_reason.missingCompletion"))
                .font(.caption).foregroundStyle(.secondary)
            Text(LoxisL10n.tr("health.energy.recording_note"))
                .font(.caption).foregroundStyle(.secondary)
        }
        .healthCard()
    }
}

@MainActor
private struct SleepNightContent: View {
    let dashboard: HealthDashboardSummary
    let nights: [HealthNightSummary]
    let currentIndex: Int
    let metrics: SleepNightMetrics
    @Binding var showDetails: Bool
    let selectNight: (HealthNightSummary) -> Void

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency

    private var currentNight: HealthNightSummary { nights[currentIndex] }
    private var isLatestNight: Bool { currentIndex == nights.count - 1 }
    private var hasSeparateRecordings: Bool {
        currentNight.scoreAssessment.reason == .multipleSessions && !currentNight.displaysIsolatedRecording
    }
    private var selectedDayNaps: [HealthNapSummary] {
        dashboard.naps.filter { Calendar.current.isDate($0.start, inSameDayAs: currentNight.end) }
    }

    private var dateLabel: String {
        let end = currentNight.end
        if Calendar.current.isDateInToday(end) { return LoxisL10n.tr("health.sleep.ui.today") }
        if Calendar.current.isDateInYesterday(end) { return LoxisL10n.tr("health.sleep.ui.yesterday") }
        return SleepFormat.date(end, style: .init(date: .abbreviated, time: .omitted))
    }

    var body: some View {
        ScrollView {
            LazyVStack(alignment: .leading, spacing: WorkspaceStyle.gap) {
                if isLatestNight {
                    ForEach(dashboard.unconfirmedRecordings.filter { $0.end >= Calendar.current.startOfDay(for: currentNight.end) }.reversed()) { recording in
                        HealthUnconfirmedRecordingCard(recording: recording)
                    }
                }
                dateSwitcher
                    .frame(maxWidth: .infinity)
                heroCard
                if !selectedDayNaps.isEmpty {
                    SleepNapsSection(naps: selectedDayNaps)
                }
                stagesSection
                Text(LoxisL10n.tr(currentNight.displaysIsolatedRecording
                    ? "health.sleep.ui.summary_recorded_explanation"
                    : "health.sleep.ui.summary_explanation"))
                    .font(.caption)
                    .foregroundStyle(.secondary)
                    .padding(.horizontal, 4)
                    .fixedSize(horizontal: false, vertical: true)
                Text(LoxisL10n.tr("health.feature.sleep_wellness"))
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .padding(.horizontal, 4)
                    .padding(.bottom, 8)
            }
            .padding(.horizontal, WorkspaceStyle.inset)
            .padding(.top, WorkspaceStyle.gap)
            .padding(.bottom, 24)
        }
        .background(Color(uiColor: .systemGroupedBackground).ignoresSafeArea())
        .softTopScrollEdge()
        .sheet(isPresented: $showDetails) {
            SleepOvernightDetailsSheet(
                dashboard: dashboard,
                night: currentNight,
                metrics: metrics,
                isLatest: isLatestNight
            )
            .presentationDetents([.medium, .large])
            .presentationDragIndicator(.visible)
        }
    }

    // MARK: - Top Date Switcher

    @ViewBuilder
    private var dateSwitcher: some View {
        #if compiler(>=6.2)
        if #available(iOS 26, *), !reduceTransparency {
            GlassEffectContainer(spacing: 10) {
                HStack(spacing: 10) {
                    chevronButton(systemName: "chevron.backward", label: LoxisL10n.tr("health.sleep.ui.previous_night"), disabled: currentIndex <= 0) {
                        stepNight(-1)
                    }
                    .glassEffect(.regular.interactive(currentIndex > 0), in: .circle)

                    datePill
                        .glassEffect(.regular, in: .capsule)

                    chevronButton(systemName: "chevron.forward", label: LoxisL10n.tr("health.sleep.ui.next_night"), disabled: currentIndex >= nights.count - 1) {
                        stepNight(1)
                    }
                    .glassEffect(.regular.interactive(currentIndex < nights.count - 1), in: .circle)
                }
            }
        } else {
            fallbackDateSwitcher
        }
        #else
        fallbackDateSwitcher
        #endif
    }

    private var fallbackDateSwitcher: some View {
        HStack(spacing: 10) {
            chevronButton(systemName: "chevron.backward", label: LoxisL10n.tr("health.sleep.ui.previous_night"), disabled: currentIndex <= 0) {
                stepNight(-1)
            }
            .frame(width: 44, height: 44)
            .background(dateMaterial, in: Circle())
            .overlay(Circle().strokeBorder(Color.primary.opacity(0.08), lineWidth: 0.75))

            datePill
                .background(dateMaterial, in: Capsule())
                .overlay(Capsule().strokeBorder(Color.primary.opacity(0.08), lineWidth: 0.75))

            chevronButton(systemName: "chevron.forward", label: LoxisL10n.tr("health.sleep.ui.next_night"), disabled: currentIndex >= nights.count - 1) {
                stepNight(1)
            }
            .frame(width: 44, height: 44)
            .background(dateMaterial, in: Circle())
            .overlay(Circle().strokeBorder(Color.primary.opacity(0.08), lineWidth: 0.75))
        }
    }

    // Size to content, not the screen: the arrows stay with the selected night.
    // The text can wrap and grow vertically at accessibility sizes.
    private var datePill: some View {
        Text(dateLabel)
            .font(.subheadline.weight(.semibold))
            .multilineTextAlignment(.center)
            .fixedSize(horizontal: false, vertical: true)
            .padding(.horizontal, 16)
            .padding(.vertical, 8)
            .frame(minWidth: 124)
            .accessibilityAddTraits(.isHeader)
    }

    private var dateMaterial: AnyShapeStyle {
        reduceTransparency
            ? AnyShapeStyle(Color(uiColor: .secondarySystemGroupedBackground))
            : AnyShapeStyle(Material.ultraThin)
    }

    private func chevronButton(systemName: String, label: String, disabled: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: systemName)
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(disabled ? Color.secondary.opacity(0.4) : Color.primary)
                .frame(width: 44, height: 44)
                .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .disabled(disabled)
        .accessibilityLabel(label)
    }

    private func stepNight(_ delta: Int) {
        let next = min(max(0, currentIndex + delta), max(0, nights.count - 1))
        guard next != currentIndex else { return }
        if reduceMotion {
            selectNight(nights[next])
        } else {
            withAnimation(.spring(response: 0.32, dampingFraction: 0.86)) {
                selectNight(nights[next])
            }
        }
    }

    // MARK: - Hero Summary

    private var heroCard: some View {
        let m = metrics
        let shape = RoundedRectangle(cornerRadius: WorkspaceStyle.radius, style: .continuous)
        return VStack(alignment: .leading, spacing: 16) {
            HStack(alignment: .center, spacing: 16) {
                VStack(alignment: .leading, spacing: 6) {
                    Text(m.headlineTitle)
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.secondary)
                        .textCase(.uppercase)
                    HStack(alignment: .firstTextBaseline, spacing: 6) {
                        Text(m.headlineValue)
                            .font(.largeTitle.weight(.bold))
                            .monospacedDigit()
                            .foregroundStyle(.primary)
                        if let unit = m.headlineUnit {
                            Text(unit)
                                .font(.title3.weight(.semibold))
                                .foregroundStyle(.secondary)
                        }
                    }
                    HStack(spacing: 8) {
                        statusPill(m.headlineBadge.text, tint: m.headlineBadge.tint)
                        if m.isProvisionalReadiness {
                            Text(LoxisL10n.tr("health.sleep.ui.baseline_progress", min(7, dashboard.baselineNights).formatted()))
                                .font(.caption2.weight(.medium))
                                .foregroundStyle(.secondary)
                        }
                    }
                }
                Spacer(minLength: 8)
                heroRing(progress: m.headlineProgress, tint: m.headlineBadge.tint)
            }

            Divider()
                .opacity(0.6)

            VStack(alignment: .leading, spacing: 10) {
                LabeledContent(LoxisL10n.tr("health.sleep.ui.time_asleep"),
                               value: m.asleepMinutes > 0 ? SleepFormat.duration(m.asleepMinutes) : "–")
                    .font(.subheadline.weight(.semibold))
                    .monospacedDigit()
                if !hasSeparateRecordings {
                    LabeledContent(LoxisL10n.tr(currentNight.displaysIsolatedRecording
                        ? "health.sleep.ui.recording_duration" : "health.sleep.ui.time_in_bed"),
                                   value: SleepFormat.duration(m.inBedMinutes))
                        .font(.subheadline)
                        .monospacedDigit()
                    Text("\(SleepFormat.time(m.startDate)) – \(SleepFormat.time(m.endDate))")
                        .font(.caption.monospacedDigit())
                        .foregroundStyle(.secondary)
                    if m.headlineUnit != "%" {
                        LabeledContent(LoxisL10n.tr(currentNight.displaysIsolatedRecording
                            ? "health.sleep.ui.recorded_efficiency" : "health.sleep.ui.efficiency"),
                                       value: currentNight.sleepEfficiencyPercent.map { $0.formatted(.number.precision(.fractionLength(0))) + "%" } ?? "–")
                            .font(.subheadline)
                            .monospacedDigit()
                    }
                }
                if currentNight.displaysIsolatedRecording {
                    Text(LoxisL10n.tr("health.sleep.ui.scoped_recording_note"))
                        .font(.caption2)
                        .foregroundStyle(.secondary)
                }
                if currentNight.sleepScore == nil, let observedEnd = currentNight.observedRecordingEnd {
                    LabeledContent(LoxisL10n.tr(observedEnd.source == .manual
                                               ? "health.sleep.ui.wake_manually_marked"
                                               : "health.sleep.ui.wake_signal_observed"),
                                   value: Calendar.current.isDate(observedEnd.date, inSameDayAs: currentNight.end)
                                       ? SleepFormat.time(observedEnd.date)
                                       : SleepFormat.date(observedEnd.date, style: .init(date: .abbreviated, time: .shortened)))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                if currentNight.sleepScore == nil && currentNight.displayedPartialSleepScore == nil {
                    LabeledContent(LoxisL10n.tr("health.score.sleep_title"),
                                   value: LoxisL10n.tr("health.score.unavailable"))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                    if let reason = currentNight.scoreAssessment.reason {
                        Text(LoxisL10n.tr("health.score.sleep_reason." + reason.rawValue))
                            .font(.caption2)
                            .foregroundStyle(.secondary)
                    }
                }
                if currentNight.sleepScore == nil, let estimate = currentNight.estimatedPrefixScore {
                    LabeledContent(LoxisL10n.tr("health.score.prefix.coverage"),
                                   value: estimate.coverage.formatted(.percent.precision(.fractionLength(0))))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                } else if currentNight.sleepScore == nil, let estimate = currentNight.recordedStageEstimate {
                    LabeledContent(LoxisL10n.tr("health.sleep.ui.stage_coverage"),
                                   value: estimate.coverage.formatted(.percent.precision(.fractionLength(0))))
                        .font(.caption)
                        .foregroundStyle(.secondary)
                }
                HStack {
                    Spacer(minLength: 0)
                    detailsButton
                }
            }
        }
        .padding(WorkspaceStyle.inset)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(WorkspaceStyle.surface, in: shape)
        .overlay(shape.strokeBorder(Color.primary.opacity(0.06), lineWidth: 0.75))
    }

    private func heroRing(progress: Double, tint: Color) -> some View {
        ZStack {
            Circle()
                .stroke(tint.opacity(0.16), lineWidth: 9)
            Circle()
                .trim(from: 0, to: CGFloat(min(max(progress, 0), 1)))
                .stroke(
                    AngularGradient(
                        colors: [.indigo, .cyan, tint],
                        center: .center,
                        startAngle: .degrees(0),
                        endAngle: .degrees(360)
                    ),
                    style: StrokeStyle(lineWidth: 9, lineCap: .round)
                )
                .rotationEffect(.degrees(-90))
                .animation(reduceMotion ? nil : .spring(response: 0.55, dampingFraction: 0.84), value: progress)
            Image(systemName: "moon.stars.fill")
                .font(.title2.weight(.semibold))
                .foregroundStyle(.indigo)
        }
        .frame(width: 82, height: 82)
        .accessibilityHidden(true)
    }

    @ViewBuilder
    private var detailsButton: some View {
        #if compiler(>=6.2)
        if #available(iOS 26, *), !reduceTransparency {
            Button(LoxisL10n.tr("health.sleep.ui.details")) { showDetails = true }
                .font(.caption.weight(.semibold))
                .buttonStyle(.glass)
                .buttonBorderShape(.capsule)
                .controlSize(.small)
        } else {
            fallbackDetailsButton
        }
        #else
        fallbackDetailsButton
        #endif
    }

    private var fallbackDetailsButton: some View {
        Button(LoxisL10n.tr("health.sleep.ui.details")) { showDetails = true }
            .font(.caption.weight(.semibold))
            .buttonStyle(.bordered)
            .buttonBorderShape(.capsule)
            .controlSize(.small)
            .tint(.indigo)
    }

    private func statusPill(_ text: String, tint: Color) -> some View {
        Text(text)
            .font(.caption2.weight(.semibold))
            .foregroundStyle(tint)
            .padding(.horizontal, 8)
            .padding(.vertical, 3)
            .background(tint.opacity(0.14), in: Capsule())
    }

    // MARK: - Sleep Stages Hypnogram

    private var stagesSection: some View {
        let shape = RoundedRectangle(cornerRadius: WorkspaceStyle.radius, style: .continuous)
        return VStack(alignment: .leading, spacing: 14) {
            HStack {
                Text(LoxisL10n.tr("health.sleep.ui.stages"))
                    .font(.headline)
                Spacer()
                Text(metrics.modelLabel)
                    .font(.caption2.weight(.medium))
                    .foregroundStyle(.secondary)
            }

            if currentNight.motionOnlyEstimate {
                VStack(alignment: .leading, spacing: 5) {
                    Label(LoxisL10n.tr("health.sleep.motion_only_badge"), systemImage: "figure.walk")
                        .font(.caption.weight(.semibold))
                        .padding(.horizontal, 8)
                        .padding(.vertical, 4)
                        .background(Color.secondary.opacity(0.10), in: Capsule())
                    Text(LoxisL10n.tr("health.sleep.motion_only_note"))
                        .font(.caption)
                }
                .foregroundStyle(.secondary)
            }

            if !currentNight.chartRuns.isEmpty {
                SleepHypnogramView(
                    runs: currentNight.chartRuns,
                    startDate: metrics.startDate,
                    endDate: metrics.endDate
                )
            }
            if currentNight.chartRuns.contains(where: { $0.stage != .unknown }) {
                SleepStageTotals(runs: currentNight.chartRuns,
                                 unobservedSeconds: hasSeparateRecordings ? 0 : currentNight.stageCoverage.unobservedSeconds)
            } else {
                VStack(spacing: 8) {
                    Image(systemName: "waveform.path")
                        .font(.title3)
                        .foregroundStyle(.secondary)
                    Text(currentNight.hasV2Capture
                         ? LoxisL10n.tr("health.sleep.diagnostic.no_stages")
                         : LoxisL10n.tr("health.sleep.ui.insufficient_paired"))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                }
                .frame(maxWidth: .infinity, minHeight: currentNight.chartRuns.isEmpty ? 120 : nil)
            }
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: shape)
        .overlay(shape.strokeBorder(Color.primary.opacity(0.06), lineWidth: 0.75))
    }

}

/// A number from a verified observed prefix is an explicitly incomplete
/// estimate. Never present it as the strict Sleep Score or as Readiness.
private struct ObservedPrefixScoreRows: View {
    let night: HealthNightSummary
    var includesTitle = true

    private func text(_ key: String) -> String { LoxisL10n.tr("health.score.prefix." + key) }
    private func stamp(_ date: Date) -> String { SleepFormat.date(date, style: .init(date: .abbreviated, time: .shortened)) }

    var body: some View {
        VStack(alignment: .leading, spacing: 7) {
            if includesTitle { Text(text("title")).font(.subheadline.bold()) }
            if let estimate = night.estimatedPrefixScore {
                LabeledContent(text("incomplete"), value: "\(estimate.value)/100")
                    .font(.subheadline.weight(.semibold))
                LabeledContent(text("observed_window"),
                               value: stamp(estimate.observedStart) + " – " + stamp(estimate.observedEnd))
                LabeledContent(text("expected_end"), value: stamp(estimate.expectedEnd))
                LabeledContent(text("coverage"), value: estimate.coverage.formatted(.percent.precision(.fractionLength(1...2))))
                LabeledContent(text("missing_tail"), value: LoxisL10n.tr("health.sleep.ui.seconds", (Double(estimate.missingTailMs) / 1000)
                     .formatted(.number.precision(.fractionLength(0...3)))))
                LabeledContent(LoxisL10n.tr("health.score.adapter"), value: estimate.version)
                Text(text("reason_ambiguous_drain")).font(.footnote).foregroundStyle(.secondary)
            } else if let estimate = night.recordedStageEstimate {
                LabeledContent(text("incomplete"), value: "\(estimate.value)/100")
                    .font(.subheadline.weight(.semibold))
                LabeledContent(LoxisL10n.tr("health.sleep.ui.recorded_coverage"),
                               value: SleepFormat.duration(estimate.observedMinutes))
                LabeledContent(LoxisL10n.tr("health.sleep.ui.stage_coverage"),
                               value: estimate.coverage.formatted(.percent.precision(.fractionLength(0))))
                Text(LoxisL10n.tr("health.score.recorded_stage.scope")).font(.footnote).foregroundStyle(.secondary)
            } else if let reason = night.estimatedPrefixReason {
                LabeledContent(text("incomplete"), value: LoxisL10n.tr("health.score.unavailable"))
                Text(text("reason." + reason.rawValue)).font(.footnote).foregroundStyle(.secondary)
            }
            Text(text("scope")).font(.caption).foregroundStyle(.secondary)
        }
    }
}

private struct SleepStageTotals: View {
    let runs: [HealthSleepStageWindow]
    let unobservedSeconds: Double

    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    private var columns: [GridItem] {
        Array(repeating: GridItem(.flexible(), spacing: 10, alignment: .topLeading),
              count: dynamicTypeSize.isAccessibilitySize ? 1 : 2)
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            LazyVGrid(columns: columns, alignment: .leading, spacing: 10) {
                total(.awake, LoxisL10n.tr("health.feature.awake"))
                total(.rem, LoxisL10n.tr("health.import.sleep.rem"))
                total(.light, LoxisL10n.tr("health.feature.core_sleep"))
                total(.deep, LoxisL10n.tr("health.feature.deep_sleep"))
            }
            // Missing time is not wake or any other inferred stage.
            if unobservedSeconds > 0 {
                LabeledContent(LoxisL10n.tr("health.sleep.ui.unobserved_time"),
                               value: SleepFormat.duration(unobservedSeconds / 60))
                    .font(.caption)
                    .foregroundStyle(.secondary)
            }
        }
    }

    private func total(_ stage: HealthSleepStage, _ title: String) -> some View {
        let seconds = runs.filter { $0.stage == stage }
            .reduce(0.0) { $0 + max(0, $1.end.timeIntervalSince($1.start)) }
        let tint = SleepStagePalette.color(for: stage)
        return VStack(alignment: .leading, spacing: 7) {
            HStack(alignment: .firstTextBaseline, spacing: 6) {
                Circle().fill(tint).frame(width: 8, height: 8)
                    .accessibilityHidden(true)
                Text(title)
                    .font(.caption.weight(.medium))
                    .foregroundStyle(.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            Text(SleepFormat.duration(seconds / 60))
                .font(.title3.weight(.semibold))
                .monospacedDigit()
                .fixedSize(horizontal: false, vertical: true)
        }
        .padding(12)
        .frame(maxWidth: .infinity, minHeight: 80, alignment: .topLeading)
        .background(tint.opacity(0.08), in: RoundedRectangle(cornerRadius: 14, style: .continuous))
        .accessibilityElement(children: .combine)
    }
}

// MARK: - Apple Health Stage Palette & Connected Hypnogram

private enum SleepStagePalette {
    static let awake = Color(red: 0.94, green: 0.56, blue: 0.44)
    static let rem = Color(red: 0.35, green: 0.78, blue: 0.98)
    static let core = Color(red: 0.22, green: 0.52, blue: 1.0)
    static let deep = Color(red: 0.34, green: 0.25, blue: 0.85)

    static func color(for stage: HealthSleepStage) -> Color {
        switch stage {
        case .awake: return awake
        case .rem: return rem
        case .light: return core
        case .deep: return deep
        case .unknown: return Color.secondary.opacity(0.28)
        }
    }

    static func rowIndex(for stage: HealthSleepStage) -> Int? {
        switch stage {
        case .awake: return 0
        case .rem: return 1
        case .light: return 2
        case .deep: return 3
        case .unknown: return nil
        }
    }
}

private struct SleepHypnogramView: View {
    let runs: [HealthSleepStageWindow]
    let startDate: Date
    let endDate: Date

    private let chartHeight: CGFloat = 152
    @ScaledMetric(relativeTo: .caption2) private var axisHeight: CGFloat = 22
    @Environment(\.calendar) private var calendar
    @Environment(\.timeZone) private var timeZone

    private var totalDuration: TimeInterval {
        endDate > startDate ? endDate.timeIntervalSince(startDate) : 1
    }

    private func timeTicks(in calendar: Calendar) -> [Date] {
        guard endDate > startDate,
              let minute = calendar.dateInterval(of: .minute, for: startDate)?.start else { return [startDate] }
        let minuteStep = totalDuration >= 7200 ? 60 : 30
        var date = minute
        var ticks = [Date]()
        while date <= endDate {
            let components = calendar.dateComponents([.hour, .minute], from: date)
            if date >= startDate, let hour = components.hour, let minute = components.minute,
               minute.isMultiple(of: minuteStep), totalDuration < 14_400 || hour.isMultiple(of: 2) {
                ticks.append(date)
            }
            date = date.addingTimeInterval(60)
        }
        return ticks.isEmpty ? [startDate, endDate] : ticks
    }

    var body: some View {
        var localCalendar = calendar
        localCalendar.timeZone = timeZone
        let ticks = timeTicks(in: localCalendar)
        let visibleRuns = runs.filter { $0.end > startDate && $0.start < endDate }.sorted { $0.start < $1.start }
        return Canvas { context, size in
            let width = size.width
            let height = chartHeight
            guard width > 0 else { return }

            let barHeight: CGFloat = 14
            let topInset: CGFloat = 12
            let bottomInset: CGFloat = 12
            let trackSpan = height - topInset - bottomInset - barHeight

            func yCenter(row: Int) -> CGFloat {
                topInset + barHeight / 2 + trackSpan * (CGFloat(row) / 3.0)
            }

            func xPos(_ date: Date) -> CGFloat {
                let fraction = date.timeIntervalSince(startDate) / totalDuration
                return CGFloat(min(max(fraction, 0), 1)) * width
            }

            func drawGap(from start: Date, to end: Date) {
                let x = xPos(start)
                let gapWidth = xPos(end) - x
                guard gapWidth > 0 else { return }
                let band = Path(CGRect(x: x, y: 0, width: gapWidth, height: height))
                var clipped = context
                clipped.clip(to: band)
                clipped.fill(band, with: .color(Color.secondary.opacity(0.07)))
                var hatching = Path()
                for top in stride(from: x, through: x + gapWidth + height, by: 7) {
                    hatching.move(to: CGPoint(x: top, y: 0))
                    hatching.addLine(to: CGPoint(x: top - height, y: height))
                }
                clipped.stroke(hatching, with: .color(Color.secondary.opacity(0.08)), lineWidth: 0.75)
            }

            var previousEnd: Date?
            for run in visibleRuns {
                if let previousEnd, run.start.timeIntervalSince(previousEnd) > 90 {
                    drawGap(from: previousEnd, to: run.start)
                }
                if run.stage == .unknown { drawGap(from: run.start, to: run.end) }
                previousEnd = max(previousEnd ?? run.end, run.end)
            }

            for row in 0...2 {
                let y = (yCenter(row: row) + yCenter(row: row + 1)) / 2
                var line = Path()
                line.move(to: CGPoint(x: 0, y: y))
                line.addLine(to: CGPoint(x: width, y: y))
                context.stroke(line, with: .color(Color.primary.opacity(0.07)), lineWidth: 0.75)
            }

            var lastLabelEnd: CGFloat = -4
            for tick in ticks {
                let x = xPos(tick)
                var guide = Path()
                guide.move(to: CGPoint(x: x, y: 0))
                guide.addLine(to: CGPoint(x: x, y: height))
                context.stroke(guide, with: .color(Color.primary.opacity(0.10)),
                               style: StrokeStyle(lineWidth: 0.75, dash: [3, 3]))

                let label = context.resolve(Text(SleepFormat.time(tick, timeZone: timeZone))
                    .font(.caption2.monospacedDigit())
                    .foregroundColor(.secondary))
                let halfWidth = label.measure(in: CGSize(width: width, height: axisHeight - 7)).width / 2
                let center = min(max(x, halfWidth), width - halfWidth)
                if center - halfWidth >= lastLabelEnd + 4 {
                    context.draw(label, at: CGPoint(x: center, y: height + 7), anchor: .top)
                    lastLabelEnd = center + halfWidth
                }
            }

            // Subtle vertical connectors between consecutive observed runs
            var previous: HealthSleepStageWindow?
            for run in visibleRuns {
                guard let row = SleepStagePalette.rowIndex(for: run.stage) else {
                    previous = nil
                    continue
                }
                if let prev = previous,
                   let prevRow = SleepStagePalette.rowIndex(for: prev.stage),
                   prevRow != row,
                   abs(run.start.timeIntervalSince(prev.end)) <= 60 {
                    let x = xPos(run.start)
                    let y1 = yCenter(row: prevRow)
                    let y2 = yCenter(row: row)
                    var connector = Path()
                    connector.move(to: CGPoint(x: x, y: y1))
                    connector.addLine(to: CGPoint(x: x, y: y2))
                    let gradient = Gradient(colors: [
                        SleepStagePalette.color(for: prev.stage).opacity(0.20),
                        SleepStagePalette.color(for: run.stage).opacity(0.20)
                    ])
                    context.stroke(
                        connector,
                        with: .linearGradient(
                            gradient,
                            startPoint: CGPoint(x: x, y: y1),
                            endPoint: CGPoint(x: x, y: y2)
                        ),
                        style: StrokeStyle(lineWidth: 1.25, lineCap: .round)
                    )
                }
                previous = run
            }

            for run in visibleRuns {
                guard let row = SleepStagePalette.rowIndex(for: run.stage) else { continue }
                let x0 = xPos(run.start)
                let blockWidth = min(width, max(2.2, xPos(run.end) - x0))
                let rect = CGRect(x: min(x0, width - blockWidth), y: yCenter(row: row) - barHeight / 2,
                                  width: blockWidth, height: barHeight)
                let block = Path(roundedRect: rect, cornerRadius: 3.5, style: .continuous)
                context.fill(block, with: .color(SleepStagePalette.color(for: run.stage)))
            }
        }
        .frame(height: chartHeight + axisHeight)
        .accessibilityLabel(LoxisL10n.tr("health.sleep.ui.hypnogram"))
    }
}

private struct SleepNapsSection: View {
    let naps: [HealthNapSummary]

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text(LoxisL10n.tr("health.sleep.naps"))
                .font(.headline)
                .accessibilityAddTraits(.isHeader)
            ForEach(naps.sorted { $0.start > $1.start }) { nap in
                VStack(alignment: .leading, spacing: 8) {
                    Text(SleepFormat.date(nap.start, style: .init(date: .abbreviated, time: .shortened)))
                        .font(.subheadline.weight(.semibold))
                    Text(LoxisL10n.tr("health.sleep.nap_duration", nap.durationMinutes.formatted()))
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                    if nap.hasStages, nap.stageWindows.contains(where: { $0.stage != .unknown }) {
                        SleepHypnogramView(runs: nap.stageWindows, startDate: nap.start, endDate: nap.end)
                        stageTotals(nap.stageWindows)
                    } else {
                        Text(LoxisL10n.tr("health.sleep.nap_stages_unavailable"))
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                }
            }
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: WorkspaceStyle.radius, style: .continuous))
    }

    private func stageTotals(_ windows: [HealthSleepStageWindow]) -> some View {
        VStack(spacing: 4) {
            ForEach(["awake", "light", "deep", "rem"], id: \.self) { stage in
                let seconds = windows.filter { $0.stage.rawValue == stage }
                    .reduce(0.0) { $0 + max(0, $1.end.timeIntervalSince($1.start)) }
                if seconds > 0 {
                    LabeledContent(LoxisL10n.tr("health.sleep.nap_stage." + stage),
                                   value: SleepFormat.duration(seconds / 60))
                        .font(.footnote)
                }
            }
        }
    }
}

// MARK: - Details Sheet (Granular Overnight Vitals)

private struct SleepOvernightDetailsSheet: View {
    let dashboard: HealthDashboardSummary
    let night: HealthNightSummary
    let metrics: SleepNightMetrics
    let isLatest: Bool

    @Environment(\.dismiss) private var dismiss

    var body: some View {
        NavigationStack {
            List {
                if isLatest {
                    Section(LoxisL10n.tr("health.score.legacy_readiness")) {
                        if let score = dashboard.readiness {
                            LabeledContent(dashboard.readinessIsProvisional ? LoxisL10n.tr("health.sleep.ui.provisional_score") : LoxisL10n.tr("health.sleep.ui.score"), value: "\(score) / 100")
                            Text(LoxisL10n.tr("health.sleep.ui.baseline_explanation"))
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        } else {
                            LabeledContent(LoxisL10n.tr("health.sleep.ui.score"), value: LoxisL10n.tr("health.energy.card.baseline"))
                        }
                        LabeledContent(LoxisL10n.tr("health.sleep.ui.baseline_nights"), value: "\(dashboard.baselineNights)")
                    }
                }

                Section(LoxisL10n.tr("health.score.sleep_title")) {
                    LabeledContent(LoxisL10n.tr("health.score.sleep_title"),
                        value: night.sleepScore.map { "\($0)/100" } ?? LoxisL10n.tr("health.score.unavailable"))
                    LabeledContent(LoxisL10n.tr("health.score.algorithm"), value: night.scoreAssessment.algorithmVersion)
                    LabeledContent(LoxisL10n.tr("health.score.model"), value: night.displayStageModelVersion ?? night.scoreAssessment.stageModelVersion ?? LoxisL10n.tr("health.score.unavailable"))
                    if let boundary = night.scoreAssessment.boundary {
                        LabeledContent(LoxisL10n.tr("health.score.adapter"), value: boundary.adapterVersion)
                        if boundary.hasUnobservedLeadIn {
                            Text(LoxisL10n.tr("health.score.grid_latency_scope"))
                                .font(.footnote).foregroundStyle(.secondary)
                        }
                    }
                    if night.scoreAssessment.expectedEpochs > 0 {
                        LabeledContent(LoxisL10n.tr("health.score.coverage"),
                            value: "\(night.scoreAssessment.observedEpochs) / \(night.scoreAssessment.expectedEpochs)")
                    }
                    if let reason = night.scoreAssessment.reason {
                        Text(LoxisL10n.tr("health.score.sleep_reason." + reason.rawValue))
                            .font(.footnote).foregroundStyle(.secondary)
                    }
                    if let parts = night.scoreAssessment.result?.breakdown {
                        LabeledContent(LoxisL10n.tr("health.score.factor.duration"), value: "\(parts.durationContribution)/34")
                        LabeledContent(LoxisL10n.tr("health.score.factor.deep"), value: "\(parts.deepContribution)/18")
                        LabeledContent(LoxisL10n.tr("health.score.factor.rem"), value: "\(parts.remContribution)/26")
                        LabeledContent(LoxisL10n.tr("health.score.factor.wake"), value: "\(parts.wakeContribution)/6")
                        LabeledContent(LoxisL10n.tr(night.scoreAssessment.boundary?.hasUnobservedLeadIn == true
                            ? "health.score.factor.grid_latency" : "health.score.factor.latency"), value: "\(parts.latencyContribution)/16")
                    }
                    if let legacy = night.legacySleepScore {
                        LabeledContent(LoxisL10n.tr("health.score.legacy_sleep"), value: "\(legacy)/100")
                    }
                    Text(LoxisL10n.tr("health.score.sleep_scope")).font(.footnote).foregroundStyle(.secondary)
                }
                if night.displayedPartialSleepScore != nil || night.estimatedPrefixReason != nil {
                    Section(LoxisL10n.tr("health.score.prefix.title")) {
                        ObservedPrefixScoreRows(night: night, includesTitle: false)
                    }
                }

                Section(LoxisL10n.tr("health.sleep.ui.factors")) {
                    ForEach(metrics.factors) { factor in
                        VStack(alignment: .leading, spacing: 4) {
                            LabeledContent(factor.title, value: factor.value)
                            Text(factor.status.text)
                                .font(.caption.weight(.medium))
                                .foregroundStyle(factor.status.tint)
                        }
                        .accessibilityElement(children: .combine)
                    }
                }

                Section(LoxisL10n.tr("health.sleep.ui.overnight_vitals")) {
                    metricRow(LoxisL10n.tr("health.sleep.ui.mean_oxygen"), night.meanSpO2, "%")
                    metricRow(LoxisL10n.tr("health.sleep.ui.minimum_oxygen"), night.minSpO2, "%")
                    metricRow(LoxisL10n.tr("health.sleep.ui.median_rmssd"), night.medianRMSSDMs, LoxisL10n.tr("health.sleep.ui.milliseconds"))
                    metricRow(LoxisL10n.tr("health.sleep.ui.median_sdnn"), night.medianSDNNMs, LoxisL10n.tr("health.sleep.ui.milliseconds"))
                    metricRow(LoxisL10n.tr("health.sleep.ui.minimum_hr"), night.minHR, LoxisL10n.tr("health.widget.bpm"))
                    metricRow(LoxisL10n.tr("health.sleep.ui.median_hr"), night.medianHR, LoxisL10n.tr("health.widget.bpm"))
                    metricRow(LoxisL10n.tr("health.sleep.ui.respiratory_rate"), night.meanRespiratoryRate, LoxisL10n.tr("health.sleep.ui.per_minute"))
                    metricRow(LoxisL10n.tr("health.sleep.ui.median_wrist_temp"), night.medianWristCelsius, "°C")
                    metricRow(LoxisL10n.tr("health.sleep.ui.temp_vs_baseline"), night.wristDeltaCelsius, "°C")
                }

                Section(LoxisL10n.tr("health.sleep.ui.session_coverage")) {
                    if let other = night.otherObservedRecording {
                        LabeledContent(LoxisL10n.tr("health.sleep.ui.other_recording"),
                                       value: "\(SleepFormat.time(other.start)) – \(SleepFormat.time(other.end))")
                    }
                    if night.scoreAssessment.reason != .multipleSessions || night.displaysIsolatedRecording {
                        LabeledContent(LoxisL10n.tr("health.sleep.ui.window"), value: "\(SleepFormat.time(metrics.startDate)) – \(SleepFormat.time(metrics.endDate))")
                        LabeledContent(LoxisL10n.tr("health.sleep.ui.stage_coverage"), value: night.stageCoverage.observedCoverage.formatted(.percent.precision(.fractionLength(2))))
                        LabeledContent(LoxisL10n.tr("health.sleep.ui.unobserved_time"), value: SleepFormat.duration(night.stageCoverage.unobservedSeconds / 60))
                        metricRow(LoxisL10n.tr(night.displaysIsolatedRecording
                            ? "health.sleep.ui.recorded_efficiency" : "health.sleep.ui.efficiency"), night.sleepEfficiencyPercent, "%")
                    }
                    LabeledContent(LoxisL10n.tr("health.sleep.ui.recorded_coverage"), value: SleepFormat.duration(night.coverageMinutes))
                    LabeledContent(LoxisL10n.tr("health.sleep.ui.classified_asleep"), value: metrics.asleepMinutes > 0 ? SleepFormat.duration(metrics.asleepMinutes) : "—")
                    LabeledContent(LoxisL10n.tr("health.sleep.ui.stage_model"), value: metrics.modelLabel)
                }

                if !dashboard.naps.isEmpty {
                    Section {
                        DisclosureGroup(LoxisL10n.tr("health.sleep.naps")) {
                            SleepNapsSection(naps: dashboard.naps)
                        }
                    }
                }
                Section {
                    // A spot reading is not an overnight oxygen stream.
                    // Do not show a perpetually empty card without an attested result.
                    if let oxygen = night.overnightOdi {
                        DisclosureGroup(LoxisL10n.tr("health.odi.title")) {
                            NightOxygenCard(result: oxygen)
                        }
                    }
                    if night.hasV2Capture {
                        DisclosureGroup(LoxisL10n.tr("health.sleep.diagnostic.title")) {
                            SleepDiagnosticsCard(diagnostics: night.v2Diagnostics)
                        }
                    }
                    if let report = night.nightReport {
                        DisclosureGroup(LoxisL10n.tr("health.feature.sleep_timing")) {
                            NightReportCard(report: report)
                        }
                    }
                }

                Section {
                    Text(LoxisL10n.tr("health.sleep.ui.coverage_disclaimer"))
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
            }
            .workspaceForm()
            .navigationTitle(LoxisL10n.tr("health.sleep.ui.details_title"))
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button(LoxisL10n.tr("common.done")) { dismiss() }
                }
            }
        }
    }

    @ViewBuilder
    private func metricRow(_ name: String, _ value: Double?, _ unit: String) -> some View {
        LabeledContent(
            name,
            value: value.map { "\($0.formatted(.number.precision(.fractionLength(0...1)))) \(unit)" } ?? LoxisL10n.tr("health.feature.no_readings")
        )
    }
}

// MARK: - Metrics & Formatting Helpers

private struct SleepStatusBadge {
    let text: String
    let tint: Color
}

private struct SleepFactorItem: Identifiable {
    let id: String
    let title: String
    let value: String
    let status: SleepStatusBadge
}

private struct SleepNightMetrics {
    let startDate: Date
    let endDate: Date
    let inBedMinutes: Double
    let asleepMinutes: Double
    let headlineTitle: String
    let headlineValue: String
    let headlineUnit: String?
    let headlineProgress: Double
    let headlineBadge: SleepStatusBadge
    let isProvisionalReadiness: Bool
    let modelLabel: String
    let factors: [SleepFactorItem]

    init(night: HealthNightSummary, statistics: SleepNightDisplayStatistics,
         dashboard: HealthDashboardSummary, isLatest: Bool) {
        self.startDate = statistics.startDate
        self.endDate = statistics.endDate
        self.inBedMinutes = night.stageCoverage.expectedSeconds / 60

        let deepMin = statistics.deepMinutes
        let remMin = statistics.remMinutes
        let coreMin = statistics.coreMinutes
        let awakeMin = statistics.awakeMinutes
        let asleepMin = deepMin + remMin + coreMin
        let totalObservedMin = asleepMin + awakeMin
        self.asleepMinutes = asleepMin

        let latencyMin = night.scoreAssessment.latencyMinutes
        let gridLatency = night.scoreAssessment.boundary?.hasUnobservedLeadIn == true

        if let sleepScore = night.sleepScore {
            self.headlineTitle = LoxisL10n.tr("health.score.sleep_title")
            self.headlineValue = "\(sleepScore)"
            self.headlineUnit = nil
            self.headlineProgress = Double(sleepScore) / 100.0
            self.headlineBadge = Self.scoreBadge(for: sleepScore)
            self.isProvisionalReadiness = false
        } else if let estimate = night.displayedPartialSleepScore {
            self.headlineTitle = LoxisL10n.tr("health.sleep.ui.partial_score_short")
            self.headlineValue = "\(estimate)"
            self.headlineUnit = nil
            self.headlineProgress = Double(estimate) / 100.0
            self.headlineBadge = SleepStatusBadge(text: LoxisL10n.tr("health.score.prefix.incomplete"), tint: .orange)
            self.isProvisionalReadiness = false
        } else if isLatest, let readiness = dashboard.readiness {
            self.headlineTitle = LoxisL10n.tr("health.score.legacy_readiness")
            self.headlineValue = "\(readiness)"
            self.headlineUnit = nil
            self.headlineProgress = Double(readiness) / 100.0
            self.headlineBadge = Self.scoreBadge(for: readiness)
            self.isProvisionalReadiness = dashboard.readinessIsProvisional
        } else if let legacyScore = night.legacySleepScore {
            self.headlineTitle = LoxisL10n.tr("health.score.legacy_sleep")
            self.headlineValue = "\(legacyScore)"
            self.headlineUnit = nil
            self.headlineProgress = Double(legacyScore) / 100.0
            self.headlineBadge = Self.scoreBadge(for: legacyScore)
            self.isProvisionalReadiness = false
        } else if totalObservedMin >= 60,
                  (night.scoreAssessment.reason != .multipleSessions || night.displaysIsolatedRecording),
                  night.stageCoverage.sufficientCoverage,
                  let efficiency = night.sleepEfficiencyPercent {
            let rounded = Int(efficiency.rounded())
            self.headlineTitle = LoxisL10n.tr(night.displaysIsolatedRecording
                ? "health.sleep.ui.recorded_efficiency" : "health.sleep.ui.efficiency")
            self.headlineValue = "\(rounded)"
            self.headlineUnit = "%"
            self.headlineProgress = min(max(efficiency / 100.0, 0), 1)
            self.headlineBadge = Self.scoreBadge(for: rounded)
            self.isProvisionalReadiness = false
        } else {
            self.headlineTitle = LoxisL10n.tr("health.feature.sleep")
            self.headlineValue = "—"
            self.headlineUnit = nil
            self.headlineProgress = 0
            self.headlineBadge = SleepStatusBadge(text: LoxisL10n.tr("health.sleep.ui.status.incomplete"), tint: .secondary)
            self.isProvisionalReadiness = false
        }

        if let label = night.displayStageModelVersion {
            self.modelLabel = label
        } else if night.hasV2Capture {
            self.modelLabel = LoxisL10n.tr("health.sleep.diagnostic.awaiting_v2")
        } else {
            self.modelLabel = LoxisL10n.tr("health.sleep.ui.activity_heuristic")
        }

        let deepShare = asleepMin > 0 ? deepMin / asleepMin : nil
        let remShare = asleepMin > 0 ? remMin / asleepMin : nil
        let awakeShare = totalObservedMin > 0 ? awakeMin / totalObservedMin : nil
        let limitedData = asleepMin < 60 || !night.stageCoverage.sufficientCoverage
        let limitedBadge = SleepStatusBadge(text: LoxisL10n.tr("health.sleep.ui.status.limited"), tint: .secondary)

        self.factors = [
            SleepFactorItem(
                id: "asleep",
                title: LoxisL10n.tr("health.sleep.ui.time_asleep"),
                value: asleepMin > 0 ? SleepFormat.duration(asleepMin) : "—",
                status: limitedData ? limitedBadge : Self.asleepBadge(asleepMin)
            ),
            SleepFactorItem(
                id: "deep",
                title: LoxisL10n.tr("health.feature.deep_sleep"),
                value: deepMin > 0 ? SleepFormat.duration(deepMin) : "—",
                status: limitedData ? limitedBadge : Self.deepBadge(deepShare)
            ),
            SleepFactorItem(
                id: "rem",
                title: LoxisL10n.tr("health.import.sleep.rem"),
                value: remMin > 0 ? SleepFormat.duration(remMin) : "—",
                status: limitedData ? limitedBadge : Self.remBadge(remShare)
            ),
            SleepFactorItem(
                id: "awake",
                title: LoxisL10n.tr("health.feature.awake"),
                value: awakeMin > 0 ? SleepFormat.duration(awakeMin) : (totalObservedMin > 0 ? SleepFormat.duration(0) : "—"),
                status: limitedData ? limitedBadge : Self.awakeBadge(awakeShare)
            ),
            SleepFactorItem(
                id: "core",
                title: LoxisL10n.tr("health.import.sleep.core"),
                value: coreMin > 0 ? SleepFormat.duration(coreMin) : "—",
                status: coreMin > 0 ? SleepStatusBadge(text: LoxisL10n.tr("health.sleep.ui.status.measured"), tint: .blue) : SleepStatusBadge(text: LoxisL10n.tr("health.sleep.ui.status.no_data"), tint: .secondary)
            ),
            SleepFactorItem(
                id: "latency",
                title: LoxisL10n.tr(gridLatency ? "health.score.factor.grid_latency" : "health.score.factor.latency"),
                value: latencyMin.map { SleepFormat.duration($0) } ?? "—",
                status: Self.latencyBadge(latencyMin)
            )
        ]
    }

    private static func scoreBadge(for value: Int) -> SleepStatusBadge {
        switch value {
        case 85...: return SleepStatusBadge(text: LoxisL10n.tr("health.energy.tier.excellent"), tint: .blue)
        case 70..<85: return SleepStatusBadge(text: LoxisL10n.tr("health.energy.tier.good"), tint: .green)
        case 50..<70: return SleepStatusBadge(text: LoxisL10n.tr("health.energy.tier.fair"), tint: .orange)
        default: return SleepStatusBadge(text: LoxisL10n.tr("health.sleep.ui.status.low"), tint: .pink)
        }
    }

    private static func asleepBadge(_ minutes: Double) -> SleepStatusBadge {
        guard minutes > 0 else { return SleepStatusBadge(text: LoxisL10n.tr("health.sleep.ui.status.no_data"), tint: .secondary) }
        if minutes >= 420 { return SleepStatusBadge(text: LoxisL10n.tr("health.energy.tier.excellent"), tint: .blue) }
        if minutes >= 360 { return SleepStatusBadge(text: LoxisL10n.tr("health.energy.tier.good"), tint: .green) }
        if minutes >= 270 { return SleepStatusBadge(text: LoxisL10n.tr("health.energy.tier.fair"), tint: .orange) }
        return SleepStatusBadge(text: LoxisL10n.tr("health.sleep.ui.status.low"), tint: .pink)
    }

    private static func deepBadge(_ share: Double?) -> SleepStatusBadge {
        guard let share else { return SleepStatusBadge(text: LoxisL10n.tr("health.sleep.ui.status.no_data"), tint: .secondary) }
        if share >= 0.16 { return SleepStatusBadge(text: LoxisL10n.tr("health.energy.tier.excellent"), tint: .blue) }
        if share >= 0.10 { return SleepStatusBadge(text: LoxisL10n.tr("health.energy.tier.good"), tint: .green) }
        return SleepStatusBadge(text: LoxisL10n.tr("health.energy.tier.fair"), tint: .orange)
    }

    private static func remBadge(_ share: Double?) -> SleepStatusBadge {
        guard let share else { return SleepStatusBadge(text: LoxisL10n.tr("health.sleep.ui.status.no_data"), tint: .secondary) }
        if share >= 0.20 { return SleepStatusBadge(text: LoxisL10n.tr("health.energy.tier.excellent"), tint: .blue) }
        if share >= 0.13 { return SleepStatusBadge(text: LoxisL10n.tr("health.energy.tier.good"), tint: .green) }
        return SleepStatusBadge(text: LoxisL10n.tr("health.energy.tier.fair"), tint: .orange)
    }

    private static func awakeBadge(_ share: Double?) -> SleepStatusBadge {
        guard let share else { return SleepStatusBadge(text: LoxisL10n.tr("health.sleep.ui.status.no_data"), tint: .secondary) }
        if share <= 0.08 { return SleepStatusBadge(text: LoxisL10n.tr("health.sleep.ui.status.low"), tint: .blue) }
        if share <= 0.15 { return SleepStatusBadge(text: LoxisL10n.tr("health.sleep.ui.status.normal"), tint: .green) }
        return SleepStatusBadge(text: LoxisL10n.tr("health.sleep.ui.status.elevated"), tint: .orange)
    }

    private static func latencyBadge(_ minutes: Double?) -> SleepStatusBadge {
        guard let minutes else { return SleepStatusBadge(text: LoxisL10n.tr("health.sleep.ui.status.no_data"), tint: .secondary) }
        if minutes <= 20 { return SleepStatusBadge(text: LoxisL10n.tr("health.sleep.ui.status.quick"), tint: .green) }
        if minutes <= 40 { return SleepStatusBadge(text: LoxisL10n.tr("health.sleep.ui.status.normal"), tint: .blue) }
        return SleepStatusBadge(text: LoxisL10n.tr("health.sleep.ui.status.long"), tint: .orange)
    }
}

enum SleepFormat {
    static var locale: Locale {
        guard let language = LoxisL10n.bundle.preferredLocalizations.first, language != "Base" else { return .current }
        let preferred = Locale(identifier: language)
        return preferred.language.languageCode == Locale.current.language.languageCode ? .current : preferred
    }

    static func duration(_ minutes: Double) -> String {
        let total = max(0, Int(minutes.rounded()))
        let hours = total / 60
        let mins = total % 60
        if hours > 0 && mins > 0 { return LoxisL10n.tr("health.sleep.ui.duration_hm", hours.formatted(), mins.formatted()) }
        if hours > 0 { return LoxisL10n.tr("health.sleep.ui.duration_h", hours.formatted()) }
        return LoxisL10n.tr("health.sleep.ui.duration_m", mins.formatted())
    }

    static func time(_ date: Date, timeZone: TimeZone = .current) -> String {
        self.date(date, style: .init(date: .omitted, time: .shortened), timeZone: timeZone)
    }

    static func date(_ date: Date, style: Date.FormatStyle, timeZone: TimeZone = .current) -> String {
        var localized = style.locale(locale)
        localized.timeZone = timeZone
        return date.formatted(localized)
    }
}

private struct NightOxygenCard: View {
    let result: OvernightOdiAnalytics.Result?

    private func row(_ key: String, _ value: String) -> some View {
        LabeledContent(LoxisL10n.tr(key), value: value).font(.subheadline)
    }
    private func fmt(_ v: Double) -> String {
        v.formatted(.number.precision(.fractionLength(0...1)))
    }
    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            Label(LoxisL10n.tr("health.odi.title"), systemImage: "lungs").font(.headline)
            if let result {
                if let events = result.events {
                    row("health.odi.three", LoxisL10n.tr("health.odi.rate", events.three, fmt(events.odi3)))
                    row("health.odi.four", LoxisL10n.tr("health.odi.rate", events.four, fmt(events.odi4)))
                } else {
                    row("health.odi.three", LoxisL10n.tr("health.odi.insufficient"))
                    row("health.odi.four", LoxisL10n.tr("health.odi.insufficient"))
                }
                row("health.odi.minimum", (result.minimum/100).formatted(.percent.precision(.fractionLength(0...1))))
                row("health.odi.t90", (result.below90/result.observed).formatted(.percent.precision(.fractionLength(0...1))))
                row("health.odi.coverage", result.fraction.formatted(.percent.precision(.fractionLength(0...1))))
            } else {
                Text(LoxisL10n.tr("health.odi.insufficient")).font(.subheadline.weight(.semibold))
                Text(LoxisL10n.tr("health.odi.coverageNote")).font(.caption).foregroundStyle(.secondary)
            }
            Text(LoxisL10n.tr("health.odi.disclaimer")).font(.caption).foregroundStyle(.secondary)
        }
        .padding().frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 16))
        .accessibilityElement(children: .contain)
    }
}

/// A provenance-separated timeline of imported intervals, not Loxis classifications.
/// The source identifier stays private. Overlapping sources are never summed.
@MainActor
struct ImportedSleepSourcesView: View {
    @ObservedObject var host: HealthSnapshotHost
    private var records: [HealthRecord] { host.state == .loaded ? (host.snapshot?.records ?? []) : [] }
    private let stages = ["health.import.sleep.awake", "health.import.sleep.core",
                          "health.import.sleep.deep", "health.import.sleep.rem"]
    private var groups: [(id: String, rows: [HealthRecord])] {
        let eligible = records.filter {
            $0.source == "appleHealthImport" && $0.kind == "externalSleepStageV1" &&
            $0.endMs > $0.startMs && $0.importSourceID?.isEmpty == false &&
            $0.values["stage"].flatMap(Int.init(exactly:)).map { (0...3).contains($0) } == true
        }
        return Dictionary(grouping: eligible, by: { $0.importSourceID ?? "" })
            .map { (id: $0.key, rows: $0.value.sorted { ($0.startMs, $0.id) > ($1.startMs, $1.id) }) }
            .sorted { $0.id < $1.id }
    }
    var body: some View {
        List {
            Text(LoxisL10n.tr("health.import.sleep.note")).font(.footnote).foregroundStyle(.secondary)
            let sources = groups
            ForEach(sources.indices, id: \.self) { index in
                Section(LoxisL10n.tr("health.import.sleep.source", index+1)) {
                    ForEach(sources[index].rows) { r in
                        if let stage = r.values["stage"].flatMap(Int.init(exactly:)), stages.indices.contains(stage) {
                            VStack(alignment: .leading, spacing: 4) {
                                Text(LoxisL10n.tr(stages[stage])).font(.body.weight(.medium))
                                let begin = Date(timeIntervalSince1970: Double(r.startMs)/1000)
                                let end = Date(timeIntervalSince1970: Double(r.endMs)/1000)
                                Text(SleepFormat.date(begin, style: .init(date: .abbreviated, time: .shortened)) + " – " +
                                     SleepFormat.date(end, style: .init(date: .abbreviated, time: .shortened)))
                                    .font(.caption).foregroundStyle(.secondary)
                            }.accessibilityElement(children: .combine)
                        }
                    }
                }
            }
        }
        .workspaceForm()
        .navigationTitle(LoxisL10n.tr("health.import.apple.sleep"))
        .privacySensitive()
    }
}
