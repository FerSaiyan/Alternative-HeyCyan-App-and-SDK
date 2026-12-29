import CyanBridgeShared
import Foundation
import UIKit
#if canImport(MWDATCore)
import MWDATCamera
import MWDATCore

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

    /// How the current session failed (the shared MetaSessionRecovery name and the text for the user).
    private var sessionFailure: (name: String, text: String)?
    private var sessionGeneration = 0
    /// The session reported .stopped; its reason may still arrive (MetaSessionRecovery.STOP_REASON_WAIT_MS).
    private var sessionEnding = false
    private var stopRequested = false
    private var sessionStartedAt: Date?
    private var retriesDone = 0
    private var retryTask: Task<Void, Never>?
    /// The glasses went away while CyanBridge used them: a new session opens when their link is back.
    private var waitingForGlasses = false
    private let deviceTokens = ListenerTokenBag()

    /// Gemini Live's camera video (Android GeminiLiveVisionController.startMetaLiveFrames): while it is open,
    /// captureAiPhoto answers with its latest frame instead of taking a photo.
    private var liveCamera: MWDATCamera.Camera?
    private let liveTokens = ListenerTokenBag()
    private let frameLock = NSLock()
    private var latestFrame: VideoFrame?
    private var latestFrameAt = Date.distantPast

    /// The update Meta asked for (firmware or the glasses app), opened by META_OPEN_UPDATE.
    private enum GlassesUpdate { case firmware, glassesApp }
    /// Kept until the glasses work again: opening Meta AI's page does not mean the update was installed.
    private var pendingUpdate: GlassesUpdate?
    /// Meta AI's update page was opened; the glasses are tried again when the user is back.
    private var updateOpened = false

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
                await shared.registrationFailed(error)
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
        stopRequested = true
        waitingForGlasses = false
        if let retry = retryTask {
            retry.cancel()
            retryTask = nil
            listener?.onConnectionChanged(state: SdkConnectionState.shared.DISCONNECTED, label: "Meta glasses disconnected")
            finishConnect(success: false, message: "The Meta glasses were disconnected")
        }
        closeLiveVideo()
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
        case SdkGlassesActions.shared.META_OPEN_UPDATE:
            openGlassesUpdate(argument: argument, completion: completion)
        default:
            completion.onResult(success: false, value: "Meta glasses do not support \(action) on iOS")
        }
    }

    // MARK: - Registration and devices

    private func startObserving() {
        guard !observing else { return }
        observing = true
        // Back from Meta AI's update page: DAT has no "update finished" signal, so a new session tells.
        NotificationCenter.default.addObserver(forName: UIApplication.didBecomeActiveNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor in
                guard let self, self.updateOpened else { return }
                self.updateOpened = false
                if self.listener != nil, Wearables.shared.registrationState == .registered { self.startSession() }
            }
        }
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
            } catch {
                await self.registrationFailed(error)
            }
        }
    }

    /// The reason in the words the shared pairing issue knows. Except for a refusal, DAT may still report .registered
    /// after an error, so the error waits a moment (MetaRegistrationFailure.SETTLE_MS, as on Android).
    @MainActor
    private func registrationFailed(_ error: Error) async {
        guard let reason = error as? RegistrationError else { return report(error: error.localizedDescription) }
        let failure: MetaRegistrationFailure
        switch reason {
        case .alreadyRegistered:
            return
        case .metaAINotInstalled:
            listener?.onStatus(key: SdkGlassesStatus.shared.META_AI_INSTALLED, value: "false")
            return report(error: reason.localizedDescription)
        case .networkUnavailable:
            failure = .noInternet
        case .unauthorized:
            // DAT 1.1: refused without opening Meta AI (no Meta access yet, Developer Mode off).
            failure = .refused
        case .unknown:
            failure = .unspecified
        default:
            return report(error: reason.localizedDescription)
        }
        if failure.maySettle {
            for _ in 0..<20 {
                try? await Task.sleep(nanoseconds: 500_000_000)
                if Wearables.shared.registrationState == .registered { return }
            }
        }
        guard Wearables.shared.registrationState != .registered else { return }
        report(error: failure.text)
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
        let known = devices.compactMap { Wearables.shared.deviceForIdentifier($0) }
        let name = (known.first { $0.linkState == .connected } ?? known.first)?.nameOrId() ?? ""
        deviceTokens.clear()
        for device in known {
            device.addLinkStateListener { [weak self] state in
                guard state == .connected else { return }
                Task { @MainActor in self?.onGlassesBack() }
            }.store(in: deviceTokens)
        }
        if known.contains(where: { $0.linkState == .connected }) { onGlassesBack() }
        listener?.onStatus(key: SdkGlassesStatus.shared.META_DEVICE_COUNT, value: String(devices.count))
        listener?.onStatus(key: SdkGlassesStatus.shared.META_DEVICE_NAME, value: name)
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

    /// The link of glasses that went away is up again.
    private func onGlassesBack() {
        guard waitingForGlasses, listener != nil, Wearables.shared.registrationState == .registered else { return }
        startSession()
    }

    // MARK: - Device session

    /// Of several pairs, the one being worn; otherwise DAT picks the first connected one.
    private func newDeviceSession() throws -> DeviceSession {
        let identifiers = Wearables.shared.devices
        let worn = identifiers.first { identifier in
            guard let device = Wearables.shared.deviceForIdentifier(identifier) else { return false }
            return device.linkState == .connected && device.donState == .donned
        }
        if identifiers.count > 1, let worn {
            return try Wearables.shared.createSession(deviceSelector: SpecificDeviceSelector(device: worn))
        }
        return try Wearables.shared.createSession(deviceSelector: AutoDeviceSelector(wearables: Wearables.shared))
    }

    /// Glasses are linked, but folded or not on the wearer's head: their camera does not start.
    private var glassesNotWorn: Bool {
        let connected = Wearables.shared.devices
            .compactMap { Wearables.shared.deviceForIdentifier($0) }
            .filter { $0.linkState == .connected }
        return !connected.isEmpty && connected.allSatisfy { $0.donState == .doffed || $0.hingeState == .closed }
    }

    private func startSession(isRetry: Bool = false) {
        guard session == nil, retryTask == nil else { return }
        if !isRetry {
            retriesDone = 0
            if !lastError.isEmpty { report(error: "") }
        }
        waitingForGlasses = false
        stopRequested = false
        sessionFailure = nil
        sessionStartedAt = nil
        sessionGeneration += 1
        let generation = sessionGeneration
        do {
            let newSession = try newDeviceSession()
            session = newSession
            newSession.statePublisher.listen { [weak self] state in
                Task { @MainActor in
                    guard let self, self.sessionGeneration == generation else { return }
                    self.onSessionState(state)
                }
            }.store(in: sessionTokens)
            newSession.errorPublisher.listen { [weak self] error in
                Task { @MainActor in
                    guard let self, self.sessionGeneration == generation else { return }
                    self.onSessionError(error)
                }
            }.store(in: sessionTokens)
            listener?.onConnectionChanged(state: SdkConnectionState.shared.CONNECTING, label: "Connecting to Meta glasses")
            try newSession.start()
        } catch {
            if let reason = error as? DeviceSessionError {
                onSessionError(reason)
            } else {
                sessionFailure = ("", error.localizedDescription)
            }
            sessionEnded()
        }
    }

    private func onSessionState(_ state: DeviceSessionState) {
        switch state {
        case .started:
            sessionStartedAt = Date()
            pendingUpdate = nil
            if !lastError.isEmpty { report(error: "") }
            listener?.onConnectionChanged(state: SdkConnectionState.shared.CONNECTED, label: "Meta glasses connected")
            finishConnect(success: true, message: deviceClassName)
        case .stopped:
            guard session != nil, !sessionEnding else { return }
            closeLiveVideo()
            camera = nil
            if stopRequested || sessionFailure != nil { return sessionEnded() }
            // DAT reports .stopped just before the error that explains it.
            sessionEnding = true
            let generation = sessionGeneration
            Task { @MainActor in
                try? await Task.sleep(nanoseconds: UInt64(MetaSessionRecovery.shared.STOP_REASON_WAIT_MS) * 1_000_000)
                if self.sessionGeneration == generation, self.sessionEnding { self.sessionEnded() }
            }
        default:
            break
        }
    }

    /// The session is over: a new one after a failure that can pass by itself, otherwise the reason is shown.
    private func sessionEnded() {
        sessionEnding = false
        sessionTokens.clear()
        session = nil
        camera = nil
        let failure = sessionFailure
        // A session that ran for a while starts counting its retries again.
        if let startedAt = sessionStartedAt, Date().timeIntervalSince(startedAt) > 30 { retriesDone = 0 }
        let registered = Wearables.shared.registrationState == .registered
        if !stopRequested, registered, let failure,
           let delay = MetaSessionRecovery.shared.retryDelayMs(errorName: failure.name, retriesDone: Int32(retriesDone)) {
            retriesDone += 1
            NSLog("[CyanBridge] Meta session failed (\(failure.name)); retry \(retriesDone) with a new session")
            listener?.onConnectionChanged(state: SdkConnectionState.shared.CONNECTING, label: "Reconnecting to Meta glasses")
            retryTask = Task { @MainActor in
                try? await Task.sleep(nanoseconds: UInt64(delay.int64Value) * 1_000_000)
                let deadline = Date().addingTimeInterval(Double(MetaSessionRecovery.shared.LINK_WAIT_MS) / 1000)
                while !Task.isCancelled, Date() < deadline, !self.glassesConnected {
                    try? await Task.sleep(nanoseconds: 250_000_000)
                }
                // disconnect() already answered the caller.
                guard !Task.isCancelled else { return }
                self.retryTask = nil
                // Other glasses were chosen meanwhile.
                guard self.listener != nil else { return self.finishConnect(success: false, message: "Other glasses were chosen") }
                self.startSession(isRetry: true)
            }
            return
        }
        waitingForGlasses = !stopRequested && registered && !glassesConnected
        let message = failure?.text ?? (glassesNotWorn ? MetaPairingIssueKt.META_NOT_WORN_ERROR : "The Meta glasses session stopped")
        // Other failures were reported when they arrived.
        if !stopRequested, let failure, MetaSessionRecovery.shared.isTemporary(errorName: failure.name) {
            report(error: failure.text)
        }
        listener?.onConnectionChanged(state: SdkConnectionState.shared.DISCONNECTED, label: "Meta glasses disconnected")
        finishConnect(success: false, message: message)
    }

    private var glassesConnected: Bool {
        Wearables.shared.devices.contains { Wearables.shared.deviceForIdentifier($0)?.linkState == .connected }
    }

    private func ensureStartedSession() async throws {
        guard Wearables.shared.registrationState == .registered else {
            throw BridgeError("Register CyanBridge in the Meta panel first")
        }
        while sessionEnding { try await Task.sleep(nanoseconds: 100_000_000) }
        if session == nil { startSession() }
        let deadline = Date().addingTimeInterval(20)
        while Date() < deadline {
            if session?.state == .started { return }
            // Ended with no retry planned: say why now instead of waiting for the deadline.
            if session == nil, retryTask == nil { break }
            try await Task.sleep(nanoseconds: 250_000_000)
        }
        throw BridgeError(
            sessionFailure?.text ?? (glassesNotWorn ? MetaPairingIssueKt.META_NOT_WORN_ERROR : "The Meta glasses are not connected")
        )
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

    // MARK: - Updates

    private func onSessionError(_ error: DeviceSessionError) {
        switch error {
        case .datAppOnTheGlassesUpdateRequired:
            pendingUpdate = .glassesApp
            sessionFailed("DAT_APP_ON_THE_GLASSES_UPDATE_REQUIRED", "dat_app_on_the_glasses_update_required: the glasses app needs an update in Meta AI")
        case .deviceNotWorn:
            sessionFailed("DEVICE_NOT_WORN", MetaPairingIssueKt.META_NOT_WORN_ERROR)
        case .notRegistered:
            sessionFailed("NOT_REGISTERED", MetaPairingIssueKt.META_REGISTRATION_LOST_ERROR)
        case .noEligibleDevice where glassesNotWorn:
            sessionFailed("DEVICE_NOT_WORN", MetaPairingIssueKt.META_NOT_WORN_ERROR)
        case .unexpectedError:
            sessionFailed("UNEXPECTED_ERROR", error.localizedDescription)
        case .dwaUnavailable:
            sessionFailed("DWA_UNAVAILABLE", error.localizedDescription)
        case .dwaOutOfStuRange:
            // Only advice to update the app; the session goes on.
            NSLog("[CyanBridge] Meta session: \(error.localizedDescription)")
        default:
            sessionFailed("", error.localizedDescription)
        }
    }

    private func sessionFailed(_ name: String, _ text: String) {
        sessionFailure = (name, text)
        // Failures that are retried are shown only once the retries are used up.
        if !MetaSessionRecovery.shared.isTemporary(errorName: name) { report(error: text) }
    }

    /// Meta AI's update page: the glasses' app on request, otherwise what the glasses asked for. Without either, "Try
    /// again" opens a new session.
    private func openGlassesUpdate(argument: String, completion: SdkTextCallback) {
        let update: GlassesUpdate
        if argument == SdkGlassesActions.shared.META_UPDATE_GLASSES_APP {
            update = .glassesApp
        } else if let pendingUpdate, lastError.contains("update_required") {
            update = pendingUpdate
        } else {
            startSession()
            return completion.onResult(success: true, value: "")
        }
        Task { @MainActor in
            do {
                self.updateOpened = true
                switch update {
                case .firmware: try await Wearables.shared.openFirmwareUpdate()
                case .glassesApp: try await Wearables.shared.openDATGlassesAppUpdate()
                }
                completion.onResult(success: true, value: "")
            } catch {
                self.updateOpened = false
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
        let devices = Wearables.shared.devices.compactMap { Wearables.shared.deviceForIdentifier($0) }.map { device in
            "\(device.nameOrId()) (link \(device.linkState), worn \(device.donState), hinge \(device.hingeState), " +
                "battery \(device.batteryLevel.map { "\($0)%" } ?? "unknown"), \(device.compatibility()))"
        }
        return [
            "Registration: \(Wearables.shared.registrationState)",
            "Devices: \(devices.isEmpty ? "none" : devices.joined(separator: ", "))",
            "Session: \(session.map { "\($0.state)" } ?? "none")",
            "Session retries: \(retriesDone), waiting for glasses: \(waitingForGlasses)",
            "Live video: \(liveCamera == nil ? "off" : "on")",
            "Pending update: \(pendingUpdate.map { "\($0)" } ?? "none")",
            "Last error: \(lastError.isEmpty ? "none" : lastError)",
        ].joined(separator: "\n")
    }
}

private struct BridgeError: LocalizedError {
    let message: String
    init(_ message: String) { self.message = message }
    var errorDescription: String? { message }
}
#endif
