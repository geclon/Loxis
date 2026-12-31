import XCTest
@testable import WearProxy

final class HealthWireTests:XCTestCase {
    func testWakeEvidenceRewindOnlyWhenNegotiatingFullObservationStream() {
        func request(_ sleep: Bool, _ obs: Bool, _ stats: Bool, _ cap: Int?, _ wake: Bool) -> Data {
            HealthReadCursor.rewind(raw: false, writeCapacity: cap, sleepV2: sleep, nightStats: stats,
                                    sleepObservation: obs, wakeEvidence: wake)
        }
        XCTAssertEqual(request(true, true, true, 20, true), Data([3, 0x32, 23, 0, 1]))
        XCTAssertEqual(request(true, true, true, 20, false), Data([3, 0x32, 23, 0]))
        for params in [(true, false, true), (false, true, true), (true, true, false)] {
            XCTAssertEqual(request(params.0, params.1, params.2, 20, true).count, 4)
        }
        XCTAssertEqual(request(true, true, true, nil, true).count, 2)
        for code in [0x05, 0x08, 0x0f] {
            XCTAssertFalse(HealthObservationFraming.retryWithoutObservation(attCode: code))
        }
    }

    func testEpochReplayStillRequiresDurableDirectoryBeforeReceipt() throws {
        enum Failure: Error { case sync }
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: dir) }
        let start: Int64 = 1_800_000
        let rows = (0..<2).map { index -> HealthRecord in
            let at = start + Int64(index) * 30_000
            return .init(id: UUID().uuidString.lowercased(), kind: "sleepEpoch",
                         startMs: at, endMs: at + 30_000,
                         values: ["sessionMs": Double(start), "accSamples": 750, "motionVariance": 0],
                         source: "wear", quality: "measured",
                         payloadBase64: Data([32, 3, 32, 3]).base64EncodedString())
        }
        let failing: (URL) throws -> Void = { _ in throw Failure.sync }
        XCTAssertThrowsError(try HealthInbox(dir).commitBatch(rows, deferDirSync: true, syncReceiptDirectory: failing))
        let reopened = HealthInbox(dir)
        XCTAssertEqual(try reopened.records().count, rows.count)
        XCTAssertThrowsError(try reopened.commitBatch(rows, deferDirSync: true, syncReceiptDirectory: failing))
        XCTAssertFalse(try reopened.commitBatch(rows, deferDirSync: true))
        XCTAssertEqual(try reopened.records().count, rows.count)
    }

    let id="00000000-0000-4000-8000-000000000001"
    var row:HealthRecord { .init(id:id,kind:"heartRate",startMs:1,endMs:2,values:["bpm":72],source:"wear",quality:"measured") }
    private func fullECG(source: String = "samsung", quality: String = "measured", kind: String = "ecg",
                         span: Int64 = 30_000, rate: Double = 500, duration: Double = 30,
                         extra: [String: Double] = ["bpm": 199.99999999999997],
                         payload: String? = String(repeating: "/", count: 40_000)) -> HealthRecord {
        let start = Int64.max - 30_000
        return .init(id: id, kind: kind, startMs: start, endMs: start + span,
                     values: ["sampleRateHz": rate, "durationSec": duration].merging(extra) { _, new in new },
                     source: source, quality: quality, payloadBase64: payload)
    }

    func testFullRateECGExactWireBoundsAndLegacyCompatibility() throws {
        let r = fullECG(), data = try HealthWire.records(r)
        XCTAssertEqual(data.count, 40_284) // Includes maximum-width timestamps, decimal BPM and slash-heavy waveform.
        XCTAssertLessThan(data.count, HealthWire.maxBytes)
        XCTAssertEqual(try HealthWire.decodeRecords(data), [r])
        XCTAssertNoThrow(try fullECG(extra: [:]).validate())
        for bad in [fullECG(source: "manual"), fullECG(quality: "estimated"), fullECG(kind: "ppg"),
                    fullECG(span: 29_999), fullECG(rate: 250), fullECG(duration: 25), fullECG(extra: ["x": 1]),
                    fullECG(extra: ["bpm": 201]), fullECG(payload: nil),
                    fullECG(payload: String(repeating: "/", count: 32_768)),
                    fullECG(payload: String(repeating: "/", count: 39_996)),
                    fullECG(payload: String(repeating: "AAAA", count: 9_999) + "AAA="),
                    fullECG(payload: String(repeating: "/", count: 40_004))] {
            XCTAssertThrowsError(try bad.validate())
        }
        struct Envelope: Encodable { let records: [HealthRecord]; let type = "records"; let v = 1 }
        XCTAssertThrowsError(try HealthWire.decodeRecords(try HealthWire.encode(Envelope(records: [r, row]))))
        for seconds in [25, 30, 36] {
            let n = seconds * 250 * 2
            let legacy = HealthRecord(id: id, kind: "ecg", startMs: 0, endMs: Int64(seconds * 1000),
                                      values: ["sampleRateHz": 250, "durationSec": Double(seconds)],
                                      source: "samsung", quality: "measured", payloadBase64: Data(repeating: 0xFF, count: n).base64EncodedString())
            XCTAssertEqual(try HealthWire.decodeRecords(HealthWire.records(legacy)), [legacy])
        }
    }

    private func native25ECG(extra: [String: Double] = ["bpm": 68]) -> HealthRecord {
        fullECG(span: 25_000, duration: 25, extra: extra,
                payload: Data(repeating: 0xFF, count: 25_000).base64EncodedString())
    }

    func testNative25ECGExactWireBoundsHeaderAndOptionalRate() throws {
        let native = native25ECG(), payload = try XCTUnwrap(native.payloadBase64)
        XCTAssertEqual(payload.utf8.count, 33_336)
        let bytes = try XCTUnwrap(Data(base64Encoded: payload))
        XCTAssertEqual(bytes.count, 25_000)
        XCTAssertEqual(native.endMs - native.startMs, 25_000)
        let data = try HealthWire.records(native)
        XCTAssertLessThan(data.count, HealthWire.maxBytes)
        XCTAssertEqual(try HealthWire.decodeRecords(data), [native])
        XCTAssertNoThrow(try native.withoutPayload.validate(headerOnly: true))
        XCTAssertThrowsError(try native.withoutPayload.validate()) // disk header never qualifies as wire payload
        for extra in [[:], ["bpm": 30.0], ["bpm": 200.0]] as [[String: Double]] {
            let r = native25ECG(extra: extra)
            XCTAssertEqual(try HealthWire.decodeRecords(HealthWire.records(r)), [r])
        }
        for bad in [fullECG(span: 24_999, duration: 25, payload: payload),
                    fullECG(span: 25_001, duration: 25, payload: payload),
                    fullECG(span: 25_000, duration: 30, payload: payload),
                    fullECG(span: 25_000, duration: 25, extra: ["bpm": 29], payload: payload),
                    fullECG(span: 25_000, duration: 25, extra: ["bpm": 201], payload: payload),
                    fullECG(span: 25_000, duration: 25, extra: ["heartRateBpm": 68], payload: payload),
                    fullECG(span: 25_000, duration: 25, payload: nil),
                    fullECG(span: 25_000, duration: 25),
                    fullECG(span: 25_000, duration: 25, payload: Data(repeating: 0, count: 24_998).base64EncodedString()),
                    // Same Base64 length, but wrong actual sample/byte count.
                    fullECG(span: 25_000, duration: 25, payload: Data(repeating: 0, count: 25_001).base64EncodedString()),
                    fullECG(span: 25_000, duration: 25, payload: Data(repeating: 0, count: 25_002).base64EncodedString()),
                    fullECG(span: 25_000, duration: 25, payload: String(payload.dropLast()))] {
            XCTAssertThrowsError(try bad.validate())
        }
        struct Envelope: Encodable { let records: [HealthRecord]; let type = "records"; let v = 1 }
        XCTAssertThrowsError(try HealthWire.decodeRecords(HealthWire.encode(Envelope(records: [native, row]))))
    }

    func testNative25ECGFragmentsAndColdDurableRead() throws {
        try verifyFullRateECGFragmentsAndColdDurableRead(native25ECG(extra: [:]))
    }

    func testFullRateECGFragmentsAndColdDurableRead() throws {
        try verifyFullRateECGFragmentsAndColdDurableRead(fullECG())
    }

    private func verifyFullRateECGFragmentsAndColdDurableRead(_ r: HealthRecord) throws {
        let data = try HealthWire.records(r)
        for fragmentSize in [16, 176, 500] {
            var cursor = HealthReadCursor()
            for offset in stride(from: 0, to: data.count, by: fragmentSize) {
                let hi = min(offset + fragmentSize, data.count)
                var frame = Data([1, UInt8(truncatingIfNeeded: offset), UInt8(offset >> 8),
                                  UInt8(truncatingIfNeeded: data.count), UInt8(data.count >> 8)])
                frame.append(data[offset..<hi])
                XCTAssertEqual(try cursor.accept(frame), hi == data.count)
            }
            XCTAssertEqual(cursor.buffer, data)
        }
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let name = UUID().uuidString, defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let peer = UUID(), sync = HealthPhoneSync(defaults: defaults, root: root)
        sync.connected(peer)
        XCTAssertTrue(sync.setEnabled(true, expectedPeerId: peer.uuidString))
        let saved = expectation(description: "500 Hz record durable")
        sync.receive(data, from: peer) { result in
            XCTAssertEqual(result, .saved(r.id)); saved.fulfill()
        }
        wait(for: [saved], timeout: 5)
        let restarted = HealthPhoneSync(defaults: defaults, root: root)
        restarted.connected(peer)
        XCTAssertEqual(try restarted.summaries(), [r.withoutPayload])
        XCTAssertEqual(try restarted.record(id: r.id), r)
        try restarted.deleteRecord(id: r.id)
        XCTAssertNil(try restarted.record(id: r.id))
    }

    func testMailboxDiscoveryStartsOnCacheMissAndStopsOnNegativeResponse() {
        XCTAssertEqual(HealthDiscovery.next(service:false, characteristic:false, completed:false), .service)
        XCTAssertEqual(HealthDiscovery.next(service:true, characteristic:false, completed:true), .characteristic)
        XCTAssertEqual(HealthDiscovery.next(service:true, characteristic:true, completed:false), .ready)
        XCTAssertEqual(HealthDiscovery.next(service:false, characteristic:false, completed:true), .unavailable)
    }

    func testHealthConnectedRevalidationRestoresPeerAfterTransientDrop() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let name = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let sync = HealthPhoneSync(defaults: defaults, root: root)
        let watch = UUID()
        sync.connected(watch)
        XCTAssertTrue(sync.setEnabled(true, expectedPeerId: watch.uuidString))
        XCTAssertTrue(sync.canSync)
        // Transient drop clears live peer while preserving consent pin.
        sync.connected(nil)
        XCTAssertFalse(sync.canSync)
        XCTAssertTrue(sync.isEnabled)
        // Revalidation once central CBPeripheral reattaches restores canSync without Stop/Start.
        sync.connected(watch)
        XCTAssertTrue(sync.canSync)
    }
    func testPullOnEnableManualRefreshAndStaleCompletion() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let name = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let sync = HealthPhoneSync(defaults: defaults, root: root)
        let watch = UUID()
        var pulls = [UUID]()
        var finish: ((Bool) -> Void)?
        sync.installPull { id, authorization, done in
            XCTAssertEqual(id, watch)
            pulls.append(authorization)
            finish = done
        }
        sync.connected(watch)
        sync.syncNow { XCTAssertFalse($0) }
        XCTAssertTrue(pulls.isEmpty)
        XCTAssertTrue(sync.setEnabled(true, expectedPeerId: watch.uuidString))
        let authorization = try XCTUnwrap(pulls.first)
        XCTAssertEqual(pulls.count, 1)
        sync.pullStarted(authorization)
        XCTAssertTrue(sync.isSyncing)
        sync.pullFinished(authorization, success: true)
        finish?(true)
        XCTAssertFalse(sync.isSyncing)
        XCTAssertNotNil(sync.lastSync)
        XCTAssertTrue(try sync.summaries().isEmpty)

        var result: Bool?
        sync.syncNow { result = $0 }
        XCTAssertEqual(pulls, [authorization, authorization])
        sync.pullStarted(authorization)
        sync.connected(UUID())
        XCTAssertFalse(sync.canSync)
        XCTAssertFalse(sync.isSyncing)
        XCTAssertNil(sync.lastSync)
        sync.pullFinished(authorization, success: true)
        finish?(true)
        XCTAssertEqual(result, false)
        sync.syncNow { XCTAssertFalse($0) }
        XCTAssertEqual(pulls.count, 2)
        sync.connected(watch)
        XCTAssertEqual(pulls.count, 3)
        XCTAssertNotEqual(pulls.last, authorization)
        XCTAssertTrue(sync.setEnabled(false))
        XCTAssertNil(sync.lastSync)
    }

    func testBodyCompositionSurvivesDurablePull() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let name = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let sync = HealthPhoneSync(defaults: defaults, root: root)
        let watch = UUID()
        sync.connected(watch)
        XCTAssertTrue(sync.setEnabled(true, expectedPeerId: watch.uuidString))
        let bia = HealthRecord(id: id, kind: "bia", startMs: 1, endMs: 2,
            values: ["bodyFatPercent": 22.5, "skeletalMuscleMassKg": 31, "totalBodyWaterLiters": 40],
            source: "samsung", quality: "measured")
        let saved = expectation(description: "Acknowledged after persistence")
        sync.persist(try HealthWire.records(bia), from: watch) { recordID in
            XCTAssertEqual(recordID, bia.id)
            saved.fulfill()
        }
        wait(for: [saved], timeout: 5)
        XCTAssertEqual(try sync.summaries(), [bia])
        XCTAssertEqual(try HealthPhoneSync(defaults: defaults, root: root).record(id: id), bia)
    }

    func testSettingsProposalRequiresPinnedConnectionAndOmitsPrivateControls() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:root) }
        let name = UUID().uuidString
        let defaults = UserDefaults(suiteName:name)!
        defer { defaults.removePersistentDomain(forName:name) }
        let sync = HealthPhoneSync(defaults:defaults,root:root)
        let watch = UUID()
        var payload: Data?
        sync.connected(watch) { data, _, done in payload = data; done(true) }
        sync.proposeSettings(HealthSettingsProposal(), expectedPeerId:watch.uuidString) { XCTAssertFalse($0) }
        XCTAssertNil(payload)
        XCTAssertTrue(sync.setEnabled(true,expectedPeerId:watch.uuidString))
        sync.proposeSettings(HealthSettingsProposal(), expectedPeerId:watch.uuidString) { XCTAssertTrue($0) }
        let object = try JSONSerialization.jsonObject(with:XCTUnwrap(payload))
        let request = try XCTUnwrap(object as? [String:Any])
        let settings = try XCTUnwrap(request["settings"] as? [String:Any])
        XCTAssertEqual(request["type"] as? String, "settings")
        XCTAssertEqual(settings["hr"] as? String, "EVERY_10_MIN_STILL")
        XCTAssertEqual(Set(settings.keys), ["hr","stress","sleep","oxygen","temperature","start","end","high","low"])
    }
    func testLocalProfileIndependentOfSyncAndErased() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:root) }
        let defaults = UserDefaults(suiteName:UUID().uuidString)!
        let sync = HealthPhoneSync(defaults:defaults,root:root)
        let profile = HealthUserProfile(heightCm:175,weightKg:70,sex:"male",age:30)
        try sync.saveProfile(profile)
        XCTAssertEqual(try sync.localProfile(),profile)
        XCTAssertFalse(sync.isEnabled)
        try sync.erase()
        XCTAssertNil(try sync.localProfile())
    }
    func testSameGoldenBytesAsKotlin() throws {
        let json=#"{"records":[{"endMs":2,"id":"00000000-0000-4000-8000-000000000001","kind":"heartRate","quality":"measured","source":"wear","startMs":1,"values":{"bpm":72}}],"type":"records","v":1}"#
        XCTAssertEqual(try HealthWire.records(row),Data(json.utf8))
        XCTAssertEqual(try HealthWire.decodeRecords(Data(json.utf8)),[row])
        XCTAssertEqual(String(decoding:try HealthWire.ack(id),as:UTF8.self),"{\"ids\":[\""+id+"\"],\"type\":\"ack\",\"v\":1}")
        XCTAssertEqual(String(decoding:try HealthWire.remote("heartRate",nil,id:id),as:UTF8.self),
            "{\"measurement\":\"heartRate\",\"requestId\":\""+id+"\",\"type\":\"measure\",\"v\":1}")
    }
    func testRefusesMalformedAndOversize() throws {
        let json=String(decoding:try HealthWire.records(row),as:UTF8.self)
        for bad in [json.replacingOccurrences(of:"heartRate",with:"unknown"),json+"x",json.replacingOccurrences(of:"\"bpm\":72",with:"\"bpm\":70,\"bpm\":72"),
            json.replacingOccurrences(of:"\"startMs\":1",with:"\"startMs\":4"),
            json.replacingOccurrences(of:"\"v\":1",with:"\"extra\":1,\"v\":1"),
            json.replacingOccurrences(of:"\"bpm\":72",with:"\"bpm\":\"72\""),String(repeating:" ",count:40961)] {
            XCTAssertThrowsError(try HealthWire.decodeRecords(Data(bad.utf8)))
        }
        XCTAssertThrowsError(try HealthWire.remote("invalid",nil))
        XCTAssertThrowsError(try HealthWire.remote(nil,.init(heightCm:175,weightKg:70,sex:"x",age:20)))
    }
    func testMTU23And185CursorRejectsGapsAndMixedTransfers() throws {
        let data=try HealthWire.records(row)
        for mtu in [23,185] {
            var cursor=HealthReadCursor(),pos=0
            while pos<data.count {
                let n=min(mtu-7,176,data.count-pos)
                let part=Data([1,UInt8(truncatingIfNeeded:pos),UInt8(pos>>8),UInt8(truncatingIfNeeded:data.count),UInt8(data.count>>8)])+data.subdata(in:pos..<(pos+n))
                XCTAssertEqual(try cursor.accept(part),pos+n==data.count)
                XCTAssertThrowsError(try cursor.accept(part))
                pos+=n
                XCTAssertEqual(cursor.next,Data([1,UInt8(truncatingIfNeeded:pos),UInt8(pos>>8)]))
            }
            XCTAssertEqual(cursor.buffer,data)
        }
        var cursor=HealthReadCursor()
        XCTAssertThrowsError(try cursor.accept(Data([1,1,0,3,0,0])))
        XCTAssertThrowsError(try cursor.accept(Data([1,0,0,255,255,0])))
    }
    func testStreamingRewindAndECGDelivery() throws {
        XCTAssertEqual(HealthReadCursor.rewind(raw:false,writeCapacity:nil), Data([3,0]))
        XCTAssertEqual(HealthReadCursor.rewind(raw:true,writeCapacity:182), Data([3,1,185,0]))
        XCTAssertEqual(HealthReadCursor.rewind(raw:false,writeCapacity:20), Data([3,0,23,0]))
        XCTAssertEqual(HealthReadCursor.rewind(raw:false,writeCapacity:514,sleepV2:true,largeFrames:true), Data([3,6,5,2]))
        XCTAssertEqual(HealthReadCursor.rewind(raw:false,writeCapacity:nil,largeFrames:true), Data([3,0]))
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:root) }
        let name = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName:name))
        defer { defaults.removePersistentDomain(forName:name) }
        let sync = HealthPhoneSync(defaults:defaults,root:root)
        let peer = UUID()
        sync.connected(peer)
        XCTAssertTrue(sync.setEnabled(true,expectedPeerId:peer.uuidString))
        func deliver(_ data: Data, expecting result: HealthPhoneSync.Delivery) {
            let saved = expectation(description:"Durable delivery result")
            sync.receive(data,from:peer) { actual in
                XCTAssertEqual(actual,result)
                saved.fulfill()
            }
            wait(for:[saved],timeout:5)
        }
        for seconds in [25,30] {
            let samples = Data((0..<(seconds*500)).map { UInt8(truncatingIfNeeded:$0) })
            let ecg = HealthRecord(id:UUID().uuidString.lowercased(),kind:"ecg",startMs:0,endMs:Int64(seconds*1000),
                values:["durationSec":Double(seconds),"sampleRateHz":250],source:"samsung",quality:"measured",
                payloadBase64:samples.base64EncodedString())
            let data = try HealthWire.records(ecg)
            var cursor = HealthReadCursor()
            for pos in stride(from:0,to:data.count,by:176) {
                let end = min(pos+176,data.count)
                let header = Data([1,UInt8(truncatingIfNeeded:pos),UInt8(pos>>8),
                                   UInt8(truncatingIfNeeded:data.count),UInt8(data.count>>8)])
                XCTAssertEqual(try cursor.accept(header+data.subdata(in:pos..<end)),end==data.count)
            }
            deliver(cursor.buffer,expecting:.saved(ecg.id))
            deliver(cursor.buffer,expecting:.saved(ecg.id))
            XCTAssertEqual(try HealthPhoneSync(defaults:defaults,root:root).record(id:ecg.id),ecg)
        }
        deliver(Data("{}".utf8),expecting:.rejected)
        deliver(try HealthWire.records(row),expecting:.saved(id))
        let conflict = HealthRecord(id:id,kind:"steps",startMs:1,endMs:2,values:["steps":3],source:"wear",quality:"measured")
        deliver(try HealthWire.records(conflict),expecting:.rejected)
        XCTAssertTrue(sync.setEnabled(false))
        deliver(try HealthWire.records(row),expecting:.unavailable)
    }

    func testDurableDedupAndExplicitErase() throws {
        let dir=FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString,isDirectory:true)
        defer {try? FileManager.default.removeItem(at:dir)}
        let a=HealthInbox(dir);try a.commit(row)
        let b=HealthInbox(dir);try b.commit(row);XCTAssertEqual(try b.records(),[row])
        let altered=HealthRecord(id:id,kind:"heartRate",startMs:1,endMs:2,values:["bpm":73],source:"wear",quality:"measured")
        XCTAssertThrowsError(try b.commit(altered))
        try b.erase();XCTAssertEqual(try a.records(),[])
    }
    func testOptInPinsPresentedPeerAndClearsOnRevocation() throws {
        let name=UUID().uuidString;let defaults=UserDefaults(suiteName:name)!;defer{defaults.removePersistentDomain(forName:name)}
        let s=HealthPhoneSync(defaults:defaults,root:FileManager.default.temporaryDirectory)
        let a=UUID(),b=UUID()
        XCTAssertFalse(s.setEnabled(true,expectedPeerId:a.uuidString))
        s.connected(a);XCTAssertFalse(s.setEnabled(true,expectedPeerId:b.uuidString));XCTAssertTrue(s.setEnabled(true,expectedPeerId:a.uuidString))
        s.connected(b);XCTAssertFalse(s.allowed(b));XCTAssertFalse(s.allowed(a))
        s.connected(a);XCTAssertTrue(s.allowed(a));s.setEnabled(false);XCTAssertFalse(s.allowed(a))
    }

    func testDeletingOneReadingIsDurableIdempotentAndBlocksReplay() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:root) }
        let name = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName:name))
        defer { defaults.removePersistentDomain(forName:name) }
        let peer = UUID()
        func deliver(_ record: HealthRecord, to sync: HealthPhoneSync) throws {
            let done = expectation(description:"delivery")
            sync.receive(try HealthWire.records(record), from:peer) { result in
                XCTAssertEqual(result,.saved(record.id)); done.fulfill()
            }
            wait(for:[done], timeout:5)
        }
        let other = HealthRecord(id: UUID().uuidString.lowercased(), kind:"steps", startMs:3, endMs:4,
                                 values:["steps":5], source:"wear", quality:"measured")
        let s = HealthPhoneSync(defaults:defaults,root:root)
        s.connected(peer); XCTAssertTrue(s.setEnabled(true,expectedPeerId:peer.uuidString))
        try deliver(row,to:s); try deliver(other,to:s)
        XCTAssertEqual(try s.summaries().count,2)
        XCTAssertThrowsError(try s.deleteRecord(id:"../other"))
        try s.deleteRecord(id:id); try s.deleteRecord(id:id)
        XCTAssertEqual(try s.summaries(),[other])
        let restarted = HealthPhoneSync(defaults:defaults,root:root)
        restarted.connected(peer)
        try deliver(row,to:restarted)
        XCTAssertNil(try restarted.record(id:id))
        XCTAssertEqual(try restarted.records(),[other])
        try restarted.erase()
        XCTAssertTrue(restarted.setEnabled(true,expectedPeerId:peer.uuidString))
        try deliver(row,to:restarted)
        XCTAssertEqual(try restarted.record(id:id),row)
    }

    func testSavedSettingsAreSamsungDefaultsThenRoundTripOffline() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:root) }
        let name = UUID().uuidString, defaults = try XCTUnwrap(UserDefaults(suiteName:name))
        defer { defaults.removePersistentDomain(forName:name) }
        let s = HealthPhoneSync(defaults:defaults,root:root)
        let d = s.loadSavedSettingsProposal()
        XCTAssertEqual(d.hr,"EVERY_10_MIN_STILL"); XCTAssertEqual(d.stress,"MANUAL_ONLY")
        XCTAssertEqual([d.sleep,d.oxygen,d.temperature,d.start,d.end,d.high,d.low],[1,1,1,-1,-1,0,0])
        var edited = d; edited.hr = "MANUAL_ONLY"; edited.sleep = 0
        s.saveSettingsProposal(edited)
        XCTAssertEqual(HealthPhoneSync(defaults:defaults,root:root).loadSavedSettingsProposal(), edited)
        XCTAssertFalse(s.isEnabled)
    }

    func testReceiveDoesNotHoldSessionStateWhileStagingAndRevocationPreventsPublication() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:root) }
        let name = UUID().uuidString, defaults = try XCTUnwrap(UserDefaults(suiteName:name))
        defer { defaults.removePersistentDomain(forName:name) }
        let staged = expectation(description:"staged but not published")
        let unblock = DispatchSemaphore(value:0)
        let sync = HealthPhoneSync(defaults:defaults,root:root) {
            staged.fulfill()
            XCTAssertEqual(unblock.wait(timeout:.now()+5),.success)
        }
        let peer = UUID()
        sync.connected(peer); XCTAssertTrue(sync.setEnabled(true,expectedPeerId:peer.uuidString))
        let delivered = expectation(description:"no stale ACK")
        sync.receive(try HealthWire.records(row),from:peer) {
            XCTAssertEqual($0,.unavailable); delivered.fulfill()
        }
        wait(for:[staged],timeout:5)
        let responsive = expectation(description:"session reads and revocation finish with slow storage")
        DispatchQueue.global().async {
            XCTAssertEqual(sync.candidatePeerId,peer.uuidString)
            XCTAssertTrue(sync.canSync); XCTAssertFalse(sync.isSyncing); XCTAssertNil(sync.lastSync)
            XCTAssertTrue(sync.setEnabled(false))
            responsive.fulfill()
        }
        wait(for:[responsive],timeout:2)
        unblock.signal()
        wait(for:[delivered],timeout:5)
        XCTAssertNil(try sync.record(id:id)); XCTAssertTrue(try sync.records().isEmpty)
    }
}

