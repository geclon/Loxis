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
            LazyVStack(alignment: .leading, spacing: 12) {
                cards(selection: selection, dashboard: dashboard)
                if let selection {
                    EnergyTrendView(slots: slots, selection: selection.index) { slot in
                        selectedDate = slot.date
                        selectedSessionID = slot.day?.sleepSessionID
                    }
                }
                if slots.contains(where: { $0.day?.displayedScore != nil }) { HealthTrendLink(kind: "energy") }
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
        if let selection {
            Text(selection.formatted(.dateTime.weekday(.wide).month(.abbreviated).day()))
                .font(.subheadline.weight(.medium))
                .foregroundStyle(.secondary)
        }
        if let day, day.displayedScore != nil {
            EnergyGaugeView(day: day)
                .healthCard()
                .modifier(HealthTrendCardDestination(kind: "energy"))
            if let insight = day.insight {
                VStack(alignment: .leading, spacing: 8) {
                    Text(LoxisL10n.tr("health.energy.insight")).font(.headline).accessibilityAddTraits(.isHeader)
                    Text(insight.message).font(.subheadline).foregroundStyle(.secondary)
                }.healthCard()
            }
        } else if let day {
            if let estimate = day.overnightEstimate {
                VStack(alignment: .leading, spacing: 8) {
                    Label(LoxisL10n.tr("health.energy.overnight.title"), systemImage: "moon.stars")
                        .font(.headline).accessibilityAddTraits(.isHeader)
                    Text(estimate.value.formatted()).font(.largeTitle.bold().monospacedDigit())
                        .accessibilityLabel(LoxisL10n.tr("health.energy.accessibility.score", estimate.value.formatted()))
                    Text(LoxisL10n.tr("health.energy.overnight.coverage", Int64(estimate.factorCount), Int64(estimate.nights)))
                        .font(.subheadline.weight(.medium))
                    Text(([LoxisL10n.tr("health.energy.reserve")] +
                        (estimate.includesHR ? [LoxisL10n.tr("health.energy.factor.hr")] : []) +
                        (estimate.includesHRV ? [LoxisL10n.tr("health.energy.factor.hrv")] : [])).joined(separator: " · "))
                        .font(.subheadline)
                    Text(LoxisL10n.tr("health.energy.overnight.method")).font(.footnote).foregroundStyle(.secondary)
                }.healthCard()
            }
            if let signals = day.recordedSignals {
                VStack(alignment: .leading, spacing: 8) {
                    Text(LoxisL10n.tr("health.energy.observations")).font(.headline).accessibilityAddTraits(.isHeader)
                    LabeledContent(LoxisL10n.tr("health.energy.windows"), value: signals.windows.formatted())
                    if let bpm = signals.medianWindowBPM {
                        LabeledContent(LoxisL10n.tr("health.energy.median"),
                                       value: bpm.formatted(.number.precision(.fractionLength(0...1))) + " " + LoxisL10n.tr("health.unit.bpm"))
                    }
                    Text(LoxisL10n.tr("health.energy.recording_note")).font(.footnote).foregroundStyle(.secondary)
                }.font(.subheadline).monospacedDigit().healthCard()
            }
            VStack(alignment: .leading, spacing: 8) {
                Text(LoxisL10n.tr("health.energy.full")).font(.headline).accessibilityAddTraits(.isHeader)
                EnergyUnavailableSummary(day: day)
            }.healthCard()
        } else {
            Text(LoxisL10n.tr("health.energy.reason.missingEvidence"))
                .font(.subheadline).foregroundStyle(.secondary).healthCard()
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
                .healthCard()
            }
            .buttonStyle(HealthCardPressStyle(reduceMotion: reduceMotion))
        }
    }

    private func sleepLinkTitle(_ slot: EnergyTrendSlot) -> String {
        if slot.index == 6 { return LoxisL10n.tr("health.energy.more_sleep") }
        return LoxisL10n.tr("health.energy.more_sleep_date", slot.formatted(.dateTime.month(.abbreviated).day()))
    }
}
