import CoreBluetooth
import CyanBridgeShared
import Foundation
#if canImport(CRPSmartGlasses)
import CRPSmartGlasses

/// MoYoung / W620 glasses through CRPSmartGlasses.framework, the iOS counterpart of Android's
/// MoyoungW620Manager. The SDK scans and connects on its own; the identifier from the shared
/// pairing screen is the CoreBluetooth UUID, which is stable for the same glasses on this phone.
/// The framework is arm64 iPhone-only (ios/scripts/fetch_moyoung_sdk.sh), so simulator builds
/// compile this file empty.
final class MoyoungGlassesBridge: NSObject, SdkGlassesBridge, CRPGlassesManagerDelegate {
    static let shared = MoyoungGlassesBridge()

    private let sdk = CRPSmartGlassesSDK.sharedInstance
    private var listener: SdkGlassesListener?
    private var pendingConnect: SdkResultCallback?
    private var pendingPhoto: SdkPhotoCallback?
    /// START_VIDEO and START_AUDIO: the SDK only answers when the glasses refuse.
    private var pendingRecording: SdkTextCallback?
    /// START_FILE_SYNC, until the glasses report where they serve their files.
    private var pendingFileSync: SdkTextCallback?
    /// START_LIVE_VIDEO, until the glasses report the address of their video.
    private var pendingLiveVideo: SdkTextCallback?
    /// From START_FIRMWARE_WIFI to STOP_FIRMWARE_WIFI: what the glasses report is about their camera firmware.
    private var updatingCamera = false
    /// START_MICROPHONE was asked for; the glasses may answer that they are busy, once ([retriedMicrophone]).
    private var microphoneWanted = false
    private var retriedMicrophone = false
    private var connectedIdentifier = ""
    private var discovery: CRPGlassesDiscovery?

    private override init() {
        super.init()
        sdk.delegate = self
    }

    var deviceClassName: String { "MOYOUNG_W620" }

    func setListener(listener: SdkGlassesListener?) {
        self.listener = listener
    }

    func connect(identifier: String, name: String, completion: SdkResultCallback) {
        pendingConnect?.onResult(success: false, message: "Replaced by a new connection")
        pendingConnect = completion
        sdk.interruptScan()
        var found = false
        sdk.scan(10, progressHandler: { [weak self] discoveries in
            guard let self, !found,
                  let match = discoveries.first(where: { Self.matches($0, identifier: identifier, name: name) })
            else { return }
            found = true
            self.sdk.interruptScan()
            self.discovery = match
            self.connectedIdentifier = match.remotePeripheral.identifier.uuidString
            self.sdk.connect(match)
        }, completionHandler: { [weak self] _, _ in
            guard let self, !found else { return }
            self.finishConnect(success: false, message: "MoYoung glasses not found. Wake them up and retry.")
        })
    }

    func disconnect() {
        sdk.interruptScan()
        sdk.remove()
        discovery = nil
    }

    func requestBattery() {
        sdk.getBattery { [weak self] info in
            DispatchQueue.main.async {
                self?.listener?.onBattery(level: Int32(min(info.lvl, 100)), charging: info.charging)
            }
        }
    }

    func requestMediaCounts() {
        sdk.getFileCount { [weak self] count in
            DispatchQueue.main.async {
                self?.listener?.onMediaCounts(
                    photos: Int32(count.pictureCount),
                    videos: Int32(count.videoCount),
                    audio: Int32(count.audioCount)
                )
            }
        }
    }

    /// The SDK's AI-recognition photo arrives through receiveAirecognitionImageData.
    func captureAiPhoto(completion: SdkPhotoCallback) {
        pendingPhoto?.onResult(data: nil, message: "Replaced by a new photo request")
        pendingPhoto = completion
        sdk.setTakePhoto(takePhoto: CRPTakePhoto(mode: .modeAirecognition, param: Data()))
    }

