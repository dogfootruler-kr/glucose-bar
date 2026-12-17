import AppKit
import ImageIO
import UniformTypeIdentifiers
import XCTest
@testable import GlucoseBar

final class DateParsingTests: XCTestCase {
    private let iso: JSONDecoder = {
        let d = JSONDecoder()
        d.dateDecodingStrategy = .iso8601
        return d
    }()

    private func both(_ text: String) -> (fast: Date?, standard: Date?) {
        let json = try! JSONEncoder().encode([text])
        return ((try? Server.decoder.decode([Date].self, from: json))?.first, (try? iso.decode([Date].self, from: json))?.first)
    }

    func testMatchesISO8601() {
        var rng = SystemRandomNumberGenerator()
        let formatter = ISO8601DateFormatter()
        for _ in 0..<20_000 {
            let date = Date(timeIntervalSince1970: Double(Int.random(in: 0...4_102_444_800, using: &rng)))
            let z = formatter.string(from: date)
            let offset = z.replacingOccurrences(of: "Z", with: "+00:00")
            // Days past the 28th are left to the standard decoding.
            let expected = Int(offset.dropFirst(8).prefix(2))! > 28 ? nil : date
            XCTAssertEqual(Server.parseDate(offset), expected, offset)
            XCTAssertEqual(Server.parseDate(z), expected, z)
            XCTAssertEqual(both(offset).fast, both(offset).standard, offset)
        }
    }

    func testEveryDayOfLeapAndOtherYears() {
        let formatter = ISO8601DateFormatter()
        var date = formatter.date(from: "1999-12-31T23:59:59Z")!
        while date < formatter.date(from: "2029-01-01T00:00:00Z")! {
            let text = formatter.string(from: date).replacingOccurrences(of: "Z", with: "+00:00")
            let r = both(text)
            XCTAssertEqual(r.fast, r.standard, text)
            XCTAssertNotNil(r.fast, text)
            date += 86_400 + 3_661
        }
    }

    func testUnusualFormsGoThroughTheStandardDecoding() {
        for text in ["2026-10-22T08:15:00+09:00", "2026-10-22T08:15:00.123456+00:00", "2024-02-29T10:00:00+00:00",
                     "2026-02-29T10:00:00+00:00", "2026-04-31T10:00:00+00:00", "2026-10-22T24:00:00+00:00",
                     "2026-10-22 08:15:00+00:00", "2026-13-01T08:15:00+00:00", "1969-12-31T23:59:59+00:00",
                     "2026-1x-22T08:15:00+00:00", "nonsense"] {
            let r = both(text)
            XCTAssertEqual(r.fast, r.standard, text)
        }
        XCTAssertNil(Server.parseDate("2026-10-22T08:15:00+09:00"))
        XCTAssertNil(Server.parseDate("2026-10-29T08:15:00+00:00"))  // left to the formatter
    }
}

