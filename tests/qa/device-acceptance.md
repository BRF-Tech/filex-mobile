# Physical-device beta acceptance

Run `node --test tests/qa/beta.test.mjs` from the repo root separately from the top-level test glob. Use the project's Node 24+ and existing TypeScript dependency. The suite transpiles in memory, fakes browser and share I/O and checks native source declarations. It does not build, exercise a WebView, or prove delivery on a phone.

## Setup and recording

Use already-provisioned physical devices and authorized disposable fixtures only. No production data, store changes or account creation. Run on the oldest supported Android and API 34+ (include a non-Google device), iOS 16 and 26.1+; record OS, WebView/browser, model, app build/channel, explorer and server release, locale and network. Use English/light and Turkish/dark. Include a server under `/team/cloud`, a single storage not named `brf` and a second fixture with two storages. Prepare an empty run folder, marker files, a JPG with Turkish characters, a PDF, a video larger than the chunk threshold and a manifest of byte counts and SHA-256 hashes. Use test photos only.

For each row record `ID | device/build | actual | PASS/FAIL/BLOCKED | evidence/issue`. Never include codes, tokens, real addresses or personal content. Compare downloaded bytes with the manifest, not thumbnails. Missing feature, unavailable fixture, or a race not reached = BLOCKED, not PASS. Repeat failures after cold launch. Hold beta for duplicate, missing or misdirected files, privacy violations, crashes or blocked mandatory paths. Phase-specific gates follow PLAN §§3–4; do not count stubs as implemented.

## Live site (both platforms; separate from pairing)

- L1: Open the prefixed HTTPS fixture with an existing saved account. Verify no biometric unlock, no app identity on the initial site request and no Capacitor handlers. Sign in directly, close and reopen: fresh web storage, saved app account unchanged.
- L2: Start a large transfer on release A. Deploy B, background/resume, send a device share and cancel close/refresh. Verify no forced reload, transfer completes once, bytes match. Reopen and verify B without an app update. Check rollback similarly. Share stays in the backup flow.
- L3: Try missing SPA, blocked CORS, timeout, unsupported Android multi-profile and an external redirect. Verify no bridge navigation or automatic pairing. Confirm a usable exit and manual backup. Test cancel/accept close, OS back and refresh.
- L4 (Android): With the live site open, kill its renderer: on a rooted test device or emulator, `adb shell ps -A` shows it as the app's `sandboxed_process` entry; `adb shell kill <pid>` as root. Verify the app stays up, the site closes, Connect shows the "stopped unexpectedly" message with Backup explorer expanded, and a second visit opens normally. Repeat with the renderer killed while the site is still loading.

## Shared paths (both platforms, select Backup explorer for pairing)

| ID | Steps | Pass condition |
|---|---|---|
| C1 | Paste the fixture's `/team/cloud/admin/login` URL. Continue in the system browser; cancel once, retry and complete with the test operator. Repeat using the displayed manual code instead of automatic return. | Correct prefix and browser address, no in-app password form, one explorer opens per successful attempt. Cancel returns to Connect. |
| C2 | While browser is foreground, have the OS reclaim the app process (not force-stop); verify a new process on return before 10 min. Repeat after 11 min without completing. | First returns to the correct attempt; second requires a fresh attempt. No stuck spinner or unrelated account. |
| C3 | Open single then multi-storage fixtures; switch back, relaunch and repeat offline then online. Use a below-floor server separately. | Single opens its marker, multi offers both roots, no `brf` fallback or stale markers. Offline error is recoverable. Below-floor release is explained. |
| C4 | Rotate at Connect, manual entry with keyboard, and file view. Increase text size and switch locale/theme. Enable biometric lock on prepared device, background, return, cancel then unlock. | No clipped buttons or obscured entry; localized actions readable; no file access before successful unlock. |
| C5 | Pick JPG and PDF from the OS picker into run folder, download and open externally. Start large video upload, background, lock, interrupt Wi-Fi, reconnect, foreground. | Correct external viewer and bytes. On background-capable builds transfer continues/resumes; otherwise explicit recoverable status. One complete video, no silent loss. |
| C6 | Share one file cold and several warm, dismiss first offer, then repeat and choose destination before Upload here. Include an unavailable cloud item. | No upload before confirmation or after dismiss. Counts exclude unreadable items and explain skips. Exactly one matching copy per confirmed file, no stale offer after relaunch. |
| C7 | While a large shared file is still being read, tap Upload here twice. Separately send a second distinct item during the first read. | One upload for first item. Second item stays pending until separately confirmed, then matches its hash. |
| C8 | With prepared expired-access fixture relaunch; compare with an offline launch. Review device app network activity during browse/upload. | Expired access shows signed out; offline is distinct. No app analytics, crash reporting or third-party file transfers. Separate OS/browser traffic from app traffic. |

## Android native gates

- A1: Repeat C1 with Chrome and a second default browser; C6 from Photos and Files via SEND and SEND_MULTIPLE. Back from browser returns to a usable screen; warm delivery does not open a second task.
- A2: Open the marker through the system Documents picker in another app. Save a new copy into the run folder; refresh explorer. Verify contents and selected storage. On API 34+ repeat C5 with app backgrounded through completion.
- A3: Enable backup for test media with charging and unmetered defaults. Add one new photo while unplugged on metered data; verify no upload. Connect power and Wi-Fi, observe a scheduled run and retry. Expect one hash match in the chosen device folder and no overwrite of an existing different file.
- A4: On prepared UnifiedPush distributor, trigger one fixture event while backgrounded. Expect one notification opening the intended item; without distributor browsing and upload still work.

## iOS native gates

- I1: Check system authentication sheet cancellation and callback, Face ID or Touch ID on return, and C6 via Share Extension from Photos and Files with host app closed. Confirm App Group handoff once. A bridge returning an empty list is not a pass.
- I2: In Files browse the File Provider location, open the marker and save a copy; verify hash in explorer. Run C5 with background URLSession on a locked phone without swiping the app away.
- I3: Use limited Photos access with one allowed and one excluded fixture. On 26.1+ observe a PhotoKit background backup and retry; on older devices use foreground backup. Only allowed media arrives once, and fallback limitations are visible.
- I4: With provisioned APNs relay and notification extension, trigger a fixture event in background. Verify intended notification and destination; a prepared unreadable notification shows generic text only. Foreground-only delivery does not pass the push gate.
