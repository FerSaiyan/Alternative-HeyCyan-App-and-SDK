# Walking Aid on-device real-model CI

The self-hosted Linux CI runs the production Walking Aid LiteRT stack inside an x86_64 Android
emulator. It executes all current local Walking Aid models rather than mocking inference:

- YOLOX walking detector TFLite detection (the default detector since 2.6).
- YOLO11n TFLite detection (installs from 2.5.x and older keep it).
- YOLO-World quantized TFLite detection.
- Depth Anything 3 Small FP16 TFLite depth estimation.
- YOLO11 over EyeVue headless LibVLC video frames, with production rotation.
- YOLO11 over Meta DAT video frames delivered by actual `MockDeviceKit`.

It uses two real JPEG scenes (`bus.jpg` and `zidane.jpg`) from the Ultralytics assets repository.
They are decoded from files in the same way as completed JPEG thumbnail transfers from the glasses.
URLs are pinned to a Git commit, and every image/model has an exact size and SHA-256 in
`tools/hil/walking_aid_assets.tsv`. Models and source JPEGs are downloaded into the host cache
and are not committed to Git or attached to CI artifacts. Small derived H.264/HEVC clips are packaged
in the test APK; provenance and checksums are in `app/src/androidTest/assets/walkingaid/README.md`.
Ultralytics assets are offered under AGPL-3.0; model-specific licensing remains documented in
`WalkingAidModelCatalog`.

For the EyeVue video phase only its BLE/Wi-Fi connection URL is substituted with a test clip;
the production decoder, headless output, rotation, Walking Aid acquisition and latest-frame queue
are used. Meta uses the actual DAT SDK mock and production manager/session. Both video phases
require multiple fresh frames and detections from both scenes (person, bus, and tie), then verify
session/transport cleanup. They run in separate instrumentation processes alongside the three
existing model phases. Build with Meta DAT dependencies enabled for these phases.

## Run locally on Linux

Build/install the app and instrumentation APKs, then run the wrapper:

```bash
cd /path/to/HeyCyanSmartGlassesSDK
export JAVA_HOME=/opt/android-studio/jbr

cd android/CyanBridge
./gradlew -PtestAbi=x86_64 :app:assembleDebug :app:assembleDebugAndroidTest
cd ../..

serial="$(bash tools/hil/start_walking_aid_emulator.sh)"
bash tools/hil/install.sh "$serial"
bash tools/hil/run_walking_aid_model_ci.sh "$serial"
```

The wrapper downloads assets once into
`${XDG_CACHE_HOME:-$HOME/.cache}/cyanbridge/walking-aid-model-ci`, verifies them, streams them into
the debuggable app sandbox, runs instrumentation, and removes only test-owned files afterward. If a
user already installed a different file under one of the model names, it is backed up and restored.
It never clears CyanBridge app data, preserving any Pro/HIL account configuration.

## Emulator storage

The debug APK is currently about 157 MiB and the three models occupy about 126 MiB. The
self-hosted workflow runs this test on its main CI emulator: a `-read-only` instance of `Pixel_9a`
on port 5584 (16 GiB `/data`, about 1.9 GiB free). For a local run, `start_walking_aid_emulator.sh`
starts the same kind of read-only instance on port 5580 (`CYANBRIDGE_WALKING_AID_AVD`,
`CYANBRIDGE_WALKING_AID_EMULATOR_PORT`). It never creates an AVD and never stops another emulator.
The model wrapper requires the model bytes plus 256 MiB free for app and LiteRT working data. It
removes stale Walking Aid CI fixtures and asks Android to trim caches. If `/data` remains too
small, it fails before copying a partial model.

Do not use `-wipe-data` on the licensed Tasker/AutoInput automation AVD. Every change inside a
read-only instance, including a replaced app, is discarded when the instance exits.

The test fails on checksum drift, model initialization errors, unsupported tensor layouts, empty
detections, malformed boxes, missing expected COCO classes, or invalid depth output. Timing and
accelerator details are written to `build/hil/results/walking-aid-model-ci/`.

## YOLOX walking detector (default since 2.6)

