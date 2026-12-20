export type ApkIntakeSource =
  | 'quick-share'
  | 'file-handler'
  | 'manual-pick'
  | 'folder-scan'
  | 'sample';

export interface ApkPermissionInfo {
  name: string;
  shortName: string;
  risk: 'standard' | 'elevated' | 'android13';
  note: string;
}

export interface ApkManifestSummary {
  packageName: string | null;
  appLabel: string | null;
  versionName: string | null;
  versionCode: number | null;
  minSdkVersion: number | null;
  targetSdkVersion: number | null;
  debuggable: boolean;
  permissions: ApkPermissionInfo[];
  activities: string[];
  services: string[];
  receivers: string[];
  rawParsed: boolean;
}

export interface ApkArchiveEntry {
  path: string;
  compressedSize: number;
  uncompressedSize: number;
  isDirectory: boolean;
}

export interface ReceivedApkRecord {
  id: string;
  fileName: string;
  fileSize: number;
  sha256: string;
  receivedAt: number;
  lastModified: number;
  source: ApkIntakeSource;
  manifest: ApkManifestSummary;
  abis: string[];
  dexCount: number;
  totalEntries: number;
  hasV1Signature: boolean;
  hasV2OrV3SigningBlock: boolean;
  signerFiles: string[];
  topEntries: ApkArchiveEntry[];
  android13Status: 'compatible' | 'legacy-target' | 'blocked' | 'unknown';
  android13Notes: string[];
  parseError?: string;
}

export interface NativeAppConfig {
  appName: string;
  packageId: string;
  targetSdk: 33 | 34 | 35 | 36;
  handleActionSend: boolean;
  handleActionSendMultiple: boolean;
  handleActionView: boolean;
  verifySha256: boolean;
  archiveToDownloads: boolean;
  autoLaunchInstaller: boolean;
  postCompletionNotification: boolean;
}
