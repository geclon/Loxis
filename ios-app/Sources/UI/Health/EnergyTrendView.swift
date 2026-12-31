import Charts
import SwiftUI
import UIKit

struct EnergyTrendSlot: Identifiable {
    let index: Int
    let date: Date
    let zone: TimeZone
    let day: EnergyDashboardDay?

    var id: Int { index }

    func formatted(_ format: Date.FormatStyle) -> String {
        SleepFormat.date(date, style: format, timeZone: zone)
    }

    static func week(days: [EnergyDashboardDay], now: Date = Date()) -> [Self] {
        func zone(for day: EnergyDashboardDay) -> TimeZone {
            (day.timeZoneIdentifier ?? day.result?.timeZoneIdentifier)
                .flatMap(TimeZone.init(identifier:)) ?? .current
        }
        // The engine returns slots in civil-date order, including across time zones.
        if days.count == 7 {
            return days.enumerated().map { index, day in
                Self(index: index, date: day.id, zone: zone(for: day), day: day)
            }
        }
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = days.last.map { zone(for: $0) } ?? .current
        let today = calendar.startOfDay(for: days.last?.id ?? now)
        return (0..<7).compactMap { index in
            guard let date = calendar.date(byAdding: .day, value: index - 6, to: today) else { return nil }
            let components = calendar.dateComponents([.year, .month, .day], from: date)
            let day = days.first { day in
                var local = calendar
                local.timeZone = zone(for: day)
                return local.dateComponents([.year, .month, .day], from: day.id) == components
            }
            return Self(index: index, date: day?.id ?? date, zone: day.map { zone(for: $0) } ?? calendar.timeZone, day: day)
        }
    }
}

struct EnergyTrendView: View {
    let slots: [EnergyTrendSlot]
    let selection: Int
    let select: (EnergyTrendSlot) -> Void

    @State private var preview: Int?
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency

    private struct ScoredSlot: Identifiable {
        let slot: EnergyTrendSlot
        let score: Int
        let series: Int
        var id: Int { slot.id }
    }

    private var plotted: [ScoredSlot] {
        var segment = 0
        return slots.compactMap { slot in
            guard let score = slot.day?.displayedScore else {
                segment += 1
                return nil
            }
            return ScoredSlot(slot: slot, score: score, series: segment)
        }
    }

