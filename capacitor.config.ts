import type { CapacitorConfig } from '@capacitor/cli';

// The app id is permanent once a store has it (Play and App Store both key
// the listing on it). `sh.brf.filex` mirrors the desktop app's
// `sh.brf.filex.desktop`; docs/PLAN.md lists it as a decision to confirm.
const config: CapacitorConfig = {
  appId: 'sh.brf.filex',
  appName: 'filex',
  webDir: 'dist',
  android: {
    // The shell stays on https://localhost; only its requests to an http
    // server (a typed http:// address, or a bare local one that answered only
    // over http) would otherwise be blocked as mixed content. Every request
    // goes to the account's own server (server-url.ts).
    allowMixedContent: true,
  },
  ios: {
    // The page fills the screen; the shell pads itself with
    // env(safe-area-inset-*), as the web app does.
    contentInset: 'never',
  },
};

export default config;
