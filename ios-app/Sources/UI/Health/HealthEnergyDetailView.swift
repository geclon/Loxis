import SwiftUI

@MainActor
struct HealthEnergyDetailView: View {
    @ObservedObject var host: HealthSnapshotHost
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var selectedDate: Date?
    @State private var selectedSessionID: String?

    var body: some View {
        Group {
            if let snapshot = host.snapshot, host.state == .loaded {
                detail(snapshot.dashboard)
            } else {
                HealthSnapshotPlaceholder(state: host.state, emptyKey: "health.energy.reason.missingEvidence") {
                    host.requestRefresh(retry: true)
                }
            }
        }
        .background(Color(uiColor: .systemGroupedBackground).ignoresSafeArea())
        .navigationTitle(LoxisL10n.tr("health.energy.title"))
        .navigationBarTitleDisplayMode(.inline)
        .softTopScrollEdge()
        .privacySensitive()
        .healthSnapshotLifecycle(host)
    }

    private func detail(_ dashboard: HealthDashboardSummary) -> some View {
        let slots = EnergyTrendSlot.week(days: Array(dashboard.energyDays.suffix(7)))
        let selection = slots.first { $0.day?.sleepSessionID != nil && $0.day?.sleepSessionID == selectedSessionID }
            ?? slots.first { $0.date == selectedDate }
            ?? slots.last
        return ScrollView {
            LazyVStack(alignment: .leading, spacing: 16) {
                if let selection {
                    EnergyTrendView(slots: slots, selection: selection.index) { slot in
                        selectedDate = slot.date
                        selectedSessionID = slot.day?.sleepSessionID
                    }
                }
                HealthTrendLink(kind: "energy")
                cards(selection: selection, dashboard: dashboard)
            }
            .padding(.horizontal, 16)
            .padding(.vertical, 12)
        }
        .onAppear {
            if selectedDate == nil {
                selectedDate = selection?.date
                selectedSessionID = selection?.day?.sleepSessionID
            }
        }
    }

    @ViewBuilder
    private func cards(selection: EnergyTrendSlot?, dashboard: HealthDashboardSummary) -> some View {
        let day = selection?.day
        VStack(spacing: 10) {
            if let selection {
                Text(selection.formatted(.dateTime.weekday(.wide).month(.abbreviated).day()))
                    .font(.subheadline.weight(.medium))
                    .foregroundStyle(.secondary)
            }
            EnergyGaugeView(day: day)
        }
        .healthCard(tint: .cyan)
        .modifier(HealthTrendCardDestination(kind: "energy"))
        if let day, day.insight != nil || day.displayedScore == nil {
            VStack(alignment: .leading, spacing: 8) {
                Text(LoxisL10n.tr("health.energy.insight"))
                    .font(.headline)
                    .accessibilityAddTraits(.isHeader)
                if day.displayedScore == nil {
                    EnergyUnavailableSummary(day: day)
                } else if let insight = day.insight {
                    Text(insight.message)
                        .font(.subheadline)
                        .foregroundStyle(.secondary)
                }
            }
            .healthCard()
        } else if day == nil {
            Text(LoxisL10n.tr("health.energy.reason.missingEvidence"))
                .font(.subheadline)
                .foregroundStyle(.secondary)
                .healthCard()
        }
        if let day, !day.factors.isEmpty {
            EnergyFactorsView(factors: day.factors)
        }
        if let selection, let sessionID = day?.sleepSessionID,
           dashboard.nights.contains(where: { $0.scoreAssessment.sessionID == sessionID }) {
            NavigationLink(value: HealthRoute.sleep(sessionID: sessionID)) {
                HStack(spacing: 10) {
                    Image(systemName: "moon.stars")
                        .foregroundStyle(Color.indigo)
                        .accessibilityHidden(true)
                    Text(sleepLinkTitle(selection))
                        .font(.subheadline.weight(.semibold))
                    Spacer(minLength: 8)
                    Image(systemName: "chevron.forward")
                        .font(.footnote.weight(.semibold))
                        .foregroundStyle(.tertiary)
                        .accessibilityHidden(true)
                }
                .foregroundStyle(.primary)
                .healthCard(tint: .indigo)
            }
            .buttonStyle(HealthCardPressStyle(reduceMotion: reduceMotion))
        }
    }

    private func sleepLinkTitle(_ slot: EnergyTrendSlot) -> String {
        if slot.index == 6 { return LoxisL10n.tr("health.energy.more_sleep") }
        return LoxisL10n.tr("health.energy.more_sleep_date", slot.formatted(.dateTime.month(.abbreviated).day()))
    }
}
