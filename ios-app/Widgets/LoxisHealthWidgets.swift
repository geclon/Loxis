import SwiftUI
import WidgetKit

@main
struct LoxisWidgetBundle: WidgetBundle {
    var body: some Widget {
        WatchBatteryLiveActivityWidget()
        HealthStepsWidget()
        HealthScoresWidget()
        HealthVitalsWidget()
    }
}

enum HealthWidgetMetric: Int {
    case steps, scores, vitals
    var kind: String { HealthWidgetDisk.kinds[rawValue] }
    var title: LocalizedStringKey {
        switch self { case .steps: return "health.widget.steps"; case .scores: return "health.widget.scores"; case .vitals: return "health.widget.vitals" }
    }
    var detail: LocalizedStringKey {
        switch self { case .steps: return "health.widget.steps_desc"; case .scores: return "health.widget.scores_desc"; case .vitals: return "health.widget.vitals_desc" }
    }
    var families: [WidgetFamily] {
        switch self { case .steps: return [.systemSmall, .systemMedium, .accessoryCircular, .accessoryRectangular]
        case .scores: return [.systemSmall, .systemMedium, .accessoryRectangular]
        case .vitals: return [.systemMedium] }
    }
    var symbol: String {
        switch self { case .steps: return "figure.walk"; case .scores: return "moon.stars.fill"; case .vitals: return "heart.fill" }
    }
}

