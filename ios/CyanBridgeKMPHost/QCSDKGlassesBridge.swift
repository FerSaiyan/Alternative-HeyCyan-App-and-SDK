import AVFoundation
import CoreBluetooth
import CyanBridgeShared
import Foundation
#if canImport(QCSDK)
import QCSDK
#endif

/// Registers the vendor SDK bridge before the shared Compose controller starts.
enum VendorGlassesSetup {
    static func register() {
        #if canImport(QCSDK)
        VendorGlassesRegistry.shared.bridge = QCSDKGlassesBridge.shared
        #endif
    }
}

#if canImport(QCSDK)
/// QCSDK.framework implementation of the shared `VendorGlassesBridge`.
/// QCSDK ships only an arm64 device slice, so simulator builds skip this file's body.
final class QCSDKGlassesBridge: NSObject, VendorGlassesBridge, QCSDKManagerDelegate {
    static let shared = QCSDKGlassesBridge()

    private var eventListener: VendorGlassesEventListener?
    private weak var attachedPeripheral: CBPeripheral?

    private override init() {
        super.init()
        QCSDKManager.shareInstance().delegate = self
    }

    var serviceUuids: [String] { [QCSDKSERVERUUID1, QCSDKSERVERUUID2] }

    func attach(peripheral: CBPeripheral, completion: VendorResultCallback) {
        let manager = QCSDKManager.shareInstance()
        manager.delegate = self
        manager.remove(peripheral)
        attachedPeripheral = peripheral
        manager.add(peripheral) { [weak self] success in
            if success, let delegate = peripheral.delegate as? NSObject {
                // QCSDK owns the peripheral delegate; tap its notifications without replacing it.
                PeripheralNotifyTap.install(on: delegate, handler: { characteristic in
                    guard characteristic.uuid == Self.serialNotify, let value = characteristic.value else { return }
                    self?.eventListener?.onRawNotify(data: value)
                }, frameHandler: { characteristic, frame in
                    // Whole frames (the hotspot announcement can span several notifies on a small link).
                    guard characteristic.uuid == Self.serialNotify, Self.isAppFrame(frame) else { return }
                    self?.eventListener?.onSerialFrame(data: frame)
                })
            }
            completion.onResult(success: success)
        }
    }

    func detach(peripheral: CBPeripheral) {
        QCSDKManager.shareInstance().remove(peripheral)
    }

    func setEventListener(listener: VendorGlassesEventListener?) {
        eventListener = listener
    }

    func setDeviceMode(mode: Int32, completion: VendorModeCallback) {
        guard let deviceMode = QCOperatorDeviceMode(rawValue: Int(mode)) else {
            completion.onResult(success: false, currentMode: 0)
            return
        }
        QCSDKCmdCreator.setDeviceMode(deviceMode, success: {
            completion.onResult(success: true, currentMode: mode)
        }, fail: { currentMode in
            completion.onResult(success: false, currentMode: Int32(currentMode))
        })
    }

    func requestBattery(completion: VendorBatteryCallback) {
        QCSDKCmdCreator.getDeviceBattery({ level, charging in
            completion.onResult(success: true, level: Int32(level), charging: charging)
        }, fail: {
            completion.onResult(success: false, level: 0, charging: false)
        })
    }

    func requestVersion(completion: VendorVersionCallback) {
        // QCSDK's header names the hardware version first, but it passes the strings in the order the glasses send them:
        // firmware, hardware, Wi-Fi firmware, Wi-Fi hardware (Android SDK DeviceInfoResponse).
        QCSDKCmdCreator.getDeviceVersionInfoSuccess({ firmware, hardware, wifiFirmware, wifiHardware in
            completion.onResult(
                success: true,
                hardware: hardware,
                firmware: firmware,
                wifiHardware: wifiHardware,
                wifiFirmware: wifiFirmware
            )
        }, fail: {
            completion.onResult(success: false, hardware: "", firmware: "", wifiHardware: "", wifiFirmware: "")
        })
    }

    func requestMediaCounts(completion: VendorMediaCountsCallback) {
        QCSDKCmdCreator.getDeviceMedia({ photos, videos, audio, _ in
            completion.onResult(success: true, photos: Int32(photos), videos: Int32(videos), audio: Int32(audio))
        }, fail: {
            completion.onResult(success: false, photos: 0, videos: 0, audio: 0)
        })
    }

    func syncTime(completion: VendorResultCallback) {
        QCSDKCmdCreator.setupDeviceDateTime { success, _ in
            completion.onResult(success: success)
        }
    }

