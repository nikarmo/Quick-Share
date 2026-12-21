import JSZip from 'jszip';
import type { ApkArchiveEntry, ApkIntakeSource, ReceivedApkRecord } from '../types/apk';
import { encodeSampleAxml, parseBinaryAndroidManifest } from './axmlParser';

const APK_SIG_BLOCK_MAGIC = new TextEncoder().encode('APK Sig Block 42');

function containsBytes(haystack: Uint8Array, needle: Uint8Array): boolean {
  if (needle.length === 0 || haystack.length < needle.length) return false;
  // APK Signing Block sits right before the ZIP Central Directory (usually near the end of the file).
  const startOffset = Math.max(0, haystack.length - 512 * 1024);
  outer: for (let i = haystack.length - needle.length; i >= startOffset; i--) {
    for (let j = 0; j < needle.length; j++) {
      if (haystack[i + j] !== needle[j]) continue outer;
    }
    return true;
  }
  return false;
}

export async function computeSha256Hex(buffer: ArrayBuffer): Promise<string> {
  const hashBuffer = await crypto.subtle.digest('SHA-256', buffer);
  const hashArray = Array.from(new Uint8Array(hashBuffer));
  return hashArray.map((b) => b.toString(16).padStart(2, '0')).join('');
}

export function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  const kb = bytes / 1024;
  if (kb < 1024) return `${kb.toFixed(1)} KB`;
  const mb = kb / 1024;
  if (mb < 1024) return `${mb.toFixed(2)} MB`;
  return `${(mb / 1024).toFixed(2)} GB`;
}

export function formatAndroidVersion(apiLevel: number | null): string {
  if (apiLevel === null) return 'Unknown';
  const map: Record<number, string> = {
    21: 'Android 5.0',
    22: 'Android 5.1',
    23: 'Android 6.0',
    24: 'Android 7.0',
    25: 'Android 7.1',
    26: 'Android 8.0',
    27: 'Android 8.1',
    28: 'Android 9',
    29: 'Android 10',
    30: 'Android 11',
    31: 'Android 12',
    32: 'Android 12L',
    33: 'Android 13',
    34: 'Android 14',
    35: 'Android 15',
    36: 'Android 16',
  };
  return map[apiLevel] ? `API ${apiLevel} (${map[apiLevel]})` : `API ${apiLevel}`;
}

export function getFileKind(record: Pick<ReceivedApkRecord, 'fileName' | 'fileKind'>): 'apk' | 'other' {
  if (record.fileKind) return record.fileKind;
  return record.fileName.toLowerCase().endsWith('.apk') ? 'apk' : 'other';
}

function inferExtensionAndMime(fileName: string, providedMime?: string): {
  ext: string;
  badge: string;
  mimeType: string;
} {
  const parts = fileName.split('.');
  const ext = parts.length > 1 ? parts[parts.length - 1].toLowerCase() : '';
  const badge = ext ? ext.slice(0, 4).toUpperCase() : 'FILE';
  if (providedMime && providedMime.trim()) {
    return { ext, badge, mimeType: providedMime };
  }
  const mimeMap: Record<string, string> = {
    apk: 'application/vnd.android.package-archive',
    mp3: 'audio/mpeg',
    flac: 'audio/flac',
    wav: 'audio/wav',
    m4a: 'audio/mp4',
    mp4: 'video/mp4',
    mkv: 'video/x-matroska',
    jpg: 'image/jpeg',
    jpeg: 'image/jpeg',
    png: 'image/png',
    webp: 'image/webp',
    pdf: 'application/pdf',
    zip: 'application/zip',
    txt: 'text/plain',
    json: 'application/json',
  };
  return { ext, badge, mimeType: mimeMap[ext] || 'application/octet-stream' };
}

