# Decision-model question routing and voice profile

Updated: 2026-10-24 on the retired `heycyan-eyevue-tunebuds-protocol-fixes` branch; merged into
`cyan-refactor` on 2026-10-26. Since that merge, the routing mode, web engine and vision-assistance
choice are typed preferences (`AssistantPrefs.QuestionRouting`, `AppPrefs.Accessibility`), and
enrollment records through `AudioSessionCoordinator` like every other microphone capture.
The voice profile part was rewritten on 2026-12-06 (branch `feat/voice-filter-android`): "Answer only
my voice" now gates questions, Gemini Live and spoken approvals, and labels captions; see
[What "Answer only my voice" checks](#what-answer-only-my-voice-checks).

## Goals

1. Let a decision model choose how a glasses voice question is handled: answer, look with the
   camera, act on the phone (local agent), start Gemini Live, or ignore it. This is the default
   whenever the answering model hears audio; on-device STT is only a fallback.
2. Enroll the wearer's voice during onboarding (three short phrases in the app language),
   so a speaker-verification model ignores other people ("Answer only my voice", on by default
   once enrolled).

## Question routing

`Settings → AI & automation → Question routing` (`QuestionRoutingPrefs`, shared enum
`QuestionRoutingMode`, default **SMART** since 2026-10-24):

| Mode | Voice question (wake word / AI button, voice route) |
|---|---|
| **SMART** (default) | If the answering model hears audio (local Gemma 4 LiteRT/GGUF, or an audio-capable Pro model): the spoken decision below. Otherwise Classic |
| CLASSIC | On-device STT first, then the transcript router (`AssistantRequestRouter`); untranscribed audio goes straight to the model |
| SHADOW (debug) | Classic, plus the old `QUESTION_DECISION_SHADOW` log for transcripts |

A photo-mapped wake and the photo button take the photo and record the question in parallel. In
SMART mode on the local model (LiteRT, llama.cpp) that photo question goes through the same decision
(next section); Classic mode, a transcribed (STT) question, the Pro relay and Gemini Live keep the
single answer: photo + the recording in one request (system instruction, bare audio), no decision.

### Photo questions with the decision (SMART, 2026-11-23)

`ImageQuestionFlow.runDecisionPhotoQuestion` → `SpokenQuestionFlow.runWithPhoto(recording, photo)`:

```text
system = the spoken questions' turn (glasses instruction + route tags), identical, so the LiteRT-LM
         prefill cache (CPU clone / GPU-NPU spare) serves it for both kinds of question
photo in first (or both together): decide with the photo attached
  user = time, photo, PHOTO_QUESTION_NOTE ("…so you can see what I'm looking at. Don't reply [camera]…"), recording
  photo first: [time, photo, note + "My question comes next."] "OK." (prefilled while they speak) | [recording]
  [camera] = an answer about this photo (Gemma 4 E2B still starts most visual replies with "[camera]\n[answer] …");
  a bare [camera] gets one more turn ("answer from the photo you have")
recording in first: decide on it alone, exactly like a spoken question, while the photo transfers
  [camera] waits for the button's photo (no second photo) and answers with it in the conversation;
  every other route acts before the photo is in
reply  = [answer] (streams to speech as written)  [search] <q> (the photo stays in the conversation)
         [phone] <task> (only if LocalAgentController.unavailableReason == null, else answered)
         [live] (Gemini Live opens with the photo)  [ignore]
follow-ups (5 s window) = spoken decision turns in the same conversation; [camera] takes a new photo
```

Deciding on the recording with the photo's turn after it (the 2.5.1 recording-first prefill) made Gemma
answer the photo instead of the question (host probe: plain/time/ignore 0/9 → mostly [camera] or a
description), so that order is decided on the recording alone.

The note goes with the photo (`GenerationConfig.photoNote`, message role `photo_note`), not in the system
turn. Scored on the host with `eval_spoken_route_tags.py --mode image` and on the phone/AVD with
`PhotoQuestionPrefillTest` (`decide_*` modes).

### Since 2026-11-23 (branch `251-routing-followups`)

- **Two system turns:** with `[phone]` when the Local Agent can run phone tasks
  (`LocalAgentController.unavailableReason == null`), else `SPOKEN_DECISION_ROUTES_NO_PHONE` (phone requests
  are answered "I can't control your phone"). The one in use is the cached one; `SpokenSystemTurnPrimer`
  re-primes it in the background when phone control is toggled, Tasker is installed/removed, or the app
  resumes with a different setup. `[phone]` without an agent is still answered as a safety net.
- **Plugin tags (2026-12-05, branch `feat/plugin-voice-tags`):** while a native plugin is on in Plugins and the
  selected glasses support it (`PluginVoiceCommands.offered`), its tag joins the route list (rule before
  `[ignore]`, example before the Live examples, plus one "stop" example): `[walk] start|stop` (Walking Aid),
  `[captions] start|stop` (Live Caption Relay), `[translate] start|stop` (Hands-Free Translator),
  `[notes] start|stop|summary` (Meeting Spark Notes) and `[remind] <task>` (Remind Me, formerly Errand Brain; ids and
  prefs keep the old name; the tag was `[errand]` until 2026-12-06: alarms, timers, reminders and to-dos, the task in a
  few English words with its time, e.g. "Alarm tomorrow 6 AM", "Call Ana in 1 hour"; while Remind Me is on, `[phone]`
  no longer lists timers and alarms). Remind Me has no listening service or microphone of its own (removed 2026-12-06):
  its list is filled only from `[remind]` (`RemindMe`, no cloud call). "in N minutes/hours" makes a reminder
  (`ErrandBrainSpokenTask`): with the Local Agent able to run phone tasks it becomes a Clock alarm through the agent,
  else an inexact app alarm that is rescheduled after reboot/update (`RemindMeRescheduleReceiver`) and spoken on the
  glasses when due. The list is shown and edited in Remind Me's settings. While a plugin runs, the decision's user turn
  carries "Running now: …" after the clock (`runningPluginsInstruction`); without it stops were almost never routed.
  Hands-Free Translator and Live Caption Relay translations follow Local Models vs Pro (`PluginTextModel`, the same
  `MediaInferenceRoutingPolicy` as Meeting Spark Notes). Turning a plugin on in Plugins only enables
  it; the voice command or the glasses-tab shortcut starts and stops it, and the shortcut's Stop keeps it on.
  `SpokenSystemTurnPrimer` keys the cached turn on phone + plugin set and re-primes on every switch (Plugins list,
  plugin settings, shortcut). A plugin tag for a plugin that is off is answered "Turn on X in Plugins first".
  The spoken replies are in `strings_plugin_voice.xml` (9 locales). Prompt text:
  `ImageQuestionDefaults.PluginRoute`; host scores in the worklog (2026-12-05).
- **Pro relay** (website PR #27): photo and voice questions use the same decision. The route list is in
  `system_context` (up to 8000 chars), the time and photo note in `turn_note`, and the reply ends with a
  `[heard] <question>` line that the app removes. Follow-ups send the conversation as `history` and resend the
  conversation's photo (`RelayConversation`, `PHOTO_RESENT_NOTE`). There is no streaming on the relay.
- **Streaming:** local `[answer]` replies (voice and photo) speak phrase by phrase while they are written.
- **`[live]` from a photo question** starts Live at once. The photo opens the session if it comes within 7 s
  (`GeminiLiveOpeningImage`); otherwise Live goes on with the plain prompt.

### Spoken decision (SMART)

```text
record once → model hears the recording; system = glasses instruction + route tags + clock
reply starts with a tag (shared/assistant/SpokenDecision.kt), the app acts as soon as it is written:
  [answer] <answer>   → spoken
  [camera]            → "Okay. I'll check what you see." + photo; the same recording is answered with it
  [phone] <task>      → local agent (Tasker); it confirms calls/messages/email/alarms by voice first
  [live]              → Gemini Live
  [search] <query>    → answered without web access for now (lookups not built yet)
  [ignore]            → silence (talking to someone else, "never mind")
  [walk] [captions] [translate] [notes] [remind] → that plugin, only offered while it is on (see above)
no or unknown tag → the whole reply is the answer; stray tags are never spoken
```

- Engine-agnostic: the tags are prompt + parser, so the same flow runs on LiteRT, llama.cpp and the
  Pro relay (`/audio-query` with `spoken_question`). Generation stops as soon as a non-answer route
  (and its one-line payload) is written.
- Prompt text: `ImageQuestionDefaults.SPOKEN_DECISION_ROUTES`, scored on the host with
  `tools/benchmarks/eval_spoken_route_tags.py` (greedy tag + tag probabilities) and on the phone with
  `QuestionPromptProbeTest` (variant `route2` is the earlier zero-shot layout).
- Phone tasks were previously reachable only through the transcript router (EXECUTE_UI_TASK); they
  now come from the decision model. Voice-driven app setting changes are not implemented.
- Superseded: the decide-once flow (`⊲A⊳`/`⊲B⊳` after a `Q:` line, `DecideOnce.kt`, LiteRT only) is
  no longer called by the app; its engine code stays for `QuestionPathBenchmarkTest`.

The transcript router (`AssistantRequestRouter`: on-device STT text → regex tables → single-token →
JSON classifier) is **deprecated for glasses questions** and remains only for models that cannot hear
audio (and Classic mode). On the Fold6 it misrouted most visual questions (3/10) and on-device STT
packs existed for only en and pt-BR.

### Evidence (decide-once era, 2026-10-22/23; glasses_questions_v1: 252 questions, 9 languages, stock TTS voices)

Host, zero-shot Gemma 4 E2B QAT (bf16, transformers), decision only
(`tools/benchmarks/eval_glasses_question_routing.py`, results in
`/mnt/seagate/ML/cyanbridge-glasses-questions-20261022/eval/`):

| Decision input | visual, no photo | plain, no photo | visual, photo | plain, photo |
|---|---|---|---|---|
| Transcript text (generic 2-option menu, both orders) | 92/108 | 107/108 | 108/108 | 98/108 |
| Raw audio, same menu | 13/108 | 108/108 | 108/108 | 21/108 |
| Model writes the question from audio, then decides on it | 84/108 | 106/108 | 108/108 | 87/108 |
| v3: audio, `Q:` turn then separate decision turn, greedy | 108/108 | 38/108 | – | – |
| v3 with label scores and threshold 0.98 (needs the JNI scoring patch) | 96/108 | 106/108 | – | – |

From raw audio alone the decision follows the photo's presence, not the question. Deciding after
the words are written down (by Android STT or by the model itself) is what works.

Pixel 9a AVD, stock `gemma-4-E2B-it.litertlm` on CPU, app decide-once (v2 prompt), test families
en + pt-BR: 4/4 visual → camera, 6/6 plain → answer, correct answers in both languages; ambiguous
"tell me more about this" → answer (made up a reply); 1/12 answer turns lost the question. AVD CPU
timings: decision ≈ 9–10 s, total ≈ 17 s answer / 30–37 s camera (Fold6 numbers pending).
Full dev+test on-device run: see worklog.

### Next steps for the decision model

- Raise zero-shot accuracy per class to ≥ 90 % on GPU and NPU (host + `QuestionPromptProbeTest`),
  weakest so far: camera (3/8) and ignore (0/8) on the Fold6 GPU, live untested on the phone.
- If prompting stalls: a small LoRA on the multilingual audio fixtures (visual/plain/web/time from
  glasses_questions_v1, `questions_action_ignore_draft.jsonl`, `questions_live_draft.jsonl`), merged
  into the answer model; or tag-probability thresholds via the LiteRT scoring patch.
- Ignore: combine with the voiceprint (another speaker → ignore) instead of relying on the model.
- `[search]`: the "Live info lookups" route (bundled holidays, opt-in relay search).
- Voice-driven app settings as typed operations (the `bounded-specialist-v3` contract).

## Voice profile

### Enrollment UI

`VoiceEnrollmentScreen` is in `:shared` commonMain, beside `FeatureOnboardingScreen`, so iOS
can reuse it. It uses stable Compose and Material 3 only; the app is not on the Material 3
Expressive alphas. The expressive feel comes from springs:

- the voice shape's corners, scale and rotation spring between idle, listening and done;
- a halo breathes and follows the microphone level;
- the phrase pills stretch;
- the record button squishes its corners while pressed.

Phrases and strings come from compose resources in all 9 app languages, so they follow the
app language. Each phrase is about 3 s, which yields 1–2 two-second windows. All three are
realistic glasses queries, so they match the runtime speech.

Android host: `VoiceEnrollmentActivity` and `VoiceEnrollmentViewModel`. It is onboarding
step 4 of 5 (between optional features and open source), and Settings → Voice profile opens
it standalone (enroll, enroll again, delete).

Per phrase:
1. Explicit consent switch and the RECORD_AUDIO permission. The capture chain matches
   `AudioQuestionRecorder`: `VOICE_COMMUNICATION`, 16 kHz mono, RMS ≥ 250 counts as voiced.
2. Quality check: no speech, < 1.2 s voiced, or > 1 % clipped samples → retry.
3. After three phrases, if the model is installed, a leave-one-out check: any phrase whose
   cosine to the template of the others is < 0.35 (uncalibrated) is recorded again.
   This catches someone else speaking a phrase.
4. Commit. Phrases are written to `pending/` and only replace the old profile on completion,
   so an abandoned re-enrollment keeps the previous profile.

### Storage and privacy

`noBackupFilesDir/voiceprint/`, which is excluded from auto-backup, device transfer and the
Tasker/Syncthing mirror. It holds:
- `phrase-N.pcm`: raw 16 kHz PCM. It is kept so the template can be rebuilt for another
  model or variant without enrolling again; CPU and NPU WeSpeaker embeddings differ
  (cos ≈ 0.97).
- `enrollment.properties`: language, input route, consent time.
- `template-<modelId>.bin`
- `observations.csv`: numbers only, last 500.

It is deleted from Settings → Voice profile → Delete, and by Clear local data. Nothing is
logged except scores. *Follow-up:* encrypt with the Keystore key like the Memory Vault.

### Model

`SpeakerModels.DEFAULT = WESPEAKER_INT8` (`wespeaker-resnet34-lm-2s-int8w`, 11.6 MB, 256-d) on the CPU.
`SpeakerModels.preferred` picks the phone's NPU or GPU build when there is one and it loads; a build that
fails to load is marked broken and the next one is used (same template for NPU and GPU, see
`VoiceProfile.withEmbedder`). ECAPA (`ecapa-spkrec-voxceleb-2s`) stays cataloged. Switching models rebuilds
the template from the stored phrases. Thresholds per model (`SpeakerModelSpec`): WeSpeaker int8 blocks below
0.21 and is sure of the wearer at 0.44; in between is "uncertain" and answered. Fitted in
[AUDIO_SPEAKER_FILTER.md](AUDIO_SPEAKER_FILTER.md).

### The check (`VoiceProfile.check`)

One check scores up to 3 two-second windows (`SpeakerGatePolicy`: at least 500 ms voiced and 0.8 s of
trimmed speech, tiled to one window when shorter) against the template. It returns `answer=false` only for a
confident other voice (`not_wearer`); everything else fails open: `too_short`, `model_missing`,
`not_enrolled`, `template_failed`, `uncertain`, `error`. Each call logs one numbers-only line,
`SPEAKER_GATE flow=<flow> model=… answer=… reason=… score=… windows=… speechMs=… elapsedMs=…`, and appends the
numbers to `observations.csv`. `VoiceProfile.filterActive` = enrolled and the "Answer only my voice" switch on.

### What "Answer only my voice" checks

Everything below applies only while `filterActive`. With the switch off, or no profile, nothing is checked
and every surface behaves as before.

| Surface | With the filter on | Flow name in the log |
|---|---|---|
| Glasses voice and photo questions (wake word, AI button, dashboard test), follow-ups | The recording is checked while it is transcribed. Another voice: no transcript, model or provider call; the "Not your voice" cue (`ImageQuestionDefaults.notWearerCueForLanguage`) is spoken. | `voice`, `image` |
| Walking Aid's spoken goal (`askShortAnswerCaptured`) | Same check; another voice is told apart from silence. | `voice` |
| Gemini Live (free relay and Pro, every input: phone mic, glasses SCO, Mentra/EyeVue/HeyCyan/TuneBuds SDK audio, external PCM) | Hold-then-burst gate, see below. Another voice, and Gemini's own voice echoed into the microphone, never reach Live. | `live` |
| Local Agent spoken approvals, Studio Bridge approvals | The reply is recorded on the question microphone and route, checked, then transcribed on the phone. Another voice neither approves nor denies: the not-your-voice cue is spoken and the approval keeps waiting (its own timeout still applies). | `approval` |
| Hands-Free Translator, Live Caption Relay | **Applies whenever a profile is enrolled**, whatever the "Answer only my voice" switch says (owner, 2026-12-07). Captions leave the wearer's own phrases out; the translator does not translate them, or in two-way mode translates them for the other person (below). Other and uncertain phrases behave as before. | `translator`, `captions` |
| Tasker voice route, phone assistant | **Not checked.** The question is handed to the other app before CyanBridge records anything. Settings → Voice profile and the enrollment screen say so. | – |
| Other voice plugins (Mentra mini-apps, Oral Lesion bench), meeting recordings | Not checked (meetings label speakers with their own diarization). | – |

#### Gemini Live: hold-then-burst (`LiveSpeakerGate`, shared commonMain)

The single choke point is `GeminiLiveClient.sendPcm`: every input route reaches it (after the echo gate where
the route has one, before the pre-setup buffer). The gate is a pure state machine; the client runs the checks
off the audio thread.

```text
IDLE      silence goes out unchanged (the last 200 ms are kept as scoring pre-roll)
  │ a 20 ms frame at RMS ≥ 250 (the question endpoint's threshold)
HOLDING   nothing is sent; audio is held
  │ ≥ 500 ms voiced and ≥ 0.8 s trimmed speech → one VoiceProfile.check(flow=live) on Dispatchers.Default
  ├─ wearer / uncertain / error  → the held audio goes out at once in one burst → PASSING
  ├─ confident other voice       → the held audio is replaced by silence of the same length → BLOCKING
  ├─ 640 ms of silence before it could be scored → flush (fails open) → IDLE
  ├─ no answer 1.5 s after the check started → flush (fails open) → PASSING
  └─ still unscorable after 2.5 s held (sparse speech) → flush → PASSING
PASSING   live, chunk by chunk (no lasting delay); 640 ms of silence ends the utterance → IDLE
BLOCKING  every chunk is replaced by silence; 640 ms of silence → IDLE;
          after 2 s of continuous blocked audio the next voiced chunk is held and checked again
pause/stop (focus loss, reconnect, background) → held audio is flushed (fails open)
```

- Why silence instead of nothing while blocked: Live's server-side activity detection (on, 500 ms
  `silenceDurationMs`) keeps a continuous stream, so a turn it opened (on the pre-roll, or on the wearer just
  before) ends normally instead of waiting on a stalled stream, and the stream stays in step with the wall
  clock. Silence is already streamed between turns, so it costs nothing extra.
- Gap of 640 ms: just above Live's own 500 ms end of speech, so a held short reply ("yes") goes out with its
  trailing silence and Live ends the turn on arrival (~140 ms later than without the gate); pauses inside a
  sentence are shorter.
- Latency: a normal sentence by the wearer is held ~0.8–1.1 s (0.8 s of speech plus the check), then sent at
  once; Live reads the burst faster than real time, so by the end of the sentence there is no delay left. Only
  a barge-in by the wearer (~1 s) and replies too short to score (until the 640 ms gap) are slower.
- Re-check while blocked (2 s) is an addition to the owner's decision: without it, the wearer speaking right
  after another voice with no 640 ms gap, or in steady loud noise, would stay silenced until a gap.
- The speaker model is prewarmed when a Live session starts. Log lines (numbers only, tag `GeminiLiveClient`):
  `SPEAKER_GATE flow=live enabled=true` once per session, then per utterance
  `SPEAKER_GATE flow=live decision=pass|block|short|timeout|unscored|flushed holdMs=… burstBytes=… checkMs=…`,
  next to `VoiceProfile`'s own `SPEAKER_GATE flow=live … score=…` line.
- Tests: `LiveSpeakerGateTest` (shared), `GeminiLiveSpeakerGateClientTest` (app, Robolectric, through the real
  client and a recording socket), `LiveSpeakerGateHilTest` (device, fake Live server, real speaker model).
- Emulator run 2026-12-06 (Pixel_9a, WeSpeaker int8 CPU, LibriSpeech 2961 enrolled, `e2e_ls` clips): A_q1 wearer
  0.49 → pass, held 1.16 s, check 0.30 s; B_q2 (4507) 0.11 → block, 0 voiced packets reached the server; A_q2
  0.64 → pass, held 1.0 s. Packets at the end of each clip arrived ≤ 4 ms later than without holding (no lasting
  delay). B_q1 scores 0.26 on its first 0.8 s (uncertain, passes) and only 0.20 on the whole clip, so it is a
  borderline speaker for any length; longer onsets (1.0–1.2 s) did not separate it either.

#### Spoken approvals (`SpokenApprovalReplies`)

`ApprovalVoicePolicy.capture`: filter on **and** an on-device transcriber → `WEARER_CHECKED`; otherwise
Android's `SpeechRecognizer` as before. On-device transcriber = Android's on-device recognizer with the app
language installed (Android 13+, `OfflineQuestionTranscriber.installedLocale`), or Parakeet installed for the
language. The filtered path: `GlassesQuestions.recordApprovalReply` → `QuestionMicrophone.capture` (beep only,
`NO_CUE`; the approval already spoke its prompt) → check `flow=approval` → on-device transcript
(`OfflineQuestionTranscriber`, else Parakeet; never the relay). Filter on but no on-device transcriber: the
reply is not checked and the log says `SPEAKER_GATE flow=approval … unfiltered=true reason=no_on_device_transcriber`.
A one-word "yes" (under 500 ms voiced) is too short to score and is accepted (fails open, as for questions).

#### Translator and captions (`PluginPhraseRecognizers`, `SpeakerLabelledRecognizer`, `TranslatorPhrasePolicy`)

Labels need an enrolled profile (enrollment carries the biometric consent), Android 13+ and the on-device
recognizer with the language installed (`SpeakerLabelPolicy.labelsEnabled`). Then the app records the microphone
itself (same `ContinuousRecognition` session and Bluetooth route as `PluginVoiceRecognizer`) and feeds the on-device
recognizer through `EXTRA_AUDIO_SOURCE` as one segmented session. When a segment is recognized, the audio since the
previous segment (`PhraseAudioBuffer`; a next phrase already under way after a 300 ms pause stays for the next
segment) is checked: a confident match is "You", a confident other voice "Other", anything else unlabelled (a check
over 2 s gives no label). Otherwise (no profile, below Android 13, no on-device language) the shared
`PluginVoiceRecognizer` runs unchanged and nothing below applies. Other plugins that use it are untouched.

- **Live Captions:** "You" phrases are not shown, sent or saved; "Other" and unlabelled phrases are captioned as before.
- **Translator, default "Translate other people":** "You" phrases are not translated (no model call, nothing spoken or
  shown); "Other" and unlabelled phrases are translated as before.
- **Translator, "Two-way conversation"** (plugin settings, default off; read when the translator starts). Source
  setting = their language, target = yours.
  - "Other" and unlabelled phrases: translated into your language and always spoken in your ear (the existing
    output: communication device or A2DP), and shown on the glasses.
  - "You" phrases: the session recognizes their language, so the phrase's own audio is recognized again in your
    language with `OfflineQuestionTranscriber` (on-device, `TranslatorTwoWay.recognize`). That is the robust way
    without a second live recognizer: it reuses the exact segment audio that was scored. The text is translated
    into their language, synthesized to a file and played with an `AudioTrack` whose preferred device is the
    built-in speaker, in an `AudioSessionRequest.Playback` session (`LoudspeakerSpeech`). The microphone feeds the
    recognizer silence for the playback plus 600 ms (`muteInput`), so the phone's own speech is not translated
    back. Saved in history with `speaker=you`.
  - Needs, else the switch is disabled with a one-line reason: a profile, Android 13+, a fixed "their language"
    (auto-detect off) and on-device recognition for both languages (`TranslatorPhrasePolicy.twoWayBlocker`).
- **Settings:** both plugins have a "Voices" card. Without a profile: a hint and a link to set one up. With labels:
  "Your own voice is not translated/captioned". Nothing is shown when labels cannot run.

#### Translator and captions on Local Models (merge of `feat/plugin-voice-tags`, 2026-12-08)

With Local Models (`MediaInferenceRoutingPolicy` = LOCAL_AGENT) both plugins hear the microphone themselves
(`PluginSpeechSource`: a `ContinuousRecognition` session cut into utterances by voice energy) instead of Android's
recognizer: Parakeet on the 8 GB+ RAM tier (`RamTier`, shared) when it is installed and has the language, then Gemma
text for translations; otherwise the utterance's audio goes to Gemma (`PluginSpeechMode`). Without a local model
that hears audio, Parakeet where that rule allows it, else Android's recognizer as before. Pro and Tasker keep the
recognizer path above (labelled on Android 13+).
- The speaker rules above hold on this path too, on any Android version (the plugin has each utterance's audio):
  with an enrolled profile (`SpeakerLabelPolicy.labelsEnabledOnLocalSpeech`) each utterance is checked
  (`PluginPhraseRecognizers.label`, 2 s cap) before any model call. Captions drop "You" utterances; the translator
  drops them by default; two-way hears them in your language (Parakeet when it has that language, else Gemma
  straight from the audio into their language) and speaks them on the loudspeaker with the microphone counted as
  silence meanwhile (playback + 600 ms). Two-way needs only a profile and a fixed "their language" here
  (`twoWayBlocker(localSpeech = true)`).
- Plugin turns on the local model carry only the plugin's own instruction (`streamChat(assistantSystemPrompt = false)`,
  also `PluginTextModel`): the model's assistant system prompt ("Answer the user's request directly...") made Gemma
  answer speech it was asked to caption (moto g05 2026-12-08: "...tell me what I should buy for dinner tonight." was
  captioned with dinner ideas). The caption prompt (`PluginSpeechPrompts.transcription`) asks for a verbatim
  transcript and never an answer, also to questions and requests; the translator's two-line prompt says the same.
- Glasses questions first: the plugins pause during a glasses question and resume after it, on this path and with
  Pro or Tasker (next section). Plugin turns use owner OTHER, so a plugin never cancels a question's generation
  through `cancelGeneration(owner)`, and a question never cancels a plugin's that way either.

#### Listening plugins pause during a glasses question (owner 2026-12-08)

Replaces the earlier rule (merge of `feat/plugin-voice-tags`) that dropped the plugins' phrases while a question ran and
for 15 s after it. Rules: shared `QuestionPluginPause` (pure state machine, `QuestionPluginPauseTest`); Android driver
`plugins/PluginQuestionPause`; model turns `plugins/PluginTurns` (`PluginTurnsTest`).

- **What pauses:** every running source of the shared plugin speech path: `PluginSpeechSource` (Local Models),
  `SpeakerLabelledRecognizer` and `PluginVoiceRecognizer` (Pro / Tasker, and the Mentra mini-apps and the Oral Lesion
  bench, which use the plain recognizer). Hands-Free Translator, Live Caption Relay and anything else built on them.
  - The source stops capturing and **closes its audio session**: the microphone slot and its share of the Bluetooth
    route are released, so the question gets the microphone and SCO cleanly (before, the plugin's
    `ContinuousRecognition` session was only suspended and kept the route).
  - No plugin model turn starts (`PluginTurns.run` waits). A turn already running is stopped: its coroutine is
    cancelled and its local generation stopped with `LocalChatSessionManager.cancelTaggedGeneration`, which only stops
    a generation started under the plugin's own `LocalRequestTag` (never a question's, the chat's or another plugin's).
    A relay (Pro) turn is cancelled the same way.
  - The translator stops its own speech still playing on the glasses (the translation was already shown and stored).
  - The notification says "Paused during a glasses question" (`plugin_paused_for_question`, 9 locales; translator,
    captions, Mentra mini-apps) until the resume.
