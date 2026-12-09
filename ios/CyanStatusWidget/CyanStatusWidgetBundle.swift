import SwiftUI
import WidgetKit

/// The CyanStatusWidget extension: only the CyanBridge Live Activity (no home-screen widgets).
@main
struct CyanStatusWidgetBundle: WidgetBundle {
    var body: some Widget {
        CyanStatusLiveActivity()
    }
}
