import type { ApkManifestSummary, ApkPermissionInfo } from '../types/apk';

const RES_STRING_POOL_TYPE = 0x0001;
const RES_XML_TYPE = 0x0003;
const RES_XML_START_ELEMENT_TYPE = 0x0102;
const RES_XML_RESOURCE_MAP_TYPE = 0x0180;

const ATTR_RES_MAP: Record<number, string> = {
  0x01010001: 'label',
  0x01010003: 'name',
  0x0101000f: 'debuggable',
  0x0101020c: 'minSdkVersion',
  0x0101021b: 'versionCode',
  0x0101021c: 'versionName',
  0x01010270: 'targetSdkVersion',
};

const ELEVATED_PERMISSIONS: Record<string, { risk: 'elevated' | 'android13'; note: string }> = {
  'android.permission.REQUEST_INSTALL_PACKAGES': {
    risk: 'elevated',
    note: 'Allows requesting installation of APK packages (requires user approval in Android 13 settings).',
  },
  'android.permission.MANAGE_EXTERNAL_STORAGE': {
    risk: 'elevated',
    note: 'Broad all-files storage access across shared storage.',
  },
  'android.permission.SYSTEM_ALERT_WINDOW': {
    risk: 'elevated',
    note: 'Can draw overlays on top of other applications.',
  },
  'android.permission.READ_SMS': {
    risk: 'elevated',
    note: 'Reads SMS messages on the device.',
  },
  'android.permission.SEND_SMS': {
    risk: 'elevated',
    note: 'Can send SMS messages directly.',
  },
  'android.permission.BIND_ACCESSIBILITY_SERVICE': {
    risk: 'elevated',
    note: 'Requests Android Accessibility service privileges.',
  },
  'android.permission.POST_NOTIFICATIONS': {
    risk: 'android13',
    note: 'Android 13 (API 33) runtime notification permission.',
  },
  'android.permission.NEARBY_WIFI_DEVICES': {
    risk: 'android13',
    note: 'Android 13 (API 33) Wi-Fi peer discovery without location permission.',
  },
  'android.permission.READ_MEDIA_IMAGES': {
    risk: 'android13',
    note: 'Android 13 granular media permission (replaces READ_EXTERNAL_STORAGE).',
  },
  'android.permission.READ_MEDIA_VIDEO': {
    risk: 'android13',
    note: 'Android 13 granular video access permission.',
  },
  'android.permission.READ_MEDIA_AUDIO': {
    risk: 'android13',
    note: 'Android 13 granular audio access permission.',
  },
  'android.permission.READ_EXTERNAL_STORAGE': {
    risk: 'android13',
    note: 'Deprecated on Android 13 (API 33) for media access; has no effect when targeting SDK 33+.',
  },
};

export function classifyPermission(name: string): ApkPermissionInfo {
  const shortName = name.includes('.') ? name.slice(name.lastIndexOf('.') + 1) : name;
  const known = ELEVATED_PERMISSIONS[name];
  if (known) {
    return {
      name,
      shortName,
      risk: known.risk,
      note: known.note,
    };
  }
  return {
    name,
    shortName,
    risk: 'standard',
    note: 'Standard Android capability.',
  };
}

function readUtf8String(view: DataView, bytes: Uint8Array, pos: number): string {
  let cursor = pos;
  // UTF-16 char length (1 or 2 bytes)
  const charLenByte = view.getUint8(cursor++);
  if ((charLenByte & 0x80) !== 0) {
    cursor++;
  }
  // UTF-8 byte length (1 or 2 bytes)
  let byteLen = view.getUint8(cursor++);
  if ((byteLen & 0x80) !== 0) {
    byteLen = ((byteLen & 0x7f) << 8) | view.getUint8(cursor++);
  }
  const slice = bytes.subarray(cursor, Math.min(cursor + byteLen, bytes.length));
  return new TextDecoder('utf-8').decode(slice);
}

