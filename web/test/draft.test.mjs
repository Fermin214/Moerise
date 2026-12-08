import assert from 'node:assert/strict';
import { test } from 'node:test';
import { Draft, readAttachments, readDraft, readPendingCreates, restorePendingCreate, updatePendingCreates, withComposerDraft, writeComposerDraft, writeDraft } from '../src/draft.js';

const readComposerDraft = owner => withComposerDraft(owner, ({ read }) => read());

function mockStorage(t) {
  const previous = Object.getOwnPropertyDescriptor(globalThis, 'localStorage');
  const storage = Object.create({
    getItem(key) { return this[key] ?? null; },
    setItem(key, value) { this[key] = value; },
    removeItem(key) { delete this[key]; },
  });
  Object.defineProperty(globalThis, 'localStorage', { configurable: true, value: storage });
  t.after(() => {
    if (previous) Object.defineProperty(globalThis, 'localStorage', previous);
    else delete globalThis.localStorage;
  });
  return storage;
}

test('pending text creates persist by owner and key independently of the next draft', async t => {
  mockStorage(t);
  const model = new Draft();
  model.content = '原始正文\n';
  const original = model.begin();
  updatePendingCreates('one', { add: original });
  model.clear();
  model.content = '另一条已提交';
  const second = model.begin();
  updatePendingCreates('one', { add: second });
  updatePendingCreates('two', { add: second });
  updatePendingCreates('one', { add: { key: 'attachment', content: '图片', attachments: [{}] } });
  const next = { key: 'next', content: '下一条正在写' };
  await writeComposerDraft('one', next);
  const saved = readPendingCreates('one');
  assert.deepEqual(saved.map(restorePendingCreate), [original, second]);
  updatePendingCreates('one', { remove: original.key });
  assert.deepEqual(readPendingCreates('one'), [{ key: second.key, content: second.content }]);
  assert.deepEqual(await readComposerDraft('one'), next);
  updatePendingCreates('one', { clear: true });
  assert.deepEqual(readPendingCreates('one'), []);
  assert.deepEqual(readPendingCreates('two'), [{ key: second.key, content: second.content }]);
});

test('confirming one window’s submission preserves another window’s concurrent enqueue', t => {
  const storage = mockStorage(t);
  const first = { key: 'first', content: '第一条', attachments: [] };
  const second = { key: 'second', content: '第二条', attachments: [] };
  updatePendingCreates('one', { add: first });
  const remove = storage.removeItem.bind(storage);
  Object.defineProperty(storage, 'removeItem', { value: key => {
    updatePendingCreates('one', { add: second });
    remove(key);
  } });
  updatePendingCreates('one', { remove: first.key });
  assert.deepEqual(readPendingCreates('one'), [{ key: second.key, content: second.content }]);
});

test('a newer draft written between reading and clearing is saved after the old draft is cleared', async t => {
  const storage = mockStorage(t);
  const first = { key: 'first', content: '相同正文' }, second = { ...first, key: 'second' };
  await writeComposerDraft('one', first);
  const get = storage.getItem.bind(storage);
  let interleavedWrite;
  Object.defineProperty(storage, 'getItem', { value: key => {
    const value = get(key);
    if (key === 'moerise.composer-draft.v1:one' && !interleavedWrite) {
      interleavedWrite = writeComposerDraft('one', second);
    }
    return value;
  } });
  await withComposerDraft('one', ({ read, clear }) => {
    assert.equal(read().key, first.key);
    assert.ok(interleavedWrite);
    clear();
  });
  await interleavedWrite;
  assert.deepEqual(await readComposerDraft('one'), second);
});

test('the old draft reader sees pure text and old-page edits are restored without a stale key', async t => {
  mockStorage(t);
  const oldText = '{"key":"旧正文","content":"原样保留"}';
  writeDraft('one', null, oldText);
  assert.deepEqual(await readComposerDraft('one'), { key: null, content: oldText });
  const first = { key: 'first', content: '  新版草稿\n第二行  ' };
  await writeComposerDraft('one', first);
  assert.equal(readDraft('one'), first.content);
  assert.deepEqual(await readComposerDraft('one'), first);
  writeDraft('one', null, oldText);
  assert.deepEqual(await readComposerDraft('one'), { key: null, content: oldText });
});

test('composer persistence reports the text that was written when draft metadata runs out of space', async t => {
  const storage = mockStorage(t);
  const original = { key: 'first', content: '原稿' };
  await writeComposerDraft('one', original);
  const set = storage.setItem.bind(storage);
  Object.defineProperty(storage, 'setItem', { value: (key, value) => {
    if (key === 'moerise.composer-draft.v1:one') throw new DOMException('Storage is full', 'QuotaExceededError');
    set(key, value);
  } });
  assert.equal(await writeComposerDraft('one', { key: 'second', content: original.content }), undefined);
  assert.deepEqual(await readComposerDraft('one'), original);
  const textOnly = { key: null, content: '新正文' };
  assert.deepEqual(await writeComposerDraft('one', { ...textOnly, key: 'third' }), textOnly);
  assert.deepEqual(await readComposerDraft('one'), textOnly);
});

test('unknown results and edited text keep the same original content/key pair', () => {
  const draft = new Draft();
  const original = '  第一行\n\n#标签 #第二个标签\n  ';
  draft.content = original;
  const first = draft.begin();
  assert.equal(first.content, original);
  assert.ok(first.key);
  draft.content = '用户修改后的新文字';
  const retry = draft.begin();
  assert.equal(retry, first);
  assert.equal(retry.content, original);
  assert.equal(retry.key, first.key);
  assert.ok(Object.isFrozen(first));
  draft.confirm(retry);
  assert.equal(draft.pending, null);
  assert.equal(draft.content, '用户修改后的新文字');
  assert.notEqual(draft.begin().key, first.key);
});

