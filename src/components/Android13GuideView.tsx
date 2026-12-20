import React, { useEffect, useState } from 'react';
import { CheckCircle2, Info, Smartphone } from 'lucide-react';
import { usePWAInstall } from '../hooks/usePWAInstall';

interface DeviceCapability {
  label: string;
  available: boolean;
  detail: string;
}

export const Android13GuideView: React.FC<{ onOpenNativeBuilder: () => void }> = ({
  onOpenNativeBuilder,
}) => {
  const { isInstalled, isInstallable, isAndroid, install } = usePWAInstall();
  const [swActive, setSwActive] = useState(false);

  useEffect(() => {
    if ('serviceWorker' in navigator) {
      navigator.serviceWorker.getRegistration().then((reg) => {
        setSwActive(Boolean(reg?.active || navigator.serviceWorker.controller));
      });
    }
  }, []);

  const canShareFiles =
    typeof navigator !== 'undefined' &&
    typeof navigator.canShare === 'function' &&
    (() => {
      try {
        return navigator.canShare({
          files: [new File(['apk'], 'probe.apk', { type: 'application/vnd.android.package-archive' })],
        });
      } catch {
        return false;
      }
    })();

  const hasLaunchQueue = typeof window !== 'undefined' && 'launchQueue' in window;
  const hasDirectoryPicker =
    typeof window !== 'undefined' && 'showDirectoryPicker' in window;

  const capabilities: DeviceCapability[] = [
    {
      label: 'Installed Standalone PWA',
      available: isInstalled,
      detail: isInstalled
        ? 'Running as an installed standalone app.'
        : isInstallable
          ? 'Ready to install on this device via Install App.'
          : 'Open in Chrome on Android 13 to install to home screen.',
    },
    {
      label: 'Service Worker Share Target',
      available: swActive,
      detail: swActive
        ? 'Active and listening for /share-target multipart POST uploads.'
        : 'Registers automatically on HTTPS / supported browsers.',
    },
    {
      label: 'File Handling API (launchQueue)',
      available: hasLaunchQueue,
      detail: hasLaunchQueue
        ? 'Browser supports opening .apk files directly into the installed PWA.'
        : 'Not exposed in this browser; use direct file intake or Quick Share folder scan.',
    },
    {
      label: 'Web Share API (File Re-Share)',
      available: canShareFiles,
      detail: canShareFiles
        ? 'Can forward stored .apk files directly to Android Quick Share.'
        : 'Desktop or browser lacks file share support; Save / Install download remains available.',
    },
    {
      label: 'Directory Picker (Quick Share Folder)',
      available: hasDirectoryPicker,
      detail: hasDirectoryPicker
        ? 'Supported for scanning Downloads/Quick Share directly.'
        : 'Fallback folder input is available when picking received files.',
    },
  ];

  return (
    <div className="space-y-8">
      <div className="max-w-2xl">
        <h1 className="text-2xl font-semibold tracking-tight text-slate-900">
          Receiving APKs via Quick Share on Android 13 &amp; Newer
        </h1>
        <p className="mt-1.5 text-sm leading-relaxed text-slate-600">
          Follow these steps on Android 13, 14, 15, or 16+ so incoming .apk packages arrive
          reliably, pass SHA-256 verification, and open without permission dead-ends.
        </p>
      </div>

      <div className="grid grid-cols-1 gap-6 lg:grid-cols-12">
        {/* Step-by-step guide */}
        <section className="rounded-2xl border border-slate-200 bg-white p-5 sm:p-6 lg:col-span-7">
          <h2 className="text-base font-semibold text-slate-900">Android 13+ Setup Steps</h2>
          <ol className="mt-5 divide-y divide-slate-100">
            <li className="pb-5">
              <div className="text-sm font-semibold text-slate-900">
                01. Enable Quick Share visibility
              </div>
              <p className="mt-1 text-sm leading-relaxed text-slate-600">
                Open{' '}
                <span className="font-medium text-slate-800">
                  Settings → Connected devices → Connection preferences → Quick Share
                </span>{' '}
                (or tap Quick Share in Quick Settings on Android 14–16+) and set visibility to{' '}
                <span className="font-medium text-slate-800">Everyone</span> or{' '}
                <span className="font-medium text-slate-800">Your devices</span>.
              </p>
            </li>

            <li className="py-5">
              <div className="text-sm font-semibold text-slate-900">
                02. Install QuickAPK on your phone
              </div>
              <p className="mt-1 text-sm leading-relaxed text-slate-600">
                Install this web app from Chrome on Android 13+ so it works offline and registers
                its Web Share Target &amp; File Handler. Incoming transfers from Quick Share land in{' '}
                <span className="font-mono text-xs text-slate-800">
                  Internal storage / Download / Quick Share
                </span>
                .
              </p>
              {isInstallable && (
                <button
                  type="button"
                  onClick={() => {
                    void install();
                  }}
                  className="mt-3 inline-flex min-h-[40px] items-center gap-2 rounded-lg bg-emerald-700 px-4 py-2 text-xs font-medium text-white hover:bg-emerald-800"
                >
                  <Smartphone className="h-3.5 w-3.5" aria-hidden="true" />
                  Install QuickAPK Now
                </button>
              )}
            </li>

            <li className="py-5">
              <div className="text-sm font-semibold text-slate-900">
                03. Allow unknown app installs &amp; check SDK rules
              </div>
              <p className="mt-1 text-sm leading-relaxed text-slate-600">
                Android 13+ requires per-app approval at{' '}
                <span className="font-medium text-slate-800">
                  Settings → Apps → Special app access → Install unknown apps
                </span>{' '}
                for <span className="font-medium text-slate-800">Files</span>,{' '}
                <span className="font-medium text-slate-800">Chrome</span>, or your compiled native
                receiver. Note that Android 14+ blocks APKs targeting below API 23, and Android 15+
                blocks below API 24.
              </p>
            </li>

            <li className="pt-5">
              <div className="text-sm font-semibold text-slate-900">
                04. Need direct OS-level Quick Share intent handoff?
              </div>
              <p className="mt-1 text-sm leading-relaxed text-slate-600">
                Chrome on Android restricts web apps from directly invoking{' '}
                <span className="font-mono text-xs text-slate-800">REQUEST_INSTALL_PACKAGES</span>.
                If you want tapping a Quick Share .apk notification to auto-verify SHA-256 and open
                the Package Installer in one tap on Android 13–16+, export our native Kotlin
                project.
              </p>
              <button
                type="button"
                onClick={onOpenNativeBuilder}
                className="mt-3 inline-flex min-h-[40px] items-center rounded-lg border border-slate-300 bg-white px-4 py-2 text-xs font-medium text-slate-800 hover:bg-slate-50"
              >
                Open Native Android 13+ Project Builder
              </button>
            </li>
          </ol>
        </section>

        {/* Real Browser / Device Capabilities */}
        <section className="rounded-2xl border border-slate-200 bg-white p-5 sm:p-6 lg:col-span-5">
          <div className="flex items-center justify-between gap-2">
            <h2 className="text-base font-semibold text-slate-900">Current Device Capabilities</h2>
            <span className="text-xs text-slate-500">
              {isAndroid ? 'Android Browser' : 'Desktop / Non-Android'}
            </span>
          </div>

          <ul className="mt-4 divide-y divide-slate-100">
            {capabilities.map((cap) => (
              <li key={cap.label} className="py-3.5 first:pt-0 last:pb-0">
                <div className="flex items-center justify-between gap-3">
                  <span className="text-sm font-medium text-slate-900">{cap.label}</span>
                  <span
                    className={`inline-flex items-center gap-1 text-xs font-medium shrink-0 ${
                      cap.available ? 'text-emerald-700' : 'text-slate-500'
                    }`}
                  >
                    {cap.available ? (
                      <CheckCircle2 className="h-3.5 w-3.5" aria-hidden="true" />
                    ) : (
                      <Info className="h-3.5 w-3.5" aria-hidden="true" />
                    )}
                    {cap.available ? 'Active' : 'Unavailable'}
                  </span>
                </div>
                <p className="mt-1 text-xs leading-relaxed text-slate-500">{cap.detail}</p>
              </li>
            ))}
          </ul>
        </section>
      </div>
    </div>
  );
};
