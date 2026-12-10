#!/usr/bin/env bash
# Builds vernam-ffi for Android in ~/git/vernam and brings the outputs into this module:
#   vernam/src/main/jniLibs/<abi>/libvernam_ffi.so   (gitignored)
#   vernam/src/main/jniLibs/VERNAM_FFI_REV           (gitignored stamp: the core revision built)
#   vernam/src/main/java/chat/vernam/ffi/vernam_ffi.kt (generated, committed)
#
#   vernam/scripts/sync-ffi.sh            # build the core revision pinned in vernam/FFI_REV
#   vernam/scripts/sync-ffi.sh --update   # pin the core's current HEAD instead, then build it
#
# vernam/FFI_REV pins the core revision that the committed bindings belong to. Without
# --update, the core checkout must be at that revision, or at a later one whose crates and
# Cargo files are identical to it, and its crates must have no uncommitted change. The build
# must then reproduce the committed vernam_ffi.kt byte for byte. The :vernam preBuild check
# (checkVernamNative) compares the stamp with vernam/FFI_REV.
#
# VERNAM_REPO overrides the core checkout (default ~/git/vernam). The build goes through the
# core's scripts/heavy.sh (one heavy build at a time on a shared box) when it exists.
set -euo pipefail

MODULE_DIR="$(cd "$(dirname "$0")/.." && pwd)"
CORE="${VERNAM_REPO:-$HOME/git/vernam}"
BUILD="$CORE/crates/vernam-ffi/scripts/build-android.sh"
REV_FILE="$MODULE_DIR/FFI_REV"
KT="$MODULE_DIR/src/main/java/chat/vernam/ffi/vernam_ffi.kt"
GEN_KT="$CORE/crates/vernam-ffi/bindings/kotlin/chat/vernam/ffi/vernam_ffi.kt"
[ -x "$BUILD" ] || { echo "no $BUILD (set VERNAM_REPO)" >&2; exit 1; }

UPDATE=0
[ "${1:-}" = "--update" ] && UPDATE=1

# Inputs of the native library and the bindings (the Swift bindings are not).
INPUTS=(crates Cargo.toml Cargo.lock ':(exclude)crates/vernam-ffi/bindings')
HEAD_REV="$(git -C "$CORE" rev-parse HEAD)"
if ! git -C "$CORE" diff --quiet HEAD -- "${INPUTS[@]}"; then
  echo "core $CORE has uncommitted changes in its crates: commit them first" >&2
  exit 1
fi
if [ "$UPDATE" = 1 ]; then
  PIN="$HEAD_REV"
else
  PIN="$(tr -d '[:space:]' < "$REV_FILE")"
  if [ "$PIN" != "$HEAD_REV" ] && ! git -C "$CORE" diff --quiet "$PIN" "$HEAD_REV" -- "${INPUTS[@]}"; then
    echo "core HEAD $HEAD_REV differs from the pinned $PIN (vernam/FFI_REV) in its crates." >&2
    echo "Check out $PIN in $CORE, or run with --update to move the pin." >&2
    exit 1
  fi
fi

export VERNAM_JNILIBS="$MODULE_DIR/src/main/jniLibs"
mkdir -p "$VERNAM_JNILIBS"
rm -f "$VERNAM_JNILIBS/VERNAM_FFI_REV"
if [ -x "$CORE/scripts/heavy.sh" ]; then
  "$CORE/scripts/heavy.sh" "$BUILD"
else
  "$BUILD"
fi

if [ "$UPDATE" = 1 ]; then
  cp "$GEN_KT" "$KT"
  echo "$PIN" > "$REV_FILE"
elif ! cmp -s "$GEN_KT" "$KT"; then
  echo "the bindings built at $PIN differ from the committed $KT; the pin is wrong" >&2
  exit 1
fi
echo "$PIN" > "$VERNAM_JNILIBS/VERNAM_FFI_REV"
echo "vernam core $PIN: libvernam_ffi.so and bindings in place"
