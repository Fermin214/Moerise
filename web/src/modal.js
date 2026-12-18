import { button, el } from './dom.js';
import { setAttr } from './i18n.js';

export function createModal({ parent, className = '', label, canClose = () => true, onClose = () => {} }) {
  const dialog = el('dialog', className);
  setAttr(dialog, 'aria-label', label);
  let disposed = false;
  function finish() {
    if (disposed) return;
    disposed = true;
    dialog.remove();
    onClose();
  }
  dialog.addEventListener('cancel', event => { if (!canClose()) event.preventDefault(); });
  dialog.addEventListener('close', finish);
  return {
    dialog,
    show() {
      parent.append(dialog);
      dialog.showModal();
    },
    close(force = false) {
      if (disposed || (!force && !canClose())) return;
      if (dialog.open) dialog.close();
      finish();
    },
    destroy() {
      if (dialog.open) dialog.close();
      finish();
    },
  };
}

export function createConfirmModal({
  parent, title, message, cancelLabel, confirmLabel, confirmClass = 'ghost settings-danger',
  className = '', onConfirm, onCancel,
}) {
  let confirmed = false;
  const modal = createModal({
    parent, className: `card confirm-dialog ${className}`.trim(), label: title,
    onClose: () => { if (!confirmed) onCancel?.(); },
  });
  const cancel = button(cancelLabel, 'ghost settings-text-action', () => modal.close());
  cancel.autofocus = true;
  const actions = el('div', 'settings-inline-actions settings-edit-actions');
  actions.append(cancel, button(confirmLabel, confirmClass, () => {
    confirmed = true;
    modal.close();
    onConfirm();
  }));
  modal.dialog.append(el('h2', '', title));
  if (message) modal.dialog.append(el('p', 'sub', message));
  modal.dialog.append(actions);
  return modal;
}
