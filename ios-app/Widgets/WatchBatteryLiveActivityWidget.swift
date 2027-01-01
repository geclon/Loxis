import ActivityKit
import SwiftUI
import WidgetKit

struct WatchBatteryLiveActivityWidget: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: WatchBatteryActivityAttributes.self) { context in
            let reading = presentation(context)
            VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 10) {
                    ChargeMark(reading: reading, size: 30)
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
                    ChargeMark(reading: reading, size: 28)
                        .frame(minHeight: 34, alignment: .center)
                        .accessibilityHidden(true)
                        .padding(.leading, 2)
                        .modifier(BatteryMotionPolicy())
                }
                DynamicIslandExpandedRegion(.trailing) {
                    Percentage(reading: reading)
                        .font(.title.weight(.semibold))
                        .frame(minHeight: 34, alignment: .center)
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
                ChargeMark(reading: reading, size: 20, emphasizesState: true)
                    .accessibilityLabel(Text("watch.battery.live_activity_title"))
                    .accessibilityValue(Text(reading.power?.label ?? ""))
                    .modifier(BatteryMotionPolicy())
            } compactTrailing: {
                Percentage(reading: reading)
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(reading.tint)
                    .modifier(BatteryMotionPolicy())
            } minimal: {
                ChargeMark(reading: reading, size: 20, emphasizesState: true)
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

/// Reuse the round Wear OS watch from the shared asset catalog.
/// The percentage and rail show the measured charge; the watch mark does not
/// draw a second progress ring or replace the clock face with a power glyph.
private struct ChargeMark: View {
    let reading: WatchChargePresentation
    let size: CGFloat
    var emphasizesState = false
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.isLuminanceReduced) private var dimmed

    private var foreground: Color {
        if emphasizesState { return reading.tint }
        return reading.accent == .neutral ? .secondary : .primary
    }

    var body: some View {
        Image("RoundWatch")
            .renderingMode(.template)
            .resizable()
            .scaledToFit()
            .frame(width: size, height: size)
            .foregroundStyle(foreground)
            .animation(reduceMotion || dimmed ? nil : .easeInOut(duration: 0.24), value: reading.accent)
            .accessibilityElement(children: .ignore)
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
