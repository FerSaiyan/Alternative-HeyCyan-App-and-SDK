import SwiftUI
import CyanBridgeShared

@main
struct CyanBridgeKMPHostApp: App {
    /// Background model downloads need the app delegate's handleEventsForBackgroundURLSession.
    @UIApplicationDelegateAdaptor(CyanBridgeAppDelegate.self) private var appDelegate

    init() {
        Self.keepRequestsOffTheDisk()
        VendorGlassesSetup.register()
        SdkGlassesSetup.register()
        IosSecurityBridgeImpl.register()
        LocalModelBridgeImpl.register()
        LiteRtModelBridgeImpl.register()
        // The lock-screen status (Live Activity), then the model download session: that one reattaches downloads
        // from an earlier launch, which can update the status at once. After IosSecurityBridgeImpl (the download
        // token is in the Keychain).
        StatusActivityController.register()
        ModelDownloadSession.register()
        // CYANBRIDGE_LITERT_SELFTEST=1: download the catalog's LiteRT models and run each once; the report goes to
        // Documents/litert-selftest.txt and cyanbridge-debug.log.
        if ProcessInfo.processInfo.environment["CYANBRIDGE_LITERT_SELFTEST"] == "1" {
            LiteRtModelBridgeImpl.runSelfTest { report in NSLog("LITERT_SELFTEST %@", report) }
        }
        if let selfTest = ProcessInfo.processInfo.environment["CYANBRIDGE_LOCAL_MODEL_SELFTEST"], !selfTest.isEmpty {
            IosLocalModels.shared.runSelfTest(modelName: selfTest)
        }
    }

    /// iOS writes requests with their headers, the account token among them, to a plain web cache. Nothing here needs
    /// that cache, so it is off for every session, and what earlier versions left there is deleted. First thing at launch.
    private static func keepRequestsOffTheDisk() {
        let files = FileManager.default
        if let caches = files.urls(for: .cachesDirectory, in: .userDomainMask).first, let app = Bundle.main.bundleIdentifier {
            let folder = caches.appendingPathComponent(app)
            for name in ["Cache.db", "Cache.db-wal", "Cache.db-shm", "fsCachedData"] {
                try? files.removeItem(at: folder.appendingPathComponent(name))
            }
        }
        URLCache.shared = URLCache(memoryCapacity: 0, diskCapacity: 0)
    }

    var body: some Scene {
        WindowGroup {
            // Compose handles the keyboard (imePadding) and safe areas (WindowInsets) itself.
            // Letting SwiftUI also shrink the view above the keyboard doubled the offset and
            // pushed the chat composer to the top; it also left a black band under the tab bar.
            ComposeView()
                .ignoresSafeArea()
                .onOpenURL { url in SdkGlassesSetup.handle(url: url) }
        }
    }
}

/// iOS relaunches the app in the background when a model download of the background session ends; the session
/// (ModelDownloadSession) calls the completion handler once it has delivered every event.
final class CyanBridgeAppDelegate: NSObject, UIApplicationDelegate {
    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil
    ) -> Bool {
        // iOS takes the overnight summary's handler only before launch ends.
        IosAppHostKt.registerBackgroundTasks()
        // iOS started the app without a window because the glasses sent something ("Hey Cyan") after it had ended the
        // app: Bluetooth must be up again now, before any view. The bridges are registered in CyanBridgeKMPHostApp.init.
        if launchOptions?[.bluetoothCentrals] != nil || application.applicationState == .background {
            IosAppHostKt.restoreGlassesAfterRelaunch()
        }
        return true
    }

    func application(
        _ application: UIApplication,
        handleEventsForBackgroundURLSession identifier: String,
        completionHandler: @escaping () -> Void
    ) {
        ModelDownloadSession.shared.handleEvents(forSession: identifier, completion: completionHandler)
    }
}

struct ComposeView: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        if let destination = ProcessInfo.processInfo.environment["CYANBRIDGE_SCREENSHOT_DESTINATION"],
           !destination.isEmpty {
            return MainViewControllerKt.MainViewControllerForDestination(destination: destination)
        }
        return MainViewControllerKt.MainViewController()
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}
