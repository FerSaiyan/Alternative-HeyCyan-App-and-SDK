# CyanBridge KMP iOS Host

`CyanBridgeKMPHost` is the iOS host for the `:shared` Kotlin Multiplatform framework. It runs on the simulator and on iPhone; device builds link `QCSDK.framework` for HeyCyan glasses. `QCSDKDemo` remains an isolated vendor/device reference target. Neither target is a claim of feature parity or vendor framework support.

## Current Scope

- Builds and links `CyanBridgeShared.framework` directly from Gradle through an Xcode run-script phase (or via GitHub Actions CI).
- Embeds a Compose Multiplatform `ComposeUIViewController` via `UIViewControllerRepresentable` in SwiftUI. Both Android and iOS render from the same shared `@Composable` screens in `shared/commonMain`.
- Shares appearance models, semantic icons, navigation destinations, chat models, immutable chat-thread presentation state, meeting-summary contracts, deterministic Markdown formatting, the offline rule-based summarizer, and shared Compose Multiplatform UI screens.
- The KMP host now renders the shared Chats, Media, Plugins, and Settings destinations directly. Android keeps its existing Activity presenters unless it opts into the same shared route.
- The iOS adapter now has a CoreBluetooth scan/connect/discovery path, standard battery/firmware characteristic reads, readiness-gated NEHotspotConfiguration hotspot joining, durable JSON-backed repositories, and the glasses `media.config`/file download flow.
- All iOS targets use a dynamic framework (`isStatic = false`). The simulator needs it for Skiko compatibility, and the device needs it because `embedAndSignAppleFrameworkForXcode` embeds the framework in `Frameworks/`, where a static archive makes installation fail.
- Leaves CoreBluetooth, NetworkExtension, Photos, audio, StoreKit, local inference, and QCSDK.framework calls in native adapters.
- A shared `CyanBridgeKMPHost.xcscheme` is tracked in the Xcode project for reproducible CI builds.

The Objective-C QCSDK demo remains protocol evidence. It is not the new app architecture and must not become a second copy of Android's state machines.

## iOS Transfer Readiness

The shared iOS sync path follows the device-reported transfer sequence:

1. Wait for CoreBluetooth service discovery to expose a writable characteristic.
2. Request transfer mode with the already documented `[0x02, 0x01, 0x04]` command when the host has not prepared it through QCSDK.
3. Wait for the glasses BLE notification containing their Wi-Fi IP.
4. Join the glasses hotspot with `NEHotspotConfiguration` when credentials are available.
5. Re-check the active iOS SSID before requesting `/files/media.config`.

Device builds of `CyanBridgeKMPHost` link `QCSDK.framework` (see "Vendor SDK bridge" below). The host should pass the successful `QCSDKCmdCreator.openWifiWithMode:success:fail:` callback's credentials to the exported Kotlin seam:

```text
IosTransferModeConfiguration.configurePreparedHotspot(ssid, passphrase)
```

When the host also receives the IP from QCSDK's `getDeviceWifiIPSuccess` callback, it may pass it as the third argument. Otherwise the shared BLE notification listener still waits for the normal device-reported IP.

The seam can also be configured with `configureHotspot` when the host has credentials but still wants the shared flow to send the documented transfer command. It never supplies the legacy hard-coded password. If neither credentials nor an already-connected iOS transfer network is available, the UI reports the missing host setup instead of claiming that Wi-Fi Direct is connected. The BLE-reported IP and `/files/media.config` handling remain the source of truth for the HTTP transfer.

The KMP host target includes the Hotspot Configuration and Wi-Fi information entitlements, plus the CoreBluetooth and NetworkExtension link flags required by the iOS adapters. These capabilities do not turn iOS into an Android-style Wi-Fi Direct peer; `supportsTrueWifiDirect` remains false on the iOS adapter.

Signing: the `CyanBridgeKMPHost` scheme (Debug/Release) uses the bundle ID `com.fersaiyan.cyanbridge`, the same as the Android `applicationId`, and the paid team `MZ7DJZ88T2`, which the Hotspot and Wi-Fi information entitlements require. The `CyanBridgeKMPHost-Free` scheme (`Debug-Free`) keeps `com.murilosampaio.cyanbridge.kmp.free` on a free personal team and joins the glasses hotspot manually. `QCSDKDemo` uses `com.fersaiyan.cyanbridge.qcsdkdemo` so it doesn't claim the app's ID.

