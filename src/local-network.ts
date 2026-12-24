/**
 * A server on the local network, on Android 17 and later: the system keeps
 * the app from it until the person allows it (LocalNetwork.kt). Asked right
 * before the app connects, after the reason in the app's own words, and only
 * for a server that is there: an internet address is never followed by the
 * question. iOS asks by itself; older Androids have nothing to ask.
 */
import { FilexNative, hasNative } from './native';
import { serverCandidates, serverLabel } from './server-url';
import { s } from './strings';

const ASKED = 'filex.mobile.localNetworkAsked';

/** The person has answered once on this phone: the app does not ask again by itself. */
export function askedBefore(): boolean {
  return localStorage.getItem(ASKED) === '1';
}

/** Whether the app may connect to this address now; it asks nothing. True for an address that is none (the connection says so). */
export async function mayReach(input: string): Promise<boolean> {
  if (!hasNative()) return true;
  try {
    return (await FilexNative.localNetwork({ serverUrl: serverCandidates(input)[0], ask: false })).allowed;
  } catch {
    return true;
  }
}

/** Asks where it has to: the reason (`ask`), then Android's own question. False: the person did not allow it. */
export async function askToReach(input: string, ask: (text: string, yes: string) => Promise<boolean>): Promise<boolean> {
  if (await mayReach(input)) return true;
  const serverUrl = serverCandidates(input)[0];
  const agreed = await ask(s.localNetworkWhy(serverLabel(serverUrl).text), s.localNetworkGoOn);
  localStorage.setItem(ASKED, '1');
  if (!agreed) return false;
  return FilexNative.localNetwork({ serverUrl, ask: true }).then((answer) => answer.allowed, () => false);
}
