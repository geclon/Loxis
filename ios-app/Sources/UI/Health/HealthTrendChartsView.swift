import Charts
import SwiftUI

private struct HealthTrendHostKey: EnvironmentKey {
    static let defaultValue: HealthSnapshotHost? = nil
}
extension EnvironmentValues {
    var healthTrendHost: HealthSnapshotHost? {
        get { self[HealthTrendHostKey.self] }
        set { self[HealthTrendHostKey.self] = newValue }
    }
}

private func trendText(_ key: String) -> String {
    switch key {
    case "distance": return LoxisL10n.tr("health.workout.distance")
    case "breathing": return LoxisL10n.tr("health.vital.guided_breathing")
    case "sweatLoss": return LoxisL10n.tr("health.field.sweat_loss")
    case "respiratoryRate", "vo2Max": return LoxisL10n.tr("health.google." + key)
    default: return LoxisL10n.tr("health.trend." + key)
    }
}

/// Stand-alone or embedded in an existing card: preserve the former details/measure actions.
struct HealthTrendLink: View {
    let kind: String
    @Environment(\.healthTrendHost) private var host
    var body: some View {
        if let host, !HealthTrendMetric.metrics(for: kind).isEmpty {
            NavigationLink {
                HealthTrendChartsView(kind: kind, host: host)
            } label: {
                Label(trendText("open"), systemImage: "chart.xyaxis.line")
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
        }
    }
}
struct HealthTrendCardDestination: ViewModifier {
    let kind: String
    @Environment(\.healthTrendHost) private var host
    func body(content: Content) -> some View {
        if let host {
            NavigationLink { HealthTrendChartsView(kind: kind, host: host) } label: { content }
                .buttonStyle(.plain)
        } else { content }
    }
}

/// Spacious grouped layout inspired by open-ui (21ar/open-ui, MIT); native Charts/SwiftUI only.
@MainActor struct HealthTrendChartsView: View {
    let kind: String
    @ObservedObject var host: HealthSnapshotHost
    @State private var period: HealthTrendPeriod = .week
    @State private var chosenMetric: HealthTrendMetric?
    @State private var chosenSource: String?
    @State private var monthRequest = 0
    @State private var monthLoading = false
    @State private var monthLoaded = false
    private struct HistoryTaskID: Equatable {
        let request: HealthTrendHistoryRequest
        let analysisID: UUID
    }
    private var metrics: [HealthTrendMetric] { HealthTrendMetric.metrics(for: kind) }
    var body: some View {
        Group {
            if host.state == .loaded, let snapshot = host.snapshot, let primary = metrics.first {
                let calendar = Calendar.autoupdatingCurrent, now = Date()
                let metric = chosenMetric ?? initialMetric(primary, snapshot: snapshot, now: now, calendar: calendar)
                let request = HealthTrendHistoryRequest(metric: metric, period: period, version: snapshot.version,
                    visibility: host.privacyGeneration, retry: monthRequest)
                let needsMonth = request != nil
                let extended = monthLoaded && needsMonth ? host.currentTrendMonth(now: now, period: period) : nil
                let rows = needsMonth ? (metric == .energy ? extended?.energy : extended?.temperature) ?? []
                    : HealthTrendSeries.observations(records: snapshot.measurements, nights: snapshot.dashboard.nights,
                        energy: snapshot.dashboard.energyDays, metric: metric, now: now, calendar: calendar)
                let sources = HealthTrendSeries.visibleSources(rows, metric: metric, period: period, now: now, calendar: calendar)
                let source = chosenSource.flatMap { sources.contains($0) ? $0 : nil } ?? sources.first
                let slots = HealthTrendSeries.slots(rows, metric: metric, source: source ?? "",
                                                 period: period, now: now, calendar: calendar)
                // Resting rate may be measured on a different device; never overlay across sources.
                let rest = metric == .heart ? HealthTrendSeries.slots(
                    HealthTrendSeries.observations(records: snapshot.measurements, nights: [], energy: [],
                        metric: .resting, now: now, calendar: calendar), metric: .resting, source: source ?? "",
                    period: period, now: now, calendar: calendar) : []
                let dayOnly = period == .day && rows.contains { row in
                    row.source == source && calendar.isDate(row.end, inSameDayAs: now) &&
                    (row.basis == .dayValue || row.basis == .dayCounter)
                }
                let dailySummary = dayOnly ? HealthTrendSeries.slots(rows, metric: metric, source: source ?? "",
                    period: .week, now: now, calendar: calendar).last?.value : nil
                ScrollView {
                    VStack(alignment: .leading, spacing: 16) {
                        if metrics.count > 1 {
                            Menu {
                                Picker(trendText("metric"), selection: Binding(
                                    get: { metric }, set: { chosenMetric = $0; chosenSource = nil })) {
                                    ForEach(metrics, id: \.self) { Text(trendText($0.rawValue)).tag($0) }
                                }
                            } label: {
                                HStack {
                                    Text(trendText(metric.rawValue)).font(.title2.weight(.semibold))
                                        .multilineTextAlignment(.leading).foregroundStyle(.primary)
                                    Image(systemName: "chevron.up.chevron.down").font(.caption.weight(.semibold))
                                }.frame(minHeight: 44)
                            }
                        } else {
                            Text(trendText(metric.rawValue)).font(.title2.weight(.semibold))
                        }
                        Picker(trendText("title"), selection: $period) {
                            ForEach(HealthTrendPeriod.allCases, id: \.self) { Text(trendText($0.rawValue)).tag($0) }
                        }.pickerStyle(.segmented)
                        if let source {
                            if sources.count > 1 {
                                Picker(trendText("source"), selection: Binding(get: { source }, set: { chosenSource = $0 })) {
                                    ForEach(sources, id: \.self) { Text(sourceLabel($0, in: sources)).tag($0) }
                                }.pickerStyle(.menu)
                            } else if source != "wear" {
                                Text(sourceLabel(source, in: sources)).font(.caption).foregroundStyle(.secondary)
                            }
                        }
                        if needsMonth && extended == nil {
                            if monthLoading {
                                ProgressView(trendText("loadingHistory"))
                            } else {
                                Text(trendText("historyUnavailable")).font(.callout).foregroundStyle(.secondary)
                                if snapshot.sleepFeaturesAuthorized {
                                    Button(trendText("loadHistory")) { monthRequest += 1 }
                                }
                            }
                        } else {
                            TrendPlot(slots: slots, resting: rest, metric: metric, period: period, calendar: calendar, dailySummary: dailySummary)
                                .id([metric.rawValue, period.rawValue, source ?? ""].joined(separator: "/"))
                        }
                    }.padding(16)
                }
                .background(Color(uiColor: .systemGroupedBackground))
                .task(id: request.map { HistoryTaskID(request: $0, analysisID: snapshot.analysisID) }) {
                    guard needsMonth else { monthLoading = false; monthLoaded = false; return }
                    monthLoading = true
                    // Coalesce bursts from sync. SwiftUI cancels this task on revision/period changes or disappearance.
                    do { try await Task.sleep(nanoseconds: 250_000_000) } catch { return }
                    let loaded = await host.loadTrendMonth(now: Date(), period: period)
                    guard !Task.isCancelled else { return }
                    monthLoaded = loaded; monthLoading = false
                }
            } else {
                HealthSnapshotPlaceholder(state: host.state, emptyKey: "health.trend.noData") { host.requestRefresh(retry: true) }
            }
        }
        .navigationTitle(trendText("title")).navigationBarTitleDisplayMode(.inline)
        .privacySensitive()
    }
    /// Start on the recorded quantity, without ever changing an explicitly selected series
    /// or substituting a total for active energy (or SDNN for RMSSD).
    private func initialMetric(_ primary: HealthTrendMetric, snapshot: HealthSnapshotHost.Snapshot,
                               now: Date, calendar: Calendar) -> HealthTrendMetric {
        guard kind == "calories" || kind == "hrv" else { return primary }
        return metrics.first { candidate in
            let sample = HealthTrendSeries.observations(records: snapshot.measurements, nights: [], energy: [],
                metric: candidate, now: now, calendar: calendar)
            return !HealthTrendSeries.visibleSources(sample, metric: candidate, period: period, now: now,
                                                     calendar: calendar).isEmpty
        } ?? primary
    }