    func openClassicBluetooth(completion: VendorResultCallback) {
        QCSDKCmdCreator.setBTStatus(true) { success, _ in
            completion.onResult(success: success)
        }
    }

    func openWifi(mode: Int32, completion: VendorWifiCallback) {
        guard let deviceMode = QCOperatorDeviceMode(rawValue: Int(mode)) else {
            completion.onResult(success: false, ssid: "", passphrase: "", currentMode: 0)
            return
        }
        QCSDKCmdCreator.openWifi(with: deviceMode, success: { ssid, passphrase in
            completion.onResult(success: true, ssid: ssid, passphrase: passphrase, currentMode: mode)
        }, fail: { currentMode in
            completion.onResult(success: false, ssid: "", passphrase: "", currentMode: Int32(currentMode))
        })
    }

    func requestWifiIp(completion: VendorTextCallback) {
        QCSDKCmdCreator.getDeviceWifiIPSuccess({ ip in
            let value = ip ?? ""
            completion.onResult(success: !value.isEmpty, value: value)
        }, failed: {
            completion.onResult(success: false, value: "")
        })
    }

    func requestClassicMac(completion: VendorTextCallback) {
        QCSDKCmdCreator.getDeviceMacAddressSuccess({ mac in
            let value = mac ?? ""
            completion.onResult(success: !value.isEmpty, value: value)
        }, fail: {
            completion.onResult(success: false, value: "")
        })
    }

    func requestVolume(completion: VendorVolumeCallback) {
        QCSDKCmdCreator.getVolumeWithFinished { success, _, result in
            guard success, let info = result as? QCVolumeInfoModel else {
                completion.onResult(success: false, musicCurrent: 0, musicMax: 0, callCurrent: 0, callMax: 0, systemCurrent: 0, systemMax: 0)
                return
            }
            completion.onResult(
                success: true,
                musicCurrent: Int32(info.musicCurrent),
                musicMax: Int32(info.musicMax),
                callCurrent: Int32(info.callCurrent),
                callMax: Int32(info.callMax),
                systemCurrent: Int32(info.systemCurrent),
                systemMax: Int32(info.systemMax)
            )
        }
    }

    func requestWearingDetection(completion: VendorToggleCallback) {
        QCSDKCmdCreator.getWearingDetection { success, _, result in
            guard success, let enabled = Self.boolValue(result) else {
                completion.onResult(success: false, enabled: false)
                return
            }
            completion.onResult(success: true, enabled: enabled)
        }
    }

    func setWearingDetection(enabled: Bool, completion: VendorResultCallback) {
        QCSDKCmdCreator.setWearingDetection(enabled) { success, _, _ in
            completion.onResult(success: success)
        }
    }

    func requestVideoSettings(completion: VendorRecordingSettingsCallback) {
        QCSDKCmdCreator.getVideoInfoSuccess({ angle, duration in
            completion.onResult(success: true, angle: Int32(angle), durationSeconds: Int32(duration))
        }, fail: {
            completion.onResult(success: false, angle: 0, durationSeconds: 0)
        })
    }

    func setVideoSettings(angle: Int32, durationSeconds: Int32, completion: VendorResultCallback) {
        QCSDKCmdCreator.setVideoInfo(Int(angle), duration: Int(durationSeconds), success: {
            completion.onResult(success: true)
        }, fail: {
            completion.onResult(success: false)
        })
    }

    func requestAudioSettings(completion: VendorRecordingSettingsCallback) {
        QCSDKCmdCreator.getAudioInfoSuccess({ angle, duration in
            completion.onResult(success: true, angle: Int32(angle), durationSeconds: Int32(duration))
        }, fail: {
            completion.onResult(success: false, angle: 0, durationSeconds: 0)
        })
    }

    func setAudioSettings(angle: Int32, durationSeconds: Int32, completion: VendorResultCallback) {
        QCSDKCmdCreator.setAudioInfo(Int(angle), duration: Int(durationSeconds), success: {
            completion.onResult(success: true)
        }, fail: {
            completion.onResult(success: false)
        })
    }

    // No media delete here on purpose: QCSDK's per-file delete drops the file name, and the glasses then erase everything.

    func setVoiceWakeup(enabled: Bool, completion: VendorResultCallback) {
        QCSDKCmdCreator.setVoiceWakeup(enabled) { success, _, _ in
            completion.onResult(success: success)
        }
    }

    /// Android's LargeDataHandler.glassesControl, which QCSDK for iOS does not expose: frame the
    /// payload as [0xBC, 0x41, length LE16, CRC16-Modbus LE16, payload] and write it to the
    /// glasses' serial-port characteristic (the AI-photo quality command needs it).
    func sendGlassesControl(payload: Data, completion: VendorResultCallback) {
        writeSerialFrame(command: 0x41, payload: payload) { completion.onResult(success: $0) }
    }

