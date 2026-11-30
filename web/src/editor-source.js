import { EditorState, EditorView, MapMode, StateEffect, StateField, Text, invertedEffects } from './cm-editor.js';

function splitSource(value) {
  const lines = value.split(/\r\n?|\n/), breaks = [];
  let offset = 0, row = 0;
  for (const [separator] of value.matchAll(/\r\n?|\n/g)) {
    offset += lines[row++].length;
    if (separator !== '\n') breaks.push({ offset, separator });
    offset++;
  }
  return { doc: Text.of(lines), breaks };
}

function mapBreaks(breaks, changes) {
  return breaks.flatMap(({ offset, separator }) => {
    const mapped = changes.mapPos(offset, 1, MapMode.TrackAfter);
    return mapped === null ? [] : [{ offset: mapped, separator }];
  });
}

const restoreBreaks = StateEffect.define({ map: mapBreaks });
const originalBreaks = StateField.define({
  create: () => [],
  update(breaks, transaction) {
    const restored = transaction.effects.filter(effect => effect.is(restoreBreaks)).flatMap(effect => effect.value);
    if (!transaction.docChanged && !restored.length) return breaks;
    return [...mapBreaks(breaks, transaction.changes), ...restored].sort((left, right) => left.offset - right.offset);
  },
});

export function sourceText(state, from = 0, to = state.doc.length) {
  const parts = [];
  function appendDocumentText(end) {
    const text = state.sliceDoc(from, end);
    if (parts.at(-1) === '\r' && text.startsWith('\n')) parts.push('\r');
    parts.push(text);
  }
  for (const { offset, separator } of state.field(originalBreaks)) {
    if (offset >= to) break;
    if (offset < from) continue;
    appendDocumentText(offset);
    parts.push(separator);
    from = offset + 1;
  }
  appendDocumentText(to);
  return parts.join('');
}

function preserveTransferredBreaks(transaction) {
  if (!transaction.docChanged || !['input.paste', 'input.drop', 'move.drop'].some(event => transaction.isUserEvent(event))) {
    return transaction;
  }
  const changes = [], restored = [];
  let removed = 0;
  transaction.changes.iterChanges((_from, _to, from, to, inserted) => {
    const value = inserted.toString();
    if (!value.includes('\r')) return;
    const { doc, breaks } = splitSource(value);
    changes.push({ from, to, insert: doc });
    for (const { offset, separator } of breaks) restored.push({ offset: from + offset - removed, separator });
    removed += inserted.length - doc.length;
  }, true);
  return changes.length ? [transaction, { changes, effects: restoreBreaks.of(restored), sequential: true }] : transaction;
}

export function editorSource(value) {
  const { doc, breaks } = splitSource(value);
  return { doc, extensions: [
    originalBreaks.init(() => breaks),
    invertedEffects.of(transaction => {
      const deleted = transaction.startState.field(originalBreaks).filter(({ offset }) =>
        transaction.changes.mapPos(offset, 1, MapMode.TrackAfter) === null);
      return deleted.length ? [restoreBreaks.of(deleted)] : [];
    }),
    EditorView.clipboardOutputFilter.of((text, state) => {
      const selected = state.selection.ranges.filter(range => !range.empty);
      return selected.length ? selected.map(({ from, to }) => sourceText(state, from, to)).join('\n') : text;
    }),
    EditorState.transactionFilter.of(preserveTransferredBreaks),
  ] };
}
