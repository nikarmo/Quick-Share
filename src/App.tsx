import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  ArrowLeftRight,
  Download,
  FolderOpen,
  PackageCheck,
  Search,
  Share2,
  Upload,
} from 'lucide-react';
import type { ApkIntakeSource, ReceivedApkRecord } from './types/apk';
import { createTestSampleApk, formatBytes, getFileKind, parseApkBuffer } from './lib/apkParser';
import {
  clearVault,
  deleteApkFromVault,
  drainPendingShareFiles,
  getApkBlobFromVault,
  listVaultRecords,
  saveApkToVault,
} from './lib/apkVault';
import { ApkInspector } from './components/ApkInspector';
import { PWAInstallButton } from './components/PWAInstallButton';
import { OfflineIndicator } from './components/OfflineIndicator';

interface LaunchQueueFileHandle {
  getFile: () => Promise<File>;
}

interface LaunchParams {
  files?: LaunchQueueFileHandle[];
}

interface WindowWithLaunchQueue extends Window {
  launchQueue?: {
    setConsumer: (consumer: (params: LaunchParams) => void) => void;
  };
  showDirectoryPicker?: () => Promise<FileSystemDirectoryHandle>;
}

interface FileSystemDirectoryHandle {
  values: () => AsyncIterable<FileSystemHandleLike>;
}

interface FileSystemHandleLike {
  kind: 'file' | 'directory';
  name: string;
  getFile?: () => Promise<File>;
}

type QuickShareMode = 'receive' | 'send';
type FileCategoryTab = 'apk' | 'other';

function formatRelativeTime(timestamp: number): string {
  const diffSec = Math.max(0, Math.floor((Date.now() - timestamp) / 1000));
  if (diffSec < 60) return 'Just now';
  const diffMin = Math.floor(diffSec / 60);
  if (diffMin < 60) return `${diffMin}m ago`;
  const diffHr = Math.floor(diffMin / 60);
  if (diffHr < 24) return `${diffHr}h ago`;
  return new Date(timestamp).toLocaleDateString();
}

