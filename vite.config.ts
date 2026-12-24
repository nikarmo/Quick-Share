import tailwindcss from '@tailwindcss/vite';
import react from '@vitejs/plugin-react';
import fs from 'fs';
import path from 'path';
import {defineConfig} from 'vite';
import {VitePWA} from 'vite-plugin-pwa';

export default defineConfig(() => {
  const rawBase = process.env.VITE_BASE_PATH || '/';
  const normalizedBase =
    rawBase === '/' || rawBase === '//'
      ? '/'
      : `/${rawBase.replace(/^\/+|\/+$/g, '')}/`;

  const pkg = JSON.parse(fs.readFileSync(path.resolve(__dirname, 'package.json'), 'utf-8')) as {
    version?: string;
  };
  const githubRef = process.env.GITHUB_REF || '';
  const isReleaseTag =
    process.env.VITE_APP_IS_TAG === 'true' || githubRef.startsWith('refs/tags/v');
  const tagVersion = githubRef.startsWith('refs/tags/v')
    ? githubRef.slice('refs/tags/v'.length)
    : '';
  const appVersion =
    process.env.VITE_APP_VERSION || tagVersion || pkg.version || '1.0.0';
  const appBuild = process.env.VITE_APP_BUILD || process.env.GITHUB_RUN_NUMBER || 'dev';
  const appBuildDate = process.env.VITE_APP_BUILD_DATE || new Date().toISOString();

  return {
    base: normalizedBase,
    define: {
      APP_VERSION: JSON.stringify(appVersion),
      APP_BUILD: JSON.stringify(appBuild),
      APP_BUILD_DATE: JSON.stringify(appBuildDate),
      APP_IS_RELEASE_TAG: JSON.stringify(isReleaseTag),
    },
    plugins: [
      react(),
      tailwindcss(),
      VitePWA({
        strategies: 'injectManifest',
        srcDir: 'src',
        filename: 'sw.ts',
        registerType: 'autoUpdate',
        includeAssets: ['icon.svg', 'apple-touch-icon.png', 'pwa-192x192.png', 'pwa-512x512.png', 'pwa-maskable-512x512.png'],
        manifest: {
          id: normalizedBase,
          name: 'QuickAPK Receiver',
          short_name: 'QuickAPK',
          description: 'Receive, inspect, verify, and handle .apk files sent via Quick Share on Android 13 and newer.',
          theme_color: '#080A0F',
          background_color: '#080A0F',
          display: 'standalone',
          start_url: normalizedBase,
          scope: normalizedBase,
          icons: [
            {
              src: `${normalizedBase}pwa-192x192.png`,
              sizes: '192x192',
              type: 'image/png',
              purpose: 'any',
            },
            {
              src: `${normalizedBase}pwa-512x512.png`,
              sizes: '512x512',
              type: 'image/png',
              purpose: 'any',
            },
            {
              src: `${normalizedBase}pwa-maskable-512x512.png`,
              sizes: '512x512',
              type: 'image/png',
              purpose: 'maskable',
            },
          ],
          share_target: {
            action: `${normalizedBase}share-target`,
            method: 'POST',
            enctype: 'multipart/form-data',
            params: {
              title: 'title',
              text: 'text',
              url: 'url',
              files: [
                {
                  name: 'apk',
                  accept: [
                    '.apk',
                    'application/vnd.android.package-archive',
                    'application/octet-stream',
                    '*/*',
                  ],
                },
              ],
            },
          },
          file_handlers: [
            {
              action: `${normalizedBase}?source=file-handler`,
              accept: {
                'application/vnd.android.package-archive': ['.apk'],
              },
            },
          ],
        },
        injectManifest: {
          globPatterns: ['**/*.{js,css,html,ico,png,svg,woff,woff2}'],
        },
        devOptions: {
          enabled: true,
          type: 'module',
        },
      }),
      // Copies src/assets into dist/ so root-relative URLs like
      // "/src/assets/images/..." (e.g. generate_image output) still resolve
      // in production builds. Do not remove.
      {
        name: 'copy-unbundled-src-assets',
        apply: 'build',
        closeBundle(error?: Error): void {
          if (error) {
            return;
          }
          const distDir = path.resolve(__dirname, 'dist');
          const srcAssets = path.resolve(__dirname, 'src/assets');
          const distAssets = path.resolve(distDir, 'src/assets');
          if (fs.existsSync(distDir) && fs.existsSync(srcAssets)) {
            fs.cpSync(srcAssets, distAssets, {recursive: true, force: true});
          }
        },
      },
    ],
    // Pre-bundle pre-installed React hook libraries at boot so lazy discovery
    // with HMR disabled cannot split React across mismatched .vite/deps hashes.
    optimizeDeps: {
      include: ['react', 'react-dom', 'react-dom/client', 'lucide-react'],
    },
    resolve: {
      dedupe: ['react', 'react-dom'],
      alias: {
        '@': path.resolve(__dirname, '.'),
      },
    },
    server: {
      // HMR is disabled in AI Studio via DISABLE_HMR env var.
      // Do not modify—file watching is disabled to prevent flickering during agent edits.
      hmr: process.env.DISABLE_HMR !== 'true',
      // Disable file watching when DISABLE_HMR is true to save CPU during agent edits.
      watch: process.env.DISABLE_HMR === 'true' ? null : {},
    },
  };
});
