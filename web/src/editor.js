import { Compartment, Decoration, EditorState, EditorView, GFM, ViewPlugin, WidgetType, defaultKeymap, history, historyKeymap, keymap, markdown, placeholder, syntaxTree } from './cm-editor.js';
import { chineseLinkEnd, matchWritingTags, safeLink, tagSpans } from './markdown.js';
import { continueWriting, initialEditorSelection, normalizeWritingPrefix, tagAllowed, toggleQuoteLines, writingHighlights, writingTagContext } from './writing-markdown.js';
import { editorSource, sourceText } from './editor-source.js';
import { l, resolveText, setAttr } from './i18n.js';

const lineClasses = {
  h1: 'cm-md-h1', h2: 'cm-md-h2', h3: 'cm-md-h3', h4: 'cm-md-h4', h5: 'cm-md-h5', h6: 'cm-md-h6',
  blockquote: 'cm-md-quote', ul: 'cm-md-ul', ol: 'cm-md-ol', pre: 'cm-md-fence', hr: 'cm-md-divider',
};
const lineStyles = Object.fromEntries(Object.entries(lineClasses).map(([kind, className]) =>
  [kind, Decoration.line({ class: className })]));
const fenceMarker = Decoration.line({ class: 'cm-md-fence cm-md-fence-marker' });
const inlineClasses = {
  strong: 'cm-md-strong', em: 'cm-md-em', del: 'cm-md-del', code: 'cm-md-code', a: 'cm-md-link', tag: 'cm-md-tag', mark: 'cm-md-mark',
};
const inlineStyles = Object.fromEntries(Object.entries(inlineClasses).map(([kind, className]) =>
  [kind, Decoration.mark({ class: className })]));
const marker = Decoration.mark({ class: 'cm-md-marker' });
const ordinal = Decoration.mark({ class: 'cm-md-marker cm-md-ordinal' });
const hidden = Decoration.replace({});
const writingKeymap = defaultKeymap.filter(binding => binding.key !== 'Escape');
let nextTagList = 0;

const hasFiles = transfer => transfer?.types.includes('Files') || !!transfer?.files.length;

export function bindAttachmentDrop(form, onFiles) {
  let depth = 0;
  const reset = () => { depth = 0; form.classList.remove('is-drop-target'); };
  form.addEventListener('dragenter', event => {
    if (!hasFiles(event.dataTransfer)) return;
    event.preventDefault();
    depth++;
    form.classList.add('is-drop-target');
  });
  form.addEventListener('dragover', event => {
    if (!hasFiles(event.dataTransfer)) return;
    event.preventDefault();
    event.dataTransfer.dropEffect = 'copy';
  });
  form.addEventListener('dragleave', () => { if (depth && --depth === 0) reset(); });
  form.addEventListener('drop', event => {
    reset();
    if (event.defaultPrevented || !hasFiles(event.dataTransfer)) return;
    event.preventDefault();
    onFiles([...event.dataTransfer.files]);
  });
  return reset;
}
class Bullet extends WidgetType {
  constructor(checked) { super(); this.checked = checked; }
  toDOM(view) {
    const node = view.dom.ownerDocument.createElement('span');
    node.className = this.checked === undefined ? 'cm-md-bullet' : 'task-box';
    node.textContent = this.checked === undefined ? '•' : this.checked ? '✓' : '';
    node.setAttribute('aria-hidden', 'true');
    return node;
  }
  ignoreEvent() { return false; }
}
const bullet = Decoration.replace({ widget: new Bullet() });
const tasks = [false, true].map(checked => Decoration.replace({ widget: new Bullet(checked) }));

const inlineNodes = { StrongEmphasis: 'strong', Emphasis: 'em', Strikethrough: 'del', InlineCode: 'code', Link: 'a', Autolink: 'a', URL: 'a' };
const markdownLanguage = markdown({ extensions: GFM, addKeymap: false });