    func perform(action: String, argument: String, completion: SdkTextCallback) {
        switch action {
        case SdkGlassesActions.shared.CAPTURE_PHOTO:
            sdk.setTakePhoto(takePhoto: CRPTakePhoto(mode: .modeNormal, param: Data()))
            completion.onResult(success: true, value: "")
        case SdkGlassesActions.shared.START_VIDEO:
            startVideo(completion)
        case SdkGlassesActions.shared.STOP_VIDEO:
            sdk.setVideoRecord(video: CRPVideoRecord(action: .stopRecord, config: CRPVideoConfig(fps: 0, maxDuration: 0)))
            // Right away the glasses would still say that they record.
            DispatchQueue.main.asyncAfter(deadline: .now() + 2) { [weak self] in self?.sdk.readRunningStatus() }
            completion.onResult(success: true, value: "")
        case SdkGlassesActions.shared.START_AUDIO:
            startAudio(completion)
        case SdkGlassesActions.shared.STOP_AUDIO:
            sdk.setAudioRecord(ctrl: CRPAudioRecordCtrl(type: .Stop, totalTime: 0))
            DispatchQueue.main.asyncAfter(deadline: .now() + 2) { [weak self] in self?.sdk.readRunningStatus() }
            completion.onResult(success: true, value: "")
        case SdkGlassesActions.shared.SET_WEARING_DETECTION:
            sdk.setWearCheckState(state: CRPVoiceWakeUp(type: argument == "true" ? .TypeOn : .TypeOff))
            readWearingDetection()
            completion.onResult(success: true, value: "")
        case SdkGlassesActions.shared.SYNC_TIME:
            syncTime()
            completion.onResult(success: true, value: "Glasses clock synced")
        case SdkGlassesActions.shared.VERSION:
            sdk.getJLSoftver { [weak self] firmware in
                self?.sdk.getQZSoftver { camera in
                    DispatchQueue.main.async {
                        completion.onResult(success: true, value: "Firmware: \(firmware.ver)\nCamera: \(camera.ver)")
                    }
                }
            }
        case SdkGlassesActions.shared.MEDIA_COUNT:
            sdk.getFileCount { count in
                let total = count.pictureCount + count.videoCount + count.audioCount
                DispatchQueue.main.async { completion.onResult(success: true, value: "\(total)") }
            }
        case SdkGlassesActions.shared.GLASSES_IDENTIFIER:
            completion.onResult(success: !connectedIdentifier.isEmpty, value: connectedIdentifier)
        case SdkGlassesActions.shared.START_FILE_SYNC:
            // argument: the Wi-Fi name and password the glasses open their access point with, one per line.
            let wifi = argument.components(separatedBy: "\n")
            finishFileSync(success: false, value: "Replaced by a new sync")
            pendingFileSync = completion
            sdk.setFileSyncModeEnter(
                wifiCtrl: CRPWifiCtrl(mode: .startAp, ssid: wifi[0], password: wifi.count > 1 ? wifi[1] : "", channel: 0)
            )
        case SdkGlassesActions.shared.STOP_FILE_SYNC:
            finishFileSync(success: false, value: "Stopped")
            sdk.setFileSyncModeExit()
            completion.onResult(success: true, value: "")
        case SdkGlassesActions.shared.START_LIVE_VIDEO:
            let wifi = argument.components(separatedBy: "\n")
            finishLiveVideo(success: false, value: "Replaced by a new live video")
            pendingLiveVideo = completion
            sdk.setLiveStreamEnter(
                wifiCtrl: CRPWifiCtrl(mode: .startAp, ssid: wifi[0], password: wifi.count > 1 ? wifi[1] : "", channel: 0)
            )
        case SdkGlassesActions.shared.STOP_LIVE_VIDEO:
            finishLiveVideo(success: false, value: "Stopped")
            sdk.setLiveStreamExit()
            // Turns their Wi-Fi off, as after a file sync.
            sdk.setFileSyncModeExit()
            completion.onResult(success: true, value: "")
        case SdkGlassesActions.shared.START_MICROPHONE:
            microphoneWanted = true
            retriedMicrophone = false
            sdk.setAudioCtrl(model: CRPAudioCtrl(action: .audioDnsStreamStart))
            completion.onResult(success: true, value: "")
        case SdkGlassesActions.shared.STOP_MICROPHONE:
            microphoneWanted = false
            sdk.setAudioCtrl(model: CRPAudioCtrl(action: .audioDnsStreamStop))
            completion.onResult(success: true, value: "")
        case SdkGlassesActions.shared.BATTERY:
            sdk.getBattery { info in
                DispatchQueue.main.async { completion.onResult(success: true, value: "\(min(info.lvl, 100))") }
            }
        case SdkGlassesActions.shared.BLUETOOTH_ADDRESS:
            let address = discovery?.mac ?? sdk.currentCRPDiscovery?.mac ?? ""
            completion.onResult(success: !address.isEmpty, value: address)
        case SdkGlassesActions.shared.START_FIRMWARE_WIFI:
            let wifi = argument.components(separatedBy: "\n")
            updatingCamera = true
            sdk.setOTAModeEnter(
                wifiCtrl: CRPWifiCtrl(mode: .startAp, ssid: wifi[0], password: wifi.count > 1 ? wifi[1] : "", channel: 0)
            )
            completion.onResult(success: true, value: "")
        case SdkGlassesActions.shared.SEND_CAMERA_FIRMWARE:
            // MoYoung's app also leaves the checksum at 0 for the camera chip.
            let file = argument.components(separatedBy: "\n")
            guard updatingCamera, file.count == 2, let size = UInt32(file[1]) else {
                completion.onResult(success: false, value: "no update is running")
                return
            }
            sdk.sendOTAPackageInfo(otaPackageInfo: CRPOTAPackageInfo(type: .typeFirmware1, path: file[0], crc: 0, size: size))
            completion.onResult(success: true, value: "")
        case SdkGlassesActions.shared.STOP_FIRMWARE_WIFI:
            updatingCamera = false
            // Turns their Wi-Fi off, as after a file sync.
            sdk.setFileSyncModeExit()
            completion.onResult(success: true, value: "")
        case SdkGlassesActions.shared.EXIT_ASSISTANT:
            sdk.exitAIReply()
            completion.onResult(success: true, value: "")
        default:
            completion.onResult(success: false, value: "MoYoung glasses do not support \(action) on iOS")
        }
    }