export async function parseApkBuffer(
  buffer: ArrayBuffer,
  meta: {
    fileName: string;
    mimeType?: string;
    lastModified?: number;
    receivedAt?: number;
    source: ApkIntakeSource;
  }
): Promise<ReceivedApkRecord> {
  const sha256 = await computeSha256Hex(buffer);
  const bytes = new Uint8Array(buffer);
  const id = `${sha256.slice(0, 16)}-${Date.now().toString(36)}`;
  const { ext, badge, mimeType } = inferExtensionAndMime(meta.fileName, meta.mimeType);
  const isApk = ext === 'apk';

  if (!isApk) {
    return {
      id,
      fileName: meta.fileName,
      fileSize: buffer.byteLength,
      sha256,
      receivedAt: meta.receivedAt ?? Date.now(),
      lastModified: meta.lastModified ?? Date.now(),
      source: meta.source,
      fileKind: 'other',
      mimeType,
      extensionBadge: badge,
      manifest: {
        packageName: null,
        appLabel: null,
        versionName: null,
        versionCode: null,
        minSdkVersion: null,
        targetSdkVersion: null,
        debuggable: false,
        permissions: [],
        activities: [],
        services: [],
        receivers: [],
        rawParsed: false,
      },
      abis: [],
      dexCount: 0,
      totalEntries: 0,
      hasV1Signature: false,
      hasV2OrV3SigningBlock: false,
      signerFiles: [],
      topEntries: [],
      android13Status: 'unknown',
      android13Notes: [],
    };
  }

  const hasV2OrV3SigningBlock = containsBytes(bytes, APK_SIG_BLOCK_MAGIC);

  try {
    const zip = await JSZip.loadAsync(buffer);
    const entries: ApkArchiveEntry[] = [];
    const abiSet = new Set<string>();
    const signerFiles: string[] = [];
    let dexCount = 0;

    zip.forEach((relativePath, file) => {
      if (/^classes\d*\.dex$/i.test(relativePath)) {
        dexCount += 1;
      }
      const abiMatch = relativePath.match(/^lib\/([^/]+)\/[^/]+\.so$/);
      if (abiMatch) {
        abiSet.add(abiMatch[1]);
      }
      if (/^META-INF\/.+\.(RSA|DSA|EC|SF)$/i.test(relativePath)) {
        signerFiles.push(relativePath);
      }

      const internalData = file as unknown as {
        _data?: { compressedSize?: number; uncompressedSize?: number };
      };
      entries.push({
        path: relativePath,
        compressedSize: internalData._data?.compressedSize ?? 0,
        uncompressedSize: internalData._data?.uncompressedSize ?? 0,
        isDirectory: file.dir,
      });
    });

    const manifestFile = zip.file('AndroidManifest.xml');
    let manifest = {
      packageName: null as string | null,
      appLabel: null as string | null,
      versionName: null as string | null,
      versionCode: null as number | null,
      minSdkVersion: null as number | null,
      targetSdkVersion: null as number | null,
      debuggable: false,
      permissions: [] as ReceivedApkRecord['manifest']['permissions'],
      activities: [] as string[],
      services: [] as string[],
      receivers: [] as string[],
      rawParsed: false,
    };

    if (manifestFile) {
      const manifestBuf = await manifestFile.async('arraybuffer');
      manifest = parseBinaryAndroidManifest(manifestBuf);
    }

    const hasV1Signature = signerFiles.some((f) => /\.(RSA|DSA|EC)$/i.test(f));
    const abis = Array.from(abiSet).sort();
    const android13Notes: string[] = [];
    let android13Status: ReceivedApkRecord['android13Status'] = 'unknown';

    if (manifest.targetSdkVersion !== null) {
      if (manifest.targetSdkVersion >= 33) {
        android13Status = 'compatible';
        android13Notes.push(
          `Targets ${formatAndroidVersion(manifest.targetSdkVersion)} — compatible with Android 13, 14, 15, and newer.`
        );
      } else if (manifest.targetSdkVersion >= 24) {
        android13Status = 'legacy-target';
        android13Notes.push(
          `Targets ${formatAndroidVersion(manifest.targetSdkVersion)}. Installs on Android 13–15+ with legacy compatibility mode.`
        );
      } else if (manifest.targetSdkVersion === 23) {
        android13Status = 'legacy-target';
        android13Notes.push(
          `Targets API 23 (Android 6.0). Installs on Android 13–14, but Android 15+ blocks targetSdk below 24.`
        );
      } else {
        android13Status = 'blocked';
        android13Notes.push(
          `Targets API ${manifest.targetSdkVersion}. Android 14+ blocks installing apps targeting below API 23 unless bypassed via ADB.`
        );
      }
    } else {
      android13Notes.push('Could not determine targetSdkVersion from AndroidManifest.xml.');
    }

    if (manifest.minSdkVersion !== null && manifest.minSdkVersion > 33) {
      if (android13Status === 'compatible') {
        android13Status = 'legacy-target';
      }
      android13Notes.push(
        `Requires minimum ${formatAndroidVersion(manifest.minSdkVersion)} — will not install on Android 13, requires a newer Android release.`
      );
    }

    if (abis.length > 0 && !abis.includes('arm64-v8a') && !abis.includes('x86_64')) {
      android13Notes.push(
        `Contains only 32-bit native libraries (${abis.join(', ')}). Modern 64-bit-only phones on Android 13–16+ reject 32-bit-only APKs.`
      );
    }

    if (!hasV1Signature && !hasV2OrV3SigningBlock) {
      android13Status = 'blocked';
      android13Notes.push(
        'No APK signing certificate detected — Android 13+ Package Installer rejects unsigned APKs.'
      );
    } else if (hasV2OrV3SigningBlock) {
      android13Notes.push('APK Signature Scheme v2/v3 block detected (required on modern Android).');
    } else if (manifest.targetSdkVersion !== null && manifest.targetSdkVersion >= 30) {
      android13Notes.push(
        'Only v1 JAR signature detected. Android 13+ requires APK Signature Scheme v2 or newer for apps targeting API 30+.'
      );
    }

    const hasNotificationsPerm = manifest.permissions.some(
      (p) => p.name === 'android.permission.POST_NOTIFICATIONS'
    );
    if (manifest.targetSdkVersion !== null && manifest.targetSdkVersion >= 33 && hasNotificationsPerm) {
      android13Notes.push('Declares Android 13+ runtime POST_NOTIFICATIONS permission.');
    }

    const sortedEntries = entries
      .filter((e) => !e.isDirectory)
      .sort((a, b) => b.uncompressedSize - a.uncompressedSize)
      .slice(0, 60);

    return {
      id,
      fileName: meta.fileName,
      fileSize: buffer.byteLength,
      sha256,
      receivedAt: meta.receivedAt ?? Date.now(),
      lastModified: meta.lastModified ?? Date.now(),
      source: meta.source,
      fileKind: 'apk',
      mimeType: 'application/vnd.android.package-archive',
      extensionBadge: 'APK',
      manifest,
      abis,
      dexCount,
      totalEntries: entries.length,
      hasV1Signature,
      hasV2OrV3SigningBlock,
      signerFiles,
      topEntries: sortedEntries,
      android13Status,
      android13Notes,
    };
  } catch (err) {
    return {
      id,
      fileName: meta.fileName,
      fileSize: buffer.byteLength,
      sha256,
      receivedAt: meta.receivedAt ?? Date.now(),
      lastModified: meta.lastModified ?? Date.now(),
      source: meta.source,
      fileKind: 'apk',
      mimeType: 'application/vnd.android.package-archive',
      extensionBadge: 'APK',
      manifest: {
        packageName: null,
        appLabel: null,
        versionName: null,
        versionCode: null,
        minSdkVersion: null,
        targetSdkVersion: null,
        debuggable: false,
        permissions: [],
        activities: [],
        services: [],
        receivers: [],
        rawParsed: false,
      },
      abis: [],
      dexCount: 0,
      totalEntries: 0,
      hasV1Signature: false,
      hasV2OrV3SigningBlock,
      signerFiles: [],
      topEntries: [],
      android13Status: 'unknown',
      android13Notes: ['File is not a valid ZIP-formatted Android package (.apk).'],
      parseError: err instanceof Error ? err.message : 'Unable to unpack APK archive.',
    };
  }
}

