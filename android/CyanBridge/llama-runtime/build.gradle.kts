plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

val testAbi = providers.gradleProperty("testAbi").orNull?.trim()?.takeIf { it.isNotEmpty() }
val fastBuildRoot = providers.gradleProperty("cyanbridgeBuildRoot").orNull
// Also build the shared-Gemma decision prototype bridge (cyan_shared_gemma).
val sharedGemma = providers.gradleProperty("sharedGemmaPrototype").orNull == "true"
val abis = testAbi?.let(::listOf) ?: listOf("arm64-v8a", "x86_64")
// llama.cpp's Vulkan GPU backend is off unless -PllamaVulkan=true: on phones (Device Run 2026-11-25) it gave garbage
// on Adreno 750/830 and PowerVR and was slower than the CPU on Mali, so it waits for upstream to mature. When on, it
// needs a Vulkan SDK (the x86_64 folder with bin/glslc): -PvulkanSdk, $VULKAN_SDK, or vulkan.sdk in local.properties.
// Without it the build is CPU-only and the app says GPU isn't available.
val vulkanRequested = providers.gradleProperty("llamaVulkan").orNull == "true"
val vulkanSdk: String? = if (!vulkanRequested) null else (providers.gradleProperty("vulkanSdk").orNull
    ?: providers.environmentVariable("VULKAN_SDK").orNull
    ?: rootProject.file("local.properties").takeIf { it.isFile }?.readLines()
        ?.firstOrNull { it.trim().startsWith("vulkan.sdk=") }?.substringAfter("="))?.trim()?.takeIf { it.isNotEmpty() && file("$it/bin/glslc").isFile }
val llamaVulkan = vulkanSdk != null && "arm64-v8a" in abis

android {
    namespace = "com.fersaiyan.cyanbridge.llama"
    compileSdk = 36
    ndkVersion = "27.2.12479018"
    defaultConfig {
        minSdk = 28
        consumerProguardFiles("consumer-rules.pro")
        ndk { abiFilters += abis }
        buildConfigField("boolean", "LLAMA_VULKAN", llamaVulkan.toString())
        externalNativeBuild {
            cmake {
                // c++_shared: llama, ggml, mtmd and the backend modules are separate libraries now.
                arguments += listOf("-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON", "-DCMAKE_BUILD_TYPE=Release", "-DANDROID_STL=c++_shared")
                vulkanSdk?.let { arguments += "-DCYAN_VULKAN_SDK=$it" }
                // Optional checked-out source override for offline development builds.
                providers.gradleProperty("llamaSourceDir").orNull?.let {
                    arguments += "-DCYAN_LLAMA_SOURCE_DIR=$it"
                }
                // No target list: the ggml backend modules (CPU variants per ABI, Vulkan) are built and packaged
                // with the bridge libraries; LLAMA_BUILD_TOOLS etc. are off, so nothing else is in the build.
                if (sharedGemma) arguments += "-DCYAN_SHARED_GEMMA=ON"
            }
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
            // Keep native compilation state outside buildDirectory so Gradle
            // clean does not force a complete upstream llama rebuild.
            fastBuildRoot?.let { buildStagingDirectory = file("$it/native/llama-runtime") }
        }
    }
    buildFeatures { buildConfig = true }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
