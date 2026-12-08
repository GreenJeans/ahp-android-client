import Foundation

/// What one opened push message says, as `@ahpd/push` 0.16 writes it: `{ title, body, data: { uri, kind } }`. The Swift twin of the app's
/// `PushNotice`: title and body clamped and made one line; `uri` kept only when it looks like a session address.
struct PushNotice: Equatable {
    let title: String
    let body: String
    let uri: String?
    let needsInput: Bool

    static let maxTitle = 120
    static let maxBody = 240
    static let maxUri = 2_048

    /// What is shown when a message cannot be opened or read: fixed words, never anything of the message.
    static let placeholderTitle = "Hostline: a session needs you"

    static func parse(_ plain: [UInt8]) -> PushNotice? {
        guard let text = String(bytes: plain, encoding: .utf8), let data = text.data(using: .utf8),
              let obj = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] else { return nil }
        guard let rawTitle = obj["title"] as? String else { return nil }
        let title = clean(rawTitle)
        if title.isEmpty { return nil }
        let body = (obj["body"] as? String).map(clean) ?? ""
        let extra = obj["data"] as? [String: Any]
        let uri = (extra?["uri"] as? String).flatMap { isSessionUri($0) ? $0 : nil }
        let kind = extra?["kind"] as? String
        return PushNotice(title: clamp(title, maxTitle), body: clamp(body, maxBody), uri: uri, needsInput: kind == "needsInput")
    }

    private static let refusedSchemes: Set<String> = [
        "http", "https", "javascript", "intent", "file", "content", "data", "push", "x-ahpd-push", "mailto", "tel", "sms",
    ]

    /// Whether [uri] can be a session's address: a scheme and a path, no whitespace or control characters, and not a web or device scheme.
    static func isSessionUri(_ uri: String) -> Bool {
        if uri.isEmpty || uri.utf16.count > maxUri { return false }
        if uri.unicodeScalars.contains(where: { isControl($0) || $0.properties.isWhitespace }) { return false }
        guard let colon = uri.firstIndex(of: ":") else { return false }
        let scheme = uri[..<colon]
        guard let first = scheme.unicodeScalars.first, first.properties.isAlphabetic else { return false }
        if !scheme.unicodeScalars.allSatisfy({ $0.properties.isAlphabetic || ("0"..."9").contains($0) || $0 == "+" || $0 == "-" || $0 == "." }) {
            return false
        }
        return !refusedSchemes.contains(scheme.lowercased()) && uri.utf16.count > scheme.utf16.count + 1
    }

    private static func isControl(_ s: Unicode.Scalar) -> Bool { s.value < 0x20 || (s.value >= 0x7F && s.value <= 0x9F) }

    /// One line: control characters become spaces and runs of space close up.
    static func clean(_ value: String) -> String {
        var out = ""
        var space = false
        for s in value.unicodeScalars {
            if isControl(s) || s.properties.isWhitespace {
                space = true
            } else {
                if space && !out.isEmpty { out.append(" ") }
                space = false
                out.unicodeScalars.append(s)
            }
        }
        return out
    }

    static func clamp(_ value: String, _ max: Int) -> String {
        if value.utf16.count <= max { return value }
        var out = ""
        for c in value {
            if out.utf16.count + c.utf16.count > max - 1 { break }
            out.append(c)
        }
        while out.last?.isWhitespace == true { out.removeLast() }
        return out + "…"
    }
}

/// What a push becomes on iOS. An alert push must end in a notification (the extension cannot drop one), so anything not opened and read with
/// a host's key is the fixed placeholder with nothing of the message in it.
struct PushPost: Equatable {
    let title: String
    let body: String
    let needsInput: Bool
    /// Set only for a message opened with a host's key: the host it came from, and the session (if the message named one).
    let hostId: String?
    let uri: String?
    /// The thread it is grouped under: the session's address, or one thread for every placeholder.
    let thread: String

    static let placeholderThread = "hostline-push"

    static let placeholder = PushPost(title: PushNotice.placeholderTitle, body: "", needsInput: true, hostId: nil, uri: nil, thread: placeholderThread)

    /// Tries each host's keys on [wp] until one opens it: the host whose key opens it is the one it came from (the relay carries no host hint).
    static func decide(wp: String?, keys: [String: WebPush.Keys]) -> PushPost {
        guard let wp = wp else { return placeholder }
        for host in keys.keys.sorted() {
            guard let key = keys[host], let plain = WebPush.open(base64: wp, keys: key) else { continue }
            guard let notice = PushNotice.parse(plain) else { return placeholder }
            return PushPost(
                title: notice.title, body: notice.body, needsInput: notice.needsInput, hostId: host, uri: notice.uri,
                thread: notice.uri ?? placeholderThread
            )
        }
        return placeholder
    }

    /// The `wp` the relay forwards: at the top of the APNs payload (beside `aps`), or under `data`.
    static func wp(from userInfo: [AnyHashable: Any]) -> String? {
        if let wp = userInfo["wp"] as? String { return wp }
        return (userInfo["data"] as? [String: Any])?["wp"] as? String
    }
}

/// The keys a push notification's `userInfo` carries for the app (set only by the extension, from a message a host's key opened).
enum PushUserInfo {
    static let hostId = "hostlinePushHostId"
    static let uri = "hostlinePushUri"
}
