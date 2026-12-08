// swift-tools-version: 5.9
// On-device LLM runtimes for the CyanBridge iOS host (Android: llamacpp-kotlin + litertlm-android).
//
// - llama: Frameworks/llama.xcframework, built by ios/scripts/build_llama_xcframework.sh (not committed,
//   because llama.cpp's release zip has no iOS-simulator slice).
// - LiteRTLM: our build of Google's LiteRT-LM v0.20.0 C runtime (Frameworks/CLiteRTLM.xcframework, built by
//   ios/scripts/build_litertlm_xcframework.sh, not committed) plus its Apache-2.0 Swift wrapper (Sources/LiteRTLM).
//   Both add one option, prefillPrefaceOnInit, which the system-prompt cache needs and Google's release lacks.
//   Our build cannot compile an LLM's GPU programs (Google's closed code): Google's runtime, renamed CLiteRTLMGoogle
//   (ios/scripts/fetch_google_litertlm.sh) and embedded unlinked by the app target, compiles them into the shared cache
//   folder when needed (CyanLocalModels' GoogleGpuWarmup). Depending on the LiteRT-LM repo directly makes SwiftPM
//   clone its multi-GB history, so only the wrapper is vendored.
import PackageDescription

let package = Package(
    name: "CyanLocalModels",
    platforms: [.iOS("16.4")],
    products: [
        .library(name: "CyanLocalModels", targets: ["CyanLocalModels"]),
    ],
    targets: [
        .binaryTarget(name: "llama", path: "Frameworks/llama.xcframework"),
        .binaryTarget(name: "CLiteRTLM", path: "Frameworks/CLiteRTLM.xcframework"),
        .target(
            name: "LiteRTLM",
            dependencies: ["CLiteRTLM"],
            exclude: ["LICENSE"]
        ),
        .target(
            name: "CyanLocalModels",
            dependencies: ["LiteRTLM", "llama"]
        ),
    ]
)
