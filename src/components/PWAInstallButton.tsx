import React, { useState } from 'react';
import { Download, X } from 'lucide-react';
import { usePWAInstall } from '../hooks/usePWAInstall';

interface PWAInstallButtonProps {
  onFallbackAction?: () => void;
  fallbackLabel?: string;
}

export const PWAInstallButton: React.FC<PWAInstallButtonProps> = ({
  onFallbackAction,
  fallbackLabel = 'Receive APK',
}) => {
  const { isInstallable, isInstalled, isIOS, install } = usePWAInstall();
  const [showIOSGuide, setShowIOSGuide] = useState(false);

  const primaryBtnClass =
    'inline-flex min-h-[42px] items-center gap-2 rounded-[18px] bg-[#2B7FFF] px-4 py-2 text-sm font-semibold text-white transition-colors hover:bg-[#1E6DF0] focus-visible:outline-2 focus-visible:outline-offset-2 focus-visible:outline-[#6EA8FF] whitespace-nowrap shrink-0';

  if (isInstalled) {
    if (!onFallbackAction) return null;
    return (
      <button type="button" onClick={onFallbackAction} className={primaryBtnClass}>
        <Download className="h-4 w-4" aria-hidden="true" />
        {fallbackLabel}
      </button>
    );
  }

  if (isInstallable) {
    return (
      <button
        type="button"
        onClick={() => {
          void install();
        }}
        className={primaryBtnClass}
      >
        <Download className="h-4 w-4" aria-hidden="true" />
        Install App
      </button>
    );
  }

  if (isIOS) {
    return (
      <>
        <button
          type="button"
          onClick={() => setShowIOSGuide(true)}
          className="inline-flex min-h-[42px] items-center gap-2 rounded-[18px] bg-[#222838] px-4 py-2 text-sm font-semibold text-[#F5F7FB] transition-colors hover:bg-[#2B3246] whitespace-nowrap shrink-0"
        >
          Install on iOS
        </button>

        {showIOSGuide && (
          <div className="fixed inset-0 z-50 flex items-center justify-center bg-black/70 p-4 backdrop-blur-sm">
            <div className="w-full max-w-sm rounded-[28px] border border-[#232938] bg-[#151923] p-6 shadow-2xl">
              <div className="flex items-start justify-between gap-4">
                <h3 className="text-base font-semibold text-[#F5F7FB]">Install on iPhone / iPad</h3>
                <button
                  type="button"
                  onClick={() => setShowIOSGuide(false)}
                  className="inline-flex h-9 w-9 items-center justify-center rounded-xl text-[#9BA5B8] hover:bg-[#222838] hover:text-white"
                  aria-label="Close installation guide"
                >
                  <X className="h-4 w-4" />
                </button>
              </div>
              <ol className="mt-3 space-y-2 text-sm text-[#9BA5B8]">
                <li>1. Tap the Share button in Safari.</li>
                <li>2. Scroll down and tap Add to Home Screen.</li>
              </ol>
              <button
                type="button"
                onClick={() => setShowIOSGuide(false)}
                className="mt-5 w-full min-h-[46px] rounded-[18px] bg-[#2B7FFF] px-4 py-2 text-sm font-semibold text-white hover:bg-[#1E6DF0]"
              >
                Done
              </button>
            </div>
          </div>
        )}
      </>
    );
  }

  if (onFallbackAction) {
    return (
      <button type="button" onClick={onFallbackAction} className={primaryBtnClass}>
        <Download className="h-4 w-4" aria-hidden="true" />
        {fallbackLabel}
      </button>
    );
  }

  return null;
};
