/**
 * Light or dark, the same on the shell's own screens as in the file view.
 *
 * The shell draws with the explorer's own tokens (`--fe-*`, from the
 * explorer's stylesheet linked in index.html), and those carry the dark
 * variant on `:root.dark`. So the shell's whole job is the `dark` class on
 * <html>, as the desktop app does it (desktop/ui/app.html, setDark and
 * adoptExplorerTheme):
 *  - before the file view exists: the preference the explorer's theme
 *    setting writes (`filex.thememode`: light, dark, or the system's), else
 *    the system's (index.html applies this before the first frame);
 *  - while the file view is open: what the explorer resolved, read off the
 *    class it publishes on its root (`fe--theme-dark` / `fe--theme-light`,
 *    neither in auto), never worked out a second time here.
 *
 * The system bars follow too: their icons are light over a dark screen.
 */
import { FilexNative, hasNative } from './native';

export const MODE_KEY = 'filex.thememode';

/** The stored preference and the system's setting, as the explorer resolves them. */
export function isDark(mode: string | null | undefined, systemDark: boolean): boolean {
  if (mode === 'dark') return true;
  if (mode === 'light') return false;
  return systemDark;
}

/** The explorer root's published mode: true, false, or null in auto (the system decides). */
export function explorerMode(classes: { contains(name: string): boolean }): boolean | null {
  if (classes.contains('fe--theme-dark')) return true;
  if (classes.contains('fe--theme-light')) return false;
  return null;
}

const media = () => window.matchMedia?.('(prefers-color-scheme: dark)');
const systemDark = () => Boolean(media()?.matches);
function storedMode(): string | null {
  try {
    return localStorage.getItem(MODE_KEY);
  } catch {
    return null;
  }
}

/** `rgb(r, g, b)` as #rrggbb; null for anything else (a transparent ground, say). */
export function hexOf(css: string): string | null {
  const m = css.match(/^rgba?\(\s*(\d+)[\s,]+(\d+)[\s,]+(\d+)\s*(?:[,/]\s*([\d.]+)\s*)?\)$/);
  if (!m || (m[4] !== undefined && Number(m[4]) < 1)) return null;
  return `#${[m[1], m[2], m[3]].map((v) => Number(v).toString(16).padStart(2, '0')).join('')}`;
}

let sent = '';
/**
 * The system bars, after the theme or the screen changed: their icons for
 * the page's ground, and the colour of what is at the top (the file view's
 * bar, or the sign-in ground) behind them.
 */
export function syncBars(): void {
  if (!hasNative()) return;
  const dark = document.documentElement.classList.contains('dark');
  const bar = document.querySelector<HTMLElement>('#workspace:not([hidden]) #appbar') ?? document.body;
  const color = hexOf(getComputedStyle(bar).backgroundColor) ?? undefined;
  const key = `${dark}${color}`;
  if (key === sent) return;
  sent = key;
  void FilexNative.setBarStyle({ dark, color }).catch(() => undefined);
}

function setDark(dark: boolean): void {
  document.documentElement.classList.toggle('dark', dark);
  document.documentElement.style.colorScheme = dark ? 'dark' : 'light';
  syncBars();
}

let watch: MutationObserver | null = null;
let watchTimer: ReturnType<typeof setTimeout> | undefined;

/**
 * Follow the explorer mounted under `host`, or, with none, the stored
 * preference and the system. One node is watched, the explorer's root, and
 * only its class: a watcher on the whole file list would run on every row.
 */
export function adoptExplorerTheme(host: HTMLElement | null): void {
  watch?.disconnect();
  watch = null;
  clearTimeout(watchTimer);
  setDark(isDark(storedMode(), systemDark()));
  if (!host) return;
  let tries = 0;
  const attach = () => {
    const fe = host.querySelector('.fe');
    if (!fe) {
      if (host.isConnected && ++tries <= 100) watchTimer = setTimeout(attach, 100);
      return;
    }
    const apply = () => setDark(explorerMode(fe.classList) ?? systemDark());
    apply();
    watch = new MutationObserver(apply);
    watch.observe(fe, { attributes: true, attributeFilter: ['class'] });
  };
  attach();
}

/** The system switching while the app is open (the explorer in auto, or no explorer). */
export function followSystemTheme(): void {
  media()?.addEventListener('change', () => {
    const fe = document.querySelector('#fx .fe');
    setDark((fe && explorerMode(fe.classList)) ?? isDark(fe ? null : storedMode(), systemDark()));
  });
  setDark(isDark(storedMode(), systemDark()));
}
