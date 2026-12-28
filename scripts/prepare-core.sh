#!/usr/bin/env bash
# Linux x86_64 / macOS; downloads are only needed once per checkout.
set -euo pipefail
cd "$(dirname "$0")/.."
rev=39021c5372df3d311c9968583c60331e03ab097b
root="$PWD/build/tinyasr"
out="$PWD/app/build/generated/aurel"
check_hash() {
  if command -v sha256sum >/dev/null; then sha256sum "$1"; else shasum -a 256 "$1"; fi | cut -d' ' -f1
}
while read -r hash path; do
  file="$root/$path"
  if [[ ! -f "$file" || "$(check_hash "$file")" != "$hash" ]]; then
    mkdir -p "$(dirname "$file")"
    curl -fsSL --retry 3 "https://raw.githubusercontent.com/dkaraush/tinyasr/$rev/$path" -o "$file.part"
    [[ "$(check_hash "$file.part")" == "$hash" ]] || { echo "Invalid SHA-256: $path" >&2; exit 1; }
    mv "$file.part" "$file"
  fi
done < scripts/tinyasr.sha256

# Leave the pinned upstream files intact, so offline builds stay reproducible.
# Keep only the build inputs in a separate source tree, never re-patch a patched copy.
patched="$PWD/build/tinyasr-aurel"
mkdir -p "$patched"
cp -R "$root/src" "$root/Cargo.toml" "$root/LICENSE" "$root/README.md" "$patched/"
patch -s -d "$patched" -p1 < scripts/aurel-file.patch
mkdir -p "$out/assets/asr"
for artifact in en-ru-uk.tzf silero_vad.onnx; do
  rm -f "$out/assets/asr/$artifact.gz"
  cp "$root/models/$artifact.gz" "$out/assets/asr/$artifact.pack"
done
cp "$root/LICENSE" "$out/assets/asr/LICENSE.txt"
if [[ "${1:-}" == --models-only ]]; then exit 0; fi
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Android NDK r28c directory}"
case "$(uname -s)" in
  Linux) host=linux-x86_64 ;;
  Darwin) host=darwin-x86_64 ;;
  *) exit 2 ;;
esac
bin="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$host/bin"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$bin/aarch64-linux-android24-clang"
export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$bin/x86_64-linux-android24-clang"
export CARGO_TARGET_DIR="$PWD/core/target"
for pair in arm64-v8a:aarch64-linux-android x86_64:x86_64-linux-android; do
  abi=${pair%:*}; target=${pair#*:}
  cargo build --manifest-path core/Cargo.toml --release --locked --target "$target"
  mkdir -p "$out/jniLibs/$abi"
  "$bin/llvm-strip" --strip-unneeded "$CARGO_TARGET_DIR/$target/release/libaurel_core.so" -o "$out/jniLibs/$abi/libaurel_core.so"
done
