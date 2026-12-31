import SwiftUI

/// One outer geometry contract for every compact/wide tile, including summary
/// tiles and missing values. Accessibility sizes grow vertically without a cap.
struct VitalCardSurfaceSize: ViewModifier {
    let expanded: Bool
    @Environment(\.dynamicTypeSize) private var typeSize
    @ScaledMetric(relativeTo: .body) private var compactHeight: CGFloat = 156
    @ScaledMetric(relativeTo: .body) private var expandedHeight: CGFloat = 182

    func body(content: Content) -> some View {
        let height = expanded ? expandedHeight : compactHeight
        content
            .frame(minWidth: 0, maxWidth: .infinity, alignment: .topLeading)
            .padding(expanded ? 16 : 14)
            .frame(minHeight: typeSize >= .xxLarge ? nil : height,
                   maxHeight: typeSize >= .xxLarge ? nil : height,
                   alignment: .topLeading)
    }
}

