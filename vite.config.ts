import { defineConfig } from 'vite';

// The shell is plain TypeScript; the explorer arrives as the published
// `@brftech/filex` web component (Vue runtime bundled inside it), the same
// package the web app, the desktop app and every embed run.
export default defineConfig({
  base: './',
  build: {
    outDir: 'dist',
    target: 'es2022',
    sourcemap: false,
    // The explorer is one large lazy chunk by design (it is the whole UI).
    chunkSizeWarningLimit: 8000,
  },
});
