# LiteRT-LM 0.20.0 + CyanBridge patches

Drop-in replacement for `com.google.ai.edge.litertlm:litertlm-android:0.20.0`, built from LiteRT-LM tag
`v0.20.0` (Apache License 2.0) plus the six patches in `patches/`. The CyanBridge app needs Maven
`com.google.ai.edge.litert:litert` and `litert-gpu` 2.4.0 next to it (the .so loads `libLiteRt.so` at runtime).

Patches: build config (API 26, JNI-only exports) · A: `Reset()` clears the KV state once (upstream #4828) ·
B: lazy vision executor, `visionEnabled`, `releaseVisionExecutor()` · C: `gpuWeightConfig`
(`convertWeightsOnGpu`) · D: conversation/session state save/load with fingerprints (upstream #4527) ·
Apache-2.0 modification notices. Details and measurements: `CHANGES.md` in the release.

Rebuild:
    git clone https://github.com/google-ai-edge/LiteRT-LM.git && cd LiteRT-LM && git checkout v0.20.0
    git am ../patches/*.patch && cd ..
    ./build.sh --abis "arm64-v8a x86_64"      # Bazel via bazelisk, Android SDK, NDK 29.0.14206865, clang 21 host
Output: out/<stamp>/ with the AAR, SHA256SUMS and the patch list. A cold build takes about an hour.

## In the CyanBridge build

The app uses the published build of these patches by default (owner decision 2026-12-07):

- Release: [`litertlm-0.20.0-cyanbridge.1`](https://github.com/FerSaiyan/Alternative-HeyCyan-App-and-SDK/releases/tag/litertlm-0.20.0-cyanbridge.1)
- Asset: `litertlm-0.20.0-cyanbridge-22ef37b966.aar`
- sha256: `ad3f3993032df1cdccfd6ab4521ffb300b26c6e464f23bcde8b8331005e78bca`

`app/build.gradle` pins the tag, asset name and sha256. `:app:downloadPatchedLiteRtLm` downloads the asset once into
`<Gradle user home>/caches/cyanbridge-litertlm/<tag>/`, verifies the sha256 (a mismatch fails the build) and every
later build, offline too, uses the cached file. The AAR itself is not committed.

- `-PlocalLiteRtLmAarPath=<aar>`: a local build of these patches instead (development).
- `-PstockLiteRtLm=true`: Maven `com.google.ai.edge.litertlm:litertlm-android:0.20.0` (unpatched, for comparison); the
  app then compiles `src/litertlmstock` (no-op stubs for the patched API).

## Bumping the runtime

1. Rebase the patches on the new upstream tag: `git checkout v<new>`, `git am patches/*.patch`, fix conflicts, then
   `git format-patch v<new>` into `patches/` (keep the numbering and the notices patch last).
2. Rebuild with `./build.sh` and test (Device Run: load, spoken question, photo question, state restore on CPU).
3. Create a new GitHub release `litertlm-<new>-cyanbridge.<n>` with the AAR, its SHA256SUMS and the patch list.
4. Update `patchedLiteRtLmTag`, `patchedLiteRtLmAsset` and `patchedLiteRtLmSha256` in `app/build.gradle`, the
   supported `liteRtLmVersion` checks, and this README.

License: LiteRT-LM is Apache-2.0 (Copyright Google LLC). The patches are modifications under the same license; each
modified file carries a modification notice (patch 0006).
