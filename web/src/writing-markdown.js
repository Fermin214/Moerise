import { chineseLinkEnd, highlightPattern, tagSpans } from './markdown.js';

export const protectedTagNode = /^(?:ATXHeading\d|SetextHeading\d|FencedCode|CodeBlock|InlineCode|Link|Image|Autolink|URL|LinkReference|Escape|HTMLTag|HTMLBlock)$/;

export function tagAllowed(tree, from, to, slice) {
  let allowed = true;
  tree.iterate({ from, to, enter(node) {
    if (node.name === 'Blockquote') {
      let lineStart = from;
      while (lineStart > 0 && slice(lineStart - 1, lineStart) !== '\n') lineStart--;
      if (slice(lineStart, from).endsWith('>')) allowed = false;
    }
    if (node.from < to && node.to > from && protectedTagNode.test(node.name)) {
      if (node.name !== 'URL' || !chineseLinkEnd.test(slice(node.from, from))) allowed = false;
      return false;
    }
  } });
  return allowed;
}

function* writingTags(text, tree, allowBare) {
  for (const span of tagSpans(text, allowBare)) {
    if (allowBare && !span.tag && tree.resolveInner(span.start, 1).name === 'HeaderMark' &&
        /(?:^|\n) {0,3}#\s*$/.test(text.slice(0, span.end))) yield span;
    else if (tagAllowed(tree, span.start, span.end, (from, to) => text.slice(from, to))) yield span;
  }
}

export function initialEditorSelection(content, tree) {
  let cursor = content.trimEnd().length;
  const tags = [...writingTags(content, tree, false)].reverse();
  let index = 0;
  while (tags[index]?.end === cursor) {
    const line = content.lastIndexOf('\n', cursor - 1) + 1;
    let start = cursor;
    while (tags[index]?.end === start && tags[index].start >= line) {
      start = tags[index++].start;
      while (start > line && /[ \t]/.test(content[start - 1])) start--;
    }
    if (start !== line) break;
    cursor = content.slice(0, line).trimEnd().length;
  }
  return cursor > 0 && cursor < content.trimEnd().length ? cursor : content.length;
}

export function writingTagContext(text, caret, tree) {
  const tags = [...writingTags(text, tree, true)];
  const active = tags.find(({ start, end }) => start < caret && caret <= end);
  if (!active) return null;
  return { from: active.start, to: active.end, prefix: text.slice(active.start + 1, caret),
    used: new Set(tags.filter(tag => tag !== active && tag.tag).map(tag => tag.tag.toLowerCase())) };
}

const continuation = /^([ \t]*)(> |[-*] (?:\[[ xX]\] )?|\d{1,9}\. )/;

export function continueWriting(line) {
  const match = continuation.exec(line);
  if (!match) return null;
  const [, indent, marker] = match;
  if (!line.slice(match[0].length).trim()) return '';
  return '\n' + indent + (marker.includes('[') ? `${marker[0]} [ ] ` :
    /^\d/.test(marker) ? `${parseInt(marker, 10) + 1}. ` : marker);
}

export function normalizeWritingPrefix(line) {
  return line === '》' ? '> ' : line === '- []' || line === '- 【】' ? '- [ ] ' : null;
}

export function toggleQuoteLines(block, from, to) {
  const lines = block.split('\n');
  const quoted = lines.map(line => /^( {0,3})>[ \t]?/.exec(line));
  const remove = lines.some(line => line.trim()) && lines.every((line, i) => !line.trim() || quoted[i]);
  if (from === to && lines.length === 1 && !lines[0].trim()) {
    return { from: 0, to: block.length, insert: '> ', anchor: 2, head: 2 };
  }
  let offset = 0, anchor = from, head = to;
  const nextLines = lines.map((line, i) => {
    const match = quoted[i];
    const indent = line.match(/^[ \t]*/)[0];
    let start = remove ? match?.[1].length ?? 0 : indent.length <= 3 && !indent.includes('\t') ? indent.length : 0;
    let length = 0, prefix = '';
    if (remove && match) length = match[0].length - start;
    else if (!remove && !match) {
      if (line.trim()) prefix = '> ';
      else { start = 0; length = line.length; prefix = '>'; }
    }
    const at = offset + start;
    const shift = point => point < at ? point : Math.max(at + prefix.length, point + prefix.length - length);
    anchor = shift(anchor);
    head = shift(head);
    const next = line.slice(0, start) + prefix + line.slice(start + length);
    offset += next.length + 1;
    return next;
  });
  return { from: 0, to: block.length, insert: nextLines.join('\n'), anchor, head };
}

export function* writingHighlights(text) {
  for (const match of text.matchAll(new RegExp(highlightPattern.source, 'gu'))) {
    if (!/(?:^|[^\\])(?:\\\\)*\\$/.test(match[1]) && !/(?:^|[^\\])(?:\\\\)*\\$/.test(text.slice(0, match.index))) {
      yield { from: match.index, to: match.index + match[0].length };
    }
  }
}
