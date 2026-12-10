# iOS simulator tests

The shared KMP module's tests run on the iOS simulator through Kotlin/Native's
`iosSimulatorArm64Test` task:

- `shared/src/commonTest`: the non-UI tests (436). (`portabilityTest` belongs to the JVM
  `portability` target and does not run here.)
- `shared/src/iosTest/.../shared/uitest`: Compose UI tests ported from
  `android/CyanBridge/app/src/androidTest` (44 tests in 17 classes). They test the shared
  `commonMain` composables (`com.fersaiyan.cyanbridge.shared.ui.*`) with Compose Multiplatform's
  `ui-test` (`runComposeUiTest`).

## Running

From `android/CyanBridge`:

```sh
# Full suite (non-UI + UI)
JAVA_HOME=$(/usr/libexec/java_home -v 17) ./gradlew -q -PenableAppleTargets=true :shared:iosSimulatorArm64Test

# UI tests only
JAVA_HOME=$(/usr/libexec/java_home -v 17) ./gradlew -q -PenableAppleTargets=true :shared:iosSimulatorArm64Test --tests '*UiTest*'
```

- The task boots the simulator itself (standalone, no Simulator.app window). The default device is
  `iPhone 18 Pro` (iOS 27 runtime); pick another with `-PiosSimulatorDevice="iPhone 17e"` or a
  simulator UDID (`xcrun simctl list devices available`).
- Reports: JUnit XML in `shared/build/test-results/iosSimulatorArm64Test/*.xml` (the failure text
  holds the stack and, for UI tests, the semantics node that failed), HTML in
  `shared/build/reports/tests/iosSimulatorArm64Test/index.html`.
- A warm run takes 1-3 minutes; the first one compiles the test binary for longer.

Setup lives in `shared/build.gradle.kts` (`iosTest` depends on `org.jetbrains.compose.ui:ui-test`;
the `KotlinNativeSimulatorTest` device defaults to `iPhone 18 Pro`).

## Writing and porting UI tests

`uitest/UiTestSupport.kt` holds the porting rules and `IosUiTestTheme {}`:

- `createComposeRule()` + `setContent` -> `runComposeUiTest { setContent { IosUiTestTheme { ... } } }`;
  `composeRule.x` -> `x`; `@OptIn(ExperimentalTestApi::class)`.
- `java.lang.reflect.Proxy` doubles -> hand-written Kotlin fakes (no reflection on Kotlin/Native).
- JUnit asserts -> `kotlin.test`. Method names stay the same as on Android.
- **en-US pin**: the tests assert English UI text, as the Android emulator runs in en-US. A
  simulator created on a Mac in another language (here pt-BR) starts in that language, so
  `IosUiTestTheme` sets `AppleLanguages = [en-US]` / `AppleLocale = en_US` before the first string
  resolves. A test that needs `CyanBridgeMaterialTheme(settings)` calls `useEnglishUi()` first
  (see `AppearanceScreenUiTest`).
- **Window size**: the test window is 1024x768 px at density 1 (1024x768 dp): wider and shorter
  than a phone. `LazyColumn` items below 768 dp are not composed, so scroll first
  (`performScrollToNode`; for lists without a tag, `onNode(hasScrollToNodeAction())`), and check
  for absent nodes only while the item that would hold them is composed.
- To debug a failing assertion, dump the tree in a throwaway test:
  `fail(onRoot(useUnmergedTree = true).printToString())`.

## Ported tests

Status is from the last full run (all passing, none ignored). "Stale on Android" means the Android
test asserts UI that the shared screen no longer has; the iOS port asserts the current UI and keeps
the test's intent. The Android test files are unchanged.

