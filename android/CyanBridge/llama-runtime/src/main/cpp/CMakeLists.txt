cmake_minimum_required(VERSION 3.22)
project(cyan_llama LANGUAGES C CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# ggml backends are runtime modules (GGML_BACKEND_DL): the bridge loads the best CPU variant for the phone,
# and opens Vulkan only when the user picks GPU, so a broken GPU driver can't affect CPU users.
set(BUILD_SHARED_LIBS ON CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL ON CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_LLAMAFILE OFF CACHE BOOL "" FORCE)
if(ANDROID_ABI STREQUAL "arm64-v8a")
    # Seven CPU builds from ARMv8.0 to ARMv9.2+SME; KleidiAI adds dotprod/i8mm/SME2 matmul kernels for Q4_0/Q8_0/K-quants.
    set(GGML_SYSTEM_ARCH "ARM" CACHE STRING "" FORCE)
    set(GGML_CPU_ALL_VARIANTS ON CACHE BOOL "" FORCE)
    set(GGML_CPU_KLEIDIAI ON CACHE BOOL "" FORCE)
elseif(ANDROID_ABI STREQUAL "x86_64")
    # Emulator only: one baseline CPU build.
    set(GGML_SYSTEM_ARCH "x86" CACHE STRING "" FORCE)
endif()
# Vulkan needs glslc, vulkan.hpp and SPIRV-Headers from a Vulkan SDK (CYAN_VULKAN_SDK); arm64 only on Android.
if(CYAN_VULKAN_SDK AND (ANDROID_ABI STREQUAL "arm64-v8a" OR NOT ANDROID))
    set(GGML_VULKAN ON CACHE BOOL "" FORCE)
    set(Vulkan_GLSLC_EXECUTABLE "${CYAN_VULKAN_SDK}/bin/glslc" CACHE FILEPATH "" FORCE)
    set(SPIRV-Headers_DIR "${CYAN_VULKAN_SDK}/share/cmake/SPIRV-Headers" CACHE PATH "" FORCE)
    # The NDK has the C headers and libvulkan.so but not vulkan.hpp (and distro headers may be too old).
    # ggml-vulkan resolves every Vulkan call through its runtime dispatcher, so the SDK headers are safe
    # against API 28's libvulkan.so.
    set(Vulkan_INCLUDE_DIR "${CYAN_VULKAN_SDK}/include" CACHE PATH "" FORCE)
else()
    set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
endif()
# The shared-Gemma decision prototype (cyan_shared_gemma) needs llama-common chat templates.
if(CYAN_SHARED_GEMMA)
    set(LLAMA_BUILD_COMMON ON CACHE BOOL "" FORCE)
else()
    set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
endif()
set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
set(LLAMA_OPENSSL OFF CACHE BOOL "" FORCE)
set(LLAMA_SUBPROCESS OFF CACHE BOOL "" FORCE)
set(MTMD_VIDEO OFF CACHE BOOL "" FORCE)

# Official llama.cpp + libmtmd (v1.0.0); pin both revision and archive digest.
if(CYAN_LLAMA_SOURCE_DIR)
    set(llama_upstream_SOURCE_DIR "${CYAN_LLAMA_SOURCE_DIR}")
    add_subdirectory("${llama_upstream_SOURCE_DIR}" llama-upstream)
else()
    include(FetchContent)
    FetchContent_Declare(llama_upstream
        URL https://codeload.github.com/ggml-org/llama.cpp/tar.gz/b1b770d90d94cad9e9ea5b993bdbc383a522fb28
        URL_HASH SHA256=ae8556670b17c25931cd39eb7c95617650eaf6091bbcff206750583ddde1acb4)
    FetchContent_MakeAvailable(llama_upstream)
endif()
add_subdirectory("${llama_upstream_SOURCE_DIR}/tools/mtmd" mtmd)

# Backend module files for the loader (backends.cpp): file names on Android (found in the APK), paths on hosts.
get_property(_ggml_targets DIRECTORY "${llama_upstream_SOURCE_DIR}/ggml/src" PROPERTY BUILDSYSTEM_TARGETS)
set(_cpu_files "")
set(CYAN_BACKEND_MODULES "")
foreach(_t IN LISTS _ggml_targets)
    if(_t MATCHES "^ggml-cpu")
        get_target_property(_type ${_t} TYPE)
        if(_type STREQUAL "MODULE_LIBRARY")
            if(ANDROID)
                string(APPEND _cpu_files "\"$<TARGET_FILE_NAME:${_t}>\", ")
            else()
                string(APPEND _cpu_files "\"$<TARGET_FILE:${_t}>\", ")
            endif()
            list(APPEND CYAN_BACKEND_MODULES ${_t})
        endif()
    endif()
endforeach()
if(NOT _cpu_files)
    message(FATAL_ERROR "No ggml CPU backend module targets found")
endif()
if(GGML_VULKAN)
    list(APPEND CYAN_BACKEND_MODULES ggml-vulkan)
    if(ANDROID)
        set(_gpu_file "\"$<TARGET_FILE_NAME:ggml-vulkan>\"")
    else()
        set(_gpu_file "\"$<TARGET_FILE:ggml-vulkan>\"")
    endif()
else()
    set(_gpu_file "nullptr")
endif()
file(GENERATE OUTPUT "${CMAKE_CURRENT_BINARY_DIR}/generated/cyan_backend_files.h" CONTENT
"#pragma once
static const char * const CYAN_CPU_BACKEND_FILES[] = { ${_cpu_files} };
static const char * const CYAN_GPU_BACKEND_FILE = ${_gpu_file};
")
message(STATUS "cyan_llama backend modules: ${CYAN_BACKEND_MODULES}")

add_library(cyan_backends STATIC backends.cpp)
target_include_directories(cyan_backends PRIVATE "${CMAKE_CURRENT_BINARY_DIR}/generated")
target_link_libraries(cyan_backends PUBLIC llama ggml ${CMAKE_DL_LIBS})
# Modules aren't link dependencies, so build them with the bridge (Gradle packages every built library).
add_dependencies(cyan_backends ${CYAN_BACKEND_MODULES})

add_library(cyan_llama SHARED bridge.cpp)
target_link_libraries(cyan_llama PRIVATE cyan_backends llama mtmd)
if(ANDROID)
    target_link_libraries(cyan_llama PRIVATE android log)
else()
    # Host JNI smoke tests exercise the same bridge without an Android device.
    if(CYAN_JNI_INCLUDE_DIR)
        # The NDK's VM-neutral jni.h also works for host contract smokes.
        # Isolate it so the host compiler still uses its own libc headers.
        configure_file("${CYAN_JNI_INCLUDE_DIR}/jni.h" "${CMAKE_CURRENT_BINARY_DIR}/jni/jni.h" COPYONLY)
        set(JNI_INCLUDE_DIRS "${CMAKE_CURRENT_BINARY_DIR}/jni")
    else()
        find_package(JNI REQUIRED)
    endif()
    target_include_directories(cyan_llama PRIVATE ${JNI_INCLUDE_DIRS})
endif()
set(CYAN_PAGE_FLAGS "-Wl,-z,max-page-size=16384")
target_link_options(cyan_llama PRIVATE ${CYAN_PAGE_FLAGS})

# Opt-in shared-Gemma decision bridge (-PsharedGemmaPrototype=true): next-token label scoring.
if(CYAN_SHARED_GEMMA)
    add_library(cyan_shared_gemma SHARED shared_gemma_bridge.cpp)
    target_link_libraries(cyan_shared_gemma PRIVATE cyan_backends llama llama-common)
    if(ANDROID)
        target_link_libraries(cyan_shared_gemma PRIVATE android log)
    else()
        target_include_directories(cyan_shared_gemma PRIVATE ${JNI_INCLUDE_DIRS})
    endif()
    target_link_options(cyan_shared_gemma PRIVATE ${CYAN_PAGE_FLAGS})
endif()