extension HealthWireTests {
    private func sleepEpoch(_ start:Int64 = 60_000, session:Double = 60_000, samples:Double = 750,
                            extra:[String:Double] = [:], payload:String? = nil,
                            quality:String = "measured", source:String = "wear", duration:Int64 = 30_000,
                            id:String = UUID().uuidString.lowercased()) -> HealthRecord {
        .init(id:id,kind:"sleepEpoch",startMs:start,endMs:start+duration,
              values:["sessionMs":session,"accSamples":samples].merging(extra) { _,last in last },
              source:source,quality:quality,payloadBase64:payload)
    }
    private func marker(_ start:Int64 = 60_000, until:Int64 = 120_000, count:Double = 2) -> HealthRecord {
        .init(id:UUID().uuidString.lowercased(),kind:"sleepSession",startMs:start,endMs:until,
              values:["epochs":count],source:"wear",quality:"measured")
    }
    private func beatPairs(_ pairs:[(Int,Int)]) -> String {
        var data = Data()
        for (offset, ibi) in pairs {
            for value in [offset,ibi] {
                data.append(UInt8(truncatingIfNeeded:value))
                data.append(UInt8(truncatingIfNeeded:value >> 8))
            }
        }
        return data.base64EncodedString()
    }

    func testSleepWireAcceptsOnlyPublicAlignedEpochsAndBoundedMeasuredFeatures() throws {
        let valid = sleepEpoch(extra:["motionVariance":0.02,"hrMedianBpm":75,"hrMinBpm":75],
                              payload:beatPairs([(0,800),(800,800)]))
        XCTAssertEqual(try HealthWire.decodeRecords(HealthWire.records(valid)),[valid])
        XCTAssertNoThrow(try sleepEpoch(samples:0,quality:"unknown").validate())
        XCTAssertNoThrow(try sleepEpoch(payload:beatPairs((0..<128).map { ($0*200,300) })).validate())
        for bad in [
            sleepEpoch(60_001), sleepEpoch(duration:29_999), sleepEpoch(session:30_000.2), sleepEpoch(session:90_000),
            sleepEpoch(43_260_000), sleepEpoch(samples:675.5), sleepEpoch(samples:751),
            sleepEpoch(samples:674,extra:["motionVariance":0]), sleepEpoch(extra:["motionVariance":120_001]),
            sleepEpoch(extra:["hrMinBpm":201]), sleepEpoch(extra:["hrMinBpm":80,"hrMedianBpm":70]),
            sleepEpoch(extra:["rmssdMs":1701]), sleepEpoch(extra:["sdnnMs":-1]), sleepEpoch(extra:["invented":1]),
            sleepEpoch(source:"samsung"), sleepEpoch(quality:"estimated"), sleepEpoch(quality:"unknown"),
            sleepEpoch(samples:0,payload:beatPairs([(0,800)]),quality:"unknown"),
            sleepEpoch(payload:beatPairs([(30000,800)])), sleepEpoch(payload:beatPairs([(0,299)])),
            sleepEpoch(payload:beatPairs([(0,2001)])), sleepEpoch(payload:beatPairs([(1,800),(1,800)])),
            sleepEpoch(payload:beatPairs([(1000,800),(0,800)])), sleepEpoch(payload:"AAAA"),
            sleepEpoch(payload:Data(repeating:0,count:516).base64EncodedString()),
            marker(until:120_001), marker(count:3), marker(until:43_290_000,count:1441)
        ] { XCTAssertThrowsError(try bad.validate()) }
        let null = String(decoding:try HealthWire.records(sleepEpoch()),as:UTF8.self)
            .replacingOccurrences(of:"\"quality\":",with:"\"payloadBase64\":null,\"quality\":")
        XCTAssertThrowsError(try HealthWire.decodeRecords(Data(null.utf8)))
    }


