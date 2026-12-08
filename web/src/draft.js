import { l } from './i18n.js';

function draftKey(owner, name) {
  return `moerise.draft:${encodeURIComponent(owner)}${name ? `:${encodeURIComponent(name)}` : ''}`;
}

export function readDraft(owner, name) {
  if (!owner) return null;
  try {
    const value = localStorage.getItem(draftKey(owner, name));
    if (!name || value === null) return value;
    const draft = JSON.parse(value);
    return typeof draft?.content === 'string' && typeof draft.baselineSourceHash === 'string' ? draft : null;
  } catch { return null; }
}

export function writeDraft(owner, name, value) {
  if (!owner) return;
  try {
    const key = draftKey(owner, name);
    if (value == null || value === '') localStorage.removeItem(key);
    else localStorage.setItem(key, name ? JSON.stringify(value) : value);
  } catch {}
}

const composerDraftStateKey = owner => `moerise.composer-draft.v1:${encodeURIComponent(owner)}`;
const pendingCreatesPrefix = owner => `moerise.pending-creates:${encodeURIComponent(owner)}:`;
const pendingCreateKey = (owner, key) => pendingCreatesPrefix(owner) + encodeURIComponent(key);

function readComposerDraft(owner, stateKey) {
  const content = readDraft(owner);
  if (content === null) return null;
  try {
    const state = JSON.parse(localStorage.getItem(stateKey));
    if (state?.content === content && typeof state.key === 'string') return { key: state.key, content };
  } catch {}
  return { key: null, content };
}

export async function withComposerDraft(owner, operation) {
  if (!owner) return;
  const textKey = draftKey(owner), stateKey = composerDraftStateKey(owner);
  return navigator.locks.request(stateKey, () => operation({
    read: () => readComposerDraft(owner, stateKey),
    write(draft) {
      let textWritten = false;
      try {
        localStorage.setItem(textKey, draft.content);
        textWritten = true;
        localStorage.setItem(stateKey, JSON.stringify(draft));
        return draft;
      } catch (err) {
        if (err.name !== 'QuotaExceededError') throw err;
        if (textWritten) {
          const saved = readComposerDraft(owner, stateKey);
          if (saved?.key === null) return saved;
        }
      }
    },
    clear() {
      try {
        localStorage.removeItem(textKey);
        localStorage.removeItem(stateKey);
        return null;
      } catch {}
    },
  }));
}

export function writeComposerDraft(owner, draft) {
  return withComposerDraft(owner, ({ write, clear }) => draft?.content ? write(draft) : clear()).catch(() => {});
}

export function readPendingCreates(owner) {
  if (!owner) return [];
  try {
    const prefix = pendingCreatesPrefix(owner);
    return Object.keys(localStorage).filter(key => key.startsWith(prefix)).flatMap(storageKey => {
      try {
        const content = localStorage.getItem(storageKey), key = decodeURIComponent(storageKey.slice(prefix.length));
        return key && content?.trim() ? [{ key, content }] : [];
      } catch { return []; }
    });
  } catch { return []; }
}

export function updatePendingCreates(owner, { add, remove, clear = false }) {
  if (!owner) return;
  if (clear) {
    const prefix = pendingCreatesPrefix(owner);
    for (const key of Object.keys(localStorage)) {
      if (key.startsWith(prefix)) localStorage.removeItem(key);
    }
    return;
  }
  let persisted = true;
  try {
    if (add && !add.attachments.length) localStorage.setItem(pendingCreateKey(owner, add.key), add.content);
  } catch (err) {
    if (err.name !== 'QuotaExceededError') throw err;
    persisted = false;
  }
  if (remove) localStorage.removeItem(pendingCreateKey(owner, remove));
  return persisted;
}

export function restorePendingCreate({ key, content }) {
  return Object.freeze({ key, content, attachments: Object.freeze([]), body: Object.freeze({ content }) });
}
export const rejectedDraft = code => [
  'INVALID_ARGUMENT', 'NOTE_REQUEST_TOO_LARGE', 'UNSUPPORTED_MEDIA_TYPE', 'ATTACHMENT_REFERENCED', 'ATTACHMENT_DELETE_REJECTED', 'ATTACHMENT_QUOTA',
].includes(code);

export function readAttachments(files) {
  const attachments = Array.from(files);
  if (attachments.some(file => file.size === 0)) {
    throw Object.assign(new Error(l("请选择非空附件。")), { code: 'ATTACHMENT_EMPTY' });
  }
  return attachments;
}

export class Draft {
  content = '';
  attachments = [];
  pending = null;

  get locked() {
    return !!this.pending;
  }

  begin(extra = {}, { retained = 0, key } = {}) {
    if (!this.pending) {
      if (!this.content.trim() && !this.attachments.length && !retained) {
        throw Object.assign(new Error(l("请写下正文或添加附件。")), { code: 'CONTENT_EMPTY' });
      }
      const attachments = Object.freeze([...this.attachments]);
      const body = Object.freeze({
        ...extra, content: this.content,
        ...(extra.remove_attachments ? { remove_attachments: Object.freeze([...extra.remove_attachments]) } : {}),
      });
      this.pending = Object.freeze({ key: key ?? crypto.randomUUID(), content: this.content, attachments, body });
    }
    return this.pending;
  }

  confirm(attempt) {
    if (this.pending !== attempt) return;
    if (this.content === attempt.content) this.content = '';
    if (this.attachments.length === attempt.attachments.length && this.attachments.every((file, i) => file === attempt.attachments[i])) this.attachments = [];
    this.pending = null;
  }

  reject(attempt, code) {
    if (this.pending !== attempt) return;
    if (rejectedDraft(code)) {
      this.abandon();
    }
  }

  abandon() {
    this.pending = null;
  }

  clear() {
    this.content = '';
    this.attachments = [];
    this.pending = null;
  }
}
