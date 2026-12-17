import AppKit
import ImageIO

/// Requests to the server, made off the main thread. One session keeps its connections open between
/// requests and asks for compressed answers (URLSession unpacks them itself). Answers are parsed in the
/// background, and an answer the server says hasn't changed (its ETag, servers from v1.5.1) is re-used
/// instead of being downloaded and parsed again.
enum Server {
    nonisolated(unsafe) static var session = makeSession()

    /// `protocols` lets tests answer requests themselves.
    static func makeSession(protocols: [AnyClass] = []) -> URLSession {
        let config = URLSessionConfiguration.default
        // The server marks every answer no-store; without a cache of its own the session hands 304s to us.
        config.urlCache = nil
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        if !protocols.isEmpty { config.protocolClasses = protocols + (config.protocolClasses ?? []) }
        return URLSession(configuration: config)
    }

    static let decoder: JSONDecoder = {
        let d = JSONDecoder()
        d.dateDecodingStrategy = .custom { decoder in
            let c = try decoder.singleValueContainer()
            let text = try c.decode(String.self)
            if let date = parseDate(text) { return date }
            // Anything unusual goes through the standard ISO 8601 decoding, so it's read (or refused) exactly as before.
            return try isoDecoder.decode(Date.self, from: JSONEncoder().encode(text))
        }
        return d
    }()

    private static let isoDecoder: JSONDecoder = {
        let d = JSONDecoder()
        d.dateDecodingStrategy = .iso8601
        return d
    }()

    struct Failure: LocalizedError, Decodable {
        let error: String
        var errorDescription: String? { error }
    }

    // MARK: JSON

    /// GET, parsed; the server's `{"error": ...}` replies become errors when `checked`.
    static func get<T: Decodable & Sendable>(_ url: URL, checked: Bool = false) async throws -> T {
        let (data, response) = try await session.data(from: url)
        if checked { try check(data, response) }
        return try decoder.decode(T.self, from: data)
    }

    /// Like get, but re-uses the last answer when the server says it's still the same.
    static func getIfChanged<T: Decodable & Sendable>(_ url: URL) async throws -> T {
        let slot = "\(T.self) \(url.path)"
        let last = await answers.answer(slot, url: url.absoluteString)
        var req = URLRequest(url: url)
        if let last { req.setValue(last.etag, forHTTPHeaderField: "If-None-Match") }
        let (data, response) = try await session.data(for: req)
        let http = response as? HTTPURLResponse
        if let last, http?.statusCode == 304, let value = last.value as? T { return value }
        let value = try decoder.decode(T.self, from: data)
        if http?.statusCode == 200, let etag = http?.value(forHTTPHeaderField: "ETag") {
            await answers.keep(slot, Answer(url: url.absoluteString, etag: etag, value: value))
        } else {
            await answers.forget(slot)
        }
        return value
    }

    /// Sends a JSON body; the server's `{"error": ...}` replies become errors.
    static func send<B: Encodable & Sendable, T: Decodable & Sendable>(_ method: String, _ url: URL, body: B) async throws -> T {
        var req = URLRequest(url: url)
        req.httpMethod = method
        req.timeoutInterval = 180
        req.setValue("application/json", forHTTPHeaderField: "content-type")
        let encoder = JSONEncoder()
        encoder.dateEncodingStrategy = .iso8601
        req.httpBody = try encoder.encode(body)
        let (data, response) = try await session.data(for: req)
        try check(data, response)
        return try decoder.decode(T.self, from: data)
    }

    private static func check(_ data: Data, _ response: URLResponse) throws {
        if let http = response as? HTTPURLResponse, http.statusCode >= 400 {
            throw (try? decoder.decode(Failure.self, from: data)) ?? Failure(error: "Server error \(http.statusCode)")
        }
    }

    private struct Answer {
        let url: String
        let etag: String
        let value: Any
    }

    /// The last tagged answer for each endpoint (and type), so a changed query replaces it rather than adding one.
    private actor Answers {
        private var slots: [String: Answer] = [:]
        func answer(_ slot: String, url: String) -> Answer? { slots[slot].flatMap { $0.url == url ? $0 : nil } }
        func keep(_ slot: String, _ answer: Answer) { slots[slot] = answer }
        func forget(_ slot: String) { slots[slot] = nil }
    }

    private static let answers = Answers()

    // MARK: dates