## Vendor SDK bridge

HeyCyan glasses are driven through QCSDK, the iOS counterpart of Android's `glasses_sdk` AAR:

- `shared/src/iosMain/.../ble/VendorGlassesBridge.kt` defines the contract (`attach`, `setDeviceMode`, battery, version, media counts, time sync, and pushed events).
- `ios/CyanBridgeKMPHost/QCSDKGlassesBridge.swift` implements it with `QCSDKManager` / `QCSDKCmdCreator` and registers it in `VendorGlassesRegistry` at app start.
- `IosBleManager` still owns scanning and connecting. When the selected class is HeyCyan, it hands the connected `CBPeripheral` to `QCSDKManager` instead of running generic service discovery, and falls back to the generic path if QCSDK rejects it.
- Simulator builds have no bridge; the dashboard reports that vendor controls need a device build.

## Other glasses SDKs

Every family is a shared `GlassesDevice` (`IosGlassesDevice`): `IosHeyCyanGlasses` (also used for unclassified and audio-only glasses, like Android), `IosEyevueGlasses`, and the TuneBuds, SDK and Meizu devices of `IosOtherGlasses`. Dashboard actions go through the shared `GlassesDashboardController` (session policy, family gating, device capabilities); `IosDashboardHost` runs the iOS effects, and `withIosFamilyGating` applies Android's gating with the iOS differences (sections need a live link; QCSDK-only sections show for HeyCyan alone).

TuneBuds, MoYoung, Meta Ray-Ban, Mentra Live and Meizu run through `IosOtherGlasses.kt`:

- **TuneBuds**: the shared `TuneBudsSession` (AB Mate frames) over BLE service `FDB3` (write `FF17`, notify `FF18`), through `IosBleManager`.
- **MoYoung / W620**: `MoyoungGlassesBridge.swift` with `CRPSmartGlasses.framework`. It is arm64 iPhone-only and not committed: run `ios/scripts/fetch_moyoung_sdk.sh` once. The script downloads the pinned plugin archive (checksum verified) into `ios/Vendor/MoYoung` and builds the dynamic `SwiftProtobuf` and `AFNetworking` frameworks the SDK links against. The "Embed MoYoung frameworks" build phase copies and signs them for device builds only. Live video (`IosMoyoungLiveVideo.kt`), the Bluetooth LE microphone and the wake word go through the shared live-video, packet-microphone and wake paths; text for models with a display (`IosMoyoungDisplay.kt`) has a Core Bluetooth connection of its own; firmware updates (`IosMoyoungOta.kt`) use the same shared installer as Android, with the camera chip fetching its image from the iPhone over the glasses' hotspot.
- **Meta Ray-Ban**: `MetaGlassesBridge.swift` with the `meta-wearables-dat-ios` 1.0.0 Swift package (requires iOS 17.2). Ray-Ban Display is drawn through its `MWDATDisplay` product (see `docs/refactor/GLASSES_DISPLAY.md`). Registration goes through the Meta AI app and returns through the `cyanbridge://` URL. `Info.plist` runs the toolkit in developer mode (`MetaAppID` 0), with analytics and crash reporting opted out. A production release needs the app ID and client token from the Wearables Developer Center.
- **Mentra Live**: `MentraGlassesBridge.swift` with the `mentra-bluetooth-sdk-ios` 3.2.0-dev.227 Swift package, the same version as Android.
- **Meizu MYVU**: not drivable on iOS, because its app relay is RFCOMM-only. The dashboard card explains this.

The Swift bridges implement the shared `SdkGlassesBridge` contract and register in `SdkGlassesSetup.swift`. Each bridge is wrapped in `#if canImport(...)`, so a build without one of the SDKs still compiles and the dashboard says which SDK is missing.

## On-device models

The "Local" AI provider runs models on the iPhone through `ios/LocalModels`, a local Swift package linked into `CyanBridgeKMPHost`:

