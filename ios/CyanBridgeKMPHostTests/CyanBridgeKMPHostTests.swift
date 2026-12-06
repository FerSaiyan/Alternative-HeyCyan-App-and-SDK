import CyanBridgeShared
import XCTest
@testable import CyanBridgeKMPHost

final class CyanBridgeKMPHostTests: XCTestCase {

    func testAppLaunches() {
        let app = XCUIApplication()
        app.launch()
        XCTAssertTrue(app.state == .runningForeground, "App should launch to foreground")
    }

    /// Downloads the shared catalog's LiteRT models (YOLO11n, PP-OCRv6 det/rec + dictionary, WeSpeaker) from Hugging
    /// Face and runs each on the CPU and on its accelerator (Metal GPU where the catalog says so). Needs network.
    /// The report is printed with the prefix LITERT_SELFTEST and saved to Documents/litert-selftest.txt.
    func testLiteRtModelsDownloadAndRun() {
        let done = expectation(description: "LiteRT self-test")
        var report = ""
        LiteRtModelBridgeImpl.runSelfTest { text in
            report = text
            done.fulfill()
        }
        wait(for: [done], timeout: 900)
        for line in report.split(separator: "\n") { print("LITERT_SELFTEST \(line)") }
        XCTAssertTrue(report.hasPrefix("PASS"), report)
    }

    /// "Teach CyanBridge your voice" + "Answer only my voice" on public LibriSpeech clips (voice_clips/, bundled; see
    /// voice_clips/SOURCE.txt): downloads the WeSpeaker models (GPU split model and int8 CPU model, the same Hugging Face
    /// files as Android), enrolls speaker A through the enrollment controller, then checks A's and B's questions and
    /// compares each score with the host's. Needs network. Never touches the app's own voice profile. The report is
    /// printed with the prefix VOICEPROFILE_SELFTEST and saved to Documents/voiceprofile-selftest.txt.
    func testVoiceProfileEnrollAndCheck() throws {
        let clips = try XCTUnwrap(
            Bundle(for: CyanBridgeKMPHostTests.self).url(forResource: "voice_clips", withExtension: nil),
            "voice_clips is missing from the test bundle")
        LiteRtModelBridgeImpl.register()
        let done = expectation(description: "voice profile self-test")
        var report = ""
        IosVoiceProfileSelfTest.shared.run(clipsDir: clips.path) { text in
            report = text
            done.fulfill()
        }
        wait(for: [done], timeout: 900)
        for line in report.split(separator: "\n") { print("VOICEPROFILE_SELFTEST \(line)") }
        XCTAssertTrue(report.hasPrefix("PASS"), report)
    }
}