    /// Reads the server's usual form (`2026-10-22T08:15:00+00:00`, or with `Z`) directly, which is many times
    /// faster than a date formatter; a day's chart has 1440 of them. Nil for anything else.
    static func parseDate(_ text: String) -> Date? {
        var text = text
        return text.withUTF8 { s -> Date? in
            guard s.count == 25 || s.count == 20 else { return nil }
            if s.count == 25 {
                guard s[19] == UInt8(ascii: "+"), s[20] == UInt8(ascii: "0"), s[21] == UInt8(ascii: "0"),
                      s[22] == UInt8(ascii: ":"), s[23] == UInt8(ascii: "0"), s[24] == UInt8(ascii: "0") else { return nil }
            } else {
                guard s[19] == UInt8(ascii: "Z") else { return nil }
            }
            guard s[4] == UInt8(ascii: "-"), s[7] == UInt8(ascii: "-"), s[10] == UInt8(ascii: "T"),
                  s[13] == UInt8(ascii: ":"), s[16] == UInt8(ascii: ":") else { return nil }
            func number(_ from: Int, _ to: Int) -> Int {
                var n = 0
                for i in from..<to {
                    let digit = Int(s[i]) - 48
                    guard (0...9).contains(digit) else { return -1 }
                    n = n * 10 + digit
                }
                return n
            }
            let year = number(0, 4), month = number(5, 7), day = number(8, 10)
            let hour = number(11, 13), minute = number(14, 16), second = number(17, 19)
            // Days past the 28th need checking against the month: left to the formatter.
            guard year >= 1970, (1...12).contains(month), (1...28).contains(day),
                  (0...23).contains(hour), (0...59).contains(minute), (0...59).contains(second) else { return nil }
            // Days from 1970-01-01, counting years from March so the leap day comes last.
            let y = month <= 2 ? year - 1 : year
            let dayOfYear = (153 * (month + (month > 2 ? -3 : 9)) + 2) / 5 + day - 1
            let days = y * 365 + y / 4 - y / 100 + y / 400 + dayOfYear - 719_468
            return Date(timeIntervalSince1970: Double(days * 86_400 + hour * 3600 + minute * 60 + second))
        }
    }

    // MARK: photos

    /// A saved photo (by URL), decoded in the background. With `pixels`, shrunk while decoding so its
    /// shorter side is still at least that many pixels, for small views. Downloads are re-used while the
    /// server says the photo is the same, and decoded photos are kept while memory allows.
    static func photo(_ url: URL, pixels: Int? = nil) async -> NSImage? {
        let key = url.absoluteString as NSString
        let last = downloads.object(forKey: key)
        var req = URLRequest(url: url)
        if let last { req.setValue(last.etag, forHTTPHeaderField: "If-None-Match") }
        guard let (data, response) = try? await session.data(for: req), let http = response as? HTTPURLResponse else { return nil }
        let download: Download
        if let last, http.statusCode == 304 {
            download = last
        } else {
            download = Download(data: data, etag: http.statusCode == 200 ? http.value(forHTTPHeaderField: "ETag") : nil)
            if download.etag != nil { downloads.setObject(download, forKey: key, cost: data.count) } else { downloads.removeObject(forKey: key) }
        }
        if let etag = download.etag, let image = images.object(forKey: "\(etag) \(pixels ?? 0)" as NSString) { return image }
        guard let image = decode(download.data, pixels: pixels) else { return nil }
        if let etag = download.etag {
            images.setObject(image, forKey: "\(etag) \(pixels ?? 0)" as NSString, cost: Int(image.size.width * image.size.height) * 4)
        }
        latest.setObject(image, forKey: "\(key) \(pixels ?? 0)" as NSString)
        return image
    }

    /// The photo as last shown, to show at once while it's checked again.
    static func shownPhoto(_ url: URL, pixels: Int? = nil) -> NSImage? {
        latest.object(forKey: "\(url.absoluteString) \(pixels ?? 0)" as NSString)
    }

    /// Decodes now (not when first drawn on the main thread), turned the way the photo says.
    static func decode(_ data: Data, pixels: Int?) -> NSImage? {
        guard let source = CGImageSourceCreateWithData(data as CFData, nil),
              let props = CGImageSourceCopyPropertiesAtIndex(source, 0, nil) as? [CFString: Any],
              let width = props[kCGImagePropertyPixelWidth] as? Int, let height = props[kCGImagePropertyPixelHeight] as? Int,
              width > 0, height > 0 else { return nil }
        let longest = max(width, height), shortest = min(width, height)
        let size = pixels.map { min(longest, Int((Double(longest) * Double($0) / Double(shortest)).rounded(.up))) } ?? longest
        let options: [CFString: Any] = [
            kCGImageSourceCreateThumbnailFromImageAlways: true,
            kCGImageSourceCreateThumbnailWithTransform: true,
            kCGImageSourceShouldCacheImmediately: true,
            kCGImageSourceThumbnailMaxPixelSize: size,
        ]
        guard let cg = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else { return nil }
        return NSImage(cgImage: cg, size: NSSize(width: cg.width, height: cg.height))
    }

    private final class Download {
        let data: Data
        let etag: String?
        init(data: Data, etag: String?) { self.data = data; self.etag = etag }
    }

    private static let downloads: NSCache<NSString, Download> = {
        let c = NSCache<NSString, Download>()
        c.totalCostLimit = 40 << 20
        return c
    }()

    private static let images: NSCache<NSString, NSImage> = {
        let c = NSCache<NSString, NSImage>()
        c.totalCostLimit = 150 << 20
        return c
    }()

    private static let latest: NSCache<NSString, NSImage> = {
        let c = NSCache<NSString, NSImage>()
        c.countLimit = 300
        return c
    }()
}