    private var highlighted: Int { preview ?? selection }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(LoxisL10n.tr(plotted.isEmpty ? "health.trend.day" : "health.energy.trend"))
                .font(.headline)
                .accessibilityAddTraits(.isHeader)
            if !plotted.isEmpty {
                chart
            } else {
                // A selected day is not a score: do not draw a full-height bar at 100 on an empty plot.
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 4) {
                        ForEach(slots) { slot in
                            Button { select(slot) } label: {
                                Text(slot.formatted(.dateTime.day()))
                                    .font(.subheadline.weight(.semibold).monospacedDigit())
                                    .frame(minWidth: 44, minHeight: 44)
                                    .background(slot.index == selection ? Color.blue.opacity(0.13) : .clear, in: Capsule())
                            }
                            .buttonStyle(.plain)
                            .accessibilityLabel(slot.formatted(.dateTime.weekday(.wide).month(.wide).day()))
                            .accessibilityAddTraits(slot.index == selection ? .isSelected : [])
                        }
                    }
                }
            }
        }
        .healthCard()
    }

    private var chart: some View {
        Chart {
            // Establish a plot even when all seven scores are missing.
            RuleMark(x: .value(LoxisL10n.tr("health.trend.day"), 0.0))
                .foregroundStyle(Color.clear)
            ForEach(plotted) { point in
                LineMark(x: .value(LoxisL10n.tr("health.trend.day"), Double(point.slot.index)),
                         y: .value(LoxisL10n.tr("health.sleep.ui.score"), point.score),
                         series: .value(LoxisL10n.tr("health.energy.chart.segment"), point.series))
                    .lineStyle(StrokeStyle(lineWidth: 2, lineCap: .round, lineJoin: .round))
                    .foregroundStyle(Color.blue.opacity(0.7))
                PointMark(x: .value(LoxisL10n.tr("health.trend.day"), Double(point.slot.index)),
                          y: .value(LoxisL10n.tr("health.sleep.ui.score"), point.score))
                    .symbolSize(point.slot.index == highlighted ? 88 : 30)
                    .foregroundStyle(point.slot.index == highlighted ? Color.blue : Color.secondary)
            }
        }
        .chartXScale(domain: -0.5...6.5)
        .chartYScale(domain: 0...105)
        .chartXAxis {
            AxisMarks(values: slots.map { Double($0.index) }) { value in
                if let position = value.as(Double.self),
                   let slot = slots.first(where: { $0.index == Int(position.rounded()) }) {
                    AxisValueLabel {
                        Text(slot.formatted(.dateTime.day()))
                            .font(.caption2.monospacedDigit())
                            .fontWeight(slot.index == highlighted ? .bold : .regular)
                            .foregroundStyle(slot.index == highlighted ? Color.primary : Color.secondary)
                    }
                }
            }
        }
        .chartYAxis {
            AxisMarks(position: .trailing, values: [0, 50, 100]) {
                AxisGridLine().foregroundStyle(Color.secondary.opacity(0.16))
                AxisValueLabel()
            }
        }
        .chartBackground { proxy in
            GeometryReader { geometry in
                let plot = geometry[proxy.plotAreaFrame]
                if let x = proxy.position(forX: Double(highlighted)) {
                    Capsule()
                        .fill(reduceTransparency
                              ? Color(uiColor: .systemGray4) : Color.blue.opacity(0.18))
                        .frame(width: max(1, min(30, plot.width / 8)), height: plot.height)
                        .position(x: plot.minX + x, y: plot.midY)
                }
            }
        }
        .chartOverlay { proxy in
            GeometryReader { geometry in
                let plot = geometry[proxy.plotAreaFrame]
                EnergyChartInput { location, phase in
                    if phase == .cancelled {
                        preview = nil
                        return
                    }
                    let x = min(max(location.x - plot.minX, 0), max(0, plot.width - 0.001))
                    guard let value = proxy.value(atX: x, as: Double.self),
                          let slot = slots.min(by: { abs(Double($0.index) - value) < abs(Double($1.index) - value) })
                    else {
                        if phase != .dragging { preview = nil }
                        return
                    }
                    if slot.index != highlighted { UISelectionFeedbackGenerator().selectionChanged() }
                    if phase == .dragging {
                        preview = slot.index
                    } else {
                        preview = nil
                        if selection != slot.index { select(slot) }
                    }
                }
                .accessibilityHidden(true)
            }
        }
        .frame(height: 120)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(LoxisL10n.tr("health.energy.trend"))
        .accessibilityValue(selectionDescription)
        .accessibilityAdjustableAction { direction in
            let offset: Int
            switch direction {
            case .increment: offset = 1
            case .decrement: offset = -1
            @unknown default: return
            }
            if let slot = slots.first(where: { $0.index == selection + offset }) { select(slot) }
        }
    }

    private var selectionDescription: String {
        guard let slot = slots.first(where: { $0.index == selection }) else { return "" }
        let date = slot.formatted(.dateTime.weekday(.wide).month(.wide).day())
        let score = slot.day?.displayedScore.map {
            LoxisL10n.tr("health.energy.accessibility.score", $0.formatted())
        } ?? LoxisL10n.tr("health.score.unavailable")
        return LoxisL10n.tr("health.energy.accessibility.day", date, score)
    }
}

private struct EnergyChartInput: UIViewRepresentable {
    enum Phase: Equatable { case tap, dragging, ended, cancelled }

    let onInput: (CGPoint, Phase) -> Void

    func makeCoordinator() -> Coordinator { Coordinator(onInput: onInput) }

    func makeUIView(context: Context) -> UIView {
        let view = UIView()
        let coordinator = context.coordinator
        let tap = UITapGestureRecognizer(target: coordinator, action: #selector(Coordinator.tap(_:)))
        let pan = UIPanGestureRecognizer(target: coordinator, action: #selector(Coordinator.pan(_:)))
        pan.maximumNumberOfTouches = 1
        pan.delegate = coordinator
        tap.require(toFail: pan)
        view.addGestureRecognizer(pan)
        view.addGestureRecognizer(tap)
        return view
    }

    func updateUIView(_ view: UIView, context: Context) {
        context.coordinator.onInput = onInput
    }

    final class Coordinator: NSObject, UIGestureRecognizerDelegate {
        var onInput: (CGPoint, Phase) -> Void

        init(onInput: @escaping (CGPoint, Phase) -> Void) {
            self.onInput = onInput
        }

        func gestureRecognizerShouldBegin(_ gestureRecognizer: UIGestureRecognizer) -> Bool {
            guard let pan = gestureRecognizer as? UIPanGestureRecognizer else { return true }
            let velocity = pan.velocity(in: pan.view)
            return abs(velocity.x) > abs(velocity.y)
        }

        func gestureRecognizer(_ gestureRecognizer: UIGestureRecognizer,
                               shouldRecognizeSimultaneouslyWith otherGestureRecognizer: UIGestureRecognizer) -> Bool {
            otherGestureRecognizer.view is UIScrollView
        }

        @objc func tap(_ gesture: UITapGestureRecognizer) {
            onInput(gesture.location(in: gesture.view), .tap)
        }

        @objc func pan(_ gesture: UIPanGestureRecognizer) {
            let phase: Phase
            switch gesture.state {
            case .began, .changed: phase = .dragging
            case .ended: phase = .ended
            case .cancelled, .failed: phase = .cancelled
            default: return
            }
            onInput(gesture.location(in: gesture.view), phase)
        }
    }
}
