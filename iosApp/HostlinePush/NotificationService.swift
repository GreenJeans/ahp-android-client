import UserNotifications

/// Opens what the Hostline relay forwards through APNs: an alert push (`mutable-content: 1`) whose `wp` is a host's Web Push message sealed
/// for this install (RFC 8291), base64url. It is tried with each host's keys from the shared Keychain group; a message that opens and reads is
/// shown as the host worded it, naming the host and session for the app to open. Anything else is the fixed placeholder, never anything of the
/// message. Nothing of the relay's own alert text is ever shown when this extension runs.
final class NotificationService: UNNotificationServiceExtension {
    private var contentHandler: ((UNNotificationContent) -> Void)?
    private var delivered = false
    private let lock = NSLock()

    override func didReceive(_ request: UNNotificationRequest, withContentHandler contentHandler: @escaping (UNNotificationContent) -> Void) {
        self.contentHandler = contentHandler
        let group = Bundle.main.object(forInfoDictionaryKey: PushKeychain.accessGroupPlistKey) as? String
        let post: PushPost
        switch PushKeychain.readAll(accessGroup: group) {
        case .keys(let keys): post = PushPost.decide(wp: PushPost.wp(from: request.content.userInfo), keys: keys)
        case .unreadable: post = .placeholder
        }
        deliver(post)
    }

    override func serviceExtensionTimeWillExpire() {
        deliver(.placeholder)
    }

    private func deliver(_ post: PushPost) {
        lock.lock()
        defer { lock.unlock() }
        guard !delivered, let handler = contentHandler else { return }
        delivered = true
        handler(Self.content(for: post))
    }

    static func content(for post: PushPost) -> UNNotificationContent {
        let content = UNMutableNotificationContent()
        content.title = post.title
        content.body = post.body
        content.sound = .default
        content.threadIdentifier = post.thread
        var info: [AnyHashable: Any] = [:]
        if let host = post.hostId {
            info[PushUserInfo.hostId] = host
            if let uri = post.uri { info[PushUserInfo.uri] = uri }
        }
        content.userInfo = info
        return content
    }
}
