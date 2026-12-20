import { MarkdownIt } from './md-vendor.js';
import { attachmentURL, rasterImage } from './routes.js';
import { prepareImage } from './media.js';

export { walkSummaryBody } from './walk-summary.js';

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

const tagName = /[\p{L}\p{N}\p{M}\p{So}_+&\u200D-]+(?:\/[\p{L}\p{N}\p{M}\p{So}_+&\u200D-]+)*/uy;
const tagSeparator = char => !'#/\\_'.includes(char) && /[\p{White_Space}\p{P}]/u.test(char);
export const chineseLinkEnd = /[。、「」『』，；：！？（）【】]/u;
export const highlightPattern = /(?<!=)(?!(?<=[^\s\p{P}])==\p{P})==([^\s=](?:(?:(?!==)[^\n])*?[^\s=])?)==(?!=)/guy;

export function* tagSpans(text, allowBare = false) {
  let previousEnd = -1;
  for (let start = text.indexOf('#'); start >= 0; start = text.indexOf('#', start + 1)) {
    const previous = text.charCodeAt(start - 1);
    const left = start ? String.fromCodePoint(text.codePointAt(start - (previous >= 0xDC00 && previous <= 0xDFFF &&
      /[\uD800-\uDBFF]/.test(text[start - 2] || '') ? 2 : 1))) : '';
    tagName.lastIndex = start + 1;
    const tag = tagName.exec(text)?.[0] ?? '';
    const end = start + 1 + tag.length;
    const adjacent = previousEnd === start;
    previousEnd = end;
    if (!adjacent && (tag || allowBare) && (!left || tagSeparator(left) || /\p{Script=Han}/u.test(left)) &&
        (end === text.length || tagSeparator(String.fromCodePoint(text.codePointAt(end))))) yield { start, end, tag };
  }
}

export function flipTaskAtOffset(content, offset) {
  if (!Number.isInteger(offset) || content[offset - 1] !== '[' || content[offset + 1] !== ']') return null;
  const mark = content[offset];
  if (mark !== ' ' && mark !== 'x' && mark !== 'X') return null;
  return content.slice(0, offset) + (mark === ' ' ? 'x' : ' ') + content.slice(offset + 1);
}

const md = new MarkdownIt({ html: false, breaks: true, linkify: true });
md.linkify.set({ fuzzyLink: true });
md.block.ruler.before('list', 'ordered-no-space', (state, startLine, endLine, silent) => {
  const start = state.bMarks[startLine] + state.tShift[startLine];
  const line = state.src.slice(start, state.eMarks[startLine]);
  if (!/^\d{1,9}[.)]\S/.test(line)) return false;
  if (silent) return true;
  let stopLine = startLine + 1;
  while (stopLine < endLine && state.src.slice(state.bMarks[stopLine] + state.tShift[stopLine], state.eMarks[stopLine]).trim() &&
      !/^\s*(?:[-+*]|\d{1,9}[.)])\s+/.test(
        state.src.slice(state.bMarks[stopLine] + state.tShift[stopLine], state.eMarks[stopLine]))) {
    stopLine++;
  }
  const token = state.push('paragraph_open', 'p', 1);
  token.map = [startLine, stopLine];
  const inline = state.push('inline', '', 0);
  inline.map = [startLine, stopLine];
  inline.content = state.src.slice(start, state.eMarks[stopLine - 1]);
  inline.children = [];
  state.push('paragraph_close', 'p', -1);
  state.line = stopLine;
  return true;
}, { alt: ['paragraph'] });
for (const method of ['match', 'matchAtStart']) {
  const match = md.linkify[method].bind(md.linkify);
  const trim = link => {
    const end = link.raw.search(chineseLinkEnd);
    if (end < 0) return link;
    const removed = link.raw.length - end;
    link.raw = link.raw.slice(0, end);
    link.text = link.text.slice(0, -removed);
    link.url = link.url.slice(0, -removed);
    link.lastIndex -= removed;
    return link;
  };
  md.linkify[method] = text => {
    const result = match(text);
    return method === 'match' ? result?.map(trim) ?? null : result && trim(result);
  };
}

