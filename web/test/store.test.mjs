import assert from 'node:assert/strict';
import { test } from 'node:test';
import { createNoteStore } from '../src/store.js';

const note = (name, revision, extra) => ({
  name: `memos/${name}`, revision, source_hash: `${name}-${revision}`,
  create_time: '2026-10-31T23:50:00Z', content: `正文 ${revision}`,
  state: 'NORMAL', tags: ['纸张'], ...extra,
});
const page = (mode, next_cursor, items = [], extra) => ({
  mode, next_cursor, items, has_more: false, deleted: [], sync_generation: 'original', ...extra,
});
const cursorOf = path => new URL(path, 'https://notes.example').searchParams.get('cursor');

test('writing tags weight recent normal notes, break ties by time and name, and expire recency', () => {
  const now = Date.parse('2026-11-20T00:00:00Z');
  const store = createNoteStore({ request() { assert.fail('writing tags use the local replica'); } });
  for (const name of ['old1', 'old2', 'old3', 'old4', 'old5']) {
    store.applyNote(note(name, 1, { tags: ['高频'] }));
  }
  store.applyNote(note('recent', 1, { update_time: '2026-11-19T00:00:00Z', tags: ['zeta', 'alpha', 'alpha'] }));
  store.applyNote(note('older', 1, { update_time: '2026-11-08T00:00:00Z', tags: ['次近'] }));
  store.applyNote(note('archive', 1, { state: 'ARCHIVED', update_time: '2026-11-20T00:00:00Z', tags: ['归档'] }));
  assert.deepEqual(store.selectWritingTags(now), ['高频', 'alpha', 'zeta', '次近']);
  store.applyNote(note('edit', 1, { update_time: '2026-11-19T00:00:00Z', tags: ['alpha'] }));
  assert.deepEqual(store.selectWritingTags(now), ['alpha', '高频', 'zeta', '次近']);
  assert.deepEqual(store.selectWritingTags(now + 14 * 86400000), ['高频', 'alpha', 'zeta', '次近']);
});

test('hydration displays its first page and keeps one total order across states and timestamps', async () => {
  const gate = Promise.withResolvers(), partial = Promise.withResolvers(), calls = [];
  const older = note('z', 1, { create_time: '2026-10-31T23:50:00.000001Z' });
  const newer = note('a', 1, { create_time: '2026-10-31T23:50:00.000002Z', tags: ['纸张', '标签'] });
  const tie = note('b', 1, { create_time: '2026-11-01T01:50:00.000002+02:00' });
  const archive = note('archived', 1, { state: 'ARCHIVED' });
  const store = createNoteStore({
    request(path) {
      assert.equal(new URL(path, 'https://notes.example').searchParams.get('limit'), '200');
      calls.push(cursorOf(path));
      if (!cursorOf(path)) return page('full', 'first', [tie, archive], { has_more: true });
      if (cursorOf(path) === 'first') return gate.promise;
      return page('delta', 'done');
    },
    onChange() { partial.resolve(); },
  });
  const loaded = store.sync();
  await partial.promise;
  assert.equal(store.hydrated, false);
  assert.equal(store.getNote(tie.name), tie);
  gate.resolve(page('full', 'second', [older, newer]));
  await loaded;
  assert.equal(store.hydrated, true);
  assert.deepEqual(calls, [null, 'first', 'second']);
  assert.deepEqual(store.selectNotes({ state: 'NORMAL' }), [tie, newer, older]);
  assert.deepEqual(store.selectNotes({ state: 'NORMAL', tags: ['纸张', '标签'], query: '正文',
    date: '2026-11-01', timezone: 'Asia/Hong_Kong' }), [newer]);
  assert.deepEqual(store.selectCalendar('NORMAL', '2026-11', 'Asia/Hong_Kong'), [{ date: '2026-11-01', count: 3 }]);
  assert.deepEqual(store.selectCalendarMonths('NORMAL', 2026, 'Asia/Hong_Kong'), new Map([[11, 3]]));
  assert.deepEqual(store.selectCalendarMonths('NORMAL', 2026, 'UTC'), new Map([[10, 3]]));
  assert.deepEqual(store.selectCalendarYears('NORMAL', 'Asia/Hong_Kong'), new Map([[2026, 3]]));
  store.setOptimistic(newer.name, { ...newer, create_time: '2025-12-31T15:00:00Z' });
  assert.deepEqual(store.selectCalendarYears('NORMAL', 'Asia/Hong_Kong'), new Map([[2026, 2], [2025, 1]]));
  store.setOptimistic(older.name, null);
  assert.deepEqual(store.selectCalendarMonths('NORMAL', 2026, 'Asia/Hong_Kong'), new Map([[11, 1]]));
  store.clearOptimistic(newer.name);
  store.clearOptimistic(older.name);
  assert.deepEqual(store.selectCalendarYears('NORMAL', 'Asia/Hong_Kong'), new Map([[2026, 3]]));
  assert.deepEqual(store.selectTags('ARCHIVED'), [{ tag: '纸张', count: 1 }]);
});