test('only confirmation or explicit abandonment permits a new key', () => {
  const draft = new Draft();
  draft.content = '正文';
  const first = draft.begin();
  assert.equal(draft.begin(), first);
  draft.abandon();
  assert.equal(draft.content, '正文');
  const second = draft.begin();
  assert.notEqual(second.key, first.key);
  draft.confirm(first);
  assert.equal(draft.pending, second);
  draft.confirm(second);
  assert.equal(draft.content, '');
  assert.equal(draft.pending, null);
});

test('correctable rejection unlocks the original text for editing', () => {
  for (const code of ['INVALID_ARGUMENT', 'UNSUPPORTED_MEDIA_TYPE', 'ATTACHMENT_REFERENCED', 'ATTACHMENT_DELETE_REJECTED', 'ATTACHMENT_QUOTA']) {
    const draft = new Draft();
    draft.content = '原文';
    const attempt = draft.begin();
    draft.reject(attempt, 'WRITE_OUTCOME_UNKNOWN');
    assert.equal(draft.begin(), attempt);
    assert.equal(draft.locked, true);
    draft.reject(attempt, code);
    assert.equal(draft.pending, null);
    assert.equal(draft.locked, false);
    assert.equal(draft.content, '原文');
    draft.content = '修改后的正文';
    const next = draft.begin();
    assert.notEqual(next.key, attempt.key);
    assert.equal(next.content, '修改后的正文');
    draft.reject(attempt, code);
    assert.equal(draft.pending, next);
    assert.equal(draft.locked, true);
  }
});

test('conflicts and unknown outcomes keep the original text locked and retry the same submission', () => {
  for (const code of [
    'WRITE_CONFLICT', 'SOURCE_NOT_FOUND', 'IDEMPOTENCY_CONFLICT', 'UPSTREAM_REQUEST_REJECTED',
    'WRITE_OUTCOME_UNKNOWN', 'NETWORK_ERROR', 'REQUEST_TIMEOUT', 'SESSION_UNAUTHORIZED',
    'NOTE_SAVE_UNCONFIRMED', 'NEW_BACKEND_ERROR', undefined,
  ]) {
    const draft = new Draft();
    const original = '  原文\n#标签\n  ';
    draft.content = original;
    const attempt = draft.begin();
    for (let retry = 0; retry < 2; retry++) {
      draft.reject(attempt, code);
      assert.equal(draft.locked, true);
      assert.equal(draft.content, original);
      assert.equal(draft.pending, attempt);
      assert.equal(draft.pending.key, attempt.key);
      assert.equal(draft.pending.content, original);
      assert.equal(draft.begin(), attempt);
      assert.ok(Object.isFrozen(attempt));
    }
  }
});

test('rejects whitespace-only content and freezes long text', () => {
  const draft = new Draft();
  draft.content = ' \n\t ';
  assert.throws(() => draft.begin());
  assert.equal(draft.pending, null);
  draft.content = '中文长摘'.repeat(46_000);
  assert.equal(draft.begin().content, draft.content);
});

test('attachment-only submissions freeze original files independently of later selection', () => {
  const draft = new Draft();
  const original = new File(['原件'], '原文件.txt', { type: 'text/plain' });
  const replacement = new File(['new'], '另一个文件.txt');
  draft.attachments = [original];
  const first = draft.begin();
  draft.attachments[0] = replacement;
  draft.reject(first, 'WRITE_OUTCOME_UNKNOWN');
  assert.equal(draft.begin(), first);
  assert.equal(first.attachments[0], original);
  assert.deepEqual(first.body, { content: '' });
  assert.ok(Object.isFrozen(first.attachments));
  draft.confirm(first);
  assert.equal(draft.attachments[0], replacement);
});

test('editing attachment-only notes preserves source version and removal list on retry', () => {
  const draft = new Draft();
  const remove = ['attachments/a'];
  const first = draft.begin({ source_hash: 'v1', remove_attachments: remove }, { retained: 1 });
  remove.push('attachments/b');
  assert.deepEqual(first.body.remove_attachments, ['attachments/a']);
  assert.equal(draft.begin({ source_hash: 'v2' }), first);
  assert.equal(first.body.source_hash, 'v1');
  draft.clear();
  assert.equal(draft.pending, null);
  assert.deepEqual(draft.attachments, []);
  assert.equal(draft.content, '');
  assert.throws(() => draft.begin(), /正文或添加附件/);
});

test('removing every existing attachment can leave an unmodified plain-text body', () => {
  const draft = new Draft();
  draft.content = '  只保留正文\n#原生标签  \n';
  const attempt = draft.begin({ source_hash: 'source-v1', remove_attachments: ['attachments/only'] });
  assert.equal(attempt.body.content, '  只保留正文\n#原生标签  \n');
  assert.deepEqual(attempt.attachments, []);
  assert.deepEqual(attempt.body.remove_attachments, ['attachments/only']);
  draft.confirm(attempt);
  assert.equal(draft.content, '');
  const empty = new Draft();
  assert.throws(() => empty.begin({ source_hash: 'v1', remove_attachments: ['attachments/only'] }), /正文或添加附件/);
});

test('file selection retains large original files and rejects empty files', () => {
  const large = new File([new Uint8Array(12 * 1024 * 1024)], 'large.bin');
  const files = Array(11).fill(large);
  large.arrayBuffer = () => { throw new Error('File must stay unread until upload'); };
  const draft = new Draft();
  draft.attachments = readAttachments(files);
  assert.equal(draft.begin().attachments[10], large);
  assert.throws(() => readAttachments([new File([], 'empty.bin')]), err => err.code === 'ATTACHMENT_EMPTY');
});