    /// A complete serial frame built by the app (activation, live-video heartbeat).
    func sendSerialFrame(frame: Data, completion: VendorResultCallback) {
        enqueueSerialFrame(Data(frame)) { completion.onResult(success: $0) }
    }

    /// Android's LargeDataHandler.syncPictureThumbnails(index): big-data 0xFD with [01, index LE16].
    func requestThumbnailPacket(index: Int32, completion: VendorResultCallback) {
        let payload = Data([0x01, UInt8(index & 0xFF), UInt8((index >> 8) & 0xFF)])
        writeSerialFrame(command: 0xFD, payload: payload) { completion.onResult(success: $0) }
    }

    /// While active, whole 0xFD frames go to the app (its own thumbnail download) instead of QCSDK.
    func setThumbnailCapture(active: Bool) {
        PeripheralNotifyTap.thumbnailSink = active ? { [weak self] frame in
            self?.eventListener?.onThumbnailFrame(data: frame)
        } : nil
    }

    /// [0xBC, command, length LE16, CRC16-Modbus LE16, payload] written to the serial-port characteristic.
    private func writeSerialFrame(command: UInt8, payload: Data, done: @escaping (Bool) -> Void) {
        var packet = Data([0xBC, command])
        packet.append(Self.littleEndian(UInt16(payload.count)))
        packet.append(Self.littleEndian(Self.crc16Modbus(payload)))
        packet.append(payload)
        enqueueSerialFrame(packet, done: done)
    }

    /// Frames waiting to be written; the first one is on its way. Main thread only.
    private var outgoing: [(frame: Data, done: (Bool) -> Void)] = []
    private var outgoingOffset = 0
    private var outgoingDeadline = Date.distantPast

    private func enqueueSerialFrame(_ frame: Data, done: @escaping (Bool) -> Void) {
        outgoing.append((frame, done))
        guard outgoing.count == 1 else { return }
        startNextFrame()
        drainOutgoing()
    }

    private func startNextFrame() {
        outgoingOffset = 0
        outgoingDeadline = Date().addingTimeInterval(3)
    }

    /// Cuts each frame to the link's write size (the activation ticket is 274 bytes). The glasses join the pieces by the
    /// length in the header, so one frame is finished before the next starts.
    private func drainOutgoing() {
        while let next = outgoing.first {
            guard let target = serialWriteTarget(), Date() < outgoingDeadline else {
                finishFrame(false)
                continue
            }
            let (peripheral, characteristic) = target
            let type: CBCharacteristicWriteType =
                characteristic.properties.contains(.writeWithoutResponse) ? .withoutResponse : .withResponse
            // iOS drops writes without response while its queue is full. Not asked for the first piece: the flag can be
            // false on a new link until something was written.
            if outgoingOffset > 0, type == .withoutResponse, !peripheral.canSendWriteWithoutResponse {
                DispatchQueue.main.asyncAfter(deadline: .now() + 0.01) { [weak self] in self?.drainOutgoing() }
                return
            }
            let end = min(next.frame.count, outgoingOffset + max(20, peripheral.maximumWriteValueLength(for: type)))
            peripheral.writeValue(next.frame.subdata(in: outgoingOffset..<end), for: characteristic, type: type)
            outgoingOffset = end
            if end == next.frame.count { finishFrame(true) }
        }
    }

    private func finishFrame(_ written: Bool) {
        let finished = outgoing.removeFirst()
        startNextFrame()
        finished.done(written)
    }

    private func serialWriteTarget() -> (CBPeripheral, CBCharacteristic)? {
        let service = CBUUID(string: "DE5BF728-D711-4E47-AF26-65E3012A5DC7")
        let write = CBUUID(string: "DE5BF72A-D711-4E47-AF26-65E3012A5DC7")
        guard let peripheral = attachedPeripheral,
              let characteristic = peripheral.services?.first(where: { $0.uuid == service })?
                  .characteristics?.first(where: { $0.uuid == write })
        else { return nil }
        return (peripheral, characteristic)
    }

    private static let serialNotify = CBUUID(string: "DE5BF729-D711-4E47-AF26-65E3012A5DC7")

    /// Serial frames the app reads ([0xBC, cmd, ...]: the 0x41 hotspot announcement, 0x73 device notifies). The bulk
    /// AI-photo blocks (0xFD) and the microphone stream (0x59, 50 frames a second) stay in Swift.
    private static func isAppFrame(_ frame: Data) -> Bool {
        guard frame.count >= 6, frame[frame.startIndex] == 0xBC else { return false }
        let command = frame[frame.startIndex + 1]
        return command != 0xFD && command != 0x59
    }

