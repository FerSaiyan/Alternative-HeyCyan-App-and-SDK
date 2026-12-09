# CyanBridge iOS: build the LiteRT model test (round 2)

These are instructions for the person, or the coding agent, building on the Mac. Read all of them
before starting. Round 1, the small `LiteRtGpuBench` app, worked: thank you. This round builds the
**real CyanBridge app**.

## Goal

Prove that the CyanBridge iOS app itself can download its vision, OCR and speaker models (YOLO11n,
PP-OCRv6, WeSpeaker) from Hugging Face and run them on the iPhone GPU. You build the app plus one test
and send Akio a zip. Akio runs it on Google's iPhones.

This branch also moves the app's on-device LLM runtime (LiteRT-LM) from 0.17.1 to 0.20.0, so this build
checks that it still compiles.

Branch: `ios-litert-models`

## What you need

- **Xcode.** Your 27.2 is fine: round 1 built with it and ran on Google's Xcode 26.2.
- **Signed in to Xcode with access to the CyanBridge team `MZ7DJZ88T2`.** That is the team you used in
  round 1. The app's bundle ID `com.fersaiyan.cyanbridge` and its Hotspot / Wi-Fi entitlements need it.
- **JDK 17.** Check with `/usr/libexec/java_home -v 17`. If it is missing: `brew install --cask temurin@17`,
  or use Android Studio's bundled JBR. Xcode runs Gradle to build the shared Kotlin framework.
- **An Android SDK.** Gradle needs one even for the iOS framework, because the shared module also builds
  for Android.
  - Install Android Studio, or `brew install --cask android-commandlinetools`, then `yes | sdkmanager --licenses`.
  - The script finds `~/Library/Android/sdk` or `$ANDROID_HOME` and writes `sdk.dir` into the git-ignored
    `android/CyanBridge/local.properties`.
- **cmake** (`brew install cmake`). The script uses it once to build `llama.xcframework` from source.
- **Network:** github.com, huggingface.co (the test downloads about 75 MB of models) and Maven/Gradle.
  Plan for about 10 GB of free disk, mostly Gradle caches.

## Steps

```bash
git fetch origin ios-litert-models
git checkout ios-litert-models

# 1. Pre-flight: builds the app for the iOS Simulator (unsigned) and runs only the LiteRT test.
#    The first run compiles the Kotlin framework and llama.cpp, so it takes 15-30 minutes.
ios/scripts/host_litert_sim_test.sh

# 2. The signed device archive for Google Device Run
DEVELOPMENT_TEAM=MZ7DJZ88T2 ios/scripts/build_host_xctest_zip.sh
```

**Step 1** must end with `** TEST SUCCEEDED **` and print `LITERT_SELFTEST PASS ...` lines.
- There is one `OK` line per file: 4 models and 2 data files.
- On the simulator the GPU lines run on the Mac's GPU, which is fine.
- If the test fails but the app built, send the `LITERT_SELFTEST` lines anyway (see "What to send"). They
  say which model failed and why.

**Step 2** writes `ios/out/CyanBridgeKMPHost-litert-xctest.zip` and a `.sha256` file next to it. Before
zipping, it checks:
- the app contains `CyanBridgeShared`, `CyanLiteRtModels`, `CLiteRT`, `LiteRtMetalAccelerator` and
  `CLiteRTLM`;
- the signature verifies;
- **every LiteRT call of the new framework binds to `CLiteRT`, not to LiteRT-LM's private copy.**
  Exit code 3 means that check failed. Send the output; don't work around it.

It also limits the test run to `testLiteRtModelsDownloadAndRun`. The older `testAppLaunches` is a UI-test
style method that this bundle type can't run.

## What to send Akio

1. `ios/out/CyanBridgeKMPHost-litert-xctest.zip` and its `.sha256`, through a private channel.
2. The end of the step 2 output (the "LiteRT 2.4.0 symbols bound to CLiteRT" line, archive, sha256 and
   BUILD_INFO).
3. The last ~40 lines of the step 1 output.
4. Any source change you had to make, as a `git diff`, or a commit on a new branch named
   `ios-litert-models-mac-fixes`, pushed.

## Rules for an agent doing this

- Run only the commands above, plus the installs they ask for: Xcode components, JDK 17, Android SDK
  tools, cmake, through Homebrew or Android Studio.
- **Allowed edits:** only to fix compile errors, and minimal. That covers Swift in
  `ios/CyanBridgeKMPHost/*.swift`, `ios/CyanBridgeKMPHostTests/*.swift`, `ios/LiteRtModels/**`,
  `ios/LocalModels/Sources/CyanLocalModels/*.swift`, and Kotlin in
  `android/CyanBridge/shared/src/iosMain/**/litert/`.
  - Don't change what the code does.
  - Don't edit the generated `LiteRtModelCatalog.kt`.
  - Report every edit.
