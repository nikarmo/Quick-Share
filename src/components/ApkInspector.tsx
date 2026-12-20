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

type InspectorSubTab = 'permissions' | 'components' | 'archive';

const SOURCE_LABELS: Record<ReceivedApkRecord['source'], string> = {
  'quick-share': 'Quick Share Target',
  'file-handler': 'Android File Handler',
  'manual-pick': 'Direct File Intake',
  'folder-scan': 'Quick Share Folder',
  sample: 'Sample Package',
};

export const ApkInspector: React.FC<ApkInspectorProps> = ({
  record,
  onDownload,
  onShare,
  onDelete,
  shareFeedback,
}) => {
  const [subTab, setSubTab] = useState<InspectorSubTab>('permissions');
  const [copiedHash, setCopiedHash] = useState(false);
  const [expectedHash, setExpectedHash] = useState('');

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
      <section className="flex min-h-[420px] flex-col items-center justify-center rounded-2xl border border-slate-200 bg-white p-8 text-center">
        <div className="flex h-12 w-12 items-center justify-center rounded-xl bg-slate-100 text-slate-500">
          <FileArchive className="h-6 w-6" aria-hidden="true" />
        </div>
        <h2 className="mt-4 text-lg font-semibold text-slate-900">No APK selected</h2>
        <p className="mt-1.5 max-w-md text-sm leading-relaxed text-slate-600">
          Select a received package from your inbox, drop an .apk file, or load the sample package
          to inspect its AndroidManifest.xml, SDK target, permissions, and SHA-256 digest.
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

  const signingSummary =
    record.hasV2OrV3SigningBlock && record.hasV1Signature
      ? 'APK Sig v2/v3 + v1 JAR'
      : record.hasV2OrV3SigningBlock
        ? 'APK Sig v2/v3 Block'
        : record.hasV1Signature
          ? 'v1 JAR Signature'
          : 'Unsigned';

  return (
    <section className="rounded-2xl border border-slate-200 bg-white">
      {/* Header & primary package actions */}
      <div className="border-b border-slate-200 p-5 sm:p-6">
        <div className="flex flex-col gap-4 sm:flex-row sm:items-start sm:justify-between">
          <div className="min-w-0">
            <h2 className="truncate text-xl font-semibold tracking-tight text-slate-900">
              {displayTitle}
            </h2>
            <div className="mt-1 flex flex-wrap items-center gap-x-2 gap-y-1 text-xs text-slate-500">
              <span className="font-mono text-slate-700">
                {manifest.packageName || 'Unknown package ID'}
              </span>
              <span aria-hidden="true">·</span>
              <span className="tabular-nums">{formatBytes(record.fileSize)}</span>
              <span aria-hidden="true">·</span>
              <span>{SOURCE_LABELS[record.source]}</span>
            </div>
          </div>

          <div className="flex flex-wrap items-center gap-2 shrink-0">
            <button
              type="button"
              onClick={() => onDownload(record)}
              className="inline-flex min-h-[44px] items-center gap-2 rounded-lg bg-emerald-700 px-4 py-2 text-sm font-medium text-white transition-colors hover:bg-emerald-800 whitespace-nowrap shrink-0"
            >
              <Download className="h-4 w-4" aria-hidden="true" />
              Save / Install
            </button>
            <button
              type="button"
              onClick={() => onShare(record)}
              className="inline-flex min-h-[44px] items-center gap-2 rounded-lg border border-slate-300 bg-white px-3.5 py-2 text-sm font-medium text-slate-700 transition-colors hover:bg-slate-50 whitespace-nowrap shrink-0"
            >
              <Share2 className="h-4 w-4" aria-hidden="true" />
              Share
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
        </div>

        {shareFeedback && (
          <p className="mt-3 text-xs font-medium text-slate-600">{shareFeedback}</p>
        )}

        {record.parseError && (
          <div className="mt-4 flex items-start gap-2.5 rounded-xl border border-red-200 bg-red-50 p-3.5 text-sm text-red-800">
            <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-red-700" aria-hidden="true" />
            <div>
              <p className="font-medium">Invalid APK Archive</p>
              <p className="mt-0.5 text-xs text-red-700">{record.parseError}</p>
            </div>
          </div>
        )}
      </div>

      {/* Structured Key-Value Metadata Grid */}
      <div className="grid grid-cols-2 divide-y divide-slate-100 border-b border-slate-200 sm:grid-cols-4 sm:divide-x sm:divide-y-0">
        <div className="p-4 sm:px-5">
          <div className="text-xs text-slate-500">Version</div>
          <div className="mt-1 font-mono text-sm font-medium text-slate-900 tabular-nums">
            {manifest.versionName || '—'}
            {manifest.versionCode !== null && (
              <span className="ml-1.5 text-xs font-normal text-slate-500">
                ({manifest.versionCode})
              </span>
            )}
          </div>
        </div>
        <div className="p-4 sm:px-5">
          <div className="text-xs text-slate-500">Android SDK</div>
          <div className="mt-1 font-mono text-sm font-medium text-slate-900 tabular-nums">
            Min {manifest.minSdkVersion ?? '—'} / Target {manifest.targetSdkVersion ?? '—'}
          </div>
        </div>
        <div className="p-4 sm:px-5">
          <div className="text-xs text-slate-500">Signing</div>
          <div className="mt-1 text-sm font-medium text-slate-900">{signingSummary}</div>
        </div>
        <div className="p-4 sm:px-5">
          <div className="text-xs text-slate-500">ABIs / DEX</div>
          <div className="mt-1 font-mono text-sm font-medium text-slate-900 tabular-nums">
            {record.abis.length > 0 ? record.abis.join(', ') : 'Universal'} · {record.dexCount} DEX
          </div>
        </div>
      </div>

      {/* Android 13+ Compatibility Assessment */}
      <div className="border-b border-slate-200 p-5 sm:px-6">
        <div className="flex items-center justify-between gap-4">
          <h3 className="text-sm font-semibold text-slate-900">Android 13+ Compatibility</h3>
          <span
            className={`inline-flex items-center gap-1.5 text-xs font-medium ${
              record.android13Status === 'compatible'
                ? 'text-emerald-700'
                : record.android13Status === 'blocked'
                  ? 'text-red-700'
                  : record.android13Status === 'legacy-target'
                    ? 'text-amber-700'
                    : 'text-slate-600'
            }`}
          >
            {record.android13Status === 'compatible' ? (
              <CheckCircle2 className="h-3.5 w-3.5" aria-hidden="true" />
            ) : (
              <AlertTriangle className="h-3.5 w-3.5" aria-hidden="true" />
            )}
            {record.android13Status === 'compatible'
              ? 'Android 13+ Ready'
              : record.android13Status === 'blocked'
                ? 'Blocked on Newer Android'
                : record.android13Status === 'legacy-target'
                  ? 'Check Before Install'
                  : 'Unverified Target'}
          </span>
        </div>
        <ul className="mt-2.5 space-y-1.5 text-sm text-slate-600">
          {record.android13Notes.map((note, idx) => (
            <li key={idx} className="leading-relaxed">
              {note}
            </li>
          ))}
        </ul>
      </div>

      {/* SHA-256 Digest + Checksum Comparison */}
      <div className="border-b border-slate-200 p-5 sm:px-6">
        <div className="flex items-center justify-between gap-2">
          <span className="text-sm font-semibold text-slate-900">SHA-256 Checksum</span>
          <button
            type="button"
            onClick={() => {
              void handleCopySha();
            }}
            className="inline-flex min-h-[36px] items-center gap-1.5 rounded-md px-2.5 py-1 text-xs font-medium text-slate-700 hover:bg-slate-100 whitespace-nowrap shrink-0"
          >
            {copiedHash ? (
              <>
                <Check className="h-3.5 w-3.5 text-emerald-700" aria-hidden="true" />
                Copied
              </>
            ) : (
              <>
                <Copy className="h-3.5 w-3.5" aria-hidden="true" />
                Copy digest
              </>
            )}
          </button>
        </div>
        <div className="mt-2 break-all rounded-lg bg-slate-50 px-3 py-2.5 font-mono text-xs text-slate-800">
          {record.sha256}
        </div>
        <div className="mt-3 flex flex-col gap-2 sm:flex-row sm:items-center">
          <input
            type="text"
            value={expectedHash}
            onChange={(e) => setExpectedHash(e.target.value)}
            placeholder="Paste sender SHA-256 to verify file integrity..."
            aria-label="Compare expected SHA-256 checksum"
            className="min-h-[40px] flex-1 rounded-lg border border-slate-200 bg-white px-3 py-2 font-mono text-xs text-slate-900 placeholder:font-sans placeholder:text-slate-400 focus:border-emerald-700 focus:outline-none"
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
                ? 'Exact SHA-256 match'
                : hashMatchState === 'prefix-match'
                  ? 'Prefix matches so far'
                  : 'Checksum mismatch'}
            </span>
          )}
        </div>
      </div>

      {/* Detail Sub-tabs */}
      <div className="p-5 sm:px-6">
        <div
          role="tablist"
          aria-label="Package detail sections"
          className="inline-flex items-center gap-1 rounded-lg bg-slate-100 p-1"
        >
          <button
            type="button"
            role="tab"
            aria-selected={subTab === 'permissions'}
            onClick={() => setSubTab('permissions')}
            className={`min-h-[36px] rounded-md px-3 py-1.5 text-xs font-medium transition-colors whitespace-nowrap shrink-0 ${
              subTab === 'permissions'
                ? 'bg-white text-slate-900 shadow-xs'
                : 'text-slate-600 hover:text-slate-900'
            }`}
          >
            Permissions ({manifest.permissions.length})
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={subTab === 'components'}
            onClick={() => setSubTab('components')}
            className={`min-h-[36px] rounded-md px-3 py-1.5 text-xs font-medium transition-colors whitespace-nowrap shrink-0 ${
              subTab === 'components'
                ? 'bg-white text-slate-900 shadow-xs'
                : 'text-slate-600 hover:text-slate-900'
            }`}
          >
            Components (
            {manifest.activities.length + manifest.services.length + manifest.receivers.length})
          </button>
          <button
            type="button"
            role="tab"
            aria-selected={subTab === 'archive'}
            onClick={() => setSubTab('archive')}
            className={`min-h-[36px] rounded-md px-3 py-1.5 text-xs font-medium transition-colors whitespace-nowrap shrink-0 ${
              subTab === 'archive'
                ? 'bg-white text-slate-900 shadow-xs'
                : 'text-slate-600 hover:text-slate-900'
            }`}
          >
            Archive ({record.totalEntries})
          </button>
        </div>

        <div className="mt-4">
          {subTab === 'permissions' && (
            <div>
              {manifest.permissions.length === 0 ? (
                <p className="py-4 text-sm text-slate-500">
                  No requested permissions declared in AndroidManifest.xml.
                </p>
              ) : (
                <ul className="divide-y divide-slate-100">
                  {manifest.permissions.map((perm) => (
                    <li key={perm.name} className="py-3">
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <span className="font-mono text-xs font-medium text-slate-900">
                          {perm.name}
                        </span>
                        {perm.risk === 'elevated' && (
                          <span className="inline-flex items-center gap-1 text-xs font-medium text-amber-700">
                            <ShieldAlert className="h-3.5 w-3.5" aria-hidden="true" />
                            Elevated privilege
                          </span>
                        )}
                        {perm.risk === 'android13' && (
                          <span className="text-xs font-medium text-emerald-700">
                            Android 13 runtime rule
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

          {subTab === 'components' && (
            <div className="space-y-4 text-xs">
              <div>
                <h4 className="font-semibold text-slate-900">
                  Activities ({manifest.activities.length})
                </h4>
                {manifest.activities.length === 0 ? (
                  <p className="mt-1 text-slate-500">None parsed.</p>
                ) : (
                  <ul className="mt-1.5 space-y-1 font-mono text-slate-700">
                    {manifest.activities.map((a) => (
                      <li key={a} className="truncate">
                        {a}
                      </li>
                    ))}
                  </ul>
                )}
              </div>
              {manifest.services.length > 0 && (
                <div>
                  <h4 className="font-semibold text-slate-900">
                    Services ({manifest.services.length})
                  </h4>
                  <ul className="mt-1.5 space-y-1 font-mono text-slate-700">
                    {manifest.services.map((s) => (
                      <li key={s} className="truncate">
                        {s}
                      </li>
                    ))}
                  </ul>
                </div>
              )}
              {manifest.receivers.length > 0 && (
                <div>
                  <h4 className="font-semibold text-slate-900">
                    Broadcast Receivers ({manifest.receivers.length})
                  </h4>
                  <ul className="mt-1.5 space-y-1 font-mono text-slate-700">
                    {manifest.receivers.map((r) => (
                      <li key={r} className="truncate">
                        {r}
                      </li>
                    ))}
                  </ul>
                </div>
              )}
            </div>
          )}

          {subTab === 'archive' && (
            <div className="overflow-x-auto">
              <table className="w-full text-left text-xs">
                <thead>
                  <tr className="border-b border-slate-200 text-slate-500">
                    <th className="py-2 pr-4 font-medium">Entry path</th>
                    <th className="py-2 text-right font-medium">Size</th>
                  </tr>
                </thead>
                <tbody className="divide-y divide-slate-100">
                  {record.topEntries.map((entry) => (
                    <tr key={entry.path}>
                      <td className="max-w-[320px] truncate py-2 pr-4 font-mono text-slate-800">
                        {entry.path}
                      </td>
                      <td className="py-2 text-right font-mono text-slate-600 tabular-nums whitespace-nowrap">
                        {formatBytes(entry.uncompressedSize)}
                      </td>
                    </tr>
                  ))}
                </tbody>
              </table>
              {record.totalEntries > record.topEntries.length && (
                <p className="mt-2 text-xs text-slate-500">
                  Showing largest {record.topEntries.length} of {record.totalEntries} archive entries.
                </p>
              )}
            </div>
          )}
        </div>
      </div>
    </section>
  );
};