md.core.ruler.before('inline', 'note-source', state => {
  for (let index = 0; index < state.tokens.length; index++) {
    const token = state.tokens[index];
    if (token.type !== 'inline') continue;
    const parent = state.tokens[index - 1];
    const item = state.tokens[index - 2];
    if (parent?.type === 'heading_open') token.meta = { heading: true };
    if (item?.type === 'list_item_open' && parent?.type === 'paragraph_open' && item.map[0] === token.map[0]) {
      const task = /^\[([ xX])\][ \t]+/.exec(token.content);
      if (task) {
        token.meta = { task: { checked: task[1] !== ' ', firstLine: token.content.split('\n', 1)[0].trimEnd() } };
        token.content = token.content.slice(task[0].length);
      }
    }
  }
});
md.core.ruler.after('inline', 'note-quote-boundary', state => {
  const sourceLines = state.src.split('\n');
  for (const token of state.tokens) {
    if (token.type !== 'inline' || !token.map || !token.children?.length) continue;
    const rows = token.content.split('\n');
    let offset = 0;
    for (const [row, text] of rows.entries()) {
      if (/^ {0,3}>#/.test(sourceLines[token.map[0] + row] || '')) {
        const end = offset + text.length;
        for (const child of token.children) {
          if (child.type === 'note_tag' && child.meta.start >= offset && child.meta.end <= end) child.type = 'text';
        }
      }
      offset += text.length + 1;
    }
  }
});
md.core.ruler.after('inline', 'note-heading', state => {
  for (const token of state.tokens) {
    if (!token.meta?.heading) continue;
    for (const child of token.children) if (child.type === 'note_tag') child.type = 'text';
  }
});
md.inline.ruler.before('text', 'note-tag', (state, silent) => {
  if (state.src[state.pos] !== '#' || state.linkLevel) return false;
  state.noteTags ??= new Map(Array.from(tagSpans(state.src), span => [span.start, span]));
  const span = state.noteTags.get(state.pos);
  if (!span || span.end > state.posMax) return false;
  const lineStart = state.src.lastIndexOf('\n', span.start - 1) + 1;
  const prefix = state.src.slice(lineStart, span.start);
  if (prefix.endsWith('>') || /<[^>]*$/.test(prefix) || /(?:[:/]\/|\bwww\.)[^\s<>]*$/i.test(prefix)) return false;
  if (!silent) {
    const token = state.push('note_tag', '', 0);
    token.content = `#${span.tag}`;
    token.meta = span;
  }
  state.pos = span.end;
  return true;
});
md.inline.ruler.before('text', 'mark', (state, silent) => {
  if (!state.src.startsWith('==', state.pos)) return false;
  highlightPattern.lastIndex = state.pos;
  const match = highlightPattern.exec(state.src);
  if (!match || state.pos + match[0].length > state.posMax || /(?:^|[^\\])(?:\\\\)*\\$/.test(match[1])) return false;
  if (!silent) {
    state.push('mark_open', 'mark', 1);
    const max = state.posMax;
    state.pos += 2;
    state.posMax = state.pos + match[1].length;
    md.inline.tokenize(state);
    state.posMax = max;
    state.push('mark_close', 'mark', -1);
  }
  state.pos = match.index + match[0].length;
  return true;
});

export function markdownTags(text) {
  if (!text.includes('#')) return [];
  const tags = new Set();
  for (const token of md.parse(text, {})) {
    for (const child of token.children ?? []) {
      if (child.type !== 'note_tag') continue;
      let path = '';
      for (const part of child.meta.tag.split('/')) {
        path = path ? `${path}/${part}` : part;
        tags.add(path);
      }
    }
  }
  return [...tags];
}

function removeTagLines(lines, tokens, tags) {
  if (!tags.size) return lines;
  const removed = new Set();
  for (const token of tokens) {
    if (token.type !== 'inline' || !token.map || !token.children.some(child => child.type === 'note_tag')) continue;
    const spans = token.children.filter(child => child.type === 'note_tag').map(child => child.meta);
    let start = 0, index = 0;
    for (const [row, text] of token.content.split('\n').entries()) {
      const end = start + text.length;
      const line = lines[token.map[0] + row];
      let cursor = start, onlyTags = true;
      while (index < spans.length && spans[index].start < end) {
        const span = spans[index++];
        if (token.content.slice(cursor, span.start).trim() || !tags.has(span.tag)) onlyTags = false;
        cursor = span.end;
      }
      if (line?.text.trim() === text.trim() && onlyTags && cursor > start && !token.content.slice(cursor, end).trim()) {
        removed.add(token.map[0] + row);
      }
      start = end + 1;
    }
  }
  const kept = [];
  for (let index = 0; index < lines.length;) {
    if (!removed.has(index) && lines[index].text.trim()) { kept.push(lines[index++]); continue; }
    const start = index;
    let tagOnly = false, blank;
    while (index < lines.length && (removed.has(index) || !lines[index].text.trim())) {
      if (removed.has(index)) tagOnly = true;
      else blank ??= lines[index];
      index++;
    }
    if (!tagOnly) kept.push(...lines.slice(start, index));
    else if (kept.length && index < lines.length && blank) kept.push(blank);
  }
  return kept;
}

