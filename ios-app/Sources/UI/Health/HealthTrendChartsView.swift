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

private func trendText(_ key: String) -> String { LoxisL10n.tr("health.trend." + key) }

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
            if host.state == .loaded, let snapshot = host.snapshot, let metric = chosenMetric ?? metrics.first {
                let calendar = Calendar.autoupdatingCurrent, now = Date()
                let request = HealthTrendHistoryRequest(metric: metric, period: period, version: snapshot.version,
                    visibility: host.privacyGeneration, retry: monthRequest)
                let needsMonth = request != nil
                let extended = monthLoaded && needsMonth ? host.currentTrendMonth(now: now, period: period) : nil
                let rows = needsMonth ? (metric == .energy ? extended?.energy : extended?.temperature) ?? []
                    : HealthTrendSeries.observations(records: snapshot.records, nights: snapshot.dashboard.nights,
                        energy: snapshot.dashboard.energyDays, metric: metric, now: now, calendar: calendar)
                let sources = Set(rows.map(\.source)).sorted()
                let source = chosenSource.flatMap { sources.contains($0) ? $0 : nil } ?? sources.first
                let slots = HealthTrendSeries.slots(rows, metric: metric, source: source ?? "",
                                                 period: period, now: now, calendar: calendar)
                // Resting rate may be measured on a different device; never overlay across sources.
                let rest = metric == .heart ? HealthTrendSeries.slots(
                    HealthTrendSeries.observations(records: snapshot.records, nights: [], energy: [],
                        metric: .resting, now: now, calendar: calendar), metric: .resting, source: source ?? "",
                    period: period, now: now, calendar: calendar) : []
                ScrollView {
                    VStack(alignment: .leading, spacing: 16) {
                        if metrics.count > 1 {
                            Picker(trendText("metric"), selection: Binding(
                                get: { metric }, set: { chosenMetric = $0; chosenSource = nil })) {
                                ForEach(metrics, id: \.self) { Text(trendText($0.rawValue)).tag($0) }
                            }.pickerStyle(.menu)
                        }
                        Text(trendText(metric.rawValue)).font(.title2.weight(.semibold))
                        Picker(trendText("title"), selection: $period) {
                            ForEach(HealthTrendPeriod.allCases, id: \.self) { Text(trendText($0.rawValue)).tag($0) }
                        }.pickerStyle(.segmented).modifier(TrendPeriodGlass())
                        if let source {
                            if sources.count > 1 {
                                Picker(trendText("source"), selection: Binding(get: { source }, set: { chosenSource = $0 })) {
                                    ForEach(sources, id: \.self) { Text(sourceLabel($0, in: sources)).tag($0) }
                                }.pickerStyle(.menu)
                            } else {
                                Text(trendText("source") + ": " + sourceLabel(source, in: sources))
                                    .font(.subheadline).foregroundStyle(.secondary)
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
                            TrendPlot(slots: slots, resting: rest, metric: metric, period: period, calendar: calendar)
                                .id([metric.rawValue, period.rawValue, source ?? ""].joined(separator: "/"))
                        }
                        if period == .day, !rows.isEmpty,
                           rows.contains(where: { $0.source == source && ($0.basis == .dayValue || $0.basis == .dayCounter) }) {
                            Text(trendText("dailyOnly")).font(.footnote).foregroundStyle(.secondary)
                        }
                    }.padding(16)
                }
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
    private func sourceLabel(_ id: String, in sources: [String]) -> String {
        let prefix = String(id.prefix { $0 != ":" })
        let peers = sources.filter { String($0.prefix { $0 != ":" }) == prefix }
        return trendText(prefix) + (peers.count > 1 ? " " + String((peers.firstIndex(of: id) ?? 0) + 1) : "")
    }
}

private struct TrendPlot: View {
    let slots: [HealthTrendSlot]
    let resting: [HealthTrendSlot]
    let metric: HealthTrendMetric
    let period: HealthTrendPeriod
    let calendar: Calendar
    @State private var selection: Int?
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    var body: some View {
        let shown = slots.compactMap(\.value)
        VStack(alignment: .leading, spacing: 14) {
            if shown.isEmpty {
                Label(trendText("noData"), systemImage: "chart.xyaxis.line")
                    .foregroundStyle(.secondary).frame(maxWidth: .infinity, minHeight: 150)
            } else if let first = slots.first, let end = slots.last?.end {
                Chart {
                    ForEach(slots) { slot in
                        if let y = slot.value {
                            if metric.additive {
                                BarMark(x: .value("Time", slot.id.addingTimeInterval(slot.end.timeIntervalSince(slot.id)/2)),
                                        y: .value("Value",y), width: .ratio(0.84)).foregroundStyle(Color.accentColor.opacity(0.82))
                            } else if metric == .heart, let lower = slot.minimum, let upper = slot.maximum {
                                BarMark(x: .value("Time",slot.id), yStart: .value("Min",lower), yEnd: .value("Max",upper), width: .fixed(5))
                                    .foregroundStyle(.pink)
                                PointMark(x: .value("Time",slot.id),y: .value("Value",y)).foregroundStyle(.pink)
                            } else {
                                if metric == .energy {
                                    AreaMark(x: .value("Time",slot.id), yStart: .value("Base",0.0), yEnd: .value("Value",y),
                                             series: .value("Run",slot.run)).foregroundStyle(LinearGradient(colors: [Color.accentColor.opacity(0.28), Color.accentColor.opacity(0.02)], startPoint: .top, endPoint: .bottom))
                                }
                                LineMark(x: .value("Time",slot.id),y: .value("Value",y),series: .value("Run",slot.run))
                                    .foregroundStyle(Color.accentColor)
                                PointMark(x: .value("Time",slot.id),y: .value("Value",y)).symbolSize(15)
                                    .foregroundStyle(Color.accentColor)
                            }
                        }
                    }
                    ForEach(resting) { slot in
                        if let y = slot.value {
                            LineMark(x: .value("Time",slot.id), y: .value("Resting",y), series: .value("Run","rest-\(slot.run)"))
                                .foregroundStyle(.blue)
                            PointMark(x: .value("Time",slot.id), y: .value("Resting",y)).foregroundStyle(.blue)
                        }
                    }
                    if let selection, slots.indices.contains(selection) {
                        RuleMark(x: .value("Time",slots[selection].id)).foregroundStyle(.secondary)
                            .lineStyle(StrokeStyle(lineWidth:1,dash:[3,3]))
                    }
                }
                .chartXScale(domain:first.id...end)
                .chartLegend(.hidden)
                .frame(height:200)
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
                if resting.contains(where: { $0.value != nil }) {
                    Label(trendText("resting"), systemImage: "circle.fill").font(.caption).foregroundStyle(.blue)
                }
                if let selection, slots.indices.contains(selection) {
                    let item = slots[selection]
                    Text(slotLabel(item.id) + " · " + selectedLabel(item))
                        .font(.callout.monospacedDigit())
                }
                HStack {
                    statistic("minimum", slots.compactMap(\.minimum).min())
                    statistic("average", shown.reduce(0,+) / Double(shown.count))
                    statistic("maximum", slots.compactMap(\.maximum).max())
                }
            }
        }
        .padding(14).background { chartBackground }
        .accessibilityAction(named: Text(trendText("selected"))) {
            selection = slots.isEmpty ? nil : ((selection ?? -1) + 1) % slots.count
        }
    }
    @ViewBuilder private var chartBackground: some View {
        if reduceTransparency {
            RoundedRectangle(cornerRadius:18).fill(Color(uiColor:.secondarySystemGroupedBackground))
        } else {
            #if compiler(>=6.2)
            if #available(iOS 26.0, *) {
                RoundedRectangle(cornerRadius:18).fill(Color.clear).glassEffect(.regular, in:.rect(cornerRadius:18))
            } else {
                RoundedRectangle(cornerRadius:18).fill(.thinMaterial)
            }
            #else
            RoundedRectangle(cornerRadius:18).fill(.thinMaterial)
            #endif
        }
    }
    private func statistic(_ key: String,_ value: Double?) -> some View {
        VStack(alignment:.leading,spacing:4) {
            Text(trendText(key)).font(.caption).foregroundStyle(.secondary)
            Text(value.map(valueLabel) ?? "—").font(.callout.weight(.semibold)).monospacedDigit()
        }.frame(maxWidth:.infinity,alignment:.leading)
    }
    private func selectedLabel(_ slot: HealthTrendSlot) -> String {
        if metric == .heart, let low = slot.minimum, let high = slot.maximum, low != high {
            return valueLabel(low) + " – " + valueLabel(high)
        }
        return slot.value.map(valueLabel) ?? trendText("noData")
    }
    private func valueLabel(_ value: Double) -> String {
        let digits = metric == .water ? 3 : (metric == .temp || metric == .phase ? 2 : 1)
        return value.formatted(.number.precision(.fractionLength(0...digits))) + (metric.unit.isEmpty ? "" : " " + metric.unit)
    }
    private func slotLabel(_ date: Date) -> String {
        let f = DateFormatter(); f.calendar = calendar; f.timeZone = calendar.timeZone
        // Include offset so the repeated autumn hour is distinguishable.
        f.setLocalizedDateFormatFromTemplate(period == .day ? "MMM d HH:mm O" : "MMM d")
        return f.string(from: date)
    }
}

private struct TrendPeriodGlass: ViewModifier {
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency
    @ViewBuilder func body(content: Content) -> some View {
        #if compiler(>=6.2)
        if #available(iOS 26.0, *), !reduceTransparency {
            content.padding(3).glassEffect(.regular, in: .capsule)
        } else {
            content
        }
        #else
        content
        #endif
    }
}
