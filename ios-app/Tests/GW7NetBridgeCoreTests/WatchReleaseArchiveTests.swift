import Foundation
import XCTest
@testable import WearProxy

final class WatchReleaseArchiveTests: XCTestCase {
    private let deflated = "UEsDBBQAAAAIAAAAIQANHPwJFgAAABQAAAAQAAAATG94aXMtV2Vhck9TLmFwawvwZmYpSS0uUUgsyFZIzs8rSc0rAQBQSwECFAAUAAAACAAAACEADRz8CRYAAAAUAAAAEAAAAAAAAAAAAAAAgAEAAAAATG94aXMtV2Vhck9TLmFwa1BLBQYAAAAAAQABAD4AAABEAAAAAAA="
    private let stored = "UEsDBBQAAAAAAAAAIQANHPwJFAAAABQAAAAQAAAATG94aXMtV2Vhck9TLmFwa1BLAwR0ZXN0IGFwayBjb250ZW50UEsBAhQAFAAAAAAAAAAhAA0c/AkUAAAAFAAAABAAAAAAAAAAAAAAAIABAAAAAExveGlzLVdlYXJPUy5hcGtQSwUGAAAAAAEAAQA+AAAAQgAAAAAA"
    private let duplicate = "UEsDBBQAAAAAAAAAIQCLntnTAQAAAAEAAAAQAAAATG94aXMtV2Vhck9TLmFwa0FQSwMEFAAAAAAAAAAhADHP0EoBAAAAAQAAABAAAABMb3hpcy1XZWFyT1MuYXBrQlBLAQIUABQAAAAAAAAAIQCLntnTAQAAAAEAAAAQAAAAAAAAAAAAAACAAQAAAABMb3hpcy1XZWFyT1MuYXBrUEsBAhQAFAAAAAAAAAAhADHP0EoBAAAAAQAAABAAAAAAAAAAAAAAAIABLwAAAExveGlzLVdlYXJPUy5hcGtQSwUGAAAAAAIAAgB8AAAAXgAAAAAA"
    private let missing = "UEsDBBQAAAAAAAAAIQCLntnTAQAAAAEAAAATAAAALi4vTG94aXMtV2Vhck9TLmFwa0FQSwECFAAUAAAAAAAAACEAi57Z0wEAAAABAAAAEwAAAAAAAAAAAAAAgAEAAAAALi4vTG94aXMtV2Vhck9TLmFwa1BLBQYAAAAAAQABAEEAAAAyAAAAAAA="

    func testExtractsDeflatedAndStoredAPK() throws {
        let expected = Data([0x50, 0x4b, 3, 4]) + Data("test apk content".utf8)
        for fixture in [deflated, stored] {
            let zip = try XCTUnwrap(Data(base64Encoded: fixture))
            XCTAssertEqual(try WatchReleaseArchive.extractAPK(from: zip), expected)
        }
    }

    func testRejectsAmbiguousMissingAndCorruptAPK() throws {
        for fixture in [duplicate, missing] {
            let zip = try XCTUnwrap(Data(base64Encoded: fixture))
            XCTAssertThrowsError(try WatchReleaseArchive.extractAPK(from: zip))
        }
        var zip = try XCTUnwrap(Data(base64Encoded: stored))
        zip[47] ^= 0xff
        XCTAssertThrowsError(try WatchReleaseArchive.extractAPK(from: zip))
        XCTAssertThrowsError(try WatchReleaseArchive.extractAPK(from: Data(zip.dropLast())))
    }
}
