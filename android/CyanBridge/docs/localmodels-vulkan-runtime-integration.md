# llama.cpp runtime: CPU variants and the Vulkan GPU path

`:llama-runtime` builds upstream llama.cpp v1.0.0 + `libmtmd` from source (pinned revision and SHA-256 in
`llama-runtime/src/main/cpp/CMakeLists.txt`) behind a small JNI bridge (`bridge.cpp`, `UpstreamLlamaBridge`).
It runs GGUF models; LiteRT-LM packages use a different runtime.

## Backends are runtime modules

The build uses `GGML_BACKEND_DL`: ggml's backends are separate libraries that `backends.cpp` loads at run time,
by file name, which Android's linker resolves inside the APK (native libraries are not extracted).

- **CPU (always).** arm64 builds seven CPU variants (`libggml-cpu-android_armv8.0_1.so` up to ARMv9.2 + SME,
  `GGML_CPU_ALL_VARIANTS`) plus KleidiAI matmul kernels. The loader scores every variant with ggml's
  `ggml_backend_score` (kernel HWCAP bits) and loads the best one. An ARMv8.0 phone scores 0 on every
  dotprod/i8mm variant, so it never loads one. (The old `llamacpp-kotlin` wrapper loaded a dotprod build on
  ARMv8.0 phones and crashed with SIGILL; see `worklog.md`.) x86_64 (emulators) has one baseline CPU module.
- **Vulkan (arm64, off by default since 2026-11-26).** Built only with `-PllamaVulkan=true` plus a Vulkan SDK.
  Device Run on 2026-11-25 gave garbage output on Adreno 750/830 and PowerVR, 0.5x CPU speed on Mali-G720 and
  1.1x on Xclipse 940, with 2-6 s to the first token, so it stays out of builds until upstream matures (it also
  added 33 MB of shaders). When built, `libggml-vulkan.so` is loaded only for a GPU load (`gpuLayers != 0`). Creating a
  Vulkan instance happens there and nowhere else, so CPU users never touch the GPU driver. A CPU load made after
  Vulkan was loaded passes an empty device list, so it stays on the CPU.

## App behaviour

- GGUF models default to **CPU**. Saving Local Models settings with **GPU** selected opts in
  (`LlamaGpuGuard.optIn`). A GPU value stored by older versions, which ran on the CPU anyway, does not turn
  Vulkan on.
- `LlamaGpuGuard` writes a marker before the first GPU load and the first GPU reply in a process, and clears it
  when the step returns. A Vulkan driver crash kills the process natively; the marker survives, and from then on
  this phone uses the CPU for that app version. Saving GPU again allows one more try. A Kotlin-visible failure
  (no GPU, `vkCreateDevice` error) is not a crash: the engine falls back to the CPU.
- Diagnostics report `llama_gpu` (not in this build / available, not chosen / on / blocked) and the load result
  (`gpu=<device> layers=<n>` in the engine log, `EngineLoadResult.activeBackend`).

## Building with Vulkan

Vulkan needs `glslc`, `vulkan.hpp` and SPIRV-Headers on the build host. The NDK has none of them. Use the LunarG
Linux SDK (tested: 1.4.363.1):

```bash
# local.properties (not committed)
vulkan.sdk=/home/<you>/tools/vulkan-sdk/1.4.363.1/x86_64
```

or `-PvulkanSdk=...`, or `$VULKAN_SDK`. Without an SDK the build is CPU-only, `BuildConfig.LLAMA_VULKAN` is
false, and Local Models settings say GPU isn't available for GGUF models. ggml-vulkan resolves every Vulkan
call through a runtime dispatcher (only `vkGetInstanceProcAddr` is linked), so the SDK's newer headers are safe
with Android API 28's `libvulkan.so`.

## Host smoke test

`scripts/localmodels/test_upstream_llama_jni.sh` builds the same CMake project on Linux and runs the JNI
contract (`src/testHost/.../UpstreamLlamaBridge.java`): chat streaming, grammar, media rejection, embeddings,
and with a 4th argument `gpu` (and `VULKAN_SDK`) a full-offload Vulkan reply plus a CPU load after Vulkan.

```bash
VULKAN_SDK=~/tools/vulkan-sdk/1.4.363.1/x86_64 \
CYAN_JNI_INCLUDE_DIR=$ANDROID_HOME/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include \
  scripts/localmodels/test_upstream_llama_jni.sh <llama.cpp v1.0.0 source> chat.gguf embedding.gguf gpu
```

Desktop Vulkan passing says nothing about phone GPUs. Upstream has open Mali issues (slow cooperative-matrix
prefill, crashes, NaN output with Qwen3.5 vision), so check speed and output quality on real phones (Mali,
Adreno, Xclipse) before making GPU the default.
