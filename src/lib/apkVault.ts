import type { ReceivedApkRecord } from '../types/apk';

const VAULT_DB_NAME = 'quickapk-vault-db';
const VAULT_DB_VERSION = 1;
const META_STORE = 'apk-records';
const BLOB_STORE = 'apk-blobs';

const SHARE_DB_NAME = 'quickapk-share-inbox';
const SHARE_STORE_NAME = 'pending-files';

export interface PendingSharedFile {
  id: number;
  name: string;
  type: string;
  size: number;
  lastModified: number;
  receivedAt: number;
  sourceTitle: string;
  sourceText: string;
  data: ArrayBuffer;
}

function openVaultDb(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    const req = indexedDB.open(VAULT_DB_NAME, VAULT_DB_VERSION);
    req.onupgradeneeded = () => {
      const db = req.result;
      if (!db.objectStoreNames.contains(META_STORE)) {
        db.createObjectStore(META_STORE, { keyPath: 'id' });
      }
      if (!db.objectStoreNames.contains(BLOB_STORE)) {
        db.createObjectStore(BLOB_STORE, { keyPath: 'id' });
      }
    };
    req.onsuccess = () => resolve(req.result);
    req.onerror = () => reject(req.error);
  });
}

export async function listVaultRecords(): Promise<ReceivedApkRecord[]> {
  const db = await openVaultDb();
  return new Promise((resolve, reject) => {
    const tx = db.transaction(META_STORE, 'readonly');
    const req = tx.objectStore(META_STORE).getAll();
    req.onsuccess = () => {
      const rows = (req.result as ReceivedApkRecord[]).sort((a, b) => b.receivedAt - a.receivedAt);
      db.close();
      resolve(rows);
    };
    req.onerror = () => {
      db.close();
      reject(req.error);
    };
  });
}

export async function saveApkToVault(record: ReceivedApkRecord, buffer: ArrayBuffer): Promise<void> {
  const db = await openVaultDb();
  await new Promise<void>((resolve, reject) => {
    const tx = db.transaction([META_STORE, BLOB_STORE], 'readwrite');
    tx.objectStore(META_STORE).put(record);
    tx.objectStore(BLOB_STORE).put({ id: record.id, fileName: record.fileName, data: buffer });
    tx.oncomplete = () => resolve();
    tx.onerror = () => reject(tx.error);
  });
  db.close();
}

export async function getApkBlobFromVault(id: string): Promise<ArrayBuffer | null> {
  const db = await openVaultDb();
  return new Promise((resolve, reject) => {
    const tx = db.transaction(BLOB_STORE, 'readonly');
    const req = tx.objectStore(BLOB_STORE).get(id);
    req.onsuccess = () => {
      db.close();
      const result = req.result as { id: string; data: ArrayBuffer } | undefined;
      resolve(result ? result.data : null);
    };
    req.onerror = () => {
      db.close();
      reject(req.error);
    };
  });
}

export async function deleteApkFromVault(id: string): Promise<void> {
  const db = await openVaultDb();
  await new Promise<void>((resolve, reject) => {
    const tx = db.transaction([META_STORE, BLOB_STORE], 'readwrite');
    tx.objectStore(META_STORE).delete(id);
    tx.objectStore(BLOB_STORE).delete(id);
    tx.oncomplete = () => resolve();
    tx.onerror = () => reject(tx.error);
  });
  db.close();
}

export async function clearVault(): Promise<void> {
  const db = await openVaultDb();
  await new Promise<void>((resolve, reject) => {
    const tx = db.transaction([META_STORE, BLOB_STORE], 'readwrite');
    tx.objectStore(META_STORE).clear();
    tx.objectStore(BLOB_STORE).clear();
    tx.oncomplete = () => resolve();
    tx.onerror = () => reject(tx.error);
  });
  db.close();
}

/**
 * Drains any .apk files intercepted by the Service Worker's /share-target endpoint.
 */
export async function drainPendingShareFiles(): Promise<PendingSharedFile[]> {
  return new Promise((resolve) => {
    const openReq = indexedDB.open(SHARE_DB_NAME, 1);
    openReq.onupgradeneeded = () => {
      const db = openReq.result;
      if (!db.objectStoreNames.contains(SHARE_STORE_NAME)) {
        db.createObjectStore(SHARE_STORE_NAME, { keyPath: 'id', autoIncrement: true });
      }
    };
    openReq.onerror = () => resolve([]);
    openReq.onsuccess = () => {
      const db = openReq.result;
      if (!db.objectStoreNames.contains(SHARE_STORE_NAME)) {
        db.close();
        resolve([]);
        return;
      }
      const tx = db.transaction(SHARE_STORE_NAME, 'readwrite');
      const store = tx.objectStore(SHARE_STORE_NAME);
      const getReq = store.getAll();
      getReq.onsuccess = () => {
        const items = (getReq.result as PendingSharedFile[]) || [];
        if (items.length > 0) {
          store.clear();
        }
        tx.oncomplete = () => {
          db.close();
          resolve(items);
        };
      };
      getReq.onerror = () => {
        db.close();
        resolve([]);
      };
    };
  });
}
