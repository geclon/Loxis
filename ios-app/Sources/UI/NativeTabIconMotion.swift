import CoreGraphics
import QuartzCore
import SwiftUI
import UIKit

enum WorkspaceTab: String {
    case bridge
    case files
    case watch
    case health

    var title: String {
        switch self {
        case .bridge: return LoxisL10n.tr("tab.bridge")
        case .files: return LoxisL10n.tr("tab.files")
        case .watch: return LoxisL10n.tr("tab.watch")
        case .health: return LoxisL10n.tr("tab.health")
        }
    }

    @MainActor
    @ViewBuilder var icon: some View {
        if let image = TabIconDrawing.restingIcons[self] {
            Image(uiImage: image)
        } else {
            switch self {
            case .bridge: Image(systemName: "antenna.radiowaves.left.and.right")
            case .files: Image(systemName: "folder.fill")
            case .watch: Image("RoundWatch")
            case .health: Image(systemName: "heart.fill")
            }
        }
    }
}

struct NativeTabIconMotion: UIViewControllerRepresentable {
    let tab: WorkspaceTab
    let active: Bool

    func makeUIViewController(context: Context) -> Animator { Animator() }

    func updateUIViewController(_ controller: Animator, context: Context) {
        controller.update(tab: tab, active: active)
    }

    static func dismantleUIViewController(_ controller: Animator, coordinator: ()) {
        controller.stop()
    }

    final class Animator: UIViewController {
        private var active = false
        private var playback: Task<Void, Never>?
        private weak var item: UITabBarItem?
        private var originalImage: UIImage?
        private var drawing: TabIconDrawing?
        private var currentFrame: UIImage?

        func update(tab: WorkspaceTab, active: Bool) {
            guard self.active != active else { return }
            self.active = active
            stop()
            guard active else { return }
            playback = Task { @MainActor [weak self] in
                // The tab selection may be delivered before UIKit mounts the new page.
                for _ in 0..<12 {
                    guard !Task.isCancelled, self != nil else { return }
                    if self?.captureSelectedItem(for: tab) == true { break }
                    try? await Task.sleep(nanoseconds: 24_000_000)
                }
                guard !Task.isCancelled, let drawing = self?.drawing else { return }

                let startedAt = CACurrentMediaTime()
                let duration = tab == .files ? 1.04 : 0.90
                while !Task.isCancelled {
                    let progress = (CACurrentMediaTime() - startedAt) / duration
                    guard progress < 1, let item = self?.item else { break }
                    let frame = drawing.image(for: tab, progress: progress)
                    if item.selectedImage !== frame {
                        item.selectedImage = frame
                        self?.currentFrame = item.selectedImage
                    }
                    try? await Task.sleep(nanoseconds: 16_700_000)
                }
                if !Task.isCancelled { self?.stop() }
            }
        }

        func stop() {
            playback?.cancel()
            playback = nil
            if let item, let currentFrame, item.selectedImage === currentFrame {
                item.selectedImage = originalImage
            }
            item = nil
            originalImage = nil
            drawing = nil
            currentFrame = nil
        }

        private func captureSelectedItem(for tab: WorkspaceTab) -> Bool {
            guard let selected = tabBarController?.tabBar.selectedItem, selected.title == tab.title,
                  let restingImage = selected.selectedImage ?? selected.image,
                  restingImage.size.width > 0, restingImage.size.height > 0 else {
                return false
            }
            item = selected
            originalImage = selected.selectedImage
            drawing = TabIconDrawing(restingImage: restingImage, displayScale: traitCollection.displayScale)
            return true
        }
    }
}

@MainActor
private struct TabIconDrawing {
    private static let iconSize = CGSize(width: 26, height: 26)
    private static let symbolConfiguration = UIImage.SymbolConfiguration(pointSize: 23, weight: .semibold)

    // Give UIKit the same bitmap geometry for the idle and animated images.
    static let restingIcons: [WorkspaceTab: UIImage] = [
        WorkspaceTab.bridge: rasterize(UIImage(systemName: "antenna.radiowaves.left.and.right",
                                              withConfiguration: symbolConfiguration)),
        .files: rasterize(UIImage(systemName: "folder.fill", withConfiguration: symbolConfiguration)),
        .watch: rasterize(UIImage(named: "RoundWatch"), inset: 0),
        .health: rasterize(UIImage(systemName: "heart.fill", withConfiguration: symbolConfiguration))
    ].compactMapValues { $0 }

    let restingImage: UIImage
    private let mask: UIImage
    private let bounds: CGRect
    private let renderer: UIGraphicsImageRenderer

    init(restingImage: UIImage, displayScale: CGFloat) {
        self.restingImage = restingImage
        mask = restingImage.withTintColor(.black, renderingMode: .alwaysOriginal)
        bounds = CGRect(origin: .zero, size: restingImage.size)
        let format = UIGraphicsImageRendererFormat()
        format.scale = max(restingImage.scale, displayScale)
        format.opaque = false
        renderer = UIGraphicsImageRenderer(size: restingImage.size, format: format)
    }

