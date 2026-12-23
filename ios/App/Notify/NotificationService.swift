import UserNotifications

/// Opens a notification the person's server encrypted for this phone (PushNotice).
final class NotificationService: UNNotificationServiceExtension {
    override func didReceive(_ request: UNNotificationRequest, withContentHandler contentHandler: @escaping (UNNotificationContent) -> Void) {
        contentHandler(PushNotice.opened(request.content))
    }
}
