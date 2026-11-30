import { Compartment, Decoration, EditorState, EditorView, ViewPlugin, WidgetType, defaultKeymap, history, historyKeymap, keymap, placeholder } from './cm-editor.js';
import { markdownPreviewScanner } from './markdown.js';
import { editorSource, sourceText } from './editor-source.js';
import { resolveText } from './i18n.js';

const lineClasses = {
  h1: 'cm-md-h1', h2: 'cm-md-h2', h3: 'cm-md-h3', h4: 'cm-md-h4', h5: 'cm-md-h5', h6: 'cm-md-h6',
  blockquote: 'cm-md-quote', ul: 'cm-md-ul', ol: 'cm-md-ol', pre: 'cm-md-fence',
};
const lineStyles = Object.fromEntries(Object.entries(lineClasses).map(([kind, className]) =>
  [kind, Decoration.line({ class: className })]));
const fenceMarker = Decoration.line({ class: 'cm-md-fence cm-md-fence-marker' });
const inlineClasses = {
  strong: 'cm-md-strong', em: 'cm-md-em', del: 'cm-md-del', code: 'cm-md-code', a: 'cm-md-link', tag: 'cm-md-tag',
};
const inlineStyles = Object.fromEntries(Object.entries(inlineClasses).map(([kind, className]) =>
  [kind, Decoration.mark({ class: className })]));
const marker = Decoration.mark({ class: 'cm-md-marker' });
const ordinal = Decoration.mark({ class: 'cm-md-marker cm-md-ordinal' });
const hidden = Decoration.replace({});
const writingKeymap = defaultKeymap.filter(binding => binding.key !== 'Escape');
class Bullet extends WidgetType {
  toDOM(view) {
    const node = view.dom.ownerDocument.createElement('span');
    node.className = 'cm-md-bullet';
    node.textContent = '•';
    return node;
  }
  ignoreEvent() { return false; }
}
const bullet = Decoration.replace({ widget: new Bullet() });

function liveDecorations(view, tokens, composing) {
  const { doc, selection } = view.state;
  const intersects = (from, to) => selection.ranges.some(range => range.from <= to && range.to >= from);
  const activeLine = (from, to) => intersects(doc.lineAt(from).from, doc.lineAt(to).to);
  const decorations = [];
  const decoratedLines = new Set();
  const add = (style, from, to) => { if (from < to) decorations.push(style.range(from, to)); };
  for (const visible of view.visibleRanges) {
    for (const token of tokens(visible.from, visible.to)) {
      const { kind, from, to, prefix, start, end } = token;
      if (Object.hasOwn(lineStyles, kind)) {
        if (doc.lineAt(from).from === from && !decoratedLines.has(from)) {
          decoratedLines.add(from);
          decorations.push((token.fenceMarker ? fenceMarker : lineStyles[kind]).range(from));
        }
        if (from >= visible.from && prefix <= visible.to) {
          const style = kind === 'ol' ? ordinal : activeLine(from, to) ? marker : kind === 'ul' ? bullet : hidden;
          add(style, from, prefix);
        }
      } else {
        add(inlineStyles[kind], Math.max(start ?? from, visible.from), Math.min(end ?? to, visible.to));
        if (start === undefined) continue;
        const reveal = intersects(from, to);
        for (const [left, right] of [[from, start], [end, to]]) {
          if (left >= visible.from && right <= visible.to) {
            add(reveal || composing && activeLine(left, right) ? marker : hidden, left, right);
          }
        }
      }
    }
  }
  return Decoration.set(decorations, true);
}

export function createMarkdownEditor({ host, id, ariaLabel, placeholder: hint, initialValue = '', readOnly = false,
  note, onChange, onSubmit }) {
  const access = new Compartment(), language = new Compartment();
  let locked = readOnly, composing = false, destroyed = false, compositionRevision = 0;
  const scan = markdownPreviewScanner(note);
  const composingNow = view => composing || view.composing || view.compositionStarted;
  const preview = ViewPlugin.fromClass(class {
    constructor(view) {
      this.tokens = scan(view.state.doc.toString());
      this.composing = composingNow(view);
      this.decorations = liveDecorations(view, this.tokens, this.composing);
    }
    update(update) {
      const current = composingNow(update.view);
      if (update.docChanged) this.tokens = scan(update.state.doc.toString());
      if (update.docChanged || update.viewportChanged || update.selectionSet || this.composing !== current) {
        this.composing = current;
        this.decorations = liveDecorations(update.view, this.tokens, current);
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
  const stateFor = value => {
    const source = editorSource(value);
    return EditorState.create({ doc: source.doc, extensions: [
      EditorState.lineSeparator.of('\n'),
      source.extensions,
      EditorView.contentAttributes.of(id ? { id } : {}),
      EditorView.lineWrapping, access.of(readAccess()), language.of(localize()), history(), preview,
      EditorView.domEventObservers({
        compositionstart: (_, view) => compositionChanged(true, view),
        compositionend: (_, view) => compositionChanged(false, view),
      }),
      EditorView.domEventHandlers({
        beforeinput(event, view) {
          const { doc, readOnly, selection } = view.state;
          const { from, to } = selection.main;
          if (event.inputType !== 'insertText' || !event.cancelable || typeof event.data !== 'string' ||
              event.isComposing || composingNow(view) || readOnly || doc.lineAt(from).to >= to) return false;
          view.dispatch(view.state.replaceSelection(event.data), { userEvent: 'input.type', scrollIntoView: true });
          return true;
        },
        keydown: event => event.key === 'Enter' && (event.ctrlKey || event.metaKey) &&
          (event.isComposing || event.keyCode === 229),
      }),
      keymap.of([
        { key: 'Mod-Enter', run: submit }, { key: 'Ctrl-Enter', run: submit }, { key: 'Cmd-Enter', run: submit },
        ...historyKeymap, ...writingKeymap,
      ]),
      EditorView.updateListener.of(update => {
        if (!update.docChanged) return;
        host.classList.toggle('is-empty', !update.state.doc.length);
        onChange(sourceText(update.state));
      }),
    ] });
  };
  const view = new EditorView({ state: stateFor(initialValue), parent: host });
  host.classList.toggle('is-empty', !view.state.doc.length);
  const languageObserver = new MutationObserver(() => view.dispatch({ effects: language.reconfigure(localize()) }));
  languageObserver.observe(host.ownerDocument.documentElement, { attributes: true, attributeFilter: ['lang'] });
  return {
    view,
    getValue: () => sourceText(view.state),
    setValue(value) {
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
    moveCursorToEnd: () => view.dispatch({ selection: { anchor: view.state.doc.length }, scrollIntoView: true }),
    isFocused: () => view.hasFocus,
    destroy() {
      destroyed = true;
      languageObserver.disconnect();
      view.destroy();
    },
  };
}
