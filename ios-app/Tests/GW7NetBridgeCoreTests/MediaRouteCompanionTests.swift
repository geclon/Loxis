import CoreBluetooth
import Foundation
import XCTest
@testable import WearProxy

final class MediaRouteCompanionTests: XCTestCase {
    func testPassiveSnapshotChangesPublishWithoutRequestingBleWake() {
        let queue = DispatchQueue(label: "test.media-route")
        let companion = IosMediaRouteCompanion(queue: queue)

        queue.sync {
            companion.start()
            defer { companion.stop() }
            var snapshots: [IosMediaRouteSnapshot] = []
            var activityCount = 0
            companion.onSnapshotChanged = { snapshots.append($0) }
            companion.onMediaRouteActivity = { activityCount += 1 }

            let speaker = IosMediaRouteSnapshot(port: "iPhone", type: "Speaker", speaker: true,
                                                airplay: false, vol: 0.5)
            let louder = IosMediaRouteSnapshot(port: "iPhone", type: "Speaker", speaker: true,
                                               airplay: false, vol: 0.75)
            companion.applySnapshot(speaker)
            companion.applySnapshot(louder)
            companion.applySnapshot(louder)
            XCTAssertEqual(snapshots, [speaker, louder])
            XCTAssertEqual(activityCount, 0)

            companion.execute(.pingRoute)
            XCTAssertEqual(activityCount, 0)
            companion.execute(.speaker)
            companion.execute(.defaultRoute)
            companion.execute(.picker)
            XCTAssertEqual(activityCount, 3)
        }
    }

    func testCompactSnapshotJSONRoundTrip() throws {
        let snapshot = IosMediaRouteSnapshot(port: "Salon / Küche", type: "AirPlay", speaker: false,
                                             airplay: true, vol: 0.62)
        let payload = try XCTUnwrap(IosMediaRouteCompanion.encodeSnapshot(snapshot))
        XCTAssertEqual(String(decoding: payload, as: UTF8.self),
                       #"{"airplay":true,"port":"Salon / Küche","speaker":false,"type":"AirPlay","vol":0.62}"#)
        XCTAssertEqual(try JSONDecoder().decode(IosMediaRouteSnapshot.self, from: payload), snapshot)
    }

    func testCommandParsing() {
        let cases: [(String, IosMediaRouteCommand)] = [
            ("SPEAKER", .speaker),
            ("DEFAULT", .defaultRoute),
            ("PING_ROUTE", .pingRoute),
            ("PICKER", .picker),
            (" PING_ROUTE\r\n", .pingRoute),
            ("FUTURE_COMMAND", .unknown("FUTURE_COMMAND")),
            ("", .unknown(""))
        ]
        for (wireValue, expected) in cases {
            XCTAssertEqual(IosMediaRouteCompanion.parseCommand(Data(wireValue.utf8)), expected)
        }
        XCTAssertEqual(IosMediaRouteCompanion.parseCommand(Data([0xFF])), .unknown("�"))
    }

    func testPortTypeMapping() {
        let speaker = IosMediaRouteCompanion.mapPortType("Speaker")
        XCTAssertTrue(speaker.speaker)
        XCTAssertFalse(speaker.airplay)

        let airplay = IosMediaRouteCompanion.mapPortType("AirPlay")
        XCTAssertFalse(airplay.speaker)
        XCTAssertTrue(airplay.airplay)

        for type in ["Receiver", "BluetoothA2DPOutput", ""] {
            let flags = IosMediaRouteCompanion.mapPortType(type)
            XCTAssertFalse(flags.speaker)
            XCTAssertFalse(flags.airplay)
        }
    }

    func testKeepAliveServiceIncludesBothMediaCharacteristics() throws {
        let suffix = "-A898-43E2-B168-302C369E686F"
        let service = WearSysProxyManager.makeKeepAliveService()
        XCTAssertEqual(service.uuid, CBUUID(string: "7A1F0010" + suffix))
        XCTAssertTrue(service.isPrimary)

        let characteristics = try XCTUnwrap(service.characteristics as? [CBMutableCharacteristic])
        XCTAssertEqual(characteristics.map(\.uuid), (11...14).map { CBUUID(string: "7A1F00\($0)" + suffix) })
        XCTAssertEqual(characteristics.map(\.properties), [
            [.read, .notify], [.write, .writeWithoutResponse], [.read, .notify], [.write, .writeWithoutResponse]
        ])
        XCTAssertEqual(characteristics.map(\.permissions), [
            [.readable], [.writeable], [.readable], [.writeable]
        ])
    }
}
