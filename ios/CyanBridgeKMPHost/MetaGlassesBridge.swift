import CyanBridgeShared
import Foundation
import UIKit
#if canImport(MWDATCore)
import MWDATCamera
import MWDATCore
import MWDATDisplay

/// Meta Ray-Ban glasses through the Meta Wearables Device Access Toolkit, the iOS counterpart of
/// Android's MetaRaybanManager. Pairing is a registration with the Meta AI app (it opens and calls
/// back through the `cyanbridge://` URL); the camera is used for the assistant's image questions,
/// like Android's capturePhotoOnce.
final class MetaGlassesBridge: NSObject, SdkGlassesBridge {
    static let shared = MetaGlassesBridge()

    /// Meta AI on the App Store, for when the app is missing.
    private static let metaAiAppStoreUrl = URL(string: "https://apps.apple.com/app/id1558240027")!

    private var listener: SdkGlassesListener?
    private var observing = false
    private var session: DeviceSession?
    private var camera: MWDATCamera.Camera?
    private let sessionTokens = ListenerTokenBag()
    private let streamTokens = ListenerTokenBag()
    private var pendingConnect: SdkResultCallback?
    private var pendingPhoto: SdkPhotoCallback?
    private var lastError = ""

    /// Gemini Live's camera video (Android GeminiLiveVisionController.startMetaLiveFrames): while it is open,
    /// captureAiPhoto answers with its latest frame instead of taking a photo.
    private var liveCamera: MWDATCamera.Camera?
    private let liveTokens = ListenerTokenBag()
    private let frameLock = NSLock()
    private var latestFrame: VideoFrame?
    private var latestFrameAt = Date.distantPast

    /// Ray-Ban Display, open next to the camera in the same device session.
    private var display: MWDATDisplay.Display?
    private var displayReady = false
    private let displayTokens = ListenerTokenBag()

    /// The update Meta asked for (firmware or the glasses app), opened by META_OPEN_UPDATE.
    private enum GlassesUpdate { case firmware, glassesApp }
    private var pendingUpdate: GlassesUpdate?

    private override init() {
        super.init()
    }

    /// Call once at launch, before any other DAT call.
    static func configure() {
        do {
            try Wearables.configure()
        } catch {
            NSLog("[CyanBridge] Meta Wearables configure failed: \(error)")
        }
    }

    /// Meta AI calls back after registration and permission requests.
    static func handle(url: URL) {
        guard
            let components = URLComponents(url: url, resolvingAgainstBaseURL: false),
            components.queryItems?.contains(where: { $0.name == "metaWearablesAction" }) == true
        else { return }
        Task { @MainActor in
            do {
                _ = try await Wearables.shared.handleUrl(url)
            } catch {
                shared.report(error: error.localizedDescription)
            }
        }
    }

    var deviceClassName: String { "META_RAYBAN" }

    func setListener(listener: SdkGlassesListener?) {
        self.listener = listener
        guard listener != nil else { return }
        startObserving()
        // Before the registration state: the shared setup choice offers the email invite only
        // with a registered app id.
        listener?.onStatus(key: SdkGlassesStatus.shared.META_APP_ID_CONFIGURED, value: Self.appIdConfigured ? "true" : "false")
        onRegistration(Wearables.shared.registrationState)
        onDevices(Wearables.shared.devices)
    }

    func connect(identifier: String, name: String, completion: SdkResultCallback) {
        pendingConnect?.onResult(success: false, message: "Replaced by a new connection")
        pendingConnect = nil
        guard Wearables.shared.registrationState == .registered else {
            // Registration starts from the setup choice in the Meta panel (Developer Mode or email invite).
            completion.onResult(success: false, message: "Choose how you connect in the Meta panel, then tap Register")
            return
        }
        if session?.state == .started {
            completion.onResult(success: true, message: deviceClassName)
            return
        }
        pendingConnect = completion
        startSession()
    }

    func disconnect() {
        closeLiveVideo()
        closeDisplay()
        camera?.stop()
        camera = nil
        session?.stop()
    }