final class PhotoDecodingTests: XCTestCase {
    /// A 300×100 JPEG, red on the left; `orientation` 6 means it's shown turned a quarter clockwise.
    private func jpeg(orientation: Int) -> Data {
        let ctx = CGContext(data: nil, width: 300, height: 100, bitsPerComponent: 8, bytesPerRow: 0,
                            space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
        ctx.setFillColor(CGColor(red: 1, green: 0, blue: 0, alpha: 1)); ctx.fill(CGRect(x: 0, y: 0, width: 150, height: 100))
        ctx.setFillColor(CGColor(red: 0, green: 0, blue: 1, alpha: 1)); ctx.fill(CGRect(x: 150, y: 0, width: 150, height: 100))
        let data = NSMutableData()
        let dest = CGImageDestinationCreateWithData(data, UTType.jpeg.identifier as CFString, 1, nil)!
        CGImageDestinationAddImage(dest, ctx.makeImage()!, [kCGImagePropertyOrientation: orientation] as CFDictionary)
        CGImageDestinationFinalize(dest)
        return data as Data
    }

    private func pixels(_ image: NSImage) -> (Int, Int) {
        let cg = image.cgImage(forProposedRect: nil, context: nil, hints: nil)!
        return (cg.width, cg.height)
    }

    func testFullSizeTurnedLikeNSImage() {
        for orientation in [1, 6] {
            let data = jpeg(orientation: orientation)
            let decoded = Server.decode(data, pixels: nil)!
            XCTAssertTrue(pixels(decoded) == pixels(NSImage(data: data)!), "orientation \(orientation)")
        }
        XCTAssertTrue(pixels(Server.decode(jpeg(orientation: 6), pixels: nil)!) == (100, 300))
    }

    func testFullSizeSamePixelsAsNSImage() {
        let data = jpeg(orientation: 1)
        func bytes(_ image: NSImage) -> [UInt8] {
            let cg = image.cgImage(forProposedRect: nil, context: nil, hints: nil)!
            let ctx = CGContext(data: nil, width: cg.width, height: cg.height, bitsPerComponent: 8, bytesPerRow: cg.width * 4,
                                space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
            ctx.draw(cg, in: CGRect(x: 0, y: 0, width: cg.width, height: cg.height))
            return Array(UnsafeBufferPointer(start: ctx.data!.assumingMemoryBound(to: UInt8.self), count: cg.width * cg.height * 4))
        }
        XCTAssertEqual(bytes(Server.decode(data, pixels: nil)!), bytes(NSImage(data: data)!))
    }

    func testSmallKeepsShorterSideAtLeastAsAsked() {
        let (w, h) = pixels(Server.decode(jpeg(orientation: 1), pixels: 56)!)
        XCTAssertEqual(min(w, h), 56)
        XCTAssertEqual(max(w, h), 168)
        XCTAssertTrue(pixels(Server.decode(jpeg(orientation: 1), pixels: 500)!) == (300, 100))  // never enlarged
    }
}

/// Answers like the server: an ETag on every answer, and 304 when the client already has it.
final class StubServer: URLProtocol {
    nonisolated(unsafe) static var body = Data()
    nonisolated(unsafe) static var requests: [URLRequest] = []
    nonisolated(unsafe) static var sent304 = 0

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

    override func startLoading() {
        Self.requests.append(request)
        let etag = "\"\(Self.body.hashValue)\""
        let notModified = request.value(forHTTPHeaderField: "If-None-Match") == etag
        if notModified { Self.sent304 += 1 }
        let response = HTTPURLResponse(url: request.url!, statusCode: notModified ? 304 : 200, httpVersion: "HTTP/1.1",
                                       headerFields: ["ETag": etag, "Content-Type": "application/json"])!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        if !notModified { client?.urlProtocol(self, didLoad: Self.body) }
        client?.urlProtocolDidFinishLoading(self)
    }

    override func stopLoading() {}
}

final class ConditionalGetTests: XCTestCase {
    override func setUp() {
        Server.session = Server.makeSession(protocols: [StubServer.self])
        StubServer.requests = []
        StubServer.sent304 = 0
    }

    override func tearDown() { Server.session = Server.makeSession() }

    func testReusesTheAnswerWhenUnchanged() async throws {
        let url = URL(string: "http://stub.test/events?hours=720")!
        StubServer.body = Data(#"[{"mgdl": 120, "timestamp": "2026-10-22T08:15:00+00:00"}]"#.utf8)
        let first: [Point] = try await Server.getIfChanged(url)
        XCTAssertNil(StubServer.requests.last?.value(forHTTPHeaderField: "If-None-Match"))
        let second: [Point] = try await Server.getIfChanged(url)
        XCTAssertNotNil(StubServer.requests.last?.value(forHTTPHeaderField: "If-None-Match"))
        XCTAssertEqual(StubServer.sent304, 1)
        XCTAssertEqual(first, second)
        XCTAssertEqual(second.first?.mgdl, 120)

        StubServer.body = Data(#"[{"mgdl": 140, "timestamp": "2026-10-22T08:20:00+00:00"}]"#.utf8)
        let third: [Point] = try await Server.getIfChanged(url)
        XCTAssertEqual(third.first?.mgdl, 140)
        XCTAssertEqual(StubServer.sent304, 1)
    }

    func testAnotherQueryIsFetchedAfresh() async throws {
        StubServer.body = Data(#"[{"mgdl": 99, "timestamp": "2026-10-22T08:15:00+00:00"}]"#.utf8)
        let _: [Point] = try await Server.getIfChanged(URL(string: "http://stub.test/readings?start=1")!)
        let _: [Point] = try await Server.getIfChanged(URL(string: "http://stub.test/readings?start=2")!)
        XCTAssertNil(StubServer.requests.last?.value(forHTTPHeaderField: "If-None-Match"))
        XCTAssertEqual(StubServer.sent304, 0)
    }
}
