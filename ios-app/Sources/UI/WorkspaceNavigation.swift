import SwiftUI
import UIKit

struct WorkspacePage<Content: View, Backdrop: View>: View {
    let title: String
    var path: Binding<NavigationPath>? = nil
    let backdrop: Backdrop
    let content: Content

    init(title: String, path: Binding<NavigationPath>? = nil, @ViewBuilder backdrop: () -> Backdrop, @ViewBuilder content: () -> Content) {
        self.title = title
        self.path = path
        self.backdrop = backdrop()
        self.content = content()
    }

    var body: some View {
        if let path {
            NavigationStack(path: path) {
                pageContent
            }
        } else {
            NavigationStack {
                pageContent
            }
        }
    }

    private var pageContent: some View {
        ScrollView {
            content
                .padding(.horizontal, 20)
                .padding(.top, 16)
                .padding(.bottom, 24)
                .frame(maxWidth: 580)
                .frame(maxWidth: .infinity)
        }
        .background { backdrop }
        .softTopScrollEdge()
        .navigationTitle(title)
        .navigationBarTitleDisplayMode(.inline)
    }
}

extension View {
    func workspaceCard() -> some View {
        let shape = RoundedRectangle(cornerRadius: 20, style: .continuous)
        return background(Color(uiColor: .secondarySystemGroupedBackground), in: shape)
            .overlay { shape.strokeBorder(Color.primary.opacity(0.08)).allowsHitTesting(false) }
    }
}

struct WorkspacePressStyle: ButtonStyle {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed && !reduceMotion ? 0.97 : 1)
            .opacity(!isEnabled ? 0.50 : configuration.isPressed ? 0.79 : 1)
            .animation(reduceMotion ? nil : .spring(response: 0.28, dampingFraction: 0.8), value: configuration.isPressed)
    }
}