    func testGoldenSleepRecordBytesAndMarker() throws {
        let r = sleepEpoch(payload:beatPairs([(0,800),(800,800)]),id:id)
        let epoch = #"{"records":[{"endMs":90000,"id":"00000000-0000-4000-8000-000000000001","kind":"sleepEpoch","payloadBase64":"AAAgAyADIAM=","quality":"measured","source":"wear","startMs":60000,"values":{"accSamples":750,"sessionMs":60000}}],"type":"records","v":1}"#
        XCTAssertEqual(try HealthWire.records(r),Data(epoch.utf8))
        XCTAssertEqual(try HealthWire.decodeRecords(Data(epoch.utf8)),[r])
        let end = #"{"records":[{"endMs":120000,"id":"00000000-0000-4000-8000-000000000002","kind":"sleepSession","quality":"measured","source":"wear","startMs":60000,"values":{"epochs":2}}],"type":"records","v":1}"#
        XCTAssertEqual(try HealthWire.records(XCTUnwrap(HealthWire.decodeRecords(Data(end.utf8)).first)),Data(end.utf8))
    }

    func testAmbiguousSessionNeverUnsealsBeatPayloadsAndUnshippedRowsDoNotBlockLegacy() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:root) }
        let inbox = HealthInbox(root)
        try inbox.commit(row)
        let a = sleepEpoch(payload:beatPairs([(0,800)])), b = sleepEpoch(90_000,payload:beatPairs([(0,800)]))
        try inbox.commit(a); try inbox.commit(b); try inbox.commit(marker())
        let old = sleepEpoch(source:"samsung")
        try HealthWire.encode(old).write(to:root.appendingPathComponent(old.id).appendingPathExtension("json"))
        let loaded = HealthInbox(root), headers = try loaded.summaries()
        XCTAssertNil(try loaded.record(old.id))
        XCTAssertTrue(headers.contains(row))
        XCTAssertFalse(headers.contains { $0.id == old.id })
        XCTAssertTrue(headers.allSatisfy { $0.payloadBase64 == nil })
        XCTAssertEqual(try loaded.dashboardRecords(headers,stillAllowed:{true}).filter { $0.payloadBase64 != nil }.count,2)
        let duplicate = sleepEpoch(payload:beatPairs([(0,800)]))
        try loaded.commit(duplicate)
        XCTAssertTrue(try loaded.dashboardRecords(loaded.summaries(),stillAllowed:{true}).allSatisfy { $0.payloadBase64 == nil })
        try loaded.delete(id:duplicate.id)
        try loaded.commit(marker())
        XCTAssertTrue(try loaded.dashboardRecords(loaded.summaries(),stillAllowed:{true}).allSatisfy { $0.payloadBase64 == nil })
    }

    func testSleepCapabilityFallbackNeverExposesNewKindsToLegacyPeer() {
        for raw in [false,true] {
            var mode:HealthPullMode? = .sleepStreaming
            var requests = [Data]()
            while let m = mode {
                requests.append(HealthReadCursor.rewind(raw:raw,writeCapacity:m.streaming ? 182 : nil,sleepV2:m.sleep))
                mode = m.fallback
            }
            let bit:UInt8 = raw ? 1 : 0
            XCTAssertEqual(requests,[Data([3,bit|2,185,0]),Data([3,bit,185,0]),Data([3,bit])])
        }
    }

    func testSleepSharingIsPeerPinnedSeparatelyNegotiatedAndSummariesNeverHaveRawBeats() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:root) }
        let name = UUID().uuidString, defaults = try XCTUnwrap(UserDefaults(suiteName:name))
        defer { defaults.removePersistentDomain(forName:name) }
        let peer = UUID(), other = UUID(), sync = HealthPhoneSync(defaults:defaults,root:root)
        let a = sleepEpoch(payload:beatPairs([(0,800)])), b = sleepEpoch(90_000,payload:beatPairs([(100,801)]))
        let end = marker()
        func deliver(_ r:HealthRecord, to s:HealthPhoneSync, as device:UUID, flag:Bool, token:UUID? = nil, _ want:HealthPhoneSync.Delivery) throws {
            let done = expectation(description:"persist \(r.kind)")
            s.receive(try HealthWire.records(r),from:device,expectedAuthorization:token,negotiatedSleep:flag) { result in
                XCTAssertEqual(result,want); done.fulfill()
            }
            wait(for:[done],timeout:5)
        }
        sync.connected(peer)
        XCTAssertFalse(sync.setSleepFeaturesEnabled(true,expectedPeerId:peer.uuidString))
        XCTAssertTrue(sync.setEnabled(true,expectedPeerId:peer.uuidString))
        let oldEpoch = sync.dashboardAuthorization
        sync.rawExportEnabled = true
        XCTAssertFalse(sync.sleepFeaturesEnabled)
        XCTAssertFalse(sync.setSleepFeaturesEnabled(true,expectedPeerId:other.uuidString))
        try deliver(a,to:sync,as:peer,flag:true,.rejected)
        XCTAssertTrue(sync.setSleepFeaturesEnabled(true,expectedPeerId:peer.uuidString))
        try deliver(a,to:sync,as:other,flag:true,.unavailable)
        try deliver(a,to:sync,as:peer,flag:true,token:oldEpoch,.unavailable)
        try deliver(a,to:sync,as:peer,flag:false,.rejected)
        try deliver(a,to:sync,as:peer,flag:true,.saved(a.id))
        try deliver(end,to:sync,as:peer,flag:true,.saved(end.id))
        XCTAssertTrue(try sync.dashboardSnapshot().analyticsRecords.allSatisfy { $0.payloadBase64 == nil })
        try deliver(b,to:sync,as:peer,flag:true,.saved(b.id))
        let snapshot = try sync.dashboardSnapshot()
        XCTAssertEqual(snapshot.contentRevision,sync.dashboardContentRevision)
        try deliver(a,to:sync,as:peer,flag:true,.saved(a.id))
        XCTAssertEqual(snapshot.contentRevision,sync.dashboardContentRevision)
        XCTAssertTrue(snapshot.summaries.allSatisfy { $0.payloadBase64 == nil })
        XCTAssertEqual(snapshot.analyticsRecords.filter { $0.payloadBase64 != nil }.count,2)
        XCTAssertTrue(try sync.records().allSatisfy { $0.payloadBase64 == nil })
        XCTAssertEqual(try sync.record(id:a.id),a)
        let restarted = HealthPhoneSync(defaults:defaults,root:root)
        restarted.connected(peer)
        XCTAssertTrue(restarted.sleepFeaturesEnabled)
        try restarted.deleteRecord(id:a.id)
        try deliver(a,to:restarted,as:peer,flag:true,.saved(a.id))
        XCTAssertNil(try restarted.record(id:a.id))
        XCTAssertTrue(try restarted.dashboardSnapshot().analyticsRecords.allSatisfy { $0.payloadBase64 == nil })
        XCTAssertTrue(restarted.setSleepFeaturesEnabled(false,expectedPeerId:nil))
        XCTAssertTrue(try restarted.dashboardSnapshot().analyticsRecords.isEmpty)
        XCTAssertNil(try restarted.record(id:b.id)?.payloadBase64)
        try deliver(b,to:restarted,as:peer,flag:true,.rejected)
        restarted.connected(other)
        XCTAssertTrue(restarted.setEnabled(true,expectedPeerId:other.uuidString))
        XCTAssertFalse(restarted.sleepFeaturesEnabled)
    }
    func testSleepReceiptRequiredEvenWithRestoredDefaultsAndRawOptIn() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:root) }
        let name = UUID().uuidString, defaults = try XCTUnwrap(UserDefaults(suiteName:name))
        defer { defaults.removePersistentDomain(forName:name) }
        let sync = HealthPhoneSync(defaults:defaults,root:root), peer = UUID()
        sync.connected(peer); XCTAssertTrue(sync.setEnabled(true,expectedPeerId:peer.uuidString))
        XCTAssertTrue(sync.setSleepFeaturesEnabled(true,expectedPeerId:peer.uuidString))
        let cookie = root.appendingPathComponent("LoxisHealthConsent/sleep-features-peer")
        try FileManager.default.removeItem(at:cookie)
        let restored = HealthPhoneSync(defaults:defaults,root:root)
        restored.connected(peer)
        XCTAssertTrue(restored.canSync)
        XCTAssertFalse(restored.sleepFeaturesEnabled)
    }
    func testRevokingOnlySleepConsentBeforePublishDoesNotAcknowledgeOrStoreBeats() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at:root) }
        let name = UUID().uuidString, defaults = try XCTUnwrap(UserDefaults(suiteName:name))
        defer { defaults.removePersistentDomain(forName:name) }
        let staged = expectation(description:"staged"), done = expectation(description:"not saved")
        let unblock = DispatchSemaphore(value:0)
        let sync = HealthPhoneSync(defaults:defaults,root:root) {
            staged.fulfill(); XCTAssertEqual(unblock.wait(timeout:.now()+5),.success)
        }
        let peer = UUID(), r = sleepEpoch(payload:beatPairs([(0,800)]))
        sync.connected(peer)
        XCTAssertTrue(sync.setEnabled(true,expectedPeerId:peer.uuidString))
        XCTAssertTrue(sync.setSleepFeaturesEnabled(true,expectedPeerId:peer.uuidString))
        sync.receive(try HealthWire.records(r),from:peer,expectedAuthorization:sync.dashboardAuthorization,negotiatedSleep:true) {
            XCTAssertEqual($0,.unavailable); done.fulfill()
        }
        wait(for:[staged],timeout:5)
        XCTAssertTrue(sync.setSleepFeaturesEnabled(false,expectedPeerId:nil))
        XCTAssertTrue(sync.canSync)
        unblock.signal()
        wait(for:[done],timeout:5)
        XCTAssertNil(try sync.record(id:r.id))
    }

    func testBatchRewindFlagMultiRecordDecodeCommitAndSettledMarkerlessUnseal() throws {
        // Bit 3 (0x08) is batchRecords: flags = sleepV2(2) | largeFrames(4) | batchRecords(8) = 14.
        XCTAssertEqual(HealthReadCursor.rewind(raw: false, writeCapacity: 514, sleepV2: true, largeFrames: true, batchRecords: true), Data([3, 14, 5, 2]))
        XCTAssertEqual(HealthReadCursor.rewind(raw: true, writeCapacity: 514, sleepV2: true, largeFrames: true, batchRecords: true), Data([3, 15, 5, 2]))
        XCTAssertEqual(HealthReadCursor.rewind(raw: false, writeCapacity: nil, sleepV2: true, largeFrames: true, batchRecords: true), Data([3, 2]))

        // Decode 16 records in one envelope; reject 0 and 17.
        struct Envelope: Encodable { let records: [HealthRecord]; let type = "records"; let v = 1 }
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        let start: Int64 = ((nowMs - 3_600_000) / 30_000) * 30_000
        let epochs = (0..<60).map { i in
            sleepEpoch(start + Int64(i) * 30_000, session: Double(start), payload: beatPairs([(0, 800), (800, 800)]))
        }
        let batch16 = Array(epochs.prefix(16))
        let encoded16 = try HealthWire.encode(Envelope(records: batch16))
        XCTAssertEqual(try HealthWire.decodeRecords(encoded16), batch16)
        XCTAssertThrowsError(try HealthWire.decodeRecords(try HealthWire.encode(Envelope(records: []))))
        XCTAssertThrowsError(try HealthWire.decodeRecords(try HealthWire.encode(Envelope(records: Array(epochs.prefix(17))))))

        // receiveBatch enforces consent, commits atomically, and handles single vs multi outcomes.
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let name = UUID().uuidString, defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let sync = HealthPhoneSync(defaults: defaults, root: root)
        let peer = UUID()
        sync.connected(peer)
        XCTAssertTrue(sync.setEnabled(true, expectedPeerId: peer.uuidString))
        func deliverBatch(_ data: Data, sleep: Bool, expecting want: HealthPhoneSync.BatchDelivery) {
            let done = expectation(description: "batch delivery")
            sync.receiveBatch(data, from: peer, expectedAuthorization: sync.dashboardAuthorization, negotiatedSleep: sleep) {
                XCTAssertEqual($0, want); done.fulfill()
            }
            wait(for: [done], timeout: 5)
        }
        // Without sleepFeaturesEnabled, multi-record sleep batch is rejected with full count (no partial writes).
        deliverBatch(encoded16, sleep: true, expecting: .rejected(recordCount: 16))
        deliverBatch(Data("{}".utf8), sleep: true, expecting: .rejected(recordCount: 0))
        XCTAssertTrue(try sync.summaries().isEmpty)

        // With sleepFeaturesEnabled, all 60 epochs save in 16-row chunks + 12-row tail.
        XCTAssertTrue(sync.setSleepFeaturesEnabled(true, expectedPeerId: peer.uuidString))
        let token = sync.dashboardAuthorization
        sync.pullStarted(token)
        XCTAssertFalse(sync.allowMarkerlessRecovery)
        for chunkStart in stride(from: 0, to: epochs.count, by: 16) {
            let slice = Array(epochs[chunkStart..<min(chunkStart + 16, epochs.count)])
            deliverBatch(try HealthWire.encode(Envelope(records: slice)), sleep: true, expecting: .savedBatch)
        }
        // Single-record envelope returns savedSingle(id) for legacy 0x02 receipt.
        deliverBatch(try HealthWire.records(row), sleep: true, expecting: .savedSingle(row.id))

        // While pulling or after a failed pull, markerless recovery stays blocked (no partial-pull classification).
        let lastEnd: Int64 = start + Int64(epochs.count) * 30_000
        let inProgress = Date(timeIntervalSince1970: Double(lastEnd + CoreMLSleepStageV2.settledGapMs - 1_000) / 1000)
        let settled = Date(timeIntervalSince1970: Double(lastEnd + CoreMLSleepStageV2.settledGapMs + 1_000) / 1000)
        XCTAssertTrue(try sync.dashboardSnapshot(now: settled).analyticsRecords.allSatisfy { $0.payloadBase64 == nil })
        sync.pullFinished(token, success: false)
        XCTAssertFalse(sync.allowMarkerlessRecovery)
        XCTAssertTrue(try sync.dashboardSnapshot(now: settled).analyticsRecords.allSatisfy { $0.payloadBase64 == nil })

        // Clean pull completion re-enables markerless recovery for settled (>= 10 min) contiguous sessions.
        sync.pullStarted(token)
        sync.pullFinished(token, success: true)
        XCTAssertTrue(sync.allowMarkerlessRecovery)
        XCTAssertTrue(try sync.dashboardSnapshot(now: inProgress).analyticsRecords.allSatisfy { $0.payloadBase64 == nil })
        let unsealed = try sync.dashboardSnapshot(now: settled)
        XCTAssertEqual(unsealed.analyticsRecords.filter { $0.kind == "sleepEpoch" && $0.payloadBase64 != nil }.count, 60)

        // Revocation between staged batch rows rejects without acknowledging.
        let staged = expectation(description: "staged batch")
        let unblock = DispatchSemaphore(value: 0)
        var calls = 0
        let gated = HealthPhoneSync(defaults: defaults, root: root) {
            calls += 1
            if calls == 1 { staged.fulfill(); XCTAssertEqual(unblock.wait(timeout: .now() + 5), .success) }
        }
        gated.connected(peer)
        XCTAssertTrue(gated.setEnabled(true, expectedPeerId: peer.uuidString))
        XCTAssertTrue(gated.setSleepFeaturesEnabled(true, expectedPeerId: peer.uuidString))
        let fresh = [sleepEpoch(start + 60 * 30_000, session: Double(start), payload: beatPairs([(0, 800)])),
                     sleepEpoch(start + 61 * 30_000, session: Double(start), payload: beatPairs([(0, 800)]))]
        let blockedDone = expectation(description: "revoked batch")
        gated.receiveBatch(try HealthWire.encode(Envelope(records: fresh)), from: peer, expectedAuthorization: gated.dashboardAuthorization, negotiatedSleep: true) {
            XCTAssertEqual($0, .unavailable); blockedDone.fulfill()
        }
        wait(for: [staged], timeout: 5)
        XCTAssertTrue(gated.setSleepFeaturesEnabled(false, expectedPeerId: nil))
        unblock.signal()
        wait(for: [blockedDone], timeout: 5)
        XCTAssertNil(try gated.record(id: fresh[0].id))
        XCTAssertNil(try gated.record(id: fresh[1].id))
    }

    func testRetentionPrunesExpiredRecordsWithoutTombstonesAndRespectsFloorAndZero() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let recordsDir = root.appendingPathComponent("records", isDirectory: true)
        let consentDir = root.appendingPathComponent("consent", isDirectory: true)
        let inbox = HealthInbox(recordsDir, consentDirectory: consentDir)

        let now = Date(timeIntervalSince1970: 1_800_000_000)
        let nowMs = Int64(now.timeIntervalSince1970 * 1000)
        let dayMs: Int64 = 86_400_000
        let aligned = { (ms: Int64) -> Int64 in (ms / 30_000) * 30_000 }

        func vital(_ daysAgo: Double, kind: String = "heartRate", values: [String: Double] = ["bpm": 68]) -> HealthRecord {
            let end = nowMs - Int64(daysAgo * Double(dayMs))
            return HealthRecord(id: UUID().uuidString.lowercased(), kind: kind,
                                startMs: end - 60_000, endMs: end,
                                values: values, source: "wear", quality: "measured")
        }
        func rawEpoch(_ daysAgo: Double) -> HealthRecord {
            let start = aligned(nowMs - Int64(daysAgo * Double(dayMs)))
            return sleepEpoch(start, session: Double(start), payload: beatPairs([(0, 800)]))
        }

        let recentVital = vital(10)
        let floorEdgeVital = vital(14.01) // < 14d + 1h floor: MUST NOT delete even at retentionDays=14
        let midVital = vital(20)          // kept at 30d, pruned at 14d
        let oldVital = vital(35)          // pruned at 30d
        let raw15d = rawEpoch(15)         // kept at 16d raw cap
        let raw17d = rawEpoch(17)         // pruned at min(retentionDays, 16) = 16d even when retentionDays=30 or 90
        let all = [recentVital, floorEdgeVital, midVital, oldVital, raw15d, raw17d]
        try inbox.commitBatch(all)
        XCTAssertEqual(try inbox.summaries().count, all.count)

        // retentionDays == 0 (Never) deletes nothing.
        XCTAssertEqual(try inbox.pruneExpired(retentionDays: 0, now: now), 0)
        XCTAssertEqual(try inbox.summaries().count, all.count)

        // retentionDays == 30 deletes oldVital (35d) and raw17d (17d > 16d raw cap), keeps everything else.
        XCTAssertEqual(try inbox.pruneExpired(retentionDays: 30, now: now), 2)
        let remaining30 = Set(try inbox.summaries().map(\.id))
        XCTAssertEqual(remaining30, Set([recentVital.id, floorEdgeVital.id, midVital.id, raw15d.id]))

        // Pruning must NOT create or bloat deleted-ids.json tombstones.
        let tombstonesURL = consentDir.appendingPathComponent("deleted-ids.json")
        XCTAssertFalse(FileManager.default.fileExists(atPath: tombstonesURL.path))

        // retentionDays == 14 deletes midVital (20d) and raw15d (15d > 14d+1h floor), keeps recent + floor edge.
        XCTAssertEqual(try inbox.pruneExpired(retentionDays: 14, now: now), 2)
        let remaining14 = Set(try inbox.summaries().map(\.id))
        XCTAssertEqual(remaining14, Set([recentVital.id, floorEdgeVital.id]))

        // Re-commit after pruning works cleanly (usage cache stayed consistent).
        let replacement = vital(1)
        try inbox.commit(replacement)
        XCTAssertEqual(try inbox.summaries().count, 3)

        // HealthPhoneSync retentionDays persists valid options (default 30) and falls back on invalid values.
        let name = UUID().uuidString, defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let sync = HealthPhoneSync(defaults: defaults, root: root)
        XCTAssertEqual(sync.retentionDays, 30)
        sync.retentionDays = 90
        XCTAssertEqual(sync.retentionDays, 90)
        sync.retentionDays = 7 // invalid option falls back to 30
        XCTAssertEqual(sync.retentionDays, 30)
    }
}

