import SwiftUI

/// Crisp round Wear OS / Galaxy Watch icon matching the app's `RoundWatch` tab asset.
/// Template rendering lets the icon inherit its surrounding foreground style (white, accent, secondary).
struct WearOSWatchIcon: View {
    let size: CGFloat

    init(size: CGFloat = 18) {
        self.size = size
    }

    var body: some View {
        Image("RoundWatch")
            .renderingMode(.template)
            .resizable()
            .scaledToFit()
            .frame(width: size, height: size)
            .accessibilityHidden(true)
    }
}
