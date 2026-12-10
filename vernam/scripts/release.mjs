#!/usr/bin/env node
// release.mjs: the way to make a signed Vernam Android release APK. Modelled on Mes's
// scripts/android/build.mjs (<mes>/docs/release/android.md). It has no upload, publish or install
// verb. What it makes stays under the state directory, outside the repository.
//
//   node vernam/scripts/release.mjs                  plan: commit, next versionCode, signing state; changes nothing
//   node vernam/scripts/release.mjs build            assembleGithubProdRelease at a clean HEAD, inspect, keep, ledger
//   node vernam/scripts/release.mjs inspect <apk>    the same inspection against any APK
//   node vernam/scripts/release.mjs ledger           print the ledger
//
// There is no keygen verb on purpose: the release key is Andrew's decision (VERNAM.md, "Release",
// decision D6). VERNAM.md has the keytool command.
//
// SIGNING (never committed). The first of these that exists:
//   1. VERNAM_ANDROID_SIGNING = path to a properties file (storeFile, storePassword, keyAlias, keyPassword)
//   2. <repo>/vernam-signing.properties (gitignored)
//   3. <state>/release-signing.properties
// or, with no file, the four environment variables VERNAM_KEYSTORE, VERNAM_KEYSTORE_PASSWORD,
// VERNAM_KEY_ALIAS, VERNAM_KEY_PASSWORD (a 0600 temporary file is made for Gradle and removed).
// The script never prints a password and never passes one on a command line.
//
// STATE: VERNAM_ANDROID_STATE, default ~/.vernam-android (outside any repository):
//   version-code         the last versionCode a kept build used
//   release-cert.sha256  the signer's SHA-256; the first kept build records it, every later one must match
//   builds/<code>-<sha7>/  the APKs, mapping.txt and build.json of a kept build
//   ledger.jsonl         one line per kept build
//
// VERSION CODES: release builds start at 1000001 and rise by 1 per kept build. Upstream Signal's scheme
// (canonical * 100 + hotfix slot = 178601 at 8.37.3) is below the Molly fork's 178602, which has the same
// application id, so Android would refuse to update it. Debug builds keep the upstream value. The
// versionName stays upstream's (8.37.3): Signal's server reads the version from the user agent.
import { execFileSync, spawnSync } from 'node:child_process';
import { createHash, randomBytes } from 'node:crypto';
import {
  appendFileSync, chmodSync, copyFileSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync,
  rmSync, statSync, writeFileSync,
} from 'node:fs';
import { homedir, tmpdir } from 'node:os';
import { basename, dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const HERE = dirname(fileURLToPath(import.meta.url));
export const ROOT = resolve(HERE, '..', '..');
export const APP_ID = 'chat.vernam.android';
export const FIRST_VERSION_CODE = 1_000_001;
export const OLD_MOLLY_FORK_CODE = 178_602;
export const STATE = process.env.VERNAM_ANDROID_STATE || join(homedir(), '.vernam-android');
const VERSION_FILE = join(STATE, 'version-code');
const CERT_FILE = join(STATE, 'release-cert.sha256');
const LEDGER = join(STATE, 'ledger.jsonl');
const SDK = process.env.ANDROID_HOME || join(homedir(), 'Library', 'Android', 'sdk');
const JAVA_HOME = process.env.JAVA_HOME || '/opt/homebrew/opt/openjdk@21';
const HEAVY = join(homedir(), 'git', 'vernam', 'scripts', 'heavy.sh');
const TASK = ':Signal-Android:assembleGithubProdRelease';
const OUT = join(ROOT, 'app', 'build', 'outputs', 'apk', 'githubProd', 'release');

// pure

/** The versionCode after the one in `text` (the last kept build), or the first. */
export function nextVersionCode(text) {
  const t = String(text ?? '').trim();
  if (!t) return FIRST_VERSION_CODE;
  if (!/^\d{7,9}$/.test(t)) throw new Error(`version-code holds "${t.slice(0, 20)}", not a number of 7 to 9 digits`);
  const n = Number(t) + 1;
  if (n > 2_000_000_000) throw new Error('the versionCode range is used up');
  return Math.max(n, FIRST_VERSION_CODE);
}

/** Parses a .properties file (key=value lines; # comments). */
export function parseProps(text) {
  const out = {};
  for (const line of String(text).split('\n')) {
    const m = /^\s*([A-Za-z0-9_.]+)\s*[=:]\s*(.*?)\s*$/.exec(line);
    if (m && !line.trim().startsWith('#')) out[m[1]] = m[2];
  }
  return out;
}

/** What is wrong with a signing properties object, as sentences (no value is quoted). */
export function signingProblems(p) {
  const bad = [];
  for (const k of ['storeFile', 'storePassword', 'keyAlias', 'keyPassword']) if (!p[k]) bad.push(`signing properties lack ${k}`);
  if (p.storeFile && !existsSync(p.storeFile)) bad.push('storeFile does not exist');
  return bad;
}

/** `aapt2 dump badging` output against the rules of a release APK, as sentences. */
export function badgingProblems(badging, versionCode) {
  const bad = [];
  const m = /^package: name='([^']+)' versionCode='(\d+)' versionName='([^']*)'/m.exec(badging);
  if (!m) return ['badging has no package line'];
  if (m[1] !== APP_ID) bad.push(`applicationId is ${m[1]}, not ${APP_ID}`);
  if (versionCode != null && Number(m[2]) !== versionCode) bad.push(`versionCode is ${m[2]}, expected ${versionCode}`);
  if (Number(m[2]) <= OLD_MOLLY_FORK_CODE) bad.push(`versionCode ${m[2]} is not above the Molly fork's ${OLD_MOLLY_FORK_CODE}`);
  if (!/^application-label:'Vernam'$/m.test(badging)) bad.push('the application label is not Vernam');
  if (/^application-debuggable/m.test(badging)) bad.push('the APK is debuggable');
  if (/^testOnly/m.test(badging) || /testOnly='true'/.test(badging)) bad.push('the APK is testOnly');
  return bad;
}

/** `apksigner verify --print-certs` output: the first signer's SHA-256, or null. */
export function signerSha256(out) {
  const m = /Signer #1 certificate SHA-256 digest: ([0-9a-f]{64})/i.exec(out);
  return m ? m[1].toLowerCase() : null;
}

// side effects

const say = (s) => process.stdout.write(`${s}\n`);
function die(msg, code = 1) { process.stderr.write(`release: ${msg}\n`); process.exit(code); }
const sh = (cmd, args, opts = {}) => execFileSync(cmd, args, { encoding: 'utf8', cwd: ROOT, ...opts }).trim();
const sha256 = (file) => createHash('sha256').update(readFileSync(file)).digest('hex');

function buildTool(name) {
  const dir = join(SDK, 'build-tools');
  const versions = existsSync(dir) ? readdirSync(dir).sort((a, b) => a.localeCompare(b, undefined, { numeric: true })) : [];
  for (const v of versions.reverse()) { const p = join(dir, v, name); if (existsSync(p)) return p; }
  die(`no ${name} under ${dir}`);
}

function readCode() { return existsSync(VERSION_FILE) ? readFileSync(VERSION_FILE, 'utf8') : ''; }

/** The signing source: { file, temp } or null. */
function signingSource() {
  const env = process.env;
  const candidates = [env.VERNAM_ANDROID_SIGNING, join(ROOT, 'vernam-signing.properties'), join(STATE, 'release-signing.properties')].filter(Boolean);
  const file = candidates.find((f) => existsSync(f) && statSync(f).isFile());
  if (file) return { file, temp: false };
  if (env.VERNAM_KEYSTORE && env.VERNAM_KEYSTORE_PASSWORD && env.VERNAM_KEY_ALIAS && env.VERNAM_KEY_PASSWORD) {
    const dir = mkdtempSync(join(tmpdir(), 'vernam-sign-'));
    const file2 = join(dir, `${randomBytes(4).toString('hex')}.properties`);
    writeFileSync(file2, `storeFile=${env.VERNAM_KEYSTORE}\nstorePassword=${env.VERNAM_KEYSTORE_PASSWORD}\nkeyAlias=${env.VERNAM_KEY_ALIAS}\nkeyPassword=${env.VERNAM_KEY_PASSWORD}\n`, { mode: 0o600 });
    chmodSync(file2, 0o600);
    return { file: file2, temp: true, dir };
  }
  return null;
}

function gitState() {
  const sha = sh('git', ['rev-parse', 'HEAD']);
  const dirty = sh('git', ['status', '--porcelain', '--untracked-files=no']);
  return { sha, dirty: dirty.split('\n').filter(Boolean) };
}

function ffiProblems() {
  const pin = readFileSync(join(ROOT, 'vernam', 'FFI_REV'), 'utf8').trim();
  const stampFile = join(ROOT, 'vernam', 'src', 'main', 'jniLibs', 'VERNAM_FFI_REV');
  const stamp = existsSync(stampFile) ? readFileSync(stampFile, 'utf8').trim() : null;
  const bad = [];
  if (stamp !== pin) bad.push(`libvernam_ffi.so was built from ${stamp ?? '(nothing)'}, vernam/FFI_REV pins ${pin} (run vernam/scripts/sync-ffi.sh)`);
  return { pin, bad };
}

function plan() {
  const g = gitState();
  const next = nextVersionCode(readCode());
  const src = signingSource();
  const sp = src ? parseProps(readFileSync(src.file, 'utf8')) : null;
  if (src?.temp) rmSync(src.dir, { recursive: true, force: true });
  say(`commit        ${g.sha.slice(0, 12)}${g.dirty.length ? `  (DIRTY: ${g.dirty.length} tracked files changed; build refuses)` : ''}`);
  say(`versionCode   ${next}  (first ${FIRST_VERSION_CODE}; old Molly fork ${OLD_MOLLY_FORK_CODE}; upstream scheme 178601 is not used for releases)`);
  say(`state         ${STATE}`);
  say(`signing       ${src ? `${src.temp ? 'environment variables' : src.file}${sp ? (signingProblems(sp).length ? `  PROBLEM: ${signingProblems(sp).join('; ')}` : '  ok') : ''}` : 'NONE: no release key (VERNAM.md, "Release", has the keytool command; decision D6)'}`);
  say(`signer pin    ${existsSync(CERT_FILE) ? readFileSync(CERT_FILE, 'utf8').trim() : 'none yet (the first kept build records it)'}`);
  const f = ffiProblems();
  say(`core pin      ${f.pin.slice(0, 12)}${f.bad.length ? `  PROBLEM: ${f.bad.join('; ')}` : '  ok'}`);
}

function inspect(apk, versionCode) {
  const bad = [];
  if (!basename(apk).startsWith('Vernam-')) bad.push(`file name ${basename(apk)} does not start with Vernam-`);
  const badging = sh(buildTool('aapt2'), ['dump', 'badging', apk]);
  bad.push(...badgingProblems(badging, versionCode));
  const list = sh(buildTool('aapt2'), ['dump', 'resources', apk], { maxBuffer: 1 << 28 });
  if (/google_app_id|gcm_defaultSenderId/.test(list)) bad.push('a Firebase id is in the resources (Signal FCM sender)');
  const manifest = sh(buildTool('aapt2'), ['dump', 'xmltree', '--file', 'AndroidManifest.xml', apk]);
  if (/geo\.API_KEY/.test(manifest)) bad.push('the manifest has a Maps API key');
  if (/FirebaseInitProvider/.test(manifest)) bad.push('the manifest has FirebaseInitProvider');
  if (/debuggable\(0x[0-9a-f]+\)=\(type 0x12\)0xffffffff/i.test(manifest)) bad.push('the manifest says debuggable');
  const zip = sh('unzip', ['-Z1', apk], { maxBuffer: 1 << 28 }).split('\n');
  if (!zip.some((e) => /^lib\/[^/]+\/libvernam_ffi\.so$/.test(e))) bad.push('no libvernam_ffi.so');
  if (!zip.some((e) => /^lib\/[^/]+\/libjnidispatch\.so$/.test(e))) bad.push('no libjnidispatch.so (JNA)');
  let cert = null;
  try {
    const r = spawnSync(buildTool('apksigner'), ['verify', '--print-certs', apk], { encoding: 'utf8', env: { ...process.env, JAVA_HOME } });
    if (r.status !== 0) bad.push(`apksigner verify failed: ${(r.stderr || r.stdout).trim().split('\n')[0]}`);
    cert = signerSha256(r.stdout || '');
    if (!cert) bad.push('no signer certificate');
    else if (/CN=Android Debug/i.test(r.stdout)) bad.push('the APK is signed with a debug key');
  } catch (e) { bad.push(`apksigner: ${e.message}`); }
  if (cert && existsSync(CERT_FILE)) {
    const pinned = readFileSync(CERT_FILE, 'utf8').trim();
    if (pinned && pinned !== cert) bad.push(`signer ${cert.slice(0, 16)} is not the recorded release signer ${pinned.slice(0, 16)}`);
  }
  return { bad, cert };
}

function build() {
  const g = gitState();
  if (g.dirty.length) die(`tracked files changed (${g.dirty.slice(0, 5).join(', ')}): commit first; a release is built from a clean HEAD`);
  const f = ffiProblems();
  if (f.bad.length) die(f.bad.join('; '));
  const src = signingSource();
  if (!src) die('no release key: set VERNAM_ANDROID_SIGNING (see the header of this script and VERNAM.md, "Release")');
  const sp = parseProps(readFileSync(src.file, 'utf8'));
  const sp_bad = signingProblems(sp);
  if (sp_bad.length) { if (src.temp) rmSync(src.dir, { recursive: true, force: true }); die(sp_bad.join('; ')); }
  if (spawnSync(join(ROOT, 'vernam', 'scripts', 'check-rebrand.sh'), { stdio: 'inherit' }).status !== 0) die('check-rebrand.sh failed');

  const code = nextVersionCode(readCode());
  say(`building versionCode ${code} at ${g.sha.slice(0, 12)}`);
  rmSync(OUT, { recursive: true, force: true });
  const gradle = ['./gradlew', '--max-workers=4', '--console=plain', `-PvernamVersionCode=${code}`, TASK];
  const cmd = existsSync(HEAVY) ? HEAVY : gradle[0];
  const args = existsSync(HEAVY) ? gradle : gradle.slice(1);
  let status;
  try {
    status = spawnSync(cmd, args, { cwd: ROOT, stdio: 'inherit', env: { ...process.env, JAVA_HOME, ANDROID_HOME: SDK, VERNAM_ANDROID_SIGNING: src.file } }).status;
  } finally {
    if (src.temp) rmSync(src.dir, { recursive: true, force: true });
  }
  if (status !== 0) die(`Gradle failed (exit ${status})`);

  const apks = existsSync(OUT) ? readdirSync(OUT).filter((n) => n.endsWith('.apk')).sort() : [];
  if (!apks.length) die(`no APK under ${OUT}`);
  let cert = null;
  const problems = [];
  for (const n of apks) {
    const r = inspect(join(OUT, n), code);
    problems.push(...r.bad.map((b) => `${n}: ${b}`));
    cert = cert ?? r.cert;
  }
  if (!existsSync(join(OUT, 'output-metadata.json'))) problems.push('no output-metadata.json');
  if (problems.length) die(`inspection refused the build:\n  ${problems.join('\n  ')}`, 2);

  const dest = join(STATE, 'builds', `${code}-${g.sha.slice(0, 7)}`);
  mkdirSync(dest, { recursive: true });
  const files = [];
  for (const n of apks) { copyFileSync(join(OUT, n), join(dest, n)); files.push({ name: n, sha256: sha256(join(dest, n)) }); }
  const mapping = join(ROOT, 'app', 'build', 'outputs', 'mapping', 'githubProdRelease', 'mapping.txt');
  if (existsSync(mapping)) copyFileSync(mapping, join(dest, 'mapping.txt'));
  else say('NOTE: no mapping.txt found; a stack trace of this build cannot be read');
  const entry = {
    at: new Date().toISOString(), versionCode: code, versionName: sh('git', ['show', 'HEAD:app/build.gradle.kts']).match(/val canonicalVersionName = "([^"]+)"/)?.[1] ?? null,
    commit: g.sha, coreRev: f.pin, signer: cert, apks: files, dir: dest,
  };
  writeFileSync(join(dest, 'build.json'), `${JSON.stringify(entry, null, 2)}\n`);
  mkdirSync(STATE, { recursive: true });
  if (!existsSync(CERT_FILE)) { writeFileSync(CERT_FILE, `${cert}\n`); say(`recorded the release signer ${cert}`); }
  appendFileSync(LEDGER, `${JSON.stringify(entry)}\n`);
  writeFileSync(VERSION_FILE, `${code}\n`); // only after the inspection passed and the copy exists
  say(`kept ${files.length} APKs in ${dest}`);
  for (const x of files) say(`  ${x.sha256.slice(0, 16)}  ${x.name}`);
}

function main() {
  const [verb, arg] = process.argv.slice(2);
  if (!verb) return plan();
  if (verb === 'build') return build();
  if (verb === 'inspect') {
    if (!arg) die('inspect <apk>');
    const r = inspect(resolve(arg), null);
    if (r.bad.length) die(`refused:\n  ${r.bad.join('\n  ')}`, 2);
    return say(`ok: ${basename(arg)} (signer ${r.cert})`);
  }
  if (verb === 'ledger') return say(existsSync(LEDGER) ? readFileSync(LEDGER, 'utf8').trimEnd() : '(no builds yet)');
  die(`unknown verb ${verb}: plan (no verb), build, inspect <apk>, ledger`);
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) main();
