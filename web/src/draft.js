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

const pendingCreatesKey = owner => `moerise.pending-creates:${encodeURIComponent(owner)}`;

export function readPendingCreates(owner) {
  if (!owner) return [];
  try {
    const items = JSON.parse(localStorage.getItem(pendingCreatesKey(owner)));
    return Array.isArray(items) ? items.filter(item =>
      typeof item?.key === 'string' && item.key && typeof item.content === 'string' && item.content.trim()) : [];
  } catch { return []; }
}

export function updatePendingCreates(owner, { add, remove, clear = false }) {
  if (!owner) return;
  const key = pendingCreatesKey(owner);
  if (clear) {
    localStorage.removeItem(key);
    return;
  }
  if ((!add || add.attachments.length) && !remove) return;
  const entries = readPendingCreates(owner).filter(item => item.key !== remove && item.key !== add?.key);
  if (add && !add.attachments.length) entries.push({ key: add.key, content: add.content });
  if (entries.length) localStorage.setItem(key, JSON.stringify(entries));
  else localStorage.removeItem(key);
}

export function restorePendingCreate({ key, content }) {
  const attachments = Object.freeze([]);
  return Object.freeze({ key, content, attachments, body: Object.freeze({ content, attachments }) });
}
export const attachmentLimit = 8 * 1024 * 1024;
export const attachmentCountLimit = 10;
export const rejectedDraft = code => [
  'INVALID_ARGUMENT', 'UNSUPPORTED_MEDIA_TYPE', 'ATTACHMENT_REFERENCED', 'ATTACHMENT_DELETE_REJECTED', 'ATTACHMENT_QUOTA',
].includes(code);
const byteSize = item => Math.floor(item.content.length * 3 / 4) -
  (item.content.endsWith('==') ? 2 : item.content.endsWith('=') ? 1 : 0);

export function validateAttachments(attachments) {
  if (attachments.length > attachmentCountLimit) {
    throw Object.assign(new Error(l("最多添加 10 个附件。")), { code: 'ATTACHMENT_COUNT' });
  }
  if (attachments.some(item => byteSize(item) === 0)) {
    throw Object.assign(new Error(l("请选择非空附件。")), { code: 'ATTACHMENT_EMPTY' });
  }
  const bytes = attachments.reduce((sum, item) => sum + byteSize(item), 0);
  if (bytes > attachmentLimit) {
    throw Object.assign(new Error(l("新增附件总大小不能超过 8 MiB。")), { code: 'ATTACHMENT_SIZE' });
  }
}

export async function readAttachments(files, existing = []) {
  if (files.length + existing.length > attachmentCountLimit) {
    throw Object.assign(new Error(l("最多添加 10 个附件。")), { code: 'ATTACHMENT_COUNT' });
  }
  validateAttachments(existing);
  const additions = Array.from(files);
  if (additions.some(file => file.size === 0)) {
    throw Object.assign(new Error(l("请选择非空附件。")), { code: 'ATTACHMENT_EMPTY' });
  }
  const existingBytes = existing.reduce((sum, item) => sum + byteSize(item), 0);
  if (additions.reduce((sum, file) => sum + file.size, existingBytes) > attachmentLimit) {
    throw Object.assign(new Error(l("新增附件总大小不能超过 8 MiB。")), { code: 'ATTACHMENT_SIZE' });
  }
  const result = [];
  for (const file of additions) {
    const bytes = new Uint8Array(await file.arrayBuffer());
    let binary = '';
    for (let i = 0; i < bytes.length; i += 8192) binary += String.fromCharCode(...bytes.subarray(i, i + 8192));
    result.push({ filename: file.name, type: file.type || 'application/octet-stream', content: btoa(binary) });
  }
  validateAttachments([...existing, ...result]);
  return result;
}

export class Draft {
  content = '';
  attachments = [];
  pending = null;

  get locked() {
    return !!this.pending;
  }

  begin(extra = {}, { retained = 0 } = {}) {
    if (!this.pending) {
      if (!this.content.trim() && !this.attachments.length && !retained) {
        throw Object.assign(new Error(l("请写下正文或添加附件。")), { code: 'CONTENT_EMPTY' });
      }
      if (new TextEncoder().encode(this.content).length > 65536) {
        throw Object.assign(new Error(l("正文不能超过 64 KiB。")), { code: 'CONTENT_TOO_LARGE' });
      }
      validateAttachments(this.attachments);
      const attachments = Object.freeze(this.attachments.map(item => Object.freeze({ ...item })));
      const body = Object.freeze({
        ...extra, content: this.content, attachments,
        ...(extra.remove_attachments ? { remove_attachments: Object.freeze([...extra.remove_attachments]) } : {}),
      });
      this.pending = Object.freeze({ key: crypto.randomUUID(), content: this.content, attachments, body });
    }
    return this.pending;
  }

  confirm(attempt) {
    if (this.pending !== attempt) return;
    if (this.content === attempt.content) this.content = '';
    if (JSON.stringify(this.attachments) === JSON.stringify(attempt.attachments)) this.attachments = [];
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