    private static func rasterize(_ image: UIImage?, inset: CGFloat = 0.5) -> UIImage? {
        guard let image, image.size.width > 0, image.size.height > 0 else { return nil }
        let scale = min((iconSize.width - 2 * inset) / image.size.width,
                        (iconSize.height - 2 * inset) / image.size.height)
        let width = image.size.width * scale
        let height = image.size.height * scale
        let rect = CGRect(x: (iconSize.width - width) / 2, y: (iconSize.height - height) / 2,
                          width: width, height: height)
        return UIGraphicsImageRenderer(size: iconSize).image { _ in
            image.withTintColor(.black, renderingMode: .alwaysOriginal).draw(in: rect)
        }
        .withRenderingMode(.alwaysTemplate)
    }

    func image(for tab: WorkspaceTab, progress: Double) -> UIImage {
        // Hold the original image before and after the motion so returning ownership
        // to UIKit never changes the visible silhouette.
        let motion = (progress - 0.05) / 0.81
        guard motion > 0, motion < 1 else { return restingImage }

        let frame = renderer.image { output in
            let context = output.cgContext
            context.setStrokeColor(UIColor.black.cgColor)
            context.setFillColor(UIColor.black.cgColor)
            context.setLineCap(.round)
            context.setLineJoin(.round)
            switch tab {
            case .bridge: drawSignal(in: context, progress: motion)
            case .files: drawFolder(in: context, progress: motion)
            case .watch: drawWatch(in: context, progress: motion)
            case .health:
                let inset = bounds.width * 0.065 * CGFloat(pow(sin(.pi * motion), 2))
                mask.draw(in: bounds.insetBy(dx: inset, dy: inset))
            }
        }
        return frame.withAlignmentRectInsets(restingImage.alignmentRectInsets)
            .withRenderingMode(.alwaysTemplate)
    }

    private func drawFolder(in context: CGContext, progress: Double) {
        let opening = smoothStep(progress / 0.27) * (1 - smoothStep((progress - 0.58) / 0.42))
        let lift = smoothStep((progress - 0.08) / 0.29) * (1 - smoothStep((progress - 0.51) / 0.39))
        let width = bounds.width
        let height = bounds.height
        let openingOffset = height * 0.14 * opening

        if lift > 0 {
            let top = height * (0.53 - 0.38 * lift)
            let paper = CGRect(x: width * 0.35, y: top, width: width * 0.30, height: height * 0.45)
            context.saveGState()
            context.clip(to: CGRect(x: 0, y: 0, width: width, height: height * 0.56))
            context.setAlpha(smoothStep(Double(lift) * 3))
            context.setLineWidth(width * 0.06)
            context.addPath(UIBezierPath(roundedRect: paper, cornerRadius: width * 0.04).cgPath)
            context.strokePath()
            context.restoreGState()
        }

        // The original tab image forms the pocket in every pose.
        mask.draw(in: CGRect(x: 0, y: openingOffset, width: width, height: height - openingOffset))
    }

    private func drawSignal(in context: CGContext, progress: Double) {
        let wave = smoothStep(progress / 0.24) * (1 - smoothStep((progress - 0.29) / 0.59))
        guard wave > 0 else {
            mask.draw(in: bounds)
            return
        }
        let edge = bounds.width * 0.39
        let inset = bounds.width * 0.045 * wave

        // Keep the antenna stem fixed and ease its existing waves back to full width.
        let left = CGRect(x: 0, y: 0, width: edge, height: bounds.height)
        drawSignalPart(left, shift: inset, in: context)
        let right = CGRect(x: bounds.width - edge, y: 0, width: edge, height: bounds.height)
        drawSignalPart(right, shift: -inset, in: context)
        let center = CGRect(x: edge, y: 0, width: bounds.width - 2 * edge, height: bounds.height)
        drawSignalPart(center, shift: 0, in: context)
    }

    private func drawSignalPart(_ part: CGRect, shift: CGFloat, in context: CGContext) {
        context.saveGState()
        context.translateBy(x: shift, y: 0)
        context.clip(to: part)
        mask.draw(in: bounds)
        context.restoreGState()
    }

    private func drawWatch(in context: CGContext, progress: Double) {
        context.saveGState()
        context.scaleBy(x: bounds.width / 26, y: bounds.height / 26)
        let iconBounds = CGRect(x: 0, y: 0, width: 26, height: 26)
        context.saveGState()
        context.addRect(iconBounds)
        context.addEllipse(in: CGRect(x: 8.4, y: 8.6, width: 9.2, height: 9.2))
        context.clip(using: .evenOdd)
        mask.draw(in: iconBounds)
        context.restoreGState()

        let center = CGPoint(x: 13, y: 13.2)
        let minute = smoothStep(progress / 0.96)
        let hour = smoothStep((progress - 0.12) / 0.84)
        context.setLineWidth(1.35)
        drawHand(in: context, from: center, length: 3.6, angle: -.pi / 2 + 4 * .pi * minute)
        drawHand(in: context, from: center, length: 2.6, angle: 0.524 + 2 * .pi * hour)
        context.strokePath()
        context.restoreGState()
    }

    private func drawHand(in context: CGContext, from center: CGPoint, length: CGFloat, angle: CGFloat) {
        context.move(to: center)
        context.addLine(to: CGPoint(x: center.x + length * CoreGraphics.cos(angle),
                                    y: center.y + length * CoreGraphics.sin(angle)))
    }

    private func smoothStep(_ value: Double) -> CGFloat {
        let t = min(1, max(0, value))
        return CGFloat(t * t * (3 - 2 * t))
    }
}
