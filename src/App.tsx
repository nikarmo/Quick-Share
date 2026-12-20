import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { Download, FolderOpen, PackageCheck, Search, Share2, Upload } from 'lucide-react';
import type { ApkIntakeSource, ReceivedApkRecord } from './types/apk';
import { createTestSampleApk, formatBytes, parseApkBuffer } from './lib/apkParser';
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
          lastModified: file.lastModified,
          source,
        });
        await saveApkToVault(parsed, buffer);
        parsedRecords.push(parsed);
      }

      const refreshed = await listVaultRecords();
      setRecords(refreshed);
      if (parsedRecords.length > 0) {
        setSelectedId(parsedRecords[0].id);
        setIntakeNotice(
          parsedRecords.length === 1
            ? `Received ${parsedRecords[0].fileName}.`
            : `Received ${parsedRecords.length} APK files.`
        );
      }
    } catch {
      setIntakeNotice('Could not read the selected file. Please try again.');
    } finally {
      setIngesting(false);
    }
  }, []);

  // Load stored APKs + drain any incoming Quick Share Web Share Target files
  useEffect(() => {
    let cancelled = false;

    async function bootstrap() {
      try {
        const pendingShared = await drainPendingShareFiles();
        if (pendingShared.length > 0) {
          for (const item of pendingShared) {
            const parsed = await parseApkBuffer(item.data, {
              fileName: item.name,
              lastModified: item.lastModified,
              receivedAt: item.receivedAt,
              source: 'quick-share',
            });
            await saveApkToVault(parsed, item.data);
          }
          if (!cancelled) {
            setIntakeNotice(
              pendingShared.length === 1
                ? `Received ${pendingShared[0].name} via Quick Share.`
                : `Received ${pendingShared.length} APK files via Quick Share.`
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

  // File Handling API (launchQueue) when opening an .apk directly with the installed PWA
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
    const picked = Array.from(e.target.files || []).filter((f) =>
      f.name.toLowerCase().endsWith('.apk')
    );
    if (picked.length === 0) {
      setIntakeNotice('No .apk files found in that folder.');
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
        const apkFiles: File[] = [];
        for await (const entry of dirHandle.values()) {
          if (entry.kind === 'file' && entry.name.toLowerCase().endsWith('.apk') && entry.getFile) {
            apkFiles.push(await entry.getFile());
          }
        }
        if (apkFiles.length === 0) {
          setIntakeNotice('No .apk files found in that folder. Try Downloads/Quick Share.');
        } else {
          await ingestFiles(apkFiles, 'folder-scan');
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
        new URL(response.url || normalized).pathname.split('/').pop() || 'downloaded.apk'
      );
      const fileName = rawName.toLowerCase().endsWith('.apk') ? rawName : `${rawName}.apk`;
      const parsed = await parseApkBuffer(buffer, {
        fileName,
        lastModified: Date.now(),
        source: 'manual-pick',
      });
      await saveApkToVault(parsed, buffer);
      const refreshed = await listVaultRecords();
      setRecords(refreshed);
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

  const handleDownloadApk = async (record: ReceivedApkRecord) => {
    setShareFeedback(null);
    const buffer = await getApkBlobFromVault(record.id);
    if (!buffer) {
      setShareFeedback('Stored APK file is unavailable. Re-add the file.');
      return;
    }
    const blob = new Blob([buffer], { type: 'application/vnd.android.package-archive' });
    const url = URL.createObjectURL(blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = record.fileName.toLowerCase().endsWith('.apk')
      ? record.fileName
      : `${record.fileName}.apk`;
    document.body.appendChild(a);
    a.click();
    a.remove();
    URL.revokeObjectURL(url);
    setShareFeedback('Saved to Downloads — tap the notification or file on Android to install.');
  };

  const handleShareApk = async (record: ReceivedApkRecord) => {
    setShareFeedback(null);
    const buffer = await getApkBlobFromVault(record.id);
    if (!buffer) {
      setShareFeedback('Stored APK file is unavailable.');
      return;
    }
    const file = new File([buffer], record.fileName, {
      type: 'application/vnd.android.package-archive',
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
        setShareFeedback('Could not open Quick Share from this browser. Use Save / Install instead.');
      }
    } else {
      setShareFeedback('Direct file sharing is supported in Chrome on Android. Use Save / Install here.');
    }
  };

  const handleDeleteApk = async (record: ReceivedApkRecord) => {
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
    setIntakeNotice('Cleared received APKs.');
  };

  const filteredRecords = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    if (!q) return records;
    return records.filter(
      (r) =>
        r.fileName.toLowerCase().includes(q) ||
        (r.manifest.packageName || '').toLowerCase().includes(q) ||
        (r.manifest.appLabel || '').toLowerCase().includes(q)
    );
  }, [records, searchQuery]);

  const selectedRecord = useMemo(
    () => records.find((r) => r.id === selectedId) ?? filteredRecords[0] ?? null,
    [records, selectedId, filteredRecords]
  );

  return (
    <div className="min-h-screen bg-[#F7F8FA] pb-12 text-slate-900">
      <input
        ref={fileInputRef}
        type="file"
        accept=".apk,application/vnd.android.package-archive"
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

      {/* Minimal Top Bar */}
      <header className="border-b border-slate-200 bg-white">
        <div className="mx-auto flex max-w-6xl items-center justify-between gap-8 px-4 py-3.5 sm:px-6">
          <span className="text-lg font-bold tracking-tight text-slate-900 whitespace-nowrap shrink-0">
            QuickAPK
          </span>

          <div className="flex items-center shrink-0">
            <PWAInstallButton
              onFallbackAction={() => fileInputRef.current?.click()}
              fallbackLabel="Receive APK"
            />
          </div>
        </div>
      </header>

      {/* Focused Single-Screen Quick Share APK Workspace */}
      <main className="mx-auto max-w-6xl px-4 py-6 sm:px-6 lg:py-8">
        <div className="flex flex-col gap-2 sm:flex-row sm:items-end sm:justify-between">
          <div>
            <h1 className="text-2xl font-semibold tracking-tight text-slate-900">
              Quick Share APK Receiver
            </h1>
            <p className="mt-1 text-sm text-slate-600">
              Receive, save, install, and re-share .apk files over Quick Share on Android 13+ — works
              completely offline.
            </p>
          </div>

          {records.length > 0 && (
            <div className="flex items-center gap-3 text-xs text-slate-500 tabular-nums shrink-0">
              <span>{records.length} stored locally</span>
              <span aria-hidden="true">·</span>
              {confirmClear ? (
                <span className="inline-flex items-center gap-2">
                  <button
                    type="button"
                    onClick={() => {
                      void handleClearVault();
                    }}
                    className="font-medium text-red-700 hover:underline"
                  >
                    Confirm clear
                  </button>
                  <button
                    type="button"
                    onClick={() => setConfirmClear(false)}
                    className="text-slate-600 hover:underline"
                  >
                    Cancel
                  </button>
                </span>
              ) : (
                <button
                  type="button"
                  onClick={() => setConfirmClear(true)}
                  className="text-slate-600 hover:text-slate-900 hover:underline"
                >
                  Clear all
                </button>
              )}
            </div>
          )}
        </div>

        {intakeNotice && (
          <div
            role="status"
            className="mt-5 flex items-center justify-between gap-4 rounded-xl border border-emerald-200 bg-emerald-50 px-4 py-3 text-sm text-emerald-900"
          >
            <span>{intakeNotice}</span>
            <button
              type="button"
              onClick={() => setIntakeNotice(null)}
              className="text-xs font-medium text-emerald-800 hover:underline whitespace-nowrap shrink-0"
            >
              Dismiss
            </button>
          </div>
        )}

        <div className="mt-6 grid grid-cols-1 items-start gap-6 lg:grid-cols-12">
          {/* Left Column: Receive Dropzone + Received APKs List */}
          <div className="space-y-5 lg:col-span-5">
            <div
              onDragOver={(e) => {
                e.preventDefault();
                setIsDragging(true);
              }}
              onDragLeave={() => setIsDragging(false)}
              onDrop={handleDrop}
              className={`rounded-2xl border bg-white p-5 transition-colors ${
                isDragging
                  ? 'border-emerald-700 bg-emerald-50/40'
                  : 'border-dashed border-slate-300'
              }`}
            >
              <div className="flex items-start gap-3.5">
                <div className="flex h-10 w-10 shrink-0 items-center justify-center rounded-xl bg-emerald-50 text-emerald-700">
                  <Share2 className="h-5 w-5" aria-hidden="true" />
                </div>
                <div className="min-w-0 flex-1">
                  <h2 className="text-sm font-semibold text-slate-900">
                    {ingesting ? 'Reading .apk file...' : 'Receive .apk Files'}
                  </h2>
                  <p className="mt-1 text-xs leading-relaxed text-slate-600">
                    Share directly to QuickAPK from Android, pick files from{' '}
                    <span className="font-mono text-slate-800">Downloads/Quick Share</span>, or drop
                    .apk packages here.
                  </p>
                </div>
              </div>

              <div className="mt-4 flex flex-wrap items-center gap-2">
                <button
                  type="button"
                  onClick={() => fileInputRef.current?.click()}
                  disabled={ingesting}
                  className="inline-flex min-h-[44px] items-center gap-2 rounded-lg bg-emerald-700 px-4 py-2 text-xs font-medium text-white transition-colors hover:bg-emerald-800 disabled:opacity-60 whitespace-nowrap shrink-0"
                >
                  <Upload className="h-3.5 w-3.5" aria-hidden="true" />
                  Select .apk
                </button>
                <button
                  type="button"
                  onClick={() => {
                    void handleScanQuickShareFolder();
                  }}
                  disabled={ingesting}
                  className="inline-flex min-h-[44px] items-center gap-2 rounded-lg border border-slate-300 bg-white px-3.5 py-2 text-xs font-medium text-slate-700 transition-colors hover:bg-slate-50 disabled:opacity-60 whitespace-nowrap shrink-0"
                >
                  <FolderOpen className="h-3.5 w-3.5" aria-hidden="true" />
                  Open Quick Share Folder
                </button>
              </div>

              <form
                onSubmit={(e) => {
                  void handleDownloadFromUrl(e);
                }}
                className="mt-4 flex items-center gap-2 border-t border-slate-100 pt-4"
              >
                <input
                  type="text"
                  inputMode="url"
                  value={downloadUrl}
                  onChange={(e) => setDownloadUrl(e.target.value)}
                  placeholder="Fallback: paste http://... URL to download .apk"
                  aria-label="Fallback URL to download APK"
                  className="min-h-[42px] min-w-0 flex-1 rounded-lg border border-slate-200 bg-slate-50 px-3 py-2 text-xs text-slate-900 placeholder:text-slate-400 focus:border-emerald-700 focus:bg-white focus:outline-none"
                />
                <button
                  type="submit"
                  disabled={ingesting || !downloadUrl.trim()}
                  className="inline-flex min-h-[42px] items-center gap-1.5 rounded-lg border border-slate-300 bg-white px-3.5 py-2 text-xs font-medium text-slate-800 transition-colors hover:bg-slate-50 disabled:opacity-50 whitespace-nowrap shrink-0"
                >
                  <Download className="h-3.5 w-3.5" aria-hidden="true" />
                  Download
                </button>
              </form>
            </div>

            {/* Received APK Queue */}
            <section className="rounded-2xl border border-slate-200 bg-white">
              {records.length > 0 && (
                <div className="border-b border-slate-200 p-3.5">
                  <div className="relative">
                    <Search
                      className="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-slate-400"
                      aria-hidden="true"
                    />
                    <input
                      type="search"
                      value={searchQuery}
                      onChange={(e) => setSearchQuery(e.target.value)}
                      placeholder="Filter received APKs..."
                      aria-label="Filter received APKs"
                      className="min-h-[40px] w-full rounded-lg border border-slate-200 bg-slate-50 py-2 pl-9 pr-3 text-xs text-slate-900 placeholder:text-slate-400 focus:border-emerald-700 focus:bg-white focus:outline-none"
                    />
                  </div>
                </div>
              )}

              {loadingVault ? (
                <div className="space-y-3 p-4">
                  <div className="h-14 animate-pulse rounded-lg bg-slate-100" />
                  <div className="h-14 animate-pulse rounded-lg bg-slate-100" />
                </div>
              ) : filteredRecords.length === 0 ? (
                <div className="px-5 py-10 text-center">
                  <PackageCheck className="mx-auto h-7 w-7 text-slate-300" aria-hidden="true" />
                  <p className="mt-3 text-sm font-medium text-slate-800">
                    {records.length === 0 ? 'No APKs received yet' : 'No matching APKs'}
                  </p>
                  <p className="mt-1 text-xs text-slate-500">
                    {records.length === 0
                      ? 'Send an .apk over Quick Share or select one above.'
                      : 'Try a different filename or package name.'}
                  </p>
                  {records.length === 0 && (
                    <button
                      type="button"
                      onClick={() => {
                        void handleLoadSample();
                      }}
                      disabled={ingesting}
                      className="mt-4 inline-flex min-h-[38px] items-center rounded-lg border border-slate-200 bg-white px-3.5 py-1.5 text-xs font-medium text-slate-700 hover:bg-slate-50"
                    >
                      Test with Sample APK
                    </button>
                  )}
                </div>
              ) : (
                <ul className="divide-y divide-slate-100">
                  {filteredRecords.map((item) => {
                    const isSelected = selectedRecord?.id === item.id;
                    const label = item.manifest.appLabel || item.fileName.replace(/\.apk$/i, '');
                    return (
                      <li key={item.id}>
                        <button
                          type="button"
                          onClick={() => {
                            setSelectedId(item.id);
                            setShareFeedback(null);
                          }}
                          className={`w-full px-4 py-3.5 text-left transition-colors ${
                            isSelected ? 'bg-emerald-50/60' : 'hover:bg-slate-50'
                          }`}
                        >
                          <div className="flex items-center justify-between gap-3">
                            <span className="truncate text-sm font-semibold text-slate-900">
                              {label}
                            </span>
                            <span className="text-xs text-slate-500 tabular-nums whitespace-nowrap shrink-0">
                              {formatRelativeTime(item.receivedAt)}
                            </span>
                          </div>
                          <div className="mt-1 flex flex-wrap items-center gap-x-2 gap-y-0.5 text-xs text-slate-500">
                            <span className="max-w-[180px] truncate font-mono text-slate-700">
                              {item.manifest.packageName || item.fileName}
                            </span>
                            <span aria-hidden="true">·</span>
                            <span className="tabular-nums">{formatBytes(item.fileSize)}</span>
                            {item.manifest.targetSdkVersion !== null && (
                              <>
                                <span aria-hidden="true">·</span>
                                <span
                                  className={
                                    item.android13Status === 'compatible'
                                      ? 'font-medium text-emerald-700'
                                      : item.android13Status === 'blocked'
                                        ? 'font-medium text-red-700'
                                        : 'font-medium text-amber-700'
                                  }
                                >
                                  API {item.manifest.targetSdkVersion}
                                </span>
                              </>
                            )}
                          </div>
                        </button>
                      </li>
                    );
                  })}
                </ul>
              )}
            </section>
          </div>

          {/* Right Column: Selected APK Actions & Verification */}
          <div className="lg:col-span-7">
            <ApkInspector
              record={selectedRecord}
              onDownload={(rec) => {
                void handleDownloadApk(rec);
              }}
              onShare={(rec) => {
                void handleShareApk(rec);
              }}
              onDelete={(rec) => {
                void handleDeleteApk(rec);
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
