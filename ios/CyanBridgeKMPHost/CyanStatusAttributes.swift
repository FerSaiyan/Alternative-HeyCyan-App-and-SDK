import ActivityKit
import Foundation

/// The CyanBridge status on the lock screen and in the Dynamic Island: the iOS counterpart of Android's ongoing
/// glasses / model-download notification. Compiled into the app (StatusActivityController starts and updates it) and
/// into the CyanStatusWidget extension (which draws it), so both targets must include this file.
///
/// The texts come from Kotlin (IosStatusPresence) in the app language; the extension cannot read the app's strings.
struct CyanStatusAttributes: ActivityAttributes {
    struct ContentState: Codable, Hashable {
        var glassesConnected: Bool
        /// "Glasses connected" / "Glasses not connected".
        var glassesTitle: String
        /// The glasses family ("HeyCyan"), or empty.
        var glassesDetail: String
        var downloading: Bool
        /// "Downloading <model>" / "Checking <model>", or empty.
        var downloadText: String
        /// 0-100, or -1 when not known (size unknown yet, or checking the file).
        var downloadPercent: Int
        /// Shown instead of `glassesTitle` when the app has not confirmed the status for an hour. Optional: an activity
        /// from an older app version has none.
        var staleTitle: String?
    }
}
