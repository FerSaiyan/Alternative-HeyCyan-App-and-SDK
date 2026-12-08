#!/usr/bin/env bash
# Fetches Google's prebuilt CLiteRTLM (LiteRT-LM v0.20.0) and renames it CLiteRTLMGoogle, for the GPU warm-up
# (CyanLocalModels' GoogleGpuWarmup): the app links our own CLiteRTLM build (build_litertlm_xcframework.sh, which has
# prefillPrefaceOnInit for the system-prompt cache) and opens this one only to compile a model's GPU programs into the
# shared cache folder. Google's build has closed LLM GPU code that ours lacks; ours runs the programs it leaves there
# (iPhone 16e, 2026-11-30). The app target's "Embed Google LiteRT-LM" build phase copies and signs the right slice.
#
# usage: ios/scripts/fetch_google_litertlm.sh
set -euo pipefail

TAG="v0.20.0"
SHA256="ae6b2b2ea3e46964152110ad5bd64b754f39273add2eb4cc417bbbbd72c5e6e7"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
DEST="$ROOT/LocalModels/Frameworks/CLiteRTLMGoogle"
WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT

curl -fsSL -o "$WORK/CLiteRTLM.xcframework.zip" \
    "https://github.com/google-ai-edge/LiteRT-LM/releases/download/$TAG/CLiteRTLM.xcframework.zip"
echo "$SHA256  $WORK/CLiteRTLM.xcframework.zip" | shasum -a 256 -c -
ditto -x -k "$WORK/CLiteRTLM.xcframework.zip" "$WORK"

rm -rf "$DEST"
for slice in ios-arm64 ios-arm64-simulator; do
    src="$WORK/CLiteRTLM.xcframework/$slice/CLiteRTLM.framework"
    out="$DEST/$slice/CLiteRTLMGoogle.framework"
    mkdir -p "$out"
    cp "$src/CLiteRTLM" "$out/CLiteRTLMGoogle"
    cp "$src/Info.plist" "$out/Info.plist"
    [[ -f "$src/LICENSE" ]] && cp "$src/LICENSE" "$out/LICENSE"
    # Its own install name, so dyld never takes it for our linked CLiteRTLM.
    install_name_tool -id "@rpath/CLiteRTLMGoogle.framework/CLiteRTLMGoogle" "$out/CLiteRTLMGoogle" 2>/dev/null
    codesign --remove-signature "$out/CLiteRTLMGoogle" 2>/dev/null || true
    plutil -replace CFBundleExecutable -string CLiteRTLMGoogle "$out/Info.plist"
    plutil -replace CFBundleIdentifier -string com.google.odml.litertlm.CLiteRTLMGoogle "$out/Info.plist"
    plutil -replace CFBundleName -string CLiteRTLMGoogle "$out/Info.plist"
done
echo "$TAG" > "$DEST/version"
echo "Google CLiteRTLM $TAG -> $DEST (renamed CLiteRTLMGoogle)"
