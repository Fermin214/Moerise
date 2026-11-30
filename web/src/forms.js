import { button, icon } from './dom.js';
import { l, setAttr } from './i18n.js';

export function passwordVisibility(input, { onlyWhenFilled = false } = {}) {
  const toggle = button('', 'btn password-toggle', () => setVisible(input.type === 'password'));
  const eye = icon('M2 12s3.5-6 10-6 10 6 10 6-3.5 6-10 6S2 12 2 12Zm10-2.5a2.5 2.5 0 1 0 0 5 2.5 2.5 0 0 0 0-5Z');
  const slash = icon('M4 4l16 16');
  slash.classList.add('password-slash');
  toggle.append(eye, slash);
  setAttr(toggle, 'aria-label', l("显示密码"));
  toggle.setAttribute('aria-controls', input.id);
  input.after(toggle);
  function setVisible(visible) {
    input.type = visible ? 'text' : 'password';
    toggle.setAttribute('aria-pressed', String(visible));
  }
  function update(reset = false) {
    toggle.hidden = onlyWhenFilled && !input.value;
    toggle.disabled = input.disabled;
    if (reset || !input.value) setVisible(false);
  }
  input.addEventListener('input', () => update());
  input.form?.addEventListener('reset', () => queueMicrotask(() => update(true)));
  update(true);
  return update;
}

export function formSignature(form) {
  return JSON.stringify([...form.querySelectorAll('input,select,textarea')]
    .filter(input => !input.matches('[data-language], [data-delivery-receipt], [data-privacy]'))
    .map(input => [input.id || input.name, input.type === 'checkbox' ? input.checked : input.value]));
}
