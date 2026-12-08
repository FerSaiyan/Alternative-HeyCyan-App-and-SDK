#!/usr/bin/env bash
# Build the LiteRT-LM Android runtime (liblitertlm_jni.so per ABI + Kotlin classes) and pack a drop-in AAR
# replacing com.google.ai.edge.litertlm:litertlm-android:<version>.
#
# Usage: build.sh [--abis "arm64-v8a x86_64"] [--src DIR] [--out DIR] [--jobs N] [--stamp NAME] [--no-kotlin]
#                 [--fst-constraints]
# --fst-constraints: Gemma tool-call constraints through the prebuilt FST provider (like the official AAR, which links
#   it statically); the AAR then also ships prebuilt/<abi>/libGemmaModelConstraintProvider.so (~19 MB per ABI).
#   Default: LLGuidance tool-call constraints (--define=LITERT_LM_FST_CONSTRAINTS_DISABLED=1), self-contained .so.
# Defaults: src = ./LiteRT-LM (v0.20.0 with the patches applied: git am patches/*.patch),
#           out = ./out/<stamp>.
# Needs: Bazel via bazelisk (version from .bazelversion), Android SDK, NDK r29
# (29.0.14206865 = the NDK the official 0.20.0 AAR was built with; LiteRT-LM docs require r28b+).
set -euo pipefail

SRC=${SRC:-$PWD/LiteRT-LM}
ABIS="arm64-v8a x86_64"
JOBS=8
STAMP=""
KOTLIN=1
FST=0
OUT_ROOT=${OUT_ROOT:-$PWD/out}
while [[ $# -gt 0 ]]; do
  case "$1" in
    --abis) ABIS="$2"; shift 2;;
    --src) SRC="$2"; shift 2;;
    --out) OUT_ROOT="$2"; shift 2;;
    --jobs) JOBS="$2"; shift 2;;
    --stamp) STAMP="$2"; shift 2;;
    --no-kotlin) KOTLIN=0; shift;;
    --fst-constraints) FST=1; shift;;
    *) echo "unknown arg $1" >&2; exit 2;;
  esac
done

export ANDROID_HOME=${ANDROID_HOME:-$HOME/Android/Sdk}
export ANDROID_SDK_ROOT=$ANDROID_HOME
export ANDROID_NDK_HOME=${ANDROID_NDK_HOME:-$ANDROID_HOME/ndk/29.0.14206865}
BAZEL=${BAZEL:-bazelisk}
# Own output base so `bazel clean --expunge` only touches this build.
OUTPUT_BASE=${OUTPUT_BASE:-$PWD/bazel-output-base}

cd "$SRC"
VERSION=$(sed -n 's/^VERSION *= *"\(.*\)"/\1/p' version.bzl 2>/dev/null || true)
REV=$(git rev-parse --short=10 HEAD)
DIRTY=$(git diff --quiet HEAD && echo "" || echo "-dirty")
[[ -z "$STAMP" ]] && STAMP="$(date +%Y%m%d-%H%M)-${REV}${DIRTY}"
OUT=$OUT_ROOT/$STAMP
mkdir -p "$OUT"
echo "src=$SRC rev=$REV$DIRTY version=${VERSION:-?} out=$OUT"

# Host tools (protoc, flatc, rust proc-macros...) need a C++20 clang with std::source_location; Ubuntu's default
# clang 14 fails on absl. Use clang-21 if present.
HOST_CC=${HOST_CC:-$(command -v clang-21 || command -v clang)}
HOST_CXX=${HOST_CXX:-$(command -v clang++-21 || command -v clang++)}
COMMON=(--jobs="$JOBS" --local_ram_resources='HOST_RAM*.4'
        --repo_env=CC="$HOST_CC" --repo_env=CXX="$HOST_CXX" --action_env=CC="$HOST_CC" --action_env=CXX="$HOST_CXX"
        --define=litert_runtime_link_mode=dynamic)  # NEEDED libLiteRt.so from Maven litert:2.4.0, like the stock AAR
[[ $FST == 0 ]] && COMMON+=(--define=LITERT_LM_FST_CONSTRAINTS_DISABLED=1)