    // DAT 1.0 exposes no battery or gallery counts to third-party apps.
    func requestBattery() {}

    func requestMediaCounts() {}

    func captureAiPhoto(completion: SdkPhotoCallback) {
        pendingPhoto?.onResult(data: nil, message: "Replaced by a new photo request")
        pendingPhoto = completion
        if liveCamera != nil {
            Task { @MainActor in await self.finishWithLiveFrame() }
            return
        }
        Task { @MainActor in
            do {
                try await self.ensureStartedSession()
                if try await Wearables.shared.checkPermissionStatus(.camera) != .granted {
                    // Opens Meta AI for the user to allow camera access.
                    guard try await Wearables.shared.requestPermission(.camera) == .granted else {
                        return self.finishPhoto(nil, "Camera access for CyanBridge was not allowed in Meta AI")
                    }
                }
                try self.startPhotoStream()
            } catch {
                self.finishPhoto(nil, error.localizedDescription)
            }
        }
    }

    func perform(action: String, argument: String, completion: SdkTextCallback) {
        switch action {
        case SdkGlassesActions.shared.META_REGISTER:
            register()
            completion.onResult(success: true, value: "Opening Meta AI to approve CyanBridge…")
        case SdkGlassesActions.shared.META_UNREGISTER:
            Task { @MainActor in
                do {
                    try await Wearables.shared.startUnregistration()
                    completion.onResult(success: true, value: "")
                } catch {
                    completion.onResult(success: false, value: error.localizedDescription)
                }
            }
        case SdkGlassesActions.shared.META_OPEN_META_AI:
            UIApplication.shared.open(Self.metaAiAppStoreUrl)
            completion.onResult(success: true, value: "")
        case SdkGlassesActions.shared.META_DIAGNOSTICS:
            completion.onResult(success: true, value: diagnostics())
        case SdkGlassesActions.shared.META_LIVE_VIDEO_START:
            startLiveVideo(completion: completion)
        case SdkGlassesActions.shared.META_LIVE_VIDEO_STOP:
            closeLiveVideo()
            completion.onResult(success: true, value: "")
        case SdkGlassesActions.shared.META_DISPLAY_START:
            openDisplay(completion: completion)
        case SdkGlassesActions.shared.META_DISPLAY_STOP:
            closeDisplay()
            completion.onResult(success: true, value: "")
        case SdkGlassesActions.shared.META_DISPLAY_VIEW:
            draw(json: argument, completion: completion)
        case SdkGlassesActions.shared.CLEAR_DISPLAY:
            clearDisplay(completion: completion)
        case SdkGlassesActions.shared.META_OPEN_UPDATE:
            openGlassesUpdate(completion: completion)
        default:
            completion.onResult(success: false, value: "Meta glasses do not support \(action) on iOS")
        }
    }

    // MARK: - Registration and devices

    private func startObserving() {
        guard !observing else { return }
        observing = true
        Task { @MainActor in
            for await state in Wearables.shared.registrationStateStream() {
                self.onRegistration(state)
            }
        }
        Task { @MainActor in
            for await devices in Wearables.shared.devicesStream() {
                self.onDevices(devices)
            }
        }
    }

    /// MWDAT/MetaAppID in Info.plist; "0" means Developer Mode only.
    private static var appIdConfigured: Bool {
        let config = Bundle.main.object(forInfoDictionaryKey: "MWDAT") as? [String: Any]
        let appId = config?["MetaAppID"] as? String ?? "0"
        return !appId.isEmpty && appId != "0"
    }