- **llama.cpp** for `.gguf` files. `Frameworks/llama.xcframework` is not committed: build it once with `ios/scripts/build_llama_xcframework.sh` (needs `cmake`). The official release zip has no iOS-simulator slice, so the script builds from source.
- **LiteRT-LM v0.20.0** for `.litertlm` files (the Android app uses the same release): Google's prebuilt `CLiteRTLM.xcframework` (downloaded by SwiftPM with a pinned checksum) plus its Apache-2.0 Swift wrapper copied from the same tag's `swift/` into `Sources/LiteRTLM`. Depending on the LiteRT-LM repository directly makes SwiftPM clone several GB of history. When upgrading, bump the URL/checksum and re-copy the wrapper together: the wrapper calls the C API of its own release.
- `LocalModelBridgeImpl.swift` implements the shared `LocalModelBridge`; `IosLocalModels.kt` owns storage (Application Support, excluded from backup), the test-model catalog, import from Files and the Settings ▸ Local screen.
- Routing (Android 2.6.0, local first): with Settings ▸ AI provider set to Pro and an active Pro account signed in on this iPhone (Settings ▸ Subscription), chats and glasses questions go to the CyanBridge relay with `Authorization: Bearer <account token>`, the Pro Live mode and non-live model chosen in Pro settings, streamed replies (`IosHttpTransport`) and relay prepare tickets (`IosRelayPrepare`). Every other question is the Local route: a remote OpenAI-compatible server (when enabled), else the selected on-device model. Without Pro and without a usable on-device model (none chosen, downloading, checked, failed, or a phone that can't run one), glasses voice and photo questions use free cloud (2.6.1, `IosFreeCloud`): the relay's cheap router on the account's free daily allowance (10 questions per UTC day, follow-ups in a conversation not counted). Otherwise the free relay only serves free Gemini Live, which starts on request ("Hey Cyan, modo live", the `[live]` route, Glasses ▸ Start Gemini Live now, Pro ▸ Start Live). One iOS exception: a GPU model cannot run while the app is in the background, so that turn falls back to the relay (`IosLocalModels.relayFallback`) with the account token: without Pro it is one of the day's free cloud questions (for now; CPU or other background options are being studied).
- Readiness (Android LocalModelReadiness): `IosLocalModelReadiness` resolves NotSelected / Downloading / Verifying / Ready / Failed / Unsupported from the download in `IosLocalModels` (size, format and pinned SHA-256 are checked before a model counts as installed, `IosModelFileCheck`). `IosAssistantSetupGate` checks it at the wake word, the AI button / glasses photo and Test voice / Test image: a question that can't run makes the glasses say why (`LocalModelReadinessCues`) instead of going to the cloud. `IosLiveVoiceTip` shows the "no local model downloaded" dialog (download the recommended starter / start Gemini Live / later) or the Live voice tip once; `IosLocalFirstMigration` moves a saved Pro choice without a plan to Local once.
- Web search (Android WebSearchAssist): the `[search]` route loads Google (default) or DuckDuckGo in an invisible `WKWebView` and reads the AI answer, instant-answer box and top results with Android's page scripts (`IosWebSearch.kt`). In the background the model answers from what it knows.
- Gemini Live (Android 2.6.0, shared `live/` engine): direct one-window tokens for Free, Economy and Private with rotation before expiry, the microphone buffered before setup (Live's own cues are muted), up to 20 images per session, the new visual hold and speech detector, and the half-duplex echo gate. Live images: a still each turn (HeyCyan default) or, instead of video, a photo every 30 s (other glasses). A photo question routed to `[live]` opens Live with that photo when it arrives in time (`IosGeminiLive.start(openingPhoto = …)`). Live stays off while the walking aid runs.
- HeyCyan media sync (Android 2.6.0): the transfer mode tries QCSDK's openWifi, then the raw `02 01 04 02` command and the glasses' 0x41 hotspot announcement (`IosHeyCyanHotspot`, frames forwarded by `QCSDKGlassesBridge.onSerialFrame`); the derived SSID with the vendor password is used only when the advertised name confirms the classic MAC (iOS hides the BLE MAC). The IP comes from QCSDK, the 0x73 notify, known gateways, then the gateway guessed from en0 (`IosNetworkInterfaces`). Files are listed from `vf_list.txt`, then `media.config` (`GlassesMediaListing`); thumbnails resume from the last packet (`HeyCyanThumbnailAssembly`). AQC glasses (chosen in pairing or detected from the firmware string, `IosAqcMode`) skip openWifi. Scan results feed the shared classifier with manufacturer data and service UUIDs (`IosAdvertisementData`).
- Pro account: sign-in with email (`IosProSubscription.kt`, `IosProAccount.kt`, shared `ProAccountRelayClient`); the token is in the Keychain. Asaas/Paddle website checkout is behind `IOS_WEB_CHECKOUT_ENABLED` in `IosProAccount.kt` (App Store guideline 3.1.1 may require turning it off); Google Play billing and donations are never offered on iOS.
- Self-test: launch with `CYANBRIDGE_LOCAL_MODEL_SELFTEST=1` (or a model file name) to load the model, ask one question and write the reply to `Documents/cyanbridge-debug.log`.

## LiteRT models (YOLO11n, PP-OCRv6, WeSpeaker)

The small vision, OCR and speaker models run on the iPhone with LiteRT 2.4.0 (Metal GPU or CPU):

- **Shared Kotlin** (`shared/src/commonMain/.../litert/`) is the source of truth for what to download and how to run
  it. `LiteRtModelCatalog.kt` is generated by `android/CyanBridge/tools/litert-npu/gen_litert_model_catalog.py`
  from the Hugging Face repo `Fertroll10/cyanbridge-npu-models` at a pinned revision. Each entry carries the URL,
  size, SHA-256, tensors and the iOS run hint measured on Google Device Run iPhones (GPU FP16 for YOLO and WeSpeaker,
  FP16 with FP32 accumulation for the OCR detector, CPU for the OCR reader). `LiteRtSelfTest` is platform-neutral.
- **iOS Kotlin** (`iosMain/.../litert/IosLiteRtModels.kt`) downloads (NSURLSession, size + SHA-256 via CommonCrypto)
  into Application Support/litert-models (excluded from backup) and runs models through `LiteRtModelBridge`.
- **Swift**: `LiteRtModelBridgeImpl.swift` over `ios/LiteRtModels`, a dynamic framework linking LiteRT-Swift 2.4.0
  (`LiteRT` + `LiteRtMetalAccelerator`). It must stay dynamic: LiteRT-LM's `CLiteRTLM` exports its own copy of the
  LiteRT C API under the same names, and only a separate image guarantees the 2.4.0 calls bind to `CLiteRT`
  (`ios/scripts/build_host_xctest_zip.sh` checks this with `nm -m`).
- **Test**: `CyanBridgeKMPHostTests.testLiteRtModelsDownloadAndRun`, or launch with `CYANBRIDGE_LITERT_SELFTEST=1`;
  the report goes to `Documents/litert-selftest.txt`. Simulator: `ios/scripts/host_litert_sim_test.sh`; Google Device
  Run: `ios/scripts/build_host_xctest_zip.sh` on a Mac, then `ios/scripts/submit_host_device_run.sh`.
  Mac build steps: [`LITERT_MODELS_MAC_BUILD.md`](LITERT_MODELS_MAC_BUILD.md).
- Benchmarks behind the hints: `ios/LiteRtGpuBench` (CPU vs Metal sweep, same format as the Android GpuSweepTest).

## Background / locked screen

`UIBackgroundModes` is exactly `audio` + `bluetooth-central`. Every background decision is logged with `UIApplication.applicationState` and the background time left, under `IosBackground` (plus `IosAudioSession`, `IosSpeech`, `IosVoiceQuestion`, `IosLocalModels`) in `Documents/cyanbridge-debug.log`.

Works with the iPhone locked or another app in front:

- **Glasses events.** `bluetooth-central` lets iOS wake the suspended app for a QCSDK notification ("Hey Cyan"/AI touch = notify 0x73 type 0x03, AI-photo data) while the BLE link is up.
- **Time for the turn.** `IosBackgroundExecution.holdTurn` (`beginBackgroundTask`) wraps `onGlassesAiVoice` and `answerGlassesPhoto` in `IosAppController`. The task ends when the assistant has been idle for 10 s (AI voice: covers the AI photo arriving) or 2 s (photo), at a 3 min cap, or in the expiration handler. iOS gives about 30 s in total; speech that is playing keeps the app running longer. No silent audio is ever played (App Review 2.5.4).
- **Speech.** A non-mixable session cannot go active in the background (`'!int'` 560557684, "allowed only when the app is the NowPlaying app"). In the background, cues and answers therefore use `Playback` + `duckOthers` + `interruptSpokenAudioAndMixWithOthers`, still over A2DP. The foreground keeps the tested non-mixable `Playback`. The session is still released after every turn (`setActive(false, notifyOthers)` + Ambient): an idle active session would not keep the app alive and would keep other audio ducked. Chunks are never re-routed mid-answer, and the 500 ms tail is kept. A speech watchdog stops speech that makes no progress, so a refused session cannot block the turn.
- **Photo questions.** AI photo over BLE → relay (or a CPU on-device model) → spoken answer. The default image question is used, because the spoken question cannot be recorded (see below).
- **Model downloads.** Settings ▸ Local and the setup's starter model download in a background `URLSession` (`ModelDownloadSession.swift`, the shared `ModelDownloadBridge`): iOS keeps them going while the app is suspended or after it terminated the app, and relaunches it in the background when one ends (`handleEventsForBackgroundURLSession` in `CyanBridgeAppDelegate`). The file goes to `<model>.part`, then `IosLocalModels.finishDownload` checks it (under a background task) and installs it. A swipe-kill cancels the transfer; its resume data is kept and the download continues from there the next time the app opens. Without the Swift bridge the old foreground download runs.
- **Status, like Android's ongoing notifications.** `IosStatusPresence` drives a Live Activity (lock screen + Dynamic Island: glasses connected, model download percent; `StatusActivityController.swift` + the `CyanStatusWidgetExtension` target) and local notifications when a download ends or the glasses connect/disconnect while the app is not in front (5 s settle, at most one a minute, none for a short drop). iOS starts a Live Activity only from the foreground, and its percent does not move while the app is suspended. Notification permission is asked when a download starts or glasses are paired, never at launch.
- **On-device model.** CPU models run as usual. A GPU model answers through the relay for that turn: Metal command buffers fail in the background, and reloading a multi-GB model on the CPU in ~30 s risks jetsam. A GPU run in flight when the app leaves the foreground is cancelled at once and the relay answers. `LocalModelBridgeImpl.swift` also refuses GPU loads and generations in the background. This sends that turn to the cloud relay; choose CPU in Settings ▸ Local to stay on-device while locked.

Does not work:

- **Starting the microphone from the background.** A mixable recording started in the background fails with `'!rec'` (561145187). A non-mixable session fails with `'!int'`. Apple: "In general, it is not possible to start a recording from the background." The app tries once, logs the code, and the glasses say "Open CyanBridge on the iPhone to ask." (`IosChatPlatform.openAppHint`). Voice questions, including "Hey Cyan, o que estou vendo?", need CyanBridge in the foreground. Recording that started in the foreground continues after locking.
  - Rejected workarounds: an always-on PlayAndRecord session (keeps the mic indicator on and HFP open, which broke the wake word and camera button); a silent loop (2.5.4); becoming the Now Playing app through `MPRemoteCommandCenter` (it would take over the glasses' media buttons). `AudioRecordingIntent` is the sanctioned background start, but only from Shortcuts/Action button/Controls, not from BLE.
- **Joining the glasses Wi-Fi.** `NEHotspotConfiguration` only joins for a foreground app. The camera-button photo uses the BLE AI photo instead, and media sync needs the app open.
- **GPU inference.** See above.
- **Relaunch after termination.** iOS keeps the glasses link (or the wait for the glasses) when it ends the app to free memory, and starts the app in the background for the next glasses event (CoreBluetooth state restoration, below). Closing the app by hand (swipe) stops that until it is opened again: an iOS rule.

CoreBluetooth reconnect and state restoration:

1. `IosBleManager` keeps the chosen glasses connected. The decisions are in `GlassesReconnectPolicy` (commonMain, tested on Linux): a drop leaves a CoreBluetooth connect request without a time limit; it ends with the user's Disconnect, other glasses, or while a `GlassesSession.OTA` lease is held.
2. The central has a restore identifier; `willRestoreState` keeps the peripherals, and the normal launch connect adopts a link that is still up. There is no `didConnect` for it. QCSDK has no central of its own and gets the peripheral once per link.
3. `IosAppHost` owns the app's one `IosAppController`. `CyanBridgeAppDelegate` creates it at launch when iOS starts the app without a window; the Compose view attaches to it later.
4. Events that arrive before the glasses are set up again are kept for 15 s and handed on, so the "Hey Cyan" that started the app is still answered.

## Mac Setup

1. Install Xcode and a Java 17+ JDK. Android Studio's bundled JBR is suitable. Run `ios/scripts/build_llama_xcframework.sh` once (see On-device models).
2. From `android/CyanBridge`, run the framework task once for the appropriate simulator or device destination:

```bash
JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home" \
  ./gradlew -PenableAppleTargets=true :shared:linkDebugFrameworkIosSimulatorArm64
```

3. Open `ios/QCSDKDemo.xcodeproj` in Xcode and select the `CyanBridgeKMPHost` scheme to build the KMP shell on a simulator.
4. The Xcode build phase invokes:

```bash
./gradlew -PenableAppleTargets=true :shared:embedAndSignAppleFrameworkForXcode
```

5. Confirm the simulator renders the shared CMP `CyanBridgeApp` composable (Material 3 theme, shared navigation shell, shared screens).
6. Confirm the shared meeting-summary preview has stable Markdown headings and does not require a native transport or persistence adapter.

Use `linkDebugFrameworkIosArm64` for a physical device. Intel-Mac simulators are not supported: Compose Multiplatform 1.13 dropped the `iosX64` target, so simulator builds need an Apple silicon Mac.

## GitHub Actions CI

A hosted macOS workflow (`.github/workflows/ios-kmp-host.yml`) validates the KMP iOS stack on every push to the migration branch. It runs:

1. **Static structure check** — `ios/scripts/verify_kmp_host.py` confirms the Xcode project wiring is correct and `CyanBridgeKMPHost` is isolated from vendor transport code.
2. **Portable shared tests** — `./gradlew :shared:portabilityTest` runs KMP common tests.
3. **Apple-Silicon simulator framework link** — `./gradlew :shared:linkDebugFrameworkIosSimulatorArm64` produces `CyanBridgeShared.framework`.
4. **Unsigned Xcode build** — `xcodebuild -scheme CyanBridgeKMPHost` compiles the SwiftUI host against the shared framework without code signing.
5. **Simulator smoke test** — A fresh iPhone 16 simulator is created, the app is installed and launched, and a screenshot is captured and uploaded as a build artifact.

The workflow triggers automatically on changes to KMP sources, Gradle configuration, iOS host files, or the workflow itself. It can also be dispatched manually from the GitHub Actions tab (`workflow_dispatch`).

No Apple Developer Program membership is required for simulator-only validation. The workflow uses GitHub's `macos-14` (Apple Silicon) runner with Xcode 16.2 and Java 17.

## Required Hardware Validation

- Confirm the framework links on current Xcode for arm64 device and simulator targets.
- Confirm `QCSDK.framework` has a compatible arm64 slice and can scan, connect, issue commands, and transfer media on real hardware.
- Validate Bluetooth, hotspot joining, cleartext local HTTP, Photos, microphone, background modes, and keyboard/safe-area behavior.
- Replace the demo's retry-heavy media flow only after recording successful device behavior. Never log hotspot credentials.
- Do not reuse Android Play Billing on iOS. The website checkout (`IOS_WEB_CHECKOUT_ENABLED`) needs an App Store review decision (guideline 3.1.1 / StoreKit) before a store submission; account sign-in works with it off.

## Compose Multiplatform Integration

The iOS host renders shared `@Composable` screens from `shared/commonMain` via a `ComposeUIViewController`. The SwiftUI host wraps this view controller using `UIViewControllerRepresentable`:

```swift
struct ComposeView: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        MainViewControllerKt.MainViewController()
    }
    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}
```

The `MainViewController()` function is exported from the Kotlin/Native framework and creates a `ComposeUIViewController` that renders the shared `CyanBridgeApp` composable.

### Dynamic vs Static Framework

CMP on iOS uses Skiko (Skia) for rendering. Skiko ships as a static library (`.a`) for device targets but as a dynamic library (`.dylib`) for simulator targets. The `:shared` module is configured accordingly:

- `iosArm64` (device): `isStatic = false` — dynamic framework. A static archive gets copied into `Frameworks/` by `embedAndSignAppleFrameworkForXcode` and the device rejects the install (`MIInstallerErrorDomain` 73).
- `iosSimulatorArm64` (simulator): `isStatic = false` — dynamic framework, Skiko `.dylib` is embedded in the `.app` bundle.

The `embedAndSignAppleFrameworkForXcode` Gradle task handles both cases transparently. No Xcode project changes are needed when switching between static and dynamic frameworks.

### Theme Discipline

Both Android and iOS share the same CMP `MaterialTheme` from `org.jetbrains.compose.material3`. The `:app` module also uses CMP Material 3 (not Jetpack Material 3) to ensure the theme provider is the same type across both platforms. This guarantees identical rendering of colors, typography, shapes, and components.

## Known Limits

- Linux can configure the Apple targets and compile shared common code, but cannot link or run iOS binaries. A Mac with Xcode is required for those checks.
- On Linux, run `python3 ios/scripts/verify_kmp_host.py` from the repository root to statically confirm project wiring. The full build pipeline requires the GitHub Actions macOS runner or a local Mac.
- `QCSDK.framework` is presently an opaque static archive from the vendor demo. Its objects are arm64 device only, so `CyanBridgeKMPHost` links it only for `sdk=iphoneos*` and the Swift bridge compiles behind `#if canImport(QCSDK)`. License and full device behavior remain unverified.
- `GlassesWiFiHandler` contains a legacy hard-coded hotspot-password workaround. It is reference-only. The KMP host takes credentials from QCSDK or the glasses' hotspot announcement, and falls back to the derived SSID (Android 2.6.0) only when the advertised name confirms the MAC.
- The GitHub Actions CI uses GitHub's hosted Apple Silicon runners. Private repositories consume billed Actions minutes (macOS is charged at $0.062/minute after the free quota). Public repositories run macOS jobs free of charge.
- Simulator validation can verify CMP rendering, framework linking, Swift compilation, SwiftUI rendering, and app launch, but it cannot validate Bluetooth pairing, Wi-Fi hotspot joining, QCSDK behavior, or media transfer from physical glasses. Those require a real iPhone near the glasses and are deferred.
- CoreBluetooth intentionally discovers writable/notifying characteristics by properties because the vendor's proprietary UUIDs are not exposed in the public iOS headers. The generic adapter must be validated against a real glasses firmware before it can be considered protocol-complete. A host integrating QCSDK should use `configurePreparedHotspot` rather than relying on the generic command fallback.
- iOS cannot provide an Android-style screen `AccessibilityService`; AutoDiary therefore remains unavailable on iOS. Auto Audio and Visual Diary still need iOS background scheduling, vendor media semantics, and foreground/background privacy validation before being enabled in the iOS plugin catalog.
- iOS repository durability currently uses namespaced `NSUserDefaults` JSON stores. It is safe for the current host shell but is not yet a migration to SQLite/SQLDelight for large memory or media catalogs.
- The shared iOS host uses the relay AI adapters for chat, voice, and image requests. Offline Moonshine/Vosk inference remains Android-specific; the LiteRT vision/OCR/speaker models can be downloaded and run (see "LiteRT models"), but the features do not use them on iOS yet.
- CMP Material 3 (`org.jetbrains.compose.material3`) and Jetpack Material 3 (`androidx.compose.material3`) have 99% identical APIs but different import paths. The migration changes imports from `androidx.compose.*` to `org.jetbrains.compose.*` for shared screens. Stable components (Scaffold, NavigationBar, Card, Button, TextField, AlertDialog) are fully compatible; experimental or very new Jetpack APIs may lag in CMP.
