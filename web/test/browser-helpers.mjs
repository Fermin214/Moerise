import assert from 'node:assert/strict';

export function syncFixture() {
  const cursors = new Map();
  let sequence = 0;
  return (params, notes, generation = 'browser-core') => {
    const previous = cursors.get(params.get('cursor'));
    const sameGeneration = !previous || previous.generation === generation;
    const mode = sameGeneration ? previous?.mode ?? 'full' : 'reset';
    const list = (sameGeneration && previous?.remaining) || structuredClone([...notes]);
    const all = new Map(list.map(note => [note.name, note]));
    const items = mode !== 'delta' ? list : list.filter(note =>
      JSON.stringify(note) !== JSON.stringify(previous.notes.get(note.name)));
    const deleted = mode === 'delta' ? [...previous.notes.keys()].filter(name => !all.has(name)) : [];
    const limit = Number(params.get('limit')) || 200;
    const hasMore = mode !== 'delta' && items.length > limit;
    const next = `test-${++sequence}`;
    const snapshot = sameGeneration && previous?.remaining ? previous.notes : all;
    cursors.set(next, hasMore ? { mode, generation, remaining: items.slice(limit), notes: snapshot } :
      { mode: 'delta', generation, notes: snapshot });
    return { mode, items: hasMore ? items.slice(0, limit) : items, deleted, has_more: hasMore,
      next_cursor: next, sync_generation: generation };
  };
}

// Exercise live translations without navigating away from the state under test.
// The Settings browser flow covers the language preference control itself.
export async function returningBrowser(page) {
  await page.addInitScript(() => {
    try { if (!localStorage.getItem('moerise.privacy.v1')) localStorage.setItem('moerise.privacy.v1', 'off'); } catch {}
  });
}
export async function setUILanguage(page, value) {
  await page.evaluate(async language => {
    const script = document.querySelector('script[type="module"][src*="/app"]');
    const url = new URL(script.src);
    url.pathname = url.pathname.replace(/\/app(?=\.|$)/, '/i18n');
    const { setLanguage } = await import(url.href);
    setLanguage(language, { persist: true });
  }, value);
}

export async function observeBrowserErrors(page) {
  const errors = { violations: [], pageErrors: [], consoleErrors: [] };
  await page.exposeBinding('reportPolicyViolation', (_, value) => errors.violations.push(value));
  await page.addInitScript(() => {
    document.addEventListener('securitypolicyviolation', event =>
      window.reportPolicyViolation(`${event.violatedDirective}: ${event.blockedURI}`));
  });
  page.on('pageerror', error => errors.pageErrors.push(error.message));
  page.on('console', message => {
    if (message.type() === 'error') errors.consoleErrors.push({ url: message.location().url, text: message.text() });
  });
  return errors;
}

export async function selectPaperOption(trigger, value) {
  await trigger.click();
  const id = await trigger.getAttribute('aria-controls');
  await trigger.page().locator(`#${id} [data-value=${JSON.stringify(value)}]`).click();
}

export async function assertPaperPopup(trigger) {
  const popup = trigger.page().locator(`#${await trigger.getAttribute('aria-controls')}`);
  await popup.waitFor();
  const geometry = await popup.evaluate(node => {
    const rect = node.getBoundingClientRect(), row = node.closest('.settings-row, .paper-field');
    return { width: rect.width, row: row?.offsetWidth, left: rect.left, right: rect.right,
      top: rect.top, bottom: rect.bottom, viewport: [innerWidth, innerHeight],
      background: getComputedStyle(node).backgroundColor, sheet: getComputedStyle(node).getPropertyValue('--sheet-surface').trim() };
  });
  assert.ok(geometry.width <= 320 && (!geometry.row || geometry.width < geometry.row), JSON.stringify(geometry));
  assert.ok(geometry.left >= 7 && geometry.right <= geometry.viewport[0] - 7 &&
    geometry.top >= 7 && geometry.bottom <= geometry.viewport[1] - 7, JSON.stringify(geometry));
  const rgb = geometry.sheet.slice(1).match(/../g).map(hex => parseInt(hex, 16)).join(', ');
  assert.equal(geometry.background, `rgb(${rgb})`);
  return popup;
}