    private func register() {
        // Never while registered or registering (the shared tracker guards this too).
        let state = Wearables.shared.registrationState
        guard state != .registered && state != .registering else { return }
        Task { @MainActor in
            do {
                try await Wearables.shared.startRegistration()
            } catch let error as RegistrationError {
                if case .metaAINotInstalled = error {
                    self.listener?.onStatus(key: SdkGlassesStatus.shared.META_AI_INSTALLED, value: "false")
                }
                // DAT 1.1: refused without opening Meta AI (no Meta access yet, Developer Mode off).
                if case .unauthorized = error {
                    return self.report(error: "Meta AI did not allow CyanBridge yet: turn on Developer Mode in Meta AI, or request Meta access")
                }
                self.report(error: error.localizedDescription)
            } catch {
                self.report(error: error.localizedDescription)
            }
        }
    }

    private func onRegistration(_ state: RegistrationState) {
        let label: String
        switch state {
        case .registered: label = "Registered"
        case .registering: label = "Registering"
        case .available: label = "Not registered"
        case .unavailable: label = "Unavailable"
        @unknown default: label = "Unknown"
        }
        listener?.onStatus(key: SdkGlassesStatus.shared.META_REGISTRATION, value: label)
        if state == .registered {
            listener?.onStatus(key: SdkGlassesStatus.shared.META_AI_INSTALLED, value: "true")
            // Registration finished in Meta AI: open the device session right away.
            if session == nil { startSession() }
        } else if session != nil {
            disconnect()
        }
    }

    private func onDevices(_ devices: [DeviceIdentifier]) {
        let name = devices.lazy.compactMap { Wearables.shared.deviceForIdentifier($0)?.nameOrId() }.first ?? ""
        listener?.onStatus(key: SdkGlassesStatus.shared.META_DEVICE_COUNT, value: String(devices.count))
        listener?.onStatus(key: SdkGlassesStatus.shared.META_DEVICE_NAME, value: name)
        let hasDisplay = devices.contains { Wearables.shared.deviceForIdentifier($0)?.supportsDisplay() == true }
        listener?.onStatus(key: SdkGlassesStatus.shared.META_DISPLAY_CAPABLE, value: hasDisplay ? "true" : "false")
        // Firmware too old for the toolkit: the shared pairing issue offers "Update in Meta AI" (Android openGlassesUpdate).
        let needsFirmware = devices.contains { identifier in
            guard let device = Wearables.shared.deviceForIdentifier(identifier) else { return false }
            if case .deviceUpdateRequired = device.compatibility() { return true }
            return false
        }
        if needsFirmware && pendingUpdate == nil {
            pendingUpdate = .firmware
            report(error: "device_update_required: the glasses need a firmware update in Meta AI")
        }
    }

    // MARK: - Device session

    private func startSession() {
        guard session == nil else { return }
        do {
            let newSession = try Wearables.shared.createSession(
                deviceSelector: AutoDeviceSelector(wearables: Wearables.shared)
            )
            session = newSession
            newSession.statePublisher.listen { [weak self] state in
                Task { @MainActor in self?.onSessionState(state) }
            }.store(in: sessionTokens)
            newSession.errorPublisher.listen { [weak self] error in
                Task { @MainActor in self?.onSessionError(error) }
            }.store(in: sessionTokens)
            listener?.onConnectionChanged(state: SdkConnectionState.shared.CONNECTING, label: "Connecting to Meta glasses")
            try newSession.start()
        } catch {
            session = nil
            sessionTokens.clear()
            finishConnect(success: false, message: error.localizedDescription)
        }
    }

    private func onSessionState(_ state: DeviceSessionState) {
        switch state {
        case .started:
            listener?.onConnectionChanged(state: SdkConnectionState.shared.CONNECTED, label: "Meta glasses connected")
            finishConnect(success: true, message: deviceClassName)
        case .stopped:
            closeLiveVideo()
            closeDisplay()
            sessionTokens.clear()
            session = nil
            camera = nil
            listener?.onConnectionChanged(state: SdkConnectionState.shared.DISCONNECTED, label: "Meta glasses disconnected")
            finishConnect(success: false, message: lastError.isEmpty ? "The Meta glasses session stopped" : lastError)
        default:
            break
        }
    }