declare -A CFG=([arm64-v8a]=android_arm64 [x86_64]=android_x86_64 [armeabi-v7a]=android_arm)
for abi in $ABIS; do
  cfg=${CFG[$abi]}
  echo "=== $abi ($cfg)"
  EXTRA=()
  # NDK r29's clang 21 lacks the final AVX10.2 intrinsic names that highway uses; x86_64 is for emulators only.
  [[ $abi == x86_64 ]] && EXTRA+=(--copt=-DHWY_DISABLED_TARGETS=HWY_AVX10_2)
  "$BAZEL" --output_base="$OUTPUT_BASE" build --config="$cfg" "${COMMON[@]}" "${EXTRA[@]}" \
      //kotlin/java/com/google/ai/edge/litertlm/jni:litertlm_jni
  mkdir -p "$OUT/aar/jni/$abi"
  so=$(readlink -f bazel-bin/kotlin/java/com/google/ai/edge/litertlm/jni/liblitertlm_jni.so)
  cp -f "$so" "$OUT/aar/jni/$abi/liblitertlm_jni.so"
  chmod 644 "$OUT/aar/jni/$abi/liblitertlm_jni.so"
  # Strip (the Gradle app build strips anyway; keeps the AAR small).
  "$ANDROID_NDK_HOME"/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip --strip-unneeded \
      "$OUT/aar/jni/$abi/liblitertlm_jni.so"
  if [[ $FST == 1 ]]; then
    pre=$SRC/prebuilt/android_${abi/arm64-v8a/arm64}/libGemmaModelConstraintProvider.so
    cp -f "$pre" "$OUT/aar/jni/$abi/"
  fi
done
[[ $KOTLIN == 0 ]] && { echo "jni only: $OUT/aar/jni"; exit 0; }

echo "=== Kotlin classes"
"$BAZEL" --output_base="$OUTPUT_BASE" build --config=android_arm64 "${COMMON[@]}" \
    //kotlin/java/com/google/ai/edge/litertlm:litertlm-android
KT_DIR=bazel-bin/kotlin/java/com/google/ai/edge/litertlm
JAR=""
for cand in "$KT_DIR/litertlm-android_kt.jar" "$KT_DIR/litertlm-android.jar" "$KT_DIR/liblitertlm-android.jar"; do
  [[ -f "$cand" ]] && JAR="$cand" && break
done
[[ -z "$JAR" ]] && { echo "Kotlin jar not found in $KT_DIR" >&2; ls "$KT_DIR" >&2; exit 1; }
# Keep only com/google/ai/edge/litertlm classes (no R classes / kotlin metadata from deps).
TMPJ=$(mktemp -d)
(cd "$TMPJ" && unzip -q "$SRC/$JAR" 'com/google/ai/edge/litertlm/*' 'META-INF/*.kotlin_module' 2>/dev/null || true)
(cd "$TMPJ" && find . -type f | sort | zip -q -X -@ "$OUT/aar/classes.jar")
rm -rf "$TMPJ"

echo "=== AAR"
STOCK_AAR=${STOCK_AAR:-$(ls $HOME/.gradle/caches/modules-2/files-2.1/com.google.ai.edge.litertlm/litertlm-android/0.20.0/*/litertlm-android-0.20.0.aar | head -1)}
TMPA=$(mktemp -d)
(cd "$TMPA" && unzip -q "$STOCK_AAR" AndroidManifest.xml R.txt LICENSE THIRD_PARTY_NOTICE.txt)
cp "$TMPA"/{AndroidManifest.xml,R.txt,LICENSE,THIRD_PARTY_NOTICE.txt} "$OUT/aar/"
rm -rf "$TMPA"
mkdir -p "$OUT/aar/res"
[[ -f "$SRC/CYANBRIDGE_PATCHES.md" ]] && cp "$SRC/CYANBRIDGE_PATCHES.md" "$OUT/aar/CYANBRIDGE_PATCHES.md"
AAR_NAME="litertlm-${VERSION:-0.20.0}-cyanbridge-${REV}${DIRTY}.aar"
(cd "$OUT/aar" && rm -f "../$AAR_NAME" && find . -type f -o -type d -name res | sed 's|^\./||' | grep -v '^\.$' | sort | zip -q -X -@ "../$AAR_NAME")
(cd "$OUT" && sha256sum "$AAR_NAME" aar/jni/*/liblitertlm_jni.so aar/classes.jar > SHA256SUMS)
git -C "$SRC" log --oneline v0.20.0..HEAD > "$OUT/patches.txt" || true
echo "built $OUT/$AAR_NAME"
cat "$OUT/SHA256SUMS"