YOLOX-S (Megvii, Apache-2.0) trained on a 40-class walking taxonomy: the 20 COCO classes Walking Aid already used plus
stairs, door, pole, bollard, tree, trash can, traffic cone, road barrier, guard rail, manhole, crosswalk, tactile
paving, electrical box, bicycle rack, street light, bus stop, traffic sign, elevator, escalator and handrail
(`WalkingAidYoloxModels`). Training data: ROD v4, WOTR, an Open Images V7 subset and NavAble (39,000 images). On the
6,086-image held-out set it scores AP 0.456 / AP50 0.663, against 0.129 / 0.208 for YOLO11n COCO (which has none
of the 20 new classes; on the 20 shared classes the mean AP is 0.437 against 0.258).

- Input `[1, 416, 416, 3]` RGB in [0, 1], the frame letterboxed top-left (grey 114 padding). Outputs, decoded in the
  graph: boxes `[1, 3549, 4]` (corners in input pixels) and scores `[1, 3549, 40]`. The app takes the argmax class,
  applies the score threshold and per-class NMS at IoU 0.65 (`YoloxDecoder`).
- The labels keep the COCO names where YOLO11n has the same class (`car`, `truck`, `bus`, `potted plant`, ...), so the
  reader, tracker, warnings and plurals work with either detector.
- Files: public Hugging Face repo `Fertroll10/cyanbridge-npu-models`. `cpu_gpu/ANY/` holds the float graph with fp16
  weights (GPU through LiteRtGpu, checked against the CPU, or XNNPACK CPU). NPU builds (LiteRT AOT, one partition,
  every op on the NPU):
  - `qualcomm/<SoC>/`: w8a16 (QAIRT 2.52, int16 I/O) for SM8450, SM8475, SM8550, SM8650, SM8750, SM8845, SM8850.
  - `mediatek/<SoC>/`: the same w8a16 recipe and int16 I/O with the three box EXPs written as sigmoid(x)/sigmoid(-x)
    (MediaTek runs EXP and NEG on the CPU, and `Accelerator.NPU` alone then fails). MT6989 was checked on a Galaxy
    Tab S10+ (Device Run, the app's LiteRT 2.4.0 MediaTek dispatch, 6 real frames: every detection and class matches
    the CPU run). MT6991, MT6993, MT6985, MT6983, MT6897, MT6878, MT8189, MT8171 and MT8188 are compile-only.
    MT6877/MT6879 get the float graph (int16 convs stay on the CPU there), compile-only.
  - `google_tensor/Tensor_G3..G6/`: the float graph with fp16 truncation (the w8a16 build drifted on Tensor), float
    I/O, checked on Pixel 8 / 9 Pro Fold / 10 / 11 in an app process (Google Tensor SDK terms: no Tensor timings in
    this repo or the HF repo).
  - `samsung/E9965`, `samsung/E9955`: the float graph (Exynos AI LiteCore rejects int16 activations), compile-only.
  - Not built: MT6853/MT6893 (no int16 or fp16 on their NPU), MT6886/MT6895 (rejected by the public NeuroPilot
    compiler), Exynos 2400 and older (no LiteRT compiler target). Those phones run the GPU or CPU file.
- Which file a download gets: when the wearer taps download (settings card or popup), `WalkingAidRemoteModels` reads
  `walking_aid/models.json` on the repo's main branch, takes the commit main resolved to (`X-Repo-Commit`) and pins
  every URL to it. It picks the NPU build for this exact SoC (whose runtime needs the app meets), else the GPU/CPU
  file, downloads it with size + SHA-256 checks and records the commit and files in
  `files/walking-aid-installs/yolox-s-walking-416.json` (`WalkingAidInstallRecords`); the detector runs the recorded
  NPU build. Unreachable or broken manifest, or a model contract this app does not know: the built-in pinned list in
  `WalkingAidYoloxModels` (the tested builds above). Installed files are never replaced: a newer manifest only
  affects the next download. The manifest lists only tested builds (status device/AI Hub/emulation-verified, plus
  SM8475 = the same Hexagon v69 as SM8450); compile-only builds are in the repo and join once a test passes.
- Publishing (owner): `~/tools/npu-model-repo/publish_npu_models.py` writes the manifest. A new SoC build: add an
  `extra_entries/*.json` entry, then `~/.hf-cli/venv/bin/python -I publish_npu_models.py --dry-run` and the same
  without `--dry-run` plus `--freeze-uploaded`. Promote a compile-only build after a device test:
  `--set-status <repo path>=device-verified`. New weights: new file names with `"weights": "2"` on every new entry,
  and `--set-status <old path>=superseded` for the old GPU/CPU file and its NPU builds. A graph change (classes,
  input size, outputs) needs a new contract number in the publisher and in `WalkingAidRemoteModels`.
