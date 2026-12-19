import { attachmentURL, rasterImage } from './routes.js';
import { prepareImage } from './media.js';

// Build DOM nodes rather than inserting HTML; note text is always untrusted.
export function safeLink(value) {
  if (!value || /[\u0000-\u0020\\]/.test(value) || value.startsWith('//')) return null;
  if (value.startsWith('/') || value.startsWith('#')) return value;
  try {
    const url = new URL(value);
    return ['http:', 'https:', 'mailto:'].includes(url.protocol) ? url.href : null;
  } catch { return null; }
}

function attachmentLinks(note) {
  const names = new Map(), urls = new Map();
  if (typeof note?.name !== 'string') return { names, urls };
  for (const item of note?.attachments || []) {
    const url = attachmentURL(note, item);
    if (!url) continue;
    const target = { url, image: rasterImage(item.type), key: `${note.source_hash}:${url}` };
    names.set(item.name, target);
    urls.set(url, target);
  }
  return { names, urls };
}

function linkTarget(value, attachments) {
  const url = safeLink(value);
  if (!url) return null;
  if (!url.startsWith('/')) return { url };
  let path, rawPath;
  try {
    rawPath = decodeURIComponent(url.split(/[?#]/, 1)[0]);
    path = decodeURIComponent(new URL(url, 'https://moerise.invalid').pathname);
  }
  catch { return null; }
  const native = /^\/file\/(attachments\/[A-Za-z0-9_-]+)(?:\/[^/]+)?$/.exec(path);
  if (native) return attachments.names.get(native[1]) || null;
  if ([path, rawPath].some(value => value === '/file/attachments' || value.startsWith('/file/attachments/'))) return null;
  if ([path, rawPath].some(value => value.startsWith('/api/app/v1/notes/') && value.includes('/attachments/'))) {
    return attachments.urls.get(path) || null;
  }
  return { url };
}

// 每个位置只计算一次后继分隔符，未闭合标记不会反复扫描剩余正文。
function inlineIndex(text) {
  const delimiters = [']', '*', '_', '~', '\n'];
  const next = {};
  for (const key of [...delimiters, 'stop']) {
    next[key] = new Uint32Array(text.length + 1);
    next[key][text.length] = text.length;
  }
  for (let i = text.length - 1; i >= 0; i--) {
    for (const key of delimiters) next[key][i] = text[i] === key ? i : next[key][i + 1];
    next.stop[i] = /[)\s]/.test(text[i]) ? i : next.stop[i + 1];
  }
  return next;
}

const emphasis = [['**', 'strong'], ['__', 'strong'], ['*', 'em'], ['~~', 'del']];

const tagBoundary = /[\p{White_Space}\p{P}]/u;
const han = /\p{Script=Han}/u;
const bareLink = /\]\([^\n\[\])]*\)|(?<![\p{L}\p{N}_])(?:https?:\/\/|www\.)[^\s<>。、「」『』，；：！？（）【】]+/giu;
const highlight = /(?<![=])==(?=[^\s=])([^\n]*?[^\s=\n])==(?!=)/g;
const protectedText = /\\[^\n]|(?:(?<![A-Za-z0-9+.-])[A-Za-z][A-Za-z0-9+.-]*:\/\/|www\.)[^\s<>]+|<[^<>\n]*>|!?\[[^\[\]\n]*\](?:\([^()\n]*\)|\[[^\[\]\n]*\])?/gu;
const fenced = /^ {0,3}(`{3,}|~{3,})/;
const protectedLine = /^(?: {4}|\t| {0,3}(?:#{1,6}(?:\s|$)|\[[^\]]+]:))/;
const dividerLine = /^ {0,3}(?:(?:-[ \t]*){3,}|(?:\*[ \t]*){3,}|(?:_[ \t]*){3,})$/;
const paragraphBoundary = /^(?:#{1,6}\s| {0,3}>| {0,3}`{3}| {0,3}~{3}|[ \t]*[-+*]\s|[ \t]*\d+\.\s)/;
const listItem = /^([ \t]*)(?:([-+*])|(\d{1,9})\.)[ \t]+(.+)$/;
const taskPrefix = /^\[([ xX])\][ \t]+/;
const summaryListPrefix = /^([ \t]*(?:([-+*])|\d+[.)])[ \t]+)/;
const headingLine = /^(#{1,6})\s+(.+)$/;
const tagName = /[\p{L}\p{N}\p{M}\p{So}_+&\u200D-]+(?:\/[\p{L}\p{N}\p{M}\p{So}_+&\u200D-]+)*/uy;

function fenceMarker(line) {
  const match = fenced.exec(line);
  if (match && (!match[1].startsWith('`') || !line.slice(match[0].length).includes('`'))) return match[1];
}

function closesFence(line, fence) {
  const match = fenced.exec(line);
  return match && match[1][0] === fence[0] && match[1].length >= fence.length &&
    /^\s*$/.test(line.slice(match[0].length));
}

const quoteContainer = / {0,3}>[ \t]?/y;
const quoteLine = /^ {0,3}>[ \t]?/;
const listContainer = / {0,3}(?:[-+*]|\d{1,9}[.)])(?=[ \t])/y;

