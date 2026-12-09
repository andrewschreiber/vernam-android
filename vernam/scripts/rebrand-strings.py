#!/usr/bin/env python3
"""Writes the Vernam rebrand overlay: app/src/vernamBrand/res/values*/strings_vernam.xml.

Sources: the string files (values*/strings*.xml) of app/src/main/res and of every library module
(core/*, feature/*, lib/*). A resource in the app wins over a library one of the same name, as in
Android's resource merge. The overlay is in the app, so it also replaces library strings.

What it rewrites, in every locale:

- "Signal" in APP_SELF: strings where upstream calls this app "Signal". Everywhere else, Signal
  means the network, the account, the PIN or the organization, and stays. APP_SELF is
  vernam/scripts/app-self-strings.txt (Molly's `mollyify="true"` markers at Molly v8.37.3-2, the
  same Signal 8.37.3 base) plus the few names in EXTRA_APP_SELF. A word that only starts with
  Signal is an inflected form ("Signalu", "Signalin"): the ending stays, with the per-locale fixes
  in SUFFIX_FIXES.
- The fixed values in OVERRIDES (default locale only).

app/build.gradle.kts adds the overlay to every distribution flavor's source set, so it wins over
main without one upstream string file changing. Run it again after every upstream merge, and
commit the result:

    python3 vernam/scripts/rebrand-strings.py
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
APP_RES = ROOT / "app/src/main/res"
OUT = ROOT / "app/src/vernamBrand/res"
FILE = "strings_vernam.xml"

# TODO(andrew): the support address and the install page do not exist yet.
OVERRIDES = {
    "app_name": "Vernam",
    "SupportEmailUtil_support_email": "support@usevernam.invalid",
    "install_url": "https://usevernam.invalid/install",
    # Mixed strings: one "Signal" is this app, the other the account. English only; the
    # translations keep upstream's wording (STATUS gap 10).
    "LinkedDeviceAccountSettingsFragment__this_will_delete_all_data_and_messages": (
        "This will delete all data and messages from the Vernam app on this device. Your Signal account "
        "and data on your primary device or other linked devices will not be deleted. The app will close "
        "after this process is complete."
    ),
    "RestoreCompleteBottomSheet_restore_complete_message": (
        "Your Signal account and messages are ready to restore on your other device. Vernam is now "
        "inactive on this device."
    ),
    "RestoreCompleteBottomSheet_transfer_complete_message": (
        "Your Signal account and messages have been transferred to your other device. Vernam is now "
        "inactive on this device."
    ),
}

# Upstream attribution: the text must keep saying Signal.
KEEP = {
    "HelpFragment__copyright_signal_messenger",
}

# Strings where every "Signal" is this app that Molly did not mark (it renamed them by hand).
EXTRA_APP_SELF = {
    "LanguagePackReadyBanner__body",
    "BiometricDeviceAuthentication__signal",
    "CallNotificationBuilder__open_signal",
    "CallNotificationBuilder__to_answer_this_call_allow_signal_access_to_your_microphone",
    "CallNotificationBuilder__the_other_person_cant_hear_you_until_you_open_signal",
    "preferences_language_change_download_confirmation_message",
    "preferences__auto_lock_signal_after_a_specified_time_interval_of_inactivity",
    "DebugLogsPromptDialogFragment__signal_android_support_request",
}

APP_SELF_FILE = pathlib.Path(__file__).resolve().parent / "app-self-strings.txt"
APP_SELF = EXTRA_APP_SELF | {l.strip() for l in APP_SELF_FILE.read_text().splitlines() if l.strip()}

# Inflected forms: (locale, ending after "Signal") -> ending after "Vernam". Both names end in a
# consonant, so most endings carry over unchanged.
SUFFIX_FIXES = {
    ("values-hu", "lal"): "mal",  # Signallal -> Vernammal
}

# Korean particles after a consonant: Vernam를 -> Vernam을 and so on.
KO_PARTICLES = {"를": "을", "가": "이", "는": "은", "로": "으로", "와": "과", "랑": "이랑"}
KO_RE = re.compile("Vernam(" + "|".join(KO_PARTICLES) + ")(?![가-힣])")

COMMENT = re.compile(r"<!--.*?-->", re.S)
ELEMENT = re.compile(r"<(string-array|plurals|string)(?=[\s>])([^>]*)>(.*?)</\1>", re.S)
NAME = re.compile(r'\bname="([^"]+)"')
SIGNAL = re.compile(r"(?<![A-Za-z])Signal([a-záéíóöőúüű]*)")


def res_dirs() -> list[pathlib.Path]:
    """The app first (it wins a name clash), then the library modules."""
    libs = sorted(p for p in ROOT.glob("*/*/src/main/res") if p.parts[-5] in ("core", "feature", "lib"))
    libs += sorted(p for p in ROOT.glob("*/src/main/res") if p.parts[-4] not in ("app", "vernam"))
    return [APP_RES] + libs


def rename(pattern: re.Pattern, locale: str, body: str) -> str:
    def sub(m: re.Match) -> str:
        suffix = m.group(1)
        return "Vernam" + SUFFIX_FIXES.get((locale, suffix), suffix)

    out = pattern.sub(sub, body)
    if locale == "values-sk":
        out = re.sub(r"\bv Vername\b", "vo Vername", out)
    if locale.startswith("values-ko"):
        out = KO_RE.sub(lambda m: "Vernam" + KO_PARTICLES[m.group(1)], out)
    return out


def collect() -> dict[str, dict[str, tuple[str, str, str]]]:
    """locale -> name -> (tag, attrs, body), first source wins."""
    found: dict[str, dict[str, tuple[str, str, str]]] = {}
    for res in res_dirs():
        for values_dir in sorted(res.glob("values*")):
            if not values_dir.is_dir():
                continue
            names = found.setdefault(values_dir.name, {})
            for f in sorted(values_dir.glob("strings*.xml")):
                text = COMMENT.sub("", f.read_text(encoding="utf-8"))
                for m in ELEMENT.finditer(text):
                    tag, attrs, body = m.groups()
                    name = NAME.search(attrs).group(1)
                    names.setdefault(name, (tag, attrs, body))
    return found


def overlay(locale: str, strings: dict[str, tuple[str, str, str]]) -> list[str]:
    default = locale == "values"
    out = []
    seen = set()
    for name, (tag, attrs, body) in strings.items():
        if default and name in OVERRIDES:
            out.append(f"    <{tag}{attrs}>{OVERRIDES[name]}</{tag}>")
            seen.add(name)
            continue
        if name in KEEP:
            continue
        value = body
        if name in APP_SELF:
            value = rename(SIGNAL, locale, value)
        if value != body:
            out.append(f"    <{tag}{attrs}>{value}</{tag}>")
    if default:
        missing = set(OVERRIDES) - seen
        if missing:
            sys.exit(f"overrides not found in the default locale: {sorted(missing)}")
        missing = KEEP - set(strings)
        if missing:
            sys.exit(f"KEEP names not found (renamed upstream?): {sorted(missing)}")
        missing = APP_SELF - set(strings)
        if missing:
            # Molly-only strings (its own screens) have no upstream twin; list them, do not fail.
            print(f"APP_SELF names not in upstream (Molly-only or renamed): {len(missing)}", file=sys.stderr)
    return out


def main() -> None:
    written = 0
    for locale, strings in sorted(collect().items()):
        lines = overlay(locale, strings)
        target = OUT / locale / FILE
        if not lines:
            if target.exists():
                target.unlink()
            continue
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(
            '<?xml version="1.0" encoding="utf-8"?>\n'
            "<!-- Generated by vernam/scripts/rebrand-strings.py from the app and library string files. Do not edit. -->\n"
            '<resources xmlns:tools="http://schemas.android.com/tools" tools:ignore="MissingTranslation,ExtraTranslation">\n'
            + "\n".join(lines)
            + "\n</resources>\n",
            encoding="utf-8",
        )
        written += 1
        print(f"{target.relative_to(ROOT)}: {len(lines)}")
    print(f"{written} files")


if __name__ == "__main__":
    main()
