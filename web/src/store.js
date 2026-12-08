import { noteID, validNote } from './routes.js';
import { serviceDate } from './timeline-time.js';

const revision = note => note?.revision || 0;
const increment = (counts, key) => counts.set(key, (counts.get(key) || 0) + 1);
const descending = (left, right) => left < right ? 1 : left > right ? -1 : 0;
const writingTagWindow = 14 * 24 * 60 * 60 * 1000;

export function createNoteStore({ request, onChange = () => {} }) {
  let notes = new Map(), ordered = null, writingTags = null, dates = new WeakMap(), dateZone, dateFormatter;
  let cursor = '', syncGeneration = '', hydrated = false, pendingSync = false, localMutationCount = 0;
  let active = null;

  function write(target, note) {
    const existing = target.get(note.name);
    if (revision(note) < revision(existing)) return false;
    if (existing && existing.source_hash === note.source_hash && revision(existing) === revision(note)) return false;
    target.set(note.name, note);
    return true;
  }

  function publish(change) {
    ordered = null;
    writingTags = null;
    onChange(change);
  }

  function applySyncPage(page, target) {
    let changed = false;
    for (const name of page.deleted) if (target.delete(name)) changed = true;
    for (const note of page.items) if (write(target, note)) changed = true;
    return changed;
  }

  async function pull({ silent = false, beforePublish }) {
    let staged = null, restart = false;
    for (;;) {
      const mutationCount = localMutationCount;
      if (staged?.mutationCount !== mutationCount) staged = null;
      const startCursor = staged?.cursor ?? (restart ? '' : cursor);
      const query = new URLSearchParams({ limit: '200' });
      if (startCursor) query.set('cursor', startCursor);
      let page;
      try {
        page = await request(`/sync/notes?${query}`);
      } catch (error) {
        if (!startCursor || error.code !== 'INVALID_PAGE_TOKEN') throw error;
        staged = null;
        restart = true;
        continue;
      }
      if (mutationCount !== localMutationCount) continue;
      if (!['full', 'reset', 'delta'].includes(page?.mode) ||
          !Array.isArray(page.items) || !page.items.every(validNote) ||
          !Array.isArray(page.deleted) || !page.deleted.every(name => typeof name === 'string' && noteID(name)) ||
          typeof page.sync_generation !== 'string' || !page.sync_generation ||
          typeof page.has_more !== 'boolean' || typeof page.next_cursor !== 'string' ||
          !page.next_cursor || (page.has_more && page.next_cursor === startCursor) ||
          (page.mode === 'delta' && (staged?.notes || page.sync_generation !== syncGeneration))) {
        throw Object.assign(new Error('Invalid note sync response'), { code: 'NOTE_LIST_INVALID' });
      }
      const snapshot = page.mode !== 'delta';
      const replacing = snapshot && (page.mode === 'reset' || restart ||
        (syncGeneration && page.sync_generation !== syncGeneration));
      if (replacing) {
        if (!staged?.notes || staged.generation !== page.sync_generation) {
          staged = { notes: new Map(), generation: page.sync_generation, mutationCount };
        }
        applySyncPage(page, staged.notes);
      } else if (!snapshot && page.has_more) {
        staged ??= { pages: [], mutationCount };
        staged.pages.push(page);
      }
      if (staged && page.has_more) {
        staged.cursor = page.next_cursor;
        continue;
      }
      if (beforePublish && (staged || page.items.length || page.deleted.length || !hydrated)) {
        const waiting = beforePublish();
        if (waiting) {
          if (await waiting === false) return;
          if (mutationCount !== localMutationCount) continue;
        }
      }
      let changed = false;
      if (replacing) notes = staged.notes;
      else {
        for (const prior of staged?.pages || []) if (applySyncPage(prior, notes)) changed = true;
        if (applySyncPage(page, notes)) changed = true;
      }
      staged = null;
      const firstComplete = !hydrated && !page.has_more;
      cursor = page.next_cursor;
      syncGeneration = page.sync_generation;
      hydrated ||= !page.has_more;
      restart = false;
      if (!page.has_more && !snapshot) pendingSync = false;
      if (changed || replacing || firstComplete) publish({ replaced: !!replacing, silent });
      if (!page.has_more && !snapshot && !pendingSync) return;
    }
  }

  function dateOf(note, timezone) {
    if (!dateFormatter || dateZone !== timezone) {
      dateZone = timezone; dates = new WeakMap();
      const options = { timeZone: timezone, year: 'numeric', month: '2-digit', day: '2-digit' };
      try { dateFormatter = new Intl.DateTimeFormat('sv-SE', options); }
      catch (error) {
        if (!(error instanceof RangeError)) throw error;
        dateFormatter = new Intl.DateTimeFormat('sv-SE', { ...options, timeZone: 'UTC' });
      }
    }
    if (!dates.has(note)) {
      const instant = Date.parse(note.create_time);
      let date = '';
      if (Number.isFinite(instant)) {
        date = dateFormatter.format(instant);
        if (!/^\d{4}-\d{2}-\d{2}$/.test(date)) date = serviceDate(dateFormatter.resolvedOptions().timeZone, instant);
      }
      dates.set(note, date);
    }
    return dates.get(note);
  }

  function matchesFilters(note, { state, tags = [], date, timezone }) {
    if (state && note.state !== state) return false;
    for (const tag of tags) if (!note.tags?.includes(tag)) return false;
    return !date || dateOf(note, timezone) === date;
  }

  return {
    get cursor() { return cursor; },
    get syncGeneration() { return syncGeneration; },
    get hydrated() { return hydrated; },
    get pendingSync() { return pendingSync; },
    sync(options = {}) {
      if (active) return active;
      pendingSync = true;
      active = pull(options).finally(() => { active = null; });
      return active;
    },
    markPendingSync() { localMutationCount++; pendingSync = true; },
    applyNote(note, { created = false } = {}) {
      localMutationCount++;
      if (write(notes, note)) publish({ entering: created ? note.name : undefined });
    },
    applyDeleted(name) {
      localMutationCount++;
      if (notes.delete(name)) publish({});
    },
    getNote: name => notes.get(name),
    matchesFilters,
    countPinned(state) {
      let count = 0;
      for (const note of notes.values()) if (note.pinned && note.state === state) count++;
      return count;
    },
    selectNotes({ query = '', pinnedOnly = false, ...filters }) {
      if (!ordered) {
        ordered = [...notes.values()].map(note => ({
          note, instant: Date.parse(note.create_time),
          fraction: (/\.(\d+)/.exec(note.create_time)?.[1] || '').padEnd(9, '0'),
        })).sort((left, right) => right.instant - left.instant || descending(left.fraction, right.fraction) ||
          descending(left.note.name, right.note.name)).map(entry => entry.note);
      }
      const term = query.trim().toLowerCase();
      return ordered.filter(note => (!pinnedOnly || note.pinned) && matchesFilters(note, filters) && (!term || note.content.toLowerCase().includes(term)));
    },
    selectTags(state) {
      const counts = new Map();
      for (const note of notes.values()) {
        if (note.state === state) for (const tag of new Set(note.tags)) increment(counts, tag);
      }
      return Array.from(counts, ([tag, count]) => ({ tag, count }));
    },
    selectWritingTags(now = Date.now()) {
      if (writingTags && now >= writingTags.rankedAt && now < writingTags.expiresAt) return writingTags.tags;
      const counts = new Map(), cutoff = now - writingTagWindow;
      let expiresAt = Infinity;
      for (const note of notes.values()) {
        if (note.state !== 'NORMAL' || !note.tags?.length) continue;
        const used = Math.max(Date.parse(note.create_time) || 0, Date.parse(note.update_time) || 0);
        const recent = used >= cutoff;
        if (recent) expiresAt = Math.min(expiresAt, used + writingTagWindow + 1);
        for (const tag of new Set(note.tags)) {
          if (!counts.has(tag)) counts.set(tag, { tag, weight: 0, latest: 0 });
          const count = counts.get(tag);
          count.weight += recent ? 4 : 1;
          count.latest = Math.max(count.latest, used);
        }
      }
      const tags = [...counts.values()].sort((left, right) => right.weight - left.weight ||
        right.latest - left.latest || descending(right.tag, left.tag)).map(item => item.tag);
      writingTags = { tags, rankedAt: now, expiresAt };
      return tags;
    },
    selectCalendar(state, month, timezone) {
      const counts = new Map();
      const prefix = `${month}-`;
      for (const note of notes.values()) {
        if (note.state !== state) continue;
        const date = dateOf(note, timezone);
        if (date.startsWith(prefix)) increment(counts, date);
      }
      return Array.from(counts, ([date, count]) => ({ date, count }));
    },
  };
}
