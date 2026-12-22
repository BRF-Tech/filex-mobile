// The app's web page over the WebView's DevTools socket: every request the
// page and its workers make, and a look at what is drawn. A userdebug image
// (the emulator's google_apis) gives each app's WebView that socket, the
// release build's too.
import { spawnSync } from 'node:child_process';
import { sleep } from './device.mjs';

export async function webview(adbPath, serial, pid, port = 9333) {
  const adb = (...rest) => spawnSync(adbPath, ['-s', serial, ...rest], { encoding: 'utf8' });
  const forwarded = adb('forward', `tcp:${port}`, `localabstract:webview_devtools_remote_${pid}`);
  if (forwarded.status !== 0) throw new Error(`adb forward: ${forwarded.stderr.trim()}`);
  let page;
  for (let i = 0; i < 20 && !page; i++) {
    const listed = await fetch(`http://127.0.0.1:${port}/json/list`).then((r) => r.json()).catch(() => []);
    page = listed.find((t) => t.type === 'page' && t.url.startsWith('https://localhost'));
    if (!page) await sleep(500);
  }
  if (!page) throw new Error('the app\'s page is not on the WebView\'s DevTools socket');
  const socket = new WebSocket(page.webSocketDebuggerUrl);
  await new Promise((resolve, reject) => {
    socket.onopen = resolve;
    socket.onerror = () => reject(new Error('the DevTools socket did not open'));
  });
  const requests = [];
  const waiting = new Map();
  let id = 0;
  const send = (method, params = {}, sessionId) => new Promise((resolve, reject) => {
    waiting.set(++id, { resolve, reject });
    socket.send(JSON.stringify({ id, method, params, ...(sessionId ? { sessionId } : {}) }));
  });
  /** A worker is held at its start until its requests are watched too. */
  const watch = async (sessionId) => {
    await send('Network.enable', {}, sessionId).catch(() => undefined);
    await send('Target.setAutoAttach', { autoAttach: true, waitForDebuggerOnStart: true, flatten: true }, sessionId).catch(() => undefined);
    await send('Runtime.runIfWaitingForDebugger', {}, sessionId).catch(() => undefined);
  };
  socket.onmessage = ({ data }) => {
    const message = JSON.parse(data);
    if (message.id) {
      const call = waiting.get(message.id);
      waiting.delete(message.id);
      if (message.error) call?.reject(new Error(message.error.message));
      else call?.resolve(message.result);
    } else if (message.method === 'Network.requestWillBeSent') {
      requests.push(message.params.request.url);
    } else if (message.method === 'Target.attachedToTarget') {
      if (/^(https?|wss?):/.test(message.params.targetInfo.url)) requests.push(message.params.targetInfo.url);
      void watch(message.params.sessionId);
    }
  };
  await watch();
  return {
    requests,
    send,
    async evaluate(expression) {
      const { result, exceptionDetails } = await send('Runtime.evaluate', { expression, awaitPromise: true, returnByValue: true });
      if (exceptionDetails) throw new Error(exceptionDetails.exception?.description ?? exceptionDetails.text);
      return result.value;
    },
    close() {
      socket.close();
      adb('forward', '--remove', `tcp:${port}`);
    },
  };
}