    private static func littleEndian(_ value: UInt16) -> Data { Data([UInt8(value & 0xFF), UInt8(value >> 8)]) }

    private static func crc16Modbus(_ data: Data) -> UInt16 {
        var crc: UInt16 = 0xFFFF
        for byte in data {
            crc ^= UInt16(byte)
            for _ in 0..<8 { crc = (crc & 1) != 0 ? (crc >> 1) ^ 0xA001 : crc >> 1 }
        }
        return crc
    }

    func requestThumbnail(pocket: Int32, completion: VendorThumbnailCallback) {
        QCSDKCmdCreator.getThumbnail(Int(pocket), success: { data, width, height in
            completion.onResult(success: true, data: data, width: Int32(width), height: Int32(height))
        }, fail: {
            completion.onResult(success: false, data: nil, width: 0, height: 0)
        })
    }

    /// The glasses' microphone over Bluetooth data (QC speech-recognition mode 7, Android's HeyCyanMicCapture):
    /// Opus on big-data 0x59 frames, decoded to 16 kHz PCM for the app, with the voice heartbeat every 3 s.
    func startVoiceStream(completion: VendorResultCallback) {
        GlassesVoiceStream.shared.start { [weak self] pcm in self?.eventListener?.onVoicePcm(data: pcm) }
        QCSDKCmdCreator.setDeviceMode(.speechRecognition, success: {
            CyanBridgeTimeline.shared.info(message: "Voice stream: speech-recognition mode accepted")
            // A heartbeat right away, not only after 3 s: a late first one let the stream stall (2026-11-29).
            QCSDKCmdCreator.sendVoiceHeartbeat { _, _ in }
            completion.onResult(success: true)
        }, fail: { currentMode in
            CyanBridgeTimeline.shared.warn(message: "Voice stream: speech-recognition mode refused (glasses mode \(currentMode))")
            GlassesVoiceStream.shared.stop()
            completion.onResult(success: false)
        })
    }

    /// The stream "Hey Cyan" opened by itself (their AI voice mode is speech-recognition mode 7): decode it without
    /// changing the glasses' mode, so they do not beep a second time.
    func listenVoiceStream(completion: VendorResultCallback) {
        GlassesVoiceStream.shared.start { [weak self] pcm in self?.eventListener?.onVoicePcm(data: pcm) }
        CyanBridgeTimeline.shared.info(message: "Voice stream: listening to the wake word's stream (no mode change)")
        completion.onResult(success: true)
    }

    func stopVoiceStream(completion: VendorResultCallback) {
        GlassesVoiceStream.shared.stop()
        QCSDKCmdCreator.setDeviceMode(.speechRecognitionStop, success: {
            completion.onResult(success: true)
        }, fail: { _ in
            completion.onResult(success: false)
        })
    }

    func setAiSpeakMode(mode: Int32, completion: VendorResultCallback) {
        guard let speakMode = QGAISpeakMode(rawValue: Int(mode)) else {
            completion.onResult(success: false)
            return
        }
        QCSDKCmdCreator.setAISpeekModel(speakMode) { success, _ in
            completion.onResult(success: success)
        }
    }

    // MARK: Bluetooth firmware update (HeyCyanBluetoothUpdate decides the order)

    // QCSDK's documented update calls, by their Objective-C selectors: Swift shortens these names on import
    // (switchToDFU:, sendFilePacketData:…), and a wrong guess must not become another call.
    private typealias DfuDone = @convention(block) (NSError?) -> Void
    private typealias DfuBlockDone = @convention(block) (UInt, NSError?) -> Void
    private typealias DfuSimpleCall = @convention(c) (AnyClass, Selector, @escaping DfuDone) -> Void
    private typealias DfuDataCall = @convention(c) (AnyClass, Selector, NSData?, @escaping DfuDone) -> Void
    private typealias DfuInitCall = @convention(c) (AnyClass, Selector, UInt32, UInt32, UInt16, UInt16, @escaping DfuDone) -> Void
    private typealias DfuBlockCall = @convention(c) (AnyClass, Selector, NSData, UInt, @escaping DfuBlockDone) -> Void

    private static func dfuCall(_ name: String, _ completion: VendorDfuCallback) -> (Selector, IMP)? {
        let selector = NSSelectorFromString(name)
        guard let method = class_getClassMethod(QCSDKCmdCreator.self, selector) else {
            completion.onResult(problem: "the vendor SDK has no \(name)")
            return nil
        }
        return (selector, method_getImplementation(method))
    }