struct HealthWidgetEntry: TimelineEntry {
    var date: Date
    var snapshot: HealthWidgetSnapshot?
}
struct HealthWidgetProvider: TimelineProvider {
    func placeholder(in context: Context) -> HealthWidgetEntry { .init(date: Date(), snapshot: nil) }
    func getSnapshot(in context: Context, completion: @escaping (HealthWidgetEntry) -> Void) {
        let now = Date()
        guard !context.isPreview, let p = HealthWidgetDisk.read() else { completion(.init(date: now, snapshot: nil)); return }
        let entry = HealthWidgetEntry(date: now, snapshot: p.snapshot.visible(at: now, calendar: .current))
        completion(p.checked(entry, current: HealthWidgetDisk.currentGeneration) ?? .init(date: now, snapshot: nil))
    }
    func getTimeline(in context: Context, completion: @escaping (Timeline<HealthWidgetEntry>) -> Void) {
        let now = Date(), c = Calendar.current
        let empty = Timeline(entries: [HealthWidgetEntry(date: now, snapshot: nil)], policy: .never)
        guard !context.isPreview, let p = HealthWidgetDisk.read() else { completion(empty); return }
        let dates = [now] + p.snapshot.expirations.filter { $0 > now }
        let timeline = Timeline(entries: dates.map { HealthWidgetEntry(date: $0, snapshot: p.snapshot.visible(at: $0, calendar: c)) }, policy: .never)
        completion(p.checked(timeline, current: HealthWidgetDisk.currentGeneration) ?? empty)
    }
}
// Widget requires init(); distinct zero-argument widget types also give
// WidgetBundle a stable concrete type for each existing kind.
struct HealthStepsWidget: Widget {
    var body: some WidgetConfiguration { healthWidgetConfiguration(.steps) }
}
struct HealthScoresWidget: Widget {
    var body: some WidgetConfiguration { healthWidgetConfiguration(.scores) }
}
struct HealthVitalsWidget: Widget {
    var body: some WidgetConfiguration { healthWidgetConfiguration(.vitals) }
}
@MainActor
private func healthWidgetConfiguration(_ metric: HealthWidgetMetric) -> some WidgetConfiguration {
    StaticConfiguration(kind: metric.kind, provider: HealthWidgetProvider()) { entry in
        SummaryView(metric: metric, entry: entry)
    }.configurationDisplayName(Text(metric.title)).description(Text(metric.detail)).supportedFamilies(metric.families)
}
private struct SummaryView: View {
    @Environment(\.widgetFamily) var family
    let metric: HealthWidgetMetric
    let entry: HealthWidgetEntry
    var s: HealthWidgetSnapshot? { entry.snapshot }
    var value: Int? {
        switch metric { case .steps: return s?.steps; case .scores: return s?.energy; case .vitals: return s?.heartRate }
    }
    func number(_ n: Int?) -> Text { n.map { Text($0, format: .number) } ?? Text(verbatim: "—") }
    var stepFraction: Double? {
        guard let n = s?.steps, let goal = s?.goal, goal > 0 else { return nil }
        return min(1, Double(n) / Double(goal))
    }
    @ViewBuilder var ring: some View {
        ZStack {
            Circle().stroke(lineWidth: 3).opacity(0.22)
            if let stepFraction {
                Circle().trim(from: 0, to: CGFloat(stepFraction))
                    .stroke(style: StrokeStyle(lineWidth: 3, lineCap: .round)).rotationEffect(.degrees(-90))
            }
            if family == .accessoryCircular {
                number(value).font(.caption2.bold()).lineLimit(1).minimumScaleFactor(0.45).padding(4)
            } else { Image(systemName: metric.symbol).widgetAccentable() }
        }.accessibilityElement(children: .ignore).accessibilityLabel(Text(metric.title) + Text(": ") + number(value))
    }
    @ViewBuilder var content: some View {
        if family == .accessoryCircular { ring }
        else if metric == .scores {
            VStack(alignment: .leading, spacing: 3) {
                HStack { Label("health.widget.energy", systemImage: "bolt.fill"); Spacer(minLength: 2); number(s?.energy).bold() }
                HStack { Label("health.widget.sleep", systemImage: "moon.fill"); Spacer(minLength: 2); number(s?.sleep).bold() }
            }.font(family == .accessoryRectangular ? .caption : .subheadline)
                .lineLimit(1).minimumScaleFactor(0.7)
        } else if metric == .vitals {
            HStack {
                VStack(alignment: .leading) {
                    Label("health.widget.hr", systemImage: "heart.fill").font(.caption)
                    HStack(alignment: .firstTextBaseline) {
                        number(s?.heartRate).font(.title2.bold())
                        if s?.heartRate != nil { Text("health.widget.bpm").font(.caption) }
                    }
                    if let t = s?.heartAt { Text(t, style: .time).font(.caption2) }
                }; Spacer()
                VStack(alignment: .leading) {
                    Label("health.widget.battery", systemImage: "battery.75").font(.caption)
                    if let b = s?.battery { Text(Double(b) / 100, format: .percent).font(.title2.bold()) }
                    else { Text(verbatim: "—").font(.title2) }
                    if let t = s?.batteryAt { Text(t, style: .time).font(.caption2) }
                }
            }
        } else {
            VStack(alignment: .leading, spacing: family == .accessoryRectangular ? 1 : 5) {
                Label { Text(metric.title) } icon: { Image(systemName: metric.symbol).widgetAccentable() }
                    .font(.caption).lineLimit(1)
                HStack {
                    number(value).font(family == .accessoryRectangular ? .headline : .title.bold())
                    if metric == .steps, let goal = s?.goal, s?.steps != nil {
                        Text(verbatim: "/"); number(goal).font(.caption).foregroundStyle(.secondary)
                    }
                    if metric == .steps, family != .accessoryRectangular {
                        Spacer(minLength: 2); ring.frame(width: 30, height: 30).accessibilityHidden(true)
                    }
                }.lineLimit(1).minimumScaleFactor(0.55)
                if family != .accessoryRectangular {
                    if value == nil { Text("health.widget.empty").font(.caption2).foregroundStyle(.secondary) }
                    else if let t = s?.updated {
                        HStack(spacing: 3) { Text("health.widget.updated"); Text(t, style: .time) }
                            .font(.caption2).foregroundStyle(.secondary)
                    }
                }
            }.frame(maxWidth: .infinity, alignment: .leading)
        }
    }
    @ViewBuilder var body: some View {
        #if compiler(>=6.2)
        if #available(iOSApplicationExtension 26, *) {
            content.privacySensitive().containerBackground(for: .widget) {
                if family == .systemSmall || family == .systemMedium {
                    Color.clear.glassEffect(.regular, in: .rect(cornerRadius: 20))
                } else { Color.clear }
            }
        } else { legacyBody }
        #else
        legacyBody
        #endif
    }
    @ViewBuilder private var legacyBody: some View {
        if #available(iOSApplicationExtension 17, *) {
            content.privacySensitive().containerBackground(for: .widget) { Color.clear }
        } else { content.privacySensitive().padding(4) }
    }
}
