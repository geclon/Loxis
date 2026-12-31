import SwiftUI
import UIKit

/// Shared by the four destinations. Leave material to the system tab bar,
/// navigation bar and toolbars; primary content stays opaque in both appearances.
enum WorkspaceStyle {
    static let inset: CGFloat = 16
    static let gap: CGFloat = 12
    static let radius: CGFloat = 20
    static let canvas = Color(uiColor: .systemGroupedBackground)
    static let surface = Color(uiColor: .secondarySystemGroupedBackground)
    static let action = Color(uiColor: .systemBlue)
}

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
                .padding(.horizontal, WorkspaceStyle.inset)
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
        let shape = RoundedRectangle(cornerRadius: WorkspaceStyle.radius, style: .continuous)
        return background(WorkspaceStyle.surface, in: shape)
            .overlay {
                shape.strokeBorder(Color(uiColor: .separator).opacity(0.32))
                    .allowsHitTesting(false)
                    .accessibilityHidden(true)
            }
    }

    func workspacePanel() -> some View {
        padding(WorkspaceStyle.inset)
            .frame(maxWidth: .infinity, alignment: .leading)
            .workspaceCard()
    }

    /// Native inset groups retain system separators, focus, switches and large type.
    func workspaceForm() -> some View {
        scrollContentBackground(.hidden)
            .background(WorkspaceStyle.canvas)
            .environment(\.defaultMinListRowHeight, 48)
            .headerProminence(.increased)
            .softTopScrollEdge()
    }
}

struct WorkspacePressStyle: ButtonStyle {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.isEnabled) private var isEnabled

    func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .scaleEffect(configuration.isPressed && !reduceMotion ? 0.99 : 1)
            .opacity(!isEnabled ? 0.50 : configuration.isPressed ? 0.79 : 1)
            .animation(reduceMotion ? nil : .spring(response: 0.28, dampingFraction: 0.8), value: configuration.isPressed)
    }
}
