// The store texts fit the stores' limits: Google Play's listing with its pictures
// (fastlane/metadata/android, scripts/store/check.mjs) and the App Store's
// (docs/store/listing/ios), in characters as the stores count them.
import test from 'node:test';
import assert from 'node:assert/strict';
import { existsSync, mkdtempSync, readFileSync, readdirSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { LISTING, picture, problems, withoutCameraBackup } from '../scripts/store/check.mjs';

test('Google Play takes the listing', () => assert.deepEqual(problems(LISTING), []));

test('the listing without the camera backup says nothing about it', () => {
  const dir = mkdtempSync(join(tmpdir(), 'filex-listing-'));
  try {
    withoutCameraBackup(LISTING, dir);
    assert.deepEqual(problems(dir), []);
    for (const locale of readdirSync(dir)) {
      for (const folder of ['phoneScreenshots', 'sevenInchScreenshots', 'tenInchScreenshots']) {
        const kept = readdirSync(join(dir, locale, 'images', folder));
        assert.ok(!kept.some((name) => name.includes('camera_backup')));
        assert.equal(kept.length, readdirSync(join(LISTING, locale, 'images', folder)).length - 1);
      }
    }
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
});

test('a picture with alpha or of a wrong size is told apart', () => {
  const png = (width, height, type) => {
    const b = Buffer.alloc(33);
    b.writeUInt32BE(0x89504e47, 0);
    b.writeUInt32BE(width, 16);
    b.writeUInt32BE(height, 20);
    b[25] = type;
    return b;
  };
  assert.deepEqual(picture(png(1080, 1920, 2)), { format: 'png', width: 1080, height: 1920, alpha: false });
  assert.equal(picture(png(512, 512, 6)).alpha, true);
  assert.throws(() => picture(Buffer.alloc(33)));
});

const ios = new URL('../docs/store/listing/ios/', import.meta.url);
const limits = { 'name.txt': 30, 'subtitle.txt': 30, 'keywords.txt': 100, 'promotional_text.txt': 170, 'description.txt': 4000 };
for (const locale of readdirSync(ios)) {
  test(`ios ${locale} listing fits`, (t) => {
    assert.deepEqual(readdirSync(new URL(`${locale}/`, ios)).sort(), Object.keys(limits).sort());
    for (const [name, limit] of Object.entries(limits)) {
      const text = readFileSync(new URL(`${locale}/${name}`, ios), 'utf8').trim();
      t.diagnostic(`${name}: ${text.length}/${limit}`);
      assert.ok(text.length > 0 && text.length <= limit, `${name}: ${text.length} of ${limit}`);
    }
  });
}

test('the privacy page the stores name is the one the app opens', () => {
  const url = 'https://docs.filex.sh/MOBILE-PRIVACY';
  const read = (path) => readFileSync(new URL(`../${path}`, import.meta.url), 'utf8');
  assert.ok(read('src/main.ts').includes(`'${url}'`));
  assert.ok(read('docs/store/forms.md').includes(url));
  // And no release is signed while it is not there.
  assert.ok(read('scripts/release-gate.mjs').includes(`'${url}'`));
  assert.ok(existsSync(new URL('../docs/store/privacy-page.md', import.meta.url)));
});