function liveDecorations(view, composing) {
  const { doc, selection } = view.state, tree = syntaxTree(view.state);
  const slice = (from, to) => doc.sliceString(from, to);
  const intersects = (from, to) => selection.ranges.some(range => range.from <= to && range.to >= from);
  const activeLine = line => intersects(line.from, line.to);
  const decorations = [], lines = new Map(), quoteLines = new Set(), visited = new Set();
  const add = (style, from, to) => { if (from < to) decorations.push(style.range(from, to)); };
  for (const visible of view.visibleRanges) {
    const syntax = (from, to, style = hidden, reveal = intersects(from, to)) => {
      if (from < visible.from || to > visible.to) return;
      add(reveal || composing && activeLine(doc.lineAt(from)) ? marker : style, from, to);
    };
    tree.iterate({ from: visible.from, to: visible.to, enter(ref) {
      const { name, from, to, node } = ref;
      if (name === 'Blockquote') {
        const first = doc.lineAt(Math.max(from, visible.from)).number;
        const last = doc.lineAt(Math.min(to, visible.to)).number;
        for (let row = first; row <= last; row++) quoteLines.add(doc.line(row).from);
        return;
      }
      const key = "" + from + ':' + to + ':' + name;
      if (visited.has(key)) return;
      visited.add(key);
      if (name === 'FencedCode' || name === 'CodeBlock') {
        const first = doc.lineAt(Math.max(from, visible.from)).number;
        const last = doc.lineAt(Math.min(to, visible.to)).number;
        for (let row = first; row <= last; row++) lines.set(doc.line(row).from, lineStyles.pre);
        for (const mark of node.getChildren('CodeMark')) lines.set(doc.lineAt(mark.from).from, fenceMarker);
        return false;
      } else if (/^(?:ATX|Setext)Heading[1-6]$/.test(name)) {
        const line = doc.lineAt(from);
        lines.set(line.from, lineStyles['h' + name.at(-1)]);
        for (const mark of node.getChildren('HeaderMark')) {
          const row = doc.lineAt(mark.from);
          const end = mark.to + (/^[ \t]*/.exec(slice(mark.to, row.to))[0].length);
          syntax(mark.from, end, hidden, activeLine(row));
        }
      } else if (name === 'QuoteMark') {
        const line = doc.lineAt(from);
        syntax(from, to + Number(slice(to, to + 1) === ' '), hidden, activeLine(line));
      } else if (name === 'ListItem') {
        const mark = node.getChild('ListMark');
        if (!mark) return;
        const line = doc.lineAt(mark.from), ordered = node.parent?.name === 'OrderedList';
        if (!lines.has(line.from)) lines.set(line.from, lineStyles[ordered ? 'ol' : 'ul']);
        const task = node.getChild('Task')?.getChild('TaskMarker');
        const end = task?.to ?? mark.to;
        const prefix = end + (/^[ \t]*/.exec(slice(end, line.to))[0].length);
        if (ordered && !task) add(ordinal, mark.from, prefix);
        else syntax(mark.from, prefix, task ? tasks[Number(/[xX]/.test(slice(task.from, task.to)))] : bullet, activeLine(line));
      } else if (name === 'HorizontalRule') {
        lines.set(doc.lineAt(from).from, lineStyles.hr);
        syntax(from, to, hidden, activeLine(doc.lineAt(from)));
      } else if (Object.hasOwn(inlineNodes, name)) {
        let start = from, end = to, last = to;
        const marks = node.getChildren({ Link: 'LinkMark', Autolink: 'LinkMark', InlineCode: 'CodeMark',
          Emphasis: 'EmphasisMark', StrongEmphasis: 'EmphasisMark', Strikethrough: 'StrikethroughMark' }[name] ?? '');
        if (marks.length >= 2) { start = marks[0].to; end = marks[1].from; }
        if (name === 'URL') {
          const value = slice(from, to), stop = value.search(chineseLinkEnd);
          if (stop >= 0) last = end = from + stop;
          if (!safeLink(value.slice(0, end - from)) && !/^www\.|^[^@\s]+@/i.test(value)) return false;
        }
        if (name === 'Link') {
          const url = node.getChild('URL');
          if (url && !safeLink(slice(url.from, url.to))) return false;
        }
        add(inlineStyles[inlineNodes[name]], Math.max(start, visible.from), Math.min(end, visible.to));
        syntax(from, start, hidden, intersects(from, last));
        syntax(end, last, hidden, intersects(from, last));
        if (name === 'Link' || name === 'Autolink' || name === 'InlineCode') return false;
      }
    } });
    for (let row = doc.lineAt(visible.from).number; row <= doc.lineAt(visible.to).number; row++) {
      const line = doc.line(row);
      for (const span of tagSpans(line.text)) {
        const from = line.from + span.start, to = line.from + span.end;
        if (from >= visible.from && to <= visible.to && tagAllowed(tree, from, to, slice)) add(inlineStyles.tag, from, to);
      }
      for (const span of writingHighlights(line.text)) {
        const from = line.from + span.from, to = line.from + span.to;
        if (!tagAllowed(tree, from, to, slice)) continue;
        add(inlineStyles.mark, Math.max(from + 2, visible.from), Math.min(to - 2, visible.to));
        syntax(from, from + 2, hidden, intersects(from, to));
        syntax(to - 2, to, hidden, intersects(from, to));
      }
    }
  }
  for (const [from, style] of lines) decorations.push(style.range(from));
  for (const from of quoteLines) decorations.push(lineStyles.blockquote.range(from));
  return Decoration.set(decorations, true);
}

