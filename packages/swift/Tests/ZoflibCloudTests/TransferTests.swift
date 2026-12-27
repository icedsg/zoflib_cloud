import AVFoundation
import XCTest
@testable import ZoflibCloud

/// File download, byte ranges, signed links and hidden app data, on the memory backend and on conformance/fake_s3.py.
final class TransferTests: XCTestCase {
    static let repo = URL(fileURLWithPath: #filePath).deletingLastPathComponent().appendingPathComponent("../../../..").standardized

    func tempDir() throws -> URL {
        let d = FileManager.default.temporaryDirectory.appendingPathComponent("zoflib-test-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: d, withIntermediateDirectories: true)
        addTeardownBlock { try? FileManager.default.removeItem(at: d) }
        return d
    }

    func testDownloadToFileReplacesAtomicallyAndLeavesNoPart() async throws {
        let m = MemoryBackend()
        await m.seed("a/v.bin", Data(repeating: 7, count: 5000))
        let s = CloudStore(backend: m, root: "b")
        let dir = try tempDir()
        let file = dir.appendingPathComponent("deep/er/v.bin")
        let item = try await s.download("a/v.bin", to: file)
        XCTAssertEqual(item.size, 5000)
        XCTAssertEqual(try Data(contentsOf: file), Data(repeating: 7, count: 5000))
        try Data("old".utf8).write(to: file)
        try await s.download("a/v.bin", to: file)
        XCTAssertEqual(try Data(contentsOf: file).count, 5000)
        let left = try FileManager.default.contentsOfDirectory(atPath: file.deletingLastPathComponent().path)
        XCTAssertEqual(left, ["v.bin"])
        var o = OperationOptions(); o.maxBytes = 10
        do { try await s.download("a/v.bin", to: dir.appendingPathComponent("x"), o); XCTFail() } catch let e as CloudError { XCTAssertEqual(e.code, .quota) }
        do { try await s.download("nope", to: dir.appendingPathComponent("y")); XCTFail() } catch let e as CloudError { XCTAssertEqual(e.code, .notFound) }
        XCTAssertFalse(FileManager.default.fileExists(atPath: dir.appendingPathComponent("x").path))
    }

    func testReadRangeClampsToTheFile() async throws {
        let m = MemoryBackend()
        await m.seed("t.txt", Data("0123456789".utf8))
        let s = CloudStore(backend: m, root: "b")
        let mid = try await s.read("t.txt", offset: 2, length: 3)
        XCTAssertEqual(String(decoding: mid, as: UTF8.self), "234")
        let tail = try await s.read("t.txt", offset: 8, length: 100)
        XCTAssertEqual(String(decoding: tail, as: UTF8.self), "89")
        let past = try await s.read("t.txt", offset: 10, length: 5)
        XCTAssertEqual(past.count, 0)
    }

    func testMemoryBackendHasNoSignedLinks() async throws {
        let m = MemoryBackend()
        await m.seed("v.mp4", Data("x".utf8))
        do { _ = try await CloudStore(backend: m, root: "b").signedLink("v.mp4"); XCTFail() } catch let e as CloudError { XCTAssertEqual(e.code, .unsupported) }
    }

    func testAppDataHiddenFromListsSearchAndCounts() async throws {
        let m = MemoryBackend()
        let thumb = Thumbnails.name("p/a.jpg", size: 3)
        for k in ["p/a.jpg", thumb, ".zofle-inbox/x.jpg", ".zofle-thumbsfoo.jpg", "q/.zofle-thumbs/ok.jpg"] { await m.seed(k, Data("abc".utf8)) }
        let s = CloudStore(backend: m, root: "b")
        let top = try await s.list("")
        XCTAssertEqual(top.items.map(\.path), ["p/", "q/"])
        let found = try await s.search("jpg")
        XCTAssertEqual(found.items.map(\.path), ["p/a.jpg", "q/.zofle-thumbs/ok.jpg"], "only the first segment is reserved")
        // Asked for on purpose (clean-up, reading one thumbnail), app data is still reachable.
        let inside = try await s.list(".zofle-thumbs/v1/")
        XCTAssertEqual(inside.items.count, 1)
        let st = try await s.stat(thumb)
        XCTAssertEqual(st.size, 3)
        let own = try await s.search("jpg", under: ".zofle-thumbs/")
        XCTAssertEqual(own.items.map(\.path), [thumb])
    }

    func testThumbnailNamesMatchSharedFixtures() throws {
        let url = Self.repo.appendingPathComponent("fixtures/thumbnails/names.json")
        guard FileManager.default.fileExists(atPath: url.path) else { throw XCTSkip("fixtures live in the zoflib_cloud repo") }
        let doc = try JSONSerialization.jsonObject(with: Data(contentsOf: url)) as! [String: Any]
        let cases = doc["cases"] as! [[String: Any]]
        XCTAssertGreaterThan(cases.count, 10)
        for c in cases {
            let hex = c["key_utf8_hex"] as! String
            let bytes = stride(from: 0, to: hex.count, by: 2).map { i -> UInt8 in
                let a = hex.index(hex.startIndex, offsetBy: i)
                return UInt8(hex[a..<hex.index(a, offsetBy: 2)], radix: 16)!
            }
            let key = String(decoding: bytes, as: UTF8.self)
            XCTAssertEqual(Array(key.utf8), bytes, "key bytes survive")
            let size = (c["size"] as! NSNumber).int64Value
            let note = c["note"] as? String ?? ""
            XCTAssertEqual(Thumbnails.eligible(key, size: size), c["eligible"] as? Bool, note)
            XCTAssertEqual(Thumbnails.isReserved(key), c["hidden"] as? Bool, note)
            if let want = c["name"] as? String, size >= 0 { XCTAssertEqual(Thumbnails.name(key, size: size), want, note) }
        }
    }

    func testThumbnailSizesAndStaleness() {
        XCTAssertEqual(Thumbnails.scaledSize(width: 4032, height: 3024).width, 400)
        XCTAssertEqual(Thumbnails.scaledSize(width: 4032, height: 3024).height, 300)
        XCTAssertEqual(Thumbnails.scaledSize(width: 1080, height: 1920).width, 225)
        XCTAssertEqual(Thumbnails.scaledSize(width: 300, height: 200).width, 300, "never upscaled")
        XCTAssertEqual(Thumbnails.scaledSize(width: 10000, height: 1).height, 1)
        let t = Date(timeIntervalSince1970: 1_000_000)
        XCTAssertFalse(Thumbnails.isStale(thumbModified: t, fileModified: t.addingTimeInterval(3600)))
        XCTAssertTrue(Thumbnails.isStale(thumbModified: t, fileModified: t.addingTimeInterval(3601)))
        XCTAssertNil(Thumbnails.name(for: CloudItem(root: "b", path: "f/", name: "f", kind: .folder, size: nil, modified: nil, etag: nil)))
    }

    func testPresignMatchesAwsExample() {
        // AWS documentation, "Authenticating Requests: Using Query Parameters" (examplebucket/test.txt, 86400 s).
        let f = DateFormatter()
        f.locale = Locale(identifier: "en_US_POSIX"); f.timeZone = TimeZone(identifier: "UTC"); f.dateFormat = "yyyyMMdd'T'HHmmss'Z'"
        let q = SigV4.presignQuery(method: "GET", path: "/test.txt", host: "examplebucket.s3.amazonaws.com",
                                   cred: Credential(accessKeyId: "AKIA" + "IOSFODNN7EXAMPLE", secretAccessKey: "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"),
                                   region: "us-east-1", date: f.date(from: "20130524T000000Z")!, expires: 86400)
        XCTAssertTrue(q.hasSuffix("X-Amz-" + "Signature=aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404"), "presign signature differs from the AWS example")
    }

    // MARK: S3 over the fake server

    final class FakeS3 {
        let process = Process()
        let port: Int
        init() throws {
            let script = TransferTests.repo.appendingPathComponent("conformance/fake_s3.py")
            guard FileManager.default.fileExists(atPath: script.path) else { throw XCTSkip("fake_s3.py lives in the zoflib_cloud repo") }
            process.executableURL = URL(fileURLWithPath: "/usr/bin/env")
            process.arguments = ["python3", "-I", script.path, "0"]
            let out = Pipe()
            process.standardOutput = out
            try process.run()
            let line = String(decoding: out.fileHandleForReading.availableData, as: UTF8.self).trimmingCharacters(in: .whitespacesAndNewlines)
            guard let p = Int(line) else { process.terminate(); throw XCTSkip("fake_s3.py did not start") }
            port = p
        }
        deinit { process.terminate() }
    }

    func s3(_ fake: FakeS3, secret: String = "zoflibtestsecret") throws -> CloudStore {
        let cfg = S3Config(endpoint: "http://127.0.0.1:\(fake.port)", region: "us-east-1", credentialRef: "test", root: "test-bucket",
                           allowInsecureHttp: true)
        let cred = Credential(accessKeyId: "zoflibtest", secretAccessKey: secret)
        return CloudStore(backend: try S3Backend(config: cfg, credentials: { _, _ in cred }), root: "test-bucket")
    }

    func testS3FileDownloadRangeAndSignedLink() async throws {
        let fake = try FakeS3()
        let s = try s3(fake)
        let body = Data((0..<300_000).map { UInt8($0 % 251) })
        let key = "Vidéos/clip 1.mp4"
        _ = try await s.upload(key, body)
        let dir = try tempDir()
        let file = dir.appendingPathComponent("clip.mp4")
        let item = try await s.download(key, to: file)
        XCTAssertEqual(item.size, Int64(body.count))
        XCTAssertEqual(try Data(contentsOf: file), body)

        let r = try await s.read(key, offset: 1000, length: 16)
        XCTAssertEqual(r, body.subdata(in: 1000..<1016))
        let tail = try await s.read(key, offset: Int64(body.count) - 5, length: 50)
        XCTAssertEqual(tail, body.suffix(5))

        let link = try await s.signedLink(key, expiresIn: 60)
        var req = URLRequest(url: link)
        req.setValue("bytes=0-99", forHTTPHeaderField: "Range")
        let (part, res) = try await URLSession.shared.data(for: req)
        XCTAssertEqual((res as! HTTPURLResponse).statusCode, 206, "a player's range request on the signed link")
        XCTAssertEqual(part, body.prefix(100))
        let (_, whole) = try await URLSession.shared.data(from: link)
        XCTAssertEqual((whole as! HTTPURLResponse).statusCode, 200)

        // A tampered link is refused, and a refused download leaves no file behind.
        var bad = URLComponents(url: link, resolvingAgainstBaseURL: false)!
        bad.queryItems = bad.queryItems!.map { $0.name == "X-Amz-Expires" ? URLQueryItem(name: $0.name, value: "61") : $0 }
        let (_, refused) = try await URLSession.shared.data(from: bad.url!)
        XCTAssertEqual((refused as! HTTPURLResponse).statusCode, 403)
        do { try await s.download("missing.mp4", to: dir.appendingPathComponent("m")); XCTFail() } catch let e as CloudError { XCTAssertEqual(e.code, .notFound) }
        XCTAssertEqual(try FileManager.default.contentsOfDirectory(atPath: dir.path), ["clip.mp4"])
    }

    /// The system player opens a video from a signed link (it reads by byte ranges). The clip is a synthetic
    /// ffmpeg test pattern made for the test; skipped where ffmpeg is missing.
    func testSystemPlayerOpensSignedLink() async throws {
        guard let ffmpeg = ["/opt/homebrew/bin/ffmpeg", "/usr/local/bin/ffmpeg"].first(where: FileManager.default.isExecutableFile)
        else { throw XCTSkip("ffmpeg not installed") }
        let dir = try tempDir()
        let clip = dir.appendingPathComponent("pattern.mp4")
        let p = Process()
        p.executableURL = URL(fileURLWithPath: ffmpeg)
        p.arguments = ["-loglevel", "error", "-f", "lavfi", "-i", "testsrc=duration=2:size=320x240:rate=25", "-pix_fmt", "yuv420p",
                       "-movflags", "+faststart", clip.path]
        try p.run(); p.waitUntilExit()
        XCTAssertEqual(p.terminationStatus, 0)
        let fake = try FakeS3()
        let s = try s3(fake)
        _ = try await s.upload("Videos/pattern.mp4", try Data(contentsOf: clip))
        let asset = AVURLAsset(url: try await s.signedLink("Videos/pattern.mp4", expiresIn: 120))
        let (duration, playable) = try await asset.load(.duration, .isPlayable)
        XCTAssertTrue(playable)
        XCTAssertEqual(duration.seconds, 2, accuracy: 0.1)
        let video = try await asset.loadTracks(withMediaType: .video)
        XCTAssertEqual(video.count, 1)
    }

    func testS3DownloadErrorsAreContractErrorsWithoutSecrets() async throws {
        let fake = try FakeS3()
        _ = try await s3(fake).upload("a.txt", Data("x".utf8))
        let wrong = try s3(fake, secret: "wrong")
        do { try await wrong.download("a.txt", to: try tempDir().appendingPathComponent("a")); XCTFail() } catch let e as CloudError {
            XCTAssertTrue([.authentication, .permission].contains(e.code), "\(e.code)")  // HEAD answers carry no error body
            XCTAssertFalse(e.message.contains("X-Amz-Signature"))
        }
        do { _ = try await s3(fake).signedLink("a.txt", expiresIn: 0); XCTFail() } catch let e as CloudError { XCTAssertEqual(e.code, .invalidConfig) }
    }
}
