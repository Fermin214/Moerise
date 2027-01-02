import { validNote } from './routes.js';

const databaseName = 'moerise.note-cache.v1';
const epochKey = 'cacheEpoch';
const metadataKey = `${databaseName}.active`;

export function snapshotKey(origin, value) {
  return value?.instance_id && value.user?.name ? JSON.stringify([origin, value.instance_id, value.user.name]) : null;
}

export function cachedIdentity(snapshot) {
  return {
    instance_id: snapshot.instance_id, user: { name: snapshot.user, display_name: snapshot.display_name },
    username: snapshot.username, timezone: snapshot.timezone, expires_at: snapshot.session_expires_at,
    stargazing_enabled: snapshot.stargazing_enabled,
  };
}

export function createNoteCache(onInvalidate) {
  let database, timer = null, scheduled;
  function metadata() {
    try { return JSON.parse(localStorage.getItem(metadataKey) || '{}') || {}; }
    catch { return null; }
  }
  let cacheEpoch = metadata()?.epoch || '';
  const epochMatches = epoch => (metadata()?.epoch ?? '') === epoch;

  function remember(value) {
    try { localStorage.setItem(metadataKey, JSON.stringify(value)); return true; }
    catch { return false; }
  }
  function open() {
    return database ||= new Promise((resolve, reject) => {
      const request = indexedDB.open(databaseName, 1);
      request.onupgradeneeded = () => request.result.createObjectStore('snapshots', { keyPath: 'key' });
      request.onsuccess = () => resolve(request.result);
      request.onerror = request.onblocked = () => reject(request.error);
    });
  }
  async function transact(mode, action) {
    try {
      const db = await open();
      return await new Promise((resolve, reject) => {
        const transaction = db.transaction('snapshots', mode);
        let result;
        transaction.oncomplete = () => resolve(result);
        transaction.onabort = transaction.onerror = () => reject(transaction.error);
        action(transaction.objectStore('snapshots'), value => { result = value; });
      });
    } catch { return null; }
  }
  function cancel() {
    clearTimeout(timer); timer = null; scheduled = null;
  }
  function remoteChange() {
    const active = metadata();
    if (!active || (active.epoch || '') === cacheEpoch) return;
    cacheEpoch = active.epoch || '';
    cancel();
    onInvalidate(active.signedOut === true);
  }
  let channel;
  try {
    channel = new BroadcastChannel(databaseName);
    channel.onmessage = remoteChange;
  } catch {}
  window.addEventListener('storage', event => { if (event.key === metadataKey) remoteChange(); });

  return {
    epoch: () => cacheEpoch,
    signedOut: () => metadata()?.signedOut === true,
    key: () => metadata()?.key,
    signedIn() {
      const active = metadata();
      if (active?.signedOut && epochMatches(cacheEpoch)) remember({ ...active, signedOut: false });
    },
    async read() {
      const active = metadata(), epoch = cacheEpoch;
      if (!active?.key || !epochMatches(epoch)) return null;
      const snapshot = await transact('readonly', (store, done) => {
        const request = store.get(active.key);
        request.onsuccess = () => done(request.result);
      });
      return snapshot?.cacheEpoch === epoch && epochMatches(epoch) &&
        Date.parse(snapshot.session_expires_at) > Date.now() && Array.isArray(snapshot.notes) &&
        snapshot.notes.every(validNote) ? snapshot : null;
    },
    invalidate({ signedOut = false } = {}) {
      cancel();
      const active = metadata();
      if (!signedOut && !active?.key && !active?.epoch) return;
      const epoch = cacheEpoch = crypto.randomUUID();
      remember({ epoch, signedOut });
      channel?.postMessage(epoch);
      return transact('readwrite', store => {
        if (!epochMatches(epoch)) return;
        store.clear();
        store.put({ key: epochKey, epoch });
      });
    },
    schedule(identity, snapshot) {
      const key = snapshotKey(location.origin, identity), epoch = cacheEpoch;
      if (!key || identity.desktop_local || !(Date.parse(identity.expires_at) > Date.now()) || !epochMatches(epoch)) return;
      if (metadata()?.key !== key && !remember({ key, epoch })) return;
      scheduled = () => {
        const data = snapshot();
        if (!data || !epochMatches(epoch)) return;
        const value = {
          ...data, key, cacheEpoch: epoch, instance_id: identity.instance_id, user: identity.user.name,
          display_name: identity.user.display_name, username: identity.username, timezone: identity.timezone,
          stargazing_enabled: identity.stargazing_enabled, session_expires_at: identity.expires_at, saved_at: Date.now(),
        };
        return transact('readwrite', store => {
          const request = store.get(epochKey);
          request.onsuccess = () => {
            if (epochMatches(epoch) && (request.result?.epoch || '') === epoch) store.put(value);
          };
        });
      };
      if (timer === null) timer = setTimeout(this.flush, 300);
    },
    flush() {
      const save = scheduled;
      cancel();
      return save?.();
    },
  };
}
