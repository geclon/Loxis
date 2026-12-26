import XCTest
@testable import WearProxy

final class HealthWireTests:XCTestCase {
    let id="00000000-0000-4000-8000-000000000001"
    var row:HealthRecord { .init(id:id,kind:"heartRate",startMs:1,endMs:2,values:["bpm":72],source:"wear",quality:"measured") }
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
