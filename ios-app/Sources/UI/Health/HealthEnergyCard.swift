import SwiftUI

struct HealthEnergyCard: View {
    let day: EnergyDashboardDay

    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        Group {
            if typeSize.isAccessibilitySize {
                VStack(alignment: .leading, spacing: 12) {
                    HStack(spacing: 16) {
                        ring
                        Spacer(minLength: 0)
                        chevron
                    }
                    metadata
                }
            } else {
                HStack(spacing: 16) {
                    ring
                    metadata
                    Spacer(minLength: 0)
                    chevron
                }
            }
        }
        .foregroundStyle(.primary)
        .healthCard()
        .accessibilityElement(children: .combine)
    }

    private var ring: some View {
        let ringSize: CGFloat = typeSize.isAccessibilitySize ? 74 : 62
        return ZStack {
            Circle().stroke(Color.cyan.opacity(0.12), lineWidth: 6)
                .accessibilityHidden(true)
            if let score = day.displayedScore {
                Circle()
                    .trim(from: 0, to: CGFloat(score) / 100)
                    .stroke(LinearGradient(colors: [.cyan, .blue], startPoint: .leading, endPoint: .trailing),
                            style: StrokeStyle(lineWidth: 6, lineCap: .round))
                    .rotationEffect(.degrees(-90))
                    .animation(reduceMotion ? nil : .spring(response: 0.55, dampingFraction: 0.82), value: score)
                    .accessibilityHidden(true)
                Text(score.formatted())
                    .font(.system(size: typeSize.isAccessibilitySize ? 24 : 20, weight: .bold, design: .rounded).monospacedDigit())
                    .lineLimit(1)
                    .minimumScaleFactor(0.55)
                    .padding(.horizontal, 6)
                    .accessibilityLabel(LoxisL10n.tr("health.energy.accessibility.score", score.formatted()))
            } else {
                Image(systemName: "bolt.heart.fill")
                    .font(.title3.weight(.semibold))
                    .foregroundStyle(Color.blue.opacity(0.8))
                    .accessibilityHidden(true)
            }
        }
        .frame(width: ringSize, height: ringSize)
    }

    private var metadata: some View {
        VStack(alignment: .leading, spacing: 4) {
            if day.displayedScore != nil {
                if let tier = day.tier {
                    ViewThatFits(in: .horizontal) {
                        HStack(spacing: 6) {
                            title
                            tierBadge(tier)
                        }
                        .fixedSize(horizontal: true, vertical: false)
                        VStack(alignment: .leading, spacing: 4) {
                            title
                            tierBadge(tier)
                        }
                    }
                } else {
                    title
                }
                if day.delta != nil {
                    EnergyDeltaBadge(delta: day.delta)
                }
                if let insight = day.insight {
                    caption(insight.cardMessage)
                }
            } else {
                if let estimate = day.visibleEstimate {
                    Text(estimate.presentationTitle)
                        .font(.headline)
                    Text(estimate.value.formatted())
                        .font(.title2.bold().monospacedDigit())
                        .accessibilityLabel(LoxisL10n.tr("health.energy.accessibility.score", estimate.value.formatted()))
                    caption(estimate.coverageMessage)
                } else {
                    title
                    if day.recordedSignals != nil { caption(LoxisL10n.tr("health.energy.observations")) }
                    else if day.sleepNights > 0 || day.activityDays > 0 { caption(statusProgress) }
                    caption(day.availability.cardMessage)
                }
            }
        }
    }

    private var title: some View {
        Text(LoxisL10n.tr("health.energy.title")).font(.headline)
    }

    private func tierBadge(_ tier: EnergyTier) -> some View {
        Text(tier.label)
            .font(.caption2.weight(.semibold))
            .padding(.horizontal, 7)
            .padding(.vertical, 3)
            .background(tier.tint.opacity(0.16), in: Capsule())
    }

    private func caption(_ text: String) -> some View {
        Text(text)
            .font(.caption)
            .foregroundStyle(.secondary)
            .lineLimit(typeSize.isAccessibilitySize ? nil : 2)
    }

    private var statusProgress: String {
        let progress: String
        if day.activityDays > 0 && (day.sleepNights == 0 || day.sleepNights >= 7) {
            progress = LoxisL10n.tr("health.energy.card.days", Int64(day.activityDays))
        } else {
            progress = LoxisL10n.tr("health.energy.card.nights", Int64(day.sleepNights))
        }
        return LoxisL10n.tr("health.energy.card.status_progress", day.availability.status, progress)
    }

    private var chevron: some View {
        Image(systemName: "chevron.right")
            .foregroundStyle(.tertiary)
            .accessibilityHidden(true)
    }
}

