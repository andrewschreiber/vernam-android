#!/usr/bin/env bash
# Builds vernam-ffi for Android in ~/git/vernam and brings the outputs into this module:
#   vernam/src/main/jniLibs/<abi>/libvernam_ffi.so   (gitignored)
#   vernam/src/main/jniLibs/VERNAM_FFI_REV           (gitignored stamp: the core revision built)
#   vernam/src/main/jniLibs/VERNAM_FFI_SIBLINGS      (gitignored stamp: the sibling revisions built)
#   vernam/src/main/java/chat/vernam/ffi/vernam_ffi.kt (generated, committed)
#
#   vernam/scripts/sync-ffi.sh            # build the core revision pinned in vernam/FFI_REV
#   vernam/scripts/sync-ffi.sh --update   # pin the core's current HEAD instead, then build it
#
# vernam/FFI_REV pins the core revision that the committed bindings belong to. Without
# --update, the core checkout must be at that revision, or at a later one whose crates and
# Cargo files are identical to it, and its crates must have no uncommitted change. The build
# must then reproduce the committed vernam_ffi.kt byte for byte. The :vernam preBuild check
# (checkVernamNative) compares the stamps with vernam/FFI_REV and vernam/FFI_SIBLINGS.
#
# The core's vernam-ffi depends on sibling checkouts by path (../vernam-otp and ../camera-entropy
# beside the core). FFI_REV does not cover them, so vernam/FFI_SIBLINGS pins each one's revision
# ("<name> <sha>" per line). The same rules apply to each sibling: no uncommitted change in its
# src or Cargo.toml, and HEAD at the pin or at a later revision with identical src and Cargo.toml.
# --update pins the siblings' current HEADs too.
#
# VERNAM_REPO overrides the core checkout (default ~/git/vernam). The build goes through the
# core's scripts/heavy.sh (one heavy build at a time on a shared box) when it exists.
set -euo pipefail

MODULE_DIR="$(cd "$(dirname "$0")/.." && pwd)"
CORE="${VERNAM_REPO:-$HOME/git/vernam}"
BUILD="$CORE/crates/vernam-ffi/scripts/build-android.sh"
REV_FILE="$MODULE_DIR/FFI_REV"
SIB_FILE="$MODULE_DIR/FFI_SIBLINGS"
SIBLINGS=(vernam-otp camera-entropy)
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

# The siblings, beside the core (vernam-ffi's Cargo.toml: path = "../../../<name>").
SIB_INPUTS=(src Cargo.toml)
SIB_LINES=""
for name in "${SIBLINGS[@]}"; do
  dir="$(cd "$CORE/.." && pwd)/$name"
  [ -d "$dir/.git" ] || [ -f "$dir/.git" ] || { echo "no sibling checkout $dir (the core builds against it)" >&2; exit 1; }
  head="$(git -C "$dir" rev-parse HEAD)"
  if ! git -C "$dir" diff --quiet HEAD -- "${SIB_INPUTS[@]}" || [ -n "$(git -C "$dir" ls-files --others --exclude-standard -- "${SIB_INPUTS[@]}")" ]; then
    echo "sibling $dir has uncommitted changes in src or Cargo.toml: commit them first" >&2
    exit 1
  fi
  if [ "$UPDATE" = 1 ]; then
    pin="$head"
  else
    pin="$(awk -v n="$name" '$1 == n { print $2 }' "$SIB_FILE" 2>/dev/null || true)"
    [ -n "$pin" ] || { echo "vernam/FFI_SIBLINGS has no pin for $name: run with --update" >&2; exit 1; }
    if [ "$pin" != "$head" ] && ! git -C "$dir" diff --quiet "$pin" "$head" -- "${SIB_INPUTS[@]}"; then
      echo "sibling $dir HEAD $head differs from the pinned $pin (vernam/FFI_SIBLINGS) in src or Cargo.toml." >&2
      echo "Check out $pin there, or run with --update to move the pins." >&2
      exit 1
    fi
  fi
  SIB_LINES+="$name $pin"$'\n'
done

export VERNAM_JNILIBS="$MODULE_DIR/src/main/jniLibs"
mkdir -p "$VERNAM_JNILIBS"
rm -f "$VERNAM_JNILIBS/VERNAM_FFI_REV" "$VERNAM_JNILIBS/VERNAM_FFI_SIBLINGS"
if [ "${VERNAM_HEAVY:-0}" = 1 ] && [ -x "$CORE/scripts/heavy.sh" ]; then
  "$CORE/scripts/heavy.sh" "$BUILD"
else
  "$BUILD"
fi

if [ "$UPDATE" = 1 ]; then
  cp "$GEN_KT" "$KT"
  echo "$PIN" > "$REV_FILE"
  printf '%s' "$SIB_LINES" > "$SIB_FILE"
elif ! cmp -s "$GEN_KT" "$KT"; then
  echo "the bindings built at $PIN differ from the committed $KT; the pin is wrong" >&2
  exit 1
fi
echo "$PIN" > "$VERNAM_JNILIBS/VERNAM_FFI_REV"
printf '%s' "$SIB_LINES" > "$VERNAM_JNILIBS/VERNAM_FFI_SIBLINGS"
echo "vernam core $PIN: libvernam_ffi.so and bindings in place"
printf '%s' "$SIB_LINES" | sed 's/^/  sibling /'
