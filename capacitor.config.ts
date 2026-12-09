import type { CapacitorConfig } from '@capacitor/cli';

// The app id is permanent once a store has it (Play and App Store both key
// the listing on it). `sh.brf.filex` mirrors the desktop app's
// `sh.brf.filex.desktop`; docs/PLAN.md lists it as a decision to confirm.
const config: CapacitorConfig = {
  appId: 'sh.brf.filex',
  appName: 'filex',
  webDir: 'dist',
  android: {
    // Debuggable WebView only in debug builds: chrome://inspect is how the
    // PoC is measured. Release builds keep it off (Capacitor's default).
    webContentsDebuggingEnabled: true,
  },
  ios: {
    // The page fills the screen; the shell pads itself with
    // env(safe-area-inset-*), as the web app does.
    contentInset: 'never',
  },
};

export default config;