export default function App() {
  const [mode, setMode] = useState<QuickShareMode>('receive');
  const [fileTab, setFileTab] = useState<FileCategoryTab>('apk');
  const [records, setRecords] = useState<ReceivedApkRecord[]>([]);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [loadingVault, setLoadingVault] = useState(true);
  const [ingesting, setIngesting] = useState(false);
  const [isDragging, setIsDragging] = useState(false);
  const [searchQuery, setSearchQuery] = useState('');
  const [intakeNotice, setIntakeNotice] = useState<string | null>(null);
  const [shareFeedback, setShareFeedback] = useState<string | null>(null);
  const [confirmClear, setConfirmClear] = useState(false);
  const [downloadUrl, setDownloadUrl] = useState('');

  const fileInputRef = useRef<HTMLInputElement>(null);
  const folderInputRef = useRef<HTMLInputElement>(null);

  const ingestFiles = useCallback(async (files: File[], source: ApkIntakeSource) => {
    if (files.length === 0) return;
    setIngesting(true);
    setIntakeNotice(null);
    setShareFeedback(null);

    try {
      const parsedRecords: ReceivedApkRecord[] = [];
      for (const file of files) {
        const buffer = await file.arrayBuffer();
        const parsed = await parseApkBuffer(buffer, {
          fileName: file.name,
          mimeType: file.type,
          lastModified: file.lastModified,
          source,
        });
        await saveApkToVault(parsed, buffer);
        parsedRecords.push(parsed);
      }

      const refreshed = await listVaultRecords();
      setRecords(refreshed);
      if (parsedRecords.length > 0) {
        const first = parsedRecords[0];
        setFileTab(getFileKind(first));
        setSelectedId(first.id);
        setIntakeNotice(
          parsedRecords.length === 1
            ? `Received ${first.fileName}.`
            : `Received ${parsedRecords.length} files.`
        );
      }
    } catch {
      setIntakeNotice('Could not read the selected file. Please try again.');
    } finally {
      setIngesting(false);
    }
  }, []);

  useEffect(() => {
    let cancelled = false;

    async function bootstrap() {
      try {
        const pendingShared = await drainPendingShareFiles();
        if (pendingShared.length > 0) {
          let firstKind: FileCategoryTab = 'apk';
          for (const item of pendingShared) {
            const parsed = await parseApkBuffer(item.data, {
              fileName: item.name,
              lastModified: item.lastModified,
              receivedAt: item.receivedAt,
              source: 'quick-share',
            });
            firstKind = getFileKind(parsed);
            await saveApkToVault(parsed, item.data);
          }
          if (!cancelled) {
            setFileTab(firstKind);
            setIntakeNotice(
              pendingShared.length === 1
                ? `Received ${pendingShared[0].name} via Quick Share.`
                : `Received ${pendingShared.length} files via Quick Share.`
            );
          }
          const url = new URL(window.location.href);
          if (url.searchParams.has('shared')) {
            url.searchParams.delete('shared');
            window.history.replaceState({}, '', url.pathname + url.search);
          }
        }

        const stored = await listVaultRecords();
        if (!cancelled) {
          setRecords(stored);
          if (stored.length > 0) {
            setSelectedId((prev) => prev ?? stored[0].id);
          }
        }
      } finally {
        if (!cancelled) {
          setLoadingVault(false);
        }
      }
    }

    void bootstrap();
    return () => {
      cancelled = true;
    };
  }, []);

  useEffect(() => {
    const win = window as WindowWithLaunchQueue;
    if (!win.launchQueue) return;

    win.launchQueue.setConsumer((params) => {
      if (!params.files || params.files.length === 0) return;
      void (async () => {
        const files: File[] = [];
        for (const handle of params.files!) {
          try {
            files.push(await handle.getFile());
          } catch {
            // Skip unreadable handles
          }
        }
        if (files.length > 0) {
          await ingestFiles(files, 'file-handler');
        }
      })();
    });
  }, [ingestFiles]);

  const handleFileInputChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    const picked = Array.from(e.target.files || []);
    if (picked.length > 0) {
      void ingestFiles(picked, 'manual-pick');
    }
    e.target.value = '';
  };

  const handleFolderInputChange = (e: React.ChangeEvent<HTMLInputElement>) => {
    const picked = Array.from(e.target.files || []);
    if (picked.length === 0) {
      setIntakeNotice('No files found in that folder.');
    } else {
      void ingestFiles(picked, 'folder-scan');
    }
    e.target.value = '';
  };

  const handleScanQuickShareFolder = async () => {
    const win = window as WindowWithLaunchQueue;
    if (win.showDirectoryPicker) {
      try {
        const dirHandle = await win.showDirectoryPicker();
        const folderFiles: File[] = [];
        for await (const entry of dirHandle.values()) {
          if (entry.kind === 'file' && entry.getFile) {
            folderFiles.push(await entry.getFile());
          }
        }
        if (folderFiles.length === 0) {
          setIntakeNotice('No files found in that folder. Try Downloads/Quick Share.');
        } else {
          await ingestFiles(folderFiles, 'folder-scan');
        }
      } catch (err) {
        if (err instanceof DOMException && err.name === 'AbortError') return;
        folderInputRef.current?.click();
      }
      return;
    }
    folderInputRef.current?.click();
  };

  const handleLoadSample = async () => {
    setIngesting(true);
    try {
      const sampleFile = await createTestSampleApk();
      await ingestFiles([sampleFile], 'sample');
    } finally {
      setIngesting(false);
    }
  };

  const handleDrop = (e: React.DragEvent<HTMLDivElement>) => {
    e.preventDefault();
    setIsDragging(false);
    const dropped = Array.from(e.dataTransfer.files || []);
    if (dropped.length > 0) {
      void ingestFiles(dropped, 'manual-pick');
    }
  };

  const handleDownloadFromUrl = async (e: React.FormEvent) => {
    e.preventDefault();
    const trimmed = downloadUrl.trim();
    if (!trimmed) return;
    const normalized = /^https?:\/\//i.test(trimmed) ? trimmed : `http://${trimmed}`;

    setIngesting(true);
    setIntakeNotice(null);
    setShareFeedback(null);
    try {
      const response = await fetch(normalized);
      if (!response.ok) {
        throw new Error(`HTTP ${response.status}`);
      }
      const buffer = await response.arrayBuffer();
      const rawName = decodeURIComponent(
        new URL(response.url || normalized).pathname.split('/').pop() || 'downloaded_file'
      );
      const parsed = await parseApkBuffer(buffer, {
        fileName: rawName,
        mimeType: response.headers.get('content-type') || undefined,
        lastModified: Date.now(),
        source: 'manual-pick',
      });
      await saveApkToVault(parsed, buffer);
      const refreshed = await listVaultRecords();
      setRecords(refreshed);
      setFileTab(getFileKind(parsed));
      setSelectedId(parsed.id);
      setDownloadUrl('');
      setIntakeNotice(`Downloaded ${parsed.fileName} from URL.`);
    } catch {
      const a = document.createElement('a');
      a.href = normalized;
      a.download = '';
      a.rel = 'noopener noreferrer';
      document.body.appendChild(a);
      a.click();
      a.remove();
      setIntakeNotice('Started direct browser download from URL.');
    } finally {
      setIngesting(false);
    }
  };

  const handleDownloadRecord = async (record: ReceivedApkRecord) => {
    setShareFeedback(null);
    const buffer = await getApkBlobFromVault(record.id);
    if (!buffer) {
      setShareFeedback('Stored file is unavailable. Re-add the file.');
      return;
    }
    const isApk = getFileKind(record) === 'apk';
    const blob = new Blob([buffer], {
      type: record.mimeType || (isApk ? 'application/vnd.android.package-archive' : 'application/octet-stream'),
    });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = record.fileName;
    document.body.appendChild(a);
    a.click();
    a.remove();
    URL.revokeObjectURL(url);
    setShareFeedback(
      isApk
        ? 'Saved to Downloads — tap the file on Android to install.'
        : 'Saved to Downloads.'
    );
  };

  const handleShareRecord = async (record: ReceivedApkRecord) => {
    setShareFeedback(null);
    const buffer = await getApkBlobFromVault(record.id);
    if (!buffer) {
      setShareFeedback('Stored file is unavailable.');
      return;
    }
    const isApk = getFileKind(record) === 'apk';
    const file = new File([buffer], record.fileName, {
      type: record.mimeType || (isApk ? 'application/vnd.android.package-archive' : 'application/octet-stream'),
    });

    if (typeof navigator.share === 'function' && navigator.canShare?.({ files: [file] })) {
      try {
        await navigator.share({
          title: record.manifest.appLabel || record.fileName,
          files: [file],
        });
        setShareFeedback('Opened Android Quick Share / Sharesheet.');
      } catch (err) {
        if (err instanceof DOMException && err.name === 'AbortError') return;
        setShareFeedback('Could not open Quick Share from this browser. Use Download instead.');
      }
    } else {
      setShareFeedback('Direct file sharing is supported in Chrome on Android. Use Download here.');
    }
  };

  const handleDeleteRecord = async (record: ReceivedApkRecord) => {
    await deleteApkFromVault(record.id);
    const refreshed = await listVaultRecords();
    setRecords(refreshed);
    setSelectedId((prev) => (prev === record.id ? refreshed[0]?.id ?? null : prev));
    setShareFeedback(null);
  };

  const handleClearVault = async () => {
    await clearVault();
    setRecords([]);
    setSelectedId(null);
    setConfirmClear(false);
    setIntakeNotice('Cleared stored files.');
  };

  const apkCount = useMemo(
    () => records.filter((r) => getFileKind(r) === 'apk').length,
    [records]
  );
  const otherCount = useMemo(
    () => records.filter((r) => getFileKind(r) === 'other').length,
    [records]
  );

  const filteredRecords = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    return records.filter((r) => {
      if (getFileKind(r) !== fileTab) return false;
      if (!q) return true;
      return (
        r.fileName.toLowerCase().includes(q) ||
        (r.manifest.packageName || '').toLowerCase().includes(q) ||
        (r.manifest.appLabel || '').toLowerCase().includes(q) ||
        (r.mimeType || '').toLowerCase().includes(q)
      );
    });
  }, [records, fileTab, searchQuery]);

  const selectedRecord = useMemo(
    () => filteredRecords.find((r) => r.id === selectedId) ?? filteredRecords[0] ?? null,
    [filteredRecords, selectedId]
  );

  return (
    <div className="min-h-screen bg-[#080A0F] pb-14 text-[#F5F7FB]">
      <input
        ref={fileInputRef}
        type="file"
        multiple
        onChange={handleFileInputChange}
        className="hidden"
      />
      <input
        ref={folderInputRef}
        type="file"
        multiple
        webkitdirectory=""
        onChange={handleFolderInputChange}
        className="hidden"
      />

      {/* Minimal One UI Top Bar */}
      <header className="border-b border-[#1A1F2C] bg-[#080A0F]/90 backdrop-blur-md">
        <div className="mx-auto flex max-w-6xl items-center justify-between gap-8 px-4 py-4 sm:px-6">
          <span className="text-lg font-bold tracking-tight text-[#F5F7FB] whitespace-nowrap shrink-0">
            QuickAPK
          </span>

          <div className="flex items-center shrink-0">
            <PWAInstallButton
              onFallbackAction={() => fileInputRef.current?.click()}
              fallbackLabel="Select Files"
            />
          </div>
        </div>
      </header>

      {/* One UI 9+ Quick Share Main Workspace */}
      <main className="mx-auto max-w-6xl px-4 py-6 sm:px-6 lg:py-8">
        <div className="flex flex-col gap-4 sm:flex-row sm:items-end sm:justify-between">
          <div>
            <h1 className="text-3xl font-bold tracking-[-0.02em] text-[#F5F7FB]">Quick Share</h1>
            <p className="mt-1 text-sm text-[#9BA5B8]">
              Receive, verify, install .apk apps, and transfer other files offline between your
              phone and car radio.
            </p>
          </div>

          {/* One UI 9+ Segmented Receive / Send Mode Switcher */}
          <div className="flex items-center gap-1 rounded-[24px] border border-[#232938] bg-[#151923] p-1.5 shrink-0">
            <button
              type="button"
              onClick={() => setMode('receive')}
              className={`min-h-[42px] rounded-[18px] px-5 py-2 text-sm font-semibold transition-colors whitespace-nowrap shrink-0 ${
                mode === 'receive'
                  ? 'bg-[#2B7FFF] text-white'
                  : 'text-[#9BA5B8] hover:text-[#F5F7FB]'
              }`}
            >
              Receive
            </button>
            <button
              type="button"
              onClick={() => setMode('send')}
              className={`min-h-[42px] rounded-[18px] px-5 py-2 text-sm font-semibold transition-colors whitespace-nowrap shrink-0 ${
                mode === 'send'
                  ? 'bg-[#2B7FFF] text-white'
                  : 'text-[#9BA5B8] hover:text-[#F5F7FB]'
              }`}
            >
              Send
            </button>
          </div>
        </div>

        {intakeNotice && (
          <div
            role="status"
            className="mt-5 flex items-center justify-between gap-4 rounded-[20px] border border-[#264675] bg-[#122038] px-5 py-3.5 text-sm text-[#DCEBFF]"
          >
            <span>{intakeNotice}</span>
            <button
              type="button"
              onClick={() => setIntakeNotice(null)}
              className="text-xs font-semibold text-[#6EA8FF] hover:underline whitespace-nowrap shrink-0"
            >
              Dismiss
            </button>
          </div>
        )}

        <div className="mt-6 grid grid-cols-1 items-start gap-6 lg:grid-cols-12">
          {/* Left Column: One UI Quick Share Hero + APKs / Other Files Tabs */}
          <div className="space-y-5 lg:col-span-5">
            <div
              onDragOver={(e) => {
                e.preventDefault();
                setIsDragging(true);
              }}
              onDragLeave={() => setIsDragging(false)}
              onDrop={handleDrop}
              className={`rounded-[28px] border p-6 transition-colors ${
                isDragging
                  ? 'border-[#2B7FFF] bg-[#14233B]'
                  : 'border-[#232938] bg-[#151923]'
              }`}
            >
              <div className="flex flex-col items-center text-center">
                <div className="relative flex h-24 w-24 items-center justify-center">
                  <span
                    aria-hidden="true"
                    className="oneui-radar-ring pointer-events-none absolute inset-0 rounded-full border-2 border-[#2B7FFF]"
                  />
                  <span
                    aria-hidden="true"
                    className="oneui-radar-ring-delayed pointer-events-none absolute inset-0 rounded-full border-2 border-[#2B7FFF]"
                  />
                  <div className="relative flex h-14 w-14 items-center justify-center rounded-full bg-[#2B7FFF] text-white shadow-lg shadow-[#2B7FFF]/30">
                    {mode === 'receive' ? (
                      <ArrowLeftRight className="h-6 w-6" aria-hidden="true" />
                    ) : (
                      <Share2 className="h-6 w-6" aria-hidden="true" />
                    )}
                  </div>
                </div>

                <h2 className="mt-3 text-lg font-semibold text-[#F5F7FB]">
                  {ingesting
                    ? 'Reading file...'
                    : mode === 'receive'
                      ? 'Car Radio · Ready to receive'
                      : 'Select files to send'}
                </h2>
                <p className="mt-1 max-w-sm text-xs leading-relaxed text-[#9BA5B8]">
                  {mode === 'receive'
                    ? 'Drop .apk apps or any other files here, scan Downloads/Quick Share, or download from a local Wi-Fi URL.'
                    : 'Pick .apk packages, music, archives, images, or documents to host and transfer offline.'}
                </p>
              </div>

              <div className="mt-5 flex flex-wrap items-center gap-2.5">
                <button
                  type="button"
                  onClick={() => fileInputRef.current?.click()}
                  disabled={ingesting}
                  className="inline-flex min-h-[48px] flex-1 items-center justify-center gap-2 rounded-[20px] bg-[#2B7FFF] px-4 py-2.5 text-sm font-semibold text-white transition-colors hover:bg-[#1E6DF0] disabled:opacity-50 whitespace-nowrap shrink-0"
                >
                  <Upload className="h-4 w-4" aria-hidden="true" />
                  Select Files
                </button>
                <button
                  type="button"
                  onClick={() => {
                    void handleScanQuickShareFolder();
                  }}
                  disabled={ingesting}
                  className="inline-flex min-h-[48px] flex-1 items-center justify-center gap-2 rounded-[20px] bg-[#222838] px-4 py-2.5 text-sm font-semibold text-[#F5F7FB] transition-colors hover:bg-[#2B3246] disabled:opacity-50 whitespace-nowrap shrink-0"
                >
                  <FolderOpen className="h-4 w-4" aria-hidden="true" />
                  Quick Share Folder
                </button>
              </div>

              <form
                onSubmit={(e) => {
                  void handleDownloadFromUrl(e);
                }}
                className="mt-5 flex items-center gap-2 border-t border-[#222836] pt-5"
              >
                <input
                  type="text"
                  inputMode="url"
                  value={downloadUrl}
                  onChange={(e) => setDownloadUrl(e.target.value)}
                  placeholder="Fallback URL: 192.168.43.1:8080/quickapk.apk"
                  aria-label="Fallback URL to download file"
                  className="min-h-[44px] min-w-0 flex-1 rounded-[18px] border border-[#232938] bg-[#0D1017] px-3.5 py-2 text-xs text-[#F5F7FB] placeholder:text-[#6F7A90] focus:border-[#2B7FFF] focus:outline-none"
                />
                <button
                  type="submit"
                  disabled={ingesting || !downloadUrl.trim()}
                  className="inline-flex min-h-[44px] items-center gap-1.5 rounded-[18px] bg-[#222838] px-4 py-2 text-xs font-semibold text-[#F5F7FB] transition-colors hover:bg-[#2B3246] disabled:opacity-50 whitespace-nowrap shrink-0"
                >
                  <Download className="h-3.5 w-3.5" aria-hidden="true" />
                  Download
                </button>
              </form>
            </div>

            {/* Saved Files Panel with Dedicated APKs | Other Files Tabs */}
            <section className="rounded-[28px] border border-[#232938] bg-[#151923]">
              <div className="border-b border-[#222836] p-4">
                <div className="flex items-center justify-between gap-3">
                  <div className="flex flex-1 items-center gap-1 rounded-[20px] border border-[#232938] bg-[#0D1017] p-1">
                    <button
                      type="button"
                      onClick={() => setFileTab('apk')}
                      className={`min-h-[40px] flex-1 rounded-[16px] px-3 py-1.5 text-xs font-semibold transition-colors whitespace-nowrap ${
                        fileTab === 'apk'
                          ? 'bg-[#2B7FFF] text-white'
                          : 'text-[#9BA5B8] hover:text-[#F5F7FB]'
                      }`}
                    >
                      APKs ({apkCount})
                    </button>
                    <button
                      type="button"
                      onClick={() => setFileTab('other')}
                      className={`min-h-[40px] flex-1 rounded-[16px] px-3 py-1.5 text-xs font-semibold transition-colors whitespace-nowrap ${
                        fileTab === 'other'
                          ? 'bg-[#2B7FFF] text-white'
                          : 'text-[#9BA5B8] hover:text-[#F5F7FB]'
                      }`}
                    >
                      Other files ({otherCount})
                    </button>
                  </div>

                  {records.length > 0 && (
                    <div className="flex items-center gap-2 text-xs shrink-0">
                      {confirmClear ? (
                        <>
                          <button
                            type="button"
                            onClick={() => {
                              void handleClearVault();
                            }}
                            className="font-semibold text-[#FF7A85] hover:underline"
                          >
                            Confirm
                          </button>
                          <button
                            type="button"
                            onClick={() => setConfirmClear(false)}
                            className="text-[#9BA5B8] hover:text-white"
                          >
                            Cancel
                          </button>
                        </>
                      ) : (
                        <button
                          type="button"
                          onClick={() => setConfirmClear(true)}
                          className="text-[#9BA5B8] hover:text-white whitespace-nowrap"
                        >
                          Clear all
                        </button>
                      )}
                    </div>
                  )}
                </div>

                {records.length > 0 && (
                  <div className="relative mt-3">
                    <Search
                      className="pointer-events-none absolute left-3.5 top-1/2 h-4 w-4 -translate-y-1/2 text-[#6F7A90]"
                      aria-hidden="true"
                    />
                    <input
                      type="search"
                      value={searchQuery}
                      onChange={(e) => setSearchQuery(e.target.value)}
                      placeholder={
                        fileTab === 'apk' ? 'Filter saved APKs...' : 'Filter other files...'
                      }
                      aria-label="Filter saved files"
                      className="min-h-[42px] w-full rounded-[16px] border border-[#232938] bg-[#0D1017] py-2 pl-10 pr-3.5 text-xs text-[#F5F7FB] placeholder:text-[#6F7A90] focus:border-[#2B7FFF] focus:outline-none"
                    />
                  </div>
                )}
              </div>

              {loadingVault ? (
                <div className="space-y-3 p-4">
                  <div className="h-14 animate-pulse rounded-[16px] bg-[#1E2433]" />
                  <div className="h-14 animate-pulse rounded-[16px] bg-[#1E2433]" />
                </div>
              ) : filteredRecords.length === 0 ? (
                <div className="px-6 py-10 text-center">
                  <PackageCheck className="mx-auto h-7 w-7 text-[#485266]" aria-hidden="true" />
                  <p className="mt-3 text-sm font-semibold text-[#F5F7FB]">
                    {fileTab === 'apk' ? 'No APKs yet' : 'No other files yet'}
                  </p>
                  <p className="mt-1 text-xs text-[#9BA5B8]">
                    {fileTab === 'apk'
                      ? 'Send an .apk over Quick Share or select one above.'
                      : 'Music (.mp3), archives (.zip), photos, PDFs, and other non-APK files appear here.'}
                  </p>
                  {fileTab === 'apk' && apkCount === 0 && (
                    <button
                      type="button"
                      onClick={() => {
                        void handleLoadSample();
                      }}
                      disabled={ingesting}
                      className="mt-4 inline-flex min-h-[40px] items-center rounded-[16px] bg-[#222838] px-4 py-2 text-xs font-semibold text-[#F5F7FB] hover:bg-[#2B3246]"
                    >
                      Test with Sample APK
                    </button>
                  )}
                </div>
              ) : (
                <ul className="divide-y divide-[#222836]">
                  {filteredRecords.map((item) => {
                    const isSelected = selectedRecord?.id === item.id;
                    const isApk = getFileKind(item) === 'apk';
                    const label = isApk
                      ? item.manifest.appLabel || item.fileName.replace(/\.apk$/i, '')
                      : item.fileName;
                    const badge = item.extensionBadge || (isApk ? 'APK' : 'FILE');
                    return (
                      <li key={item.id}>
                        <button
                          type="button"
                          onClick={() => {
                            setSelectedId(item.id);
                            setShareFeedback(null);
                          }}
                          className={`flex w-full items-center gap-3.5 px-5 py-4 text-left transition-colors ${
                            isSelected ? 'bg-[#1A263C]' : 'hover:bg-[#1A202E]'
                          }`}
                        >
                          <div
                            className={`flex h-10 w-10 shrink-0 items-center justify-center rounded-[14px] text-[11px] font-bold ${
                              isApk
                                ? 'bg-[#162947] text-[#6EA8FF]'
                                : 'bg-[#232038] text-[#C4B5FD]'
                            }`}
                          >
                            {badge}
                          </div>
                          <div className="min-w-0 flex-1">
                            <div className="flex items-center justify-between gap-3">
                              <span className="truncate text-sm font-semibold text-[#F5F7FB]">
                                {label}
                              </span>
                              <span className="text-xs text-[#6F7A90] tabular-nums whitespace-nowrap shrink-0">
                                {formatRelativeTime(item.receivedAt)}
                              </span>
                            </div>
                            <div className="mt-1 flex flex-wrap items-center gap-x-2 gap-y-0.5 text-xs text-[#9BA5B8]">
                              <span className="max-w-[175px] truncate font-mono text-[#CBD5E1]">
                                {isApk
                                  ? item.manifest.packageName || item.fileName
                                  : item.mimeType || 'File'}
                              </span>
                              <span aria-hidden="true">·</span>
                              <span className="tabular-nums">{formatBytes(item.fileSize)}</span>
                              {isApk && item.manifest.targetSdkVersion !== null && (
                                <>
                                  <span aria-hidden="true">·</span>
                                  <span
                                    className={
                                      item.android13Status === 'compatible'
                                        ? 'font-medium text-[#6EA8FF]'
                                        : item.android13Status === 'blocked'
                                          ? 'font-medium text-[#FF7A85]'
                                          : 'font-medium text-[#FBBF24]'
                                    }
                                  >
                                    API {item.manifest.targetSdkVersion}
                                  </span>
                                </>
                              )}
                            </div>
                          </div>
                        </button>
                      </li>
                    );
                  })}
                </ul>
              )}
            </section>
          </div>

          {/* Right Column: Selected File / APK Inspector */}
          <div className="lg:col-span-7">
            <ApkInspector
              record={selectedRecord}
              onDownload={(rec) => {
                void handleDownloadRecord(rec);
              }}
              onShare={(rec) => {
                void handleShareRecord(rec);
              }}
              onDelete={(rec) => {
                void handleDeleteRecord(rec);
              }}
              shareFeedback={shareFeedback}
            />
          </div>
        </div>
      </main>

      <OfflineIndicator />
    </div>
  );
}