    private static func dfuDone(_ completion: VendorDfuCallback) -> DfuDone {
        return { error in
            let problem = error.map { "\($0.domain) \($0.code): \($0.userInfo)" }
            DispatchQueue.main.async { completion.onResult(problem: problem) }
        }
    }

    func dfuStart(completion: VendorDfuCallback) {
        guard let (selector, imp) = Self.dfuCall("switchToDFU:", completion) else { return }
        unsafeBitCast(imp, to: DfuSimpleCall.self)(QCSDKCmdCreator.self, selector, Self.dfuDone(completion))
    }

    func dfuDescribeImage(size: Int32, checksum: Int32, crc16: Int32, completion: VendorDfuCallback) {
        let name = "initDFUFirmwareType:binFileSize:checkSum:crc16:finished:"
        guard let (selector, imp) = Self.dfuCall(name, completion) else { return }
        // Firmware type 1 = application, as Android's DfuHandle sends.
        unsafeBitCast(imp, to: DfuInitCall.self)(
            QCSDKCmdCreator.self, selector, 1, UInt32(size), UInt16(checksum), UInt16(crc16), Self.dfuDone(completion)
        )
    }

    func dfuSendBlock(number: Int32, block: Data, completion: VendorDfuCallback) {
        guard let (selector, imp) = Self.dfuCall("sendFilePacketData:serialNumber:finished:", completion) else { return }
        let done = Self.dfuDone(completion)
        let blockDone: DfuBlockDone = { _, error in done(error) }
        unsafeBitCast(imp, to: DfuBlockCall.self)(QCSDKCmdCreator.self, selector, block as NSData, UInt(number), blockDone)
    }

    func dfuVerify(completion: VendorDfuCallback) {
        guard let (selector, imp) = Self.dfuCall("checkMyFirmwareWithData:finished:", completion) else { return }
        unsafeBitCast(imp, to: DfuDataCall.self)(QCSDKCmdCreator.self, selector, nil, Self.dfuDone(completion))
    }

    func dfuActivate(completion: VendorDfuCallback) {
        guard let (selector, imp) = Self.dfuCall("finishDFU:", completion) else { return }
        unsafeBitCast(imp, to: DfuSimpleCall.self)(QCSDKCmdCreator.self, selector, Self.dfuDone(completion))
    }

    /// The Wi-Fi chip's image: the glasses fetch it from the iPhone (HeyCyanWifiUpdate).
    func sendFirmwareLink(url: String, completion: VendorResultCallback) {
        QCSDKCmdCreator.sendOTAFileLink(url) { success, _ in
            completion.onResult(success: success)
        }
    }

    /// QCSDK returns toggle states as an untyped `id`; accept the shapes it is known to use.
    private static func boolValue(_ result: Any?) -> Bool? {
        switch result {
        case let value as Bool:
            return value
        case let value as NSNumber:
            return value.boolValue
        case let value as [AnyHashable: Any]:
            return value.values.lazy.compactMap { ($0 as? NSNumber)?.boolValue }.first
        default:
            return nil
        }
    }

    // MARK: QCSDKManagerDelegate

    func didUpdateBatteryLevel(_ battery: Int, charging: Bool) {
        eventListener?.onBatteryChanged(level: Int32(battery), charging: charging)
    }

    func didUpdateMedia(withPhotoCount photo: Int, videoCount video: Int, audioCount audio: Int, type: Int) {
        eventListener?.onMediaCountsChanged(photos: Int32(photo), videos: Int32(video), audio: Int32(audio))
    }

    func didReceiveAIChatImageData(_ imageData: Data) {
        eventListener?.onAiImage(data: imageData)
    }
}
#endif

/// Copies serial-port notifications to CyanBridge before QCSDK handles them. QCSDK for iOS does
/// not report the glasses' "AI voice" (wake word / AI button) notify that Android's SDK does, so
/// its delegate method is wrapped once per class and always calls the original implementation.
enum PeripheralNotifyTap {
    private static var handler: ((CBCharacteristic) -> Void)?
    /// Each whole frame the reassembler produces, before QCSDK gets it (QCSDKGlassesBridge forwards serial frames).
    private static var frameHandler: ((CBCharacteristic, Data) -> Void)?
    private static var tappedClasses = Set<String>()

