# Local Models in HeyCyan

This app supports fully offline on-device chat inference with both GGUF (llama.cpp) and LiteRT-LM model packages.

## Supported format

- `GGUF` model files (`.gguf`) for llama.cpp runtime.
- LiteRT-LM model bundles (`.litertlm`) and LiteRT task bundles (`.task`) for LiteRT runtime.

## Where models are stored

- App-private storage: `files/local_models/models`
- Temporary downloads: `files/local_models/tmp`

## Current local backend

- llama.cpp via Android binding (`llamacpp-kotlin`)
- LiteRT-LM via Android SDK (`com.google.ai.edge.litertlm:litertlm-android`)
- One active local model per session (loaded on demand; unloaded by the residency rules below or when requested)

## Keeping the model ready (residency)

Settings -> "Keep AI ready while glasses are connected" (default on; pref `question_routing/keep_ai_ready`).
Code: `localmodels/residency/` (rules in `ModelResidencyPolicy`, timeouts in `ResidencyTimeouts`), the glasses link of
every family in `glasses/GlassesLinkState`, the foreground service in `glasses/GlassesConnectionService`.

- Glasses connect (any family) or the app comes to the front: the selected model is loaded with the backend its
  settings resolve to (CPU, NPU or GPU), the audio encoder is warmed up and the spoken system turn is primed.
- Glasses connected: no idle timeout. A `connectedDevice` foreground service with a notification keeps the process
  (and the model) alive in the background. Questions and Live sessions reuse that notification instead of adding one.
  Android 12+ allows starting it from the background only while an activity is visible or when the app is exempt
  from battery optimization; otherwise it is started the next time the app opens, and until then the model is
  unloaded when Android trims the background process. MYVU and the Mentra SDK families run their own service.
- Glasses not connected: unloaded 15 minutes after the last request (never during one). A GPU model on a phone
  below the 8 GB RAM tier stays only while the app is visible.
- Memory pressure: near the system's low-memory point (available < threshold + 512 MB) the vision encoder and the
  primed prompt caches go; the model only once Android reports low memory (`MemoryInfo.lowMemory`), and warming waits
  only for that level (a GPU model on a 6 GB phone sits near the margin: A35 0.8-1.0 GB available, threshold 0.2 GB).
  A cached background process unloads at once.
- Never during a glasses question: nothing is released or unloaded for 60 s after a sign of one (photo signal, photo
  prefill, a question request starting or ending) or while its prepared photo part waits, whatever the memory or trim
  level (`ResidencyTimeouts.QUESTION_GRACE_MS`). A Tick in such a gap had unloaded full GPU on the A35 between the photo
  prefill and the answer.
- RAM tiers are the advertised size (`RamTier`, shared): `advertisedMem` on Android 14+, else the reported size
  rounded up to 2/3/4/6/8/12/16/18/24 GB (7.2 -> 8, 10.9 -> 12, 6.0 stays 6).

## Preparation ("Optimizing <model> for this phone...")

The slow first loads (cold GPU programs, the Mali/Adreno GPU weight cache: 33-59 s on Device Run) happen here, after a
download, never at a question. Prepare and question loads use the same inputs (`LocalChatSessionManager.loadInputs` /
`effectiveSettings`). `PreparationFingerprint` (app version, runtime, backend, MTP, Adreno weight-cache setting, hybrid
vision) is stored per model; when it changes, or the model's caches are missing, `LocalModelReadinessMonitor` prepares
again in the background (app open, or after a model unload while the app is visible). A preparation skipped by the user
or deferred because another model was loaded runs later the same way. Questions never wait for these. Caches of models
no longer installed are deleted before preparing.

