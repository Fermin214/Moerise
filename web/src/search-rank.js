const noteCache = new WeakMap();
const unicodeSpace = /[\u0009-\u000D\u0020\u0085\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000]+/g;
const leadingSpace = /^[\u0009-\u000D\u0020\u0085\u00A0\u1680\u2000-\u200A\u2028\u2029\u202F\u205F\u3000]+/;

export function normalizeSearchText(input) {
  return String(input || '').toLowerCase().replace(unicodeSpace, ' ').trim();
}

export function extractSearchTitleLine(content) {
  const lines = String(content || '').split(/\r\n|\r|\n/);
  for (const line of lines) {
    let trimmed = line.replace(leadingSpace, '');
    if (!trimmed) continue;
    const heading = /^#{1,6}[ \t]+/.exec(trimmed);
    if (heading) trimmed = trimmed.slice(heading[0].length);
    const normalized = normalizeSearchText(trimmed);
    if (normalized) return normalized;
  }
  return '';
}

export function prepareDirectSearchQuery(raw) {
  const norm = normalizeSearchText(raw);
  if (!norm) return { norm: '', tag: '', tokens: [] };
  const tokens = [];
  const seen = new Set();
  for (const tok of norm.split(' ')) {
    if (!tok || seen.has(tok)) continue;
    seen.add(tok);
    tokens.push(tok);
  }
  return {
    norm,
    tag: norm.startsWith('#') ? norm.slice(1) : norm,
    tokens,
  };
}

function runeLength(str) {
  let count = 0;
  for (const _ of str) count++;
  return count;
}

function runeIndexOf(haystack, needle) {
  if (!needle) return -1;
  const idx = haystack.indexOf(needle);
  if (idx < 0) return -1;
  return runeLength(haystack.slice(0, idx));
}

function preparedNote(note) {
  let entry = noteCache.get(note);
  if (entry) return entry;
  const content = note.content || '';
  const tagsNorm = [];
  for (const tag of note.tags || []) {
    const n = normalizeSearchText(tag).replace(/^#/, '');
    if (n) tagsNorm.push(n);
  }
  const createTime = note.create_time || '';
  const instant = Date.parse(createTime) || 0;
  const fraction = (/\.(\d+)/.exec(createTime)?.[1] || '').padEnd(9, '0');
  entry = {
    titleLine: extractSearchTitleLine(content),
    bodyNorm: normalizeSearchText(content),
    tagsNorm,
    instant,
    fraction,
  };
  noteCache.set(note, entry);
  return entry;
}

export function scoreDirectNote(query, note) {
  if (!query?.norm) return null;
  const { titleLine, bodyNorm, tagsNorm } = preparedNote(note);
  const exactTag = !!query.tag && tagsNorm.includes(query.tag);
  const bodyPos = runeIndexOf(bodyNorm, query.norm);

  if (titleLine && titleLine === query.norm) {
    return { tier: 1, sub1: 0, sub2: 0 };
  }
  const titlePos = runeIndexOf(titleLine, query.norm);
  if (titlePos >= 0) {
    return { tier: 2, sub1: titlePos, sub2: runeLength(titleLine) };
  }
  if (exactTag || bodyPos >= 0) {
    return { tier: 3, sub1: exactTag ? 0 : 1, sub2: bodyPos >= 0 ? bodyPos : 1 << 30 };
  }
  if (query.tokens.length >= 2) {
    let titleHits = 0;
    let firstPos = 1 << 30;
    for (const tok of query.tokens) {
      const tTag = tok.startsWith('#') ? tok.slice(1) : tok;
      const bPos = runeIndexOf(bodyNorm, tok);
      const tMatch = !!tTag && tagsNorm.some(tag => tag.includes(tTag));
      if (bPos < 0 && !tMatch) return null;
      if (bPos >= 0 && bPos < firstPos) firstPos = bPos;
      if (runeIndexOf(titleLine, tok) >= 0) titleHits++;
    }
    return { tier: 4, sub1: -titleHits, sub2: firstPos };
  }
  return null;
}

export function matchesDirectNote(rawQuery, note) {
  const query = typeof rawQuery === 'string' ? prepareDirectSearchQuery(rawQuery) : rawQuery;
  if (!query?.norm) return true;
  return scoreDirectNote(query, note) !== null;
}

const descendingString = (left, right) => (left < right ? 1 : left > right ? -1 : 0);

export function rankDirectNotes(rawQuery, notes) {
  const query = typeof rawQuery === 'string' ? prepareDirectSearchQuery(rawQuery) : rawQuery;
  if (!query?.norm) return [...notes];
  const scored = [];
  for (const note of notes) {
    const rank = scoreDirectNote(query, note);
    if (!rank) continue;
    const meta = preparedNote(note);
    scored.push({ note, rank, instant: meta.instant, fraction: meta.fraction });
  }
  scored.sort((a, b) =>
    (a.rank.tier - b.rank.tier) ||
    (a.rank.sub1 - b.rank.sub1) ||
    (a.rank.sub2 - b.rank.sub2) ||
    (b.instant - a.instant) ||
    descendingString(a.fraction, b.fraction) ||
    descendingString(a.note.name || '', b.note.name || '')
  );
  return scored.map(entry => entry.note);
}
