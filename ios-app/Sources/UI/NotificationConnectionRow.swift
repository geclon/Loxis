import SwiftUI

/// Measure the localised alternatives in the current font, without rebuilding
/// the Form or adding a progress section above the user's active filter.
struct NotificationConnectionRow: View {
    let title: String
    let value: String
    let alternatives: [String]

    private var status: some View {
        ZStack(alignment: .leading) {
            ForEach(alternatives.indices, id: \.self) { index in
                Text(verbatim: alternatives[index]).hidden()
            }
            Text(verbatim: value)
        }
    }

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(alignment: .firstTextBaseline, spacing: 0) {
                Text(verbatim: title).fixedSize()
                Spacer(minLength: 12)
                status.fixedSize()
            }
            VStack(alignment: .leading, spacing: 3) {
                Text(verbatim: title)
                status
            }
        }
        .font(.subheadline)
        .foregroundStyle(.secondary)
        .fixedSize(horizontal: false, vertical: true)
        .frame(maxWidth: .infinity, alignment: .leading)
        .transaction { $0.animation = nil }
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(Text(verbatim: title))
        .accessibilityValue(Text(verbatim: value))
        .accessibilityIdentifier("notifications.connection")
    }
}
