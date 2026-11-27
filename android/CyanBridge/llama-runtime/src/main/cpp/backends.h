#pragma once

#include "ggml-backend.h"
#include <string>

// ggml backends are separate modules (GGML_BACKEND_DL). The bridges load them by library name, which Android's
// linker resolves inside the APK, so native libraries don't have to be extracted to nativeLibraryDir.
namespace cyan {

// Loads the best CPU backend this phone supports (dotprod/i8mm/SVE/SME variants) once. Throws if none loads.
void ensure_cpu_backend();

// Loads the Vulkan backend once per process and returns its first GPU device, or nullptr when there is no
// Vulkan backend in this build or no usable GPU. Vulkan's driver is only touched here, never on the CPU path.
ggml_backend_dev_t ensure_gpu_backend();

}  // namespace cyan
