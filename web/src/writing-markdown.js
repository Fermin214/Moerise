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

export function writingFormat(line, from, to, format) {
  const inline = { bold: '**', highlight: '==', code: '`' }[format];
  if (inline) return { from, to, insert: inline + line.slice(from, to) + inline,
    anchor: from === to ? from + inline.length : to + inline.length * 2 };
  const syntax = { quote: '> ', task: '- [ ] ', list: '- ' }[format];
  const match = continuation.exec(line), indent = line.match(/^[ \t]*/)[0].length;
  const marker = match?.[2] ?? '';
  const matches = format === 'task' ? marker.includes('[') : format === 'list' ? /^[-*] $/.test(marker) : marker === syntax;
  const insert = matches ? '' : syntax;
  return { from: indent, to: indent + marker.length, insert,
    anchor: from < indent ? from : Math.max(indent + insert.length, from - marker.length + insert.length),
    head: to < indent ? to : Math.max(indent + insert.length, to - marker.length + insert.length) };
}

export function* writingHighlights(text) {
  for (const match of text.matchAll(new RegExp(highlightPattern.source, 'gu'))) {
    if (!/(?:^|[^\\])(?:\\\\)*\\$/.test(match[1]) && !/(?:^|[^\\])(?:\\\\)*\\$/.test(text.slice(0, match.index))) {
      yield { from: match.index, to: match.index + match[0].length };
    }
  }
}
