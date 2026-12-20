const tagBoundary = /[\p{White_Space}\p{P}]/u;
const han = /\p{Script=Han}/u;
const highlight = /(?<![=])==(?=[^\s=])([^\n]*?[^\s=\n])==(?!=)/g;
const protectedText = /\\[^\n]|(?:(?<![A-Za-z0-9+.-])[A-Za-z][A-Za-z0-9+.-]*:\/\/|www\.)[^\s<>]+|<[^<>\n]*>|!?\[[^\[\]\n]*\](?:\([^()\n]*\)|\[[^\[\]\n]*\])?/gu;
const fenced = /^ {0,3}(`{3,}|~{3,})/;
const protectedLine = /^(?: {4}|\t| {0,3}(?:#{1,6}(?:\s|$)|\[[^\]]+]:))/;
const dividerLine = /^ {0,3}(?:(?:-[ \t]*){3,}|(?:\*[ \t]*){3,}|(?:_[ \t]*){3,})$/;
const paragraphBoundary = /^(?:#{1,6}\s| {0,3}>| {0,3}`{3}| {0,3}~{3}|[ \t]*[-+*]\s|[ \t]*\d+\.\s)/;
const taskPrefix = /^\[([ xX])\][ \t]+/;
const summaryListPrefix = /^([ \t]*(?:([-+*])|\d+[.)])[ \t]+)/;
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
    const lastBody = kept.findLastIndex(line => line?.trim());
    return lines.map((line, index) => index > lastBody && kept[index] === null ? '' : line);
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