export function renderMarkdown(text, note, { onTag, renderedTags = new Set(), onToggleTask } = {}) {
  const attachments = attachmentLinks(note), tags = new Set(note?.tags || []);
  const starts = [0, ...Array.from(text.matchAll(/\r\n?|\n/g), match => match.index + match[0].length)];
  const lines = text.split(/\r\n?|\n/).map((text, row) => ({ text, start: starts[row] }));
  const parsed = md.parse(text, {});
  const kept = removeTagLines(lines, parsed, tags);
  const tokens = kept.length === lines.length ? parsed : md.parse(kept.map(line => line.text).join('\n'), {});
  const fragment = document.createDocumentFragment();

  function render(parent, tokens) {
    const stack = [parent];
    const orderedLists = [];
    const listMarker = /^\s*(?:[-+*]|\d{1,9}[.)])\s+/;
    const splitOrderedList = token => {
      const row = token.map?.[0];
      if (row == null || row === 0) return false;
      const previous = kept[row - 1]?.text;
      return !!previous?.trim() && !listMarker.test(previous);
    };
    for (let index = 0; index < tokens.length; index++) {
      const token = tokens[index];
      let node = stack.at(-1);
      if (token.hidden) continue;
      if (token.type === 'ordered_list_open') {
        const element = document.createElement('ol');
        const start = Number(token.attrGet('start') || 1);
        element.start = start;
        node.append(element);
        stack.push(element);
        orderedLists.push(element);
        continue;
      }
      if (token.type === 'ordered_list_close') {
        stack.pop();
        orderedLists.pop();
        continue;
      }
      if (token.type === 'list_item_open' && orderedLists.length &&
          stack.at(-1) === orderedLists.at(-1) && splitOrderedList(token)) {
        const parent = stack.at(-2);
        const element = document.createElement('ol');
        element.start = Number(token.info || 1);
        parent.append(element);
        stack[stack.length - 1] = element;
        orderedLists[orderedLists.length - 1] = element;
        node = element;
      }
      if (token.type === 'inline') {
        const task = token.meta?.task;
        if (task) {
          const line = kept[token.map[0]];
          const at = line.text.lastIndexOf(task.firstLine);
          if (at >= 0) {
            const offset = line.start + at + 1, checked = task.checked;
            const item = tokens[index - 1].hidden ? node : stack.at(-2);
            item.className = 'task-item';
            item.setAttribute('data-checked', String(checked));
            const box = document.createElement('button');
            box.type = 'button';
            box.className = 'task-toggle task-box';
            box.setAttribute('role', 'checkbox');
            box.setAttribute('aria-checked', String(checked));
            box.setAttribute('data-task-offset', String(offset));
            box.disabled = !onToggleTask;
            box.textContent = checked ? '✓' : '';
            if (onToggleTask) box.addEventListener('click', () => onToggleTask(offset));
            node.append(box);
          }
        }
        render(node, token.children);
      } else if (token.type === 'note_tag' && tags.has(token.meta.tag)) {
        const control = document.createElement(onTag ? 'button' : 'span');
        control.className = 'inline-tag';
        control.textContent = token.content;
        if (onTag) { control.type = 'button'; control.addEventListener('click', () => onTag(token.meta.tag)); }
        node.append(control);
        renderedTags.add(token.meta.tag);
      } else if (token.type === 'text' || token.type === 'note_tag') {
        node.append(document.createTextNode(token.content));
      } else if (token.type === 'softbreak' || token.type === 'hardbreak') {
        node.append(document.createElement('br'), document.createTextNode('\n'));
      } else if (token.type === 'fence' || token.type === 'code_block' || token.type === 'code_inline') {
        const code = document.createElement('code');
        code.textContent = token.type === 'code_inline' ? token.content : token.content.replace(/\n$/, '');
        if (token.type === 'code_inline') node.append(code);
        else {
          const pre = document.createElement('pre');
          pre.append(code); node.append(pre);
        }
      } else if (token.type === 'image') {
        const src = token.attrGet('src'), target = linkTarget(src, attachments);
        if (target?.image) {
          const image = document.createElement('img');
          image.src = target.url; image.alt = token.content;
          prepareImage(image, target.key); node.append(image);
        } else node.append(document.createTextNode(`![${token.content}](${src})`));
      } else if (token.type === 'link_open') {
        const href = token.attrGet('href'), target = linkTarget(href, attachments);
        if (target) {
          const link = document.createElement('a');
          link.href = target.url; link.rel = 'noopener noreferrer';
          if (/^https?:/.test(target.url)) link.target = '_blank';
          node.append(link); stack.push(link);
        } else {
          const end = tokens.findIndex((child, at) => at > index && child.type === 'link_close');
          const label = tokens.slice(index + 1, end).map(child => child.content).join('');
          node.append(document.createTextNode(token.info === 'auto' ? label : `[${label}](${href})`));
          index = end;
        }
      } else if (token.nesting === -1) stack.pop();
      else if (token.tag) {
        const element = document.createElement(token.tag === 's' ? 'del' : token.tag);
        if (token.tag === 'ol' && token.attrGet('start')) element.start = Number(token.attrGet('start'));
        if (token.tag === 'li' && orderedLists.length && stack.at(-1) === orderedLists.at(-1) && token.info) {
          element.setAttribute('value', token.info);
        }
        node.append(element);
        if (token.nesting === 1) stack.push(element);
      }
    }
  }
  render(fragment, tokens);
  return fragment;
}