- **Don't:**
  - change library versions (LiteRT-Swift 2.4.0, LiteRT-LM 0.20.0, llama.cpp tag);
  - add dependencies;
  - commit `ios/out/`, `local.properties` or `ios/LocalModels/Frameworks/`;
  - upload the archive anywhere public.
- **Signing problems** (team access, provisioning): stop and ask the Mac's owner or Akio.

## Troubleshooting

| Symptom | What to do |
|---|---|
| `missing: JDK 17` / `Android SDK` / `cmake` | Install what it names (see "What you need") and rerun. |
| Gradle: `SDK location not found` or license errors | `yes | sdkmanager --licenses` (Android SDK cmdline tools), then rerun. |
| Gradle fails inside Xcode with sandbox / permission errors | The scripts already pass `ENABLE_USER_SCRIPT_SANDBOXING=NO`; if you build from the Xcode UI, set that build setting too. |
| `No profiles for 'com.fersaiyan.cyanbridge'` / entitlement errors | Your Apple ID needs access to team `MZ7DJZ88T2`; ask Akio. |
| Swift compile error in `LiteRtModelBridgeImpl.swift` or `CyanLiteRtRunner.swift` | Minimal fix, report it. These files were written against LiteRT-Swift 2.4.0 (the same API round 1 compiled) and the Kotlin interface `LiteRtModelBridge` (Kotlin `Int` = Swift `Int32`, `Long` = `Int64`, `List<NSData>?` = `[Data]?`). |
| Swift compile error in `ios/LocalModels` (LiteRT-LM wrapper or `LiteRtTextModel.swift`) | This is the 0.17.1 → 0.20.0 update. Fix minimally and report it. Don't revert to 0.17.1. |
| Build step 2 exits with code 3 | LiteRT 2.4.0 calls bind to LiteRT-LM's copy. Send the output; Akio will decide. |
| Test fails with a download error | Check access to huggingface.co. Downloads are pinned to one repo revision and verified by SHA-256. |

## How it works (for reference)

- **Shared Kotlin, `android/CyanBridge/shared/src/commonMain/.../litert/`:** a generated catalog of the
  model files, with each one's pinned Hugging Face URL, size, SHA-256, tensors and how iOS should run it:
  - YOLO11n and WeSpeaker on GPU FP16;
  - the OCR detector on GPU FP16 with FP32 accumulation;
  - the OCR reader on the CPU.
  It also holds the platform-neutral self-test. Android can reuse all of it.
- **iOS Kotlin, `.../iosMain/.../litert/IosLiteRtModels.kt`:** downloads with NSURLSession, verifies size
  and SHA-256, and stores the files in Application Support, kept out of iCloud backups. It runs models
  through `LiteRtModelBridge`.
- **Swift:**
  - `ios/CyanBridgeKMPHost/LiteRtModelBridgeImpl.swift` implements the bridge.
  - `ios/LiteRtModels` is a dynamic framework over LiteRT-Swift 2.4.0 with the Metal accelerator. It is
    dynamic so its LiteRT calls bind to LiteRT 2.4.0's `CLiteRT` and not to the LiteRT copy inside
    LiteRT-LM's `CLiteRTLM`.
- **The test:** `CyanBridgeKMPHostTests.testLiteRtModelsDownloadAndRun`. You can also run the app with the
  environment variable `CYANBRIDGE_LITERT_SELFTEST=1`. Either way, the report goes to
  `Documents/litert-selftest.txt`.

## Round 3: voice profile (CyanBridge 2.6.1)

This round adds "Teach CyanBridge your voice" and "Answer only my voice" to the iOS app. The same two scripts now
run a second test, `testVoiceProfileEnrollAndCheck`. Nothing else changes in what you need or send.

Build from the 2.6.1 code, which Akio pushes to `main`: it holds this round merged with the rest of 2.6.1. The older
branch `feat/voice-filter-ios` has the same voice-profile code without 2.6.1; use it only if Akio asks.

```bash
git fetch origin main
git checkout main
git pull --ff-only

# 1. Simulator: builds the app and runs both tests (LiteRT self-test + voice profile).
ios/scripts/host_litert_sim_test.sh

# 2. The signed device archive (now limited to the same two tests).
DEVELOPMENT_TEAM=MZ7DJZ88T2 ios/scripts/build_host_xctest_zip.sh
```