function readUtf16String(view: DataView, bytes: Uint8Array, pos: number): string {
  let cursor = pos;
  let charLen = view.getUint16(cursor, true);
  cursor += 2;
  if ((charLen & 0x8000) !== 0) {
    charLen = ((charLen & 0x7fff) << 16) | view.getUint16(cursor, true);
    cursor += 2;
  }
  const byteLen = charLen * 2;
  const slice = bytes.subarray(cursor, Math.min(cursor + byteLen, bytes.length));
  return new TextDecoder('utf-16le').decode(slice);
}

export function parseBinaryAndroidManifest(buffer: ArrayBuffer): ApkManifestSummary {
  const empty: ApkManifestSummary = {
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
  };

  if (buffer.byteLength < 16) {
    return empty;
  }

  const view = new DataView(buffer);
  const bytes = new Uint8Array(buffer);

  // Check for plain UTF-8 XML fallback (some test/uncompiled manifests)
  if (bytes[0] === 0x3c) {
    return parsePlainTextManifest(new TextDecoder('utf-8').decode(bytes));
  }

  const rootType = view.getUint16(0, true);
  const rootHeaderSize = view.getUint16(2, true);
  if (rootType !== RES_XML_TYPE) {
    return empty;
  }

  const strings: string[] = [];
  const resourceIds: number[] = [];
  const seenPermissions = new Set<string>();
  const activities: string[] = [];
  const services: string[] = [];
  const receivers: string[] = [];

  let packageName: string | null = null;
  let appLabel: string | null = null;
  let versionName: string | null = null;
  let versionCode: number | null = null;
  let minSdkVersion: number | null = null;
  let targetSdkVersion: number | null = null;
  let debuggable = false;

  let offset = rootHeaderSize;
  const totalLength = Math.min(view.getUint32(4, true), buffer.byteLength);

  while (offset + 8 <= totalLength) {
    const chunkType = view.getUint16(offset, true);
    const headerSize = view.getUint16(offset + 2, true);
    const chunkSize = view.getUint32(offset + 4, true);

    if (chunkSize < 8 || offset + chunkSize > totalLength) {
      break;
    }

    if (chunkType === RES_STRING_POOL_TYPE && chunkSize >= 28) {
      const stringCount = view.getUint32(offset + 8, true);
      const flags = view.getUint32(offset + 16, true);
      const stringsStart = view.getUint32(offset + 20, true);
      const isUtf8 = (flags & 0x00000100) !== 0;
      const offsetsStart = offset + headerSize;
      const dataStart = offset + stringsStart;

      for (let i = 0; i < stringCount; i++) {
        const entryPos = offsetsStart + i * 4;
        if (entryPos + 4 > offset + chunkSize) break;
        const strOffset = view.getUint32(entryPos, true);
        const absPos = dataStart + strOffset;
        if (absPos >= offset + chunkSize) {
          strings.push('');
          continue;
        }
        strings.push(
          isUtf8 ? readUtf8String(view, bytes, absPos) : readUtf16String(view, bytes, absPos)
        );
      }
    } else if (chunkType === RES_XML_RESOURCE_MAP_TYPE) {
      const count = Math.floor((chunkSize - headerSize) / 4);
      for (let i = 0; i < count; i++) {
        resourceIds.push(view.getUint32(offset + headerSize + i * 4, true));
      }
    } else if (chunkType === RES_XML_START_ELEMENT_TYPE && offset + headerSize + 20 <= offset + chunkSize) {
      const extOffset = offset + headerSize;
      const nameIdx = view.getInt32(extOffset + 4, true);
      const attrStart = view.getUint16(extOffset + 8, true);
      const attrSize = view.getUint16(extOffset + 10, true) || 20;
      const attrCount = view.getUint16(extOffset + 12, true);
      const tagName = nameIdx >= 0 && nameIdx < strings.length ? strings[nameIdx] : '';

      const attrs: Record<string, string | number | boolean> = {};
      const attrsBase = extOffset + attrStart;

      for (let i = 0; i < attrCount; i++) {
        const aOff = attrsBase + i * attrSize;
        if (aOff + 20 > offset + chunkSize) break;

        const attrNameIdx = view.getInt32(aOff + 4, true);
        const rawValueIdx = view.getInt32(aOff + 8, true);
        const dataType = view.getUint8(aOff + 15);
        const data = view.getInt32(aOff + 16, true);

        let attrName = attrNameIdx >= 0 && attrNameIdx < strings.length ? strings[attrNameIdx] : '';
        if (!attrName && attrNameIdx >= 0 && attrNameIdx < resourceIds.length) {
          attrName = ATTR_RES_MAP[resourceIds[attrNameIdx]] || '';
        }
        if (!attrName) continue;

        let val: string | number | boolean;
        if (dataType === 0x03) {
          val = data >= 0 && data < strings.length ? strings[data] : '';
        } else if (dataType === 0x10) {
          val = data;
        } else if (dataType === 0x11) {
          val = `0x${(data >>> 0).toString(16)}`;
        } else if (dataType === 0x12) {
          val = data !== 0;
        } else if (dataType === 0x01) {
          val = `@0x${(data >>> 0).toString(16).padStart(8, '0')}`;
        } else if (rawValueIdx >= 0 && rawValueIdx < strings.length) {
          val = strings[rawValueIdx];
        } else {
          val = data;
        }

        attrs[attrName] = val;
      }

      if (tagName === 'manifest') {
        if (typeof attrs.package === 'string') packageName = attrs.package;
        if (attrs.versionName !== undefined) versionName = String(attrs.versionName);
        if (typeof attrs.versionCode === 'number') versionCode = attrs.versionCode;
        else if (typeof attrs.versionCode === 'string' && !Number.isNaN(Number(attrs.versionCode))) {
          versionCode = Number(attrs.versionCode);
        }
      } else if (tagName === 'uses-sdk') {
        if (attrs.minSdkVersion !== undefined) {
          const parsed = Number(attrs.minSdkVersion);
          if (!Number.isNaN(parsed)) minSdkVersion = parsed;
        }
        if (attrs.targetSdkVersion !== undefined) {
          const parsed = Number(attrs.targetSdkVersion);
          if (!Number.isNaN(parsed)) targetSdkVersion = parsed;
        }
      } else if (tagName === 'uses-permission' || tagName === 'uses-permission-sdk-23') {
        if (typeof attrs.name === 'string' && attrs.name.trim()) {
          seenPermissions.add(attrs.name.trim());
        }
      } else if (tagName === 'application') {
        if (typeof attrs.label === 'string' && !attrs.label.startsWith('@0x')) {
          appLabel = attrs.label;
        }
        if (attrs.debuggable === true || attrs.debuggable === 'true') {
          debuggable = true;
        }
      } else if (tagName === 'activity' || tagName === 'activity-alias') {
        if (typeof attrs.name === 'string' && attrs.name) activities.push(attrs.name);
      } else if (tagName === 'service') {
        if (typeof attrs.name === 'string' && attrs.name) services.push(attrs.name);
      } else if (tagName === 'receiver') {
        if (typeof attrs.name === 'string' && attrs.name) receivers.push(attrs.name);
      }
    }

    offset += chunkSize;
  }

  return {
    packageName,
    appLabel,
    versionName,
    versionCode,
    minSdkVersion,
    targetSdkVersion,
    debuggable,
    permissions: Array.from(seenPermissions).map(classifyPermission),
    activities,
    services,
    receivers,
    rawParsed: true,
  };
}

