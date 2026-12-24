#!/usr/bin/env node
// The release gate: a signed build is made only from a commit that is on
// main and whose checks passed on GitHub: android-checks (unit tests, lint,
// builds), android-device-tests (the emulator run, scripts/device-test.mjs),
// android-oldest-server (the same run against the oldest server accepted),
// android-17-local-network (scripts/local-network-test.mjs) and
// android-language (scripts/language-test.mjs).
// The privacy page the app and the stores name has to answer too.
// scripts/build-android-container.sh runs it before it signs anything.
//
//   node scripts/release-gate.mjs COMMIT [--repo OWNER/NAME] [--branch main]
//
// COMMIT is the full 40-character hash. The repository is public, so no token
// is needed; GITHUB_TOKEN, when set, is sent to raise the API's rate limit.
// Prints one RELEASE_GATE_CHECK line per check, RELEASE_GATE_PRIVACY_PAGE=yes|no,
// RELEASE_GATE_ON_MAIN=yes|no
// and last RELEASE_GATE=pass|fail; the exit code is non-zero unless it passed.
// There is no override: a commit whose checks did not pass is fixed and
// pushed again.
import { parseArgs } from './lib/device.mjs';

const REQUIRED = ['android-checks', 'android-device-tests', 'android-oldest-server', 'android-17-local-network', 'android-language'];
const argv = process.argv.slice(2);
const commit = argv[0] && !argv[0].startsWith('--') ? argv.shift() : '';
const args = parseArgs(argv);
const repo = args.repo ?? 'BRF-Tech/filex-mobile';
const branch = args.branch ?? 'main';

function fail(reason) {
  console.log(`RELEASE_GATE=fail COMMIT=${commit || '-'} reason=${JSON.stringify(reason)}`);
  process.exit(1);
}

if (!/^[0-9a-f]{40}$/.test(commit)) fail('needs the full commit hash (a git archive copy carries it in scripts/source-commit)');

async function get(path) {
  const headers = { Accept: 'application/vnd.github+json', 'User-Agent': 'filex-mobile-release-gate', 'X-GitHub-Api-Version': '2022-11-28' };
  if (process.env.GITHUB_TOKEN) headers.Authorization = `Bearer ${process.env.GITHUB_TOKEN}`;
  const res = await fetch(`https://api.github.com/repos/${repo}${path}`, { headers });
  const body = await res.json().catch(() => ({}));
  if (!res.ok) fail(`GitHub answered ${path} with ${res.status}: ${body.message ?? ''}`);
  return body;
}

let ok = true;
const runs = [];
for (let page = 1; page <= 10; page++) {
  const body = await get(`/commits/${commit}/check-runs?per_page=100&page=${page}`);
  runs.push(...body.check_runs);
  if (runs.length >= body.total_count || body.check_runs.length === 0) break;
}
for (const name of REQUIRED) {
  // A check run again (a re-run) counts with its latest result.
  const latest = runs.filter((r) => r.name === name).sort((a, b) => String(b.started_at).localeCompare(String(a.started_at)))[0];
  const passed = latest?.status === 'completed' && latest.conclusion === 'success';
  if (!passed) ok = false;
  console.log(`RELEASE_GATE_CHECK name=${name} status=${latest?.status ?? 'missing'} conclusion=${latest?.conclusion ?? '-'}${latest ? ` url=${latest.html_url}` : ''}`);
}

// The app and both store listings send the person to this page (src/main.ts).
const PRIVACY = 'https://docs.filex.sh/MOBILE-PRIVACY';
const privacy = await fetch(PRIVACY, { signal: AbortSignal.timeout(30000) }).then((r) => r.status, () => 0);
if (privacy !== 200) ok = false;
console.log(`RELEASE_GATE_PRIVACY_PAGE=${privacy === 200 ? 'yes' : 'no'} status=${privacy} url=${PRIVACY}`);

const compare = await get(`/compare/${branch}...${commit}`);
const onMain = compare.status === 'identical' || compare.status === 'behind';
if (!onMain) ok = false;
console.log(`RELEASE_GATE_ON_MAIN=${onMain ? 'yes' : 'no'} status=${compare.status}`);

if (privacy !== 200) fail(`${PRIVACY} is not there: publish it first (docs/store/privacy-page.md)`);
if (!ok) fail(`${commit} is not a commit on ${branch} with every required check passed`);
console.log(`RELEASE_GATE=pass COMMIT=${commit}`);
