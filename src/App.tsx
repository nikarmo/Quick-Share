import React, { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import {
  BookOpen,
  Code2,
  FolderOpen,
  Inbox,
  PackageCheck,
  Search,
  Upload,
} from 'lucide-react';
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
import { NativeBuilderView } from './components/NativeBuilderView';
import { Android13GuideView } from './components/Android13GuideView';
import { PWAInstallButton } from './components/PWAInstallButton';
import { OfflineIndicator } from './components/OfflineIndicator';

type AppTab = 'inbox' | 'native' | 'guide';
type InboxFilter = 'all' | 'api33' | 'elevated';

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
  const [activeTab, setActiveTab] = useState<AppTab>('inbox');
  const [records, setRecords] = useState<ReceivedApkRecord[]>([]);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [loadingVault, setLoadingVault] = useState(true);
  const [ingesting, setIngesting] = useState(false);
  const [isDragging, setIsDragging] = useState(false);
  const [searchQuery, setSearchQuery] = useState('');
  const [filterMode, setFilterMode] = useState<InboxFilter>('all');
  const [intakeNotice, setIntakeNotice] = useState<string | null>(null);
  const [shareFeedback, setShareFeedback] = useState<string | null>(null);
  const [confirmClear, setConfirmClear] = useState(false);

  const fileInputRef = useRef<HTMLInputElement>(null);
  const folderInputRef = useRef<HTMLInputElement>(null);

  const ingestFiles = useCallback(
    async (files: File[], source: ApkIntakeSource) => {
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
          setActiveTab('inbox');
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
    },
    []
  );

  // Initial load: read IndexedDB vault + drain any Quick Share Web Share Target files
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

  // Wire up File Handling API (launchQueue) when installed as a PWA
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
      setIntakeNotice('No .apk files were found in the selected folder.');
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

  const handleDownloadApk = async (record: ReceivedApkRecord) => {
    setShareFeedback(null);
    const buffer = await getApkBlobFromVault(record.id);
    if (!buffer) {
      setShareFeedback('Stored APK binary is unavailable. Re-import the file.');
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
    setShareFeedback('Saved APK to device Downloads — tap the downloaded file on Android 13+ to install.');
  };

  const handleShareApk = async (record: ReceivedApkRecord) => {
    setShareFeedback(null);
    const buffer = await getApkBlobFromVault(record.id);
    if (!buffer) {
      setShareFeedback('Stored APK binary is unavailable.');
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
        setShareFeedback('Shared via Android Sharesheet / Quick Share.');
      } catch (err) {
        if (err instanceof DOMException && err.name === 'AbortError') return;
        setShareFeedback('Sharing was blocked by this browser. Use Save / Install instead.');
      }
    } else {
      setShareFeedback('This browser does not support Web Share for .apk files. Use Save / Install instead.');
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
    setIntakeNotice('Cleared all stored APKs from local vault.');
  };

  const filteredRecords = useMemo(() => {
    const q = searchQuery.trim().toLowerCase();
    return records.filter((r) => {
      if (filterMode === 'api33' && r.android13Status !== 'compatible') return false;
      if (
        filterMode === 'elevated' &&
        !r.manifest.permissions.some((p) => p.risk === 'elevated')
      ) {
        return false;
      }
      if (!q) return true;
      return (
        r.fileName.toLowerCase().includes(q) ||
        (r.manifest.packageName || '').toLowerCase().includes(q) ||
        (r.manifest.appLabel || '').toLowerCase().includes(q)
      );
    });
  }, [records, searchQuery, filterMode]);

  const selectedRecord = useMemo(
    () => records.find((r) => r.id === selectedId) ?? filteredRecords[0] ?? null,
    [records, selectedId, filteredRecords]
  );

  const openFilePicker = () => {
    setActiveTab('inbox');
    fileInputRef.current?.click();
  };

  return (
    <div className="min-h-screen bg-[#F7F8FA] pb-20 text-slate-900 md:pb-12">
      {/* Hidden native inputs for direct APK picking and Quick Share folder scan */}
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

      {/* Top Bar: strict 1-row, 3-zone contract */}
      <header className="relative border-b border-slate-200 bg-white md:sticky md:top-0 md:z-30">
        <div className="mx-auto flex max-w-7xl items-center justify-between gap-8 px-4 py-3.5 sm:px-6">
          {/* Zone 1: Single-element brand wordmark */}
          <a
            href="#inbox"
            onClick={(e) => {
              e.preventDefault();
              setActiveTab('inbox');
            }}
            className="text-lg font-bold tracking-tight text-slate-900 whitespace-nowrap shrink-0"
          >
            QuickAPK
          </a>

          {/* Zone 2: Clean single-line text navigation links */}
          <nav
            aria-label="Primary navigation"
            className="hidden items-center gap-7 text-sm font-medium text-slate-600 md:flex"
          >
            {[
              { id: 'inbox' as const, label: 'APK Inbox' },
              { id: 'native' as const, label: 'Native Android App' },
              { id: 'guide' as const, label: 'Quick Share Guide' },
            ].map((item) => (
              <button
                key={item.id}
                type="button"
                onClick={() => setActiveTab(item.id)}
                className={`border-b-2 py-1 transition-colors whitespace-nowrap shrink-0 ${
                  activeTab === item.id
                    ? 'border-emerald-700 text-slate-900'
                    : 'border-transparent hover:text-slate-900'
                }`}
              >
                {item.label}
              </button>
            ))}
          </nav>

          {/* Zone 3: Single primary action */}
          <div className="flex items-center shrink-0">
            <PWAInstallButton onFallbackAction={openFilePicker} fallbackLabel="Receive APK" />
          </div>
        </div>
      </header>

      {/* Main Content Workspace */}
      <main className="mx-auto max-w-7xl px-4 py-6 sm:px-6 lg:py-8">
        {activeTab === 'inbox' && (
          <div className="space-y-6">
            {/* Concise workspace intro */}
            <div className="flex flex-col gap-3 sm:flex-row sm:items-end sm:justify-between">
              <div>
                <h1 className="text-2xl font-semibold tracking-tight text-slate-900">
                  Quick Share APK Inbox
                </h1>
                <p className="mt-1 text-sm text-slate-600">
                  Receive, verify SHA-256 checksums, inspect permissions, and save .apk packages
                  transferred over Quick Share on Android 13 and newer.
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
                      Clear vault
                    </button>
                  )}
                </div>
              )}
            </div>

            {intakeNotice && (
              <div
                role="status"
                className="flex items-center justify-between gap-4 rounded-xl border border-emerald-200 bg-emerald-50 px-4 py-3 text-sm text-emerald-900"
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

            <div className="grid grid-cols-1 items-start gap-6 lg:grid-cols-12">
              {/* Left Column: Intake Dropzone + Received Queue */}
              <div className="space-y-5 lg:col-span-5">
                {/* APK Intake Zone */}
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
                      <Upload className="h-5 w-5" aria-hidden="true" />
                    </div>
                    <div className="min-w-0 flex-1">
                      <h2 className="text-sm font-semibold text-slate-900">
                        {ingesting ? 'Inspecting APK binary...' : 'Receive or Drop .apk Files'}
                      </h2>
                      <p className="mt-1 text-xs leading-relaxed text-slate-600">
                        Pick an .apk saved by Quick Share in{' '}
                        <span className="font-mono text-slate-800">Downloads/Quick Share</span> or
                        drop files here for offline manifest and SHA-256 inspection.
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
                      Scan Quick Share Folder
                    </button>
                    <button
                      type="button"
                      onClick={() => {
                        void handleLoadSample();
                      }}
                      disabled={ingesting}
                      className="inline-flex min-h-[44px] items-center rounded-lg px-3 py-2 text-xs font-medium text-slate-600 transition-colors hover:bg-slate-100 hover:text-slate-900 disabled:opacity-60 whitespace-nowrap shrink-0"
                    >
                      Load Sample APK
                    </button>
                  </div>
                </div>

                {/* Received Packages Queue */}
                <section className="rounded-2xl border border-slate-200 bg-white">
                  <div className="border-b border-slate-200 p-4">
                    <div className="relative">
                      <Search
                        className="pointer-events-none absolute left-3 top-1/2 h-4 w-4 -translate-y-1/2 text-slate-400"
                        aria-hidden="true"
                      />
                      <input
                        type="search"
                        value={searchQuery}
                        onChange={(e) => setSearchQuery(e.target.value)}
                        placeholder="Filter by filename or package ID..."
                        aria-label="Filter received APKs"
                        className="min-h-[40px] w-full rounded-lg border border-slate-200 bg-slate-50 py-2 pl-9 pr-3 text-xs text-slate-900 placeholder:text-slate-400 focus:border-emerald-700 focus:bg-white focus:outline-none"
                      />
                    </div>

                    <div className="mt-3 flex items-center gap-1 rounded-lg bg-slate-100 p-1">
                      {(
                        [
                          { id: 'all', label: 'All' },
                          { id: 'api33', label: 'API 33+' },
                          { id: 'elevated', label: 'Elevated Perms' },
                        ] as const
                      ).map((tab) => (
                        <button
                          key={tab.id}
                          type="button"
                          onClick={() => setFilterMode(tab.id)}
                          className={`min-h-[34px] flex-1 rounded-md px-2.5 py-1 text-xs font-medium transition-colors whitespace-nowrap ${
                            filterMode === tab.id
                              ? 'bg-white text-slate-900 shadow-xs'
                              : 'text-slate-600 hover:text-slate-900'
                          }`}
                        >
                          {tab.label}
                        </button>
                      ))}
                    </div>
                  </div>

                  {loadingVault ? (
                    <div className="space-y-3 p-4">
                      <div className="h-14 animate-pulse rounded-lg bg-slate-100" />
                      <div className="h-14 animate-pulse rounded-lg bg-slate-100" />
                    </div>
                  ) : filteredRecords.length === 0 ? (
                    <div className="px-5 py-10 text-center">
                      <PackageCheck
                        className="mx-auto h-7 w-7 text-slate-300"
                        aria-hidden="true"
                      />
                      <p className="mt-3 text-sm font-medium text-slate-800">
                        {records.length === 0 ? 'Inbox is empty' : 'No matching packages'}
                      </p>
                      <p className="mt-1 text-xs text-slate-500">
                        {records.length === 0
                          ? 'Share an .apk to QuickAPK, scan your Quick Share folder, or load a sample package.'
                          : 'Try clearing your search query or switching filter tabs.'}
                      </p>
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
                                <span aria-hidden="true">·</span>
                                <span
                                  className={
                                    item.android13Status === 'compatible'
                                      ? 'font-medium text-emerald-700'
                                      : item.android13Status === 'blocked'
                                        ? 'font-medium text-red-700'
                                        : item.android13Status === 'legacy-target'
                                          ? 'font-medium text-amber-700'
                                          : 'text-slate-500'
                                  }
                                >
                                  {item.manifest.targetSdkVersion !== null
                                    ? `API ${item.manifest.targetSdkVersion}`
                                    : 'Unparsed'}
                                </span>
                              </div>
                            </button>
                          </li>
                        );
                      })}
                    </ul>
                  )}
                </section>
              </div>

              {/* Right Column: Live APK Inspector */}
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
          </div>
        )}

        {activeTab === 'native' && <NativeBuilderView />}

        {activeTab === 'guide' && (
          <Android13GuideView onOpenNativeBuilder={() => setActiveTab('native')} />
        )}
      </main>

      {/* Mobile Bottom Navigation Bar (thumb zone, compact <= 8% height) */}
      <nav
        aria-label="Mobile navigation"
        className="fixed bottom-0 left-0 right-0 z-40 border-t border-slate-200 bg-white/95 backdrop-blur-md pb-safe md:hidden"
      >
        <div className="grid h-14 grid-cols-3">
          {[
            { id: 'inbox' as const, label: 'Inbox', icon: Inbox },
            { id: 'native' as const, label: 'Native App', icon: Code2 },
            { id: 'guide' as const, label: 'Guide', icon: BookOpen },
          ].map((tab) => {
            const Icon = tab.icon;
            const active = activeTab === tab.id;
            return (
              <button
                key={tab.id}
                type="button"
                onClick={() => setActiveTab(tab.id)}
                className={`flex min-h-[44px] flex-col items-center justify-center gap-0.5 text-[11px] font-medium transition-colors ${
                  active ? 'text-emerald-700' : 'text-slate-500 hover:text-slate-900'
                }`}
              >
                <Icon className="h-5 w-5" aria-hidden="true" />
                <span className="whitespace-nowrap">{tab.label}</span>
              </button>
            );
          })}
        </div>
      </nav>

      <OfflineIndicator />
    </div>
  );
}
