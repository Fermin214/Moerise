export function syncFixture() {
  const cursors = new Map();
  let sequence = 0;
  return (params, notes) => {
    const previous = cursors.get(params.get('cursor'));
    const mode = previous?.mode ?? 'full';
    const list = previous?.remaining ?? structuredClone([...notes]);
    const all = new Map(list.map(note => [note.name, note]));
    const items = mode === 'full' ? list : list.filter(note =>
      JSON.stringify(note) !== JSON.stringify(previous.notes.get(note.name)));
    const deleted = mode === 'delta' ? [...previous.notes.keys()].filter(name => !all.has(name)) : [];
    const limit = Number(params.get('limit')) || 200;
    const hasMore = mode === 'full' && items.length > limit;
    const next = `test-${++sequence}`;
    cursors.set(next, hasMore ? { mode, remaining: items.slice(limit), notes: previous?.notes ?? all } :
      { mode: 'delta', notes: previous?.remaining ? previous.notes : all });
    return { mode, items: hasMore ? items.slice(0, limit) : items, deleted, has_more: hasMore,
      next_cursor: next, sync_generation: 'browser-core' };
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
