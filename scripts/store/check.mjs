#!/usr/bin/env node
// Whether Google Play takes the listing in fastlane/metadata/android as it is:
// the texts' lengths, the pictures' sizes, formats and number. And the second
// listing, for the build without the camera backup.
//
//   node scripts/store/check.mjs                     the listing, and the second one made from it
//   node scripts/store/check.mjs --without-camera-backup OUT
//                                                    also writes the second listing to OUT, for
//                                                    `fastlane supply --metadata_path OUT`
//
// The second listing is the first without the section of the full description
// named in BACKUP and without the camera_backup screenshots.
//
// Limits read on 2026-12-24:
//   texts     https://support.google.com/googleplay/android-developer/answer/9859152
//   notes     https://support.google.com/googleplay/android-developer/answer/9859348
//   pictures  https://support.google.com/googleplay/android-developer/answer/9866151
// Every line is FILE value/limit, the last one RESULT=pass or fail.
import { cpSync, existsSync, mkdtempSync, readdirSync, readFileSync, rmSync, statSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join, relative } from 'node:path';
import { fileURLToPath } from 'node:url';

export const LISTING = fileURLToPath(new URL('../../fastlane/metadata/android/', import.meta.url));
const TEXTS = { 'title.txt': 30, 'short_description.txt': 80, 'full_description.txt': 4000, 'changelogs/default.txt': 500 };
/** min and max: how many. side: a picture's shortest and longest side in px. */
const SHOTS = {
  phoneScreenshots: { min: 4, max: 8, side: [1080, 3840] },
  sevenInchScreenshots: { min: 4, max: 8, side: [1080, 7680] },
  tenInchScreenshots: { min: 4, max: 8, side: [1080, 7680] },
};
const DEFAULT = 'en-US';
/** The heading of the camera backup's section, and what may be left of it nowhere in the second listing. */
const BACKUP = { 'en-US': ['BACK UP YOUR PHOTOS', /back(?:s|ed|ing)? ?up|camera/i], 'tr-TR': ['FOTOĞRAFLARINIZI YEDEKLEYİN', /yede[kğ]|kamera/i] };

/** Width, height and alpha of a PNG or a JPEG, out of its header. */
export function picture(bytes) {
  if (bytes.readUInt32BE(0) === 0x89504e47) {
    const type = bytes[25];
    return { format: 'png', width: bytes.readUInt32BE(16), height: bytes.readUInt32BE(20), alpha: type === 4 || type === 6 || bytes.includes('tRNS') };
  }
  if (bytes.readUInt16BE(0) !== 0xffd8) throw new Error('neither PNG nor JPEG');
  for (let at = 2; at < bytes.length;) {
    const marker = bytes[at + 1];
    if (marker >= 0xc0 && marker <= 0xcf && ![0xc4, 0xc8, 0xcc].includes(marker)) {
      return { format: 'jpeg', width: bytes.readUInt16BE(at + 7), height: bytes.readUInt16BE(at + 5), alpha: false };
    }
    at += 2 + bytes.readUInt16BE(at + 2);
  }
  throw new Error('a JPEG without a size');
}

/** What Google Play would refuse in `root`, one sentence each; `say` gets every measure. */
export function problems(root, say = () => {}) {
  const found = [];
  const check = (ok, what) => { say(`${ok ? 'ok  ' : 'FAIL'} ${what}`); if (!ok) found.push(what); };
  const locales = readdirSync(root).filter((name) => statSync(join(root, name)).isDirectory());
  check(locales.includes(DEFAULT), `the default language ${DEFAULT}`);
  for (const locale of locales) {
    for (const [name, limit] of Object.entries(TEXTS)) {
      const file = join(root, locale, name);
      const text = existsSync(file) ? readFileSync(file, 'utf8').trim() : '';
      const length = [...text].length;
      check(length > 0 && length <= limit, `${locale}/${name} ${length}/${limit}`);
      check(!text.includes('\u2014'), `${locale}/${name} has no long dash`);
    }
    const images = join(root, locale, 'images');
    for (const [name, width, height, alpha] of [['icon.png', 512, 512, true], ['featureGraphic.png', 1024, 500, false]]) {
      const file = join(images, name);
      // Play shows the default language's picture where a language has none.
      if (!existsSync(file) && locale !== DEFAULT) continue;
      if (!existsSync(file)) { check(false, `${locale}/${name} is missing`); continue; }
      const p = picture(readFileSync(file));
      check(p.format === 'png' && p.width === width && p.height === height && p.alpha === alpha && statSync(file).size <= 1024 * 1024,
        `${locale}/${name} ${p.width}x${p.height} alpha=${p.alpha} ${statSync(file).size} bytes`);
    }
    for (const [folder, { min, max, side }] of Object.entries(SHOTS)) {
      const dir = join(images, folder);
      const files = existsSync(dir) ? readdirSync(dir).sort() : [];
      check(files.length >= min && files.length <= max, `${locale}/${folder} ${files.length} pictures, ${min} to ${max}`);
      for (const name of files) {
        const file = join(dir, name);
        const p = picture(readFileSync(file));
        const [short, long] = [Math.min(p.width, p.height), Math.max(p.width, p.height)];
        check(!p.alpha && short >= side[0] && long <= side[1] && long * 9 === short * 16 && statSync(file).size <= 8 * 1024 * 1024,
          `${locale}/${folder}/${name} ${p.format} ${p.width}x${p.height} alpha=${p.alpha} ${statSync(file).size} bytes`);
      }
    }
  }
  return found;
}

/** The listing for the build without the camera backup, written to `out` (which must not exist or be empty). */
export function withoutCameraBackup(root, out) {
  if (existsSync(out) && readdirSync(out).length) throw new Error(`${out} is not empty`);
  cpSync(root, out, { recursive: true, filter: (from) => !/camera_backup\.(png|jpe?g)$/.test(relative(root, from)) });
  for (const locale of readdirSync(out)) {
    if (!BACKUP[locale]) throw new Error(`the camera backup's section in ${locale} is not named in BACKUP`);
    const [heading, words] = BACKUP[locale];
    const file = join(out, locale, 'full_description.txt');
    const sections = readFileSync(file, 'utf8').split('\n\n');
    const rest = sections.filter((part) => !part.startsWith(`${heading}\n`));
    if (rest.length !== sections.length - 1) throw new Error(`${locale}: no section "${heading}"`);
    writeFileSync(file, rest.join('\n\n'));
    for (const name of Object.keys(TEXTS)) {
      const left = readFileSync(join(out, locale, name), 'utf8').match(words);
      if (left) throw new Error(`${locale}/${name} still speaks of the camera backup: "${left[0]}"`);
    }
  }
}

if (process.argv[1] === fileURLToPath(import.meta.url)) {
  const at = process.argv.indexOf('--without-camera-backup');
  const keep = at > 0 ? process.argv[at + 1] : null;
  if (at > 0 && !keep) {
    console.error('usage: node scripts/store/check.mjs [--without-camera-backup OUT]');
    process.exit(2);
  }
  console.log('== the listing');
  const bad = problems(LISTING, console.log);
  const out = keep ?? mkdtempSync(join(tmpdir(), 'filex-listing-'));
  console.log('== the listing without the camera backup');
  try {
    withoutCameraBackup(LISTING, out);
    bad.push(...problems(out, console.log));
  } catch (err) {
    bad.push(err.message);
  }
  if (!keep) rmSync(out, { recursive: true, force: true });
  for (const what of bad) console.log(`PROBLEM ${what}`);
  console.log(bad.length ? 'RESULT=fail' : 'RESULT=pass');
  process.exit(bad.length ? 1 : 0);
}