- **When:** the question flow's start pauses (`GlassesQuestions.begin`: wake word, AI button, photo button, the
  dashboard test, a `[camera]` photo, follow-ups inside the flow). Holds keep the plugins paused: the flow until its end
  (`GlassesQuestions.finish`), every utterance the question speaks and its answer's playback (`AssistantSpeaker`, also
  when a flow ends without waiting for its speech, e.g. a spoken error), and the image question's follow-up listening
  window (`ImageQuestionFlow.offerFollowUp`). The spoken decision flow's follow-up window (4 s) is inside the flow.
- **Resume:** 1.5 s after the last hold ends (`QuestionPluginPause.SETTLE_MS`: covers the 0.5 s between an image
  answer and its follow-up window), each paused plugin opens a new session and listens again, and its waiting turns
  run. It does not wait out the 3-minute conversation window (`SpokenConversation.CONTINUE_WITHIN_MS`); a question in
  that window pauses them again. A plugin the user stopped meanwhile (notification, Plugins, a `[captions] stop` in
  the question) never comes back; a plugin that was not running is not started; one started during the question
  (`[captions] start`) starts paused and begins listening at the resume. Safety: a hold older than 3 minutes no
  longer counts (a lost end signal); each question recording restarts the flow's timer.
- **Audio around the pause:** a phrase the plugin had already captured when the pause hit (an utterance or a recognized
  phrase waiting for its turn, or the one whose turn was stopped) is kept and processed after the resume: translated,
  captioned, spoken and shown then, not before. A phrase still being spoken when the question starts is cut off and
  dropped (it is usually the wake word itself). **Speech said during the question is not captured by the plugins:**
  the question owns the microphone until the resume, so nothing said meanwhile is captioned or translated.

