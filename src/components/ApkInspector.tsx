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
import { formatBytes, getFileKind } from '../lib/apkParser';

interface ApkInspectorProps {
  record: ReceivedApkRecord | null;
  onDownload: (record: ReceivedApkRecord) => void;
  onShare: (record: ReceivedApkRecord) => void;
  onDelete: (record: ReceivedApkRecord) => void;
  shareFeedback: string | null;
}

const SOURCE_LABELS: Record<ReceivedApkRecord['source'], string> = {
  'quick-share': 'Quick Share',
  'file-handler': 'Opened file',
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
      <section className="flex min-h-[380px] flex-col items-center justify-center rounded-[28px] border border-[#232938] bg-[#151923] p-8 text-center">
        <div className="flex h-14 w-14 items-center justify-center rounded-[20px] bg-[#162947] text-[#6EA8FF]">
          <FileArchive className="h-6 w-6" aria-hidden="true" />
        </div>
        <h2 className="mt-4 text-lg font-semibold text-[#F5F7FB]">Ready to inspect &amp; save</h2>
        <p className="mt-1.5 max-w-sm text-sm leading-relaxed text-[#9BA5B8]">
          Select a received .apk or other file from the tabs on the left to inspect, verify its
          SHA-256 checksum, save, or share offline.
        </p>
      </section>
    );
  }

  const isApk = getFileKind(record) === 'apk';
  const { manifest } = record;
  const displayTitle = isApk
    ? manifest.appLabel || record.fileName.replace(/\.apk$/i, '')
    : record.fileName;
  const badgeLabel = record.extensionBadge || (isApk ? 'APK' : 'FILE');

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
    <section className="rounded-[28px] border border-[#232938] bg-[#151923]">
      {/* File Header & Primary Actions */}
      <div className="border-b border-[#222836] p-6">
        <div className="flex items-start gap-4">
          <div
            className={`flex h-12 w-12 shrink-0 items-center justify-center rounded-[16px] text-xs font-bold ${
              isApk ? 'bg-[#162947] text-[#6EA8FF]' : 'bg-[#232038] text-[#C4B5FD]'
            }`}
          >
            {badgeLabel}
          </div>
          <div className="min-w-0 flex-1">
            <h2 className="truncate text-xl font-semibold tracking-tight text-[#F5F7FB]">
              {displayTitle}
            </h2>
            <div className="mt-1 flex flex-wrap items-center gap-x-2 gap-y-1 text-xs text-[#9BA5B8]">
              <span className="font-mono text-[#CBD5E1]">
                {isApk
                  ? manifest.packageName || record.fileName
                  : record.mimeType || 'application/octet-stream'}
              </span>
              <span aria-hidden="true">·</span>
              <span className="tabular-nums">{formatBytes(record.fileSize)}</span>
              <span aria-hidden="true">·</span>
              <span>{SOURCE_LABELS[record.source]}</span>
            </div>
          </div>
        </div>

        <div className="mt-5 flex flex-wrap items-center gap-2.5">
          <button
            type="button"
            onClick={() => onDownload(record)}
            className="inline-flex min-h-[48px] flex-1 items-center justify-center gap-2 rounded-[20px] bg-[#2B7FFF] px-5 py-2.5 text-sm font-semibold text-white transition-colors hover:bg-[#1E6DF0] sm:flex-none whitespace-nowrap shrink-0"
          >
            <Download className="h-4 w-4" aria-hidden="true" />
            {isApk ? 'Install / Save APK' : 'Download File'}
          </button>
          <button
            type="button"
            onClick={() => onShare(record)}
            className="inline-flex min-h-[48px] flex-1 items-center justify-center gap-2 rounded-[20px] bg-[#222838] px-5 py-2.5 text-sm font-semibold text-[#F5F7FB] transition-colors hover:bg-[#2B3246] sm:flex-none whitespace-nowrap shrink-0"
          >
            <Share2 className="h-4 w-4" aria-hidden="true" />
            Quick Share
          </button>
          <button
            type="button"
            onClick={() => onDelete(record)}
            className="inline-flex min-h-[48px] min-w-[48px] items-center justify-center rounded-[20px] bg-[#2A161A] text-[#FF7A85] transition-colors hover:bg-[#3A1E24]"
            aria-label={`Remove ${record.fileName}`}
          >
            <Trash2 className="h-4 w-4" aria-hidden="true" />
          </button>
        </div>

        {shareFeedback && (
          <p className="mt-3 text-xs font-medium text-[#6EA8FF]">{shareFeedback}</p>
        )}

        {isApk && record.parseError && (
          <div className="mt-4 flex items-start gap-2.5 rounded-[18px] border border-[#5C232B] bg-[#2A161A] p-3.5 text-sm text-[#FF9BA3]">
            <AlertTriangle className="mt-0.5 h-4 w-4 shrink-0 text-[#FF7A85]" aria-hidden="true" />
            <div>
              <p className="font-semibold text-[#FFD0D4]">Not a valid APK archive</p>
              <p className="mt-0.5 text-xs text-[#FF9BA3]">{record.parseError}</p>
            </div>
          </div>
        )}
      </div>

      {/* Essential Specs */}
      {isApk ? (
        <div className="grid grid-cols-3 divide-x divide-[#222836] border-b border-[#222836]">
          <div className="p-4 sm:px-6">
            <div className="text-xs text-[#9BA5B8]">Version</div>
            <div className="mt-1 truncate font-mono text-sm font-semibold text-[#F5F7FB] tabular-nums">
              {manifest.versionName || '—'}
            </div>
          </div>
          <div className="p-4 sm:px-6">
            <div className="text-xs text-[#9BA5B8]">SDK Target</div>
            <div className="mt-1 font-mono text-sm font-semibold text-[#F5F7FB] tabular-nums">
              {manifest.targetSdkVersion ? `API ${manifest.targetSdkVersion}` : '—'}
            </div>
          </div>
          <div className="p-4 sm:px-6">
            <div className="text-xs text-[#9BA5B8]">Compatibility</div>
            <div
              className={`mt-1 inline-flex items-center gap-1.5 text-sm font-semibold ${
                record.android13Status === 'compatible'
                  ? 'text-[#6EA8FF]'
                  : record.android13Status === 'blocked'
                    ? 'text-[#FF7A85]'
                    : 'text-[#FBBF24]'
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
      ) : (
        <div className="grid grid-cols-3 divide-x divide-[#222836] border-b border-[#222836]">
          <div className="p-4 sm:px-6">
            <div className="text-xs text-[#9BA5B8]">Type</div>
            <div className="mt-1 truncate font-mono text-sm font-semibold text-[#F5F7FB]">
              {badgeLabel}
            </div>
          </div>
          <div className="p-4 sm:px-6">
            <div className="text-xs text-[#9BA5B8]">Size</div>
            <div className="mt-1 font-mono text-sm font-semibold text-[#F5F7FB] tabular-nums">
              {formatBytes(record.fileSize)}
            </div>
          </div>
          <div className="p-4 sm:px-6">
            <div className="text-xs text-[#9BA5B8]">Status</div>
            <div className="mt-1 inline-flex items-center gap-1.5 text-sm font-semibold text-[#C4B5FD]">
              <CheckCircle2 className="h-3.5 w-3.5 shrink-0" aria-hidden="true" />
              <span className="truncate">Saved</span>
            </div>
          </div>
        </div>
      )}

      {/* Compatibility Notes (APKs only) */}
      {isApk && record.android13Notes.length > 0 && (
        <div className="border-b border-[#222836] px-6 py-4">
          <ul className="space-y-1 text-xs leading-relaxed text-[#9BA5B8]">
            {record.android13Notes.map((note, idx) => (
              <li key={idx}>{note}</li>
            ))}
          </ul>
        </div>
      )}

      {/* SHA-256 Checksum */}
      <div className={`${isApk ? 'border-b border-[#222836]' : ''} p-6`}>
        <div className="flex items-center justify-between gap-2">
          <span className="text-xs font-semibold text-[#F5F7FB]">SHA-256</span>
          <button
            type="button"
            onClick={() => {
              void handleCopySha();
            }}
            className="inline-flex min-h-[36px] items-center gap-1.5 rounded-[12px] bg-[#222838] px-3 py-1.5 text-xs font-medium text-[#F5F7FB] transition-colors hover:bg-[#2B3246] whitespace-nowrap shrink-0"
          >
            {copiedHash ? (
              <>
                <Check className="h-3.5 w-3.5 text-[#6EA8FF]" aria-hidden="true" />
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
        <div className="mt-2 break-all rounded-[16px] bg-[#0D1017] px-3.5 py-2.5 font-mono text-xs text-[#CBD5E1]">
          {record.sha256}
        </div>
        <div className="mt-3 flex flex-col gap-2 sm:flex-row sm:items-center">
          <input
            type="text"
            value={expectedHash}
            onChange={(e) => setExpectedHash(e.target.value)}
            placeholder="Optional: paste sender SHA-256 to verify..."
            aria-label="Compare expected SHA-256 checksum"
            className="min-h-[42px] flex-1 rounded-[16px] border border-[#232938] bg-[#0D1017] px-3.5 py-2 font-mono text-xs text-[#F5F7FB] placeholder:font-sans placeholder:text-[#6F7A90] focus:border-[#2B7FFF] focus:outline-none"
          />
          {hashMatchState !== 'idle' && (
            <span
              className={`text-xs font-semibold whitespace-nowrap ${
                hashMatchState === 'match'
                  ? 'text-[#6EA8FF]'
                  : hashMatchState === 'prefix-match'
                    ? 'text-[#9BA5B8]'
                    : 'text-[#FF7A85]'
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

      {/* Collapsible Permissions Summary (APKs only) */}
      {isApk && (
        <div className="px-6 py-4">
          <button
            type="button"
            onClick={() => setShowPermissions((prev) => !prev)}
            className="flex min-h-[40px] w-full items-center justify-between text-left text-xs font-semibold text-[#F5F7FB] hover:text-white"
          >
            <span>Requested Permissions ({manifest.permissions.length})</span>
            <span className="font-medium text-[#6EA8FF]">{showPermissions ? 'Hide' : 'Show'}</span>
          </button>

          {showPermissions && (
            <div className="mt-3">
              {manifest.permissions.length === 0 ? (
                <p className="text-xs text-[#9BA5B8]">No permissions declared.</p>
              ) : (
                <ul className="divide-y divide-[#222836]">
                  {manifest.permissions.map((perm) => (
                    <li key={perm.name} className="py-2.5">
                      <div className="flex flex-wrap items-center justify-between gap-2">
                        <span className="font-mono text-xs text-[#CBD5E1]">{perm.shortName}</span>
                        {perm.risk === 'elevated' && (
                          <span className="inline-flex items-center gap-1 text-xs font-medium text-[#FBBF24]">
                            <ShieldAlert className="h-3.5 w-3.5" aria-hidden="true" />
                            Elevated
                          </span>
                        )}
                      </div>
                      <p className="mt-0.5 text-xs text-[#9BA5B8]">{perm.note}</p>
                    </li>
                  ))}
                </ul>
              )}
            </div>
          )}
        </div>
      )}
    </section>
  );
};