| Android test (`app/src/androidTest/.../`) | iOS test (`shared/src/iosTest/.../uitest/`) | Tests | Status | Notes |
|---|---|---|---|---|
| `ui/onboarding/WelcomeScreenTest` | `onboarding/WelcomeScreenUiTest` | 2 | Pass | **Stale on Android** (060c50a2, 2026-09-04): "Start setup" became "Get started", and the languages moved into a dropdown, so the port opens "Choose your app language" before tapping "Español". |
| `ui/settings/SettingsScreenTest` | `settings/SettingsScreenUiTest` | 1 | Pass | **Stale on Android**: the "Configure Local Agent planning ... Native Plugins card." hint was replaced by the provider picker (362ed049, 2026-07-28) and "Custom AI provider" was renamed "AI provider" (b49ff72a, 2026-10-02). The port expands "AI provider" and checks the provider description and "Configure local models". **iOS difference**: Memory Privacy / Data sections are below the 768 dp window, so the port scrolls to them. Proxy double -> `RecordingSettingsActions`. |
| `ui/DeviceBindScreenTest` | `devicebind/DeviceBindScreenUiTest` | 3 | Pass | Verbatim (including `hasAnyAncestor(isDialog())`). |
| `agent/ProSubscriptionScreenTest` | `pro/ProSubscriptionScreenUiTest` | 2 | Pass | Verbatim. |
| `agent/ReleaseDialogsAndLiveModeTest` | `pro/ReleaseDialogsAndLiveModeUiTest` | 1 of 3 | Pass | `proSettingsOffersEachGeminiLiveModeAsAQuestionsModel` ported verbatim. **Skipped, Android-only composables**: `officialAppWarningOffersSafeAndExplicitSyncActions` (`app/.../ui/OfficialHeyCyanWarningDialog.kt`) and `emailVerificationAcceptsAndSubmitsSixDigits` (`app/.../agent/EmailVerificationCodeDialog.kt`). |
| `ui/recordings/SyncedMediaGalleryScreenTest` | `recordings/SyncedMediaGalleryScreenUiTest` | 1 | Pass | Verbatim. |
| `ui/recordings/RecordingsScreenTest` | `recordings/RecordingsScreenUiTest` | 2 | Pass | Verbatim. |
| `ui/chat/ChatAppearanceMenuDialogTest` | `chat/ChatAppearanceMenuDialogUiTest` | 1 | Pass | Verbatim. |
| `ui/chat/NotesChatsScreenTest` | `chat/NotesChatsScreenUiTest` | 1 | Pass | Verbatim (48 dp target checks hold on iOS). |
| `ui/chat/ChatThreadScreenTest` | `chat/ChatThreadScreenUiTest` | 2 | Pass | Verbatim (`performTextInput` works on the simulator). |
| `ui/plugins/PublishPluginScreenTest` | `plugins/PublishPluginScreenUiTest` | 1 | Pass | Verbatim. |
| `ui/plugins/CommunityPluginsScreenTest` | `plugins/CommunityPluginsScreenUiTest` | 3 | Pass | Verbatim. |
| none (iOS only) | `plugins/PluginsTabUiTest` | 1 | Pass | The iOS Plugins tab: reachable from the bottom bar, the native plugins iOS runs (no Tasker ones), and a plugin's settings screen opens and closes. |
| `ui/appearance/AppearanceScreenTest` | `appearance/AppearanceScreenUiTest` | 1 | Pass | Android's `CyanBridgeTheme(settings)` -> `useEnglishUi()` + `CyanBridgeMaterialTheme(settings)`, as the iOS host does. |
| `ui/glasses/GlassesSyncFlowPickerDialogTest` | `glasses/GlassesSyncFlowPickerDialogUiTest` | 1 | Pass | Verbatim. |
| `ui/glasses/GlassesDashboardScreenTest` | `glasses/GlassesDashboardScreenUiTest` | 17 | Pass | **iOS difference** in 2 tests: the advanced-controls card is the last `LazyColumn` item, below the 768 dp window, so `keepsCoreGlassesActionsVisibleOutsideAdvancedControls` and `tuneBudsAdvancedShowsOnlyValidatedSharedSections` scroll to it; the wake-word absence check runs while the core controls are composed. The other 15 are verbatim. |
| `ui/localmodels/LocalModelsConfigureScreenTest` | `localmodels/LocalModelsConfigureScreenUiTest` | 4 | Pass | **Stale on Android** (4bbda4f0, 2026-08-25): "Import model file" became "Import model", and the `local_model_download_progress` tag was dropped (the bar is now in the bottom-bar download card), so the port matches the bar by `hasProgressBarRangeInfo(0.42 / 0.75)`. `activeDownloadRemainsVisibleWhenScrolledToBottom...` also needs `catalogExpanded = true`: the curated catalog has been a collapsed card (`catalogExpanded = false` by default) since before the test was written in 362ed049, so "Catalog Model 9" never existed. |
| `ui/notes/MarkdownNoteEditorScreenTest` | `notes/MarkdownNoteEditorScreenUiTest` | 1 | Pass | Verbatim. |
| `plugins/walkingaid/WalkingAidVideoSourceButtonsTest` | none | 0 of 5 | Not ported | **Android-only composable**: `WalkingAidVideoSourceButtons` is `internal` in `app/.../plugins/walkingaid/` and reads Android `R.string` labels. Only the `WalkingAidVideoMode` enum is shared; iOS has no video-source picker to test. |

No real iOS bugs were found: every failure was either a stale Android assertion or the
simulator's window size.

## Android-only tests (not ported)

They exercise code that exists only in the Android app module, Android system services, or real
hardware, so there is nothing in `shared` to run on iOS:

- `hil/*` (all hardware-in-the-loop tests and their support files: `HilTestSupport`,
  `hil/audio/*`): LiteRT/llama.cpp runtimes, Tasker, Gmail/Chrome/YouTube automation, NPU, audio
  latency and glasses question flows on a real device or emulator.
- `devices/metarayban/MetaDatLifecycleTest`, `devices/metarayban/MetaDatSdkMockTest`: Meta
  Wearables Device Access Toolkit (Android SDK) lifecycle.
- `ai/transcription/TranscriptionIntegrationTest`: the app's Room database, repository and
  Android transcription pipeline.
- `media/rtsp/GlassesRtspRelayDecodeTest`: Android MediaCodec decode of the glasses RTSP relay.
- `plugins/walkingaid/WalkingAidVideoCaptureLifecycleTest`,
  `plugins/walkingaid/WalkingAidVisionStackIntegrationTest`: EyeVue/Meta live video, VLC and the
  LiteRT vision stack.
- `plugins/walkingaid/WalkingAidExploreSettingsTest`: app-module Walking Aid settings UI backed by
  Android `Context` preferences and `R.string`.
- `plugins/walkingaid/WalkingAidVideoSourceButtonsTest`: see the table above.
- `ui/MetaPairingScreenTest`, `ui/MetaPairingMockFlowTest`: app-only Meta pairing screens
  (`MetaRaybanManager`, `GlassesSessionCoordinator`).

## Last full run

`:shared:iosSimulatorArm64Test` on iPhone 18 Pro (iOS 27), 2026-11-25:

| Suite | Tests | Passed | Failed | Ignored |
|---|---|---|---|---|
| Non-UI (`commonTest`) | 436 | 436 | 0 | 0 |
| UI (`iosTest/.../uitest`, 17 classes) | 44 | 44 | 0 | 0 |
| **Total** | **480** | **480** | **0** | **0** |