## Local models on low-RAM phones and the load-time storage gate (2026-12-07)

- Gemma 4 E2B's catalog minimum is the 4 GB tier (RAM compared as the rounded tier the app shows,
  `DeviceCapabilityService.totalRamGb`; phones report 3.75–3.9 GB). Onboarding enables and recommends it there (the
  only starter that understands audio); Qwen3.5 0.8B stays offered.
- LiteRT-LM models default to the CPU below `LocalBackendDefaults.GPU_DEFAULT_MIN_RAM_GB` (8.0 since the owner's
  2026-12-07 decision: 6 GB phones load faster and keep more memory free on the CPU). A backend the user picks in the model settings is stored with
  `compute_backend_explicit` and kept; any other stored backend follows the current default.
- A LiteRT-LM model that loads on the GPU but fails its first answer is reloaded on the CPU and the request retried
  once (`GpuInferenceFallback`, pref `npu_model_fallback/gpu_inference_failed`, per model and app build).
- Loading an installed model needs only what loading writes (`ModelLoadStorage`): 200 MB, plus LiteRT-LM's weight
  caches (about 45 % of the package) on the first load. Without room for them the model loads with caches off
  (`cacheDir=":nocache"`); below 200 MB the load fails with a storage message. The download-time check is unchanged.
- Speaker model on SM8450 (and SA8295): the NPU build is the `c1conv` rebuild (conv1 as a plain conv; the old build's
  1-channel depthwise conv took ~1 s per window on HTP V68/V69, the new one 9.3 ms, 3.5 ms at high performance, S22
  Device Run 2026-12-07). Same embeddings (cosine 0.999999) and template id, so no re-enrollment; phones with the old
  file download the new one (new file name), and the old file stays on disk unused.

