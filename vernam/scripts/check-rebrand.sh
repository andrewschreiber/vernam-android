#!/usr/bin/env bash
# VERNAM: rebrand checks, as in the iOS fork's Scripts/vernam/check-rebrand.sh. Cheap, no build. Run
# after every upstream merge, after a translation pull (Signal's Crowdin merges touch every
# values-*/strings.xml), and before a release (vernam/scripts/release.mjs runs it).
#
# 1. The string overlay is current: `rebrand-strings.py --check` (every "Signal = this app" string
#    and the English overrides, in every locale). app_name is Vernam.
# 2. No notification channel name says Signal, in any locale: a NotificationChannel_* string that
#    still has "Signal" must have an overlay twin.
# 3. Signal's artwork is out of the app identity: the status-bar, in-app logo and splash drawables
#    are the generated Vernam ones (`render-brand-drawables.py --check`, Signal's density PNGs
#    stay deleted); every adaptive launcher icon (main and the nightly/staging flavors) points at
#    the Vernam layers; the API 31 splash too.
# 4. Signal's Maps, Giphy and Stripe keys stay out of the build, and the two hooks that switch the
#    features off are in place (the Gradle check checkVernamHooks guards the same two lines).
# 5. The APK file names say Vernam (the rename task), and no built APK in app/build/outputs says
#    Signal-Android.
# 6. The app id is chat.vernam.android and the manifest label is @string/app_name.
#
# Strings that name the Signal network, the account, the PIN or the protocol stay Signal on purpose
# (VERNAM.md, "Rebrand"). This script does not look at them.
set -euo pipefail

FORK="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$FORK"
export PYTHONDONTWRITEBYTECODE=1
fail=0
bad() { echo "FAIL: $*"; fail=1; }

# 1. Overlay.
python3 vernam/scripts/rebrand-strings.py --check >/dev/null 2>/tmp/vernam-rebrand.$$ || { bad "$(cat /tmp/vernam-rebrand.$$)"; }
rm -f /tmp/vernam-rebrand.$$
grep -qE '<string name="app_name"[^>]*>Vernam</string>' app/src/vernamBrand/res/values/strings_vernam.xml \
  || bad "app_name is not Vernam in app/src/vernamBrand/res/values/strings_vernam.xml"

# 2. Channel names, every locale.
python3 -I - <<'PY' || fail=1
import pathlib, re, sys
root = pathlib.Path(".")
elem = re.compile(r'<string\s+name="(NotificationChannel_[^"]+)"[^>]*>(.*?)</string>', re.S)
ok = True
for f in sorted(root.glob("app/src/main/res/values*/strings.xml")):
    overlay = root / "app/src/vernamBrand/res" / f.parent.name / "strings_vernam.xml"
    twin = overlay.read_text(encoding="utf-8") if overlay.exists() else ""
    for name, body in elem.findall(f.read_text(encoding="utf-8")):
        if "Signal" in body and f'name="{name}"' not in twin:
            print(f"FAIL: {f.parent.name}: notification channel name {name} says Signal and has no overlay twin")
            ok = False
for f in sorted(root.glob("app/src/vernamBrand/res/values*/strings_vernam.xml")):
    for name, body in elem.findall(f.read_text(encoding="utf-8")):
        if "Signal" in body:
            print(f"FAIL: {f.parent.name}: notification channel name {name} still says Signal in the overlay")
            ok = False
sys.exit(0 if ok else 1)
PY

# 3. Artwork.
python3 vernam/scripts/render-brand-drawables.py --check >/dev/null 2>/tmp/vernam-rebrand.$$ || { bad "$(cat /tmp/vernam-rebrand.$$)"; }
rm -f /tmp/vernam-rebrand.$$
signal_layers=$(grep -rlE '@drawable/ic_launcher_(foreground|background|monochrome|alt_)|ic_signal_logo' \
  --include='*.xml' app/src/*/res/mipmap-anydpi-v26 2>/dev/null || true)
if [ -n "$signal_layers" ]; then
  bad "an adaptive launcher icon uses Signal's layers: $signal_layers"
fi
for f in $(find app/src -path '*/mipmap-anydpi-v26/ic_launcher*.xml' | sort); do
  grep -q 'vernam_launcher_foreground' "$f" || bad "$f does not use vernam_launcher_foreground"
done
if ! grep -q 'windowSplashScreenAnimatedIcon">@drawable/vernam_launcher_foreground' app/src/main/res/values-v31/themes.xml \
   || grep -E 'windowSplashScreenAnimatedIcon' app/src/main/res/values-v31/themes.xml | grep -vq vernam_launcher_foreground; then
  bad "the API 31 splash icon is not vernam_launcher_foreground in app/src/main/res/values-v31/themes.xml"
fi

# 4. Third-party keys and the feature switches.
if grep -rInE '3o6ZsYH6U6Eri53TXy|pk_(live|test)_[0-9A-Za-z]{10}|AIzaSy[0-9A-Za-z_-]{20}' \
     app/build.gradle.kts app/src/main/java app/src/main/res app/src/main/AndroidManifest.xml app/src/debug app/src/nightly app/src/staging 2>/dev/null; then
  bad "a Signal API key is back (Giphy, Stripe or Maps)"
fi
if grep -nE 'android:name="com\.google\.android\.geo\.API_KEY"|manifestPlaceholders\["mapsKey"\]|fun getMapsKey' \
     app/src/main/AndroidManifest.xml app/build.gradle.kts; then
  bad "the Maps key wiring is back"
fi
grep -q -- '- MediaKeyboardTab.GIF, // VERNAM' app/src/main/java/org/thoughtcrime/securesms/conversation/v2/ChatScreen.kt \
  || bad "ChatScreen no longer drops the GIF tab (it would call Giphy with no key)"
grep -q 'chat.vernam.VernamFeatures.GIF_SEARCH' app/src/main/java/org/thoughtcrime/securesms/giph/ui/GiphyActivity.java \
  || bad "GiphyActivity no longer checks VernamFeatures.GIF_SEARCH"
if grep -vE '^\s*//' app/src/main/java/org/thoughtcrime/securesms/conversation/AttachmentKeyboard.java | grep -q 'AttachmentKeyboardButton.LOCATION'; then
  bad "the attachment keyboard lists the location picker again (no Maps key)"
fi

# 5. APK names.
grep -q 'replaceFirst("Signal-Android", "Vernam")' app/build.gradle.kts \
  || bad "app/build.gradle.kts RenameApkTask no longer renames Signal-Android to Vernam"
if [ -d app/build/outputs/apk ]; then
  leftovers=$(find app/build/outputs/apk -name 'Signal-Android*.apk' -newer vernam/scripts/check-rebrand.sh 2>/dev/null || true)
  if [ -n "$leftovers" ]; then bad "an APK built after this script changed is still named Signal-Android: $leftovers"; fi
fi

# 6. Identity.
grep -q 'applicationId = "chat.vernam.android"' app/build.gradle.kts || bad "applicationId is not chat.vernam.android"
grep -q 'android:label="@string/app_name"' app/src/main/AndroidManifest.xml || bad "the application label is not @string/app_name"

if [ "$fail" = 0 ]; then echo "rebrand: ok"; fi
exit "$fail"