struct EnergyUnavailableSummary: View {
    let day: EnergyDashboardDay

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            if day.sleepNights > 0 {
                LabeledContent(LoxisL10n.tr("health.energy.sleep_history"),
                               value: LoxisL10n.tr("health.energy.sleep_progress", Int64(day.sleepNights)))
            }
            if day.activityDays > 0 {
                LabeledContent(LoxisL10n.tr("health.energy.activity_history"),
                               value: LoxisL10n.tr("health.energy.activity_progress", Int64(day.activityDays)))
            }
            Text(day.availability.message)
                .foregroundStyle(.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }
        .font(.subheadline)
    }


}

// Shared by the tile, card, and detail. An observed interval never grants a
// confirmed night, and its coverage percentage is not a probability/confidence.
extension EnergyOvernightEstimate {
    var presentationTitle: String {
        LoxisL10n.tr(recordedSleepMinutes != nil && !includesHR ? "health.energy.interval.duration" :
            "health.energy.overnight.title")
    }

    var coverageMessage: String {
        if let minutes = recordedSleepMinutes, let percent = observedCoveragePercent {
            return LoxisL10n.tr("health.energy.interval.coverage", Int64(minutes), Int64(percent))
        }
        if let percent = observedCoveragePercent {
            return LoxisL10n.tr("health.energy.overnight.observedCoverage", Int64(percent), Int64(nights))
        }
        return LoxisL10n.tr("health.energy.overnight.coverage", Int64(factorCount), Int64(nights))
    }
}

extension EnergyAvailability {
    var status: String {
        self == .buildingBaseline ? LoxisL10n.tr("health.energy.card.baseline") : LoxisL10n.tr("health.score.unavailable")
    }

    var message: String {
        if self == .missingCompletion {
            return LoxisL10n.tr("health.score.sleep_reason.missingCompletion")
        }
        return LoxisL10n.tr("health.energy.reason." + rawValue)
    }

    fileprivate var cardMessage: String {
        switch self {
        case .missingEvidence, .buildingBaseline, .activityUnsupported:
            return LoxisL10n.tr("health.energy.card.reason." + rawValue)
        default:
            return message
        }
    }
}

extension EnergyInsight {
    var message: String {
        switch kind {
        case .duration, .consistency, .hr, .hrv:
            return LoxisL10n.tr("health.energy.insight." + kind.rawValue)
        case .activityUnsupported, .buildingBaseline, .missingProfile, .missingZone, .incompleteCoverage, .ambiguousSession:
            return LoxisL10n.tr("health.energy.reason." + kind.rawValue)
        }
    }

    fileprivate var cardMessage: String {
        switch kind {
        case .duration, .consistency, .hr, .hrv:
            return LoxisL10n.tr("health.energy.card.insight." + kind.rawValue)
        default:
            return message
        }
    }
}

extension EnergyTier {
    var label: String { LoxisL10n.tr("health.energy.tier." + rawValue) }

    var tint: Color {
        switch self {
        case .excellent: return .blue
        case .good: return .teal
        case .fair: return .orange
        case .needsAttention: return .pink
        }
    }
}

#if DEBUG
struct HealthEnergyCard_Previews: PreviewProvider {
    static var previews: some View {
        ScrollView {
            VStack(spacing: 18) {
                HealthEnergyCard(day: fixture(.available, score: 88, sleepNights: 7, activityDays: 28))
                HealthEnergyCard(day: fixture(.missingEvidence))
                HealthEnergyCard(day: fixture(.buildingBaseline, sleepNights: 3, activityDays: 28))
                HealthEnergyCard(day: fixture(.buildingBaseline, sleepNights: 7, activityDays: 17))
                placeholder(.loading)
                placeholder(.protected)
                placeholder(.failed)
            }
            .padding()
        }
        .background(Color(uiColor: .systemGroupedBackground))
    }

    private static func placeholder(_ state: HealthSnapshotHost.State) -> some View {
        HealthSnapshotPlaceholder(state: state, emptyKey: "health.energy.reason.missingEvidence") {}
            .healthCard()
    }

    private static func fixture(
        _ availability: EnergyAvailability, score: Int? = nil, sleepNights: Int = 0, activityDays: Int = 0
    ) -> EnergyDashboardDay {
        EnergyDashboardDay(
            id: Date(timeIntervalSince1970: 0), timeZoneIdentifier: "UTC", result: nil,
            displayedScore: score, delta: score.map { _ in 6 },
            tier: score.map { EnergyTier(score: Double($0)) }, factors: [],
            insight: score.map { _ in EnergyInsight(kind: .duration, factorID: .duration) },
            availability: availability, activityDays: activityDays, sleepNights: sleepNights, sleepSessionID: nil
        )
    }
}
#endif