extension HealthWireTests {
    func testSnapshotVersionProvenanceAndAutoExportRetryReconnectRevoke() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let name = UUID().uuidString, defaults = try XCTUnwrap(UserDefaults(suiteName: name))
        defer { defaults.removePersistentDomain(forName: name) }
        let sync = HealthPhoneSync(defaults: defaults, root: root), peer = UUID()
        // Ordinary local export does not require an active or approved watch.
        let offline = sync.dashboardSnapshotVersion
        XCTAssertTrue(sync.isCurrentDashboardSnapshot(offline))
        XCTAssertNil(sync.beginAutoExport(offline))
        sync.connected(peer)
        XCTAssertTrue(sync.setEnabled(true, expectedPeerId: peer.uuidString))
        let first = try sync.dashboardSnapshotWithDiagnostics().version
        XCTAssertEqual(first, sync.dashboardSnapshotVersion)
        let failed = try XCTUnwrap(sync.beginAutoExport(first))
        XCTAssertNil(sync.beginAutoExport(first)) // in flight
        sync.finishAutoExport(failed, version: first)
        XCTAssertNil(sync.beginAutoExport(first)) // repeated link notification is not an explicit retry
        let firstAttempt = try XCTUnwrap(sync.beginAutoExport(first, forcePermissionCheck: true))
        let rows = [
            row,
            HealthRecord(id: UUID().uuidString.lowercased(), kind: "hrv", startMs: 1, endMs: 2,
                values: ["sdnnMs": 42], source: "wear", quality: "measured")
        ]
        let partial = HealthAutoExportAuthorizationPlan.build(records: rows) { $0 == .heartRateBPM }
        XCTAssertEqual(partial.authorizedMetrics, [.heartRateBPM])
        XCTAssertEqual(partial.waitingTypeCount, 1)
        let firstPending = try XCTUnwrap(sync.pendingAutoExportIDs(firstAttempt, version: first,
            authorizedIDs: partial.authorizedIDs))
        XCTAssertEqual(firstPending.count, 1)
        sync.acknowledgeAutoExport(firstAttempt, version: first, ids: firstPending)
        sync.finishAutoExport(firstAttempt, version: first)
        XCTAssertNil(sync.beginAutoExport(first))