function indentTo(line, start, width) {
  let offset = start, columns = 0;
  while (columns < width && (line[offset] === ' ' || line[offset] === '\t')) {
    columns += line[offset++] === '\t' ? 4 - (columns % 4) : 1;
  }
  return columns >= width ? offset : -1;
}

function summaryFenceLines(lines) {
  const code = new Map(), containers = [];
  let fence;
  for (const [index, line] of lines.entries()) {
    let offset = 0, depth = 0;
    const blank = !line.trim();
    for (const width of containers) {
      if (width === 0) {
        quoteContainer.lastIndex = offset;
        if (!quoteContainer.test(line)) break;
        offset = quoteContainer.lastIndex;
      } else {
        const indented = indentTo(line, offset, width);
        if (indented < 0 && !blank) break;
        offset = indented < 0 ? line.length : indented;
      }
      depth++;
    }
    if (depth < containers.length) {
      containers.length = depth;
      fence = undefined;
    }
    if (fence) {
      const body = line.slice(offset), marker = fenced.exec(body);
      if (marker && marker[1][0] === fence[0] && marker[1].length >= fence.length && /^[ \t]*$/.test(body.slice(marker[0].length))) {
        fence = undefined;
        code.set(index, '');
      } else code.set(index, body);
      continue;
    }
    while (offset < line.length) {
      quoteContainer.lastIndex = listContainer.lastIndex = offset;
      if (quoteContainer.test(line)) {
        containers.push(0);
        offset = quoteContainer.lastIndex;
      } else if (listContainer.test(line)) {
        const markerWidth = listContainer.lastIndex - offset;
        const padding = /^[ \t]+/.exec(line.slice(listContainer.lastIndex))[0];
        let width = markerWidth;
        for (const char of padding) width += char === '\t' ? 4 - width % 4 : 1;
        if (width - markerWidth > 4) {
          width = markerWidth + (padding[0] === '\t' ? 4 - markerWidth % 4 : 1);
          offset = listContainer.lastIndex + 1;
        } else offset = listContainer.lastIndex + padding.length;
        containers.push(width);
      } else break;
    }
    fence = fenceMarker(line.slice(offset));
    if (fence) code.set(index, '');
  }
  return code;
}

function tagSeparator(char) {
  return char !== '#' && char !== '/' && char !== '\\' && char !== '_' && tagBoundary.test(char);
}

