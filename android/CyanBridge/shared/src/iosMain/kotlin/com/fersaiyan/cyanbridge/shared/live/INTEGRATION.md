# Gemini Live on iOS: wiring it in

Everything Live needs is in `com.fersaiyan.cyanbridge.shared.live` (commonMain: protocol, engine,
policies; iosMain: WebSocket, audio, entry point, UI). Nothing calls it yet. The lines below
connect it. Each block names the function to put it in, because the files are still changing.

Entry point: `IosGeminiLive` (start / stop / offerGlassesPhoto / state). Phrase matcher:
`LiveVoiceCommand.isStartLive(transcript)`. UI: `IosGeminiLiveOverlay()`.

## 1. IosAppController.kt: start Live, photos, wake word while Live runs

Add one helper to the class:

```kotlin
/** Gemini Live with the selected glasses' AI photo as its camera (HeyCyan: QCSDK AI-photo mode). */
fun startGeminiLive(openingPrompt: String? = null, photo: LivePhoto? = null): Boolean = com.fersaiyan.cyanbridge.shared.live.IosGeminiLive.start(
    scope, imageProvider = selectedDevice.takeIf { it.canTakeAiPhoto }?.let { device -> suspend { device.requestAiPhoto() } }, openingPrompt = openingPrompt,
    openingPhoto = photo, deviceClass = selectedDeviceClass,
)
```

`photo` is the question's photo still on its way (`SpokenQuestions.startLive`): Live starts at once
and opens with it when it arrives within its wait, without a second shutter. `deviceClass` picks the
default Live images choice (`LiveVisionChoice`) and the visual hold (6.5 s on HeyCyan).

First line of `answerGlassesPhoto(bytes)` (photos go to Live while it runs, never to a second image question):

```kotlin
if (com.fersaiyan.cyanbridge.shared.live.IosGeminiLive.offerGlassesPhoto(bytes)) return
```

First line of `onGlassesAiVoice()` (a voice question would open a second microphone on top of Live):

```kotlin
if (com.fersaiyan.cyanbridge.shared.live.IosGeminiLive.isRunning) { PlatformLogger.i(ASSISTANT_TAG, "Wake word during Gemini Live: ignored"); return }
```

In the `GlassesAssistant(...)` constructor call, pass the new hook from step 2:

```kotlin
liveCommand = { text -> com.fersaiyan.cyanbridge.shared.live.LiveVoiceCommand.isStartLive(text) && startGeminiLive() },
```

## 2. GlassesAssistant.kt: "Hey Cyan, modo live"

Add a constructor parameter, then one line in `answerVoiceQuestion()` right after
`val question = voice.listen(settings.voiceQuestionListeningMs)`:

```kotlin
/** A transcript that starts Gemini Live instead of being answered; true when Live took over. */
private val liveCommand: ((String) -> Boolean)? = null,
```

```kotlin
if (question != null && liveCommand?.invoke(question) == true) return // Gemini Live owns the audio now
```

Return before `voice.releaseAudio()` and before any answer: Live reconfigures the still-active
PlayAndRecord session. Deactivating it first would make iOS refuse to start recording again when
the phone is locked. Android has no phrase match: its decision model routes "modo live" with a
`[live]` tag. If iOS later uses `SpokenQuestionFlow`, make its LIVE route call the same hook.

## 3. IosHeyCyanGlasses.kt: no hotspot join while Live runs

In `askAboutCameraButtonPhoto`, the camera button's Wi-Fi download joins the glasses' hotspot. That
takes the phone's internet away and kills the Live socket. Android had the same problem
(`InternetRoute`). Change the `triedWifi` line to:

```kotlin
val triedWifi = CAMERA_BUTTON_PHOTO_OVER_WIFI && hotspotJoinPossible && !com.fersaiyan.cyanbridge.shared.live.IosGeminiLive.isRunning
```

The button then falls back to an AI photo, which reaches Live through step 1.

## 4. UI: status card and an entry point

`MainViewController.kt`, in `IosCyanBridgeApp`, right after `DeviceBindOverlay(controller)` in the
main Box:

```kotlin
com.fersaiyan.cyanbridge.shared.live.IosGeminiLiveOverlay()
```

The card floats over every screen while Live runs: Connecting, Listening, Speaking or Ended,
transcripts, photos sent, audio route and a Stop button. It disappears 8 s after the end.

For the Settings or dashboard entry, a button anywhere `controller` is reachable. For example, wrap
`proSubscriptionContent` in `MainViewController`, or add it to `IosProSubscriptionDestination`:

```kotlin
Button(onClick = { controller.startGeminiLive() }, enabled = !IosGeminiLive.state.collectAsState().value.active) { Text("Start Gemini Live") }
```

## 5. Who may start Live

The rules mirror Android: Live needs a signed-in CyanBridge account (`IosProAccountPlatform.apiToken()`).

- Without an account, Live says "Sign in to CyanBridge in the app to use Live." and ends.
- Every mode connects to Google directly with a short-lived token for one window (about 5 min).
  Live fetches the next window's token 25 s ahead and moves to it 15 s before the expiry (or on
  Google's goAway, after Gemini's turn) with the resumption handle; the microphone keeps running.
- A free account gets Free: 25 min/day. Older servers without direct Free tokens still get the Free
  proxy (5 min per session, no reconnect).
- Paid plans (`cheap`, `standard`, `max`) get Economy by default
  (`AssistantPrefs.GeminiLive.proEconomy`). They get Private only when Economy is off. A full
  Economy is served on a Private token at the Economy price; Live says so once.

To offer Live only to Pro, guard `startGeminiLive()` with:

```kotlin
if (!IosProAccountPlatform.isSignedInAndActive) return false
```