        // Returning from Apple Settings with new permission, unchanged local
        // content: select only the previously blocked type.
        let granted = HealthAutoExportAuthorizationPlan.build(records: rows) { _ in true }
        XCTAssertEqual(granted.waitingTypeCount, 0)
        let secondAttempt = try XCTUnwrap(sync.beginAutoExport(first, forcePermissionCheck: true))
        let secondPending = try XCTUnwrap(sync.pendingAutoExportIDs(secondAttempt, version: first,
            authorizedIDs: granted.authorizedIDs))
        XCTAssertEqual(secondPending.count, 1)
        XCTAssertTrue(secondPending.isDisjoint(with: firstPending))
        var selection = HealthExportSelection()
        let resumed = rows.flatMap { selection.select($0, onlyIDs: secondPending, allowing: { _ in true }) }
        XCTAssertEqual(resumed.map(\.metric), [.sdnnMs])
        // Native success may arrive after reconnect: remember confirmation
        // for the same consent/content without reauthorizing the old rows.
        sync.connected(nil)
        sync.connected(peer)
        sync.acknowledgeAutoExport(secondAttempt, version: first, ids: secondPending)
        sync.finishAutoExport(secondAttempt, version: first)
        let reconnected = sync.dashboardSnapshotVersion
        XCTAssertNotEqual(first, reconnected)
        XCTAssertEqual(first.content, reconnected.content)
        XCTAssertEqual(sync.autoExportKey(for: reconnected), firstAttempt)
        let afterReconnect = try XCTUnwrap(sync.beginAutoExport(reconnected))
        XCTAssertEqual(sync.pendingAutoExportIDs(afterReconnect, version: reconnected,
            authorizedIDs: granted.authorizedIDs), [])
        sync.finishAutoExport(afterReconnect, version: reconnected)
        XCTAssertNil(sync.withCurrentDashboardSnapshot(first) { XCTFail("Old rows reauthorized"); return true })
        sync.autoExportPreferenceChanged()
        let newAttempt = try XCTUnwrap(sync.beginAutoExport(reconnected, forcePermissionCheck: true))
        XCTAssertNotEqual(newAttempt, firstAttempt)
        XCTAssertTrue(sync.setEnabled(false))
        XCTAssertNil(sync.pendingAutoExportIDs(newAttempt, version: reconnected, authorizedIDs: granted.authorizedIDs))
        sync.acknowledgeAutoExport(newAttempt, version: reconnected, ids: granted.authorizedIDs)
        sync.finishAutoExport(newAttempt, version: reconnected)
        XCTAssertNil(sync.withCurrentDashboardSnapshot(reconnected) { XCTFail("Revoked export published"); return true })
        XCTAssertNil(sync.beginAutoExport(sync.dashboardSnapshotVersion))
        XCTAssertTrue(sync.isCurrentDashboardSnapshot(sync.dashboardSnapshotVersion)) // local access remains
    }
}


