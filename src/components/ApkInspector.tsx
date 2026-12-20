import React, { useMemo, useState } from 'react';
import {
  AlertTriangle,
  Check,
  CheckCircle2,
  Copy,
  Download,
  FileArchive,
  Share2,
  ShieldAlert,
  Trash2,
} from 'lucide-react';
import type { ReceivedApkRecord } from '../types/apk';
import { formatBytes } from '../lib/apkParser';

interface ApkInspectorProps {
  record: ReceivedApkRecord | null;
  onDownload: (record: ReceivedApkRecord) => void;
  onShare: (record: ReceivedApkRecord) => void;
  onDelete: (record: ReceivedApkRecord) => void;
  shareFeedback: string | null;
}

const SOURCE_LABELS: Record<ReceivedApkRecord['source'], string> = {
  'quick-share': 'Quick Share',
  'file-handler': 'Opened .apk',
  'manual-pick': 'Selected file',
  'folder-scan': 'Quick Share folder',
  sample: 'Sample APK',
};

export const ApkInspector: React.FC<ApkInspectorProps> = ({
  record,
  onDownload,
  onShare,
  onDelete,
  shareFeedback,
}) => {
  const [copiedHash, setCopiedHash] = useState(false);
  const [expectedHash, setExpectedHash] = useState('');
  const [showPermissions, setShowPermissions] = useState(false);

  const hashMatchState = useMemo(() => {
    if (!record) return 'idle';
    const normalized = expectedHash.trim().toLowerCase().replace(/\s+/g, '');
    if (!normalized) return 'idle';
    if (normalized === record.sha256.toLowerCase()) return 'match';
    if (normalized.length >= 8 && record.sha256.toLowerCase().startsWith(normalized)) {
      return 'prefix-match';
    }
    return 'mismatch';
  }, [expectedHash, record]);

  if (!record) {
    return (
      <section className="flex min-h-[340px] flex-col items-center justify-center rounded-2xl border border-slate-200 bg-white p-8 text-center">
        <div className="flex h-12 w-12 items-center justify-center rounded-xl bg-slate-100 text-slate-500">
          <FileArchive className="h-6 w-6" aria-hidden="true" />
        </div>
        <h2 className="mt-4 text-base font-semibold text-slate-900">Ready to receive APKs</h2>
        <p className="mt-1.5 max-w-sm text-sm leading-relaxed text-slate-600">
          Share an .apk via Quick Share or pick one from your device to save, verify its checksum,
          install, or send it to another phone offline.
        </p>
      </section>
    );
  }

  const { manifest } = record;
  const displayTitle = manifest.appLabel || record.fileName.replace(/\.apk$/i, '');

  const handleCopySha = async () => {
    try {
      await navigator.clipboard.writeText(record.sha256);
      setCopiedHash(true);
      window.setTimeout(() => setCopiedHash(false), 1800);
    } catch {
      setCopiedHash(false);
    }
  };

  return (
    <section className="rounded-2xl border border-slate-200 bg-white">
      {/* Package Header & Primary Actions */}
      <div className="border-b border-slate-200 p-5 sm:p-6">
        <div className="min-w-0">
          <h2 className="truncate text-xl font-semibold tracking-tight text-slate-900">
            {displayTitle}
          </h2>
          <div className="mt-1 flex flex-wrap items-center gap-x-2 gap-y-1 text-xs text-slate-500">
            <span className="font-mono text-slate-700">
              {manifest.packageName || record.fileName}
            </span>
            <span aria-hidden="true">·</span>
            <span className="tabular-nums">{formatBytes(record.fileSize)}</span>
            <span aria-hidden="true">·</span>
            <span>{SOURCE_LABELS[record.source]}</span>
          </div>
        </div>

        <div className="mt-4 flex flex-wrap items-center gap-2.5">
          <button
            type="button"
            onClick={() => onDownload(record)}
            className="inline-flex min-h-[44px] flex-1 items-center justify-center gap-2 rounded-lg bg-emerald-700 px-4 py-2 text-sm font-medium text-white transition-colors hover:bg-emerald-800 sm:flex-none whitespace-nowrap shrink-0"
          >
            <Download className="h-4 w-4" aria-hidden="true" />
            Save / Install APK
          </button>
          <button
            type="button"
            onClick={() => onShare(record)}
            className="inline-flex min-h-[44px] flex-1 items-center justify-center gap-2 rounded-lg border border-slate-300 bg-white px-4 py-2 text-sm font-medium text-slate-800 transition-colors hover:bg-slate-50 sm:flex-none whitespace-nowrap shrink-0"
          >
            <Share2 className="h-4 w-4" aria-hidden="true" />
            Quick Share
          </button>
          <button
            type="button"
            onClick={() => onDelete(record)}
            className="inline-flex min-h-[44px] min-w-[44px] items-center justify-center rounded-lg border border-slate-200 bg-white text-slate-500 transition-colors hover:border-red-200 hover:bg-red-50 hover:text-red-700"
            aria-label={`Remove ${record.fileName}`}
          >
            <Trash2 className="h-4 w-4" aria-hidden="true" />
          </button>
        </div>

        {shareFeedback && (
          <p className="mt-3 text-xs font-medium text-slate-600">{shareFeedback}</p>
        )}

        {record.parseError && (
          <div className="mt-4 flex items-start gap-2.5 rounded-xl border border-red-200 bg-red-50 p-3.5 text-sm text-red-800">
            <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-red-700" aria-hidden="true" />
            <div>
              <p className="font-medium">Not a valid APK archive</p>
              <p className="mt-0.5 text-xs text-red-700">{record.parseError}</p>
            </div>
          </div>
        )}
      </div>

      {/* Essential Specs */}
      <div className="grid grid-cols-3 divide-x divide-slate-100 border-b border-slate-200">
        <div className="p-4 sm:px-5">
          <div className="text-xs text-slate-500">Version</div>
          <div className="mt-1 truncate font-mono text-sm font-medium text-slate-900 tabular-nums">
            {manifest.versionName || '—'}
          </div>
        </div>
        <div className="p-4 sm:px-5">
          <div className="text-xs text-slate-500">SDK Target</div>
          <div className="mt-1 font-mono text-sm font-medium text-slate-900 tabular-nums">
            {manifest.targetSdkVersion ? `API ${manifest.targetSdkVersion}` : '—'}
          </div>
        </div>
        <div className="p-4 sm:px-5">
          <div className="text-xs text-slate-500">Android 13+</div>
          <div
            className={`mt-1 inline-flex items-center gap-1 text-sm font-medium ${
              record.android13Status === 'compatible'
                ? 'text-emerald-700'
                : record.android13Status === 'blocked'
                  ? 'text-red-700'
                  : 'text-amber-700'
            }`}
          >
            {record.android13Status === 'compatible' ? (
              <CheckCircle2 className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
            ) : (
              <AlertTriangle className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
            )}
            <span className="truncate">
              {record.android13Status === 'compatible'
                ? 'Ready'
                : record.android13Status === 'blocked'
                  ? 'Blocked'
                  : 'Check'}
            </span>
          </div>
        </div>
      </div>

      {/* Compatibility Notes */}
      {record.android13Notes.length > 0 && (
        <div className="border-b border-slate-200 px-5 py-4 sm:px-6">
          <ul className="space-y-1 text-xs leading-relaxed text-slate-600">
            {record.android13Notes.map((note, idx) => (
              <li key={idx}>{note}</li>
            ))}
          </ul>
        </div>
      )}

      {/* SHA-256 Checksum */}
      <div className="border-b border-slate-200 p-5 sm:px-6">
        <div className="flex items-center justify-between gap-2">
          <span className="text-xs font-semibold text-slate-900">SHA-256</span>
          <button
            type="button"
            onClick={() => {
              void handleCopySha();
            }}
            className="inline-flex min-h-[34px] items-center gap-1.5 rounded-md px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-100 whitespace-nowrap shrink-0"
          >
            {copiedHash ? (
              <>
                <Check className="h-3.5 w-3.5 text-emerald-700" aria-hidden="true" />
                Copied
              </>
            ) : (
              <>
                <Copy className="h-3.5 w-3.5" aria-hidden="true" />
                Copy
              </>
            )}
          </button>
        </div>
        <div className="mt-1.5 break-all rounded-lg bg-slate-50 px-3 py-2 font-mono text-xs text-slate-800">
          {record.sha256}
        </div>
        <div className="mt-2.5 flex flex-col gap-2 sm:flex-row sm:items-center">
          <input
            type="text"
            value={expectedHash}
            onChange={(e) => setExpectedHash(e.target.value)}
            placeholder="Optional: paste sender SHA-256 to verify..."
            aria-label="Compare expected SHA-256 checksum"
            className="min-h-[38px] flex-1 rounded-lg border border-slate-200 bg-white px-3 py-1.5 font-mono text-xs text-slate-900 placeholder:font-sans placeholder:text-slate-400 focus:border-emerald-700 focus:outline-none"
          />
          {hashMatchState !== 'idle' && (
            <span
              className={`text-xs font-medium whitespace-nowrap ${
                hashMatchState === 'match'
                  ? 'text-emerald-700'
                  : hashMatchState === 'prefix-match'
                    ? 'text-slate-600'
                    : 'text-red-700'
              }`}
            >
              {hashMatchState === 'match'
                ? 'Exact match'
                : hashMatchState === 'prefix-match'
                  ? 'Prefix matches'
                  : 'Mismatch'}
            </span>
          )}
        </div>
      </div>

      {/* Collapsible Permissions Summary */}
      <div className="px-5 py-4 sm:px-6">
        <button
          type="button"
          onClick={() => setShowPermissions((prev) => !prev)}
          className="flex min-h-[36px] w-full items-center justify-between text-left text-xs font-semibold text-slate-800 hover:text-slate-950"
        >
          <span>Requested Permissions ({manifest.permissions.length})</span>
          <span className="font-normal text-slate-500">{showPermissions ? 'Hide' : 'Show'}</span>
        </button>

        {showPermissions && (
          <div className="mt-3">
            {manifest.permissions.length === 0 ? (
              <p className="text-xs text-slate-500">No permissions declared.</p>
            ) : (
              <ul className="divide-y divide-slate-100">
                {manifest.permissions.map((perm) => (
                  <li key={perm.name} className="py-2">
                    <div className="flex flex-wrap items-center justify-between gap-2">
                      <span className="font-mono text-xs text-slate-800">{perm.shortName}</span>
                      {perm.risk === 'elevated' && (
                        <span className="inline-flex items-center gap-1 text-xs font-medium text-amber-700">
                          <ShieldAlert className="h-3.5 w-3.5" aria-hidden="true" />
                          Elevated
                        </span>
                      )}
                    </div>
                    <p className="mt-0.5 text-xs text-slate-500">{perm.note}</p>
                  </li>
                ))}
              </ul>
            )}
          </div>
        )}
      </div>
    </section>
  );
};