### Known gaps

1. Thresholds were fitted on the phone microphone and the emulator; the glasses SCO (and LC3) path needs its
   own observations before they are trusted there.
2. Below Android 13: approvals stay unfiltered unless Parakeet is installed; translator and captions behave as before
   with Pro or Tasker (on Local Models they are labelled on every version, see above).
3. Live: real glasses SCO and Pro Live are untested end to end; the gate is unit and Robolectric tested.
4. Very short approvals ("yes") fail open (owner, 2026-12-07: keep it so).
5. Optional: hysteresis over consecutive Live utterances, a sensitivity setting, Keystore encryption of the
   voiceprint folder.

## Spoken-question latency experiments (branch perf/early-start, 2026-12-07)

All behind one test flag, `LatencyExperiments` (off by default; instrumentation `override`, or the debug pref
`QuestionRouting.latencyExperiments`):

- **Early start.** `TentativeEndpoint` (shared, fed the same frames as `QuestionEndpoint`) reports a tentative end after
  0.5 s of silence (`LatencyExperiments.tentativeSilenceMs`); `AudioQuestionRecorder` writes the recording so far to its
  own WAV and `SpokenQuestionFlow` starts the decision turn on it (`EarlyStartListener`, an `EarlyTurn` whose tokens wait
  in a channel). Speech that resumes cancels the turn (the engine closes its conversation and re-primes the spare, the
  CPU keeps its clone root); a later tentative end starts again. After the endpoint and the voice check the flow takes
  the turn over (turn 1, new conversation) and replays its tokens: nothing is spoken before the verdict. A blocked or
  failed question cancels it. Only `SpokenQuestionBrain.prefillBeforeVerdict` brains start early (the local model; not
  the relay, not a remote OpenAI server); a question that continues the open conversation waits for the end.
  Voice questions only; photo questions record through `capture` and are unchanged.