extension HealthWireTests {
    func testEnergyMetadataClosedSchemasAndDSTDay() throws {
        let zone = try XCTUnwrap(TimeZone(identifier: "America/New_York"))
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = zone
        let date = try XCTUnwrap(calendar.date(from: .init(year: 2026, month: 3, day: 8)))
        let start = Int64(date.timeIntervalSince1970 * 1000)
        let end = Int64(try XCTUnwrap(calendar.date(byAdding: .day, value: 1, to: date)).timeIntervalSince1970 * 1000)
        let expected = Double(end - start)
        XCTAssertEqual(expected, 23 * 3_600_000)
        let active: [String: Double] = ["version": 1, "provider": 1, "policy": 0, "maxActiveDurationMs": 300_000,
                                         "observedMs": expected, "expectedMs": expected, "complete": 1]
        let sleep: [String: Double] = ["version": 1, "role": 1, "preEpochs": 20, "activeEpochs": 60, "confirmation": 1]
        func day(_ zoneID: String? = "America/New_York", _ values: [String: Double]? = nil,
                 from: Int64? = nil, to: Int64? = nil) -> HealthRecord {
            .init(id: id, kind: "activityDayV1", startMs: from ?? start, endMs: to ?? end,
                  values: values ?? active, source: "wear", quality: "measured", timeZoneIdentifier: zoneID)
        }
        func context(_ zoneID: String? = "America/New_York", _ values: [String: Double]? = nil,
                     from: Int64? = nil, payload: String? = nil) -> HealthRecord {
            .init(id: id, kind: "sleepContextV1", startMs: from ?? start, endMs: start + 80 * 30_000,
                  values: values ?? sleep, source: "wear", quality: "measured", payloadBase64: payload,
                  timeZoneIdentifier: zoneID)
        }
        for row in [day(), context(), context(nil)] {
            XCTAssertEqual(try HealthWire.decodeRecords(HealthWire.records(row)), [row])
        }
        for row in [day(nil), day("UTC"), day(from: start + 1), day(to: end + 1),
                    day(zone.identifier, active.merging(["maxActiveDurationMs": 12.5]) { _, new in new }),
                    day(zone.identifier, active.merging(["observedMs": expected - 1]) { _, new in new }),
                    context("GMT+02:00"), context("Europe/Invalid"), context(String(repeating: "x", count: 65)),
                    context("Ky\u{00EF}v"), context(from: start + 1), context(payload: "AAAA"),
                    context(zone.identifier, sleep.merging(["extra": 1]) { _, new in new }),
                    context(zone.identifier, sleep.merging(["activeEpochs": 59]) { _, new in new }),
                    context(zone.identifier, sleep.merging(["confirmation": 0.5]) { _, new in new })] {
            XCTAssertThrowsError(try row.validate(), "\(row)")
        }
        let ordinary = HealthRecord(id: id, kind: "heartRate", startMs: start, endMs: start, values: ["bpm": 72],
                                    source: "wear", quality: "measured", timeZoneIdentifier: zone.identifier)
        XCTAssertThrowsError(try ordinary.validate())
        let validWire = try HealthWire.records(context())
        let string = try XCTUnwrap(String(data: validWire, encoding: .utf8))
        let unknown = string.replacingOccurrences(of: "\"kind\":", with: "\"unknown\":1,\"kind\":")
        XCTAssertThrowsError(try HealthWire.decodeRecords(Data(unknown.utf8)))
    }