test('a local receipt during the last delta page discards the whole batch and retries the original cursor', async () => {
  const old = note('restored', 1), restored = note('restored', 8), neighbor = note('neighbor', 2);
  const lastPage = Promise.withResolvers(), reachedLastPage = Promise.withResolvers(), retry = Promise.withResolvers();
  const calls = [];
  const store = createNoteStore({ request(path) {
    const cursor = cursorOf(path);
    calls.push(cursor);
    if (!cursor) return page('full', 'full', [old]);
    if (cursor === 'full') return page('delta', 'clean');
    if (cursor === 'old-batch') { reachedLastPage.resolve(); return lastPage.promise; }
    if (calls.filter(value => value === 'clean').length === 1) {
      return page('delta', 'old-batch', [neighbor], { has_more: true });
    }
    return retry.promise;
  } });
  await store.sync();
  const synced = store.sync();
  await reachedLastPage.promise;
  assert.equal(store.cursor, 'clean');
  assert.equal(store.getNote(neighbor.name), undefined);
  store.applyNote(restored);
  lastPage.resolve(page('delta', 'late', [], { deleted: [restored.name] }));
  await new Promise(resolve => setImmediate(resolve));
  assert.equal(store.cursor, 'clean');
  assert.equal(store.getNote(restored.name), restored);
  retry.resolve(page('delta', 'fresh', [old, neighbor]));
  await synced;
  assert.equal(store.getNote(restored.name), restored);
  assert.equal(store.getNote(neighbor.name), neighbor);
  assert.deepEqual(calls.slice(-3), ['clean', 'old-batch', 'clean']);
});

test('a held silent publication retries from its original cursor after a local write', async () => {
  const previous = note('same', 1), local = note('same', 3), remote = note('external', 1);
  const waiting = Promise.withResolvers(), reached = Promise.withResolvers();
  const changes = [];
  let reads = 0;
  const store = createNoteStore({
    request(path) {
      const cursor = cursorOf(path);
      if (!cursor) return page('full', 'full', [previous]);
      if (cursor === 'full') return page('delta', 'clean');
      assert.equal(cursor, 'clean');
      if (++reads === 1) return page('delta', 'obsolete', [remote], { deleted: [local.name] });
      return page('delta', 'current', [remote]);
    },
    onChange: change => changes.push(change),
  });
  await store.sync();
  const sync = store.sync({ silent: true, beforePublish() { reached.resolve(); return waiting.promise; } });
  await reached.promise;
  assert.equal(store.cursor, 'clean');
  assert.equal(store.getNote(remote.name), undefined);
  store.applyNote(local);
  waiting.resolve();
  await sync;
  assert.equal(reads, 2);
  assert.equal(store.cursor, 'current');
  assert.equal(store.getNote(local.name), local);
  assert.equal(store.getNote(remote.name), remote);
  assert.equal(changes.at(-1).silent, true);
});

