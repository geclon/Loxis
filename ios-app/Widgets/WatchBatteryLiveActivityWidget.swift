import ActivityKit
import SwiftUI
import WidgetKit

struct WatchBatteryLiveActivityWidget: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: WatchBatteryActivityAttributes.self) { context in
            let reading = presentation(context)
            VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 10) {
                    ChargeMark(reading: reading, size: 38)
                        .accessibilityHidden(true)
                    VStack(alignment: .leading, spacing: 2) {
                        Text("watch.battery.live_activity_title").font(.headline)
                        if let power = reading.power {
                            PowerCaption(power: power)
                        }
                    }
                    Spacer(minLength: 6)
                    Percentage(reading: reading)
                        .font(.title2.weight(.semibold))
                }
                if let level = reading.level {
                    CapacityRail(level: level, color: reading.tint)
                }
            }
            .padding(.horizontal, 16).padding(.vertical, 12)
            .accessibilityElement(children: .combine)
            .modifier(BatteryMotionPolicy())
        } dynamicIsland: { context in
            let reading = presentation(context)
            return DynamicIsland {
                DynamicIslandExpandedRegion(.leading) {
                    ChargeMark(reading: reading, size: 33)
                        .accessibilityHidden(true)
                        .padding(.leading, 2)
                        .modifier(BatteryMotionPolicy())
                }
                DynamicIslandExpandedRegion(.trailing) {
                    Percentage(reading: reading)
                        .font(.title.weight(.semibold))
                        .padding(.trailing, 2)
                        .modifier(BatteryMotionPolicy())
                }
                DynamicIslandExpandedRegion(.bottom) {
                    VStack(alignment: .leading, spacing: 7) {
                        // Long localizations (e.g. charging paused) and large text
                        // reflow instead of squeezing the title against a badge.
                        ViewThatFits(in: .horizontal) {
                            HStack {
                                Text("watch.battery.live_activity_title").font(.subheadline.weight(.semibold))
                                    .fixedSize()
                                Spacer(minLength: 8)
                                if let power = reading.power { PowerCaption(power: power).fixedSize() }
                            }
                            VStack(alignment: .leading, spacing: 2) {
                                Text("watch.battery.live_activity_title").font(.subheadline.weight(.semibold))
                                if let power = reading.power { PowerCaption(power: power) }
                            }
                        }
                        if let level = reading.level {
                            CapacityRail(level: level, color: reading.tint)
                        }
                    }
                    .padding(.horizontal, 2)
                    .accessibilityElement(children: .combine)
                    .modifier(BatteryMotionPolicy())
                }
            } compactLeading: {
                ChargeMark(reading: reading, size: 22)
                    .accessibilityLabel(Text("watch.battery.live_activity_title"))
                    .accessibilityValue(Text(reading.power?.label ?? ""))
                    .modifier(BatteryMotionPolicy())
            } compactTrailing: {
                Percentage(reading: reading)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(reading.tint)
                    .modifier(BatteryMotionPolicy())
            } minimal: {
                ChargeMark(reading: reading, size: 23)
                    .accessibilityLabel(Text("watch.battery.live_activity_title"))
                    .accessibilityValue(spokenLevel(reading))
                    .modifier(BatteryMotionPolicy())
            }
            .keylineTint(reading.tint)
        }
    }

    private func presentation(_ context: ActivityViewContext<WatchBatteryActivityAttributes>) -> WatchChargePresentation {
        let state = context.state
        return .init(level: state.level, isCharging: state.isCharging,
                     chargingStatus: state.chargingStatus, externalPower: state.externalPower,
                     stale: context.isStale)
    }
}

private extension WatchChargePresentation {
    var tint: Color {
        switch accent {
        case .normal: return .cyan
        case .powered: return .mint
        case .low: return .orange
        case .critical: return .red
        case .neutral: return .secondary
        }
    }
}

private extension WatchChargePresentation.Power {
    var label: LocalizedStringKey {
        switch self {
        case .charging: return "watch.battery.charging"
        case .full: return "watch.battery.full"
        case .paused: return "watch.battery.paused"
        case .onCharger: return "watch.battery.on_charger"
        case .onBattery: return "watch.battery.on_battery"
        }
    }

