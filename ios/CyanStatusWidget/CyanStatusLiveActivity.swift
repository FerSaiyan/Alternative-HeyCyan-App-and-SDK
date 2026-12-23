import ActivityKit
import SwiftUI
import WidgetKit

/// Draws `CyanStatusAttributes` (the app starts and updates it, see StatusActivityController.swift): the glasses
/// connection and, while one runs, the model download, on the lock screen and in the Dynamic Island.
struct CyanStatusLiveActivity: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: CyanStatusAttributes.self) { context in
            CyanStatusLockScreenView(state: context.state, isStale: context.isStale)
                .padding(16)
        } dynamicIsland: { context in
            DynamicIsland {
                DynamicIslandExpandedRegion(.leading) {
                    CyanGlassesIcon(connected: context.state.glassesConnected)
                        .font(.title2)
                }
                DynamicIslandExpandedRegion(.trailing) {
                    if context.state.downloading && context.state.downloadPercent >= 0 {
                        Text(verbatim: "\(context.state.downloadPercent)%")
                            .font(.title3)
                            .monospacedDigit()
                    }
                }
                DynamicIslandExpandedRegion(.center) {
                    Text(context.isStale ? context.state.staleTitle ?? context.state.glassesTitle : context.state.glassesTitle)
                        .font(.headline)
                        .lineLimit(1)
                }
                DynamicIslandExpandedRegion(.bottom) {
                    if context.state.downloading {
                        CyanDownloadRow(state: context.state)
                    } else if !context.state.glassesDetail.isEmpty {
                        Text(context.state.glassesDetail)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                            .lineLimit(1)
                    }
                }
            } compactLeading: {
                CyanGlassesIcon(connected: context.state.glassesConnected)
            } compactTrailing: {
                if context.state.downloading {
                    if context.state.downloadPercent >= 0 {
                        Text(verbatim: "\(context.state.downloadPercent)%")
                            .monospacedDigit()
                    } else {
                        Image(systemName: "arrow.down.circle")
                    }
                }
            } minimal: {
                if context.state.downloading && context.state.downloadPercent >= 0 {
                    ProgressView(value: Double(context.state.downloadPercent), total: 100)
                        .progressViewStyle(.circular)
                        .tint(.cyan)
                } else {
                    CyanGlassesIcon(connected: context.state.glassesConnected)
                }
            }
            .keylineTint(.cyan)
        }
    }
}

struct CyanStatusLockScreenView: View {
    let state: CyanStatusAttributes.ContentState
    var isStale = false

    var body: some View {
        VStack(alignment: .leading, spacing: 10) {
            HStack(spacing: 12) {
                CyanGlassesIcon(connected: state.glassesConnected)
                    .font(.title2)
                VStack(alignment: .leading, spacing: 2) {
                    Text(isStale ? state.staleTitle ?? state.glassesTitle : state.glassesTitle)
                        .font(.headline)
                    if !state.glassesDetail.isEmpty {
                        Text(state.glassesDetail)
                            .font(.caption)
                            .foregroundStyle(.secondary)
                    }
                }
                Spacer()
                Text(verbatim: "CyanBridge")
                    .font(.caption2)
                    .foregroundStyle(.secondary)
            }
            if state.downloading {
                CyanDownloadRow(state: state)
            }
        }
        .opacity(isStale ? 0.6 : 1)
        .accessibilityElement(children: .combine)
    }
}

struct CyanDownloadRow: View {
    let state: CyanStatusAttributes.ContentState

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack {
                Text(state.downloadText)
                    .font(.subheadline)
                    .lineLimit(1)
                Spacer()
                if state.downloadPercent >= 0 {
                    Text(verbatim: "\(state.downloadPercent)%")
                        .font(.subheadline)
                        .monospacedDigit()
                }
            }
            if state.downloadPercent >= 0 {
                ProgressView(value: Double(state.downloadPercent), total: 100)
                    .tint(.cyan)
            }
        }
    }
}

struct CyanGlassesIcon: View {
    let connected: Bool

    var body: some View {
        Image(systemName: "eyeglasses")
            .foregroundStyle(connected ? Color.cyan : Color.secondary)
            .accessibilityHidden(true)
    }
}