    func testEnergyMetadataNegotiationAndColdStorageKeepCaptureTimezone() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let suite = UUID().uuidString, defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let peer = UUID()
        let phone = HealthPhoneSync(defaults: defaults, root: root)
        phone.connected(peer)
        XCTAssertTrue(phone.setEnabled(true, expectedPeerId: peer.uuidString))
        XCTAssertTrue(phone.setSleepFeaturesEnabled(true, expectedPeerId: peer.uuidString))
        let zone = "Etc/UTC"
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = try XCTUnwrap(TimeZone(identifier: zone))
        let end = Int64(calendar.startOfDay(for: Date()).timeIntervalSince1970 * 1000)
        let start = end - 86_400_000
        let sleep = HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepContextV1", startMs: start, endMs: start + 30_000,
            values: ["version": 1, "role": 0, "preEpochs": 0, "activeEpochs": 1, "confirmation": 0],
            source: "wear", quality: "measured", timeZoneIdentifier: zone)
        let activity = HealthRecord(id: UUID().uuidString.lowercased(), kind: "activityDayV1", startMs: start, endMs: end,
            values: ["version": 1, "provider": 1, "policy": 0, "maxActiveDurationMs": 0,
                     "observedMs": 86_400_000, "expectedMs": 86_400_000, "complete": 1],
            source: "wear", quality: "measured", timeZoneIdentifier: zone)
        struct Envelope: Encodable { let records: [HealthRecord]; let type = "records"; let v = 1 }
        let bytes = try HealthWire.encode(Envelope(records: [sleep, activity]))
        func deliver(_ from: UUID, sleep: Bool, context: Bool, expected: HealthPhoneSync.BatchDelivery) {
            let delivered = expectation(description: "Energy metadata receipt")
            phone.receiveBatch(bytes, from: from, negotiatedSleep: sleep, negotiatedEnergyContext: context) {
                XCTAssertEqual($0, expected)
                delivered.fulfill()
            }
            wait(for: [delivered], timeout: 10)
        }
        deliver(UUID(), sleep: true, context: true, expected: .unavailable)
        deliver(peer, sleep: true, context: false, expected: .rejected(recordCount: 2))
        deliver(peer, sleep: false, context: true, expected: .rejected(recordCount: 2))
        XCTAssertTrue(try phone.summaries().isEmpty)
        deliver(peer, sleep: true, context: true, expected: .savedBatch)
        let restarted = HealthPhoneSync(defaults: defaults, root: root)
        XCTAssertEqual(Set(try restarted.summaries().map(\.id)), Set([sleep.id, activity.id]))
        XCTAssertEqual(try restarted.summaries().map(\.timeZoneIdentifier), [zone, zone])
        XCTAssertEqual(try restarted.dashboardSnapshot().scoreEligibleIDs, Set([sleep.id, activity.id]))
        try restarted.deleteRecord(id: sleep.id)
        XCTAssertNil(try restarted.record(id: sleep.id))
        XCTAssertTrue(restarted.setSleepFeaturesEnabled(false, expectedPeerId: nil))
        XCTAssertTrue(try restarted.summaries().isEmpty)
        XCTAssertNil(try restarted.record(id: activity.id))
    }

    func testActivityRetentionIsIndependentOfRawSleepHorizon() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let inbox = HealthInbox(root)
        let start: Int64 = 20_000 * 86_400_000
        let end = start + 86_400_000
        let activity = HealthRecord(id: UUID().uuidString.lowercased(), kind: "activityDayV1", startMs: start, endMs: end,
            values: ["version": 1, "provider": 1, "policy": 0, "maxActiveDurationMs": 0,
                     "observedMs": 86_400_000, "expectedMs": 86_400_000, "complete": 1],
            source: "wear", quality: "measured", timeZoneIdentifier: "Etc/UTC")
        let context = HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepContextV1", startMs: start, endMs: start + 30_000,
            values: ["version": 1, "role": 0, "preEpochs": 0, "activeEpochs": 1, "confirmation": 0],
            source: "wear", quality: "measured", timeZoneIdentifier: "Etc/UTC")
        try inbox.commit(activity)
        try inbox.commit(context)
        let now = Date(timeIntervalSince1970: Double(end) / 1000 + 34 * 86_400)
        XCTAssertEqual(try inbox.pruneExpired(retentionDays: 90, now: now), 1)
        XCTAssertEqual(try inbox.summaries(), [activity])
        XCTAssertEqual(try inbox.pruneExpired(retentionDays: 0, now: now), 0)
        XCTAssertEqual(try inbox.pruneExpired(retentionDays: 30, now: now), 1)
        XCTAssertTrue(try inbox.summaries().isEmpty)
    }

    func testTemperatureRewindFlagsAndDowngradeOrder() {
        let combined = HealthReadCursor.rewind(raw: true, writeCapacity: 514, sleepV2: true,
            largeFrames: true, batchRecords: true, nightStats: true, sleepObservation: true, overnightTemperature: true)
        XCTAssertEqual(combined, Data([3, 0x7f, 5, 2]))
        let legacy = HealthReadCursor.rewind(raw: true, writeCapacity: 514, sleepV2: true,
            largeFrames: true, batchRecords: true, nightStats: true, sleepObservation: true)
        XCTAssertEqual(HealthObservationFraming.downgradeFlag(in: combined[1], attCode: 0x0e), 0x40)
        XCTAssertEqual(combined[1] & ~HealthReadCursor.overnightTemperatureFlag, legacy[1])
        XCTAssertEqual(legacy, Data([3, 0x3f, 5, 2]))
        XCTAssertEqual(HealthObservationFraming.downgradeFlag(in: legacy[1], attCode: 0x0e), 0x20)
        XCTAssertNil(HealthObservationFraming.downgradeFlag(in: combined[1], attCode: 0x08))
        XCTAssertEqual(HealthReadCursor.rewind(raw: false, writeCapacity: nil, sleepV2: true,
            nightStats: true, overnightTemperature: true), Data([3, 2]))
        XCTAssertEqual(HealthReadCursor.rewind(raw: false, writeCapacity: 20, sleepV2: true,
            overnightTemperature: true), Data([3, 2, 23, 0]))
        XCTAssertEqual(HealthReadCursor.rewind(raw: false, writeCapacity: 20, nightStats: true,
            overnightTemperature: true), Data([3, 0, 23, 0]))
    }

    func testTemperatureBatchConsentProvenanceAndIncompleteInboxRetry() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let suite = UUID().uuidString, defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let peer = UUID()
        let phone = HealthPhoneSync(defaults: defaults, root: root)
        phone.connected(peer)
        XCTAssertTrue(phone.setEnabled(true, expectedPeerId: peer.uuidString))
        XCTAssertTrue(phone.setSleepFeaturesEnabled(true, expectedPeerId: peer.uuidString))
        let now = Date()
        let at = Int64(now.timeIntervalSince1970 / 60) * 60_000 - 3_600_000
        let row = HealthRecord(id: UUID().uuidString.lowercased(), kind: "overnightTemperature",
            startMs: at, endMs: at, values: ["skinTempCelsius": 34, "sampleCount": 2, "ambientSampleCount": 0],
            source: "samsung", quality: "measured")
        XCTAssertEqual(try HealthWire.decodeRecords(HealthWire.records(row)), [row])
        var forbidden = row.values
        forbidden["providerStatus"] = 1
        let invalid = HealthRecord(id: row.id, kind: row.kind, startMs: at, endMs: at,
                                   values: forbidden, source: row.source, quality: row.quality)
        XCTAssertThrowsError(try HealthWire.records(invalid))
        let session = marker(at, until: at + 60_000)
        let epoch = HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepEpoch",
            startMs: at, endMs: at + 30_000,
            values: ["sessionMs": Double(at), "accSamples": 750, "motionVariance": 0, "hrMedianBpm": 70],
            source: "wear", quality: "measured")
        struct Envelope: Encodable { let records: [HealthRecord]; let type = "records"; let v = 1 }
        let batch = try HealthWire.encode(Envelope(records: [session, epoch, row]))
        func deliver(sleep: Bool, temperature: Bool, _ expected: HealthPhoneSync.BatchDelivery) {
            let done = expectation(description: "Temperature batch receipt")
            phone.receiveBatch(batch, from: peer, negotiatedSleep: sleep, negotiatedTemperature: temperature) {
                XCTAssertEqual($0, expected)
                done.fulfill()
            }
            wait(for: [done], timeout: 10)
        }
        deliver(sleep: true, temperature: false, .rejected(recordCount: 3))
        deliver(sleep: false, temperature: true, .rejected(recordCount: 3))
        XCTAssertTrue(try phone.summaries().isEmpty)
        deliver(sleep: true, temperature: true, .savedBatch)
        let dir = root.appendingPathComponent("LoxisHealthRecords", isDirectory: true)
        let old = HealthRecord(id: UUID().uuidString.lowercased(), kind: row.kind, startMs: at, endMs: at,
                               values: row.values, source: row.source, quality: row.quality)
        try HealthInbox(dir).commit(old)
        let corrupt = dir.appendingPathComponent(UUID().uuidString.lowercased()).appendingPathExtension("json")
        try Data("{invalid".utf8).write(to: corrupt)
        let restarted = HealthPhoneSync(defaults: defaults, root: root)
        let partial = try restarted.dashboardSnapshotWithDiagnostics(now: now)
        XCTAssertEqual(partial.provenance.unreadableHeaderCount, 1)
        XCTAssertTrue(partial.provenance.authorizedPeerPresent)
        XCTAssertTrue(partial.scoreEligibleIDs.isEmpty)
        let dashboard = HealthAnalytics.dashboard(records: partial.analyticsRecords, now: now,
            scoreEligibleIDs: partial.scoreEligibleIDs, unreadableHeaderCount: partial.provenance.unreadableHeaderCount)
        XCTAssertEqual(dashboard.latestNight?.scoreAssessment.reason, .inboxReadIncomplete)
        try FileManager.default.removeItem(at: corrupt)
        restarted.refreshPin(available: true)
        let retry = try restarted.dashboardSnapshotWithDiagnostics(now: now)
        XCTAssertEqual(retry.provenance.unreadableHeaderCount, 0)
        XCTAssertTrue(retry.scoreEligibleIDs.contains(row.id))
        XCTAssertFalse(retry.scoreEligibleIDs.contains(old.id))
        XCTAssertTrue(restarted.setSleepFeaturesEnabled(false, expectedPeerId: nil))
        XCTAssertNil(try restarted.record(id: row.id))
        XCTAssertFalse(try restarted.summaries().contains(where: \.isNightTemperature))
        XCTAssertFalse(try restarted.records().contains(where: \.isNightTemperature))
        XCTAssertFalse(try restarted.dashboardSnapshot().analyticsRecords.contains(where: \.isNightTemperature))
    }

    func testColdMalformedHeaderDoesNotHideGoodSessionAndRetryReadsSameRows() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let inbox = HealthInbox(root)
        let a = sleepEpoch(payload: beatPairs([(0, 800)]))
        let b = sleepEpoch(90_000, payload: beatPairs([(0, 800)]))
        try inbox.commit(a); try inbox.commit(b); try inbox.commit(marker())
        let bad = root.appendingPathComponent(UUID().uuidString.lowercased()).appendingPathExtension("json")
        try Data("{broken header".utf8).write(to: bad)
        let cold = HealthInbox(root)
        let headers = try cold.summaries()
        XCTAssertEqual(cold.unreadableHeaderCount, 1)
        XCTAssertEqual(headers.count, 3)
        let good = try cold.dashboardHydration(headers, stillAllowed: { true })
        XCTAssertEqual(good.records.filter { $0.payloadBase64 != nil }.count, 2)

        let error = try cold.dashboardHydration(headers, stillAllowed: { true }, readRecord: { _ in
            throw CocoaError(.fileReadUnknown)
        })
        XCTAssertEqual(error.hydration.values.first, .readError)
        let retry = try cold.dashboardHydration(headers, stillAllowed: { true })
        XCTAssertEqual(retry.hydration.values.first, .loaded)
        XCTAssertEqual(retry.records, good.records)

        try FileManager.default.removeItem(at: bad)
        XCTAssertEqual(try cold.summaries(), headers)
        XCTAssertEqual(cold.unreadableHeaderCount, 0)
    }
}