Whatever loaded the model, the preparation (and its speed probe) runs once per fingerprint (`PreparationPlan`; moto g05
release check 2026-12-08: with the app opened on an unprepared model the residency warm loaded it first, the
preparation deferred, and the warm's load recorded the fingerprint, so no probe and no weak-phone screen):
- Only the preparation records the fingerprint. A load by residency, a question, the chat or a plugin writes the caches
  but not the later steps (audio warm-up, the saved system turn, the speed probe).
- The selected model already loaded (residency or a question got there first) does not defer it: the remaining steps
  run on that model, which stays loaded. Only another loaded model defers it.
- Model residency does not warm (nor act on a Tick) while a preparation is requested or running
  (`ResidencyInputs.preparing`, `PreparationActivity`; a request the service never picks up stops counting after 60 s).
  A preparation that loaded the model itself leaves it loaded when residency would keep it (glasses connected or the
  app in front, "Keep AI ready" on, questions use it, no free cloud deferral), instead of an unload and a second load,
  and posts `ResidencyEvent.PreparationFinished`, which primes it if the preparation did not.

### Speed check in the preparation step (`readiness/PhoneSpeed`, 2026-12-08)

Right after the preparation's load (also the background re-prepare), `LiteRtLocalInferenceEngine.speedProbe` times the
loaded model on fresh conversations, greedy, holding the operation lock; it stops between steps when a glasses question
shows a sign (`LocalChatSessionManager.questionUnderWay`), and a failed text step is retried once.
- Text: a fixed ~95-token prompt (prefill = send -> first token) and 8 decoded tokens. When that prefill took under 1 s
  (GPU phones), the same prompt four times longer as well: the per-token rate between the two and a turn's fixed cost.
- Audio models: a 2 s silent clip (encoder + its prefill), after the usual audio warm-up.
- Vision: a GPU vision encoder (GPU engine or hybrid) is loaded once here, which moves its cold GPU compile out of the
  first photo question (S24 Ultra: that question's vision load 1.05 s, against 5.3 s on the Fold6 without it). The photo
  turn (bundled `assets/speed_probe/probe_photo.jpg`, a 240x320 copy of the public socks test photo) runs when the text
  model is on the GPU/NPU (1-2 s), and with the text on the CPU only when predicted under 5 s; otherwise it is predicted:
  CPU encoder = (1450 Gemma / 600 Qwen + visual tokens) / CPU prefill rate (moto g05: predicted 39 s, measured 37.5 s;
  A14 26.6 / 19.6 s), hybrid = 5 s (A35 Mali-G68 encoder at 280 tokens) + visual tokens / CPU prefill rate.
- Cost (probe-only Device Run sessions, Gemma 4 E2B): Fold6 7.7 s, S24 Ultra 8.1, S24 Exynos 8.2 (of which 3.6-5.7 s is
  the vision encoder's cold load, work the first photo question would do otherwise), A35 9.6 (6.2 s vision load), moto
  g05 6.3, A14 ~4. On a 4 GB phone the preparation itself takes 40-50 s.

The raw timings are stored per model with the preparation fingerprint (`local_models_registry/speed_probe_<id>`,
`SpeedProbeResult`); `PhoneSpeedModel` turns them into a predicted voice question (end of speech -> first spoken phrase,
model ready: 0.7 s + audio step scaled to a 2.5 s question, or 1.2 s STT + the transcript's and, for recurrent models,
the 600-token system turn's prefill; + 10 decoded tokens) and a predicted `[camera]` photo question (decision start + tag +
1.5 s photo transfer + photo step + first phrase), and a class when read, so later constants re-classify old probes.
API: `PhoneSpeed.verdict(context, modelId)`, `PhoneSpeed.selectedModelClass(context)`; logged as `PhoneSpeed class=...`
and as the diagnostic event `phone speed class` (every class; `slow_photos` is only tracked, its text is not approved).

**Weak-phone setup screen** (`readiness/WeakPhoneNotice`, owner-approved text 2026-12-08, `res/values*/strings_weak_phone.xml`):
when the preparation's probe rates the phone `too_slow` and the user has not answered yet, a dialog (or, with the app in
the background, a silent notification; the glasses screen then shows it) offers free cloud questions or the on-phone AI.
{ram} = RAM tier, {voice}/{photo} = predicted seconds (whole seconds; photos to 5 s from 10 s, to 10 s from a minute),
{N} = `FreeCloudFallback.DAILY_FREE_QUESTIONS` (10). "Use free cloud questions" stores `question_routing/weak_phone_choice=cloud`:
glasses voice and camera questions go to free cloud (`FreeCloudFallback.routes`, `FreeCloudRoute`), Gemini Live stays on
request; when the relay answers 402 `free_cloud_daily_limit` the day is stored (`cyanbridge_prefs/free_cloud_limit_day`, UTC)
and the installed model answers until the next UTC day (spoken: "Ask again and the AI on your phone answers", no download
offer). The free cloud offer (download a model or the trial, `FreeCloudOffer`) is only for phones without a usable
model (`FreeCloudFallback.showsOffer`), so a weak-phone user with Gemma installed never sees it. While the relay's audio-model list is not fetched yet, free cloud counts the cheap router as hearing audio
(`ProSubscriptionAiPrefs.questionsModelHearsAudio`), so the first spoken free cloud question goes to the relay and
does not load the local model. "Use the on-phone AI anyway" stores `local` (unchanged behaviour). Settings > Local models shows the predicted times
and a "Use free cloud questions" switch while the phone is rated too slow or a choice exists.

**Deferred load for the free cloud choice** (owner 2026-12-08, shared `FreeCloudLoadDeferral`, app
`FreeCloudRoute.loadDeferred`): `question_routing/weak_phone_choice_source` records where the choice was made (`popup` =
the weak-phone screen, `settings` = the Settings switch). With `cloud` from either source, an installed model, no Pro, no remote
OpenAI server and not the Tasker provider, nothing loads or warms the model for glasses questions while today's free
cloud questions last: no residency warm on glasses connect, app foreground or the end of the oral-lesion bench's hold, no
Tick re-prime (`ResidencyInputs.loadDeferred`), no prime after a load, no system-turn prime of a model the chat or a
plugin loaded, no question-time preload (`AiQuestionForegroundService`, `LocalModelPreloadPolicy`), no vision preload on
the photo button, no background re-preparation (`LocalModelReadinessMonitor.prepareInBackgroundIfNeeded`; it runs at a
later app open or model unload once the day's questions are used up). Choosing cloud on the screen or with the switch
unloads the model the preparation left loaded (`ResidencyEvent.LoadDeferred`, not during a question). When the relay answers 402
`free_cloud_daily_limit`, `FreeCloudRoute.onDailyLimit` posts `ResidencyEvent.FreeCloudLimitReached`: the model loads,
warms up and primes at once, so the next (local) question is fast. The question that heard the limit sentence does not
also say "Initializing local model" for that load (`LocalModelLoadAnnouncer.quietForArmedQuestion`); a later question
that waits for it still does. With "Keep AI ready" off residency posts nothing, so
the model loads at the next question's press as for every user with that switch off. On the next UTC day the load is
deferred again; a model still loaded then has no connected-glasses exemption and is unloaded 15 minutes after its last
use (the rule for a model the questions do not use), or earlier under memory pressure.
The Settings switch defers too (owner 2026-12-08, second decision; until then it changed only the routing). Nowhere
else: a cloud choice stored before the source was recorded (source unset), users who never saw the screen, chose the
on-phone AI, have Pro, a remote OpenAI server, the Tasker provider or no usable model, and the chat, plugins, Walking
Aid and the oral-lesion bench keep their loading. Turning the switch off ends the deferral; the model then loads by the
usual rules (residency warm, question-time preload).

| Class | Rule (predicted) | Device Run phones, Gemma 4 E2B, 280 visual tokens: predicted / measured voice, photo (s) |
|---|---|---|
| `fast` | voice <= 2.5 s and photo <= 8 s | Fold6 1.36 / 1.3, 3.9 / 4.0; S24 Ultra 1.41 / 1.3, 4.0 / 3.9; S24 Exynos 1.81 / 1.7, 5.5 / 5.5 |
| `ok` | voice <= 5 s, photo <= 20 s | Galaxy A35 (6 GB hybrid) 3.38 / 3.1, 13.6 / 12.6 |
| `slow_photos` | voice <= 5 s, photo > 20 s | Galaxy A14 5G (4 GB) 3.8 / 3.7, 25.2 / 24.0 |
| `too_slow` | voice > 5 s | moto g05 (4 GB) 5.65 / 5.8, 48 / 40.5; Qwen3.5 0.8B on A35 / A14 / g05 (20-42 s predicted, 22-123 s measured) |

Noise: one A14 probe (probe-only session) came out 1.6x slower in every step (predicted voice 6.2 s, too_slow); the
bench session's probe gave 3.8 s. Probes on a busy phone err towards slower classes.

### What users see: dashboard strip and the download popup (2026-12-10)

- Glasses dashboard: under the glasses status card, a strip follows `ModelDownloadForegroundService.state` (the same
  state as the notification; `download/ModelSetupProgressFeed` -> shared `ModelSetupProgressHub`): Downloading (percent,
  MB of total, smoothed speed, time left once stable for a few seconds), Checking, Optimizing for this phone (no byte
  progress: indeterminate bar and "about N min" from `phone_speed_db.json` prepare_s), Failed with Retry, then Ready for
  4 s. iOS feeds the same hub from `IosLocalModelReadiness` (no preparation step there).
- Before a download (onboarding's model step, Settings > Local models): "What to expect on this phone" with the size,
  download time (the last measured rate in this session, else "depends on your connection"), the one-time optimization
  and answer times. Source order: this phone's speed check (`PhoneSpeed.verdict`) > `assets/phone_speed_db.json` matched
  on Build.SOC_MANUFACTURER + SOC_MODEL, then Build.MODEL, then same backend + RAM tier (labelled a rough estimate) >
  "measured while optimizing". Voice over 5 s (the too_slow rule) mentions free cloud questions. Settings shows the
  selected model's measured times ("On this phone: ...") unless the weak-phone card shows them.
- `phone_speed_db.json` never ships rows with `internal: true` (set by the bench pipeline, e.g. Google Tensor NPU rows;
  Pixel GPU/CPU rows and other vendors' NPU rows may ship): import bench files with
  `scripts/localmodels/import_phone_speed_db.py`; `PhoneSpeedDbAssetTest` fails if one is shipped and the parser drops them.
- The website serves the same format at `{relay}/api/public/phone-speed` (measured rows plus rows predicted per chip and
  RAM tier from public benchmark scores, `"basis": "predicted"`). `PhoneSpeedEstimates.refreshIfDue` fetches it at most
  daily (onboarding's model step and every expectation read; never waited for), caches it in `phone_speed/payload`, and
  falls back to the asset. Matching: exact chip, then the chip's base code (longest row code that prefixes the phone's,
  `MT6789V/CD` -> `MT6789`, `MT6833GP` before `MT6833`; measured rows first in both), then Build.MODEL and similar
  phones from measured rows only. Predicted rows read as a rough estimate.
- Setup speed warning (owner 2026-12-11): when the expected voice or photo answer is over 10 s and the weak-phone
  question has no answer yet, onboarding shows `SpeedWarningDialog` instead of "What to expect": "Use free cloud AI
  first" (weak-phone choice cloud) or "Use only the on-phone AI" (local), source `onboarding` (defers like the popup);
  the download goes ahead either way, the weak-phone screen does not ask again; closing it stores nothing.

### 4 GB phones: Qwen3.5 0.8B (LiteRT, vision) + speech-to-text vs Gemma 4 E2B (2026-12-08)

Device Run, CompareTimelineTest S1-S6 (results in ~/nvme_tmp/compare-251-261/results, `2.6.1qwenpk_*`,
`2.6.1qwenstt_*`, `2.6.1gemma280_a14`, `2.6.1gemmaq_*`, `2.6.1qwenpkq_a35`). For a text-only model the app today takes
the Classic path (GlassesQuestions: `questionAudioGoesToModel()` is false -> `triggerAssistantVoiceQuery`:
`QuestionMicrophone.transcribeOrKeep` -> `OfflineQuestionTranscriber`, Android's on-device recognizer, API 33+; then the
transcript router `AssistantRequestRouter`, which has no `[search]`); Parakeet is wired only for recordings
(`AutomaticTranscriptionEngine`) and spoken approvals, not for glasses questions; a failed transcription hands the
recording to the text model, which cannot hear it. The bench instead fed the transcript to the SMART decision turn
(same route tags) so the three setups answer the same way.
- Qwen3.5 0.8B is slower than Gemma 4 E2B on every phone: its recurrent state allows no primed or saved system turn, so
  each question prefills the ~600-token decision system turn at 17-37 tokens/s on these CPUs (A35 voice 22 s, A14 47 s,
  moto g05 61 s ready / 116-123 s loaded at the press; Gemma 3.1 / 3.7 / 5.8 s).
- Its routing fails: 6/14 route checks (everything goes to `[camera]`, the answer starts "alone: ..." copied from the
  route list), against Gemma 13/14 (g05) and 12/14 (A35). Photo pairs: socks 1/2, sign 1/2, plant 1/2 (Gemma 2/2, 2/2,
  0-1/2: "cactus"/"agave"). The sign question over the socks photo: mostly non-answers, invented sign text 3/53
  ("SHELL", a brand name, "ground level"); Gemma at 280 tokens 3/20 in these sessions (0/12 in the A14 timing runs).
- Android on-device STT: no en-US offline pack on the moto g05 or the Galaxy A14 5G (`triggerModelDownload`: listener
  error 15 on the g05, no callback on the A14, nothing installed after 3 min), so every question there fails; the A35
  has it (word error 3.3 %, transcript 3.7-6.2 s after the end of speech: it streams the clip in real time).
- Parakeet CPU (`ParakeetEngine` opened per question as the app's provider does): word error 3.6 % over 124 questions
  (both engines only miss "this" in "read this sign"), transcript 3.1 s after the end of speech on the A35, 7-17 s on the
  A14, 7-10 s on the g05 with the model ready and ~60 s while Qwen loads (the 595 MB encoder opens per question).

## Patched LiteRT-LM (default since 2026-12-07)

The default build uses the CyanBridge-patched 0.20.0 from a pinned GitHub release (`third_party/litert-lm-cyanbridge/`,
`:app:downloadPatchedLiteRtLm`); `-PlocalLiteRtLmAarPath=<litertlm-0.20.0-cyanbridge-*.aar>` builds with a local one
(`CHANGES.md` in its release); `-PstockLiteRtLm=true` builds against Maven 0.20.0 with the `src/litertlmstock` no-ops.
- Lazy vision: text/audio conversations skip the vision encoder (~0.8 GB PSS on the Fold6 GPU); `[camera]`, the AI photo
  button and photo questions load it ahead (`LocalVision.photoLikely`); it is released alone after 15 min without a photo
  and first under memory pressure.
- `question_routing/adreno_weight_cache` (on since 2026-12-07): `convertWeightsOnGpu=false` on Adreno (warm init 4.5-6.7 s -> 2.5-3.6 s,
  ~750 MB on disk, a 33-39 s first load in the preparation step).
- Saved system turn: CPU engines restore the primed spoken system turn from a file instead of prefilling it; GPU only where
  a one-time measurement on the phone found the restore faster.

Defaults (owner 2026-12-07; prefs override them):
- `question_routing/gpu_mtp` off: MTP AUTO is off on GPU engines (no audible gain on spoken answers, +0.7-1 s per load);
  an explicit per-model ON still turns it on.
- `question_routing/hybrid_vision` unset = by RAM tier (`LocalVision.defaultHybrid`): CPU text model with the vision
  encoder on the GPU on the 6 GB tier; off from 8 GB (all GPU) and on 4 GB (one phone measured, 98 -> 74 s, and the
  GPU was killed or failed on 5/5 4 GB phones with the full model). A stored value overrides it.
- Vision preload at the start of every question from the 6 GB tier; on 4 GB only on `[camera]` or the photo button
  (`LocalVision.defaultPreload`).
- Visual tokens per photo: always the model's full 280 on every tier (owner decision 2026-12-07; no stored setting,
  no user option). Fewer tokens were faster on 4-6 GB phones but invented sign text on a photo without a sign (140:
  7/10 runs, 70: 2/10, 280: 0/34). `LocalVision.budgetOverride` is an instrumentation-only override. Gemma 4 E2B's vision
  encoder has one signature per budget (vision_70/140/280), so fewer tokens cut both the encoder and the text model's
  prefill of the image tokens. Set per turn in `streamTurn` (ExperimentalFlags.visualTokenBudget around the send):
  only sendMessage/sendMessageAsync pass a budget; a conversation created with initial messages (the fresh first-part
  fallback) always uses 280, and a budget set before Engine creation would cap the signatures loaded.
- `question_routing/photo_at_speech_end` off (test flag, owner decision pending): ask for the glasses photo once a
  spoken question is recorded and its microphone route released, next to the route decision (SpokenQuestionFlow).

Photo question first part: the photo that arrives before the recording is prefilled on the questions' prepared system
turn (`FirstPartPlan`: a clone of the CPU root, primed or restored; the GPU/NPU spare), so only the photo is prefilled
and the model writes a one-word reply. Until 2026-12-07 it prefilled the whole system turn again in a fresh
conversation. Same answers on three public photo/question pairs (A35 CPU and Fold6 GPU).

Measured 2026-12-07 (~/nvme_tmp/compare-251-261, speech end -> first TTS chunk, medians):
- A35 (6 GB) photo button, model ready (S6): 2.5.1 all GPU 8.0 s; 2.6.1 hybrid before the first-part fix 15.0 s, with it
  6.2 s; full GPU with it 5.3 s. Photo button, model loaded at the press (S5): 2.5.1 17.9 s; hybrid 19.8 -> 8.8 s; full
  GPU 16.2 s (GPU load + vision load). Voice questions: hybrid 3.0-4.1 s, full GPU 3.0-5.3 s.
- Full GPU on the A35 now answers every question (42/42), no unloads; it holds ~3.0 GB PSS (2.2 GB graphics) and leaves
  0.8-1.0 GB available vs hybrid ~2.4 GB / 2.0 GB, and Samsung's memory manager killed 24 cached apps during its
  question-load block vs 0-1 with hybrid. Releasing the vision encoder frees ~0.6 GB on Mali in both modes.
- moto g05 (4 GB): 2.5.1 refuses to load Gemma 4 E2B (minimum 6 GB). 2.6.1 default (CPU text + CPU vision): voice
  5.2-8.4 s, photo button ready 35-44 s (before the fix 78-94 s), loaded at the press 52-59 s; hybrid 30-31 / 49-52 s.
- With the per-tier visual token budget (2.6.1photo files): A35 `[camera]` ready 12.6 -> 8.8 s (2 s question), loaded at
  the press 13.0 -> 9.9 s; photo button ready 6.2 -> 3.6 s, at the press 8.8 -> 5.1 s. g05 `[camera]` ready 40.5 -> 14.8 s,
  at the press 56.5 -> 28.1 s; photo button ready 34.7 -> 17.6 s (3 s question 11.3 s), at the press 56.1 -> 35.0 s.
  Fold6 (280 tokens, unchanged): S3-S6 4.7 / 4.0 / 1.9 / 1.8 s, as before.
- Photo at the end of speech (test flag): the photo is in 0.8 s earlier on the A35 (3.0 vs 3.8 s after speech) but the
  photo turn still waits for the decision's reply, so `[camera]` answers change by -0.5 to +0.9 s (S4 2 s 8.8 -> 8.7,
  3 s 9.4 -> 8.9; S3 3 s 11.4 -> 12.3), within run-to-run noise; none measurable on the g05 (S4 14.8 -> 13.8 / 14.9 -> 17.2 s, within its noise). Every other spoken question takes a glasses photo
  for nothing.

Where a local photo turn's time goes (PhotoProfileTest, Device Run 2026-12-07, runtime benchmark marks, one photo turn
with a 1-token reply; vision encoder + image-token prefill, the rest is under 0.15 s):

| Phone, engine | 280 tokens | 140 | 70 |
|---|---|---|---|
| A35, CPU text + Mali GPU vision (6 GB default) | 4.9 + 2.6 = 7.6 s | 2.2 + 1.7 = 4.0 s | 1.0 + 0.85 = 2.0 s |
| A35, full GPU | 4.9 + 1.5 = 6.5 s | 2.1 + 1.0 = 3.2 s | 1.0 + 0.5 = 1.6 s |
| A35, all CPU | 9.2 + 2.7 = 12.1 s | 3.6 + 1.9 = 5.7 s | 1.5 + 1.0 = 2.7 s |
| moto g05, all CPU (4 GB default) | 25-27 + 5.3 = 30-33 s | 9.6 + 3.5 = 13.3 s | 4.4 + 1.75 = 6.2 s |
| moto g05, CPU text + Mali-G52 vision | 21.6 + 5.2 = 27 s | 9.2 + 3.4 = 12.9 s | 4.3 + 1.7 = 6.2 s |

JPEG decode, resize and patchify inside LiteRT-LM: 0.1 s (0.3 s for a 12 MP photo; 0.2 / 0.7 s on the g05), so the app
passes photos as they are. A `[camera]` reply's photo turn continues the decision's conversation (only the photo and its
note are prefilled), but it waits for the decision's reply to end: after `[camera]` Gemma usually goes on with a guessed
answer ("The socks are blue."), which a conversation cannot cut short (a cancelled LiteRT-LM conversation fails every
later turn); on the A35 that wait is 0-1 s.

Answers at fewer tokens: three public photo/question pairs (socks colour, "NO PARKING ANY TIME" sign, aloe plant) gave the
same answers at 280, 140 and 70 on both phones. The "read this sign" question asked over the socks photo (no sign) was
answered without sign text in 34/34 runs at 280 ("I cannot read the sign"; once "a hand gesture"), but an invented sign ("No Smoking", "STOP", "NO PARKING ANY
TIME") came in 7/10 runs at 140 and 2/10 at 70 (A35 and g05, the app's sampler). A runtime check with greedy decoding
(sign photo, then socks photo, fresh conversations) found no state carried between photo turns at any budget.

## LiteRT caches

LiteRT-LM writes its XNNPACK weight caches and GPU program/weight caches (about 1 GB for Gemma 4 E2B) to
`no_backup/litertlm_cache` (`LiteRtCacheFiles`), not to `cache/`, which Android empties under storage pressure (a GPU
load then takes 10-41 s again). The first load after the move deletes the old copies from `cache/` once. Deleting a
model deletes its caches; "Clear local data" deletes all of them.

## Curated starter catalog

- Qwen2.5 0.5B Instruct (Q4)
- Gemma 4 E2B IT (LiteRT-LM)
- Gemma 4 E4B IT (LiteRT-LM)
- Qwen2.5 1.5B Instruct (Q4)

## Gemma gating behavior

- Current curated Gemma 4 LiteRT entries are direct downloads.
- Gated-model UI and token support remains available for future gated entries.
- Optional Hugging Face token field is available in Local Models settings for future gated integrations.

## How to use

1. Open Settings -> AI / Automation -> Configure Local Models.
2. Download a curated model or import a local `.gguf` / `.litertlm` file.
3. Select "Local Models" as provider.
4. Open Chat and send a message.

## Runtime states shown in UI

- not downloaded
- loading
- ready
- generating
- error

## Tuning knobs

- profile: Fast / Balanced / High quality
- temperature, top-p, top-k
- max output tokens
- repetition penalty
- context size
- seed
- compute backend (CPU / GPU Experimental)
- GPU layers (`-1` auto offload, or explicit layer count)
- template override
- experimental structured JSON mode (off by default)

## GPU fallback behavior

- GPU mode first attempts your selected `n_gpu_layers` value.
- If initialization fails, runtime retries a lower GPU-layer ladder before giving up.
- If all attempts fail, app falls back to CPU and surfaces the fallback reason.

## How prompt templates are selected

- Default template comes from model metadata.
- User can override per model in advanced settings.
- Built-in templates:
  - `qwen_chat`
  - `gemma_it`
  - `generic_chatml`
  - `raw_completion`

## Adding curated models

Edit `LocalModelCatalogRepository.curatedModels` in:

- `app/src/main/java/com/fersaiyan/cyanbridge/localmodels/catalog/LocalModelCatalog.kt`

Each entry should include:

- id, displayName, family
- source URL/page URL
- expected filename
- size/quantization/context defaults
- prompt template id
- RAM/storage recommendations
- tags, gating, license notes

## Testing checklist

- Configure Local Models screen shows catalog and installed models.
- Importing `.gguf` registers model and makes it selectable.
- Selecting Local Models provider in Settings routes chat to local backend.
- Chat streams incremental tokens and supports Stop.
- Switching away during generation does not crash.

## Known limitations

- Structured JSON mode is experimental and grammar-constrained; output can still fail to parse in some prompts.
- Multimodal image/audio input is currently supported on LiteRT models; llama.cpp remains text-only.
- Download pause/resume is not implemented; cancel is supported.