    /// With the length the glasses have set themselves.
    private func startVideo(_ completion: SdkTextCallback) {
        sdk.getVideoConfig { [weak self] config in
            DispatchQueue.main.async {
                guard let self else { return }
                self.finishRecording(success: false, value: "Replaced by a new recording")
                self.pendingRecording = completion
                self.sdk.setVideoRecord(video: CRPVideoRecord(action: .startRecord, config: config))
                self.expectNoRefusal(completion)
            }
        }
    }

    /// Runs until it is stopped: a total time of 0 is "no limit" in MoYoung's SDK example.
    private func startAudio(_ completion: SdkTextCallback) {
        finishRecording(success: false, value: "Replaced by a new recording")
        pendingRecording = completion
        sdk.setAudioRecord(ctrl: CRPAudioRecordCtrl(type: .Start, totalTime: 0))
        expectNoRefusal(completion)
    }

    private func expectNoRefusal(_ completion: SdkTextCallback) {
        DispatchQueue.main.asyncAfter(deadline: .now() + 2) { [weak self] in
            guard let self, self.pendingRecording === completion else { return }
            self.sdk.readRunningStatus()
            self.finishRecording(success: true, value: "")
        }
    }

    private func readWearingDetection() {
        sdk.getWearCheckState { [weak self] state in
            let enabled = state.type == .TypeOn
            DispatchQueue.main.async {
                self?.listener?.onStatus(key: SdkGlassesStatus.shared.WEARING_DETECTION, value: enabled ? "true" : "false")
            }
        }
    }

    private func finishRecording(success: Bool, value: String) {
        let completion = pendingRecording
        pendingRecording = nil
        completion?.onResult(success: success, value: value)
    }

    private func syncTime() {
        let timezoneMinutes = TimeZone.current.secondsFromGMT() / 60
        sdk.setTime(time: CRPSetTimeInfo(timestamp: UInt32(Date().timeIntervalSince1970), timezone: Int32(timezoneMinutes)))
    }

    private func finishFileSync(success: Bool, value: String) {
        let completion = pendingFileSync
        pendingFileSync = nil
        completion?.onResult(success: success, value: value)
    }

    private func finishLiveVideo(success: Bool, value: String) {
        let completion = pendingLiveVideo
        pendingLiveVideo = nil
        completion?.onResult(success: success, value: value)
    }

    /// The glasses only hear their wake word with this switch on (Android turns it on at every connection too).
    private func turnOnVoiceWakeup() {
        sdk.readVoiceWakeupState { [weak self] state in
            guard state.type != .TypeOn else { return }
            DispatchQueue.main.async { self?.sdk.setVoiceWakeup(state: CRPVoiceWakeUp(type: .TypeOn)) }
        }
    }

    private func reportAssistantSpeech() {
        DispatchQueue.main.async { [weak self] in
            self?.listener?.onStatus(key: SdkGlassesStatus.shared.ASSISTANT_SPEECH, value: "true")
        }
    }

    private func finishConnect(success: Bool, message: String) {
        let completion = pendingConnect
        pendingConnect = nil
        completion?.onResult(success: success, message: message)
    }

    private static func matches(_ discovery: CRPGlassesDiscovery, identifier: String, name: String) -> Bool {
        if !identifier.isEmpty {
            return discovery.remotePeripheral.identifier.uuidString == identifier
        }
        let localName = (discovery.localName ?? "").lowercased()
        if !name.isEmpty { return localName == name.lowercased() }
        return localName.contains("w620") || localName.contains("moyoung") || localName.contains("da echo")
    }

    // MARK: - CRPGlassesManagerDelegate (main thread is not guaranteed)