    private func ensureStartedSession() async throws {
        guard Wearables.shared.registrationState == .registered else {
            throw BridgeError("Register CyanBridge in the Meta panel first")
        }
        if session == nil { startSession() }
        for _ in 0..<60 where session?.state != .started {
            try await Task.sleep(nanoseconds: 250_000_000)
        }
        guard session?.state == .started else { throw BridgeError("The Meta glasses are not connected") }
    }

    // MARK: - Photo

    /// Starts a short stream, captures one JPEG and stops the camera again.
    private func startPhotoStream() throws {
        guard let session else { throw BridgeError("The Meta glasses are not connected") }
        camera?.stop()
        streamTokens.clear()
        let config = StreamConfiguration(videoCodec: .raw, resolution: .medium, frameRate: 15)
        guard let newCamera = try session.addCamera(config: config) else {
            throw BridgeError("Could not open the Meta glasses camera")
        }
        camera = newCamera
        let stream = newCamera.stream
        var requested = false
        stream.statePublisher.listen { [weak self] state in
            Task { @MainActor in
                guard let self, state == .streaming, !requested else { return }
                requested = true
                if !stream.capturePhoto(format: .jpeg) {
                    self.finishPhoto(nil, "The Meta glasses did not take the photo")
                }
            }
        }.store(in: streamTokens)
        stream.photoDataPublisher.listen { [weak self] photo in
            let data = photo.data
            Task { @MainActor in self?.finishPhoto(data, "") }
        }.store(in: streamTokens)
        stream.errorPublisher.listen { [weak self] error in
            Task { @MainActor in self?.finishPhoto(nil, error.localizedDescription) }
        }.store(in: streamTokens)
        stream.start()
    }

    private func finishPhoto(_ data: Data?, _ message: String) {
        let completion = pendingPhoto
        pendingPhoto = nil
        streamTokens.clear()
        camera?.stop()
        camera = nil
        completion?.onResult(data: data, message: message)
    }

    // MARK: - Live video

    /// Opens the camera video Gemini Live takes its stills from (Android: MEDIUM quality, 24 fps).
    private func startLiveVideo(completion: SdkTextCallback) {
        guard liveCamera == nil else { return completion.onResult(success: true, value: "") }
        Task { @MainActor in
            do {
                try await self.ensureStartedSession()
                if try await Wearables.shared.checkPermissionStatus(.camera) != .granted {
                    guard try await Wearables.shared.requestPermission(.camera) == .granted else {
                        return completion.onResult(success: false, value: "Camera access for CyanBridge was not allowed in Meta AI")
                    }
                }
                try self.openLiveCamera(completion: completion)
            } catch {
                completion.onResult(success: false, value: error.localizedDescription)
            }
        }
    }

    private func openLiveCamera(completion: SdkTextCallback) throws {
        guard let session else { throw BridgeError("The Meta glasses are not connected") }
        if pendingPhoto != nil { finishPhoto(nil, "Live video started") }
        camera?.stop()
        camera = nil
        let config = StreamConfiguration(videoCodec: .raw, resolution: .medium, frameRate: 24)
        guard let newCamera = try session.addCamera(config: config) else {
            throw BridgeError("Could not open the Meta glasses camera")
        }
        liveCamera = newCamera
        let stream = newCamera.stream
        var answered = false
        let answer: (Bool, String) -> Void = { success, message in
            guard !answered else { return }
            answered = true
            completion.onResult(success: success, value: message)
        }
        stream.statePublisher.listen { [weak self] state in
            Task { @MainActor in
                guard let self, self.liveCamera === newCamera else { return }
                if state == .streaming {
                    answer(true, "")
                } else if state == .stopped {
                    answer(false, "The Meta camera video stopped")
                    self.closeLiveVideo()
                }
            }
        }.store(in: liveTokens)
        stream.videoFramePublisher.listen { [weak self] frame in
            self?.store(frame: frame)
        }.store(in: liveTokens)
        stream.errorPublisher.listen { [weak self] error in
            Task { @MainActor in
                answer(false, error.localizedDescription)
                self?.report(error: error.localizedDescription)
            }
        }.store(in: liveTokens)
        stream.start()
        Task { @MainActor in
            try? await Task.sleep(nanoseconds: 12_000_000_000)
            guard !answered else { return }
            answer(false, "The Meta camera video did not start")
            if self.liveCamera === newCamera { self.closeLiveVideo() }
        }
    }

