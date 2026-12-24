import BackgroundTasks
import Capacitor
import Photos
import UIKit
import UserNotifications

class AppDelegate: NSObject, UIApplicationDelegate {
    private static let refresh = "sh.brf.filex.refresh"

    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?) -> Bool {
        // Now and then, when iOS allows it: the kept folders look at their server.
        BGTaskScheduler.shared.register(forTaskWithIdentifier: Self.refresh, using: nil) { task in
            Self.scheduleRefresh()
            let work = Task {
                await FolderDomains.wakeAll()
                task.setTaskCompleted(success: true)
            }
            task.expirationHandler = { work.cancel() }
        }
        NotificationCenter.default.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { _ in
            Self.scheduleRefresh()
        }
        NotificationCenter.default.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { _ in
            Task { await FolderDomains.wakeAll() }
        }
        #if DEBUG
        if CommandLine.arguments.contains("-FilexAskSystem") { Self.askSystem() }
        #endif
        return true
    }

    #if DEBUG
    /// The system's questions, for the tests on the screen to answer at once.
    private static func askSystem() {
        PHPhotoLibrary.requestAuthorization(for: .readWrite) { _ in
            UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) { _, _ in }
        }
    }
    #endif

    private static func scheduleRefresh() {
        guard let book = try? KeptFolders.shelf().read(), !book.folders.isEmpty || !book.places.isEmpty else { return }
        let request = BGAppRefreshTaskRequest(identifier: refresh)
        request.earliestBeginDate = Date(timeIntervalSinceNow: 15 * 60)
        try? BGTaskScheduler.shared.submit(request)
    }

    func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
        PushRegistrar.shared.finish(.success(deviceToken.map { String(format: "%02x", $0) }.joined()))
    }

    func application(_ application: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {
        PushRegistrar.shared.finish(.failure(error))
    }

    func application(
        _ application: UIApplication,
        configurationForConnecting connectingSceneSession: UISceneSession,
        options: UIScene.ConnectionOptions
    ) -> UISceneConfiguration {
        let configuration = UISceneConfiguration(name: nil, sessionRole: connectingSceneSession.role)
        configuration.delegateClass = SceneDelegate.self
        return configuration
    }

    func application(
        _ application: UIApplication,
        supportedInterfaceOrientationsFor window: UIWindow?
    ) -> UIInterfaceOrientationMask {
        ApplicationDelegateProxy.shared.application(application, supportedInterfaceOrientationsFor: window)
    }
}
