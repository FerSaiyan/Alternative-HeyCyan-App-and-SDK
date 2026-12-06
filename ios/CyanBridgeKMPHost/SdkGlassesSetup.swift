import CyanBridgeShared
import Foundation

/// Registers the glasses SDK bridges this build links (see SdkGlassesBridge.kt) before the shared
/// Compose controller starts. MoYoung needs ios/scripts/fetch_moyoung_sdk.sh and a device build.
enum SdkGlassesSetup {
    /// Meta glasses stay out of the 2.5.1 App Store build: the toolkit runs in developer mode
    /// (MWDAT MetaAppID 0) and its `com.meta.ar.wearable` accessory protocol was removed from
    /// Info.plist (App Review requires an MFi authorization for declared protocols). To bring Meta
    /// back: production MetaAppID/client token, the protocol in Info.plist, then set this to true.
    static let metaGlassesEnabled = false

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