    func didGlassesState(_ state: CRPGlassesState) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            switch state {
            case .connected, .syncSuccess:
                // The SDK reconnects its last glasses by itself, without connect(): after an app start, for example.
                if let current = self.sdk.currentCRPDiscovery {
                    self.connectedIdentifier = current.remotePeripheral.identifier.uuidString
                }
                self.syncTime()
                self.sdk.readRunningStatus()
                self.readWearingDetection()
                self.turnOnVoiceWakeup()
                self.listener?.onConnectionChanged(state: SdkConnectionState.shared.CONNECTED, label: "MoYoung / W620 connected")
                self.finishConnect(success: true, message: self.connectedIdentifier)
            case .connecting, .syncing:
                self.listener?.onConnectionChanged(state: SdkConnectionState.shared.CONNECTING, label: "Connecting to MoYoung / W620")
            case .unbind, .disconnected, .disconnecting, .syncError:
                self.microphoneWanted = false
                self.finishLiveVideo(success: false, value: "disconnected")
                self.listener?.onConnectionChanged(state: SdkConnectionState.shared.DISCONNECTED, label: "MoYoung / W620 disconnected")
                if state == .syncError { self.finishConnect(success: false, message: "MoYoung connection failed") }
            @unknown default:
                break
            }
        }
    }

    func didGlassesBluetoothState(_ state: CRPGlassesBluetoothState) {}

    func receiveOTA(state: CRPOTAState) {
        let text: String
        switch state.type {
        case .stateProgress: text = "progress \(state.progress)"
        case .stateSuccess: text = "installed"
        case .stateFail: text = "failed \(state.msg)"
        default: return
        }
        DispatchQueue.main.async { [weak self] in self?.reportCameraFirmware(text) }
    }

    /// In the words of the shared MoyoungCameraEvent.parse. Main thread.
    private func reportCameraFirmware(_ text: String) {
        guard updatingCamera else { return }
        listener?.onStatus(key: SdkGlassesStatus.shared.CAMERA_FIRMWARE, value: text)
    }

    func receiveAudioState(_ state: CRPAudioCtrl) {
        if state.action == .audioStart { reportAssistantSpeech() }
    }

    /// What the user says to the glasses' own assistant. The phone answers instead, from the plain microphone.
    func receiveAudioData(frameIndex: Int, data: Data) {
        reportAssistantSpeech()
    }

    /// The SDK calls the plain microphone "translation".
    func receiveTranslateAudioData(frameIndex: Int, data: Data) {
        DispatchQueue.main.async { [weak self] in
            guard let self, self.microphoneWanted else { return }
            self.listener?.onMicrophoneAudio(data: data)
        }
    }

    func receiveActionResult(actionResult: CRPActionResult) {}

    func receiveFileBaseUrl(fileUrlBase: CRPFileUrlBase) {
        let url = fileUrlBase.urlBase
        // The same callback carries the live video address.
        DispatchQueue.main.async { [weak self] in
            self?.reportCameraFirmware("address \(url)")
            if url.hasPrefix("http") {
                self?.finishFileSync(success: true, value: url)
            } else {
                self?.finishLiveVideo(success: true, value: url)
            }
        }
    }

    func receiveAirecognitionImageData(data: Data) {
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            if let completion = self.pendingPhoto {
                self.pendingPhoto = nil
                completion.onResult(data: data, message: "")
            } else {
                // The glasses' own AI-photo gesture.
                self.listener?.onAiImage(data: data)
            }
        }
    }

    func receiveACKError(errorCode: CRPACKError) {
        guard errorCode == .LowBattery || errorCode == .TaskConflict else { return }
        let reason = errorCode == .LowBattery ? "low battery" : "busy"
        DispatchQueue.main.async { [weak self] in
            guard let self else { return }
            self.reportCameraFirmware("refused \(reason)")
            self.finishFileSync(success: false, value: reason)
            self.finishLiveVideo(success: false, value: reason)
            if errorCode == .TaskConflict, self.microphoneWanted, !self.retriedMicrophone {
                // A stream that was never closed; MoYoung's app closes and opens it again too.
                self.retriedMicrophone = true
                self.sdk.setAudioCtrl(model: CRPAudioCtrl(action: .audioDnsStreamStop))
                self.sdk.setAudioCtrl(model: CRPAudioCtrl(action: .audioDnsStreamStart))
            }
            self.finishRecording(success: false, value: reason)
            let photo = self.pendingPhoto
            self.pendingPhoto = nil
            photo?.onResult(data: nil, message: reason)
        }
    }

    func receiveRunningStatus(status: CRPRunningStatus) {
        let video = status.videoRecording
        let audio = status.audioRecording
        DispatchQueue.main.async { [weak self] in
            self?.listener?.onStatus(key: SdkGlassesStatus.shared.VIDEO_RECORDING, value: video ? "true" : "false")
            self?.listener?.onStatus(key: SdkGlassesStatus.shared.AUDIO_RECORDING, value: audio ? "true" : "false")
        }
    }
}
#endif