    static func install(
        on delegate: NSObject,
        handler: @escaping (CBCharacteristic) -> Void,
        frameHandler: ((CBCharacteristic, Data) -> Void)? = nil
    ) {
        self.handler = handler
        self.frameHandler = frameHandler
        let cls: AnyClass = type(of: delegate)
        let name = NSStringFromClass(cls)
        guard !tappedClasses.contains(name) else { return }
        let selector = NSSelectorFromString("peripheral:didUpdateValueForCharacteristic:error:")
        guard let method = class_getInstanceMethod(cls, selector) else { return }
        typealias Original = @convention(c) (AnyObject, Selector, CBPeripheral, CBCharacteristic, NSError?) -> Void
        let original = unsafeBitCast(method_getImplementation(method), to: Original.self)
        CharacteristicValueOverride.install()
        let wrapper: @convention(block) (AnyObject, CBPeripheral, CBCharacteristic, NSError?) -> Void = { object, peripheral, characteristic, error in
            if error == nil { PeripheralNotifyTap.handler?(characteristic) }
            guard error == nil, let value = characteristic.value else {
                original(object, selector, peripheral, characteristic, error)
                return
            }
            // QCSDK gets whole serial frames: a frame split over several notifies (the AI photo's 0xFD
            // blocks) is joined first. QCSDK reads any notify that starts with 0xBC as a new frame, so a
            // photo chunk that happened to start with that byte crashed it (+[QCDFU_Utils unpackData:],
            // 2026-11-25); dropping those chunks instead lost about every second photo (2026-11-29,
            // "not delivered within 10000 ms").
            let key = characteristic.uuid.uuidString
            var reassembler = reassemblers[key] ?? SerialFrameReassembler()
            let frames = reassembler.accept(value, now: Date().timeIntervalSince1970)
            reassemblers[key] = reassembler
            for frame in frames {
                PeripheralNotifyTap.frameHandler?(characteristic, frame)
                let isPhotoBlock = frame.count > 1 && frame[frame.startIndex] == 0xBC && frame[frame.startIndex + 1] == 0xFD
                if isPhotoBlock { photoBlockDelivered() }
                // The app's own thumbnail download: QCSDK did not ask for these blocks.
                if isPhotoBlock, let sink = thumbnailSink {
                    let copy = Data(frame)
                    DispatchQueue.main.async { sink(copy) }
                    continue
                }
                // Activation replies (bind 0x71, ticket 0x72) are the app's own exchange; QCSDK has no glasses command for them.
                if frame.count > 1, frame[frame.startIndex] == 0xBC,
                   frame[frame.startIndex + 1] == 0x71 || frame[frame.startIndex + 1] == 0x72 { continue }
                #if canImport(QCSDK)
                if frame.count > 1, frame[frame.startIndex] == 0xBC, frame[frame.startIndex + 1] == 0x59 {
                    GlassesVoiceStream.shared.handle(frame: frame, characteristic: key)
                }
                #endif
                if frame == value {
                    original(object, selector, peripheral, characteristic, error)
                } else {
                    CharacteristicValueOverride.with(characteristic, value: frame) {
                        original(object, selector, peripheral, characteristic, error)
                    }
                }
            }
        }
        method_setImplementation(method, imp_implementationWithBlock(wrapper))
        tappedClasses.insert(name)
    }

    /// One reassembler per characteristic (only the serial-port notify carries split frames).
    private static var reassemblers: [String: SerialFrameReassembler] = [:]

    /// Set while the app downloads the AI thumbnail itself (QCSDKGlassesBridge.setThumbnailCapture).
    static var thumbnailSink: ((Data) -> Void)?

    /// The AI photo's 0xFD blocks handed to QCSDK, for the question timeline: the first, then every tenth.
    private static var photoBlocks = 0
    private static var lastPhotoBlockAt = Date.distantPast

    private static func photoBlockDelivered() {
        let now = Date()
        if now.timeIntervalSince(lastPhotoBlockAt) > 3 { photoBlocks = 0 }
        lastPhotoBlockAt = now
        photoBlocks += 1
        let count = photoBlocks
        DispatchQueue.main.async {
            // Every block: a question photo that is still arriving is waited for, not asked for again.
            CyanBridgeTimeline.shared.photoBlock()
            guard count == 1 || count % 10 == 0 else { return }
            CyanBridgeTimeline.shared.step(name: count == 1 ? "photo transfer: first block" : "photo transfer: \(count) blocks (~\(count) KB)")
        }
    }
}

/// Joins serial-port frames ([0xBC, cmd, len LE16, crc LE16, payload]) that arrive split over several
/// notifies, and drops headers that announce more than any frame the glasses send in pieces.
struct SerialFrameReassembler {
    /// The AI photo's blocks are 1018 + 6 bytes; nothing legitimate is split beyond this.
    static let maxFrame = 4096
    /// A frame not finished by then is dropped (the link stalled or a chunk was lost).
    static let staleAfterSeconds: TimeInterval = 2

