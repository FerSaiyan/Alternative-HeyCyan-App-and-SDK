# CyanBridge iOS: meeting notes with Parakeet and speaker labels (Mac build notes)

For the person, or the coding agent, building on the Mac. The Linux box that wrote this change cannot
compile Swift. The Kotlin side was compiled for iOS there (`:shared:compileKotlinIosArm64`). The Swift
side below has never been compiled.

Branch: `fix/plugin-ux-1211`

## What changed

Meeting notes on iOS now work like Android's:

- **Transcription.** The app uses Parakeet-TDT v3 on the iPhone, through the app's LiteRT bridge on the
  CPU, for its 25 languages. These are the same Hugging Face files as Android: a 595 MB int8 encoder and a
  split decoder.
  - On Local, the files download by themselves on Wi-Fi when the first meeting is transcribed.
  - On Pro, Parakeet is used only when it is already installed. Otherwise Pro uses the account's relay
    speech-to-text: `/api/pro/transcribe`, then `/audio-query`. The old unauthenticated `/transcribe` is
    no longer used.
  - Without Parakeet and without Pro, Apple's recognizer is used, in 50 s parts.
- **Speaker labels.** With timed words (Parakeet, or the relay's model), the WeSpeaker voice-profile model
  tells speakers apart. The speaker that matches the user's voice enrollment is labelled "You".
- **Media.** Each recording card now shows:
  - readable details ("36 s · iPhone Microphone");
  - "Open note";
  - a failure in red with "Retry";
  - "Transcribing" while meeting notes run in the background.
- **Failures are kept.** A failed summary still saves the note with the transcript and the reason.

## Swift changes to compile (two files)

1. `ios/LiteRtModels/Sources/CyanLiteRtModels/CyanLiteRtRunner.swift`
   - New methods: `openCpu(path:threads:)`, `signatureIndex(handle:key:)`, `inputNames/outputNames(handle:signature:)`
     and `runSignature(handle:signature:inputs:)`.
   - `Session.init` gained `threads:` and `strict:`:
     - `threads > 0` adds `CpuOptions().setNumThreads(threads)` to the options.
     - `strict: false` skips the "one float32 input" rule, so `run()` throws instead for such sessions.
   - Per-signature buffers are created on first `runSignature` and released in `close()`.
2. `ios/CyanBridgeKMPHost/LiteRtModelBridgeImpl.swift`: implements the five new `LiteRtModelBridge`
   methods of the Kotlin interface (`shared/src/iosMain/.../litert/IosLiteRtModels.kt`).

**If it does not compile:**
- **`CpuOptions` / `setNumThreads`.** Taken from the LiteRT-Swift sources (`Sources/LiteRT/CpuOptions.swift`
  at the Nov 2026 head, not the 2.4.0 tag). If 2.4.0 lacks it, delete the `if threads > 0 { ... }` block in
  `Session.init`. The default thread count is fine.
- **Signature APIs.** These are `signatureKeys()`, `inputCount/outputCount(signatureIndex:)`,
  `inputName/outputName`, `createInputBuffers/createOutputBuffers(signatureIndex:)` and
  `run(inputs:outputs:signatureIndex:)`. If one is named differently in 2.4.0, use the 2.4.0 name. Keep the
  same behaviour: inputs and outputs are in signature order, as raw bytes.
- **Kotlin/Objective-C bridging types.** Kotlin `Long` becomes `Int64`, `Int` becomes `Int32`,
  `List<String>?` becomes `[String]?`, and `List<NSData>` becomes `[Data]`. If Xcode reports a protocol
  mismatch, change the signature types to match the generated header; leave the method bodies as they are.

## Test on an iPhone (6 GB RAM or more: Parakeet is skipped below about 5.5 GB)

1. Enroll a voice profile (Settings ▸ Voice profile). Turn on Spark Meetings and leave "Label speakers"
   on.
2. **Pro, Parakeet not installed.** Record about 40 s with two people talking, then stop.
   - The card shows "Transcribing" and then "Open note".
   - The note says "transcribed by cloud speech-to-text".
   - With speaker labels, the note shows "You" and "Speaker 1".
3. **Local, on Wi-Fi.** Record and stop a meeting.
   - A "Parakeet" download notification appears, about 600 MB.
   - That meeting falls back to Apple's recognizer. After the download, Retry it: the note now says
     "Parakeet on this iPhone" and has speaker labels.
4. **Pro with Parakeet installed.** The note should say Parakeet, not cloud.
5. **Failure.** Put the phone in airplane mode on Pro (no Parakeet) and record. The card shows
   "Transcription failed: ..." in red with "Retry". Retry once the network is back.
6. **Long meeting.** Record 10 minutes or more. The transcript must not be empty. Watch memory in Xcode:
   Parakeet runs 300 s parts.
7. In the debug log, `IosParakeet` lines report open times and probe results. A crash while opening is
   remembered for the build, and Parakeet is then skipped on the next launch.

Known limit: iOS gives a background task only about 30 s. If the app is sent to the background during a
long transcription, the job can be cut off. The card then says the transcription was interrupted, with
Retry.
