#!/usr/bin/env bash
# Builds CLiteRTLM.xcframework (iPhone + Apple-silicon simulator) from LiteRT-LM with one option added to its C API:
# litert_lm_conversation_config_set_prefill_preface_on_init (Swift: ConversationConfig.prefillPrefaceOnInit). Android's
# LiteRT-LM API has it (ConversationConfig.prefillPrefaceOnInit); the stock iOS runtime does not, and the system-prompt
# cache (shared rules in LocalPromptCache) needs it to prime a conversation with the system turn alone.
#
# The patch (litertlm-prefill-preface-on-init.patch) also changes the Swift wrapper; copy swift/*.swift from the
# patched checkout into LocalModels/Sources/LiteRTLM when moving to another LiteRT-LM version.
#
# Needs Xcode and bazelisk (brew install bazelisk); the first build downloads ~10 GB of dependencies into Bazel's
# cache and takes about an hour on an M-series Mac.
#
# usage: ios/scripts/build_litertlm_xcframework.sh [LiteRT-LM tag]
set -euo pipefail

TAG="${1:-v0.20.0}"
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
PATCH="$ROOT/scripts/litertlm-prefill-preface-on-init.patch"
DEST="$ROOT/LocalModels/Frameworks/CLiteRTLM.xcframework"
WORK="${LITERTLM_WORK:-$HOME/litertlm-build}/LiteRT-LM-$TAG"

command -v bazelisk >/dev/null || { echo "bazelisk is required (brew install bazelisk)" >&2; exit 1; }

if [[ ! -d "$WORK/.git" ]]; then
    rm -rf "$WORK"
    git clone --depth 1 --branch "$TAG" https://github.com/google-ai-edge/LiteRT-LM.git "$WORK"
fi

cd "$WORK"
if ! grep -q prefill_preface_on_init c/conversation.h; then
    git apply "$PATCH"
fi
# rules_apple in this WORKSPACE has no requires_booted_simulator (only test targets use it).
sed -i '' '/requires_booted_simulator/d' swift/BUILD

# FST tool-call constraints need libGemmaModelConstraintProvider, whose source is not public: Google's own build links
# it in, ours would have to ship the prebuilt dylib next to the framework. CyanBridge sends no tools and no response
# format, so they are left out (llguidance stays for constrained decoding).
bazelisk build //swift:CLiteRTLM --config=ios --define=LITERT_LM_FST_CONSTRAINTS_DISABLED=1

ZIP="bazel-bin/swift/CLiteRTLM.xcframework.zip"
rm -rf "$DEST"
mkdir -p "$(dirname "$DEST")"
ditto -x -k "$ZIP" "$(dirname "$DEST")"
echo "$TAG + prefill_preface_on_init" > "$(dirname "$DEST")/CLiteRTLM.version"
echo "CLiteRTLM.xcframework ($TAG, patched) -> $DEST"