    private var pending = Data()
    private var expected = 0
    private var startedAt: TimeInterval = 0

    /// The complete frames [value] finishes, in order: none while a split frame is still arriving.
    mutating func accept(_ value: Data, now: TimeInterval) -> [Data] {
        if !pending.isEmpty, now - startedAt > Self.staleAfterSeconds {
            Self.warn("dropped an unfinished \(pending.count)/\(expected)-byte serial frame (the link stalled)")
            pending = Data()
        }
        if !pending.isEmpty {
            pending.append(value)
            guard pending.count >= expected else { return [] }
            let frame = Data(pending.prefix(expected))
            let rest = Data(pending.dropFirst(expected))
            pending = Data()
            return [frame] + (rest.isEmpty ? [] : accept(rest, now: now))
        }
        guard let first = value.first, first == 0xBC else { return [value] }
        guard value.count >= 6 else { return drop(value, "shorter than a header") }
        let start = value.startIndex
        let total = 6 + (Int(value[start + 2]) | (Int(value[start + 3]) << 8))
        if value.count >= total { return [value] }
        guard total <= Self.maxFrame else { return drop(value, "announcing \(total) bytes") }
        pending = value
        expected = total
        startedAt = now
        return []
    }

    private func drop(_ value: Data, _ why: String) -> [Data] {
        let head = value.prefix(8).map { String(format: "%02x", $0) }.joined(separator: " ")
        Self.warn("dropped a serial notify \(why) (\(value.count) bytes: \(head)…) before QCSDK")
        return []
    }

    /// To the console and the app's debug log (on the main thread, where the Kotlin logger runs).
    private static func warn(_ message: String) {
        NSLog("[WARN] QCSDKGlassesBridge: %@", message)
        DispatchQueue.main.async { CyanBridgeTimeline.shared.warn(message: message) }
    }
}

/// Lets QCSDK read a joined frame as the characteristic's value: CBCharacteristic.value is read-only,
/// so its getter answers [with]'s data for that one characteristic while the original callback runs.
enum CharacteristicValueOverride {
    private static var active: (id: ObjectIdentifier, value: NSData)?
    private static var installed = false

    static func install() {
        guard !installed else { return }
        installed = true
        let selector = NSSelectorFromString("value")
        guard let method = class_getInstanceMethod(CBCharacteristic.self, selector) else { return }
        typealias Getter = @convention(c) (AnyObject, Selector) -> NSData?
        let original = unsafeBitCast(method_getImplementation(method), to: Getter.self)
        let replacement: @convention(block) (AnyObject) -> NSData? = { object in
            if let active, active.id == ObjectIdentifier(object) { return active.value }
            return original(object, selector)
        }
        method_setImplementation(method, imp_implementationWithBlock(replacement))
    }

    static func with(_ characteristic: CBCharacteristic, value: Data, _ body: () -> Void) {
        active = (ObjectIdentifier(characteristic), value as NSData)
        defer { active = nil }
        body()
    }
}

#if canImport(QCSDK)
/// The glasses' microphone stream ([QCSDKGlassesBridge.startVoiceStream]): each 0x59 frame on the serial notify is the
/// 6-byte serial header and 40-byte Opus packets (TOC 0x4b: SILK wideband, 20 ms; seen 2026-11-29 on an M02:
/// `bc 59 28 00 crc crc 4b 41 …`; Android's heyCyanPackets drops the same 6 bytes from LargeDataHandler's frame),
/// decodes them and hands the PCM to the app on the main thread; keeps the stream alive with the voice heartbeat.
final class GlassesVoiceStream {
    static let shared = GlassesVoiceStream()

    private static let serialHeader = 6
    private static let packetBytes = 40

    private var onPcm: ((Data) -> Void)?
    private var heartbeat: Timer?
    private var decoder: OpusPacketDecoder?
    private var active = false
    private var frames = 0
    private var packets = 0
    private var failed = 0

    func start(onPcm: @escaping (Data) -> Void) {
        self.onPcm = onPcm
        decoder = OpusPacketDecoder()
        if decoder == nil { CyanBridgeTimeline.shared.warn(message: "Voice stream: no Opus decoder on this device") }
        frames = 0
        packets = 0
        failed = 0
        active = true
        DispatchQueue.main.async {
            self.heartbeat?.invalidate()
            self.heartbeat = Timer.scheduledTimer(withTimeInterval: 3, repeats: true) { _ in
                QCSDKCmdCreator.sendVoiceHeartbeat { _, _ in }
            }
        }
    }