function parsePlainTextManifest(xml: string): ApkManifestSummary {
  const pkgMatch = xml.match(/package="([^"]+)"/);
  const verNameMatch = xml.match(/android:versionName="([^"]+)"/);
  const verCodeMatch = xml.match(/android:versionCode="(\d+)"/);
  const minSdkMatch = xml.match(/android:minSdkVersion="(\d+)"/);
  const targetSdkMatch = xml.match(/android:targetSdkVersion="(\d+)"/);
  const labelMatch = xml.match(/<application[^>]*android:label="([^"]+)"/);
  const permMatches = Array.from(xml.matchAll(/<uses-permission[^>]*android:name="([^"]+)"/g)).map(
    (m) => m[1]
  );

  return {
    packageName: pkgMatch ? pkgMatch[1] : null,
    appLabel: labelMatch ? labelMatch[1] : null,
    versionName: verNameMatch ? verNameMatch[1] : null,
    versionCode: verCodeMatch ? Number(verCodeMatch[1]) : null,
    minSdkVersion: minSdkMatch ? Number(minSdkMatch[1]) : null,
    targetSdkVersion: targetSdkMatch ? Number(targetSdkMatch[1]) : null,
    debuggable: /android:debuggable="true"/.test(xml),
    permissions: Array.from(new Set(permMatches)).map(classifyPermission),
    activities: [],
    services: [],
    receivers: [],
    rawParsed: true,
  };
}

