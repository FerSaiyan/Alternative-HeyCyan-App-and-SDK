import AppIntents
import CyanBridgeShared

/// Siri, Shortcuts and the Action button. The work is in Kotlin (IosIntentActions): it answers "" when the action
/// started, or the sentence (already in the app language) that says why it could not.
private enum CyanBridgeAction {
    @MainActor
    static func run(_ action: String) async throws {
        let problem = await withCheckedContinuation { (continuation: CheckedContinuation<String, Never>) in
            IosIntentActions.shared.run(action: action) { message in
                continuation.resume(returning: message)
            }
        }
        if !problem.isEmpty { throw CyanBridgeActionError(message: problem) }
    }
}

private struct CyanBridgeActionError: Error, CustomLocalizedStringResourceConvertible {
    let message: String

    var localizedStringResource: LocalizedStringResource { "\(message)" }
}

struct AskCyanBridgeIntent: AppIntent {
    static var title: LocalizedStringResource = "Ask CyanBridge"
    static var description = IntentDescription("Listens for a question through your glasses and answers it aloud.")
    // iOS lets only an app in front start the microphone.
    static var openAppWhenRun: Bool = true

    @MainActor
    func perform() async throws -> some IntentResult {
        try await CyanBridgeAction.run("ask")
        return .result()
    }
}

struct DescribeViewIntent: AppIntent {
    static var title: LocalizedStringResource = "What am I looking at?"
    static var description = IntentDescription("Takes a photo with your glasses and describes it, or answers your question about it.")
    static var openAppWhenRun: Bool = true

    @MainActor
    func perform() async throws -> some IntentResult {
        try await CyanBridgeAction.run("look")
        return .result()
    }
}

struct StartGeminiLiveIntent: AppIntent {
    static var title: LocalizedStringResource = "Start Gemini Live"
    static var description = IntentDescription("Starts a live conversation through your glasses.")
    static var openAppWhenRun: Bool = true

    @MainActor
    func perform() async throws -> some IntentResult {
        try await CyanBridgeAction.run("live")
        return .result()
    }
}

struct StopCyanBridgeIntent: AppIntent {
    static var title: LocalizedStringResource = "Stop CyanBridge"
    static var description = IntentDescription("Stops the answer or the live conversation.")
    static var openAppWhenRun: Bool = false

    @MainActor
    func perform() async throws -> some IntentResult {
        try await CyanBridgeAction.run("stop")
        return .result()
    }
}

#if DEBUG
/// For the user's own automation (iOS 27: a ride app's notification) or shortcut (a screenshot of the ride app): the car
/// Walking Aid looks for. What holds no plate changes nothing and is no error. Debug builds only, like Walking Aid.
struct SetRideIntent: AppIntent {
    static var title: LocalizedStringResource = "Set my ride"
    static var description = IntentDescription("Tells Walking Aid which car to look for, from the text or a screenshot of your ride app. It stays on this iPhone for 10 minutes.")
    static var openAppWhenRun: Bool = false
    static var authenticationPolicy: IntentAuthenticationPolicy = .alwaysAllowed

    @Parameter(title: "Message") var message: String?
    @Parameter(title: "Title") var notificationTitle: String?
    @Parameter(title: "Subtitle") var notificationSubtitle: String?
    @Parameter(title: "Screenshot") var screenshot: IntentFile?

    @MainActor
    func perform() async throws -> some IntentResult {
        await withCheckedContinuation { (continuation: CheckedContinuation<Void, Never>) in
            IosIntentActions.shared.setRide(
                title: notificationTitle, subtitle: notificationSubtitle, message: message, picture: screenshot?.data
            ) {
                continuation.resume()
            }
        }
        return .result()
    }
}
#endif

/// The Siri phrases; their translations are in AppShortcuts.strings.
struct CyanBridgeShortcuts: AppShortcutsProvider {
    static var appShortcuts: [AppShortcut] {
        AppShortcut(
            intent: AskCyanBridgeIntent(),
            phrases: ["Ask \(.applicationName)"],
            shortTitle: "Ask CyanBridge",
            systemImageName: "mic"
        )
        AppShortcut(
            intent: DescribeViewIntent(),
            phrases: ["What am I looking at with \(.applicationName)"],
            shortTitle: "What am I looking at?",
            systemImageName: "eye"
        )
        AppShortcut(
            intent: StartGeminiLiveIntent(),
            phrases: ["Start Gemini Live in \(.applicationName)"],
            shortTitle: "Start Gemini Live",
            systemImageName: "waveform"
        )
        AppShortcut(
            intent: StopCyanBridgeIntent(),
            phrases: ["Stop \(.applicationName)"],
            shortTitle: "Stop CyanBridge",
            systemImageName: "stop.circle"
        )
    }
}
