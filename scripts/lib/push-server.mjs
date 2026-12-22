// A filex server that offers UnifiedPush, for device-test.mjs until the
// published one does: a proxy in front of the test server that says so in its
// capabilities and takes the subscription itself. And the server's half of
// Web Push (RFC 8291, aes128gcm), written with Node's own crypto, so the app
// is not only measured against the library it decrypts with.
import { createCipheriv, createECDH, hkdfSync, randomBytes } from 'node:crypto';
import { createServer, request } from 'node:http';

/** `news`: what GET /api/notifications answers the app that asks for the tapped one. */
export async function pushServer(upstream, port, news) {
  const target = new URL(upstream);
  const vapid = createECDH('prime256v1').generateKeys().toString('base64url');
  const seen = { subscription: null, deleted: 0, refused: 0 };
  const server = createServer((req, res) => {
    const json = (status, body) => {
      res.writeHead(status, { 'Content-Type': 'application/json', 'Access-Control-Allow-Origin': '*' });
      res.end(body === undefined ? undefined : JSON.stringify(body));
    };
    const path = req.url.split('?')[0];
    if (req.method !== 'OPTIONS') {
      if (path.startsWith('/api/notifications/push') && !/^Bearer \S/.test(req.headers.authorization ?? '')) {
        seen.refused++;
        return json(401, { error: 'unauthorized' });
      }
      if (req.method === 'GET' && path === '/api/notifications/push') return json(200, { available: true, public_key: vapid, devices: 0 });
      if (req.method === 'POST' && path === '/api/notifications/push/subscriptions') {
        let body = '';
        req.on('data', (chunk) => { body += chunk; });
        req.on('end', () => {
          seen.subscription = JSON.parse(body);
          json(201, { id: 31 });
        });
        return undefined;
      }
      if (req.method === 'DELETE' && path === '/api/notifications/push/subscriptions/31') {
        seen.deleted++;
        res.writeHead(204, { 'Access-Control-Allow-Origin': '*' });
        return res.end();
      }
      if (req.method === 'GET' && req.url === '/api/notifications?limit=100') return json(200, { items: news, total: news.length });
    }
    const capabilities = req.method === 'GET' && path === '/api/files/capabilities';
    const headers = { ...req.headers };
    if (capabilities) delete headers['accept-encoding'];
    const up = request({ host: target.hostname, port: target.port, method: req.method, path: req.url, headers }, (answer) => {
      if (!capabilities) {
        res.writeHead(answer.statusCode, answer.headers);
        return answer.pipe(res);
      }
      let body = '';
      answer.setEncoding('utf8');
      answer.on('data', (chunk) => { body += chunk; });
      answer.on('end', () => {
        const { 'content-length': _length, ...rest } = answer.headers;
        res.writeHead(answer.statusCode, rest);
        res.end(answer.statusCode === 200 ? JSON.stringify({ ...JSON.parse(body), push_kinds: ['webpush', 'unifiedpush'] }) : body);
      });
      return undefined;
    });
    up.on('error', () => { res.headersSent ? res.destroy() : json(502, { error: 'upstream' }); });
    req.pipe(up);
    return undefined;
  });
  await new Promise((resolve, reject) => server.once('error', reject).listen(port, '127.0.0.1', resolve));
  return { seen, close: () => { server.closeAllConnections(); server.close(); } };
}

/** One message sealed for a subscription's keys, as a push server gets it. */
export function sealPush({ p256dh, auth }, text) {
  const receiver = Buffer.from(p256dh, 'base64url');
  const sender = createECDH('prime256v1');
  const own = sender.generateKeys();
  const info = Buffer.concat([Buffer.from('WebPush: info\0'), receiver, own]);
  const ikm = Buffer.from(hkdfSync('sha256', sender.computeSecret(receiver), Buffer.from(auth, 'base64url'), info, 32));
  const salt = randomBytes(16);
  const key = Buffer.from(hkdfSync('sha256', ikm, salt, 'Content-Encoding: aes128gcm\0', 16));
  const nonce = Buffer.from(hkdfSync('sha256', ikm, salt, 'Content-Encoding: nonce\0', 12));
  const cipher = createCipheriv('aes-128-gcm', key, nonce);
  const sealed = Buffer.concat([cipher.update(Buffer.concat([Buffer.from(text), Buffer.from([2])])), cipher.final(), cipher.getAuthTag()]);
  const size = Buffer.alloc(5);
  size.writeUInt32BE(4096, 0);
  size[4] = own.length;
  return Buffer.concat([salt, size, own, sealed]);
}
