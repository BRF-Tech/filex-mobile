#!/usr/bin/env node
// A filex server that connects a phone from a QR code, for the device tests
// until the published one does: a proxy in front of the test server that
// answers /api/auth/device/* as filex does (backend/internal/api/handlers/
// device_pair.go) and gets the key it hands over from the test server itself,
// by the desktop app's sign-in. And the code as a camera would see it.
//
//   node scripts/lib/device-qr-server.mjs --upstream URL --port N    (iOS: scripts/ios/build.sh)
//
// The tests are the browser: GET /stand-in/code gives {link}, GET
// /stand-in/state what became of it, POST /stand-in/allow the person's choice
// of the phone's number. The first answer with a key and the first to its
// confirmation are lost on the way, once each; /moved/* leads elsewhere. After
// GET /stand-in/away nothing but the stand-in answers, until /stand-in/here.
// After GET /stand-in/hold a file that comes gets no answer and goes nowhere,
// until /stand-in/release; both say how many were `held`.
// The account is FILEX_EMAIL with FILEX_PASSWORD there.
import { createHash, randomBytes } from 'node:crypto';
import { createServer, request } from 'node:http';
import { pathToFileURL } from 'node:url';
import { serverApi } from './device.mjs';

const secret = () => randomBytes(32).toString('base64url');
const s256 = (text) => createHash('sha256').update(text).digest('base64url');

/** `who`: the account a phone is connected to, `address`: this proxy as the phone reaches it. */
export async function deviceQrServer(upstream, port, who, address = `http://127.0.0.1:${port}`) {
  const target = new URL(upstream);
  const api = serverApi(upstream);
  let codes = [];
  let away = false;
  let holding = false;
  let held = [];
  const newest = () => codes[codes.length - 1];

  function code({ expired = false } = {}) {
    const made = { ticket: secret(), state: expired ? 'expired' : 'waiting' };
    codes.push(made);
    return { ...made, link: `filex://connect?${new URLSearchParams({ server: address, ticket: made.ticket })}` };
  }

  async function key(name) {
    const [state, verifier] = [secret(), secret()];
    const given = await api.complete(await api.login(who.email, who.password), state, s256(verifier), name);
    const { status, text } = await api.call('POST', '/api/auth/desktop/exchange', { body: { state, code: given, verifier } });
    if (status !== 200) throw new Error(`desktop/exchange: HTTP ${status}`);
    return JSON.parse(text).token;
  }

  /** True the first time only: that answer never arrives. */
  function lost(c, what) {
    c.lost ??= [];
    if (c.lost.includes(what)) return null;
    c.lost.push(what);
    return 'lost';
  }

  /** [status, body] of one phone request. */
  async function answer(what, body) {
    if (what === 'claim') {
      const c = codes.find((one) => one.ticket === body.ticket);
      if (!c || c.state === 'expired') return [410, { error: 'device_code_expired' }];
      if (c.state !== 'waiting') return [409, { error: 'device_code_used' }];
      Object.assign(c, { state: 'claimed', claim: secret(), challenge: body.challenge, name: body.name, check: String(10 + Math.floor(Math.random() * 90)) });
      return [200, { claim: c.claim, email: who.email, instance: 'Device tests', name: c.name, check: c.check, expires_in: 300 }];
    }
    const c = codes.find((one) => one.claim && one.claim === body.claim);
    if (!c) return [410, { error: 'device_code_expired' }];
    if (s256(body.verifier) !== c.challenge) return [403, { error: 'device_refused' }];
    if (what === 'leave') {
      c.state = 'refused';
      return [200, { ok: true }];
    }
    if (c.state === 'refused') return [403, { error: 'device_refused' }];
    if (c.state === 'claimed') return [202, { state: 'claimed' }];
    if (what === 'confirm') {
      if (c.state !== 'connected' && !c.token) return [400, { error: 'connect_request_invalid' }];
      c.state = 'connected';
      return lost(c, 'confirm') ?? [200, { ok: true }];
    }
    if (c.state !== 'allowed') return [410, { error: 'device_code_expired' }];
    c.token ??= await key(c.name);
    return lost(c, 'exchange') ?? [200, { token: c.token, email: who.email }];
  }

  const server = createServer((req, res) => {
    const json = (status, body) => {
      res.writeHead(status, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*', 'Access-Control-Allow-Headers': 'content-type, authorization' });
      res.end(JSON.stringify(body));
    };
    const path = req.url.split('?')[0];
    if (path === '/stand-in/away' || path === '/stand-in/here') {
      away = path.endsWith('away');
      return json(200, { away });
    }
    if (path === '/stand-in/hold') {
      if (!holding) held = [];
      holding = true;
      return json(200, { held: held.length });
    }
    if (path === '/stand-in/release') {
      holding = false;
      for (const one of held) one.destroy();
      return json(200, { held: held.length });
    }
    if (away && !path.startsWith('/stand-in/')) return res.destroy();
    if (path.startsWith('/moved/')) {
      res.writeHead(302, { Location: address });
      return res.end();
    }
    const phone = /^\/api\/auth\/device\/(claim|exchange|confirm|leave)$/.exec(path);
    if (phone && req.method === 'OPTIONS') return json(200, {});
    if (phone) {
      let body = '';
      req.on('data', (chunk) => { body += chunk; });
      req.on('end', () => {
        answer(phone[1], JSON.parse(body)).then((said) => (said === 'lost' ? res.destroy() : json(...said)), (err) => json(500, { error: String(err.message) }));
      });
      return undefined;
    }
    if (path === '/stand-in/code') return json(200, code());
    if (path === '/stand-in/state') return json(200, newest() ? { state: newest().state, name: newest().name, check: newest().check } : {});
    if (path === '/stand-in/allow') return json(200, { ok: allow() });
    const file = path.startsWith('/api/files/upload') || (path === '/api/files/manager' && /[?&]action=upload(&|$)/.test(req.url));
    if (holding && file && req.method !== 'OPTIONS') {
      held.push(res);
      req.resume();
      return undefined;
    }
    const up = request({ host: target.hostname, port: target.port, method: req.method, path: req.url, headers: req.headers }, (from) => {
      res.writeHead(from.statusCode, from.headers);
      from.pipe(res);
    });
    up.on('error', () => { res.headersSent ? res.destroy() : json(502, { error: 'upstream' }); });
    req.pipe(up);
    return undefined;
  });

  /** The person's choice in the browser; false when no phone asks. */
  function allow() {
    if (newest()?.state !== 'claimed') return false;
    newest().state = 'allowed';
    return true;
  }

  await new Promise((resolve, reject) => server.once('error', reject).listen(port, '127.0.0.1', resolve));
  return { code, allow, newest, close: () => { server.closeAllConnections(); server.close(); } };
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const args = Object.fromEntries(process.argv.slice(2).join(' ').split('--').filter(Boolean).map((a) => a.trim().split(' ')));
  await deviceQrServer(args.upstream, Number(args.port), { email: process.env.FILEX_EMAIL, password: process.env.FILEX_PASSWORD });
  console.log(`a filex with device codes on 127.0.0.1:${args.port}`);
}