    private func closeLiveVideo() {
        liveTokens.clear()
        liveCamera?.stop()
        liveCamera = nil
        frameLock.lock()
        latestFrame = nil
        frameLock.unlock()
    }

    private func store(frame: VideoFrame) {
        frameLock.lock()
        latestFrame = frame
        latestFrameAt = Date()
        frameLock.unlock()
    }

    /// The newest video frame and its age in seconds.
    private func newestFrame() -> (VideoFrame?, TimeInterval) {
        frameLock.lock()
        defer { frameLock.unlock() }
        return (latestFrame, Date().timeIntervalSince(latestFrameAt))
    }

    /// Answers the pending photo with the newest video frame, waiting up to 3 s for one under a second old.
    private func finishWithLiveFrame() async {
        for _ in 0..<30 {
            let (frame, age) = newestFrame()
            if let frame, age < 1, let jpeg = frame.makeUIImage()?.jpegData(compressionQuality: 0.8) {
                return finishPhoto(jpeg, "")
            }
            try? await Task.sleep(nanoseconds: 100_000_000)
        }
        finishPhoto(nil, "The Meta camera video sent no frame")
    }

    // MARK: - Display

    /// Opens the display in the running device session. The shared MetaDisplay decides what is on it.
    private func openDisplay(completion: SdkTextCallback) {
        guard display == nil else { return completion.onResult(success: true, value: "") }
        Task { @MainActor in
            do {
                try await self.ensureStartedSession()
                guard let session = self.session else { throw BridgeError("The Meta glasses are not connected") }
                let newDisplay = try session.addDisplay()
                self.display = newDisplay
                newDisplay.statePublisher.listen { [weak self] state in
                    Task { @MainActor in
                        guard let self, self.display === newDisplay else { return }
                        switch state {
                        case .started: self.setDisplay(ready: true)
                        case .stopped: self.closeDisplay()
                        default: break
                        }
                    }
                }.store(in: self.displayTokens)
                newDisplay.start()
                for _ in 0..<40 where self.display === newDisplay && !self.displayReady {
                    try await Task.sleep(nanoseconds: 250_000_000)
                }
                guard self.display === newDisplay, self.displayReady else {
                    if self.display === newDisplay { self.closeDisplay() }
                    throw BridgeError("The glasses display did not start")
                }
                completion.onResult(success: true, value: "")
            } catch {
                self.report(error: error.localizedDescription)
                completion.onResult(success: false, value: error.localizedDescription)
            }
        }
    }

    private func closeDisplay() {
        displayTokens.clear()
        display?.stop()
        display = nil
        setDisplay(ready: false)
    }

    private func setDisplay(ready: Bool) {
        guard displayReady != ready else { return }
        displayReady = ready
        listener?.onStatus(key: SdkGlassesStatus.shared.META_DISPLAY_ACTIVE, value: ready ? "true" : "false")
    }

    private func draw(json: String, completion: SdkTextCallback) {
        Task { @MainActor in
            do {
                guard let display = self.display, self.displayReady else { throw BridgeError("The glasses display is off") }
                let view = try JSONDecoder().decode(MetaDisplayScreen.self, from: Data(json.utf8))
                try await display.send(view.content { [weak self] button in
                    Task { @MainActor in
                        self?.listener?.onStatus(key: SdkGlassesStatus.shared.META_DISPLAY_PRESS, value: button)
                    }
                })
                completion.onResult(success: true, value: "")
            } catch {
                completion.onResult(success: false, value: error.localizedDescription)
            }
        }
    }

