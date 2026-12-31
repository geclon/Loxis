import SwiftUI

struct EnergyFactorsView: View {
    let factors: [EnergyFactorRow]
    @Environment(\.accessibilityReduceTransparency) private var reduceTransparency

    var body: some View {
        VStack(alignment: .leading, spacing: 16) {
            Text(LoxisL10n.tr("health.energy.factors"))
                .font(.headline)
                .accessibilityAddTraits(.isHeader)
            ForEach(factors.filter { $0.id != .temperature || $0.score != nil }) { factor in
                row(factor)
            }
        }
        .healthCard()
    }

    private func row(_ factor: EnergyFactorRow) -> some View {
        let title = LoxisL10n.tr("health.energy.factor." + factor.id.rawValue)
        let value = factor.tier?.label ?? factor.availability.message
        let valueFont: Font = factor.tier == nil ? .footnote : .caption.weight(.semibold)
        let track = reduceTransparency ? Color(uiColor: .systemGray3) : Color.primary.opacity(0.12)
        return VStack(alignment: .leading, spacing: 7) {
            ViewThatFits(in: .horizontal) {
                HStack(alignment: .firstTextBaseline, spacing: 12) {
                    Text(title).fixedSize(horizontal: true, vertical: false)
                    Spacer(minLength: 0)
                    Text(value)
                        .font(valueFont)
                        .foregroundStyle(.secondary)
                        .fixedSize(horizontal: true, vertical: false)
                }
                VStack(alignment: .leading, spacing: 3) {
                    Text(title)
                    Text(value)
                        .font(valueFont)
                        .foregroundStyle(.secondary)
                }
            }
            if let score = factor.score {
                GeometryReader { geometry in
                    Capsule().fill(track)
                        .overlay(alignment: .leading) {
                            Capsule().fill(factor.tier?.tint ?? .blue)
                                .frame(width: geometry.size.width * min(1, max(0, score / 100)))
                        }
                }
                .frame(height: 5)
                .accessibilityHidden(true)
            }
        }
        .font(.subheadline)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(LoxisL10n.tr("health.energy.accessibility.factor", title, value))
    }
}