test('a reset atomically accepts lower versions, removes absent notes and retains pending sync on failure', async () => {
  const newer = note('restored', 10), older = note('restored', 1), missing = note('missing', 2);
  const lastPage = Promise.withResolvers(), reachedLastPage = Promise.withResolvers();
  const generation = { sync_generation: 'backup' };
  let failed = false;
  const store = createNoteStore({ request(path) {
    switch (cursorOf(path)) {
      case null: return page('full', 'full', [newer, missing]);
      case 'full': return page('delta', 'original-delta');
      case 'original-delta': return page('reset', 'reset-page', [older], { ...generation, has_more: true });
      case 'reset-page': reachedLastPage.resolve(); return lastPage.promise;
      case 'reset-done':
        if (!failed) { failed = true; throw new Error('offline'); }
        return page('delta', 'done', [], generation);
    }
  } });
  await store.sync();
  store.markPendingSync();
  const synced = store.sync();
  await reachedLastPage.promise;
  assert.equal(store.getNote(newer.name), newer);
  lastPage.resolve(page('reset', 'reset-done', [], generation));
  await assert.rejects(synced, /offline/);
  assert.equal(store.pendingSync, true);
  assert.equal(store.syncGeneration, 'backup');
  assert.equal(store.getNote(older.name), older);
  assert.equal(store.getNote(missing.name), undefined);
  await store.sync();
  assert.equal(store.pendingSync, false);
});

test('filtering and both sidebar selectors stay below 5 ms on 1,000 notes', async () => {
  const notes = Array.from({ length: 1_000 }, (_, index) => note(`n${index}`, 1, {
    create_time: new Date(Date.UTC(2026, 10, 1, 0, index)).toISOString(),
    tags: ['纸张', `标签${index % 7}`], content: `测试正文 ${index}`,
  }));
  let offset = 0;
  const store = createNoteStore({ request() {
    if (offset >= notes.length) return page('delta', 'done');
    const items = notes.slice(offset, offset += 200);
    return page('full', String(offset), items, { has_more: offset < notes.length });
  } });
  await store.sync();
  const queries = [
    () => store.selectNotes({ state: 'NORMAL', query: '测试', tags: ['纸张'], date: '2026-11-01', timezone: 'Asia/Hong_Kong' }),
    () => store.selectTags('NORMAL'),
    () => store.selectCalendar('NORMAL', '2026-11', 'Asia/Hong_Kong'),
  ];
  for (const select of queries) {
    assert.ok(select().length);
    const samples = Array.from({ length: 25 }, () => {
      const start = performance.now(); select(); return performance.now() - start;
    }).sort((left, right) => left - right);
    assert.ok(samples[23] < 5, `p95 ${samples[23].toFixed(2)} ms`);
  }
});


test('a persisted cursor resumes confirmed sync without persisting optimistic changes', async () => {
  const existing = note('existing', 1), temp = note('pending', 1, { saving: true });
  const confirmed = note('confirmed', 2), archived = { ...existing, state: 'ARCHIVED' };
  const published = [];
  const store = createNoteStore({ snapshot: { notes: [existing], cursor: 'saved', sync_generation: 'original' },
    onConfirmed: () => published.push(store.snapshot()),
    request(path) {
      assert.equal(cursorOf(path), 'saved');
      return page('delta', 'next');
    },
  });
  assert.equal(store.hydrated, true);
  store.setOptimistic(temp.name, temp);
  store.setOptimistic(existing.name, archived);
  assert.deepEqual(store.selectNotes({ state: 'NORMAL' }), [temp]);
  assert.deepEqual(store.selectNotes({ state: 'ARCHIVED' }), [archived]);
  await store.sync({ silent: true });
  assert.deepEqual(published[0], { cursor: 'next', sync_generation: 'original', notes: [existing] });
  store.setOptimistic(existing.name, null);
  assert.equal(store.getVisibleNote(existing.name), null);
  store.clearOptimistic(existing.name);
  assert.deepEqual(store.selectNotes({ state: 'NORMAL' }), [temp, existing]);
  store.applyNote(confirmed, { created: true, optimisticName: temp.name });
  assert.equal(store.getVisibleNote(temp.name), undefined);
  assert.deepEqual(published[1].notes, [existing, confirmed]);
});
