import SwiftUI
import UIKit
import XCTest

final class NotificationConnectionRowTests: XCTestCase {
    @MainActor
    func testChangingStatusDoesNotMoveRowsBelowIt() throws {
        let values = ["Connected", "Applying…", "Applied on watch", "Error"]
        for size in [DynamicTypeSize.large, .accessibility3] {
            for width in [CGFloat(260), CGFloat(350)] {
                let heights = values.map { value -> CGFloat in
                    let row = NotificationConnectionRow(title: "Loxis connection",
                                                        value: value, alternatives: values)
                        .environment(\.dynamicTypeSize, size)
                    let host = UIHostingController(rootView: row)
                    let measured = host.sizeThatFits(in: CGSize(width: width, height: 1_000))
                    XCTAssertLessThanOrEqual(measured.width, width + 1)
                    XCTAssertGreaterThan(measured.height, 0)
                    return measured.height
                }
                let first = try XCTUnwrap(heights.first)
                for height in heights {
                    XCTAssertEqual(height, first, accuracy: 1)
                }
                if size == .large { XCTAssertLessThan(first, 80) }
                else { XCTAssertGreaterThan(first, 30) }
            }
        }
    }
}