    private func sourceLabel(_ id: String, in sources: [String]) -> String {
        let prefix = String(id.prefix { $0 != ":" })
        let peers = sources.filter { String($0.prefix { $0 != ":" }) == prefix }
        return trendText(prefix) + (peers.count > 1 ? " " + String((peers.firstIndex(of: id) ?? 0) + 1) : "")
    }
}

/// Neutral reading surface. The metric color belongs to the data, not to its container.
private struct TrendPlot: View {
    let slots: [HealthTrendSlot]
    let resting: [HealthTrendSlot]
    let metric: HealthTrendMetric
    let period: HealthTrendPeriod
    let calendar: Calendar
    let dailySummary: Double?
    @State private var selection: Int?
    @Environment(\.dynamicTypeSize) private var typeSize

    private var ink: Color {
        switch metric {
        case .heart, .resting: return .pink
        case .steps, .totalKcal, .activeKcal, .daylight, .wristTemp, .temp: return .orange
        case .oxygen, .distance: return .blue
        case .fat, .muscle, .phase, .water: return .purple
        default: return .teal
        }
    }
    var body: some View {
        let shown = slots.compactMap(\.value)
        let flagged = slots.flatMap(\.flagged)
        VStack(alignment: .leading, spacing: 12) {
            if let dailySummary {
                Text(metric.additive ? trendText("todayTotal") : trendText(metric.rawValue)).font(.caption).foregroundStyle(.secondary)
                Text(valueLabel(dailySummary)).font(.title2.weight(.semibold)).monospacedDigit()
                Text(trendText("dailyOnly")).font(.footnote).foregroundStyle(.secondary)
            }
            if shown.isEmpty && flagged.isEmpty {
                if dailySummary == nil {
                    Label(trendText(metric == .temp ? "tempBaselineMissing" : "noData"), systemImage: "chart.xyaxis.line")
                        .font(.body).foregroundStyle(.secondary).frame(maxWidth: .infinity, minHeight: 130)
                }
            } else if let first = slots.first, let end = slots.last?.end {
                Text(period == .day ? first.id.formatted(date: .abbreviated, time: .omitted) :
                     first.id.formatted(date: .abbreviated, time: .omitted) + " – " +
                     (slots.last?.id ?? first.id).formatted(date: .abbreviated, time: .omitted))
                    .font(.caption).foregroundStyle(.secondary)
                chart(from: first.id, through: end)
                if metric == .heart {
                    Text(trendText("rangeHint")).font(.caption).foregroundStyle(.secondary)
                }
                if !flagged.isEmpty {
                    Label(trendText("lowQualityExcluded"), systemImage: "diamond")
                        .font(.caption).foregroundStyle(.secondary)
                }
                if resting.contains(where: { $0.value != nil }) {
                    Label(trendText("resting"), systemImage: "circle.fill").font(.caption).foregroundStyle(.blue)
                }
                if let selection, slots.indices.contains(selection) {
                    let item = slots[selection]
                    if item.value != nil || item.flagged.isEmpty {
                        Text(slotLabel(item.id) + " · " + selectedLabel(item)).font(.callout.monospacedDigit())
                    } else {
                        Text(slotLabel(item.id)).font(.callout.weight(.semibold))
                    }
                    ForEach(item.flagged.indices, id: \.self) { index in
                        let row = item.flagged[index]
                        Label(row.end.formatted(date: .omitted, time: .shortened) + " · " + valueLabel(row.value),
                              systemImage: "diamond")
                            .font(.caption.monospacedDigit()).foregroundStyle(.secondary)
                            .accessibilityHint(Text(trendText("lowQualityExcluded")))
                    }
                }
                if !shown.isEmpty {
                    Divider()
                    let layout = typeSize.isAccessibilitySize ? AnyLayout(VStackLayout(alignment: .leading, spacing: 8))
                        : AnyLayout(HStackLayout(alignment: .top, spacing: 8))
                    layout {
                        statistic("minimum", slots.compactMap(\.minimum).min())
                        statistic("average", shown.reduce(0,+) / Double(shown.count))
                        statistic("maximum", slots.compactMap(\.maximum).max())
                    }
                }
            }
        }
        .padding(16).frame(maxWidth: .infinity, alignment: .leading)
        .background(Color(uiColor: .secondarySystemGroupedBackground), in: RoundedRectangle(cornerRadius: 20, style: .continuous))
    }

