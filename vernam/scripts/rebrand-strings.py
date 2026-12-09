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
    python3 vernam/scripts/rebrand-strings.py --check    # writes nothing; exit 1 when the files differ
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
APP_RES = ROOT / "app/src/main/res"
OUT = ROOT / "app/src/vernamBrand/res"
FILE = "strings_vernam.xml"

# support@vernam.chat is the project's support alias (doc 16, section 12). TODO(andrew): the install
# page https://vernam.chat/install does not exist yet; invites link to it.
OVERRIDES = {
    "app_name": "Vernam",
    "SupportEmailUtil_support_email": "support@vernam.chat",
    "install_url": "https://vernam.chat/install",
    # Mixed strings: one "Signal" is this app, the other the account. English only; the
    # translations keep upstream's wording (STATUS gap 10).
    "LinkedDeviceAccountSettingsFragment__this_will_delete_all_data_and_messages": (
        "This will delete all data and messages from the Vernam app on this device. Your Signal account "
        "and data on your primary device or other linked devices will not be deleted. The app will close "
        "after this process is complete."
    ),
    # Upstream also points to signal.org for an APK, which is not this app.
    "preferences_language_change_download_failed_play_unavailable_message": (
        "Google Play can\\'t download language packs for this copy of Vernam."
    ),
    "LinkAccountScreen__you_are_attempting_to_link_a_different_account": (
        "You\\'re attempting to link a different Signal account. If you continue, all Vernam data currently on "
        "this device will be deleted."
    ),
    "PhoneNumberEntryScreen__contact_support_email_subject": "Vernam Registration - Captcha Not Accepted for Android",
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
    # Notification channel name, like the "contact joined" notification settings that Molly marked.
    "NotificationChannel_contact_joined_signal",
    # AI assistants scan this app's screen.
    "AssistantScreenSecurityBottomSheet__body",
    "AssistantScreenSecurityTurnOffDialog__body",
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


def render(lines: list[str]) -> str:
    return (
        '<?xml version="1.0" encoding="utf-8"?>\n'
        "<!-- Generated by vernam/scripts/rebrand-strings.py from the app and library string files. Do not edit. -->\n"
        '<resources xmlns:tools="http://schemas.android.com/tools" tools:ignore="MissingTranslation,ExtraTranslation">\n'
        + "\n".join(lines)
        + "\n</resources>\n"
    )


def main() -> None:
    """Writes the overlay; with --check writes nothing and exits 1 if the files on disk differ."""
    check = "--check" in sys.argv[1:]
    written = 0
    stale = []
    expected = set()
    for locale, strings in sorted(collect().items()):
        lines = overlay(locale, strings)
        target = OUT / locale / FILE
        if not lines:
            if target.exists():
                stale.append(str(target.relative_to(ROOT)))
                if not check:
                    target.unlink()
            continue
        expected.add(target)
        text = render(lines)
        if check:
            if not target.exists() or target.read_text(encoding="utf-8") != text:
                stale.append(str(target.relative_to(ROOT)))
            continue
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(text, encoding="utf-8")
        written += 1
        print(f"{target.relative_to(ROOT)}: {len(lines)}")
    if check:
        extra = [str(f.relative_to(ROOT)) for f in OUT.glob("*/" + FILE) if f not in expected]
        stale += extra
        if stale:
            print("the string overlay is out of date (run python3 vernam/scripts/rebrand-strings.py): " + ", ".join(sorted(set(stale))[:8]), file=sys.stderr)
            sys.exit(1)
        print(f"overlay: {len(expected)} files match")
        return
    print(f"{written} files")


if __name__ == "__main__":
    main()