function tagSpans(text, tags, preceding = '', allowBare = false) {
  if (tags?.size === 0 || !text.includes('#') || protectedLine.test(text) &&
      !(allowBare && /^ {0,3}#\s*$/.test(text))) return [];
  const protectedOffsets = new Uint8Array(text.length);
  for (const match of text.matchAll(protectedText)) protectedOffsets.fill(1, match.index, match.index + match[0].length);
  const spans = [];
  let previousEnd = -1;
  for (let start = text.indexOf('#'); start >= 0; start = text.indexOf('#', start + 1)) {
    const left = start ? String.fromCodePoint(text.codePointAt(start -
      (/[\uDC00-\uDFFF]/.test(text[start - 1]) && /[\uD800-\uDBFF]/.test(text[start - 2] || '') ? 2 : 1))) : preceding;
    tagName.lastIndex = start + 1;
    const tag = tagName.exec(text)?.[0] ?? '';
    const end = start + 1 + tag.length;
    const adjacent = start === previousEnd;
    previousEnd = end;
    if (adjacent || protectedOffsets[start] || left && !tagSeparator(left) && !han.test(left)) continue;
    if ((!tag && !allowBare) || tags && !tags.has(tag)) continue;
    if ((end === text.length || tagSeparator(String.fromCodePoint(text.codePointAt(end)))) &&
        !protectedOffsets.subarray(start, end).includes(1)) spans.push({ start, end, tag });
  }
  return spans;
}

function removeTagLines(lines, tags, summaryCode) {
  if (!tags.size) return lines;
  const kept = lines.slice();
  for (let start = 0; start < lines.length;) {
    if (summaryCode?.has(start)) { start++; continue; }
    const marker = summaryCode ? undefined : fenceMarker(lines[start]);
    if (marker) {
      start++;
      while (start < lines.length && !closesFence(lines[start], marker)) start++;
      start++;
      continue;
    }
    let stop = start + 1;
    if (lines[start].trim() && !paragraphBoundary.test(lines[start])) {
      while (stop < lines.length && !summaryCode?.has(stop) && lines[stop].trim() && !paragraphBoundary.test(lines[stop]) && !dividerLine.test(lines[stop])) stop++;
    }
    const spans = inlineSpans(lines.slice(start, stop).join('\n'), tags);
    let offset = 0, index = 0;
    for (let row = start; row < stop; row++) {
      const line = lines[row], next = offset + line.length + 1;
      let end = 0, onlyTags = true;
      while (index < spans.length && spans[index].start < next) {
        const span = spans[index++];
        if (line.slice(end, span.start - offset).trim()) onlyTags = false;
        end = span.end - offset;
      }
      if (end && onlyTags && !line.slice(end).trim()) kept[row] = null;
      offset = next;
    }
    start = stop;
  }
  if (summaryCode) {
    const lastBody = kept.findLastIndex(line => line?.trim());
    return lines.map((line, index) => index > lastBody && kept[index] === null ? '' : line);
  }
  const result = [];
  for (let index = 0; index < kept.length;) {
    if (kept[index]?.trim()) { result.push(kept[index++]); continue; }
    const start = index;
    let removed = false, blank;
    while (index < kept.length && !kept[index]?.trim()) {
      if (kept[index] === null) removed = true;
      else blank ??= kept[index];
      index++;
    }
    if (!removed) result.push(...kept.slice(start, index));
    else if (result.length && index < kept.length && blank !== undefined) result.push(blank);
  }
  return result;
}

export function walkSummaryBody(content, tags) {
  const source = content.replace(/\r\n?/g, '\n').split('\n');
  const code = summaryFenceLines(source);
  const lines = removeTagLines(source, new Set(tags || []), code);
  const parts = [], prose = [];
  function finishProse() {
    if (prose.length) parts.push(cleanSummaryProse(prose.join('\n')));
    prose.length = 0;
  }
  for (const [index, line] of lines.entries()) {
    if (code.has(index) || !line.trim() || (!prose.length && /^(?: {4}|\t)/.test(line))) {
      finishProse();
      parts.push(code.get(index) ?? line);
    } else prose.push(line);
  }
  finishProse();
  return parts.join(' ').replace(/\s+/gu, ' ').trim();
}

function cleanSummaryProse(text) {
  const removed = new Uint8Array(text.length), code = codeSpans(text);
  for (const span of code) {
    removed.fill(1, span.opening, span.start);
    removed.fill(1, span.stop, span.end);
  }
  let codeIndex = 0;
  const insideCode = offset => {
    while (code[codeIndex]?.end <= offset) codeIndex++;
    return code[codeIndex]?.opening <= offset;
  };
  const listIndents = [];
  let offset = 0;
  for (const line of text.split('\n')) {
    const start = offset;
    offset += line.length + 1;
    if (insideCode(start)) continue;
    const item = summaryListPrefix.exec(line);
    const indent = line.match(/^[ \t]*/)[0].replaceAll('\t', '  ').length;
    while (listIndents.at(-1) > indent) listIndents.pop();
    if (dividerLine.test(line)) {
      removed.fill(1, start, start + line.length);
      listIndents.length = 0;
    } else if (item && indent - (listIndents.at(-1) ?? 0) <= 3) {
      const task = item[2] && taskPrefix.exec(line.slice(item[0].length));
      removed.fill(1, start, start + item[0].length + (task?.[0].length ?? 0));
      listIndents.push(item[0].replaceAll('\t', '  ').length);
    } else {
      const prefix = /^ {0,3}(?:#{1,6}[ \t]+|>[ \t]?)/.exec(line);
      if (prefix) removed.fill(1, start, start + prefix[0].length);
    }
  }
  for (const { from, start, stop, end } of highlightMatches(text, code)) {
    removed.fill(1, from, start);
    removed.fill(1, stop, end);
  }
  codeIndex = 0;
  const openers = new Map([['*', []], ['**', []], ['__', []], ['~~', []]]);
  for (const run of text.matchAll(/\*+|_+|~+|\n/g)) {
    const [raw] = run, end = run.index + raw.length;
    if (raw === '\n') {
      for (const stack of openers.values()) stack.length = 0;
      continue;
    }
    const start = run.index + Number(escapedAt(text, run.index));
    const marker = start === run.index ? raw : raw.slice(1);
    const stack = openers.get(marker);
    if (!stack || removed[start] || insideCode(start)) continue;
    const before = start ? String.fromCodePoint(text.codePointAt(start - (/[\uDC00-\uDFFF]/.test(text[start - 1]) &&
      /[\uD800-\uDBFF]/.test(text[start - 2] || '') ? 2 : 1))) : ' ';
    const after = end < text.length ? String.fromCodePoint(text.codePointAt(end)) : ' ';
    const beforeSpace = /\s/u.test(before), afterSpace = /\s/u.test(after);
    const beforePunctuation = /[\p{P}\p{S}]/u.test(before), afterPunctuation = /[\p{P}\p{S}]/u.test(after);
    const left = !afterSpace && (!afterPunctuation || beforeSpace || beforePunctuation);
    const right = !beforeSpace && (!beforePunctuation || afterSpace || afterPunctuation);
    if (stack.length && right && (marker !== '__' || !left || afterPunctuation)) {
      const opening = stack.pop();
      removed.fill(1, opening, opening + marker.length);
      removed.fill(1, start, end);
      for (const other of openers.values()) while (other.at(-1) > opening) other.pop();
    } else if (left && (marker !== '__' || !right || beforePunctuation)) stack.push(start);
  }
  const parts = [];
  let start = 0;
  for (let offset = 0; offset < text.length; offset++) {
    if (!removed[offset]) continue;
    if (start < offset) parts.push(text.slice(start, offset));
    start = offset + 1;
  }
  parts.push(text.slice(start));
  return parts.join('');
}

function* spansInRange(spans, start, end) {
  let low = 0, high = spans.length;
  while (low < high) {
    const middle = (low + high) >>> 1;
    if (spans[middle].start < start) low = middle + 1;
    else high = middle;
  }
  for (let index = low; index < spans.length && spans[index].end <= end; index++) yield spans[index];
}

function appendPlain(parent, text, start, end, spans, onTag, renderedTags) {
  for (const span of spansInRange(spans, start, end)) {
    parent.append(document.createTextNode(text.slice(start, span.start)));
    const control = document.createElement(onTag ? 'button' : 'span');
    control.className = 'inline-tag';
    control.textContent = `#${span.tag}`;
    if (onTag) { control.type = 'button'; control.addEventListener('click', () => onTag(span.tag)); }
    parent.append(control);
    renderedTags.add(span.tag);
    start = span.end;
  }
  parent.append(document.createTextNode(text.slice(start, end)));
}

function inlineMatch(text, i, next) {
  const image = text[i] === '!' && text[i + 1] === '[';
  if (text[i] === '[' || image) {
    const start = i + (image ? 2 : 1), stop = next[']'][start];
    if (stop < text.length && stop < next['\n'][start] && text[stop + 1] === '(') {
      const urlStart = stop + 2, urlStop = next.stop[urlStart];
      if (urlStart < urlStop && text[urlStop] === ')') {
        return { tag: 'a', start, stop, end: urlStop + 1, image, urlStart, urlStop };
      }
    }
  }
  for (const [marker, tag] of emphasis) {
    if (!text.startsWith(marker, i)) continue;
    const start = i + marker.length;
    if (start >= text.length) continue;
    const stop = next[marker[0]][start];
    if (start < stop && stop < next['\n'][start] && text.startsWith(marker, stop)) {
      return { tag, start, stop, end: stop + marker.length };
    }
  }
  return null;
}

function escapedAt(text, index) {
  let slash = index;
  while (slash > 0 && text[slash - 1] === '\\') slash--;
  return (index - slash) % 2 !== 0;
}

function* highlightMatches(text, code) {
  let codeIndex = 0;
  for (const match of text.matchAll(highlight)) {
    const from = match.index, start = from + 2, end = from + match[0].length, stop = end - 2;
    while (code[codeIndex]?.end <= from) codeIndex++;
    if (escapedAt(text, from) || escapedAt(text, stop) || code[codeIndex]?.opening <= from) continue;
    while (code[codeIndex]?.end <= stop) codeIndex++;
    if (code[codeIndex]?.opening < end) continue;
    yield { tag: 'mark', from, start, stop, end };
  }
}

function* bareLinks(text, tags) {
  for (const match of text.matchAll(bareLink)) {
    const start = match.index;
    let value = match[0];
    if (value.startsWith('](')) continue;
    let balance = 0;
    for (const char of value) balance += char === '(' ? 1 : char === ')' ? -1 : 0;
    while (/[。、「」『』，；：！？）】,.!?;:]$/u.test(value) || balance < 0 && value.endsWith(')')) {
      if (value.endsWith(')')) balance++;
      value = value.slice(0, -1);
    }
    const end = start + value.length;
    if (tags.some(span => span.start < end && start < span.end)) continue;
    const url = safeLink(/^www\./i.test(value) ? `https://${value}` : value);
    if (url) yield { tag: 'a', start, stop: end, end, url };
  }
}

function codeSpans(text) {
  const nextRun = new Map(), matches = [], runs = [...text.matchAll(/`+/g)];
  const blankLines = [...text.matchAll(/\n[ \t]*\n/g)];
  let blank = blankLines.length - 1;
  for (let index = runs.length - 1; index >= 0; index--) {
    const run = runs[index];
    while (blank >= 0 && run.index < blankLines[blank].index) {
      nextRun.clear();
      blank--;
    }
    const opening = run.index + Number(escapedAt(text, run.index));
    const start = run.index + run[0].length;
    const size = start - opening;
    const stop = nextRun.get(size);
    if (stop !== undefined) matches.push({ opening, tag: 'code', start, stop, end: stop + size });
    nextRun.set(run[0].length, run.index);
  }
  const spans = [];
  let end = 0;
  for (const match of matches.reverse()) {
    if (match.opening < end) continue;
    spans.push(match);
    end = match.end;
  }
  return spans;
}

function inlineSpans(text, tags, code, precedingAt, allowBare = false) {
  if (tags?.size === 0 || !text.includes('#')) return [];
  code ??= codeSpans(text);
  const spans = [];
  let offset = 0;
  let protectedIndex = 0;
  for (const [row, line] of text.split('\n').entries()) {
    for (const span of tagSpans(line, tags, precedingAt?.(row), allowBare)) {
      const start = span.start + offset, end = span.end + offset;
      while (protectedIndex < code.length && code[protectedIndex].end <= start) protectedIndex++;
      if (code[protectedIndex]?.opening < end) continue;
      spans.push({ start, end, tag: span.tag });
    }
    offset += line.length + 1;
  }
  return spans;
}

function* inlineMatches(text, depth, code, startAt = 0, tags = []) {
  if (depth > 8 || startAt >= text.length || !/[`*_~\[=:.]/.test(text)) return;
  const next = inlineIndex(text);
  const matches = code ?? new Map(codeSpans(text).map(span => [span.opening, span]));
  const marks = new Map(Array.from(highlightMatches(text, [...matches.values()]), span => [span.from, span]));
  const links = new Map(Array.from(bareLinks(text, tags), span => [span.start, span]));
  for (let offset = startAt; offset < text.length;) {
    const match = matches.get(offset) ?? marks.get(offset) ?? links.get(offset) ?? inlineMatch(text, offset, next);
    if (!match) { offset++; continue; }
    yield { ...match, from: offset };
    offset = match.end;
  }
}

function inline(parent, text, attachments, spans, onTag, renderedTags, depth = 0) {
  const append = (start, end) => appendPlain(parent, text, start, end, spans, onTag, renderedTags);
  let last = 0;
  for (const match of inlineMatches(text, depth, undefined, 0, spans)) {
    append(last, match.from);
    const content = text.slice(match.start, match.stop);
    if (match.tag === 'code') {
      const code = document.createElement('code');
      code.textContent = content.replaceAll('\n', ' ');
      parent.append(code);
    } else if (match.tag === 'a') {
      const target = match.url ? { url: match.url } : linkTarget(text.slice(match.urlStart, match.urlStop), attachments);
      if (target && !match.image) {
        const link = document.createElement('a');
        link.href = target.url;
        link.rel = 'noopener noreferrer';
        if (/^https?:/.test(target.url)) link.target = '_blank';
        link.textContent = content;
        parent.append(link);
      } else if (target?.image && match.image) {
        const image = document.createElement('img');
        image.src = target.url;
        image.alt = content;
        prepareImage(image, target.key);
        parent.append(image);
      } else {
        parent.append(document.createTextNode(text.slice(match.from, match.end)));
      }
    } else {
      const node = document.createElement(match.tag);
      const nested = [...spansInRange(spans, match.start, match.stop)]
        .map(span => ({ ...span, start: span.start - match.start, end: span.end - match.start }));
      inline(node, content, attachments, nested, onTag, renderedTags, depth + 1);
      parent.append(node);
    }
    last = match.end;
  }
  append(last, text.length);
}

function* markdownBlocks(lines) {
  for (let row = 0; row < lines.length;) {
    const from = row, line = lines[row++];
    if (!line.trim()) continue;
    const fence = fenceMarker(line);
    if (fence) {
      while (row < lines.length && !closesFence(lines[row], fence)) row++;
      const bodyEnd = row;
      if (row < lines.length) row++;
      yield { type: 'pre', from, to: row, bodyEnd };
      continue;
    }
    if (dividerLine.test(line)) {
      yield { type: 'hr', from, to: row };
      continue;
    }
    const item = listItem.exec(line);
    if (item) {
      const items = [];
      let match = item;
      do {
        const [, indent, bullet, number, value] = match;
        const task = bullet && taskPrefix.exec(value);
        const columns = indent.replaceAll('\t', '  ').length;
        items.push({ type: bullet ? 'ul' : 'ol', indent: columns, number: Number(number),
          prefix: lines[row - 1].length - value.length + (task ? task[0].length : 0),
          checked: task ? task[1] !== ' ' : undefined });
        match = dividerLine.test(lines[row]) ? null : listItem.exec(lines[row]);
        if (match) row++;
      } while (match);
      yield { type: 'list', from, to: row, items };
      continue;
    }
    const heading = headingLine.exec(line);
    const quote = quoteLine.exec(line);
    if (heading) {
      yield { type: `h${heading[1].length}`, from, to: row, prefixes: [line.length - heading[2].length] };
    } else if (quote) {
      const prefixes = [quote[0].length];
      while (row < lines.length) {
        const prefix = quoteLine.exec(lines[row]);
        if (!prefix) break;
        prefixes.push(prefix[0].length);
        row++;
      }
      yield { type: 'blockquote', from, to: row, prefixes };
    } else {
      while (row < lines.length && lines[row].trim() && !paragraphBoundary.test(lines[row]) && !dividerLine.test(lines[row])) row++;
      yield { type: 'p', from, to: row };
    }
  }
}

function blockLines(lines, { from, to, prefixes }) {
  return lines.slice(from, to).map((line, index) => line.slice(prefixes?.[index] ?? 0));
}

export function renderMarkdown(text, note, { onTag, renderedTags = new Set() } = {}) {
  const attachments = attachmentLinks(note);
  const tags = new Set(note?.tags || []);
  const fragment = document.createDocumentFragment();
  const lines = removeTagLines(text.replace(/\r\n?/g, '\n').split('\n'), tags);
  for (const block of markdownBlocks(lines)) {
    const { type, from, bodyEnd, items } = block;
    if (items) {
      const lists = [];
      for (const [index, item] of items.entries()) {
        while (lists.length && lists.at(-1).indent > item.indent) lists.pop();
        const depth = lists.at(-1)?.indent === item.indent ? lists.length - 1 : Math.min(lists.length, 2);
        const indent = lists[depth]?.indent ?? item.indent;
        if (lists[depth]?.type !== item.type) lists.length = depth;
        if (!lists[depth]) {
          const node = document.createElement(item.type);
          if (item.type === 'ol') node.start = item.number;
          (lists[depth - 1]?.last ?? fragment).append(node);
          lists.push({ node, type: item.type, ordinal: item.number, indent });
        }
        const list = lists[depth];
        const li = document.createElement('li');
        if (item.type === 'ol') {
          if (item.number !== list.ordinal) li.value = item.number;
          list.ordinal = item.number + 1;
        }
        if (item.checked !== undefined) {
          li.className = 'task-item';
          li.setAttribute('data-checked', String(item.checked));
          const box = document.createElement('span');
          box.className = 'task-box';
          box.setAttribute('role', 'checkbox');
          box.setAttribute('aria-checked', String(item.checked));
          box.textContent = item.checked ? '✓' : '';
          li.append(box);
        }
        const value = lines[from + index].slice(item.prefix);
        inline(li, value, attachments, inlineSpans(value, tags), onTag, renderedTags);
        list.node.append(li);
        list.last = li;
      }
      continue;
    }
    const node = document.createElement(type);
    if (type === 'pre') {
      const code = document.createElement('code');
      code.textContent = lines.slice(from + 1, bodyEnd).join('\n');
      node.append(code);
    } else if (type === 'blockquote') {
      const values = blockLines(lines, block);
      for (let start = 0; start < values.length;) {
        if (!values[start].trim()) { start++; continue; }
        let stop = start + 1;
        while (stop < values.length && values[stop].trim()) stop++;
        const value = values.slice(start, stop).join('\n'), paragraph = document.createElement('p');
        const spans = inlineSpans(value, tags, undefined, row => lines[from + start + row][block.prefixes[start + row] - 1]);
        inline(paragraph, value, attachments, spans, onTag, renderedTags);
        node.append(paragraph);
        start = stop;
      }
    } else if (type !== 'hr') {
      const value = blockLines(lines, block).join('\n');
      if (!value.trim()) continue;
      const preceding = block.prefixes && (row => lines[from + row][block.prefixes[row] - 1]);
      const spans = type.startsWith('h') ? [] : inlineSpans(value, tags, undefined, preceding);
      inline(node, value, attachments, spans, onTag, renderedTags);
    }
    fragment.append(node);
  }
  return fragment;
}

function* previewInline(text, tags, attachments, offset = 0, depth = 0, context) {
  let last = context?.skip ?? 0;
  for (const match of inlineMatches(text, depth, context?.matches, last,
    [...spansInRange(tags, offset, offset + text.length)].map(span => ({ start: span.start - offset, end: span.end - offset })))) {
    for (const span of spansInRange(tags, offset + last, offset + match.from)) {
      yield { kind: 'tag', from: span.start, to: span.end };
    }
    const { tag, from, start, stop, end } = match;
    if (end <= text.length && (tag !== 'a' || match.url || !match.image && linkTarget(text.slice(match.urlStart, match.urlStop), attachments))) {
      yield { kind: tag, from: from + offset, to: end + offset, start: start + offset, end: stop + offset };
      if (tag !== 'a' && tag !== 'code') {
        yield* previewInline(text.slice(start, stop), tags, attachments, offset + start, depth + 1);
      }
    }
    last = end;
  }
  for (const span of spansInRange(tags, offset + last, offset + text.length)) {
    yield { kind: 'tag', from: span.start, to: span.end };
  }
}

function rowAt(starts, offset) {
  let low = 0, high = starts.length;
  while (low + 1 < high) {
    const middle = (low + high) >>> 1;
    if (starts[middle] <= offset) low = middle;
    else high = middle;
  }
  return low;
}

function shiftToken(token, offset) {
  const { kind, from, to, start, end } = token;
  return start === undefined ? { kind, from: from + offset, to: to + offset } :
    { kind, from: from + offset, to: to + offset, start: start + offset, end: end + offset };
}

function previewCodeRows(lines, block, starts) {
  if (block.to - block.from < 2 || block.items || block.type === 'pre') return null;
  const rows = blockLines(lines, block);
  if (!rows.some(line => line.includes('`'))) return null;
  const offsets = [0];
  for (const row of rows) offsets.push(offsets.at(-1) + row.length + 1);
  const code = codeSpans(rows.join('\n'));
  const spanning = code.flatMap(span => {
    const first = rowAt(offsets, span.opening), last = rowAt(offsets, span.stop);
    return first === last ? [] : [{ span, first, last }];
  });
  if (!spanning.length) return null;
  const contexts = new Map();
  const contextAt = row => {
    if (!contexts.has(row)) contexts.set(row, { matches: new Map(), protected: [], skip: 0, tokens: [] });
    return contexts.get(row);
  };
  for (const { first, last } of spanning) {
    for (let row = first; row <= last; row++) contextAt(row);
  }
  for (const span of code) {
    const first = rowAt(offsets, span.opening), last = rowAt(offsets, span.stop);
    const context = contexts.get(first);
    if (!context) continue;
    const offset = offsets[first];
    const local = { opening: span.opening - offset, tag: 'code', start: span.start - offset,
      stop: span.stop - offset, end: span.end - offset };
    context.matches.set(local.opening, local);
    for (let row = first; row <= last; row++) {
      contextAt(row).protected.push({ opening: span.opening - offsets[row], end: span.end - offsets[row] });
    }
  }
  const sourceOffset = offset => {
    const row = rowAt(offsets, offset), index = block.from + row;
    return starts[index] + lines[index].length - rows[row].length + offset - offsets[row];
  };
  for (const { span, first, last } of spanning) {
    const origin = contextAt(first);
    const opening = span.opening - offsets[first];
    let accepted = false;
    for (const match of inlineMatches(rows[first], 0, origin.matches, origin.skip)) {
      if (match.end <= opening) continue;
      accepted = match.from === opening;
      break;
    }
    if (!accepted) continue;
    const token = { kind: 'code', from: sourceOffset(span.opening), to: sourceOffset(span.end),
      start: sourceOffset(span.start), end: sourceOffset(span.stop) };
    for (let row = first; row <= last; row++) {
      const context = contextAt(row);
      context.tokens.push(token);
      if (row > first) context.skip = Math.min(rows[row].length, span.end - offsets[row]);
    }
  }
  return contexts;
}

export function markdownPreviewScanner(note, allowBare = false) {
  const attachments = attachmentLinks(note), lineCache = new Map();
  function lineTokens(text, heading, preceding, context) {
    const key = !context && text.length <= 4096 ? `${heading ? 'h' : preceding}\n${text}` : null;
    const cached = lineCache.get(key);
    if (cached) {
      lineCache.delete(key); lineCache.set(key, cached);
      return cached;
    }
    const tags = heading ? [] : inlineSpans(text, undefined, context?.protected, () => preceding, allowBare);
    const tokens = [...previewInline(text, tags, attachments, 0, 0, context)];
    if (key !== null) {
      lineCache.set(key, tokens);
      if (lineCache.size > 512) lineCache.delete(lineCache.keys().next().value);
    }
    return tokens;
  }
  return text => previewDocument(text, lineTokens, allowBare);
}

export function createMarkdownPreview(text, note) {
  return markdownPreviewScanner(note)(text);
}

export function markdownTags(text) {
  if (!text.includes('#')) return [];
  const tags = new Set();
  for (const { kind, from, to } of markdownPreviewScanner(undefined, true)(text)()) {
    if (kind !== 'tag' || to <= from + 1) continue;
    let path = '';
    for (const part of text.slice(from + 1, to).split('/')) {
      path = path ? `${path}/${part}` : part;
      tags.add(path);
    }
  }
  return [...tags];
}

export function initialEditorSelection(content, scan = markdownPreviewScanner(undefined, true)) {
  if (!content.includes('#')) return content.length;
  const tags = [...scan(content)()].filter(token => token.kind === 'tag' && token.to > token.from + 1);
  let cursor = content.trimEnd().length;
  let trailing = false;
  for (const { from, to } of tags.reverse()) {
    if (to !== cursor) break;
    trailing = true;
    cursor = content.slice(0, from).trimEnd().length;
  }
  return trailing && cursor > 0 ? cursor : content.length;
}

export function writingTagContext(text, caret, scan = markdownPreviewScanner(undefined, true)) {
  const hash = text.lastIndexOf('#', caret - 1);
  if (caret <= 0 || hash < 0 || /[\p{White_Space}`]/u.test(text.slice(hash, caret))) return null;
  const tags = [...scan(text)()].filter(token => token.kind === 'tag');
  const active = tags.find(({ from, to }) => from < caret && caret <= to);
  if (!active) return null;
  return { from: active.from, to: active.to, prefix: text.slice(active.from + 1, caret),
    used: new Set(tags.filter(tag => tag !== active && tag.to > tag.from + 1)
      .map(({ from, to }) => text.slice(from + 1, to).toLowerCase())) };
}

export function matchWritingTags(tags, { prefix, used }, limit = 8) {
  const start = [], contains = [];
  prefix = prefix.toLowerCase();
  for (const tag of tags) {
    const name = tag.toLowerCase();
    if (used.has(name)) continue;
    if (name.startsWith(prefix)) {
      start.push(tag);
      if (start.length === limit) return start;
    } else if (contains.length < limit && name.includes(prefix)) contains.push(tag);
  }
  return [...start, ...contains].slice(0, limit);
}

function previewDocument(text, lineTokens, writingTags) {
  const lines = text.split(/\r\n?|\n/);
  const starts = [0, ...Array.from(text.matchAll(/\r\n?|\n/g), match => match.index + match[0].length)];
  const fences = writingTags ? summaryFenceLines(lines) : null;
  const blocks = [...markdownBlocks(fences ? lines.map((line, row) => fences.has(row) ? '' : line) : lines)];
  const blockStarts = blocks.map(block => starts[block.from]);
  const codeBlocks = new Map(), parsedRows = new Map();
  return function* visibleTokens(from = 0, to = text.length) {
    const first = rowAt(starts, from), last = rowAt(starts, to);
    const emitted = new Set();
    for (let index = rowAt(blockStarts, from); index < blocks.length; index++) {
      const block = blocks[index];
      const { type, from: start, to: stop, bodyEnd, items, prefixes } = block;
      if (start > last) break;
      if (stop <= first) continue;
      if (!codeBlocks.has(start)) codeBlocks.set(start, previewCodeRows(lines, block, starts));
      const code = codeBlocks.get(start);
      for (let row = Math.max(start, first); row < Math.min(stop, last + 1); row++) {
        const lineStart = starts[row], lineEnd = lineStart + lines[row].length;
        const item = items?.[row - start];
        const prefix = item?.prefix ?? prefixes?.[row - start] ?? 0;
        if (type !== 'p') {
          yield { kind: item?.type ?? type, from: lineStart, to: lineEnd, prefix: lineStart + prefix,
            ...(item?.checked !== undefined ? { checked: item.checked } : {}),
            ...(type === 'pre' && (row === start || row === bodyEnd) ? { fenceMarker: true } : {}) };
        }
        if (type === 'pre' || type === 'hr') continue;
        const context = code?.get(row - start);
        for (const token of context?.tokens ?? []) {
          if (!emitted.has(token)) { emitted.add(token); yield token; }
        }
        if (!parsedRows.has(row)) {
          const value = lines[row].slice(prefix), preceding = lines[row][prefix - 1] ?? '';
          parsedRows.set(row, lineTokens(value, type.startsWith('h'), preceding, context)
            .map(token => shiftToken(token, lineStart + prefix)));
        }
        yield* parsedRows.get(row);
      }
    }
  };
}
