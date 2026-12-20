import React, { useMemo, useState } from 'react';
import { Check, Copy, Download, FolderArchive } from 'lucide-react';
import type { NativeAppConfig } from '../types/apk';
import {
  downloadAndroid13ProjectZip,
  generateAndroid13ProjectFiles,
  sanitizePackageId,
} from '../lib/androidProjectGenerator';

const DEFAULT_CONFIG: NativeAppConfig = {
  appName: 'QuickAPK Receiver',
  packageId: 'dev.quickapk.receiver',
  targetSdk: 35,
  handleActionView: true,
  handleActionSend: true,
  handleActionSendMultiple: true,
  verifySha256: true,
  archiveToDownloads: true,
  autoLaunchInstaller: false,
  postCompletionNotification: false,
};

const TARGET_SDK_OPTIONS: Array<{ sdk: 33 | 34 | 35 | 36; label: string }> = [
  { sdk: 33, label: 'Android 13 (33)' },
  { sdk: 34, label: 'Android 14 (34)' },
  { sdk: 35, label: 'Android 15 (35)' },
  { sdk: 36, label: 'Android 16 (36)' },
];

export const NativeBuilderView: React.FC = () => {
  const [config, setConfig] = useState<NativeAppConfig>(DEFAULT_CONFIG);
  const [selectedFileIndex, setSelectedFileIndex] = useState(0);
  const [copiedFile, setCopiedFile] = useState(false);
  const [downloading, setDownloading] = useState(false);

  const files = useMemo(() => generateAndroid13ProjectFiles(config), [config]);
  const activeFile = files[selectedFileIndex] ?? files[0];

  const handleCopyFile = async () => {
    try {
      await navigator.clipboard.writeText(activeFile.content);
      setCopiedFile(true);
      window.setTimeout(() => setCopiedFile(false), 1800);
    } catch {
      setCopiedFile(false);
    }
  };

  const handleDownloadZip = async () => {
    setDownloading(true);
    try {
      await downloadAndroid13ProjectZip(config);
    } finally {
      setDownloading(false);
    }
  };

  const toggle = (key: keyof NativeAppConfig) => {
    setConfig((prev) => ({ ...prev, [key]: !prev[key] }));
  };

  return (
    <div className="space-y-6">
      <div className="flex flex-col gap-4 sm:flex-row sm:items-end sm:justify-between">
        <div className="max-w-2xl">
          <h1 className="text-2xl font-semibold tracking-tight text-slate-900">
            Native Android 13+ Receiver Project
          </h1>
          <p className="mt-1.5 text-sm leading-relaxed text-slate-600">
            Android 13 and newer restrict browsers from calling the system Package Installer
            directly. Export this minimal Kotlin Android Studio project (compatible with Android
            13, 14, 15, and 16+, including Android 15+ edge-to-edge insets) to register an OS-level
            Quick Share target.
          </p>
        </div>

        <button
          type="button"
          onClick={() => {
            void handleDownloadZip();
          }}
          disabled={downloading}
          className="inline-flex min-h-[44px] items-center justify-center gap-2 rounded-lg bg-emerald-700 px-5 py-2.5 text-sm font-medium text-white transition-colors hover:bg-emerald-800 disabled:opacity-60 whitespace-nowrap shrink-0"
        >
          <Download className="h-4 w-4" aria-hidden="true" />
          {downloading ? 'Packaging ZIP...' : `Download Android Project (.zip)`}
        </button>
      </div>

      <div className="grid grid-cols-1 gap-6 lg:grid-cols-12">
        {/* Configuration Panel */}
        <section className="space-y-6 rounded-2xl border border-slate-200 bg-white p-5 sm:p-6 lg:col-span-5">
          <div>
            <h2 className="text-base font-semibold text-slate-900">Receiver Configuration</h2>
            <p className="mt-1 text-xs text-slate-500">
              Updates AndroidManifest.xml, Kotlin intent handlers, and Gradle settings live.
            </p>
          </div>

          <div className="space-y-4">
            <div>
              <label htmlFor="native-app-name" className="block text-xs font-medium text-slate-700">
                App Display Name
              </label>
              <input
                id="native-app-name"
                type="text"
                value={config.appName}
                onChange={(e) => setConfig((prev) => ({ ...prev, appName: e.target.value }))}
                className="mt-1.5 min-h-[44px] w-full rounded-lg border border-slate-200 bg-white px-3 py-2 text-sm text-slate-900 focus:border-emerald-700 focus:outline-none"
              />
            </div>

            <div>
              <label htmlFor="native-pkg-id" className="block text-xs font-medium text-slate-700">
                Application Package ID
              </label>
              <input
                id="native-pkg-id"
                type="text"
                value={config.packageId}
                onChange={(e) => setConfig((prev) => ({ ...prev, packageId: e.target.value }))}
                className="mt-1.5 min-h-[44px] w-full rounded-lg border border-slate-200 bg-white px-3 py-2 font-mono text-sm text-slate-900 focus:border-emerald-700 focus:outline-none"
              />
              <p className="mt-1 font-mono text-xs text-slate-500">
                Normalized: {sanitizePackageId(config.packageId)} · minSdk 26 · targetSdk{' '}
                {config.targetSdk}
              </p>
            </div>

            <div>
              <span className="block text-xs font-medium text-slate-700">
                Target / Compile SDK (runs on Android 13 &amp; newer)
              </span>
              <div className="mt-1.5 grid grid-cols-2 gap-1.5 rounded-lg bg-slate-100 p-1">
                {TARGET_SDK_OPTIONS.map((opt) => (
                  <button
                    key={opt.sdk}
                    type="button"
                    onClick={() => setConfig((prev) => ({ ...prev, targetSdk: opt.sdk }))}
                    className={`min-h-[38px] rounded-md px-2.5 py-1.5 text-xs font-medium transition-colors whitespace-nowrap ${
                      config.targetSdk === opt.sdk
                        ? 'bg-white text-slate-900 shadow-xs'
                        : 'text-slate-600 hover:text-slate-900'
                    }`}
                  >
                    {opt.label}
                  </button>
                ))}
              </div>
            </div>
          </div>

          <div className="border-t border-slate-100 pt-5">
            <h3 className="text-xs font-semibold text-slate-900">Quick Share Intent Filters</h3>
            <div className="mt-3 space-y-3">
              {[
                {
                  key: 'handleActionView' as const,
                  title: 'ACTION_VIEW (.apk)',
                  desc: 'Handles tapping a completed Quick Share APK notification or opening from Files.',
                },
                {
                  key: 'handleActionSend' as const,
                  title: 'ACTION_SEND (Single APK)',
                  desc: 'Appears in the Android 13+ Sharesheet for incoming package files.',
                },
                {
                  key: 'handleActionSendMultiple' as const,
                  title: 'ACTION_SEND_MULTIPLE (Batch)',
                  desc: 'Queues multiple APKs shared together in one transfer.',
                },
              ].map((item) => (
                <label
                  key={item.key}
                  className="flex min-h-[44px] cursor-pointer items-start gap-3"
                >
                  <input
                    type="checkbox"
                    checked={config[item.key]}
                    onChange={() => toggle(item.key)}
                    className="mt-1 h-4 w-4 rounded border-slate-300 text-emerald-700 accent-emerald-700"
                  />
                  <div>
                    <span className="block font-mono text-xs font-medium text-slate-900">
                      {item.title}
                    </span>
                    <span className="block text-xs text-slate-500">{item.desc}</span>
                  </div>
                </label>
              ))}
            </div>
          </div>

          <div className="border-t border-slate-100 pt-5">
            <h3 className="text-xs font-semibold text-slate-900">Handling Behavior</h3>
            <div className="mt-3 space-y-3">
              {[
                {
                  key: 'verifySha256' as const,
                  title: 'Compute SHA-256 on arrival',
                  desc: 'Displays full package checksum before passing to Package Installer.',
                },
                {
                  key: 'archiveToDownloads' as const,
                  title: 'Archive copy in Downloads/QuickAPK',
                  desc: 'Uses Android 13 MediaStore.Downloads with zero legacy storage permissions.',
                },
                {
                  key: 'autoLaunchInstaller' as const,
                  title: 'Auto-launch Package Installer',
                  desc: 'Immediately opens the Android 13 install confirmation sheet on receipt.',
                },
                {
                  key: 'postCompletionNotification' as const,
                  title: 'Declare POST_NOTIFICATIONS',
                  desc: 'Adds the Android 13 runtime notification permission to the manifest.',
                },
              ].map((item) => (
                <label
                  key={item.key}
                  className="flex min-h-[44px] cursor-pointer items-start gap-3"
                >
                  <input
                    type="checkbox"
                    checked={config[item.key]}
                    onChange={() => toggle(item.key)}
                    className="mt-1 h-4 w-4 rounded border-slate-300 text-emerald-700 accent-emerald-700"
                  />
                  <div>
                    <span className="block text-xs font-medium text-slate-900">{item.title}</span>
                    <span className="block text-xs text-slate-500">{item.desc}</span>
                  </div>
                </label>
              ))}
            </div>
          </div>
        </section>

        {/* Source Code Viewer */}
        <section className="flex flex-col overflow-hidden rounded-2xl border border-slate-200 bg-white lg:col-span-7">
          <div className="flex flex-wrap items-center justify-between gap-3 border-b border-slate-200 px-4 py-3">
            <div className="flex items-center gap-1 overflow-x-auto">
              {files.slice(0, 6).map((file, idx) => (
                <button
                  key={file.path}
                  type="button"
                  onClick={() => setSelectedFileIndex(idx)}
                  className={`min-h-[36px] rounded-md px-2.5 py-1.5 font-mono text-xs transition-colors whitespace-nowrap shrink-0 ${
                    selectedFileIndex === idx
                      ? 'bg-slate-900 text-white'
                      : 'text-slate-600 hover:bg-slate-100 hover:text-slate-900'
                  }`}
                >
                  {file.label}
                </button>
              ))}
            </div>

            <button
              type="button"
              onClick={() => {
                void handleCopyFile();
              }}
              className="inline-flex min-h-[36px] items-center gap-1.5 rounded-md border border-slate-200 px-3 py-1.5 text-xs font-medium text-slate-700 hover:bg-slate-50 whitespace-nowrap shrink-0"
            >
              {copiedFile ? (
                <>
                  <Check className="h-3.5 w-3.5 text-emerald-700" aria-hidden="true" />
                  Copied
                </>
              ) : (
                <>
                  <Copy className="h-3.5 w-3.5" aria-hidden="true" />
                  Copy file
                </>
              )}
            </button>
          </div>

          <div className="flex items-center justify-between border-b border-slate-100 bg-slate-50 px-4 py-2 text-xs text-slate-500">
            <span className="font-mono truncate">{activeFile.path}</span>
            <span className="inline-flex items-center gap-1.5 shrink-0">
              <FolderArchive className="h-3.5 w-3.5" aria-hidden="true" />
              {files.length} files in ZIP
            </span>
          </div>

          <pre className="max-h-[560px] flex-1 overflow-auto bg-slate-950 p-4 font-mono text-xs leading-relaxed text-slate-100">
            <code>{activeFile.content}</code>
          </pre>
        </section>
      </div>
    </div>
  );
};
