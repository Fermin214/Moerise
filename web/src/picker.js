import { el, icon } from './dom.js';
import { setText } from './i18n.js';

let sequence = 0, activePicker;
export const closePaperPicker = () => activePicker?.();

export function createPaperPicker(options, { align = 'end', display, onSelect } = {}) {
  const id = `paper-picker-${++sequence}`;
  const trigger = el('button', 'paper-picker');
  trigger.type = 'button';
  trigger.setAttribute('role', 'combobox');
  trigger.setAttribute('aria-controls', id);
  trigger.setAttribute('aria-expanded', 'false');
  const caption = el('span', 'paper-picker-value');
  const arrow = icon('M6 9l6 6 6-6');
  trigger.append(caption, arrow);
  const popup = el('div', 'paper-picker-options');
  popup.id = id;
  popup.setAttribute('role', 'listbox');
  const topLayer = typeof popup.showPopover === 'function';
  if (topLayer) popup.popover = 'manual';
  const field = el('input');
  field.type = 'hidden';
  trigger.append(field);
  let value, entries = [], active = -1, opened;

  function update() {
    field.value = value ?? '';
    setText(caption, display?.(value) ?? entries.find(entry => entry.value === value)?.label ?? '');
    for (const entry of entries) entry.node.setAttribute('aria-selected', String(entry.value === value));
  }

  function close() {
    if (!opened) return;
    entries[active]?.node.classList.remove('active');
    opened.abort(); opened = null; active = -1; activePicker = null;
    if (topLayer) popup.hidePopover();
    popup.remove();
    trigger.setAttribute('aria-expanded', 'false');
    trigger.removeAttribute('aria-activedescendant');
  }

  function choose(entry) {
    const changed = value !== entry.value;
    value = entry.value;
    update(); close();
    trigger.focus({ preventScroll: true });
    if (changed) trigger.dispatchEvent(new Event('change', { bubbles: true }));
    onSelect?.(value);
  }

  function setOptions(next) {
    close();
    entries = next.map(([value, label], index) => {
      const node = el('div', 'paper-picker-option');
      const mark = icon('m5 12 4 4 10-10');
      node.append(el('span', '', label), mark);
      node.id = `${id}-${index}`;
      node.dataset.value = value;
      node.setAttribute('role', 'option');
      node.addEventListener('mousedown', event => event.preventDefault());
      const entry = { value, label, node };
      node.addEventListener('click', () => choose(entry));
      return entry;
    });
    popup.replaceChildren(...entries.map(entry => entry.node));
    if (!entries.some(entry => entry.value === value)) value = entries[0]?.value;
    update();
  }

  function position() {
    const anchor = (align === 'end' ? arrow : trigger).getBoundingClientRect();
    const bounds = trigger.getBoundingClientRect();
    const width = document.documentElement.clientWidth, height = document.documentElement.clientHeight;
    const edge = 8, gap = 4;
    if (bounds.bottom < 0 || bounds.top > height || !bounds.width) { close(); return; }
    popup.style.maxHeight = '';
    const below = height - bounds.bottom - gap - edge, above = bounds.top - gap - edge;
    const flip = popup.offsetHeight > below && above > below;
    popup.style.maxHeight = `${Math.max(0, flip ? above : below)}px`;
    const left = align === 'end' ? anchor.right - popup.offsetWidth : anchor.left;
    popup.style.left = `${Math.max(edge, Math.min(left, width - edge - popup.offsetWidth))}px`;
    popup.style.top = `${flip ? bounds.top - gap - popup.offsetHeight : bounds.bottom + gap}px`;
  }

  function highlight(index) {
    entries[active]?.node.classList.remove('active');
    active = index;
    if (!entries[index]) return;
    const { node } = entries[index];
    node.classList.add('active');
    trigger.setAttribute('aria-activedescendant', node.id);
    const bounds = node.getBoundingClientRect(), frame = popup.getBoundingClientRect();
    if (bounds.top < frame.top) popup.scrollTop -= frame.top - bounds.top;
    else if (bounds.bottom > frame.bottom) popup.scrollTop += bounds.bottom - frame.bottom;
  }

  function open() {
    if (opened || trigger.disabled || !entries.length) return;
    closePaperPicker();
    trigger.focus({ preventScroll: true });
    activePicker = close;
    const { signal } = opened = new AbortController();
    trigger.after(popup);
    const label = trigger.getAttribute('aria-label') || trigger.labels[0]?.textContent || caption.textContent;
    popup.setAttribute('aria-label', label);
    if (topLayer) popup.showPopover();
    trigger.setAttribute('aria-expanded', 'true');
    position();
    if (!opened) return;
    highlight(Math.max(0, entries.findIndex(entry => entry.value === value)));
    document.addEventListener('pointerdown', event => {
      if (!trigger.contains(event.target) && !popup.contains(event.target)) close();
    }, { signal, capture: true });
    window.addEventListener('resize', position, { signal });
    window.addEventListener('scroll', event => { if (event.target !== popup) position(); }, { signal, capture: true });
  }

  trigger.addEventListener('click', () => opened ? close() : open());
  trigger.addEventListener('blur', close);
  trigger.addEventListener('keydown', event => {
    const { key } = event;
    if (key === 'Escape' && opened) close();
    else if (['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(key)) {
      const wasOpen = !!opened;
      open();
      if (key === 'Home' || key === 'End') highlight(key === 'Home' ? 0 : entries.length - 1);
      else if (wasOpen) highlight(Math.max(0, Math.min(entries.length - 1, active + (key === 'ArrowDown' ? 1 : -1))));
    } else if (opened && ['Enter', ' '].includes(key)) choose(entries[active]);
    else return;
    event.preventDefault(); event.stopPropagation();
  });
  Object.defineProperties(trigger, {
    value: { get: () => value ?? '', set(next) { value = String(next ?? ''); update(); } },
    disabled: { get: () => trigger.hasAttribute('disabled'), set(next) {
      trigger.toggleAttribute('disabled', next);
      field.disabled = next;
      if (next) close();
    } },
    name: { get: () => field.name, set(next) { trigger.setAttribute('name', next); field.name = next; } },
  });
  trigger.setOptions = setOptions;
  setOptions(options);
  return trigger;
}
