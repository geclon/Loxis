import Foundation
import SwiftUI

/// Native Apple Health / iOS 26 Liquid Glass Sleep & Readiness detail view.
/// Clean, calm information hierarchy: date switcher, hero summary ring, 2-column
/// Sleep Factors grid, connected step hypnogram, and an on-demand Details sheet
/// holding all granular overnight vitals.
@MainActor
struct HealthSleepDetailView: View {
    let dashboard: HealthDashboardSummary
    let initialNightEnd: Date

    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.colorScheme) private var colorScheme
    @State private var selectedIndex: Int
    @State private var showDetails = false

    private let nights: [HealthNightSummary]

    init(dashboard: HealthDashboardSummary, night: HealthNightSummary) {
        self.dashboard = dashboard
        self.initialNightEnd = night.end
        let ordered = dashboard.nights.isEmpty ? [night] : dashboard.nights.sorted { $0.end < $1.end }
        self.nights = ordered
        let matchIndex = ordered.lastIndex(where: { $0.end == night.end }) ?? max(0, ordered.count - 1)
        _selectedIndex = State(initialValue: matchIndex)
    }

    private var currentIndex: Int {
        guard !nights.isEmpty else { return 0 }
        return min(max(0, selectedIndex), nights.count - 1)
    }

    private var currentNight: HealthNightSummary {
        nights[currentIndex]
    }

    private var isLatestNight: Bool {
        currentIndex == nights.count - 1
    }

    private var metrics: SleepNightMetrics {
        SleepNightMetrics(night: currentNight, dashboard: dashboard, isLatest: isLatestNight)
    }

    private var dateLabel: String {
        let end = currentNight.end
        if Calendar.current.isDateInToday(end) { return "Today" }
        if Calendar.current.isDateInYesterday(end) { return "Yesterday" }
        return end.formatted(date: .abbreviated, time: .omitted)
    }

    var body: some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 20) {
                dateSwitcher
                    .frame(maxWidth: .infinity)
                heroCard
                factorsSection
                stagesSection
                Text("For wellness only. Sleep stages and readiness are estimates from watch sensors, not a medical diagnosis.")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
                    .padding(.horizontal, 4)
                    .padding(.bottom, 8)
            }
            .padding(.horizontal, 16)
            .padding(.top, 8)
            .padding(.bottom, 24)
        }
        .background(Color(uiColor: .systemGroupedBackground).ignoresSafeArea())
        .softTopScrollEdge()
        .navigationTitle("Sleep")
        .navigationBarTitleDisplayMode(.inline)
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
        if #available(iOS 26, *) {
            GlassEffectContainer(spacing: 10) {
                HStack(spacing: 10) {
                    chevronButton(systemName: "chevron.left", label: "Previous night", disabled: currentIndex <= 0) {
                        stepNight(-1)
                    }
                    .frame(width: 36, height: 36)
                    .glassEffect(.regular.interactive(), in: .circle)

                    Text(dateLabel)
                        .font(.subheadline.weight(.semibold))
                        .frame(minWidth: 124)
                        .padding(.horizontal, 18)
                        .padding(.vertical, 8)
                        .glassEffect(.regular, in: .capsule)
                        .accessibilityAddTraits(.isHeader)

                    chevronButton(systemName: "chevron.right", label: "Next night", disabled: currentIndex >= nights.count - 1) {
                        stepNight(1)
                    }
                    .frame(width: 36, height: 36)
                    .glassEffect(.regular.interactive(), in: .circle)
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
            chevronButton(systemName: "chevron.left", label: "Previous night", disabled: currentIndex <= 0) {
                stepNight(-1)
            }
            .frame(width: 36, height: 36)
            .background(.ultraThinMaterial, in: Circle())
            .overlay(Circle().strokeBorder(Color.primary.opacity(0.08), lineWidth: 0.75))

            Text(dateLabel)
                .font(.subheadline.weight(.semibold))
                .frame(minWidth: 124)
                .padding(.horizontal, 18)
                .padding(.vertical, 8)
                .background(.ultraThinMaterial, in: Capsule())
                .overlay(Capsule().strokeBorder(Color.primary.opacity(0.08), lineWidth: 0.75))
                .accessibilityAddTraits(.isHeader)

            chevronButton(systemName: "chevron.right", label: "Next night", disabled: currentIndex >= nights.count - 1) {
                stepNight(1)
            }
            .frame(width: 36, height: 36)
            .background(.ultraThinMaterial, in: Circle())
            .overlay(Circle().strokeBorder(Color.primary.opacity(0.08), lineWidth: 0.75))
        }
    }

    private func chevronButton(systemName: String, label: String, disabled: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Image(systemName: systemName)
                .font(.subheadline.weight(.semibold))
                .foregroundStyle(disabled ? Color.secondary.opacity(0.4) : Color.primary)
                .frame(width: 36, height: 36)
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
            selectedIndex = next
        } else {
            withAnimation(.spring(response: 0.32, dampingFraction: 0.86)) {
                selectedIndex = next
            }
        }
    }

    // MARK: - Hero Summary

    private var heroCard: some View {
        let m = metrics
        let shape = RoundedRectangle(cornerRadius: 24, style: .continuous)
        return VStack(alignment: .leading, spacing: 16) {
            HStack(alignment: .center, spacing: 16) {
                VStack(alignment: .leading, spacing: 6) {
                    Text(m.headlineTitle)
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.secondary)
                        .textCase(.uppercase)
                    HStack(alignment: .firstTextBaseline, spacing: 6) {
                        Text(m.headlineValue)
                            .font(.system(size: 46, weight: .bold, design: .rounded))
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
                            Text("Baseline \(min(7, dashboard.baselineNights))/7")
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
                HStack(alignment: .center) {
                    VStack(alignment: .leading, spacing: 2) {
                        HStack(spacing: 6) {
                            Text(SleepFormat.duration(m.inBedMinutes))
                                .font(.subheadline.weight(.semibold))
                                .monospacedDigit()
                            Text("·").foregroundStyle(.tertiary)
                            Text("Time in bed")
                                .font(.subheadline)
                                .foregroundStyle(.secondary)
                        }
                        Text("\(SleepFormat.time(m.startDate)) – \(SleepFormat.time(m.endDate))")
                            .font(.caption.monospacedDigit())
                            .foregroundStyle(.secondary)
                    }
                    Spacer(minLength: 8)
                }

                HStack(alignment: .center) {
                    HStack(spacing: 6) {
                        Text(m.asleepMinutes > 0 ? SleepFormat.duration(m.asleepMinutes) : "—")
                            .font(.subheadline.weight(.semibold))
                            .monospacedDigit()
                        Text("·").foregroundStyle(.tertiary)
                        Text("Time asleep")
                            .font(.subheadline)
                            .foregroundStyle(.secondary)
                    }
                    Spacer(minLength: 8)
                    detailsButton
                }
            }
        }
        .padding(18)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background {
            shape.fill(Color(uiColor: .secondarySystemGroupedBackground))
            shape.fill(
                RadialGradient(
                    colors: [
                        Color.indigo.opacity(colorScheme == .dark ? 0.24 : 0.11),
                        Color.cyan.opacity(colorScheme == .dark ? 0.08 : 0.04),
                        .clear
                    ],
                    center: UnitPoint(x: 0.92, y: 0.16),
                    startRadius: 12,
                    endRadius: 210
                )
            )
        }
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
        if #available(iOS 26, *) {
            Button("Details") { showDetails = true }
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
        Button("Details") { showDetails = true }
            .font(.caption.weight(.semibold))
            .buttonStyle(.bordered)
            .buttonBorderShape(.capsule)
            .controlSize(.small)
            .tint(.indigo)
    }

    // MARK: - Sleep Factors Grid

    private var factorsSection: some View {
        let shape = RoundedRectangle(cornerRadius: 22, style: .continuous)
        let columns = [
            GridItem(.flexible(), spacing: 12),
            GridItem(.flexible(), spacing: 12)
        ]
        return VStack(alignment: .leading, spacing: 14) {
            HStack {
                Text("Sleep Factors")
                    .font(.headline)
                Spacer()
                Button {
                    showDetails = true
                } label: {
                    Image(systemName: "chevron.right")
                        .font(.caption.weight(.semibold))
                        .foregroundStyle(.tertiary)
                        .frame(width: 28, height: 28)
                        .contentShape(Rectangle())
                }
                .buttonStyle(.plain)
                .accessibilityLabel("Open sleep details")
            }

            LazyVGrid(columns: columns, spacing: 12) {
                ForEach(metrics.factors) { factor in
                    factorCard(factor)
                }
            }
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: shape)
        .overlay(shape.strokeBorder(Color.primary.opacity(0.06), lineWidth: 0.75))
    }

    private func factorCard(_ factor: SleepFactorItem) -> some View {
        let cardShape = RoundedRectangle(cornerRadius: 16, style: .continuous)
        return VStack(alignment: .leading, spacing: 8) {
            Text(factor.title)
                .font(.caption.weight(.medium))
                .foregroundStyle(.secondary)
                .lineLimit(1)
            Text(factor.value)
                .font(.title3.weight(.bold).monospacedDigit())
                .foregroundStyle(.primary)
                .lineLimit(1)
                .minimumScaleFactor(0.8)
            statusPill(factor.status.text, tint: factor.status.tint)
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(uiColor: .tertiarySystemGroupedBackground).opacity(0.75), in: cardShape)
        .overlay(cardShape.strokeBorder(Color.primary.opacity(0.05), lineWidth: 0.75))
        .accessibilityElement(children: .combine)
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
        let shape = RoundedRectangle(cornerRadius: 22, style: .continuous)
        return VStack(alignment: .leading, spacing: 14) {
            HStack {
                Text("Sleep Stages")
                    .font(.headline)
                Spacer()
                Text(metrics.modelLabel)
                    .font(.caption2.weight(.medium))
                    .foregroundStyle(.secondary)
            }

            if currentNight.chartRuns.contains(where: { $0.stage != .unknown }) {
                SleepHypnogramView(
                    runs: currentNight.chartRuns,
                    startDate: metrics.startDate,
                    endDate: metrics.endDate
                )
                legendRow
            } else {
                VStack(spacing: 8) {
                    Image(systemName: "waveform.path")
                        .font(.title3)
                        .foregroundStyle(.secondary)
                    Text(currentNight.hasV2Capture
                         ? "No staged epochs yet. Finish syncing the watch session to see stages."
                         : "Not enough paired overnight readings to estimate stages.")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                        .multilineTextAlignment(.center)
                }
                .frame(maxWidth: .infinity, minHeight: 120)
            }
        }
        .padding(16)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: shape)
        .overlay(shape.strokeBorder(Color.primary.opacity(0.06), lineWidth: 0.75))
    }

    private var legendRow: some View {
        HStack(spacing: 14) {
            legendItem("Awake", color: SleepStagePalette.awake)
            legendItem("REM", color: SleepStagePalette.rem)
            legendItem("Core", color: SleepStagePalette.core)
            legendItem("Deep", color: SleepStagePalette.deep)
            Spacer(minLength: 0)
        }
        .padding(.top, 2)
    }

    private func legendItem(_ title: String, color: Color) -> some View {
        HStack(spacing: 5) {
            Circle()
                .fill(color)
                .frame(width: 7, height: 7)
            Text(title)
                .font(.caption2.weight(.medium))
                .foregroundStyle(.secondary)
        }
    }
}