/**
 * Encodes a valid minimal binary AndroidManifest.xml (AXML) so sample .apk files
 * exercise the exact same binary parser path as real Android APKs.
 */
export function encodeSampleAxml(spec: {
  packageName: string;
  appLabel: string;
  versionName: string;
  versionCode: number;
  minSdkVersion: number;
  targetSdkVersion: number;
  permissions: string[];
  activities: string[];
}): Uint8Array {
  const strings: string[] = [];
  const intern = (s: string): number => {
    const idx = strings.indexOf(s);
    if (idx !== -1) return idx;
    strings.push(s);
    return strings.length - 1;
  };

  // Pre-intern known tokens
  const nsAndroid = intern('http://schemas.android.com/apk/res/android');
  const tagManifest = intern('manifest');
  const tagUsesSdk = intern('uses-sdk');
  const tagUsesPerm = intern('uses-permission');
  const tagApp = intern('application');
  const tagActivity = intern('activity');

  const attrPackage = intern('package');
  const attrVersionName = intern('versionName');
  const attrVersionCode = intern('versionCode');
  const attrMinSdk = intern('minSdkVersion');
  const attrTargetSdk = intern('targetSdkVersion');
  const attrName = intern('name');
  const attrLabel = intern('label');

  const valPkg = intern(spec.packageName);
  const valVerName = intern(spec.versionName);
  const valLabel = intern(spec.appLabel);
  const permIndices = spec.permissions.map(intern);
  const actIndices = spec.activities.map(intern);

  const encoder = new TextEncoder();
  const encodedStrings = strings.map((s) => {
    const utf8 = encoder.encode(s);
    // 1-byte utf16 len + 1-byte utf8 len + utf8 bytes + null terminator (all sample strings < 127 chars)
    const buf = new Uint8Array(2 + utf8.length + 1);
    buf[0] = s.length & 0x7f;
    buf[1] = utf8.length & 0x7f;
    buf.set(utf8, 2);
    buf[2 + utf8.length] = 0;
    return buf;
  });

  const offsets: number[] = [];
  let dataLen = 0;
  for (const es of encodedStrings) {
    offsets.push(dataLen);
    dataLen += es.length;
  }
  const paddedDataLen = (dataLen + 3) & ~3;

  const spHeaderSize = 28;
  const stringsStart = spHeaderSize + strings.length * 4;
  const spChunkSize = stringsStart + paddedDataLen;
  const spBuf = new ArrayBuffer(spChunkSize);
  const spView = new DataView(spBuf);
  const spBytes = new Uint8Array(spBuf);

  spView.setUint16(0, RES_STRING_POOL_TYPE, true);
  spView.setUint16(2, spHeaderSize, true);
  spView.setUint32(4, spChunkSize, true);
  spView.setUint32(8, strings.length, true);
  spView.setUint32(12, 0, true);
  spView.setUint32(16, 0x00000100, true); // UTF-8 flag
  spView.setUint32(20, stringsStart, true);
  spView.setUint32(24, 0, true);

  for (let i = 0; i < offsets.length; i++) {
    spView.setUint32(spHeaderSize + i * 4, offsets[i], true);
  }
  let cursor = stringsStart;
  for (const es of encodedStrings) {
    spBytes.set(es, cursor);
    cursor += es.length;
  }

  type AttrSpec = { ns: number; name: number; rawValue: number; dataType: number; data: number };
  const makeStartElement = (tagIdx: number, attrs: AttrSpec[]): Uint8Array => {
    const headerSize = 16;
    const extSize = 20;
    const chunkSize = headerSize + extSize + attrs.length * 20;
    const buf = new ArrayBuffer(chunkSize);
    const v = new DataView(buf);
    v.setUint16(0, RES_XML_START_ELEMENT_TYPE, true);
    v.setUint16(2, headerSize, true);
    v.setUint32(4, chunkSize, true);
    v.setUint32(8, 1, true);
    v.setInt32(12, -1, true);
    v.setInt32(16, -1, true);
    v.setInt32(20, tagIdx, true);
    v.setUint16(24, 20, true);
    v.setUint16(26, 20, true);
    v.setUint16(28, attrs.length, true);
    v.setUint16(30, 0, true);
    v.setUint16(32, 0, true);
    v.setUint16(34, 0, true);

    attrs.forEach((a, idx) => {
      const base = 36 + idx * 20;
      v.setInt32(base, a.ns, true);
      v.setInt32(base + 4, a.name, true);
      v.setInt32(base + 8, a.rawValue, true);
      v.setUint16(base + 12, 8, true);
      v.setUint8(base + 14, 0);
      v.setUint8(base + 15, a.dataType);
      v.setInt32(base + 16, a.data, true);
    });
    return new Uint8Array(buf);
  };

  const chunks: Uint8Array[] = [
    spBytes,
    makeStartElement(tagManifest, [
      { ns: -1, name: attrPackage, rawValue: valPkg, dataType: 0x03, data: valPkg },
      { ns: nsAndroid, name: attrVersionName, rawValue: valVerName, dataType: 0x03, data: valVerName },
      { ns: nsAndroid, name: attrVersionCode, rawValue: -1, dataType: 0x10, data: spec.versionCode },
    ]),
    makeStartElement(tagUsesSdk, [
      { ns: nsAndroid, name: attrMinSdk, rawValue: -1, dataType: 0x10, data: spec.minSdkVersion },
      { ns: nsAndroid, name: attrTargetSdk, rawValue: -1, dataType: 0x10, data: spec.targetSdkVersion },
    ]),
    ...permIndices.map((pIdx) =>
      makeStartElement(tagUsesPerm, [
        { ns: nsAndroid, name: attrName, rawValue: pIdx, dataType: 0x03, data: pIdx },
      ])
    ),
    makeStartElement(tagApp, [
      { ns: nsAndroid, name: attrLabel, rawValue: valLabel, dataType: 0x03, data: valLabel },
    ]),
    ...actIndices.map((aIdx) =>
      makeStartElement(tagActivity, [
        { ns: nsAndroid, name: attrName, rawValue: aIdx, dataType: 0x03, data: aIdx },
      ])
    ),
  ];

  const bodySize = chunks.reduce((sum, c) => sum + c.length, 0);
  const totalSize = 8 + bodySize;
  const out = new Uint8Array(totalSize);
  const outView = new DataView(out.buffer);
  outView.setUint16(0, RES_XML_TYPE, true);
  outView.setUint16(2, 8, true);
  outView.setUint32(4, totalSize, true);

  let pos = 8;
  for (const c of chunks) {
    out.set(c, pos);
    pos += c.length;
  }
  return out;
}
