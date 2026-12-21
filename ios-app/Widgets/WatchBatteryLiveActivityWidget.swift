import ActivityKit
import SwiftUI
import WidgetKit

@main
struct WatchBatteryLiveActivityWidget: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: WatchBatteryActivityAttributes.self) { context in
            HStack(spacing: 12) {
                watchIcon(size: 24)
                    .accessibilityHidden(true)
                Text("watch.battery.live_activity_title")
                    .font(.headline)
                Spacer(minLength: 8)
                BatteryReading(state: context.state, isStale: context.isStale)
                    .font(.title3.weight(.semibold))
            }
            .padding()
        } dynamicIsland: { context in
            DynamicIsland {
                DynamicIslandExpandedRegion(.leading) {
                    watchIcon(size: 24)
                        .accessibilityHidden(true)
                }
                DynamicIslandExpandedRegion(.trailing) {
                    BatteryReading(state: context.state, isStale: context.isStale)
                        .font(.title3.weight(.semibold))
                }
                DynamicIslandExpandedRegion(.bottom) {
                    Text("watch.battery.live_activity_title")
                        .font(.subheadline)
                }
            } compactLeading: {
                watchIcon(size: 18)
                    .accessibilityLabel(Text("watch.battery.live_activity_title"))
            } compactTrailing: {
                BatteryReading(state: context.state, isStale: context.isStale)
                    .font(.caption.weight(.semibold))
            } minimal: {
                BatteryReading(state: context.state, isStale: context.isStale)
                    .font(.caption2.weight(.semibold))
            }
        }
    }

    private func watchIcon(size: CGFloat) -> some View {
        Image("RoundWatch")
            .renderingMode(.template)
            .resizable()
            .scaledToFit()
            .frame(width: size, height: size)
    }
}

private struct BatteryReading: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.isLuminanceReduced) private var isLuminanceReduced
    let state: WatchBatteryActivityAttributes.ContentState
    let isStale: Bool

    private var animatesUpdates: Bool { !reduceMotion && !isLuminanceReduced }

    private var powerIndicator: (symbol: String, label: LocalizedStringKey)? {
        guard !isStale else { return nil }
        if state.isCharging {
            return ("bolt.fill", "watch.battery.charging")
        }
        switch state.chargingStatus {
        case 2 where state.externalPower != false:
            return ("battery.100", "watch.battery.full")
        case 3:
            return ("powerplug.fill", "watch.battery.paused")
        default:
            return state.externalPower == true ? ("powerplug.fill", "watch.battery.on_charger") : nil
        }
    }

    var body: some View {
        HStack(spacing: 3) {
            if let powerIndicator {
                Image(systemName: powerIndicator.symbol)
                    .imageScale(.small)
                    .accessibilityLabel(Text(powerIndicator.label))
                    .contentTransition(symbolTransition)
                    .transition(indicatorTransition)
            }
            levelReading
                .monospacedDigit()
                .lineLimit(1)
                .minimumScaleFactor(0.7)
                .layoutPriority(1)
        }
        .animation(animatesUpdates ? .easeOut(duration: 0.25) : nil, value: powerIndicator?.symbol)
        .animation(animatesUpdates ? .easeInOut(duration: 0.3) : nil, value: state.level)
    }

    @ViewBuilder
    private var levelReading: some View {
        if !isStale, let level = state.level {
            Text(Double(level) / 100, format: .percent.precision(.fractionLength(0)))
                .contentTransition(percentageTransition(level))
                .transition(animatesUpdates ? .opacity : .identity)
        } else {
            Text("–")
                .accessibilityLabel(Text("watch.battery.unknown"))
                .transition(animatesUpdates ? .opacity : .identity)
        }
    }

    private var indicatorTransition: AnyTransition {
        guard animatesUpdates else { return .identity }
        return .asymmetric(
            insertion: .scale(scale: 0.8, anchor: .trailing).combined(with: .opacity),
            removal: .opacity
        )
    }

    private var symbolTransition: ContentTransition {
        guard animatesUpdates else { return .identity }
        if #available(iOS 17.0, *) { return .symbolEffect(.replace) }
        return .opacity
    }

    private func percentageTransition(_ level: Int) -> ContentTransition {
        guard animatesUpdates else { return .identity }
        if #available(iOS 17.0, *) { return .numericText(value: Double(level)) }
        return .opacity
    }
}