    var symbol: String? {
        switch self {
        case .charging: return "bolt.fill"
        case .full: return "checkmark"
        case .paused: return "pause.fill"
        case .onCharger: return "powerplug.fill"
        case .onBattery: return nil
        }
    }
}

private func spokenLevel(_ reading: WatchChargePresentation) -> Text {
    if let level = reading.level {
        return Text(Double(level) / 100, format: .percent.precision(.fractionLength(0)))
    }
    return Text("watch.battery.unknown")
}

private struct PowerCaption: View {
    let power: WatchChargePresentation.Power
    var body: some View {
        Text(power.label)
            .font(.caption.weight(.medium))
            .foregroundStyle(.secondary)
            .fixedSize(horizontal: false, vertical: true)
    }
}

private struct Percentage: View {
    let reading: WatchChargePresentation
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.isLuminanceReduced) private var dimmed

    private var transition: ContentTransition {
        guard !reduceMotion && !dimmed else { return .identity }
        if #available(iOS 17.0, *), let level = reading.level {
            return .numericText(value: Double(level))
        }
        return .opacity
    }

    var body: some View {
        Group {
            if reading.level != nil { spokenLevel(reading) }
            else { Text(verbatim: "—").accessibilityLabel(Text("watch.battery.unknown")) }
        }
        .monospacedDigit()
        .lineLimit(1)
        .minimumScaleFactor(0.8)
        .contentTransition(transition)
        .animation(reduceMotion || dimmed ? nil : .easeOut(duration: 0.32), value: reading.level)
    }
}

/// Native vector silhouette: the bezel is the measured charge, the hands
/// morph into a power glyph on actual state changes. No timeline or timer.
private struct ChargeMark: View {
    let reading: WatchChargePresentation
    let size: CGFloat
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.isLuminanceReduced) private var dimmed

    var body: some View {
        let face = size * 0.76
        let line = max(1.65, size * 0.08)
        let symbol = reading.power?.symbol ?? (reading.level == nil ? "minus" : "clock")
        ZStack {
            VStack(spacing: 0) {
                Capsule().frame(width: size * 0.31, height: size * 0.14)
                Spacer(minLength: 0)
                Capsule().frame(width: size * 0.31, height: size * 0.14)
            }
            .foregroundStyle(.secondary)
            Circle().stroke(.secondary.opacity(0.35), lineWidth: line)
                .frame(width: face, height: face)
            if let level = reading.level, level > 0 {
                Circle().trim(from: 0, to: CGFloat(level) / 100)
                    .stroke(reading.tint, style: StrokeStyle(lineWidth: line, lineCap: .round))
                    .rotationEffect(.degrees(-90))
                    .frame(width: face, height: face)
            }
            Image(systemName: symbol)
                .font(.system(size: size * 0.38, weight: .semibold))
                .foregroundStyle(.primary)
                .contentTransition(glyphTransition)
        }
        .frame(width: size, height: size)
        .animation(reduceMotion || dimmed ? nil : .easeInOut(duration: 0.36), value: reading)
        .accessibilityElement(children: .ignore)
    }

    private var glyphTransition: ContentTransition {
        guard !reduceMotion && !dimmed else { return .identity }
        if #available(iOS 17.0, *) { return .symbolEffect(.replace) }
        return .opacity
    }
}

private struct CapacityRail: View {
    let level: Int
    let color: Color
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.isLuminanceReduced) private var dimmed

    var body: some View {
        GeometryReader { proxy in
            ZStack(alignment: .leading) {
                Capsule().fill(.secondary.opacity(0.22))
                Capsule().fill(color)
                    .frame(width: proxy.size.width * CGFloat(level) / 100)
            }
        }
        .frame(height: 5)
        .animation(reduceMotion || dimmed ? nil : .easeOut(duration: 0.42), value: level)
        .accessibilityHidden(true) // The neighboring percentage already speaks this value.
    }
}

private struct BatteryMotionPolicy: ViewModifier {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.isLuminanceReduced) private var dimmed
    func body(content: Content) -> some View {
        content.transaction { transaction in
            if reduceMotion || dimmed {
                transaction.animation = nil
                transaction.disablesAnimations = true
            }
        }
    }
}