- AI Hub (embedded QNN context, real frames, every detection's class matches the CPU run, max score difference
  0.026): S23 Ultra (SM8550) 2.30 ms, S24 Ultra (SM8650) 1.57 ms, S25 Ultra (SM8750) 1.08 ms, S26 Ultra (SM8850)
  0.89 ms median. SM8450 and SM8845: x86 HTP emulation on 40 frames. SM8475: compile only.
- Real-model CI phase `yolox` (`realModel_runYoloxOnGlassesLikeJpegs`): the same JPEGs; YOLOX has no `tie` class,
  so `zidane.jpg` only needs a person.

## Qualcomm NPU detector (opt-in build)

Builds with `-PliteRtLmVersion=0.18.0 -PlocalLiteRtNpuAarPath=<NPU runtime AAR>` can run the
detector on the Qualcomm NPU. That happens when `NPU` is the selected compute backend and
`<detector file name>_Qualcomm_<SoC>.tflite` sits next to the plain model; otherwise the
NNAPI → GPU → CPU chain is unchanged. Runtime, AOT compile and evaluation method:
[`NPU_ON_DEVICE.md`](NPU_ON_DEVICE.md).

Results on the Galaxy Z Fold6 (SM8650), COCO val2017, 200 images:

| Detector | NPU per frame | CPU per frame | mAP@.5:.95 NPU / CPU |
|---|---:|---:|---|
| YOLO11n | 10.4–11.4 ms | 47–61 ms | 0.297 / 0.290 |
| YOLO-World | 74 ms | 1,650 ms | 0.508 / 0.507 |

Two existing decoding bugs, found while validating the NPU, are fixed for every backend:
- **YOLO-World boxes:** the catalog YOLO-World export outputs undecoded anchor distances;
  boxes collapsed into the top-left corner. They are now decoded on the stride 8/16/32 grid.
- **YOLO11n labels:** YOLO11n's `class_idx` output (uint8, quantization scale 0) was
  multiplied by 0, so every object was a "person". Raw values are now kept for scale 0.

The bus-photo test above only checked for people, so it did not catch either bug.

Device tests (in `src/androidTestLitertNpu`). On a phone, install with
`adb -s <serial> install -r` and run with `am instrument`; never uninstall the app.
- `WalkingAidNpuDetectorTest`:
  - CPU part: CompiledModel bytes equal the Interpreter's.
  - NPU part: detections must equal the host HTP emulation when the fixture has
    emulated results.
  - With `-e yolo_dump_dir <name>` it writes the raw NPU outputs to the app's
    external files dir, for host COCO scoring.
- `WalkingAidNpuBackendTest` drives `LiteRtVisionBackend` itself on the NPU and on CPU:
  - It copies the plain and AOT YOLO11n into the app's files only if absent, and
    deletes only what it created.
  - It does not change Walking Aid settings; it skips when YOLO-World is selected.

```bash
# Fixture from public COCO val2017 images (device-first: no host emulation)
python tools/litert-npu/make_yolo_fixture.py --skip-htp --plain yolo11n.tflite --aot x \
  --qairt-root x --images coco200 --out fixture200-yolo11n
adb -s <serial> push yolo11n.tflite yolo11n_Qualcomm_SM8650_apply_plugin.tflite fixture200-yolo11n /data/local/tmp/npu/yolo/
adb -s <serial> shell am instrument -w -r -e class com.fersaiyan.cyanbridge.hil.WalkingAidNpuDetectorTest \
  -e yolo_fixture /data/local/tmp/npu/yolo/fixture200-yolo11n -e yolo_dump_dir npu-dump-yolo11n \
  -e yolo_plain_model /data/local/tmp/npu/yolo/yolo11n.tflite \
  -e yolo_npu_model /data/local/tmp/npu/yolo/yolo11n_Qualcomm_SM8650_apply_plugin.tflite \
  com.fersaiyan.cyanbridge.test/androidx.test.runner.AndroidJUnitRunner
adb -s <serial> pull /sdcard/Android/data/com.fersaiyan.cyanbridge/files/npu-dump-yolo11n
python tools/litert-npu/yolo_htp_parity.py --plain yolo11n.tflite --aot x --qairt-root x --images coco200 \
  --npu-raws npu-dump-yolo11n --coco-annotations instances_val2017.json --out report.json
# End to end through LiteRtVisionBackend (16-image fixture with emulated detections)
adb -s <serial> shell am instrument -w -r -e class com.fersaiyan.cyanbridge.hil.WalkingAidNpuBackendTest \
  -e yolo_fixture /data/local/tmp/npu/yolo/fixture-yolo11n \
  -e yolo_plain_model /data/local/tmp/npu/yolo/yolo11n.tflite \
  -e yolo_npu_model /data/local/tmp/npu/yolo/yolo11n_Qualcomm_SM8650_apply_plugin.tflite \
  com.fersaiyan.cyanbridge.test/androidx.test.runner.AndroidJUnitRunner
```

