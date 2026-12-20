/// <reference lib="webworker" />

import { precacheAndRoute, cleanupOutdatedCaches } from 'workbox-precaching';

declare let self: ServiceWorkerGlobalScope & {
  __WB_MANIFEST: Array<{ url: string; revision: string | null }>;
};

cleanupOutdatedCaches();
precacheAndRoute(self.__WB_MANIFEST || [], {
  ignoreURLParametersMatching: [/.*/],
});

const SHARE_DB_NAME = 'quickapk-share-inbox';
const SHARE_STORE_NAME = 'pending-files';

function openShareDb(): Promise<IDBDatabase> {
  return new Promise((resolve, reject) => {
    const request = indexedDB.open(SHARE_DB_NAME, 1);
    request.onupgradeneeded = () => {
      const db = request.result;
      if (!db.objectStoreNames.contains(SHARE_STORE_NAME)) {
        db.createObjectStore(SHARE_STORE_NAME, { keyPath: 'id', autoIncrement: true });
      }
    };
    request.onsuccess = () => resolve(request.result);
    request.onerror = () => reject(request.error);
  });
}

async function storePendingShare(files: File[], title?: string, text?: string): Promise<number> {
  const db = await openShareDb();
  const tx = db.transaction(SHARE_STORE_NAME, 'readwrite');
  const store = tx.objectStore(SHARE_STORE_NAME);

  let count = 0;
  for (const file of files) {
    const buffer = await file.arrayBuffer();
    store.add({
      name: file.name || 'shared-package.apk',
      type: file.type || 'application/vnd.android.package-archive',
      size: file.size,
      lastModified: file.lastModified || Date.now(),
      receivedAt: Date.now(),
      sourceTitle: title || '',
      sourceText: text || '',
      data: buffer,
    });
    count += 1;
  }

  await new Promise<void>((resolve, reject) => {
    tx.oncomplete = () => resolve();
    tx.onerror = () => reject(tx.error);
  });

  db.close();
  return count;
}

self.addEventListener('fetch', (event) => {
  const url = new URL(event.request.url);
  if (event.request.method === 'POST' && url.pathname.endsWith('/share-target')) {
    event.respondWith(
      (async () => {
        const baseScope = self.registration?.scope || `${url.origin}/`;
        try {
          const formData = await event.request.formData();
          const rawFiles = formData.getAll('apk');
          const files = rawFiles.filter((entry): entry is File => entry instanceof File);
          const title = formData.get('title')?.toString() || '';
          const text = formData.get('text')?.toString() || '';

          if (files.length > 0) {
            const count = await storePendingShare(files, title, text);
            return Response.redirect(new URL(`?shared=${count}`, baseScope).toString(), 303);
          }
          return Response.redirect(new URL('?shared=0', baseScope).toString(), 303);
        } catch {
          return Response.redirect(new URL('?shared=error', baseScope).toString(), 303);
        }
      })()
    );
  }
});

self.addEventListener('install', () => {
  self.skipWaiting();
});

self.addEventListener('activate', (event) => {
  event.waitUntil(self.clients.claim());
});
