const databaseName = 'moerise.image-cache.v1';
const storeName = 'blobs';
const metaKey = '__meta__';
const maxBytes = 256 * 1024 * 1024;
const maxMemoryURLs = 256;
const rasterHeader = /^image\/(?:png|jpeg|gif|webp|avif)\b/i;

function entryID(accountKey, attachmentName) {
  return JSON.stringify([accountKey, attachmentName]);
}

export function createImageCache({ onUnauthorized } = {}) {
  let database = null;
  let accountKey = null;
  let cacheEpoch = '';
  let generation = 0;
  let enabled = false;
  let online = true;
  const objectURLs = new Map(); // attachmentName -> { url, size, width, height }
  const sizes = new Map();      // attachmentName -> [width, height]
  const pending = new Map();    // attachmentName -> Promise
  const controllers = new Map(); // attachmentName -> AbortController
  const versions = new Map();   // attachmentName -> number
  const onlineWaiters = new Set();

  function attachmentVersion(name) {
    return versions.get(name) || 0;
  }

  function bumpAttachment(name) {
    versions.set(name, (versions.get(name) || 0) + 1);
    const ctrl = controllers.get(name);
    if (ctrl) {
      controllers.delete(name);
      try { ctrl.abort(); } catch {}
    }
    pending.delete(name);
  }

  function flushOnlineWaiters() {
    for (const wake of [...onlineWaiters]) {
      onlineWaiters.delete(wake);
      wake();
    }
  }

  function waitForOnline(expectedGen, signal) {
    if (online || generation !== expectedGen || signal?.aborted) return Promise.resolve();
    return new Promise(resolve => {
      const done = () => {
        onlineWaiters.delete(done);
        signal?.removeEventListener('abort', done);
        resolve();
      };
      onlineWaiters.add(done);
      signal?.addEventListener('abort', done, { once: true });
    });
  }

  function open() {
    if (typeof indexedDB === 'undefined') return Promise.resolve(null);
    return database ||= new Promise((resolve, reject) => {
      try {
        const request = indexedDB.open(databaseName, 1);
        request.onupgradeneeded = () => {
          const store = request.result.createObjectStore(storeName, { keyPath: 'id' });
          store.createIndex('by_account', 'accountKey', { unique: false });
          store.createIndex('by_access', 'lastAccess', { unique: false });
        };
        request.onsuccess = () => resolve(request.result);
        request.onerror = request.onblocked = () => reject(request.error);
      } catch (err) {
        reject(err);
      }
    }).catch(() => null);
  }

  async function transact(mode, action) {
    const db = await open();
    if (!db) return null;
    try {
      return await new Promise((resolve, reject) => {
        const tx = db.transaction(storeName, mode);
        let result;
        tx.oncomplete = () => resolve(result);
        tx.onabort = tx.onerror = () => reject(tx.error);
        action(tx.objectStore(storeName), value => { result = value; });
      });
    } catch {
      return null;
    }
  }

  function revokeAllMemory() {
    for (const ctrl of controllers.values()) {
      try { ctrl.abort(); } catch {}
    }
    controllers.clear();
    for (const entry of objectURLs.values()) {
      try { URL.revokeObjectURL(entry.url); } catch {}
    }
    objectURLs.clear();
    sizes.clear();
    pending.clear();
    versions.clear();
    flushOnlineWaiters();
  }

  function rememberObjectURL(attachmentName, blob, width = 0, height = 0) {
    const existing = objectURLs.get(attachmentName);
    if (existing) {
      if (width > 0 && height > 0) {
        existing.width = width;
        existing.height = height;
        sizes.set(attachmentName, [width, height]);
      }
      objectURLs.delete(attachmentName);
      objectURLs.set(attachmentName, existing);
      return existing.url;
    }
    const url = URL.createObjectURL(blob);
    objectURLs.set(attachmentName, { url, size: blob.size || 0, width, height });
    if (width > 0 && height > 0) sizes.set(attachmentName, [width, height]);
    while (objectURLs.size > maxMemoryURLs) {
      let evicted = false;
      for (const [candidateKey, candidate] of objectURLs) {
        if (candidateKey === attachmentName) continue;
        const inUse = typeof document !== 'undefined' && !!document.querySelector(`img[src="${candidate.url}"]`);
        if (inUse) continue;
        objectURLs.delete(candidateKey);
        try { URL.revokeObjectURL(candidate.url); } catch {}
        evicted = true;
        break;
      }
      if (!evicted) break;
    }
    return url;
  }

  async function enforceQuota(currentGen) {
    await transact('readwrite', store => {
      const req = store.index('by_access').openCursor();
      const entries = [];
      let total = 0;
      req.onsuccess = () => {
        if (generation !== currentGen) return;
        const cursor = req.result;
        if (cursor) {
          const val = cursor.value;
          if (val?.id === metaKey) { cursor.continue(); return; }
          const sz = Number(val?.size) || val?.blob?.size || 0;
          total += sz;
          entries.push({ id: val.id, size: sz });
          cursor.continue();
          return;
        }
        for (const item of entries) {
          if (total <= maxBytes) break;
          store.delete(item.id);
          total -= item.size;
        }
      };
    });
  }

  async function readFromDisk(key, attachmentName, expectedEpoch, expectedGen) {
    const id = entryID(key, attachmentName);
    const record = await transact('readonly', (store, done) => {
      const req = store.get(id);
      req.onsuccess = () => done(req.result);
    });
    if (generation !== expectedGen || accountKey !== key || cacheEpoch !== expectedEpoch) return null;
    if (!record || record.epoch !== expectedEpoch || !(record.blob instanceof Blob)) return null;
    const url = rememberObjectURL(attachmentName, record.blob, record.width || 0, record.height || 0);
    // Touch lastAccess asynchronously
    transact('readwrite', store => {
      const req = store.get(id);
      req.onsuccess = () => {
        if (generation !== expectedGen || !req.result) return;
        store.put({ ...req.result, lastAccess: Date.now() });
      };
    }).catch(() => {});
    return { src: url, width: record.width || 0, height: record.height || 0, fromCache: true };
  }

  async function writeToDisk(key, attachmentName, expectedEpoch, expectedGen, expectedVer, blob, width = 0, height = 0) {
    if (!blob || blob.size > maxBytes) return;
    const id = entryID(key, attachmentName);
    await transact('readwrite', store => {
      const metaReq = store.get(metaKey);
      metaReq.onsuccess = () => {
        if (generation !== expectedGen || accountKey !== key || cacheEpoch !== expectedEpoch ||
            attachmentVersion(attachmentName) !== expectedVer) return;
        const meta = metaReq.result;
        if (meta && (meta.accountKey !== key || meta.epoch !== expectedEpoch)) return;
        store.put({
          id,
          accountKey: key,
          attachmentName,
          epoch: expectedEpoch,
          blob,
          width,
          height,
          size: blob.size,
          lastAccess: Date.now(),
        });
      };
    });
    if (generation === expectedGen) await enforceQuota(expectedGen);
  }

  return {
    get active() { return enabled && !!accountKey; },
    setOnline(next) {
      const value = !!next;
      if (online === value) return;
      online = value;
      if (online) flushOnlineWaiters();
    },
    configure(key, epoch, allowPersist = true) {
      const nextKey = allowPersist && key ? key : null;
      const nextEpoch = nextKey ? (epoch || '') : '';
      if (nextKey === accountKey && nextEpoch === cacheEpoch && enabled === (allowPersist && !!nextKey)) return;
      generation++;
      revokeAllMemory();
      accountKey = nextKey;
      cacheEpoch = nextEpoch;
      enabled = allowPersist && !!nextKey;
      if (enabled) {
        const expectedGen = generation;
        transact('readwrite', store => {
          if (generation !== expectedGen) return;
          store.put({ id: metaKey, accountKey: nextKey, epoch: nextEpoch });
        }).catch(() => {});
      }
    },
    async invalidate() {
      generation++;
      accountKey = null;
      cacheEpoch = '';
      enabled = false;
      revokeAllMemory();
      await transact('readwrite', store => store.clear());
    },
    peekURL(attachmentName) {
      if (!enabled || !accountKey || !attachmentName) return null;
      return objectURLs.get(attachmentName)?.url || null;
    },
    peekSize(attachmentName) {
      if (!attachmentName) return null;
      return sizes.get(attachmentName) || null;
    },
    rememberSize(attachmentName, width, height) {
      if (!attachmentName || !(width > 0) || !(height > 0)) return;
      const prev = sizes.get(attachmentName);
      if (prev && prev[0] === width && prev[1] === height) return;
      sizes.set(attachmentName, [width, height]);
      const mem = objectURLs.get(attachmentName);
      if (mem) { mem.width = width; mem.height = height; }
      if (!enabled || !accountKey) return;
      const key = accountKey, epoch = cacheEpoch, expectedGen = generation;
      const id = entryID(key, attachmentName);
      transact('readwrite', store => {
        const req = store.get(id);
        req.onsuccess = () => {
          if (generation !== expectedGen || !req.result || req.result.epoch !== epoch) return;
          if (req.result.width === width && req.result.height === height) return;
          store.put({ ...req.result, width, height });
        };
      }).catch(() => {});
    },
    async preheat(attachmentNames) {
      if (!enabled || !accountKey || !attachmentNames?.length) return;
      const key = accountKey, epoch = cacheEpoch, expectedGen = generation;
      const unique = [...new Set(attachmentNames)].filter(name => name && !objectURLs.has(name)).slice(0, 8);
      if (!unique.length) return;
      await Promise.allSettled(unique.map(name => readFromDisk(key, name, epoch, expectedGen)));
    },
    async load(attachmentName, remoteURL, { signal } = {}) {
      if (!enabled || !accountKey || !attachmentName) {
        return { src: remoteURL, width: 0, height: 0, fromCache: false };
      }
      const cachedMem = objectURLs.get(attachmentName);
      if (cachedMem) {
        return { src: cachedMem.url, width: cachedMem.width, height: cachedMem.height, fromCache: true };
      }
      const existing = pending.get(attachmentName);
      if (existing) return existing;
      const key = accountKey, epoch = cacheEpoch, expectedGen = generation, expectedVer = attachmentVersion(attachmentName);
      const task = (async () => {
        const disk = await readFromDisk(key, attachmentName, epoch, expectedGen);
        if (disk) {
          if (attachmentVersion(attachmentName) !== expectedVer) return null;
          return disk;
        }
        if (!online) {
          await waitForOnline(expectedGen, signal);
        }
        if (signal?.aborted || generation !== expectedGen || accountKey !== key || cacheEpoch !== epoch ||
            attachmentVersion(attachmentName) !== expectedVer || !online) return null;
        const ctrl = new AbortController();
        controllers.set(attachmentName, ctrl);
        const onExternalAbort = () => ctrl.abort();
        signal?.addEventListener('abort', onExternalAbort, { once: true });
        try {
          const response = await fetch(remoteURL, {
            method: 'GET',
            credentials: 'same-origin',
            cache: 'no-store',
            redirect: 'error',
            signal: ctrl.signal,
          });
          if (response.status === 401) {
            if (generation === expectedGen) onUnauthorized?.();
            throw Object.assign(new Error('Session unauthorized'), { status: 401 });
          }
          if (!response.ok) {
            throw Object.assign(new Error(`Image request failed: ${response.status}`), { status: response.status });
          }
          const contentType = response.headers.get('content-type') || '';
          if (!rasterHeader.test(contentType)) {
            throw new Error('Non-image attachment response');
          }
          const blob = await response.blob();
          if (generation !== expectedGen || accountKey !== key || cacheEpoch !== epoch ||
              attachmentVersion(attachmentName) !== expectedVer) return null;
          const src = rememberObjectURL(attachmentName, blob);
          writeToDisk(key, attachmentName, epoch, expectedGen, expectedVer, blob).catch(() => {});
          return { src, width: 0, height: 0, fromCache: false };
        } finally {
          signal?.removeEventListener('abort', onExternalAbort);
          if (controllers.get(attachmentName) === ctrl) controllers.delete(attachmentName);
        }
      })().finally(() => {
        if (pending.get(attachmentName) === task) pending.delete(attachmentName);
      });
      pending.set(attachmentName, task);
      return task;
    },
    async evict(attachmentName) {
      if (!attachmentName) return;
      bumpAttachment(attachmentName);
      const entry = objectURLs.get(attachmentName);
      if (entry) {
        objectURLs.delete(attachmentName);
        try { URL.revokeObjectURL(entry.url); } catch {}
      }
      sizes.delete(attachmentName);
      if (!accountKey) return;
      const id = entryID(accountKey, attachmentName);
      await transact('readwrite', store => store.delete(id));
    },
    async pruneMissing(validAttachmentNames) {
      if (!enabled || !accountKey || !(validAttachmentNames instanceof Set)) return;
      const key = accountKey, expectedGen = generation;
      for (const name of [...pending.keys(), ...controllers.keys()]) {
        if (!validAttachmentNames.has(name)) bumpAttachment(name);
      }
      for (const [name, entry] of [...objectURLs.entries()]) {
        if (!validAttachmentNames.has(name)) {
          bumpAttachment(name);
          objectURLs.delete(name);
          sizes.delete(name);
          try { URL.revokeObjectURL(entry.url); } catch {}
        }
      }
      await transact('readwrite', store => {
        const req = store.index('by_account').openCursor(IDBKeyRange.only(key));
        req.onsuccess = () => {
          if (generation !== expectedGen) return;
          const cursor = req.result;
          if (!cursor) return;
          if (cursor.value?.id !== metaKey && !validAttachmentNames.has(cursor.value?.attachmentName)) cursor.delete();
          cursor.continue();
        };
      });
    },
  };
}
