import CyanBridgeShared
import Foundation

/// Registers the glasses SDK bridges this build links (see SdkGlassesBridge.kt) before the shared
/// Compose controller starts. MoYoung needs ios/scripts/fetch_moyoung_sdk.sh and a device build.
enum SdkGlassesSetup {
    /// Meta glasses register through Meta AI's Developer Mode (MWDAT MetaAppID 0), as on Android with
    /// "I use Developer Mode". The build declares no `com.meta.ar.wearable` accessory protocol in
    /// Info.plist: App Review requires an MFi authorization from Meta for a declared protocol.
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
