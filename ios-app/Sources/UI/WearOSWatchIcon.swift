import SwiftUI

/// A round Wear OS case with two keys. A Shape inherits its surrounding foreground style.
struct WearOSWatchIcon: View {
    let size: CGFloat
    init(size: CGFloat = 18) { self.size = size }

    var body: some View {
        WearCase().frame(width: size, height: size).accessibilityHidden(true)
    }

    private struct WearCase: Shape {
        func path(in rect: CGRect) -> Path {
            func box(_ x: CGFloat, _ y: CGFloat, _ w: CGFloat, _ h: CGFloat) -> CGRect {
                CGRect(x: x, y: y, width: w, height: h)
            }
            var plate = Path()
            plate.addRoundedRect(in: box(6.3, 0.6, 6.4, 3.4), cornerSize: CGSize(width: 0.9, height: 0.9))
            plate.addRoundedRect(in: box(6.3, 16, 6.4, 3.4), cornerSize: CGSize(width: 0.9, height: 0.9))
            for y in [CGFloat(5.1), CGFloat(11.9)] {
                plate.addRoundedRect(in: box(16.7, y, 1.8, 3), cornerSize: CGSize(width: 0.6, height: 0.6))
            }
            var outline = Path()
            outline.addEllipse(in: box(2.6, 3.1, 13.8, 13.8))
            outline.move(to: CGPoint(x: 9.5, y: 6.3))
            outline.addLine(to: CGPoint(x: 9.5, y: 10))
            outline.addLine(to: CGPoint(x: 12.2, y: 11.2))
            plate.addPath(outline.strokedPath(StrokeStyle(lineWidth: 1.6, lineCap: .round, lineJoin: .round)))
            let scale = min(rect.width, rect.height) / 20
            return plate.applying(CGAffineTransform(a: scale, b: 0, c: 0, d: scale,
                tx: rect.midX - 10 * scale, ty: rect.midY - 10 * scale))
        }
    }
}