Executed on 2026-10-08:
- **Fold6:** the detector test (16 images, both detectors' 200 images with dumps) and
  the backend test pass. NPU detections equal the host emulation exactly; the CPU
  backend matches host CPU at recall 0.97 / precision 0.98.
- **Pixel 9a AVD:** the CPU parts and the bus-photo integration test pass; the NPU parts
  skip.

Sustained use (`-e yolo_soak_seconds 90`, host sampling `dumpsys meminfo` and temperatures):
- **NPU:** p50 11 → 14.5 ms and p95 ~18 ms for 90 s (about 70 fps); the chip stays at
  ~39 °C and the skin flat at 36.6 °C.
- **CPU:** slows from 41 to 58 ms per frame as the chip heats from 40 to 45 °C (skin 36.8
  → 39.1 °C).
- App PSS is about 240–290 MB in both cases.

The 200-image runs take 8 s (YOLO11n) and 65 s (YOLO-World) on the phone, vs hours in
the x86 emulator, so use the phone when one is attached.

## End-to-end sessions (WalkingAidSessionE2eTest)

Whole Walking Aid sessions on the emulator, with a recorded clip in place of the glasses' stream
(`WalkingAidTestHooks.videoPath`, debug builds only). Only the transport changes: LibVLC headless frames,
the detector, tracking, Explore narration, PP-OCR, speech, the goal question, "Answer only my voice" and the
production Pro relay (CI Pro account) are the real ones.

| Session | Clip | What it checks |
|---|---|---|
| bus (Explore) | `session_bus.mp4`, 60 s: head turn right over a street and back, then a 545 TRABALHADOR and a 216 CABRAL bus approaching (plates and fleet numbers on the fronts) | goal "bus to Cabral"; people described at most twice despite the head turn; no worn accessories; ≥ 0.7 s between descriptions and ≤ 24 per minute; Cabral announced only once its bus is in view, Trabalhador never; no plate or fleet number spoken; another voice's mid-session question blocked with no AI request; the wearer's "What is in front of me?" answered from Walking Aid's newest frame; Walking Aid silent while the assistant listens or answers |
| ride | `session_ride.mp4`, 52 s: street, a black car JPQ9870, then the silver Renault Duster AYO9034 | an Uber-style notification ("Renault Duster prata • AYO9034") parsed; another voice's goal answer gets "Not your voice" and the wearer is asked again; the ride described at the start (car, colour, plate) and announced only when the Duster is in view |
| popup (WalkingAidRideAccessTest) | the settings row | turning on ride and bus help without notification access opens the access dialog; the row shows the state |

```bash
bash tools/hil/run_walking_aid_e2e.sh <emulator-serial> [testMethod]
```

The runner checks the clips against `tools/hil/walking_aid_e2e_clips.tsv` (build them with
`tools/hil/make_walking_aid_e2e_clips.py <photos> ~/.cache/cyanbridge/walking-aid-e2e`; the photos are listed in
its docstring), stages the YOLOX walking detector (`WALKING_AID_E2E_DETECTOR=yolo11n` stages YOLO11n instead and,
on a read-only emulator, removes YOLOX for a comparison run) and the clips, links the CI Pro account, runs the test and writes
`build/hil/results/walking-aid-e2e/`: one `<session>.jsonl` timeline per session, `report.md` (what was said when,
in clip time, pace statistics, detection-to-speech latency, questions) and `<session>_review.mp4` (the clip with
the speech as subtitles and synthesized audio at the moments it was spoken). Without clips or a Pro token it
prints SKIP and exits 0. Each run makes two Pro questions plus, on emulators without an on-device recognizer, two
relay transcriptions of the goal answers.
