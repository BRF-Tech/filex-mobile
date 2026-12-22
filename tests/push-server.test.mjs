import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createDecipheriv, createECDH, hkdfSync, randomBytes } from 'node:crypto';
import { sealPush } from '../scripts/lib/push-server.mjs';

test('the device tests\' push message opens with the phone\'s key (RFC 8291)', () => {
  const phone = createECDH('prime256v1');
  const p256dh = phone.generateKeys();
  const auth = randomBytes(16);
  const body = sealPush({ p256dh: p256dh.toString('base64url'), auth: auth.toString('base64url') }, 'Bütçe');
  const salt = body.subarray(0, 16);
  assert.equal(body.readUInt32BE(16), 4096);
  const sender = body.subarray(21, 21 + body[20]);
  const ikm = Buffer.from(hkdfSync('sha256', phone.computeSecret(sender), auth, Buffer.concat([Buffer.from('WebPush: info\0'), p256dh, sender]), 32));
  const key = Buffer.from(hkdfSync('sha256', ikm, salt, 'Content-Encoding: aes128gcm\0', 16));
  const nonce = Buffer.from(hkdfSync('sha256', ikm, salt, 'Content-Encoding: nonce\0', 12));
  const open = createDecipheriv('aes-128-gcm', key, nonce);
  open.setAuthTag(body.subarray(-16));
  const plain = Buffer.concat([open.update(body.subarray(21 + sender.length, -16)), open.final()]);
  assert.equal(plain.at(-1), 2);
  assert.equal(plain.subarray(0, -1).toString(), 'Bütçe');
});