- **Scoring while recording.** `StreamingSpeakerCheck` scores every 2 s window that `VoiceProfile.score` could pick as
  soon as it is recorded (`StreamingWindows`, shared, unit-tested against `SpeakerGatePolicy.scoringWindows`); the check
  after the endpoint reuses those scores (`VoiceProfile.check(cached = ...)`): same windows, verdict rules, fail-open
  reasons and `SPEAKER_GATE` line, plus `SPEAKER_GATE_STREAM ... reused=`.
- **Prime after load.** A voice question's press waits for the load the foreground service started and primes the
  spoken system turn (`VoiceQuestionFlow.primeAfterLoad`); before this nothing primed it after a load.

Device Run, Piper fixtures only (`EarlyStartLatencyTest`, results `~/nvme_tmp/early-start-260/results/`). From the end of
speech (last voiced frame) to the first TTS chunk ready, medians, flag off -> on: Fold6 NPU 1.82 -> 1.23 s, GPU 1.94 ->
1.35 s, CPU (MTP off) 2.26 -> 1.72 s; moto edge 30 GPU 3.12 -> 2.53, CPU 3.72 -> 3.17; A35 CPU 3.69 -> 3.22; A14 5G CPU
4.35 -> 3.70. The endpoint stays at 1.0 s; scoring while recording brings the verdict from +0.05-0.26 s to +0.01-0.16 s
after it. A question that pauses 0.6 s and goes on (one cancelled early turn) cost no measurable time (+0.00-0.05 s).

GPU loads (`gpuload` mode): every load converts and uploads the weights before the first graph (2.4 s Fold6, 4.0 s
edge 30, 2.9 s A35 from its 746 MB GPU weight cache; Adreno writes no GPU weight cache). The program cache works
(13 MB, each graph 0.1-0.3 s instead of 1-3.5 s). MTP adds ~0.5-1.5 s per load; the vision encoder is initialized on
the GPU at the first conversation (the audio warm-up), 1-2 s. Ready to answer from a cached load: Fold6 ~7.4 s, edge 30
~15 s, A35 ~15 s (load + warm-up + prime).