    private var ticks: [Date] {
        guard slots.count > 1 else { return slots.map(\.midpoint) }
        let count = typeSize.isAccessibilitySize ? 3 : 4
        return (0..<count).map { slots[($0 * (slots.count - 1)) / (count - 1)].midpoint }
    }

    private func chart(from start: Date, through end: Date) -> some View {
        Chart {
            ForEach(slots) { slot in
                if let y = slot.value {
                    if metric.additive {
                        if y > 0 {
                            RectangleMark(xStart: .value("Start",slot.barInterval.start), xEnd: .value("End",slot.barInterval.end),
                                          yStart: .value("Base",0.0), yEnd: .value("Value",y))
                                .foregroundStyle(ink).cornerRadius(3)
                        } else {
                            PointMark(x: .value("Time",slot.midpoint), y: .value("Value",y))
                                .foregroundStyle(ink).symbolSize(16)
                        }
                    } else if metric == .heart, let lower = slot.minimum, let upper = slot.maximum {
                        RuleMark(x: .value("Time",slot.midpoint), yStart: .value("Min",lower), yEnd: .value("Max",upper))
                            .lineStyle(StrokeStyle(lineWidth: 5, lineCap: .round)).foregroundStyle(ink.opacity(0.55))
                        PointMark(x: .value("Time",slot.midpoint),y: .value("Value",y)).foregroundStyle(ink)
                    } else {
                        LineMark(x: .value("Time",slot.midpoint),y: .value("Value",y),series: .value("Run",slot.run))
                            .foregroundStyle(ink)
                        PointMark(x: .value("Time",slot.midpoint),y: .value("Value",y)).symbolSize(24).foregroundStyle(ink)
                    }
                }
                ForEach(slot.flagged.indices, id: \.self) { index in
                    let reading = slot.flagged[index]
                    PointMark(x: .value("Time",reading.end), y: .value("Value",reading.value))
                        .symbol(.diamond).symbolSize(40).foregroundStyle(.secondary)
                        .accessibilityLabel(Text(trendText("lowQualityExcluded")))
                }
            }
            ForEach(resting) { slot in
                if let y = slot.value {
                    LineMark(x: .value("Time",slot.midpoint), y: .value("Resting",y), series: .value("Run","rest-\(slot.run)"))
                        .lineStyle(StrokeStyle(lineWidth: 1, dash: [3, 3])).foregroundStyle(.blue)
                    PointMark(x: .value("Time",slot.midpoint), y: .value("Resting",y)).foregroundStyle(.blue)
                }
            }
            if let selection, slots.indices.contains(selection) {
                RuleMark(x: .value("Time",slots[selection].midpoint)).foregroundStyle(.secondary)
                    .lineStyle(StrokeStyle(lineWidth:1,dash:[3,3]))
            }
        }
        .chartXScale(domain: start...end)
        .chartXAxis {
            AxisMarks(values: ticks) { value in
                if let date = value.as(Date.self) {
                    AxisValueLabel(centered: false, anchor: date == ticks.first ? .topLeading : (date == ticks.last ? .topTrailing : .top)) {
                        Text(shortLabel(date)).font(.caption2).monospacedDigit().fixedSize()
                    }
                }
            }
        }
        .chartLegend(.hidden).frame(height: typeSize.isAccessibilitySize ? 240 : 190)
        .chartOverlay { proxy in
            GeometryReader { geo in
                Rectangle().fill(.clear).contentShape(Rectangle())
                    .gesture(DragGesture(minimumDistance: 0).onChanged { drag in
                        let rect = geo[proxy.plotAreaFrame]
                        guard rect.contains(drag.location),
                              let date: Date = proxy.value(atX: drag.location.x - rect.minX) else { return }
                        selection = slots.firstIndex { $0.id <= date && date < $0.end }
                    })
            }
        }
        .accessibilityAction(named: Text(trendText("selected"))) {
            let available = slots.indices.filter { slots[$0].value != nil || !slots[$0].flagged.isEmpty }
            selection = available.first(where: { $0 > (selection ?? -1) }) ?? available.first
        }
    }
    private func statistic(_ key: String, _ value: Double?) -> some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(trendText(key)).font(.caption).foregroundStyle(.secondary)
            Text(value.map(valueLabel) ?? "—").font(.callout.weight(.semibold)).monospacedDigit()
        }.frame(maxWidth: .infinity, alignment: .leading)
    }
    private func selectedLabel(_ slot: HealthTrendSlot) -> String {
        if metric == .heart, let low = slot.minimum, let high = slot.maximum, low != high {
            return valueLabel(low) + " – " + valueLabel(high)
        }
        if let value = slot.value { return valueLabel(value) }
        return trendText("noData")
    }
    private func valueLabel(_ value: Double) -> String {
        let digits = metric == .water ? 3 : (metric == .temp || metric == .phase ? 2 : 1)
        return value.formatted(.number.precision(.fractionLength(0...digits))) + (metric.unit.isEmpty ? "" : " " + metric.unit)
    }
    private func shortLabel(_ date: Date) -> String {
        let f = DateFormatter(); f.calendar = calendar; f.timeZone = calendar.timeZone
        f.setLocalizedDateFormatFromTemplate(period == .day ? "HH" : "d")
        return f.string(from: date)
    }
    private func slotLabel(_ date: Date) -> String {
        let f = DateFormatter(); f.calendar = calendar; f.timeZone = calendar.timeZone
        // Include offset so the repeated autumn hour is distinguishable.
        f.setLocalizedDateFormatFromTemplate(period == .day ? "MMM d HH:mm O" : "MMM d")
        return f.string(from: date)
    }
}
