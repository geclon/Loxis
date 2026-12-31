import SwiftUI
import UIKit
import XCTest

/// Exercise SwiftUI's layout engine at the width of a small iPhone tile.
/// Empty and measured cards must not acquire different outer heights.
@MainActor
final class HealthOverviewTileSizeTests: XCTestCase {
    private func height(expanded: Bool, type: DynamicTypeSize, lines: Int) -> CGFloat {
        let view = VStack(alignment: .leading, spacing: 6) {
            ForEach(0..<lines, id: \.self) { _ in
                Text("Дані вимірювання").font(.body).fixedSize(horizontal: false, vertical: true)
            }
        }
        .modifier(VitalCardSurfaceSize(expanded: expanded))
        .environment(\.dynamicTypeSize, type)
        let host = UIHostingController(rootView: view)
        let width: CGFloat = expanded || type >= .xxLarge ? 312 : 150
        return host.sizeThatFits(in: CGSize(width: width, height: .greatestFiniteMagnitude)).height
    }

    func testCompactTilesKeepOneFootprintWithOrWithoutReadings() {
        let empty = height(expanded: false, type: .large, lines: 1)
        XCTAssertGreaterThan(empty, 44)
        XCTAssertEqual(empty, height(expanded: false, type: .large, lines: 3), accuracy: 0.5)
    }

    func testExpandedTilesHaveOneLargerFootprint() {
        let expanded = height(expanded: true, type: .large, lines: 1)
        XCTAssertEqual(expanded, height(expanded: true, type: .large, lines: 3), accuracy: 0.5)
        XCTAssertGreaterThan(expanded, height(expanded: false, type: .large, lines: 1))
    }

    func testAccessibilitySizesDoNotFixHeightOrClipLongText() {
        let compact = height(expanded: false, type: .accessibility4, lines: 5)
        XCTAssertGreaterThan(compact, height(expanded: false, type: .accessibility4, lines: 1))
        XCTAssertGreaterThan(compact, height(expanded: false, type: .large, lines: 5))
    }
}