// MARK: - Apple Health Stage Palette & Connected Hypnogram

private enum SleepStagePalette {
    static let awake = Color(red: 1.0, green: 0.42, blue: 0.35)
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

    private var totalDuration: TimeInterval {
        max(60, endDate.timeIntervalSince(startDate))
    }

    private var timeTicks: [Date] {
        let span = totalDuration
        return [
            startDate,
            startDate.addingTimeInterval(span / 3),
            startDate.addingTimeInterval(2 * span / 3),
            endDate
        ]
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Canvas { context, size in
                let width = size.width
                let height = size.height
                guard width > 0, height > 0 else { return }

                let barHeight: CGFloat = 18
                let topInset: CGFloat = 12
                let bottomInset: CGFloat = 12
                let trackSpan = max(1, height - topInset - bottomInset - barHeight)

                func yCenter(row: Int) -> CGFloat {
                    topInset + barHeight / 2 + trackSpan * (CGFloat(row) / 3.0)
                }

                // Subtle horizontal track guide lines
                let gridColor = Color.primary.opacity(0.06)
                for row in 0...3 {
                    let y = yCenter(row: row)
                    var line = Path()
                    line.move(to: CGPoint(x: 0, y: y))
                    line.addLine(to: CGPoint(x: width, y: y))
                    context.stroke(line, with: .color(gridColor), lineWidth: 0.75)
                }

                func xPos(_ date: Date) -> CGFloat {
                    let fraction = date.timeIntervalSince(startDate) / totalDuration
                    return CGFloat(min(max(fraction, 0), 1)) * width
                }

                // Subtle vertical connectors between consecutive observed runs
                var previous: HealthSleepStageWindow?
                for run in runs {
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
                            SleepStagePalette.color(for: prev.stage).opacity(0.45),
                            SleepStagePalette.color(for: run.stage).opacity(0.45)
                        ])
                        context.stroke(
                            connector,
                            with: .linearGradient(
                                gradient,
                                startPoint: CGPoint(x: x, y: y1),
                                endPoint: CGPoint(x: x, y: y2)
                            ),
                            style: StrokeStyle(lineWidth: 2, lineCap: .round)
                        )
                    }
                    previous = run
                }

                // Stage horizontal rounded bars (unknown rendered as subtle muted gap trace)
                for run in runs {
                    let x0 = xPos(run.start)
                    let x1 = xPos(run.end)
                    let w = max(2.2, x1 - x0)
                    if let row = SleepStagePalette.rowIndex(for: run.stage) {
                        let rect = CGRect(
                            x: min(x0, width - w),
                            y: yCenter(row: row) - barHeight / 2,
                            width: w,
                            height: barHeight
                        )
                        let rounded = Path(roundedRect: rect, cornerRadius: 5, style: .continuous)
                        context.fill(rounded, with: .color(SleepStagePalette.color(for: run.stage)))
                    } else if w >= 3 {
                        let y = height - 4
                        var gap = Path()
                        gap.move(to: CGPoint(x: x0, y: y))
                        gap.addLine(to: CGPoint(x: min(width, x0 + w), y: y))
                        context.stroke(
                            gap,
                            with: .color(Color.secondary.opacity(0.22)),
                            style: StrokeStyle(lineWidth: 1.5, lineCap: .round, dash: [3, 3])
                        )
                    }
                }
            }
            .frame(height: chartHeight)
            .accessibilityLabel("Sleep stages hypnogram")

            HStack {
                ForEach(Array(timeTicks.enumerated()), id: \.offset) { index, tick in
                    if index > 0 { Spacer(minLength: 0) }
                    Text(SleepFormat.time(tick))
                        .font(.caption2.monospacedDigit())
                        .foregroundStyle(.secondary)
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
                    Section("Readiness") {
                        if let score = dashboard.readiness {
                            LabeledContent(dashboard.readinessIsProvisional ? "Provisional score" : "Score", value: "\(score) / 100")
                            Text("50 represents your personal baseline.")
                                .font(.footnote)
                                .foregroundStyle(.secondary)
                        } else {
                            LabeledContent("Score", value: "Building baseline")
                        }
                        LabeledContent("Baseline nights", value: "\(dashboard.baselineNights)")
                    }
                }

                Section("Overnight Vitals") {
                    metricRow("Mean oxygen saturation", night.meanSpO2, "%")
                    metricRow("Minimum oxygen saturation", night.minSpO2, "%")
                    metricRow("Median RMSSD", night.medianRMSSDMs, "ms")
                    metricRow("Median HRV (SDNN)", night.medianSDNNMs, "ms")
                    metricRow("Minimum heart rate", night.minHR, "bpm")
                    metricRow("Median heart rate", night.medianHR, "bpm")
                    metricRow("Estimated respiratory rate", night.meanRespiratoryRate, "/min")
                    metricRow("Median wrist temperature", night.medianWristCelsius, "°C")
                    metricRow("Temperature vs baseline", night.wristDeltaCelsius, "°C")
                }

                Section("Session Coverage") {
                    LabeledContent("Window", value: "\(SleepFormat.time(metrics.startDate)) – \(SleepFormat.time(metrics.endDate))")
                    LabeledContent("Recorded coverage", value: SleepFormat.duration(night.coverageMinutes))
                    LabeledContent("Classified time asleep", value: metrics.asleepMinutes > 0 ? SleepFormat.duration(metrics.asleepMinutes) : "—")
                    LabeledContent("Sleep score", value: night.sleepScore.map { "\($0) / 100" } ?? "No score")
                    metricRow("Sleep efficiency", night.sleepEfficiencyPercent, "%")
                    LabeledContent("Stage model", value: metrics.modelLabel)
                }

                Section {
                    Text("Unknown and unobserved intervals are excluded from stage totals. Sleep stages and readiness are wellness estimates, not a clinical sleep study or diagnosis.")
                        .font(.footnote)
                        .foregroundStyle(.secondary)
                }
            }
            .softTopScrollEdge()
            .navigationTitle("Sleep Details")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Done") { dismiss() }
                }
            }
        }
    }

    @ViewBuilder
    private func metricRow(_ name: String, _ value: Double?, _ unit: String) -> some View {
        LabeledContent(
            name,
            value: value.map { "\($0.formatted(.number.precision(.fractionLength(0...1)))) \(unit)" } ?? "No reading"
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

    init(night: HealthNightSummary, dashboard: HealthDashboardSummary, isLatest: Bool) {
        let minStage = night.stageWindows.map(\.start).min()
        let minWindow = night.windows.map(\.start).min()
        let fallbackStart = night.end.addingTimeInterval(-max(0, night.coverageMinutes) * 60)
        let nightStart = [minStage, minWindow].compactMap { $0 }.min() ?? fallbackStart
        self.startDate = nightStart
        self.endDate = [night.end, night.stageWindows.map(\.end).max(), night.windows.map(\.end).max()].compactMap { $0 }.max() ?? night.end
        self.inBedMinutes = max(night.coverageMinutes, 0)

        var deepSec = 0.0
        var remSec = 0.0
        var coreSec = 0.0
        var awakeSec = 0.0
        var firstAsleepStart: Date?

        for window in night.stageWindows {
            let seconds = max(0, window.end.timeIntervalSince(window.start))
            switch window.stage {
            case .deep:
                deepSec += seconds
                if firstAsleepStart == nil || window.start < (firstAsleepStart ?? window.start) { firstAsleepStart = window.start }
            case .rem:
                remSec += seconds
                if firstAsleepStart == nil || window.start < (firstAsleepStart ?? window.start) { firstAsleepStart = window.start }
            case .light:
                coreSec += seconds
                if firstAsleepStart == nil || window.start < (firstAsleepStart ?? window.start) { firstAsleepStart = window.start }
            case .awake:
                awakeSec += seconds
            case .unknown:
                break
            }
        }

        let deepMin = deepSec / 60
        let remMin = remSec / 60
        let coreMin = coreSec / 60
        let awakeMin = awakeSec / 60
        let asleepMin = deepMin + remMin + coreMin
        let totalObservedMin = asleepMin + awakeMin
        self.asleepMinutes = asleepMin

        let latencyMin: Double? = firstAsleepStart.flatMap { start in
            let minutes = max(0, start.timeIntervalSince(nightStart) / 60)
            return minutes > 0 ? minutes : nil
        }
        let autoDetectedOnset = firstAsleepStart != nil && latencyMin == nil

        if isLatest, let readiness = dashboard.readiness {
            self.headlineTitle = "Readiness"
            self.headlineValue = "\(readiness)"
            self.headlineUnit = nil
            self.headlineProgress = Double(readiness) / 100.0
            self.headlineBadge = Self.scoreBadge(for: readiness)
            self.isProvisionalReadiness = dashboard.readinessIsProvisional
        } else if let sleepScore = night.sleepScore {
            self.headlineTitle = "Sleep Score"
            self.headlineValue = "\(sleepScore)"
            self.headlineUnit = nil
            self.headlineProgress = Double(sleepScore) / 100.0
            self.headlineBadge = Self.scoreBadge(for: sleepScore)
            self.isProvisionalReadiness = false
        } else if totalObservedMin >= 60,
                  totalObservedMin >= 0.5 * self.inBedMinutes,
                  let efficiency = night.sleepEfficiencyPercent {
            let rounded = Int(efficiency.rounded())
            self.headlineTitle = "Sleep Efficiency"
            self.headlineValue = "\(rounded)"
            self.headlineUnit = "%"
            self.headlineProgress = min(max(efficiency / 100.0, 0), 1)
            self.headlineBadge = Self.scoreBadge(for: rounded)
            self.isProvisionalReadiness = false
        } else {
            self.headlineTitle = "Sleep"
            self.headlineValue = "—"
            self.headlineUnit = nil
            self.headlineProgress = 0
            self.headlineBadge = SleepStatusBadge(text: "Incomplete data", tint: .secondary)
            self.isProvisionalReadiness = false
        }

        if night.stageWindows.contains(where: \.isV2) {
            self.modelLabel = "SleepStageNet V2"
        } else if night.hasV2Capture {
            self.modelLabel = "Awaiting V2"
        } else {
            self.modelLabel = "Activity heuristic"
        }

        let deepShare = asleepMin > 0 ? deepMin / asleepMin : nil
        let remShare = asleepMin > 0 ? remMin / asleepMin : nil
        let awakeShare = totalObservedMin > 0 ? awakeMin / totalObservedMin : nil
        let limitedData = asleepMin < 60 || totalObservedMin < 0.5 * self.inBedMinutes
        let limitedBadge = SleepStatusBadge(text: "Limited data", tint: .secondary)

        self.factors = [
            SleepFactorItem(
                id: "asleep",
                title: "Time Asleep",
                value: asleepMin > 0 ? SleepFormat.duration(asleepMin) : "—",
                status: Self.asleepBadge(asleepMin)
            ),
            SleepFactorItem(
                id: "deep",
                title: "Deep",
                value: deepMin > 0 ? SleepFormat.duration(deepMin) : "—",
                status: limitedData ? limitedBadge : Self.deepBadge(deepShare)
            ),
            SleepFactorItem(
                id: "rem",
                title: "REM",
                value: remMin > 0 ? SleepFormat.duration(remMin) : "—",
                status: limitedData ? limitedBadge : Self.remBadge(remShare)
            ),
            SleepFactorItem(
                id: "awake",
                title: "Awake",
                value: awakeMin > 0 ? SleepFormat.duration(awakeMin) : (totalObservedMin > 0 ? "0m" : "—"),
                status: limitedData ? limitedBadge : Self.awakeBadge(awakeShare)
            ),
            SleepFactorItem(
                id: "core",
                title: "Core / Light",
                value: coreMin > 0 ? SleepFormat.duration(coreMin) : "—",
                status: coreMin > 0 ? SleepStatusBadge(text: "Measured", tint: .blue) : SleepStatusBadge(text: "No data", tint: .secondary)
            ),
            SleepFactorItem(
                id: "latency",
                title: "Sleep Latency",
                value: latencyMin.map { SleepFormat.duration($0) } ?? "—",
                status: autoDetectedOnset
                    ? SleepStatusBadge(text: "Auto-detected", tint: .secondary)
                    : Self.latencyBadge(latencyMin)
            )
        ]
    }

    private static func scoreBadge(for value: Int) -> SleepStatusBadge {
        switch value {
        case 85...: return SleepStatusBadge(text: "Excellent", tint: .blue)
        case 70..<85: return SleepStatusBadge(text: "Good", tint: .green)
        case 50..<70: return SleepStatusBadge(text: "Fair", tint: .orange)
        default: return SleepStatusBadge(text: "Low", tint: .pink)
        }
    }

    private static func asleepBadge(_ minutes: Double) -> SleepStatusBadge {
        guard minutes > 0 else { return SleepStatusBadge(text: "No data", tint: .secondary) }
        if minutes >= 420 { return SleepStatusBadge(text: "Excellent", tint: .blue) }
        if minutes >= 360 { return SleepStatusBadge(text: "Good", tint: .green) }
        if minutes >= 270 { return SleepStatusBadge(text: "Fair", tint: .orange) }
        return SleepStatusBadge(text: "Low", tint: .pink)
    }

    private static func deepBadge(_ share: Double?) -> SleepStatusBadge {
        guard let share else { return SleepStatusBadge(text: "No data", tint: .secondary) }
        if share >= 0.16 { return SleepStatusBadge(text: "Excellent", tint: .blue) }
        if share >= 0.10 { return SleepStatusBadge(text: "Good", tint: .green) }
        return SleepStatusBadge(text: "Fair", tint: .orange)
    }

    private static func remBadge(_ share: Double?) -> SleepStatusBadge {
        guard let share else { return SleepStatusBadge(text: "No data", tint: .secondary) }
        if share >= 0.20 { return SleepStatusBadge(text: "Excellent", tint: .blue) }
        if share >= 0.13 { return SleepStatusBadge(text: "Good", tint: .green) }
        return SleepStatusBadge(text: "Fair", tint: .orange)
    }

    private static func awakeBadge(_ share: Double?) -> SleepStatusBadge {
        guard let share else { return SleepStatusBadge(text: "No data", tint: .secondary) }
        if share <= 0.08 { return SleepStatusBadge(text: "Low", tint: .blue) }
        if share <= 0.15 { return SleepStatusBadge(text: "Normal", tint: .green) }
        return SleepStatusBadge(text: "Elevated", tint: .orange)
    }

    private static func latencyBadge(_ minutes: Double?) -> SleepStatusBadge {
        guard let minutes else { return SleepStatusBadge(text: "No data", tint: .secondary) }
        if minutes <= 20 { return SleepStatusBadge(text: "Quick", tint: .green) }
        if minutes <= 40 { return SleepStatusBadge(text: "Normal", tint: .blue) }
        return SleepStatusBadge(text: "Long", tint: .orange)
    }
}

private enum SleepFormat {
    static func duration(_ minutes: Double) -> String {
        let total = max(0, Int(minutes.rounded()))
        let hours = total / 60
        let mins = total % 60
        if hours > 0 && mins > 0 { return "\(hours)h \(mins)m" }
        if hours > 0 { return "\(hours)h" }
        return "\(mins)m"
    }

    static func time(_ date: Date) -> String {
        date.formatted(date: .omitted, time: .shortened)
    }
}