**Step 1** must end with `** TEST SUCCEEDED **`. Besides the `LITERT_SELFTEST` lines, it prints
`VOICEPROFILE_SELFTEST` lines: `PASS voice profile self-test`, then two blocks of `OK` lines, one per model
(`wespeaker-resnet34-lm-2s-npu` = GPU split model, `wespeaker-resnet34-lm-2s-int8w` = int8 CPU model):
- `enroll A: DONE DONE_READY windows=7 minLeaveOneOut=0.7..`
- `A_q1`, `A_q2`, `A_q3`: `answer=true reason=wearer`, score close to `host=`
- `A_noisy`: `answer=true`; `A_short`: `reason=too_short`
- `B_q2`: `answer=false reason=not_wearer`; `B_q1`: `not_wearer` or `uncertain` (it sits 0.01 under the threshold)

A `FAIL` line names the clip, the verdict and both scores. Send the lines as they are.

What the test does:
- It downloads the WeSpeaker files Android uses (same Hugging Face URLs and SHA-256, about 26 MB) next to the round-2
  models, so it needs huggingface.co.
- It enrolls LibriSpeech speaker 2961 from three bundled clips (`ios/CyanBridgeKMPHostTests/voice_clips`, public,
  CC BY 4.0, see `SOURCE.txt`) through the same enrollment code the screen uses, then checks speaker 2961's and
  speaker 4507's questions. Each score must be within 0.05 of the host score of the same clip.
- It uses a temporary profile and never touches the app's own voice profile or settings.