export function createMarkdownEditor({ host, id, ariaLabel, placeholder: hint, initialValue = '', readOnly = false,
  onChange, onSubmit, onFiles, writingTags, writingToolbar }) {
  const access = new Compartment(), language = new Compartment();
  let locked = readOnly, composing = false, destroyed = false, compositionRevision = 0;
  const tagList = writingTags && host.ownerDocument.createElement('div');
  const floating = tagList && typeof tagList.showPopover === 'function';
  const listeners = tagList && new AbortController();
  let choices = [], focusedTag = 0, tagRange = null, tagsActive = false;
  if (tagList) {
    tagList.id = `writing-tags-${++nextTagList}`;
    tagList.className = 'writing-tags';
    tagList.tabIndex = -1;
    tagList.hidden = true;
    if (floating) tagList.popover = 'manual';
    tagList.setAttribute('role', 'listbox');
    setAttr(tagList, 'aria-label', l("标签建议"));
    tagList.addEventListener('mousedown', event => event.preventDefault());
  }
  const composingNow = view => composing || view.composing || view.compositionStarted;
  const compositionKey = event => event.isComposing || event.keyCode === 229 || composingNow(view);
  function delegateCompositionKey(event) {
    if (!['ArrowUp', 'ArrowDown', 'Enter', 'Escape'].includes(event.key) || !compositionKey(event)) return;
    event.stopPropagation();
    if (event.key === 'Enter' && (event.ctrlKey || event.metaKey)) event.preventDefault();
  }
  function closeTags(view) {
    if (!tagList || tagList.hidden) return;
    if (floating) tagList.hidePopover();
    tagList.hidden = true;
    view.contentDOM.removeAttribute('aria-activedescendant');
  }
  function positionTags(view) {
    if (!tagList || tagList.hidden || composingNow(view)) return;
    view.requestMeasure({
      key: tagList,
      read() {
        if (tagList.hidden) return null;
        const caret = view.coordsAtPos(view.state.selection.main.head, -1);
        const editor = view.scrollDOM.getBoundingClientRect();
        if (!caret || caret.bottom < editor.top || caret.top > editor.bottom) return null;
        const viewport = window.visualViewport;
        const top = (viewport?.offsetTop ?? 0) + 8, left = (viewport?.offsetLeft ?? 0) + 8;
        const bottom = top + (viewport?.height ?? innerHeight) - 16;
        const right = left + (viewport?.width ?? innerWidth) - 16;
        if (caret.bottom < top || caret.top > bottom) return null;
        const width = Math.min(tagList.offsetWidth, right - left);
        const height = Math.min(tagList.scrollHeight + 2, 240);
        const above = caret.top - top - 4;
        const below = Math.min(bottom, writingToolbar?.getBoundingClientRect().top ?? bottom) - caret.bottom - 4;
        const flip = below < height && above > below;
        const maxHeight = Math.max(0, Math.min(height, flip ? above : below));
        return { left: Math.max(left, Math.min(caret.left, right - width)), maxHeight,
          top: flip ? caret.top - maxHeight - 4 : caret.bottom + 4 };
      },
      write(position) {
        if (tagList.hidden) return;
        tagList.style.visibility = position ? '' : 'hidden';
        if (position) {
          tagList.style.left = `${position.left}px`;
          tagList.style.top = `${position.top}px`;
          tagList.style.maxHeight = `${position.maxHeight}px`;
        }
      },
    });
  }
  function selectTag(view, index) {
    focusedTag = index;
    const option = tagList.children[index];
    for (const child of tagList.children) child.setAttribute('aria-selected', String(child === option));
    view.contentDOM.setAttribute('aria-activedescendant', option.id);
    const top = option.getBoundingClientRect(), list = tagList.getBoundingClientRect();
    if (top.top < list.top) tagList.scrollTop += top.top - list.top;
    else if (top.bottom > list.bottom) tagList.scrollTop += top.bottom - list.bottom;
  }
  function acceptTag(view, index) {
    if (!tagRange || locked || composingNow(view)) return;
    const { from, to } = tagRange;
    const insert = `#${choices[index]}${to === view.state.doc.length ? ' ' : ''}`;
    const caret = from + insert.length;
    const change = view.state.update({ changes: { from, to, insert }, selection: { anchor: caret },
      userEvent: 'input.complete', scrollIntoView: true });
    tagsActive = false;
    closeTags(view);
    view.dispatch(change);
    view.focus();
  }
  function refreshTags(view) {
    if (!tagList || composingNow(view)) return;
    const { main, ranges } = view.state.selection;
    if (!tagsActive || locked || !view.hasFocus || !main.empty || ranges.length !== 1) {
      closeTags(view);
      return;
    }
    const previous = tagRange;
    const line = view.state.doc.lineAt(main.head);
    const prefix = line.text.slice(0, main.head - line.from);
    tagRange = prefix.includes('#') ? writingTagContext(view.state.doc.toString(), main.head, syntaxTree(view.state)) : null;
    const next = tagRange && matchWritingTags(writingTags(), tagRange);
    if (!tagRange) tagsActive = false;
    if (!next?.length || next.length === 1 && next[0].toLowerCase() === tagRange.prefix.toLowerCase()) {
      closeTags(view); return;
    }
    if (!tagList.hidden && previous?.from === tagRange.from && next.length === choices.length &&
        next.every((tag, index) => tag === choices[index])) { positionTags(view); return; }
    choices = next;
    tagList.replaceChildren(...choices.map((tag, index) => {
      const option = host.ownerDocument.createElement('button');
      option.type = 'button';
      option.tabIndex = -1;
      option.id = `${tagList.id}-${index}`;
      option.setAttribute('role', 'option');
      option.textContent = `#${tag}`;
      option.addEventListener('click', () => acceptTag(view, index));
      return option;
    }));
    if (tagList.hidden) {
      tagList.style.visibility = 'hidden';
      tagList.hidden = false;
      if (floating) tagList.showPopover();
    }
    selectTag(view, 0);
    positionTags(view);
  }
  function dismissTags(view) {
    if (!tagList || tagList.hidden) return false;
    tagsActive = false;
    closeTags(view);
    return true;
  }
  const preview = ViewPlugin.fromClass(class {
    constructor(view) {
      this.composing = composingNow(view);
      this.decorations = liveDecorations(view, this.composing);
    }
    update(update) {
      const current = composingNow(update.view);
      if (update.docChanged || update.viewportChanged || update.selectionSet || this.composing !== current ||
          syntaxTree(update.startState) !== syntaxTree(update.state)) {
        this.composing = current;
        this.decorations = liveDecorations(update.view, current);
      }
    }
  }, { decorations: plugin => plugin.decorations });
  const readAccess = () => [
    EditorState.readOnly.of(locked), EditorView.editable.of(!locked),
    EditorView.contentAttributes.of({ 'aria-readonly': String(locked), tabindex: '0' }),
  ];
  const localize = () => [
    EditorView.contentAttributes.of({ 'aria-label': resolveText(ariaLabel) }),
    placeholder(resolveText(hint)),
  ];
  function compositionChanged(active, view) {
    if (active) composing = true;
    const revision = ++compositionRevision;
    view.requestMeasure({
      key: preview,
      read() {
        queueMicrotask(() => {
          if (destroyed || revision !== compositionRevision) return;
          composing = active;
          view.dispatch({});
        });
      },
    });
  }
  const submit = view => {
    if (!composingNow(view)) onSubmit();
    return true;
  };
  const continueLine = view => {
    const { doc, readOnly, selection } = view.state;
    const { from, empty } = selection.main;
    if (readOnly || composingNow(view) || !empty || selection.ranges.length !== 1) return false;
    const line = doc.lineAt(from);
    if (line.to !== from) return false;
    const insert = continueWriting(line.text);
    if (insert === null) return false;
    const start = insert ? from : line.from;
    view.dispatch({ changes: { from: start, to: from, insert }, selection: { anchor: start + insert.length },
      userEvent: 'input', scrollIntoView: true });
    return true;
  };
  const stateFor = value => {
    const source = editorSource(value);
    return EditorState.create({ doc: source.doc, extensions: [
      EditorState.lineSeparator.of('\n'),
      source.extensions,
      EditorView.contentAttributes.of(id ? { id } : {}),
      ...(tagList ? [EditorView.contentAttributes.of({
        'aria-controls': tagList.id, 'aria-autocomplete': 'list',
      })] : []),
      EditorView.lineWrapping, access.of(readAccess()), language.of(localize()), history(), markdownLanguage, preview,
      EditorView.inputHandler.of((view, from, to, text) => {
        if (locked || composingNow(view) || from !== to || ![' ', '】'].includes(text)) return false;
        const line = view.state.doc.lineAt(from), prefix = line.text.slice(0, from - line.from);
        const insert = text === ' ' ? normalizeWritingPrefix(prefix) : prefix === '- 【' ? '- [ ] ' : null;
        if (!insert) return false;
        view.dispatch({ changes: { from: line.from, to, insert }, selection: { anchor: line.from + insert.length },
          userEvent: 'input.type', scrollIntoView: true });
        return true;
      }),
      EditorView.domEventObservers({
        compositionstart: (_, view) => compositionChanged(true, view),
        compositionend: (_, view) => compositionChanged(false, view),
      }),
      EditorView.domEventHandlers({
        drop(event) {
          if (!onFiles || !hasFiles(event.dataTransfer)) return false;
          onFiles([...event.dataTransfer.files]);
          return true;
        },
        paste(event) {
          if (!onFiles) return false;
          const images = [...(event.clipboardData?.files ?? [])].filter(file => file.type.startsWith('image/'));
          if (!images.length) return false;
          onFiles(images);
          return true;
        },
        beforeinput(event, view) {
          const { doc, readOnly, selection } = view.state;
          const { from, to } = selection.main;
          if (event.inputType !== 'insertText' || !event.cancelable || typeof event.data !== 'string' ||
              event.isComposing || composingNow(view) || readOnly || doc.lineAt(from).to >= to) return false;
          view.dispatch({ ...view.state.replaceSelection(event.data), userEvent: 'input.type', scrollIntoView: true });
          return true;
        },
        keydown(event, view) {
          if (event.key === 'Escape') return dismissTags(view);
          if (!tagList || tagList.hidden || event.ctrlKey || event.metaKey || event.altKey || event.shiftKey) return false;
          if (event.key === 'Enter') { acceptTag(view, focusedTag); return true; }
          const direction = { ArrowDown: 1, ArrowUp: -1 }[event.key];
          if (!direction) return false;
          selectTag(view, (focusedTag + direction + choices.length) % choices.length);
          return true;
        },
      }),
      keymap.of([
        { key: 'Mod-Enter', run: submit }, { key: 'Ctrl-Enter', run: submit }, { key: 'Cmd-Enter', run: submit },
        { key: 'Enter', run: continueLine }, ...historyKeymap, ...writingKeymap,
      ]),
      EditorView.updateListener.of(update => {
        if (update.docChanged) tagsActive = update.transactions.some(transaction =>
          !transaction.isUserEvent('input.complete') && (transaction.isUserEvent('input') || transaction.isUserEvent('delete')));
        if (!update.view.hasFocus || update.selectionSet && !update.docChanged) tagsActive = false;
        refreshTags(update.view);
        if (!update.docChanged) return;
        host.classList.toggle('is-empty', !update.state.doc.length);
        onChange(sourceText(update.state));
      }),
    ] });
  };
  const view = new EditorView({ state: stateFor(initialValue), parent: host });
  host.addEventListener('keydown', delegateCompositionKey, { capture: true });
  if (tagList) {
    host.after(tagList);
    const reposition = event => { if (event.target !== tagList) positionTags(view); };
    const options = { passive: true, signal: listeners.signal };
    window.addEventListener('scroll', reposition, { ...options, capture: true });
    window.addEventListener('resize', reposition, options);
    window.visualViewport?.addEventListener('scroll', reposition, options);
    window.visualViewport?.addEventListener('resize', reposition, options);
  }
  host.classList.toggle('is-empty', !view.state.doc.length);
  const languageObserver = new MutationObserver(() => view.dispatch({ effects: language.reconfigure(localize()) }));
  languageObserver.observe(host.ownerDocument.documentElement, { attributes: true, attributeFilter: ['lang'] });
  return {
    view,
    getValue: () => sourceText(view.state),
    setValue(value) {
      closeTags(view);
      tagsActive = false;
      composing = false;
      compositionRevision++;
      view.setState(stateFor(value));
      host.classList.toggle('is-empty', !view.state.doc.length);
    },
    setReadOnly(value) {
      if (locked === value) return;
      locked = value;
      view.dispatch({ effects: access.reconfigure(readAccess()) });
    },
    focus: () => view.focus(),
    insertTag() {
      if (!tagList || locked || composingNow(view)) return;
      const { from, to, empty } = view.state.selection.main;
      const active = empty && writingTagContext(view.state.doc.toString(), from, syntaxTree(view.state));
      view.focus();
      if (active) { tagsActive = true; refreshTags(view); return; }
      const before = view.state.doc.sliceString(Math.max(0, from - 1), from);
      const insert = before && !/\s/u.test(before) ? ' #' : '#';
      view.dispatch({ changes: { from, to, insert }, selection: { anchor: from + insert.length },
        userEvent: 'input.type', scrollIntoView: true });
    },
    insertFormat(format) {
      if (format !== 'quote' || locked || composingNow(view)) return;
      const { doc, selection } = view.state;
      const { anchor, head, from, to } = selection.main;
      const startLine = doc.lineAt(from);
      const endPos = to > from && doc.lineAt(to).from === to ? to - 1 : to;
      const endLine = doc.lineAt(endPos);
      const block = doc.sliceString(startLine.from, endLine.to);
      const change = toggleQuoteLines(block, anchor - startLine.from, head - startLine.from);
      view.dispatch({ changes: { from: startLine.from + change.from, to: startLine.from + change.to, insert: change.insert },
        selection: { anchor: startLine.from + change.anchor, head: startLine.from + change.head },
        userEvent: 'input', scrollIntoView: true });
      view.focus();
    },
    refreshTags: () => refreshTags(view),
    handleEscape: () => composingNow(view) || dismissTags(view),
    moveCursorToInitial: () => view.dispatch({ selection: { anchor: initialEditorSelection(view.state.doc.toString(), syntaxTree(view.state)) },
      scrollIntoView: true }),
    moveCursorToEnd: () => view.dispatch({ selection: { anchor: view.state.doc.length }, scrollIntoView: true }),
    isFocused: () => view.hasFocus,
    destroy() {
      destroyed = true;
      languageObserver.disconnect();
      listeners?.abort();
      host.removeEventListener('keydown', delegateCompositionKey, { capture: true });
      tagList?.remove();
      view.destroy();
    },
  };
}
