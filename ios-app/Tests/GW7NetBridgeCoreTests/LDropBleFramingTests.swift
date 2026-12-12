import Foundation
import XCTest
@testable import WearProxy

final class LDropBleFramingTests: XCTestCase {
    func testWireLayoutAndStreamingAcrossEverySplit() throws {
        let first = try LDropBleFraming.encodeFrame(type: .httpRequest, requestId: 0x01020304,
                                                    payload: Data([0, 255, 128]))
        XCTAssertEqual(first, Data([0x4c, 0x44, 1, 3, 1, 2, 3, 4, 0, 0, 0, 3, 0, 255, 128]))
        let second = try LDropBleFraming.encodeFrame(type: .cancel, requestId: -1)
        XCTAssertEqual(second, Data([0x4c, 0x44, 1, 5, 255, 255, 255, 255, 0, 0, 0, 0]))
        let wire = first + second
        let expected = [
            LDropBleFrame(type: .httpRequest, requestId: 0x01020304, payload: Data([0, 255, 128])),
            LDropBleFrame(type: .cancel, requestId: -1, payload: Data())
        ]
        for split in 0...wire.count {
            let reader = LDropBleFrameReader()
            let left = try reader.feed(wire.prefix(split))
            let right = try reader.feed(wire.dropFirst(split))
            XCTAssertEqual(left + right, expected, "Split at \(split)")
        }
        let reader = LDropBleFrameReader()
        XCTAssertEqual(try wire.flatMap { try reader.feed(Data([$0])) }, expected)
    }

    func testHTTPMetadataFromAndroidAndBinaryBodies() throws {
        let json = Data(#"{"method":"PUT","target":"/encoded%20path?path=one%2Btwo%23","headers":{"Authorization":"Bearer test"}}"#.utf8)
        let binary = Data([0, 13, 10, 255])
        let packet = Data([0, 0, 0, UInt8(json.count)]) + json + binary
        let request = try LDropBleFraming.decodeHttpRequest(packet)
        XCTAssertEqual(request.method, "PUT")
        XCTAssertEqual(request.path, "/encoded%20path")
        XCTAssertEqual(request.queryItems, [URLQueryItem(name: "path", value: "one+two#")])
        XCTAssertEqual(request.headers, ["authorization": "Bearer test"])
        XCTAssertEqual(request.body, binary)

        let outbound = try LDropBleFraming.encodeHttpRequest(method: request.method, target: "/encoded%20path",
                                                             headers: request.headers, body: binary)
        XCTAssertEqual(try LDropBleFraming.decodeHttpRequest(outbound).body, binary)
        let response = try LDropBleFraming.encodeHttpResponse(statusCode: 206, headers: ["X-Offset": "4"], body: binary)
        let decoded = try LDropBleFraming.decodeHttpResponse(response)
        XCTAssertEqual(decoded.statusCode, 206)
        XCTAssertEqual(decoded.headers, ["X-Offset": "4"])
        XCTAssertEqual(decoded.body, binary)
    }

    func testInvalidHeadersAndLengthsAreRejected() throws {
        let bytes = try LDropBleFraming.encodeFrame(type: .ping, requestId: 0)
        let cases: [(Int, UInt8, LDropBleFraming.FramingError)] = [
            (0, 0x58, .invalidMagic), (2, 2, .invalidVersion), (3, 255, .invalidType), (8, 255, .invalidPayloadSize)
        ]
        for (index, value, error) in cases {
            var invalid = bytes
            invalid[index] = value
            XCTAssertThrowsError(try LDropBleFrameReader().feed(invalid)) {
                XCTAssertEqual($0 as? LDropBleFraming.FramingError, error)
            }
        }
        let cap = LDropBleConstants.maxFramePayload
        let maximum = Data(repeating: 48, count: cap)
        XCTAssertEqual(try LDropBleFrameReader().feed(
            LDropBleFraming.encodeFrame(type: .httpResponse, requestId: 1, payload: maximum)
        ).first?.payload, maximum)
        XCTAssertThrowsError(try LDropBleFraming.encodeFrame(type: .ping, requestId: 0, payload: maximum + Data([0])))
        XCTAssertThrowsError(try LDropBleFraming.decodeHttpResponse(Data([0, 0, 0, 0])))
        XCTAssertThrowsError(try LDropBleFraming.decodeHttpRequest(Data([0, 0, 0, 5, 0x7b, 0x7d])))
    }
}