extension HealthWireTests {
    /// Receipt, protected atomic local provenance, hydration, and numeric
    /// display-model estimate on a complete observed prefix. Synthetic input
    /// only; no real health records or hardware are needed.
    func testNegotiatedObservation957Of960WireSnapshotScoreRestartAndRevoke() throws {
        let root = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: root) }
        let suite = UUID().uuidString, defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let phone = HealthPhoneSync(defaults: defaults, root: root), peer = UUID()
        let now = Date()
        let first = (Int64(now.timeIntervalSince1970 * 1000) / 30_000 - 961) * 30_000
        let expected = first + 960 * 30_000, prefix = first + 957 * 30_000
        var raw = Data()
        for beat in stride(from: 800, through: 25_600, by: 800) {
            raw.append(contentsOf: [UInt8(truncatingIfNeeded: beat), UInt8(beat >> 8), 32, 3])
        }
        let payload = raw.base64EncodedString()
        let rows = (0..<957).map { i -> HealthRecord in
            let at = first + Int64(i) * 30_000
            return .init(id: UUID().uuidString.lowercased(), kind: "sleepEpoch", startMs: at, endMs: at + 30_000,
                values: ["sessionMs": Double(first), "accSamples": 750, "motionVariance": 0.01, "hrMedianBpm": 75],
                source: "wear", quality: "measured", payloadBase64: payload)
        }
        let observation = HealthRecord(id: UUID().uuidString.lowercased(), kind: "sleepObservationV1",
            startMs: first, endMs: prefix, values: [
                "version": 1, "incomplete": 1, "reason": 1, "profile": 0, "sessionMs": Double(first),
                "preEpochs": 0, "bedMs": Double(first), "wakeMs": Double(expected), "wakeSource": 1,
                "actualStopMs": Double(expected), "prefixEndMs": Double(prefix), "committedEpochs": 957,
                "expectedEndMs": Double(expected)
            ], source: "wear", quality: "unknown")
        XCTAssertNotNil(observation.sleepObservationEvidence)
        XCTAssertTrue(observation.isSleepFeature)
        XCTAssertTrue(HealthExportPlan.samples(observation).isEmpty)
        struct Envelope: Codable { let records: [HealthRecord]; let type = "records"; let v = 1 }
        func deliver(_ descriptors: [HealthRecord], to target: HealthPhoneSync, peer: UUID,
                     negotiated: Bool, expected result: HealthPhoneSync.BatchDelivery) throws {
            let done = expectation(description: "Negotiated durable receipt")
            target.receiveBatch(try HealthWire.encode(Envelope(records: descriptors)), from: peer,
                negotiatedSleep: true, negotiatedObservation: negotiated) { output in
                    XCTAssertEqual(output, result); done.fulfill()
            }
            wait(for: [done], timeout: 15)
        }
        func enable(_ target: HealthPhoneSync, _ id: UUID) {
            target.connected(id)
            XCTAssertTrue(target.setEnabled(true, expectedPeerId: id.uuidString))
            XCTAssertTrue(target.setSleepFeaturesEnabled(true, expectedPeerId: id.uuidString))
        }
        enable(phone, peer)
        try deliver([observation], to: phone, peer: peer, negotiated: false, expected: .rejected(recordCount: 1))
        let authorization = try XCTUnwrap(phone.authorizationToken(peer))
        phone.pullStarted(authorization)
        // An observation ahead of one missing row cannot certify a full prefix.
        try deliver([observation], to: phone, peer: peer, negotiated: true, expected: .savedSingle(observation.id))
        for offset in stride(from: 0, to: rows.count - 1, by: 16) {
            let batch = Array(rows[offset..<min(offset + 16, rows.count - 1)])
            try deliver(batch, to: phone, peer: peer, negotiated: true,
                        expected: batch.count == 1 ? .savedSingle(batch[0].id) : .savedBatch)
        }
        let partial = try phone.dashboardSnapshotWithDiagnostics(now: now, allowMarkerlessRecovery: false)
        XCTAssertFalse(partial.scoreEligibleIDs.contains(observation.id))
        XCTAssertTrue(partial.analyticsRecords.filter { $0.kind == "sleepEpoch" }.allSatisfy { $0.payloadBase64 == nil })
        let incomplete = HealthAnalytics.dashboard(records: partial.analyticsRecords, now: now,
            allowMarkerlessRecovery: false, scoreEligibleIDs: partial.scoreEligibleIDs, hydration: partial.hydration)
        XCTAssertNil(incomplete.latestNight?.estimatedPrefixScore)
        XCTAssertNil(incomplete.readiness)
        try deliver([rows.last!], to: phone, peer: peer, negotiated: true, expected: .savedSingle(rows.last!.id))

        func verify(_ target: HealthPhoneSync) throws -> HealthEstimatedPrefixSleepScore {
            let snapshot = try target.dashboardSnapshotWithDiagnostics(now: now, allowMarkerlessRecovery: false)
            XCTAssertTrue(snapshot.scoreEligibleIDs.contains(observation.id))
            XCTAssertEqual(snapshot.analyticsRecords.filter { $0.kind == "sleepEpoch" && $0.payloadBase64 != nil }.count, 957)
            XCTAssertEqual(snapshot.analyticsRecords.filter { $0.kind == "sleepSession" }.count, 0)
            XCTAssertEqual(snapshot.hydration[first], .loaded)
            XCTAssertTrue(snapshot.summaries.allSatisfy { $0.payloadBase64 == nil })
            let result = HealthAnalytics.dashboard(records: snapshot.analyticsRecords, now: now,
                allowMarkerlessRecovery: false, scoreEligibleIDs: snapshot.scoreEligibleIDs, hydration: snapshot.hydration,
                v2Stages: { epochs, _ in
                    epochs.enumerated().map { i, row in
                        .init(recordID: row.id, start: Date(timeIntervalSince1970: Double(row.startMs) / 1000),
                              end: Date(timeIntervalSince1970: Double(row.endMs) / 1000),
                              stage: i < 20 ? .awake : (i < 100 ? .deep : i < 250 ? .rem : .light), isV2: true)
                    }
                })
            let night = try XCTUnwrap(result.latestNight)
            let estimate = try XCTUnwrap(night.estimatedPrefixScore)
            XCTAssertTrue((1...99).contains(estimate.value))
            XCTAssertEqual(estimate.coverage, 957.0/960, accuracy: 0.000001)
            XCTAssertEqual(estimate.missingTailMs, 90_000)
            XCTAssertNil(night.sleepScore)
            XCTAssertNil(result.readiness)
            XCTAssertNil(result.energyScore?.value)
            XCTAssertTrue(HealthSleepExportPlan.samples(night.stageWindows, includeSleepStages: true).isEmpty)
            return estimate
        }
        let initial = try verify(phone)
        let restarted = HealthPhoneSync(defaults: defaults, root: root)
        restarted.connected(peer)
        XCTAssertTrue(restarted.sleepFeaturesEnabled)
        let restored = try verify(restarted)
        XCTAssertEqual(restored.value, initial.value)
        XCTAssertEqual(restored.coverage, initial.coverage)
        XCTAssertEqual(restored.missingTailMs, initial.missingTailMs)
        XCTAssertEqual(restored.observedStart, initial.observedStart)
        XCTAssertEqual(restored.observedEnd, initial.observedEnd)
        XCTAssertEqual(restored.expectedEnd, initial.expectedEnd)
        XCTAssertEqual(restored.version, initial.version)
        // Revocation immediately hides evidence. Re-grant and a byte-identical
        // replay cannot rebind old rows to the new local grant.
        XCTAssertTrue(restarted.setSleepFeaturesEnabled(false, expectedPeerId: nil))
        XCTAssertTrue(try restarted.dashboardSnapshotWithDiagnostics(now: now).analyticsRecords.allSatisfy { !$0.isSleepFeature })
        XCTAssertNil(try restarted.record(id: observation.id))
        XCTAssertTrue(try restarted.summaries().allSatisfy { !$0.isSleepObservation })
        XCTAssertTrue(restarted.setSleepFeaturesEnabled(true, expectedPeerId: peer.uuidString))
        try deliver([observation], to: restarted, peer: peer, negotiated: true, expected: .savedSingle(observation.id))
        XCTAssertFalse(try restarted.dashboardSnapshotWithDiagnostics(now: now).scoreEligibleIDs.contains(observation.id))
        let other = UUID()
        enable(restarted, other)
        try deliver([observation], to: restarted, peer: other, negotiated: true, expected: .savedSingle(observation.id))
        XCTAssertFalse(try restarted.dashboardSnapshotWithDiagnostics(now: now).scoreEligibleIDs.contains(observation.id))
    }

    func testAutoExportAuthorizationPlanIncludesWorkouts() throws {
        let nowMs = Int64(Date().timeIntervalSince1970 * 1000)
        let workout = HealthRecord(
            id: UUID().uuidString.lowercased(),
            kind: "workoutSessionV1",
            startMs: nowMs - 1_800_000,
            endMs: nowMs - 600_000,
            values: ["workoutType": 1, "durationSec": 1_200, "distanceMeters": 3_500, "caloriesKcal": 240],
            source: "wear",
            quality: "measured"
        )
        let blocked = HealthAutoExportAuthorizationPlan.build(records: [workout], allowing: { _ in true }, allowingWorkouts: { false })
        XCTAssertEqual(blocked.waitingTypeCount, 1)
        XCTAssertTrue(blocked.authorizedIDs.isEmpty)
        let allowed = HealthAutoExportAuthorizationPlan.build(records: [workout], allowing: { _ in true }, allowingWorkouts: { true })
        XCTAssertEqual(allowed.waitingTypeCount, 0)
        XCTAssertEqual(allowed.authorizedIDs, ["com.loxis.health.v1.\(workout.id).workout"])
    }
}
