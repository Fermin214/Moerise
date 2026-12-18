import { l } from './i18n.js';
import { createConfirmModal } from './modal.js';

export function createLeaveGuard(isDirty) {
  let listening = false, pending = null;
  const warn = event => {
    if (!isDirty()) return;
    event.preventDefault();
    event.returnValue = '';
  };
  function update() {
    const dirty = !!isDirty();
    if (dirty === listening) return;
    listening = dirty;
    window[dirty ? 'addEventListener' : 'removeEventListener']('beforeunload', warn);
  }
  for (const event of ['input', 'change', 'submit']) {
    document.addEventListener(event, () => queueMicrotask(update));
  }
  return {
    update,
    hasChanges: () => !!isDirty(),
    cancel() { pending?.close(); },
    confirm(dirty = isDirty()) {
      if (!dirty) return Promise.resolve(true);
      if (pending) return pending.promise;
      let resolve;
      const promise = new Promise(done => { resolve = done; });
      const modal = createConfirmModal({
        parent: document.body, className: 'leave-dialog', title: l("放弃未保存的修改？"),
        cancelLabel: l("继续编辑"), confirmLabel: l("放弃修改"), confirmClass: 'danger',
        onCancel: () => { pending = null; resolve(false); },
        onConfirm: () => { pending = null; resolve(true); },
      });
      pending = { promise, close: () => modal.close() };
      modal.show();
      return promise;
    },
  };
}