export async function createTestSampleApk(): Promise<File> {
  const zip = new JSZip();
  const manifestBytes = encodeSampleAxml({
    packageName: 'dev.fieldkit.sensorlog',
    appLabel: 'FieldKit Logger',
    versionName: '2.4.1',
    versionCode: 20401,
    minSdkVersion: 26,
    targetSdkVersion: 33,
    permissions: [
      'android.permission.INTERNET',
      'android.permission.POST_NOTIFICATIONS',
      'android.permission.NEARBY_WIFI_DEVICES',
      'android.permission.FOREGROUND_SERVICE',
    ],
    activities: [
      'dev.fieldkit.sensorlog.MainActivity',
      'dev.fieldkit.sensorlog.ExportActivity',
    ],
  });

  zip.file('AndroidManifest.xml', manifestBytes);
  // Minimal valid DEX magic header (dex\n035\0)
  const dexHeader = new Uint8Array(112);
  dexHeader.set(new TextEncoder().encode('dex\n035\0'), 0);
  zip.file('classes.dex', dexHeader);
  zip.file('lib/arm64-v8a/libfieldkit.so', new Uint8Array(4096));
  zip.file('lib/armeabi-v7a/libfieldkit.so', new Uint8Array(3072));
  zip.file(
    'META-INF/MANIFEST.MF',
    'Manifest-Version: 1.0\r\nCreated-By: Android Gradle 8.2\r\n\r\nName: AndroidManifest.xml\r\n'
  );
  zip.file('META-INF/CERT.SF', 'Signature-Version: 1.0\r\n');
  zip.file('META-INF/CERT.RSA', new Uint8Array([0x30, 0x82, 0x01, 0x22]));
  zip.file('res/layout/activity_main.xml', new Uint8Array(512));

  const blob = await zip.generateAsync({ type: 'blob', compression: 'DEFLATE' });
  return new File([blob], 'FieldKit-Logger-v2.4.1-arm64.apk', {
    type: 'application/vnd.android.package-archive',
    lastModified: Date.now(),
  });
}