    private func clearDisplay(completion: SdkTextCallback) {
        Task { @MainActor in
            do {
                try await self.display?.clearDisplay()
                completion.onResult(success: true, value: "")
            } catch {
                completion.onResult(success: false, value: error.localizedDescription)
            }
        }
    }

    // MARK: - Updates

    private func onSessionError(_ error: DeviceSessionError) {
        if case .datAppOnTheGlassesUpdateRequired = error {
            pendingUpdate = .glassesApp
            return report(error: "dat_app_on_the_glasses_update_required: the glasses app needs an update in Meta AI")
        }
        if case .deviceNotWorn = error {
            return report(error: "Put the glasses on, then try again.")
        }
        report(error: error.localizedDescription)
    }

    /// Meta AI's update page for what the glasses asked for; nothing when no update is pending.
    private func openGlassesUpdate(completion: SdkTextCallback) {
        guard let update = pendingUpdate else { return completion.onResult(success: true, value: "") }
        Task { @MainActor in
            do {
                switch update {
                case .firmware: try await Wearables.shared.openFirmwareUpdate()
                case .glassesApp: try await Wearables.shared.openDATGlassesAppUpdate()
                }
                self.pendingUpdate = nil
                completion.onResult(success: true, value: "")
            } catch {
                completion.onResult(success: false, value: error.localizedDescription)
            }
        }
    }

    private func finishConnect(success: Bool, message: String) {
        let completion = pendingConnect
        pendingConnect = nil
        completion?.onResult(success: success, message: message)
    }

    private func report(error: String) {
        lastError = error
        listener?.onStatus(key: SdkGlassesStatus.shared.ERROR, value: error)
    }

    private func diagnostics() -> String {
        let devices = Wearables.shared.devices.compactMap { Wearables.shared.deviceForIdentifier($0)?.nameOrId() }
        return [
            "Registration: \(Wearables.shared.registrationState)",
            "Devices: \(devices.isEmpty ? "none" : devices.joined(separator: ", "))",
            "Session: \(session.map { "\($0.state)" } ?? "none")",
            "Live video: \(liveCamera == nil ? "off" : "on")",
            "Display: \(display == nil ? "off" : displayReady ? "on" : "starting")",
            "Pending update: \(pendingUpdate.map { "\($0)" } ?? "none")",
            "Last error: \(lastError.isEmpty ? "none" : lastError)",
        ].joined(separator: "\n")
    }
}

/// The shared MetaDisplayView (MetaDisplay.kt) as it arrives in JSON, drawn as Android's metaDisplayContent draws it.
private struct MetaDisplayScreen: Decodable {
    struct Item: Decodable {
        let id: String
        let label: String
        let primary: Bool
    }

    let heading: String
    let body: String
    let footnote: String
    let card: Bool
    let buttons: [Item]

    // Qualified: other modules have a Text and a Button too.
    func content(onPress: @escaping @Sendable (String) -> Void) -> MWDATDisplay.FlexBox {
        MWDATDisplay.FlexBox(direction: .column, spacing: 16) {
            if card { texts.padding(24).background(.card) } else { texts }
            if !buttons.isEmpty {
                MWDATDisplay.ButtonGroup {
                    for item in buttons { button(item, onPress: onPress) }
                }
            }
        }
    }

    private var texts: MWDATDisplay.FlexBox {
        MWDATDisplay.FlexBox(direction: .column, spacing: 8) {
            if !heading.isEmpty { MWDATDisplay.Text(heading, style: .heading) }
            if !body.isEmpty { MWDATDisplay.Text(body, style: .body) }
            if !footnote.isEmpty { MWDATDisplay.Text(footnote, style: .meta, color: .secondary) }
        }
    }

    private func button(_ item: Item, onPress: @escaping @Sendable (String) -> Void) -> MWDATDisplay.Button {
        let id = item.id
        let button = MWDATDisplay.Button(label: item.label, style: item.primary ? .primary : .secondary, onClick: { onPress(id) })
        return item.primary ? button.actionRole(.primary) : button
    }
}

private struct BridgeError: LocalizedError {
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }
}
#endif