## 6. Audio hand-off with the assistant (background-audio work)

- `IosGeminiLive.restoreAudioRoute` defaults to null. Live then deactivates the session with
  NotifyOthersOnDeactivation and sets Ambient, exactly like `IosChatPlatform.releaseAudioSession()`.
  If the background-audio change needs its own restore, set it once at app start, for example
  `IosGeminiLive.restoreAudioRoute = { IosChatPlatform.releaseAudioSession() }`.
- The assistant must not touch the session while `IosGeminiLive.isRunning`. Steps 1 and 3 cover the
  wake word and the camera button.
- Info.plist already has `UIBackgroundModes audio`. Consider making `NSMicrophoneUsageDescription`
  mention Live, because the microphone then streams to Google. For example: "CyanBridge uses the
  microphone for voice questions and Gemini Live conversations you start."

## Options (`IosGeminiLive.options`, read at each start)

- `vision` (from the shared Live images choice, `LiveVisionChoice.photoSettings(deviceClass)`):
  - Live video (Android value 3) is the default. HeyCyan and EyeVue open it without being asked; other glasses only when
    the user picked it. The modes below are the photos Live takes without video.
  - `EVERY_TURN` (Android value 2, and HeyCyan and EyeVue without video): a still each time the wearer starts speaking.
    On direct sessions it goes in as a labelled part of the user's turn; the end of the turn is held
    until Gemini had it for 800 ms (at most 3 s, HeyCyan 6.5 s, after speech ends).
  - `INTERVAL` (other glasses without video): one photo every 30 s. The
    minimum is 20 s, because each HeyCyan AI photo plays the shutter sound and takes about 4 s.
  - `OPENING`: one photo when Live starts (Android's "only the first image" is retired).
  - `OFF`: no photos.

  Photos from the glasses button always go in. A session takes 20 images (the old proxy 10), and
  Live keeps 2 of them for the button; reaching the cap is announced once.
- The microphone streams from the start: up to 5 s said before Gemini's setup is sent right after
  it, never the "Initializing Live" cue or its 1 s tail.
- `echo` (iOS default `HALF_DUPLEX`): the echo gate turns the microphone into silence of the same
  length while Gemini's reply plays, plus a 1 s tail, so Gemini's voice never comes back as a
  question. Over HFP there is no echo cancellation: voice processing switched the session to VoiceChat
  and stopped the engine on the M02. `FULL_DUPLEX` allows interrupting Gemini mid-answer (barge-in).
  If you try it, watch for `Gemini interrupted; local speech energy=false`, which means Gemini is
  interrupting itself.
- `audio.voiceProcessingOnPhoneMic` (default false): Apple's echo cancellation, only on the iPhone
  microphone fallback. It is never used over HFP.
- `spokenCues` (default true): "Inicializando o Live.", "Live encerrado." and the failure notices.
- `logTranscripts`: debug only.

Logs (Console or `Documents/cyanbridge-debug.log`):

- `GeminiLive`: session.
- `GeminiLiveIos`: start and stop, app state, background task.
- `GeminiLiveAudio`: route, engine, HFP.
- `GeminiLiveSocket`: WebSocket.

### Reading a device run: does audio flow?

1. Session and engine start:
   - `GeminiLiveAudio: Live audio begin … session PlayAndRecord/Default … inputs=[…]`.
   - `Session already PlayAndRecord/Default with Bluetooth: kept as is (no category change)`. After
     a voice question there should be no `category change` route notice.
   - `Capture start #1 (begin): input=GLASSES voiceProcessing=false | session …`.
   - `Live audio engine #1 started: input 16000 Hz x1 f32 … voiceProcessing=false running=true`.
2. Audio flowing, within 1.5 s:
   - `First microphone buffer N ms after engine #1: … stride=… from M02_3300 (BluetoothHFP)`.
   - `Microphone OK (start #1): first buffer N ms after the start on GLASSES`.
3. If not, every capture supervisor step is logged:
   - `Capture step: engine not running after route change (…) -> restart on GLASSES in 200 ms (start #2)`.
   - `Capture start #k: input format 0 Hz (…); retry 1/3 in 400 ms`.
   - `Capture start failed (…); next attempt on … in … ms`.
   - `No microphone audio for … ms: switching to the glasses' other HFP input`.
   - `No glasses microphone audio for … ms: switching to the iPhone microphone`, then
     `Switched to the iPhone microphone`. The status card shows it too. This happens at most about
     8 s after the last audio.
   - `Capture gave up after N starts: …`, about 8 s later, and the session ends with an error.
4. A stall after audio flowed shows as `Microphone stalled: no buffer for … ms`, then a restart. The
   `Route change …` and `Audio engine configuration change (ours=…)` lines only wake the supervisor.
5. Every 5 s, `GeminiLive: Mic 5s: buffers=… usable=… … max=… dBFS mean=… dBFS total=… [input=GLASSES healthy=true engineStarts=… engine=#… running=true vp=off phoneMic=false] | engine packets=+… sent=+… (packets_sent=… input_ms=…) capture=… echo=HALF_DUPLEX speaking=…`.
   - **buffers = 0**: the tap is dead; the supervisor lines say why.
   - **silenced > 0 while speaking=true**: the echo gate sends silence while Gemini talks (and for 1 s after).
6. At the end: `GeminiLive: Live session summary: … mic_packets=… packets_sent=… input_ms=… output_ms=… images=… model_turns=… interruptions=… echo=… capture=[…]`.
7. Opening photo:
   - `Live opening turn image=true … after N ms` when it came within 6 s.
   - Otherwise `Opening photo not in after 6000 ms`, then
     `Opening photo arrived late (N ms, B bytes); sending it as visual context`, or
     `Opening photo never arrived` after 20 s.
