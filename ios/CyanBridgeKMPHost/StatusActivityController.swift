import ActivityKit
import CyanBridgeShared
import Foundation

/// Starts, updates and ends the CyanBridge Live Activity (`CyanStatusAttributes`) for the shared
/// `StatusActivityBridge`: shown while the glasses are connected or a model downloads, ended when both are idle.
///
/// - iOS only starts a Live Activity while the app is in front. Kotlin sends the state again when the app comes back
///   (IosStatusPresence), so one that could not start in the background starts then.
/// - When the user swipes it away (or iOS ends it after 8 hours), it does not come back until something new happens:
///   the glasses connect again or another download starts.
/// - Updates are applied one at a time, newest state wins.
final class StatusActivityController: NSObject, StatusActivityBridge {
    static let shared = StatusActivityController()

    static func register() {
        StatusActivityRegistry.shared.bridge = shared
    }

    // Main thread only.
    private var latest: (state: CyanStatusAttributes.ContentState, episode: String)?
    private var applying = false
    private var previous: CyanStatusAttributes.ContentState?
    private var glassesEpisode = 0
    private var downloadEpisode = 0
    /// The episode the current (or last) Live Activity was started for.
    private var requestedEpisode: String?

    func update(
        glassesConnected: Bool,
        glassesTitle: String,
        glassesDetail: String,
        downloading: Bool,
        downloadText: String,
        downloadPercent: Int32,
        staleTitle: String
    ) {
        let state = CyanStatusAttributes.ContentState(
            glassesConnected: glassesConnected,
            glassesTitle: glassesTitle,
            glassesDetail: glassesDetail,
            downloading: downloading,
            downloadText: downloadText,
            downloadPercent: Int(downloadPercent),
            staleTitle: staleTitle
        )
        DispatchQueue.main.async {
            if state.glassesConnected && self.previous?.glassesConnected != true { self.glassesEpisode += 1 }
            if state.downloading && self.previous?.downloading != true { self.downloadEpisode += 1 }
            self.previous = state
            self.latest = (state, "\(self.glassesEpisode)-\(self.downloadEpisode)")
            self.drain()
        }
    }

    private func drain() {
        guard !applying, let next = latest else { return }
        latest = nil
        applying = true
        Task { @MainActor in
            await self.apply(next.state, episode: next.episode)
            self.applying = false
            self.drain()
        }
    }

    @MainActor
    private func apply(_ state: CyanStatusAttributes.ContentState, episode: String) async {
        let activities = Activity<CyanStatusAttributes>.activities
        guard state.glassesConnected || state.downloading else {
            for activity in activities {
                await activity.end(nil, dismissalPolicy: .immediate)
            }
            return
        }
        let content = ActivityContent(state: state, staleDate: Date(timeIntervalSinceNow: 60 * 60))
        let showing = activities.filter { $0.activityState == .active || $0.activityState == .stale }
        if let current = showing.first {
            await current.update(content)
            // A second one (left by an earlier launch) would show the same thing twice.
            for extra in showing.dropFirst() {
                await extra.end(nil, dismissalPolicy: .immediate)
            }
            return
        }
        // None is showing: the user swiped it away (or iOS ended it) during this episode, so wait for a new one.
        guard episode != requestedEpisode else { return }
        guard ActivityAuthorizationInfo().areActivitiesEnabled else { return }
        do {
            _ = try Activity.request(attributes: CyanStatusAttributes(), content: content, pushType: nil)
            requestedEpisode = episode
        } catch {
            // Usually: the app is in the background. Kotlin sends the state again when it comes to the front.
            PlatformLogger.shared.i(tag: "StatusActivity", message: "not started: \(error.localizedDescription)")
        }
    }
}