**Step 2** also checks that `voice_clips/A_enroll1.wav` is inside the test bundle (exit code 2 if not). The
project file gained one folder reference, `voice_clips`, in the `CyanBridgeKMPHostTests` target's Resources phase.
If Xcode shows it red or the test reports `voice_clips is missing from the test bundle`, drag
`ios/CyanBridgeKMPHostTests/voice_clips` into the test target as a **folder reference** (blue folder, "Create folder
references"), test target only, and report the edit.

Allowed edits are the same as round 2, plus Kotlin in `android/CyanBridge/shared/src/iosMain/**/voiceprofile/` and
`.../platform/IosVoiceAssistant.kt`, and `ios/QCSDKDemo.xcodeproj` only for the folder reference above.

### Optional: try it by hand (Akio, on a real iPhone)

1. On an existing install open Settings ▸ Voice profile ▸ Enroll my voice. A new install shows the same screen as a
   setup step, after "Voice questions".
2. Allow the microphone, tap "Agree and record", say the three phrases. The last step shows "Done. CyanBridge now
   answers only your voice." (or "Saved..." while the model still downloads).
3. Settings ▸ Voice profile shows "Set up on <date>" and the model line; "Answer only my voice" is on.
4. Ask a question through the glasses (or Glasses ▸ Test voice): answered. Let someone else ask: the glasses say
   "Not your voice." and nothing is sent. Turn the switch off: everyone is answered. Delete: the profile is gone.
5. The numbers-only log lines (`SPEAKER_GATE flow= model= answer= reason= score= ...`) are in Settings ▸ Send debug
   logs.

## Round 4: downloads in the background, notifications and the lock-screen status (2.6.1)

Akio saw no sign on the iPhone that a model was downloading or that the glasses were connected, as Android shows
in its notifications. This round adds:

- **Model downloads keep going in the background.** They now run in a background `URLSession`
  (`ios/CyanBridgeKMPHost/ModelDownloadSession.swift`). iOS continues them while the iPhone is locked or another
  app is in front, and opens CyanBridge in the background when one ends to check and install the file.
- **Notifications** when a model download finishes or fails while CyanBridge is not in front, and when the glasses
  connect or disconnect while it is in the background (at most one a minute). The app asks for permission the
  first time a download starts or glasses are paired.
- **A Live Activity** on the lock screen and in the Dynamic Island: "Glasses connected" and, during a download,
  "Downloading <model>" with the percent. It needs a new target, `CyanStatusWidgetExtension` (a Widget
  Extension, sources in `ios/CyanStatusWidget/`), which the project file now contains and the app embeds.

Nothing of this could be compiled on Linux, so this build is the first compile. Fix compile errors in the new
files directly and report each fix.

### What to do in Xcode

1. Pull 2.6.1 as in round 3 and open `ios/QCSDKDemo.xcodeproj`. The target list now has
   **CyanStatusWidgetExtension**. The `CyanBridgeKMPHost` scheme builds it automatically (the app depends on it).
2. **Signing.** Select CyanStatusWidgetExtension ▸ Signing & Capabilities:
   - Debug: Automatically manage signing, team `MZ7DJZ88T2`, bundle ID `com.fersaiyan.cyanbridge.StatusWidget`.
     Xcode registers that App ID on the first build (your account needs a role that can register App IDs; the
     xctest script already passes `-allowProvisioningUpdates`).
   - Debug-Free: your personal team, bundle ID `com.murilosampaio.cyanbridge.kmp.free.StatusWidget`.
   - Release: also automatic. The app's Release is signed manually with the "CyanBridge App Store" profile, so
     for a TestFlight upload either let Organizer sign automatically at export, or create an App Store profile for
     `com.fersaiyan.cyanbridge.StatusWidget` and switch the extension's Release to manual like the app.
   - No capability is needed: background downloads and Live Activities without push need no entitlement.
3. The extension's version (2.6.0, build 1) is set like the app's. When the app's Version or Build changes, change
   the extension's too, or App Store Connect warns.
4. Check that `ios/CyanBridgeKMPHost/CyanStatusAttributes.swift` has **both** targets ticked (File inspector ▸
   Target Membership: CyanBridgeKMPHost and CyanStatusWidgetExtension). The app starts the Live Activity with it,
   the extension draws it.
5. The app's `Info.plist` has `NSSupportsLiveActivities = YES` (already committed).

If Xcode says the project is damaged, or the new target does not build for a reason you cannot fix, put the
project file back with `git revert 5eb5eca6` (the commit "iOS widget target", which only touches the project
file) and add the target by hand: File ▸ New ▸ Target ▸ Widget Extension, Product Name
`CyanStatusExtension`, tick "Include Live Activity", untick "Include Configuration App Intent" and "Include
Control", Embed in `CyanBridgeKMPHost`. Delete the Swift files Xcode generated in it (Move to Trash), add
`ios/CyanStatusWidget/CyanStatusWidgetBundle.swift` and `CyanStatusLiveActivity.swift` to the new target only,
tick the new target for `CyanStatusAttributes.swift`, set its iOS Deployment Target to 17.2 and its bundle ID to
`com.fersaiyan.cyanbridge.StatusWidget`. Also add `ModelDownloadSession.swift`, `StatusActivityController.swift`
and `CyanStatusAttributes.swift` to the app target if they are missing there. Report what you did.

### Test checklist (a real iPhone; the Dynamic Island needs an iPhone 14 Pro or newer)

Delete CyanBridge from the iPhone first, so the notification prompt shows.

1. **Prompt.** Settings ▸ Local ▸ download a model of 1 GB or more. About 2 s later iOS asks to allow
   notifications: allow. (Glasses paired later also trigger it if it was never asked.)
2. **Background download.** While it downloads, lock the iPhone for 3 minutes, then open the app: the download
   went on (the percent is much higher than when you locked it, or the model is installed).
3. **Lock screen.** While downloading, the lock screen shows the CyanBridge card: glasses state and
   "Downloading <model>" with a bar and percent. The Dynamic Island shows the glasses icon and the percent. The
   percent stops moving while the app is suspended; that is expected (it catches up when the app runs).
4. **Finished in the background.** Start a download, go to the home screen, wait until it ends: a "Model ready"
   notification arrives, and Settings ▸ Local shows the model installed. Make a download fail (turn on Airplane
   mode for a minute while it runs in the background, or remove the Hugging Face token for a gated model): a
   "Model download failed" notification.
5. **App terminated by iOS.** Start a download from Xcode, go to the home screen, then press Stop in Xcode (this
   kills the app without cancelling the download). Wait: iOS relaunches the app in the background when the
   download ends, and "Model ready" arrives without opening the app.
6. **Swipe-kill.** Start a download, swipe CyanBridge away in the app switcher (iOS cancels the transfer), open
   it again: the download continues by itself, from about where it stopped (log: `ModelDownloadSession:
   resuming`).
7. **Glasses, app in front.** Connect the glasses: the lock-screen card shows "Glasses connected" and the family
   (HeyCyan...). No notification while the app is open.
8. **Glasses, app in background.** Lock the iPhone. Turn the glasses off: about 5 s later "Glasses disconnected"
   (with sound). Turn them on: "Glasses connected" (silent, and only once a minute has passed since the last one).
   Turn them off and on again within 5 s: no notification. Opening the app removes the glasses notification.
9. **Dismiss.** Swipe the lock-screen card away: it stays away until the glasses connect again or another download
   starts. With the glasses off and no download, the card ends by itself.
10. **Settings off.** iOS Settings ▸ CyanBridge ▸ Live Activities off, and Notifications off: nothing is shown,
    everything else works.

Send Akio the result of each item, plus the log lines with `IosStatusPresence`, `ModelDownloadSession`,
`StatusActivity`, `IosLocalModels` and `LocalModelReadiness` (Settings ▸ Send debug logs, or
`Documents/cyanbridge-debug.log`). Screenshots of the lock screen and the Dynamic Island help.
