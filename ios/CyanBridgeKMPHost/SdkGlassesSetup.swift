import CyanBridgeShared
import Foundation

/// Registers the glasses SDK bridges this build links (see SdkGlassesBridge.kt) before the shared
/// Compose controller starts. MoYoung needs ios/scripts/fetch_moyoung_sdk.sh and a device build.
enum SdkGlassesSetup {
    /// Meta glasses use the production MetaAppID, client token and the
    /// https://cyanbridgelabs.com/wearables Universal Link (Info.plist + Associated Domains), as on
    /// Android: the setup card offers "I use Developer Mode" (Meta AI's Developer Mode) or the
    /// production path (Meta release channel now, everyone once Meta approves the app). The build
    /// declares no `com.meta.ar.wearable` accessory protocol: App Review would ask for Meta's MFi
    /// authorization.
    static let metaGlassesEnabled = true

    static func register() {
        #if canImport(CRPSmartGlasses)
        SdkGlassesRegistry.shared.register(bridge: MoyoungGlassesBridge.shared)
        #endif
        #if canImport(MWDATCore)
        if metaGlassesEnabled {
            MetaGlassesBridge.configure()
            SdkGlassesRegistry.shared.register(bridge: MetaGlassesBridge.shared)
        }
        #endif
        #if canImport(MentraBluetoothSDK)
        SdkGlassesRegistry.shared.register(bridge: MentraGlassesBridge.shared)
        MentraGlassesBridge.displayBridges.forEach { SdkGlassesRegistry.shared.register(bridge: $0) }
        #endif
    }

    /// The `cyanbridge://` callbacks Meta AI sends after registration and permission requests.
    static func handle(url: URL) {
        #if canImport(MWDATCore)
        if metaGlassesEnabled { MetaGlassesBridge.handle(url: url) }
        #endif
    }
}