    func stop() {
        guard active else { return }
        active = false
        let summary = "Voice stream stopped: \(frames) frames, \(packets) Opus packets, \(failed) not decoded"
        DispatchQueue.main.async {
            self.heartbeat?.invalidate()
            self.heartbeat = nil
            CyanBridgeTimeline.shared.info(message: summary)
        }
        decoder = nil
        onPcm = nil
    }

    /// 0x59 frames while no question listens: they tell whether the glasses stream after "Hey Cyan" on their own.
    private var unsolicited = 0

    func handle(frame: Data, characteristic: String) {
        guard active else {
            unsolicited += 1
            if unsolicited == 1 || unsolicited % 100 == 0 {
                let count = unsolicited
                DispatchQueue.main.async {
                    CyanBridgeTimeline.shared.info(message: "Voice stream: \(count) audio frame(s) while no question listens")
                }
            }
            return
        }
        frames += 1
        if frames == 1 {
            let head = frame.prefix(16).map { String(format: "%02x", $0) }.joined(separator: " ")
            let message = "Voice stream: first 0x59 frame on \(characteristic), \(frame.count) bytes: \(head)…"
            DispatchQueue.main.async { CyanBridgeTimeline.shared.info(message: message) }
        }
        let start = frame.startIndex + Self.serialHeader
        guard frame.endIndex > start, let decoder else { return }
        var pcm = Data()
        var offset = start
        while offset + Self.packetBytes <= frame.endIndex {
            packets += 1
            if let decoded = decoder.decode(frame.subdata(in: offset..<offset + Self.packetBytes)) {
                pcm.append(decoded)
                if packets == 1 {
                    let message = "Voice stream: first Opus packet decoded to \(decoded.count / 2) samples"
                    DispatchQueue.main.async { CyanBridgeTimeline.shared.info(message: message) }
                }
            } else {
                failed += 1
                if failed == 1 {
                    DispatchQueue.main.async { CyanBridgeTimeline.shared.warn(message: "Voice stream: an Opus packet did not decode") }
                }
            }
            offset += Self.packetBytes
        }
        guard !pcm.isEmpty, let onPcm else { return }
        DispatchQueue.main.async { onPcm(pcm) }
    }
}

#endif

/// Decodes single Opus packets (20 ms, mono) to 16 kHz PCM16 with AudioToolbox's Opus decoder.
final class OpusPacketDecoder {
    private let converter: AVAudioConverter
    private let inputFormat: AVAudioFormat
    private let outputFormat: AVAudioFormat

    init?(sampleRate: Double = 16_000, framesPerPacket: UInt32 = 320) {
        var description = AudioStreamBasicDescription(
            mSampleRate: sampleRate, mFormatID: kAudioFormatOpus, mFormatFlags: 0, mBytesPerPacket: 0,
            mFramesPerPacket: framesPerPacket, mBytesPerFrame: 0, mChannelsPerFrame: 1, mBitsPerChannel: 0, mReserved: 0
        )
        guard let input = AVAudioFormat(streamDescription: &description),
              let output = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: sampleRate, channels: 1, interleaved: true),
              let converter = AVAudioConverter(from: input, to: output)
        else { return nil }
        inputFormat = input
        outputFormat = output
        self.converter = converter
    }

    func decode(_ packet: Data) -> Data? {
        let compressed = AVAudioCompressedBuffer(format: inputFormat, packetCapacity: 1, maximumPacketSize: packet.count)
        packet.withUnsafeBytes { raw in
            if let base = raw.baseAddress { compressed.data.copyMemory(from: base, byteCount: packet.count) }
        }
        compressed.byteLength = UInt32(packet.count)
        compressed.packetCount = 1
        compressed.packetDescriptions?.pointee = AudioStreamPacketDescription(
            mStartOffset: 0, mVariableFramesInPacket: 0, mDataByteSize: UInt32(packet.count)
        )
        guard let output = AVAudioPCMBuffer(pcmFormat: outputFormat, frameCapacity: 1_920) else { return nil }
        var supplied = false
        var error: NSError?
        let status = converter.convert(to: output, error: &error) { _, inputStatus in
            if supplied {
                inputStatus.pointee = .noDataNow
                return nil
            }
            supplied = true
            inputStatus.pointee = .haveData
            return compressed
        }
        guard status != .error, error == nil, output.frameLength > 0, let channel = output.int16ChannelData else { return nil }
        return Data(bytes: channel[0], count: Int(output.frameLength) * 2)
    }
}
