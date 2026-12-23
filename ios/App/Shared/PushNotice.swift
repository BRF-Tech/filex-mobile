import UserNotifications

/// What the notification extension shows. What cannot be opened stays the
/// plain "filex" line the relay sent.
enum PushNotice {
    static func opened(_ sent: UNNotificationContent) -> UNNotificationContent {
        guard let content = sent.mutableCopy() as? UNMutableNotificationContent else { return sent }
        let accounts = (try? PushAccounts.shelf().read().accounts) ?? []
        guard let payload = content.userInfo["p"] as? String, let opened = WebPush.open(payload, with: accounts.compactMap(PushKeys.load)) else {
            AppGroup.log.error("notification: not opened, \(accounts.count) accounts")
            return sent
        }
        content.title = opened.message.title
        content.body = opened.message.body
        if let tag = opened.message.tag { content.threadIdentifier = tag }
        var info: [AnyHashable: Any] = ["account": opened.account]
        if let id = opened.message.id { info["id"] = NSNumber(value: id) }
        content.userInfo = info
        return content
    }
}
