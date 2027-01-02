import { injectDesktopChrome, installDesktopProbe } from './desktop-browser-helpers.mjs';
import { boughFixture } from './bough-fixture.mjs';
import { observeBrowserErrors, setUILanguage, returningBrowser, syncFixture } from './browser-helpers.mjs';
import assert from 'node:assert/strict';
import http from 'node:http';
import { once } from 'node:events';
import { text as readRequestText } from 'node:stream/consumers';
import { pathToFileURL } from 'node:url';
import { mkdir, readFile } from 'node:fs/promises';
import { join } from 'node:path';
import { test } from 'node:test';
import { setTimeout as delay } from 'node:timers/promises';
import { createWebServer } from './fixture-server.mjs';

const editField = '.cm-content';
const searchMode = (page, mode) => page.locator(`#search-mode label[for="search-mode-${mode}"]`);
const selectedMode = page => page.locator('#search-mode input:checked').inputValue();
async function openSearch(page) {
  const field = page.locator('#q');
  if (await field.isHidden()) await page.locator('#search-toggle').click();
  return field;
}
const storedComposer = () => {
  const entry = Object.entries(localStorage).find(([key]) => key.startsWith('moerise.draft:'));
  if (!entry) return null;
  const [textKey, content] = entry;
  const state = JSON.parse(localStorage.getItem(textKey.replace('moerise.draft:', 'moerise.composer-draft.v1:')));
  return { key: state?.key ?? null, content };
};
const editorValue = field => field.evaluate(async node => {
  const bundle = name => document.querySelector(`link[rel="modulepreload"][href^="/${name}."]`).href;
  const { EditorView } = await import(bundle('cm-editor'));
  const { sourceText } = await import(bundle('editor-source'));
  return sourceText(EditorView.findFromDOM(node.closest('.cm-editor')).state);
});
const copyEditor = field => field.evaluate(node => {
  const clipboardData = new DataTransfer();
  node.dispatchEvent(new ClipboardEvent('copy', { bubbles: true, cancelable: true, clipboardData }));
  return clipboardData.getData('text/plain');
});
const pasteEditor = (field, text) => field.evaluate((node, source) => {
  const clipboardData = new DataTransfer();
  clipboardData.setData('text/plain', source);
  node.dispatchEvent(new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData }));
}, text);
async function replaceEditorText(field, text) {
  await field.press('ControlOrMeta+a');
  if (text) await field.page().keyboard.insertText(text);
  else await field.press('Backspace');
}

const runtime = process.env.MOERISE_PLAYWRIGHT_MODULE;
const { [process.env.MOERISE_PLAYWRIGHT_ENGINE || 'chromium']: browserType } = runtime ? await import(pathToFileURL(runtime).href) : await import('playwright');
const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aP9sAAAAASUVORK5CYII=', 'base64');

async function fixture(t, language = 'zh-CN', options = {}) {
  const { cacheSession, ...browserOptions } = options;
  const notes = new Map();
  for (let i = 0; i < 47; i++) {
    const id = `n${String(i).padStart(2, '0')}`;
    notes.set(id, {
      name: `memos/${id}`, content: `笔记 ${i}：保留文字与 #想法${i % 2 ? '' : ' #灵感'}\n\n第二段文字。`,
      state: 'NORMAL', tags: i % 2 ? ['想法'] : ['想法', '灵感'], source_hash: `v-${id}`,
      create_time: new Date(Date.UTC(2026, 9, 29, 4, 59 - i)).toISOString(), attachments: [],
    });
  }
  notes.get('n02').attachments = [
    { name: 'attachments/pic', filename: 'image.png', type: 'image/png', size: png.length, content_url: '/api/app/v1/notes/n02/attachments/pic/content' },
    { name: 'attachments/doc', filename: 'document.pdf', type: 'application/pdf', size: 3, content_url: '/api/app/v1/notes/n02/attachments/doc/content' },
  ];
  notes.get('n02').content += '\n\n[资料](/file/attachments/doc/document.pdf) ![原图](/file/attachments/pic/image.png)';
  notes.set('old', { ...notes.get('n00'), name: 'memos/old', state: 'ARCHIVED', content: '归档原文 #想法', source_hash: 'v-old' });
  const state = { notes, requests: [], unknownCreate: false, unknownPatch: false, unknownDelete: false, conflict: false, csrfRejected: false,
    created: 0, attachmentFixtures: new Map(), uploads: new Map(), uploadCounts: new Map(), session: false, instance: 'first', user: 'users/1', embeddingFailure: '', searchConfigured: true, searchChanged: false, searchDelay: 0 };
  const idempotency = new Map();
  const sync = syncFixture();
  const core = http.createServer(async (req, res) => {
    const url = new URL(req.url, 'http://localhost');
    const path = url.pathname.replace('/api/app/v1', '');
    let body;
    if (path !== '/attachments' && ['POST', 'PATCH', 'DELETE'].includes(req.method)) {
      const raw = await readRequestText(req);
      body = raw ? JSON.parse(raw) : null;
    }
    state.requests.push({ method: req.method, path, query: url.searchParams, body, headers: req.headers });
    function json(value, status = 200) { res.writeHead(status, { 'Content-Type': 'application/json' }); res.end(JSON.stringify(value)); }
    function error(code, status = 409) { json({ error: { code, retryable: false } }, status); }
    if (path === '/session') {
      if (req.method === 'DELETE') {
        state.session = false; res.setHeader('Set-Cookie', 'session=; Max-Age=0; Path=/'); res.writeHead(204); res.end(); return;
      }
      if (req.method === 'POST') {
        state.session = true; res.setHeader('Set-Cookie', 'session=webtest; HttpOnly; SameSite=Strict; Path=/');
      } else if (!state.session || !req.headers.cookie?.includes('session=webtest')) { error('SESSION_UNAUTHORIZED', 401); return; }
      json({ instance_id: state.instance, user: { name: state.user, display_name: '测试作者' }, csrf_token: 'csrf', timezone: 'Asia/Hong_Kong',
        ...(cacheSession ? { expires_at: new Date(Date.now() + 3_600_000).toISOString() } : {}) }); return;
    }
    if (!state.session || !req.headers.cookie?.includes('session=webtest')) { error('SESSION_UNAUTHORIZED', 401); return; }
    if (path === '/attachments' && req.method === 'POST') {
      const form = await new Request('http://localhost', { method: 'POST', headers: req.headers, body: req, duplex: 'half' }).formData();
      const file = form.get('file');
      const filename = req.headers['x-attachment-filename'] ? decodeURIComponent(req.headers['x-attachment-filename']) : file.name;
      const contents = Buffer.from(await file.arrayBuffer());
      state.uploadCounts.set(filename, (state.uploadCounts.get(filename) || 0) + 1);
      if (await state.failUpload?.(filename)) { error('CORE_UNAVAILABLE', 503); return; }
      const token = `upload-${state.uploadCounts.get(filename)}-${filename}`;
      const item = { filename, type: file.type, size: file.size, contents };
      state.uploads.set(token, item);
      json({ token, filename: item.filename, type: item.type, size: item.size }, 201);
      return;
    }
    function uploadedFiles() {
      const files = (body.uploaded_attachments || []).map(({ token }) => state.uploads.get(token));
      const positions = files.flatMap((item, i) => item ? [] : [i]);
      if (positions.length) {
        json({ error: { code: 'ATTACHMENT_UPLOAD_EXPIRED', retryable: true, positions } }, 409);
        return null;
      }
      return files;
    }
    if (path === '/capabilities') { json({ version: '0.5.0', telemetry: { schema: 1, allowed: !!state.telemetry } }); return; }
    if (path === '/models') { json({ embedding: { enabled: state.searchConfigured, configured: state.searchConfigured } }); return; }
    if (path === '/settings') {
      json({ version: 1, settings: { timezone: 'Asia/Hong_Kong', channel: { kind: 'none' },
        embedding: { enabled: false }, review: {}, stargazing: { enabled: true }, notifications: { enabled: false, times: [] } }, secrets: {} });
      return;
    }
    if (path === '/walks/start') { json({ mode: 'random', path: [], exhausted: true, warnings: [] }); return; }
    if (path === '/sync/notes') {
      const snapshot = sync(url.searchParams, notes.values(), state.syncGeneration);
      await state.holdSync;
      if (state.syncError) { error('NOTE_LIST_INVALID', state.syncError); return; }
      json(snapshot); return;
    }
    if (path === '/map') {
      json(boughFixture('disabled')); return;
    }
    if (['POST', 'PATCH', 'DELETE'].includes(req.method)) {
      assert.equal(req.headers['x-csrf-token'], 'csrf');
      assert.ok(req.headers.origin);
      if (state.csrfRejected) { state.csrfRejected = false; error('CSRF_REJECTED', 403); return; }
    }
    if (path === '/search' && req.method === 'POST') {
      const reason = state.searchConfigured ? state.embeddingFailure : 'EMBEDDING_DISABLED';
      if (reason && body.mode === 'semantic') { error(reason, 503); return; }
      if (state.searchChanged && body.page_token) {
        state.searchChanged = false; error('SOURCE_CHANGED'); return;
      }
      if (state.searchDelay) await new Promise(resolve => setTimeout(resolve, state.searchDelay));
      const result = [...notes.values()].filter(note => note.state === body.state &&
        body.tags.every(tag => note.tags.includes(tag)) &&
        (!body.date || note.create_time.startsWith(body.date)))
        .sort((a, b) => b.name.localeCompare(a.name));
      const start = Number(body.page_token || 0);
      json({ notes: result.slice(start, start + 20), next_page_token: start + 20 < result.length ? String(start + 20) : '',
        mode: reason ? 'keyword' : body.mode, semantic: { used: !reason, reason } }); return;
    }
    if (path === '/reviews/daily' && req.method === 'GET') {
      json({ id: 'browser-daily', date: '2026-10-30', timezone: 'Asia/Hong_Kong',
        items: [...notes.values()].slice(0, 6).map(note => ({ name: note.name, unavailable: false, note })) }); return;
    }
    if (path === '/notes' && req.method === 'POST') {
      const key = req.headers['idempotency-key']; assert.ok(key);
      if (idempotency.has(key)) {
        const prior = idempotency.get(key);
        if (notes.has(prior.name.split('/')[1])) json(prior);
        else error('SOURCE_NOT_FOUND', 404);
        return;
      }
      assert.equal(body.tags, undefined);
      const files = uploadedFiles();
      if (!files) return;
      const id = `created-${++state.created}`;
      const note = { name: `memos/${id}`, content: body.content, attachments: [], source_hash: `v-${id}`,
        tags: [...body.content.matchAll(/#([^\s#]+)/g)].map(match => match[1]), state: 'NORMAL', create_time: '2026-10-29T10:00:00Z' };
      for (const [i, item] of files.entries()) note.attachments.push({
        name: `attachments/upload-${i}`, filename: item.filename, type: item.type, size: item.size,
        content_url: `/api/app/v1/notes/${id}/attachments/upload-${i}/content`,
      });
      if (files.length) note.attachment_receipts = note.attachments.map(({ name }, position) => ({ name, position }));
      notes.set(id, note);
      const replay = structuredClone(note);
      replay.attachments.reverse();
      idempotency.set(key, replay);
      if (state.unknownCreate) { state.unknownCreate = false; error('WRITE_OUTCOME_UNKNOWN', 502); return; }
      json(note, 201); return;
    }
    const attachment = /^\/notes\/([^/]+)\/attachments\/([^/]+)\/content$/.exec(path);
    if (attachment) {
      const fixture = state.attachmentFixtures.get(path);
      if (fixture) {
        res.writeHead(200, { 'Content-Type': 'image/png', 'Content-Disposition': `inline; filename="${fixture.filename}"` });
        res.end(fixture.bytes); return;
      }
      res.writeHead(200, { 'Content-Type': attachment[2] === 'pic' ? 'image/png' : 'application/pdf', 'Content-Disposition': 'attachment; filename="file"' });
      res.end(attachment[2] === 'pic' ? png : Buffer.from('pdf')); return;
    }
    const id = /^\/notes\/([^/]+)$/.exec(path)?.[1], note = notes.get(id);
    if (!note) { error('SOURCE_NOT_FOUND', 404); return; }
    if (req.method === 'GET') { error('SOURCE_NOT_FOUND', 404); return; }
    if (state.conflict) { state.conflict = false; note.source_hash += '-external'; note.content = '外部修改 #想法'; error('SOURCE_CHANGED'); return; }
    if (req.method === 'PATCH' && idempotency.has(req.headers['idempotency-key'])) { json(idempotency.get(req.headers['idempotency-key'])); return; }
    if (body.source_hash !== note.source_hash) { error('SOURCE_CHANGED'); return; }
    if (req.method === 'DELETE') {
      notes.delete(id);
      if (state.unknownDelete) { state.unknownDelete = false; error('WRITE_OUTCOME_UNKNOWN', 502); return; }
      res.writeHead(204); res.end(); return;
    }
    assert.equal(req.method, 'PATCH'); assert.ok(req.headers['idempotency-key']);
    for (const resource of body.remove_attachments || []) {
      if ((body.content ?? note.content).includes(`](/file/${resource}/`) && note.attachments.some(item => item.name === resource && item.type.startsWith('image/'))) {
        error('ATTACHMENT_REFERENCED', 422); return;
      }
    }
    const files = uploadedFiles();
    if (!files) return;
    if (body.content !== undefined) note.content = body.content;
    if (body.state) note.state = body.state;
    if (typeof body.pinned === 'boolean') note.pinned = body.pinned;
    note.tags = [...note.content.matchAll(/#([^\s#]+)/g)].map(match => match[1]);
    note.attachments = note.attachments.filter(item => !(body.remove_attachments || []).includes(item.name));
    for (const [i, item] of files.entries()) note.attachments.push({
      name: `attachments/add-${i}`, filename: item.filename, type: item.type, size: item.size,
      content_url: `/api/app/v1/notes/${id}/attachments/add-${i}/content`,
    });
    note.source_hash += '-edited'; idempotency.set(req.headers['idempotency-key'], structuredClone(note));
    if (state.unknownPatch) { state.unknownPatch = false; error('WRITE_OUTCOME_UNKNOWN', 502); return; }
    json(note);
  });
  core.listen(0, '127.0.0.1'); await once(core, 'listening');
  const web = createWebServer({ coreOrigin: `http://127.0.0.1:${core.address().port}`, dist: '' });
  web.listen(0, '127.0.0.1'); await once(web, 'listening');
  const port = web.address().port;
  let browser;
  t.after(async () => {
    await browser?.close();
    await Promise.all([core, web].map(server => new Promise(resolve => { server.close(resolve); server.closeAllConnections(); })));
  });
  browser = await browserType.launch({ headless: true, channel: process.env.MOERISE_PLAYWRIGHT_CHANNEL || undefined });
  const context = await browser.newContext({ locale: language, viewport: { width: 1360, height: 960 }, serviceWorkers: cacheSession ? 'allow' : 'block', ...browserOptions });
  const page = await context.newPage(), errors = [];
  await returningBrowser(page);
  await page.clock.setFixedTime(new Date('2026-10-30T04:00:00Z'));
  page.on('pageerror', err => errors.push(err.message));
  return { page, context, state, errors, url: `http://127.0.0.1:${port}` };
}
async function login(page) {
  await page.locator('#login-form').waitFor({ state: 'visible' });
  assert.equal(await page.locator('.memos-brand').innerText(), 'Moerise');
  assert.equal(await page.getByText(/^(欢迎回来|Welcome back)$/).count(), 0);
  assert.deepEqual(await page.locator('#login-form').evaluate(form => {
    const rect = selector => document.querySelector(selector).getBoundingClientRect();
    const preceding = document.querySelector('#auth-error').hidden ? '.memos-brand' : '#auth-error';
    return [form.getBoundingClientRect().top - rect(preceding).bottom,
      rect('label[for="password"]').top - rect('#username').bottom, rect('#login').top - rect('#password').bottom];
  }), [36, 22, 28]);
  await page.locator('#username').fill('test');
  await page.locator('#password').fill('test');
  await page.locator('#login').click();
  await page.locator('#workspace').waitFor({ state: 'visible' });
}

test('session probing hides login until the result and exposes a retry on network failure', async t => {
  const { page, url } = await fixture(t);
  await page.goto(url); await login(page);
  const gate = Promise.withResolvers();
  t.after(() => gate.resolve());
  await page.route('**/api/app/v1/session', async route => {
    await gate.promise;
    await route.continue().catch(() => {});
  }, { times: 1 });
  await page.reload({ waitUntil: 'domcontentloaded' });
  assert.equal(await page.locator('#auth').isHidden(), true);
  assert.equal(await page.locator('#app').isHidden(), true);
  gate.resolve();
  await page.locator('#app').waitFor();
  assert.equal(await page.locator('#auth').isHidden(), true);

  await page.route('**/api/app/v1/session', route => route.abort('failed'), { times: 1 });
  await page.reload();
  await page.locator('#auth-error').waitFor();
  await page.locator('#retry-session').click();
  await page.locator('#app').waitFor();
  assert.equal(await page.locator('#auth').isHidden(), true);
});

test('wide paper layout, growing editors and CommonMark ordered lists', async t => {
  const { page, state, url } = await fixture(t, 'zh-CN', { viewport: { width: 1920, height: 1000 } });
  state.notes.get('n00').content = '1. 甲\n说明一\n2. 乙\n说明二\n3. 丙\n7. 跳号';
  await page.goto(url); await login(page);
  const composer = page.locator('#content');
  const composerScroll = page.locator('#composer .cm-scroller');
  const bounds = await composerScroll.boundingBox();
  assert.equal((await page.locator('#sidebar').boundingBox()).width, 256);
  assert.ok(Math.abs(bounds.x + bounds.width / 2 - 960) <= 1);
  await composer.fill('输入草稿\n'.repeat(12));
  assert.ok((await composerScroll.boundingBox()).height > bounds.height);
  assert.equal(await composerScroll.evaluate(node => getComputedStyle(node).overscrollBehavior), 'contain');
  const note = page.locator('article[data-name="memos/n00"]');
  assert.deepEqual(await note.locator('ol').evaluateAll(lists => lists.map(list => list.start)), [1]);
  assert.deepEqual(await note.locator('ol > li').allTextContents(), ['甲\n说明一', '乙\n说明二', '丙', '跳号']);
  assert.equal(await note.locator('ol > li > br').count(), 2);
  assert.equal(await note.locator('li[value]').count(), 0);
  assert.equal(await note.locator('.note-content').evaluate(node => getComputedStyle(node).fontSize), '16px');

  await menu(page, 'n00', '编辑');
  const editor = page.getByRole('dialog', { name: '编辑笔记' });
  const field = editor.getByRole('textbox');
  const dialog = await editor.boundingBox();
  assert.ok(Math.abs(dialog.x + dialog.width / 2 - 960) <= 1);
  assert.equal(await page.locator('#notes textarea').count(), 0);
  assert.equal(await editor.getByRole('button', { name: /^保存/ }).count(), 1);
  assert.equal(await field.evaluate(node => document.activeElement === node && getComputedStyle(node).outlineStyle === 'none'), true);
  const scroller = editor.locator('.cm-scroller');
  const originalHeight = (await scroller.boundingBox()).height;
  await replaceEditorText(field, '长篇正文\n'.repeat(150));
  await page.waitForFunction(() => !document.documentElement.dataset.scrolling);
  assert.deepEqual(await scroller.evaluate(node => [
    node.offsetHeight > 400 && node.offsetHeight <= 520,
    node.scrollHeight > node.clientHeight,
    getComputedStyle(node).overscrollBehavior,
    getComputedStyle(node).scrollbarColor === getComputedStyle(document.body).scrollbarColor,
    getComputedStyle(node).scrollbarColor !== getComputedStyle(document.documentElement).scrollbarColor,
  ]), [true, true, 'contain', true, true]);
  const grownHeight = (await scroller.boundingBox()).height;
  assert.ok(grownHeight > originalHeight);
  assert.ok(await editor.locator('.bar').evaluate(node => node.getBoundingClientRect().bottom <= innerHeight));
  await field.press('Escape');
  await page.getByRole('button', { name: '继续编辑' }).click();
  assert.equal(await editorValue(field), '长篇正文\n'.repeat(150));
  await replaceEditorText(field, '短篇正文');
  assert.ok((await scroller.boundingBox()).height < grownHeight);
  await field.press('Control+Enter');
  await editor.waitFor({ state: 'detached' });
  assert.equal(await editorValue(composer), '输入草稿\n'.repeat(12));
  await note.getByText('短篇正文').waitFor();
  await replaceEditorText(composer, '长篇草稿\n'.repeat(80));
  assert.ok(await composerScroll.evaluate(node => node.scrollHeight > node.clientHeight));
  assert.ok(await page.locator('#composer .bar').evaluate(node => node.getBoundingClientRect().bottom <= innerHeight));
  await replaceEditorText(composer, '');
  assert.equal((await composerScroll.boundingBox()).height, bounds.height);

  await page.locator('nav a[href="/archived"]').click();
  await page.locator('article[data-name="memos/old"]').waitFor();
  await page.locator('nav a[href="/"]').click();
  await menu(page, 'n00', '编辑');
  await replaceEditorText(field, '返回保护');
  await page.evaluate(() => history.back());
  await page.getByRole('button', { name: '继续编辑' }).click();
  assert.equal(await editorValue(field), '返回保护');
  await page.evaluate(() => history.back());
  await page.getByRole('button', { name: '放弃修改' }).click();
  await page.waitForURL('**/archived');
  await editor.waitFor({ state: 'detached' });
});

test('writing live preview, original text and shortcuts work under the Core CSP', async t => {
  const { page, context, state, url } = await fixture(t);
  const errors = await observeBrowserErrors(page);
  state.session = true;
  await context.addCookies([{ name: 'session', value: 'webtest', url }]);
  const response = await page.goto(url);
  assert.match(response.headers()['content-security-policy'], /(?:^|;\s*)style-src 'self'(?:;|$)/);
  const form = page.locator('#composer'), field = form.getByRole('textbox');
  await field.waitFor();
  const paper = await form.evaluate(node => {
    const style = getComputedStyle(node);
    return [style.backgroundColor, style.borderTopWidth, style.borderRadius, style.boxShadow, style.borderTopColor];
  });
  assert.notEqual(paper[0], 'rgba(0, 0, 0, 0)');
  assert.deepEqual(paper.slice(1, 4), ['1px', '16px', 'none']);
  await field.focus();
  const focused = await form.evaluate(node => {
    const style = getComputedStyle(node);
    const save = getComputedStyle(node.querySelector('.save'));
    return [style.borderTopWidth, style.borderTopColor, save.backgroundColor, save.color, save.opacity,
      getComputedStyle(node.querySelector('.cm-content')).outlineStyle];
  });
  assert.deepEqual(focused, ['1px', 'rgb(47, 93, 98)', 'rgb(236, 234, 228)', 'rgb(117, 112, 105)', '1', 'none']);
  assert.notEqual(focused[1], paper[4]);
  await field.press('Tab');
  assert.equal(await page.evaluate(() => document.activeElement.id), 'add-attachment');
  assert.deepEqual(await form.locator('.composer-tools button').evaluateAll(buttons => buttons.map(button => button.getAttribute('aria-label'))), ['添加附件', '插入标签', '引用']);
  await field.fill('第一段\n\n第二段\n末行');
  await field.press('Control+Home');
  await field.press('Shift+ArrowDown');
  await field.press('Shift+ArrowDown');
  await field.press('Shift+ArrowDown');
  await form.getByRole('button', { name: '引用' }).click();
  assert.equal(await editorValue(field), '> 第一段\n>\n> 第二段\n末行');
  await form.getByRole('button', { name: '引用' }).click();
  assert.equal(await editorValue(field), '第一段\n\n第二段\n末行');
  const mixed = '> 原有引用\n\n普通正文';
  await replaceEditorText(field, mixed);
  await field.press('Control+a');
  await form.getByRole('button', { name: '引用' }).click();
  assert.equal(await editorValue(field), '> > 原有引用\n>\n> 普通正文');
  await form.getByRole('button', { name: '引用' }).click();
  assert.equal(await editorValue(field), mixed);
  const raw = '# 标题\n**粗体** *斜体* ~~删除线~~ `code` [文字](https://example.com) #开发\n> 引用\n- 圆点\n1. 甲\n2. 乙\n5. 戊\n~~~md\n**代码** #字面\n~~~\n末行';
  await replaceEditorText(field, raw);
  assert.equal(await editorValue(field), raw);
  await field.press('Control+End');
  for (const [selector, value] of [
    ['.cm-md-h1', '标题'], ['.cm-md-strong', '粗体'], ['.cm-md-em', '斜体'], ['.cm-md-del', '删除线'],
    ['.cm-md-code', 'code'], ['.cm-md-link', '文字'], ['.cm-md-tag', '#开发'], ['.cm-md-quote', '引用'],
    ['.cm-md-bullet', '•'],
  ]) assert.equal(await field.locator(selector).textContent(), value, selector);
  assert.deepEqual(await field.locator('.cm-md-ordinal').allTextContents(), ['1. ', '2. ', '5. ']);
  assert.deepEqual(await field.locator('.cm-md-fence').allTextContents(), ['~~~md', '**代码** #字面', '~~~']);
  assert.equal(await field.locator('.cm-md-link a').count(), 0);
  assert.equal(await field.locator('.cm-md-marker').count(), 3);
  await field.press('Control+Home');
  assert.equal(await field.locator('.cm-md-h1 .cm-md-marker').textContent(), '# ');
  await field.press('ArrowDown');
  assert.equal(await field.locator('.cm-md-marker').filter({ hasText: /^\*\*$/ }).count(), 2);
  assert.equal(await field.locator('.cm-md-marker').filter({ hasText: /^`$/ }).count(), 0);
  await field.dispatchEvent('compositionstart', { bubbles: true });
  await field.locator('.cm-md-marker').filter({ hasText: /^`$/ }).first().waitFor();
  assert.equal(await field.locator('.cm-md-marker').filter({ hasText: /^`$/ }).count(), 2);
  await field.evaluate(node => node.dispatchEvent(new KeyboardEvent('keydown',
    { bubbles: true, cancelable: true, key: 'Enter', ctrlKey: true, isComposing: true })));
  assert.equal(state.created, 0);
  await field.dispatchEvent('compositionend', { bubbles: true });
  await field.locator('.cm-md-marker').filter({ hasText: /^`$/ }).first().waitFor({ state: 'detached' });
  assert.equal(await field.locator('.cm-md-marker').filter({ hasText: /^`$/ }).count(), 0);
  await field.press('Control+End');
  await field.press('Control+a');
  assert.equal(await copyEditor(field), raw);
  await pasteEditor(field, raw);
  await field.press('End');
  await page.keyboard.insertText('撤销');
  await field.press('ControlOrMeta+z');
  assert.equal(await editorValue(field), raw);
  assert.equal(await form.locator('.save').textContent(), '保存');
  await field.press('Control+Enter');
  const note = page.locator('[data-name="memos/created-1"]');
  await note.waitFor();
  assert.equal(state.notes.get('created-1').content, raw);
  assert.equal(await note.locator('h1').textContent(), '标题');
  assert.equal(await note.locator('strong').textContent(), '粗体');
  assert.equal(await note.locator('a[href="https://example.com/"]').textContent(), '文字');
  assert.deepEqual(await note.locator('ol > li').allTextContents(), ['甲', '乙', '戊']);
  assert.equal(await note.locator('li[value]').count(), 0);
  assert.equal(await note.locator('.inline-tag').textContent(), '#开发');
  await menu(page, 'created-1', '编辑');
  const dialog = page.getByRole('dialog', { name: '编辑笔记' });
  const edit = dialog.getByRole('textbox');
  assert.equal(await editorValue(edit), raw);
  assert.deepEqual(await dialog.locator('form').evaluate(node => {
    const style = getComputedStyle(node);
    return [style.backgroundColor, style.borderTopWidth];
  }), ['rgba(0, 0, 0, 0)', '0px']);
  assert.equal(await dialog.locator('.save').textContent(), '保存');
  await edit.press('End');
  const suffix = ' **原文**。';
  await page.keyboard.insertText(suffix);
  if (browserType.name() === 'chromium') {
    const compositionMarker = edit.locator('.cm-line').last().locator('.cm-md-marker').first();
    const input = await context.newCDPSession(page);
    await input.send('Input.imeSetComposition', { text: 'yibianji', selectionStart: 8, selectionEnd: 8 });
    assert.equal(await editorValue(edit), `${raw}${suffix}yibianji`);
    await compositionMarker.waitFor();
    await input.send('Input.insertText', { text: '已编辑' });
    await input.detach();
    await compositionMarker.waitFor({ state: 'detached' });
  } else await page.keyboard.insertText('已编辑');
  assert.equal(await editorValue(edit), `${raw}${suffix}已编辑`);
  await edit.press('Meta+Enter');
  await dialog.waitFor({ state: 'detached' });
  assert.equal(state.notes.get('created-1').content, `${raw}${suffix}已编辑`);
  assert.equal(await page.locator('style').count(), 0);
  assert.deepEqual(errors, { violations: [], pageErrors: [], consoleErrors: [] });
});

test('composition end preserves the candidate DOM commit delivered in the same turn', async t => {
  const { page, state, url } = await fixture(t);
  await page.goto(url); await login(page);
  const field = page.locator('#content');
  await replaceEditorText(field, '**保留原文** `code` ni');
  await field.dispatchEvent('compositionstart', { bubbles: true });
  const markers = field.locator('.cm-md-marker').filter({ hasText: /^`$/ });
  await markers.first().waitFor();
  await field.evaluate(node => {
    node.dispatchEvent(new CompositionEvent('compositionend', { bubbles: true, data: '你' }));
    const text = node.querySelector('.cm-line').lastChild;
    text.data = text.data.replace(/ni$/, '你');
    getSelection().collapse(text, text.length);
    node.dispatchEvent(new InputEvent('input', { bubbles: true, inputType: 'insertCompositionText', data: '你' }));
  });
  await markers.first().waitFor({ state: 'detached' });
  assert.equal(await editorValue(field), '**保留原文** `code` 你');
  await field.press('Control+Enter');
  await page.locator('[data-name="memos/created-1"]').waitFor();
  assert.equal(state.notes.get('created-1').content, '**保留原文** `code` 你');
});

test('legacy line endings keep heading offsets, original clipboard text and write history', async t => {
  const { page, state, url } = await fixture(t);
  const raw = '甲\r# 标题\r乙\r\n丙\n丁';
  state.notes.get('n00').content = raw;
  await page.goto(url); await login(page);
  await menu(page, 'n00', '编辑');
  const dialog = page.getByRole('dialog', { name: '编辑笔记' }), field = dialog.getByRole('textbox');
  assert.equal(await field.locator('.cm-md-h1').textContent(), '标题');
  assert.equal(await editorValue(field), raw);
  await field.press('ControlOrMeta+a');
  assert.equal(await copyEditor(field), raw);
  await field.press('Backspace');
  await field.press('ControlOrMeta+z');
  assert.equal(await editorValue(field), raw);
  await field.press('Control+Home');
  await field.press('ArrowDown');
  await field.press('Home');
  await field.press('Enter');
  assert.equal(await editorValue(field), '甲\r\r\n# 标题\r乙\r\n丙\n丁');
  await field.press('ControlOrMeta+z');
  assert.equal(await editorValue(field), raw);
  await field.press('Control+End');
  await pasteEditor(field, '\r尾\r\n端');
  assert.equal(await editorValue(field), `${raw}\r尾\r\n端`);
  await field.press('ControlOrMeta+z');
  assert.equal(await editorValue(field), raw);
  await field.press('ControlOrMeta+Shift+z');
  assert.equal(await editorValue(field), `${raw}\r尾\r\n端`);
  await field.press('Control+Home');
  await page.keyboard.insertText('首');
  await field.press('Control+Enter');
  await dialog.waitFor({ state: 'detached' });
  assert.equal(state.notes.get('n00').content, `首${raw}\r尾\r\n端`);
});

test('editing starts before trailing tags without changing mixed line endings', async t => {
  const { page, state, url } = await fixture(t);
  const raw = '甲\r\n乙\r丙\n\r\n#想法 #灵感\r\n';
  state.notes.get('n00').content = raw;
  await page.goto(url); await login(page);
  await menu(page, 'n00', '编辑');
  const dialog = page.getByRole('dialog', { name: '编辑笔记' }), field = dialog.getByRole('textbox');
  assert.equal(await dialog.locator('.writing-tags').isHidden(), true);
  await page.keyboard.insertText('末');
  assert.equal(await editorValue(field), raw.replace('丙', '丙末'));
  await field.press('Control+Enter');
  await dialog.waitFor({ state: 'detached' });
  assert.equal(state.notes.get('n00').content, raw.replace('丙', '丙末'));
});

test('dropping text preserves legacy line endings, heading preview and the submitted source', async t => {
  const { page, state, url } = await fixture(t);
  await page.goto(url); await login(page);
  const field = page.locator('#content');
  const initial = '上方\n\n下方';
  const dropped = '首行\r# 标题\r末行\r\n混合\n末尾';
  const expected = `上方\n${dropped}\n下方`;
  await replaceEditorText(field, initial);
  await field.locator('.cm-line').nth(1).evaluate((line, source) => {
    const dataTransfer = new DataTransfer();
    dataTransfer.setData('text/plain', source);
    const { left, top, height } = line.getBoundingClientRect();
    line.dispatchEvent(new DragEvent('drop', { bubbles: true, cancelable: true, dataTransfer,
      clientX: left + 1, clientY: top + height / 2 }));
  }, dropped);
  assert.equal(await editorValue(field), expected);
  assert.equal(await field.locator('.cm-line.cm-md-h1').textContent(), '# 标题');
  assert.equal(await copyEditor(field), dropped);
  await field.press('ControlOrMeta+z');
  assert.equal(await editorValue(field), initial);
  await field.press(process.platform === 'darwin' ? 'Meta+Shift+z' : 'Control+y');
  assert.equal(await editorValue(field), expected);
  await field.press('Control+End');
  assert.equal(await field.locator('.cm-md-h1').textContent(), '标题');
  await field.press('Control+Enter');
  await page.locator('[data-name="memos/created-1"] h1').waitFor();
  assert.equal(state.notes.get('created-1').content, expected);
});

test('narrow composer keeps Save in view with long writing and eleven attachments', async t => {
  const { page, url } = await fixture(t, 'zh-CN', { viewport: { width: 360, height: 590 }, isMobile: true, hasTouch: true });
  await page.goto(url); await login(page);
  const field = page.locator('#content'), attachments = page.locator('#draft-attachments');
  await replaceEditorText(field, '逐行填写的长篇笔记\n'.repeat(100));
  await page.locator('#attachment-input').setInputFiles(Array.from({ length: 11 }, (_, index) =>
    ({ name: `附件 ${index} 完整名称需要一行显示的文档.txt`, mimeType: 'text/plain', buffer: Buffer.from('附件') })));
  await attachments.getByRole('button').last().waitFor();
  assert.equal(await attachments.getByRole('button').count(), 11);
  for (const height of [590, 365]) {
    await page.setViewportSize({ width: 360, height });
    await page.evaluate(() => scrollTo(0, 0));
    assert.ok(await page.locator('#save').evaluate(node => node.getBoundingClientRect().bottom <= innerHeight));
    for (const scroll of [page.locator('#composer .cm-scroller'), attachments]) {
      assert.ok(await scroll.evaluate(node => node.scrollHeight > node.clientHeight));
    }
  }
  await attachments.getByRole('button').last().click();
  assert.equal(await attachments.getByRole('button').count(), 10);
  assert.ok(await page.locator('#save').evaluate(node => node.getBoundingClientRect().bottom <= innerHeight));
});

test('continuous typing in a near-limit paragraph preserves offscreen text and live styles', async t => {
  const { page, state, url } = await fixture(t);
  const raw = '**标题行**\n' + '正文 **段内加粗** 和 `文本` #开发。\n'.repeat(1300) + '末行';
  assert.ok(Buffer.byteLength(raw) > 60_000 && Buffer.byteLength(raw) < 65_536);
  await page.goto(url); await login(page);
  const field = page.locator('#content');
  await field.focus();
  await pasteEditor(field, raw);
  await field.press('Control+Home');
  for (const character of '连续输入') await page.keyboard.insertText(character);
  assert.equal(await field.locator('.cm-md-strong').first().textContent(), '标题行');
  assert.equal(await editorValue(field), `连续输入${raw}`);
  await field.press('Control+Enter');
  await page.locator('[data-name="memos/created-1"]').waitFor();
  assert.equal(state.notes.get('created-1').content, `连续输入${raw}`);
});

test('first login paint resolves appearance without waiting for app.js and keeps strict CSP', async t => {
  const { page, context, url, errors } = await fixture(t, 'zh-CN', { colorScheme: 'light' });
  await context.addInitScript(() => {
    if (location.search === '?storage-unavailable') {
      Object.defineProperty(window, 'localStorage', { get() { throw new DOMException('Storage blocked', 'SecurityError'); } });
    } else localStorage.setItem('moerise-theme', 'dark');
    window.themeViolations = [];
    document.addEventListener('securitypolicyviolation', event => themeViolations.push(event.violatedDirective));
  });
  let release;
  t.after(() => release?.());
  await page.route(/\/app(?:\.[a-f0-9]+)?\.js$/, async route => {
    await new Promise(resolve => { release = resolve; });
    await route.continue();
  });
  for (const [path, system, expected, preference] of [
    ['', 'light', 'dark', 'dark'], ['?storage-unavailable', 'dark', 'dark', 'auto'],
  ]) {
    await page.emulateMedia({ colorScheme: system });
    const requested = page.waitForRequest(/\/app(?:\.[a-f0-9]+)?\.js$/);
    const response = await page.goto(url + path, { waitUntil: 'commit' });
    await requested;
    const policy = response.headers()['content-security-policy'];
    assert.match(policy, /(?:^|;\s*)script-src 'self'(?:;|$)/);
    assert.match(policy, /(?:^|;\s*)style-src 'self'(?:;|$)/);
    await page.waitForFunction(() => {
      const auth = document.getElementById('auth');
      return auth !== null && getComputedStyle(auth).backgroundColor === 'rgb(22, 22, 20)';
    });
    assert.deepEqual(await page.evaluate(() => [
      document.documentElement.dataset.theme, document.documentElement.dataset.themePreference,
      document.querySelector('meta[name="color-scheme"]').content, getComputedStyle(document.documentElement).colorScheme,
      document.querySelectorAll('style,[style],script:not([src])').length, window.themeViolations,
    ]), [expected, preference, expected, expected, 0, []]);
    assert.equal(await page.locator('#login-form').isHidden(), true);
    release();
    await page.locator('#login-form').waitFor();
    assert.deepEqual(await page.evaluate(() => window.themeViolations), []);
  }
  assert.deepEqual(errors, []);
});

test('inline tags filter within the timeline and copy preserves the source even after clipboard rejection', async t => {
  const { page, context, state, url } = await fixture(t);
  const original = '  开头 **粗体** #想法。\n第二行\n\n#灵感\n  ';
  state.notes.get('n00').content = original;
  const archived = state.notes.get('old');
  archived.content = '归档 #想法。\n\n#灵感';
  await context.grantPermissions(['clipboard-read', 'clipboard-write']);
  await page.goto(url);
  await login(page);
  const current = page.locator('#notes article[data-name="memos/n00"]');
  const more = current.locator('.more');
  const inline = current.getByRole('button', { name: '#想法', exact: true });
  await inline.waitFor();
  assert.equal(await current.locator('.note-tags button').allTextContents().then(tags => tags.join()), '#灵感');
  await more.click();
  await current.getByRole('menuitem', { name: '复制', exact: true }).click();
  await page.locator('.snackbar').getByText('已复制', { exact: true }).waitFor();
  assert.equal(await page.evaluate(() => navigator.clipboard.readText()), original);

  await setUILanguage(page, 'en');
  await page.evaluate(async () => {
    await navigator.clipboard.writeText('not the note');
    navigator.clipboard.writeText = async () => { throw new DOMException('Denied', 'NotAllowedError'); };
  });
  await more.click();
  await current.getByRole('menuitem', { name: 'Copy', exact: true }).click();
  await page.locator('.snackbar').getByText('Copied', { exact: true }).waitFor();
  assert.equal(await page.evaluate(() => navigator.clipboard.readText()), original);
  await page.evaluate(() => { document.execCommand = () => false; });
  await more.click();
  await current.getByRole('menuitem', { name: 'Copy', exact: true }).click();
  await page.locator('.snackbar').getByText('Copy failed', { exact: true }).waitFor();

  await inline.click();
  await page.waitForURL(value => value.pathname === '/' && value.searchParams.get('tag') === '想法');
  await page.goto(url + '/archived');
  const old = page.locator('#notes article[data-name="memos/old"]');
  await old.getByRole('button', { name: '#灵感', exact: true }).click();
  await page.waitForURL(value => value.pathname === '/archived' && value.searchParams.get('tag') === '灵感');
});

test('quote bars keep optical endpoints and continuous two-pixel strokes', async t => {
  const { page, state, url } = await fixture(t);
  await page.setViewportSize({ width: 390, height: 844 });
  const raw = '> 引用首行\n>\n> \n> ' + '引用长行'.repeat(10) + '\n\n> 独立引用';
  state.notes.get('n00').content = raw;
  await page.goto(url);
  await login(page);
  const quotes = page.locator('#notes article[data-name="memos/n00"] blockquote');
  await quotes.last().waitFor();
  const field = page.locator('#composer').getByRole('textbox');
  await field.fill(raw);
  await field.press('Control+End');
  const lines = field.locator('.cm-md-quote');
  assert.equal(await lines.count(), 5);

  const bars = locator => locator.evaluateAll(nodes => nodes.map(node => {
    const rect = node.getBoundingClientRect(), style = getComputedStyle(node, '::before');
    return {
      top: rect.top + parseFloat(style.top), bottom: rect.bottom - parseFloat(style.bottom),
      left: rect.left + parseFloat(style.left), width: parseFloat(style.width), color: style.backgroundColor,
      start: parseFloat(style.top), end: parseFloat(style.bottom), height: rect.height,
    };
  }));
  for (const [scheme, color] of [['light', 'rgb(156, 182, 183)'], ['dark', 'rgb(70, 105, 107)']]) {
    await page.emulateMedia({ colorScheme: scheme });
    await page.waitForFunction(expected =>
      getComputedStyle(document.querySelector('.cm-md-quote'), '::before').backgroundColor === expected, color);
    const [first, second, third, fourth, separate] = await bars(lines);
    for (const bar of [first, second, third, fourth, separate]) assert.equal(bar.width, 2);
    assert.ok(first.start > 2 && fourth.end > 2);
    assert.equal(first.end, 0);
    assert.equal(second.start, 0);
    assert.equal(second.end, 0);
    assert.equal(third.start, 0);
    assert.equal(third.end, 0);
    for (const [before, after] of [[first, second], [second, third], [third, fourth]]) {
      assert.ok(Math.abs(before.bottom - after.top) < .1, JSON.stringify([before, after]));
    }
    assert.ok(fourth.height > first.height);
    assert.ok(separate.top > fourth.bottom && separate.start > 2 && separate.end > 2);
    const read = await bars(quotes);
    assert.equal(read.length, 2);
    for (const quote of read) {
      assert.equal(quote.width, 2);
      assert.equal(quote.color, color);
      assert.ok(quote.start > 2 && quote.start === quote.end);
    }
    const optical = await quotes.evaluateAll(nodes => nodes.map(node => {
      const rect = node.getBoundingClientRect(), style = getComputedStyle(node, '::before');
      const range = document.createRange();
      range.selectNodeContents(node.firstElementChild);
      const first = range.getClientRects()[0];
      range.selectNodeContents(node.lastElementChild);
      const last = Array.from(range.getClientRects()).at(-1);
      return [first.top - (rect.top + parseFloat(style.top)), rect.bottom - parseFloat(style.bottom) - last.bottom];
    }));
    for (const [top, bottom] of optical) {
      assert.ok(Math.abs(top) <= 3 && Math.abs(bottom) <= 3, JSON.stringify(optical));
    }
  }

  const mixed = '> 引用\n> # 标题\n> - 列表\n> ---\n> ```md\n> 代码\n> ```\n> 结束\n\n```md\n> 字面\n```\n\n> 独立';
  await replaceEditorText(field, mixed);
  await field.press('Control+End');
  assert.equal(await editorValue(field), mixed);
  assert.equal(await lines.count(), 9);
  for (const [kind, count] of [['h1', 1], ['ul', 1], ['divider', 1], ['fence', 3]]) {
    assert.equal(await field.locator(`.cm-md-quote.cm-md-${kind}`).count(), count, kind);
  }
  assert.equal(await field.locator('.cm-md-fence:not(.cm-md-quote)').count(), 3);
  const mixedBars = await bars(lines);
  for (const bar of mixedBars) assert.equal(bar.width, 2);
  for (let i = 1; i < 8; i++) {
    assert.ok(Math.abs(mixedBars[i - 1].bottom - mixedBars[i].top) < .1, JSON.stringify(mixedBars));
    assert.equal(mixedBars[i].left, mixedBars[0].left);
  }
  assert.ok(mixedBars[8].top > mixedBars[7].bottom);
});

test('reading syntax and filter paper match writing preview across themes', async t => {
  const { page, state, url } = await fixture(t);
  const raw = '  > 第一段\n  >\n  > 第二段\n\n- [ ] ==重读==\n  - 子项\n- [x] 摘录\n\n---\n\nhttps://example.org/notes。\n文末#想法';
  state.notes.get('n00').content = raw;
  await page.goto(url);
  await login(page);
  const card = page.locator('#notes article[data-name="memos/n00"]');
  const inlineTag = card.getByRole('button', { name: '#想法', exact: true });
  await inlineTag.waitFor();
  assert.deepEqual(await card.locator('blockquote p').allTextContents(), ['第一段', '第二段']);
  const tasks = card.getByRole('checkbox');
  assert.deepEqual(await tasks.evaluateAll(boxes => boxes.map(box =>
    [box.getAttribute('aria-checked'), box.disabled])), [['false', false], ['true', false]]);
  assert.equal(await card.locator('ul ul li').textContent(), '子项');
  assert.equal(await card.locator('mark').textContent(), '重读');
  assert.equal(await card.locator('hr').count(), 1);
  assert.equal(await card.getByRole('link', { name: 'https://example.org/notes', exact: true }).getAttribute('href'), 'https://example.org/notes');
  const patched = page.waitForResponse(response => response.request().method() === 'PATCH' && response.url().endsWith('/notes/n00'));
  await tasks.first().click();
  assert.ok((await patched).ok());
  await tasks.first().and(card.locator('[aria-checked="true"]')).waitFor();
  const patch = state.requests.find(request => request.method === 'PATCH' && request.path === '/notes/n00');
  assert.deepEqual(patch.body, { content: raw.replace('[ ]', '[x]'), source_hash: 'v-n00' });
  assert.ok(patch.headers['idempotency-key']);
  await inlineTag.click();
  const pill = page.locator('#filters .fc');
  await pill.waitFor();
  for (const [scheme, color] of [['light', 'rgb(252, 251, 248)'], ['dark', 'rgb(42, 41, 37)']]) {
    await page.emulateMedia({ colorScheme: scheme });
    await page.waitForFunction(expected => getComputedStyle(document.querySelector('#filters .fc')).backgroundColor === expected, color);
    assert.equal(await pill.evaluate(node => getComputedStyle(node).borderTopWidth), '1px');
  }
  await page.setViewportSize({ width: 390, height: 844 });
  assert.ok(await pill.isVisible());
  const field = page.locator('#composer').getByRole('textbox');
  await field.fill(raw);
  await field.press('Control+End');
  assert.deepEqual(await field.locator('.task-box').allTextContents(), ['', '✓']);
  assert.equal(await field.locator('.cm-md-mark').textContent(), '重读');
  assert.equal(await field.locator('.cm-md-link').textContent(), 'https://example.org/notes');
  await field.fill('第一段\n\n第二段');
  assert.equal(await page.locator('#composer .composer-tools button').count(), 3);
  await field.press('Control+a');
  await page.locator('#composer').getByRole('button', { name: '引用', exact: true }).click();
  assert.equal(await editorValue(field), '> 第一段\n>\n> 第二段');
  await page.locator('#composer').getByRole('button', { name: '引用', exact: true }).click();
  assert.equal(await editorValue(field), '第一段\n\n第二段');
  await field.fill('- [ ] 重读');
  await field.press('End');
  await field.press('Enter');
  assert.equal(await editorValue(field), '- [ ] 重读\n- [ ] ');
  await field.press('Enter');
  assert.equal(await editorValue(field), '- [ ] 重读\n');
});

test('archive undo uses the returned hash and expires after three seconds', async t => {
  const { page, state, url } = await fixture(t);
  await page.goto(url); await login(page);
  await page.emulateMedia({ reducedMotion: 'reduce' });
  const note = state.notes.get('n00');
  const originalHash = note.source_hash;
  const card = page.locator('#notes [data-name="memos/n00"]');
  const archive = async () => {
    await card.locator('.more').click();
    await card.getByRole('menuitem', { name: '归档', exact: true }).click();
    await page.locator('.snackbar').getByRole('button', { name: '撤销' }).waitFor();
  };
  await archive();
  assert.notEqual(note.source_hash, originalHash);
  const archivedHash = note.source_hash;
  const restoring = page.waitForRequest(request => request.method() === 'PATCH' && request.postDataJSON()?.state === 'NORMAL');
  await page.locator('.snackbar').getByRole('button', { name: '撤销' }).click();
  assert.equal((await restoring).postDataJSON().source_hash, archivedHash);
  await card.waitFor();
  assert.equal(note.state, 'NORMAL');
  await page.clock.install();
  await archive();
  await page.clock.fastForward(3001);
  assert.equal(await page.locator('.snackbar button').count(), 0);
  assert.equal(note.state, 'ARCHIVED');
});

test('long timeline notes fold by height and collapse beneath the mobile sticky header', async t => {
  const { page, state, url } = await fixture(t, 'zh-CN', { viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true });
  const note = state.notes.get('n09');
  note.content = Array.from({ length: 35 }, (_, index) => `正文 ${index} · 长卡片回归`).join('\n\n');
  note.attachments = Array.from({ length: 4 }, (_, index) => ({
    name: `attachments/doc${index}`, filename: `part-${index}.pdf`, type: 'application/pdf', size: 3,
    content_url: `/api/app/v1/notes/n09/attachments/doc${index}/content`,
  }));
  await page.goto(url); await login(page);
  const card = page.locator('#notes [data-name="memos/n09"]');
  const preview = card.locator('.note-fold-body');
  const expand = card.getByRole('button', { name: '展开', exact: true });
  const collapse = card.getByRole('button', { name: '收起', exact: true });
  await expand.waitFor();
  assert.deepEqual(await preview.evaluate(element => {
    const style = getComputedStyle(element), shade = getComputedStyle(element, '::after');
    const line = Number.parseFloat(style.lineHeight), fade = Number.parseFloat(shade.height);
    return [element.offsetHeight, line * 11, Math.abs(fade - line) < 0.5];
  }), [264, 264, true]);
  assert.deepEqual(await expand.evaluate(button => {
    const text = document.createRange(); text.selectNodeContents(button.firstElementChild);
    const bounds = button.getBoundingClientRect();
    const hover = button.firstElementChild.getBoundingClientRect();
    const bodyEnd = button.previousElementSibling.getBoundingClientRect().bottom;
    const range = text.getBoundingClientRect();
    return [bounds.top - bodyEnd, bounds.height >= 36, bounds.width >= 44,
      Math.abs(hover.y + hover.height / 2 - range.y - range.height / 2) < 1,
      Math.abs(hover.x + hover.width / 2 - range.x - range.width / 2) < 1];
  }), [0, true, true, true, true]);
  assert.equal(await card.locator(':scope > .attachment-list a').count(), 4);
  assert.equal(await card.locator(':scope > .note-tags').count(), 1);
  assert.equal(await preview.locator('.attachment-list, .note-tags').count(), 0);
  const colophon = card.locator(':scope > .note-colophon');
  assert.equal(await colophon.locator('time').innerText(), '10月29日');
  const more = colophon.getByRole('button', { name: '更多操作' });
  assert.equal(await more.evaluate(node => getComputedStyle(node).opacity), '1');
  await expand.click();
  assert.ok(await preview.evaluate(element => element.offsetHeight) > 380);
  await page.evaluate(() => scrollTo(0, 0));
  await collapse.scrollIntoViewIfNeeded();
  assert.ok(await card.evaluate(element => element.getBoundingClientRect().top <
    document.querySelector('.mobile-header').getBoundingClientRect().bottom));
  await collapse.click();
  await page.waitForFunction(() => {
    const card = document.querySelector('#notes [data-name="memos/n09"]');
    const header = document.querySelector('.mobile-header');
    return Math.abs(card.getBoundingClientRect().top - header.getBoundingClientRect().bottom) <= 1;
  });
  await expand.click();
  await card.locator('.note-tags').getByRole('button', { name: '#想法', exact: true }).click();
  await page.waitForURL(value => value.searchParams.get('tag') === '想法');
  await collapse.waitFor();
  await collapse.click();
  await expand.waitFor();
  await page.goto(`${url}/?query=${encodeURIComponent('长卡片回归')}`);
  await card.waitFor();
  assert.equal(await preview.count(), 0);
});

test('paper login disables incomplete and submitting forms, retaining rejected input', async t => {
  const { page, url } = await fixture(t);
  const auth = page.locator('#auth'), form = page.locator('#login-form');
  const username = page.locator('#username'), password = page.locator('#password'), submit = page.locator('#login');
  const language = auth.locator('[data-language]');
  await page.goto(url);
  await form.waitFor();
  assert.equal(await page.locator('.memos-brand').innerText(), 'Moerise');
  assert.deepEqual(await auth.evaluate(node => [getComputedStyle(node).backgroundColor,
    getComputedStyle(node.querySelector('.memos-login')).backgroundColor]), ['rgb(247, 246, 242)', 'rgba(0, 0, 0, 0)']);
  assert.deepEqual(await password.evaluate(node => {
    const style = getComputedStyle(node);
    return [style.backgroundColor, style.borderTopWidth, style.borderBottomColor, style.paddingBottom];
  }), ['rgba(0, 0, 0, 0)', '0px', 'rgb(145, 139, 128)', '4px']);
  assert.ok(await form.evaluate(node => {
    const [first, second] = node.querySelectorAll('.paper-field');
    const [label, input] = first.children;
    const field = first.getBoundingClientRect(), caption = label.getBoundingClientRect();
    const inner = input.getBoundingClientRect().top - caption.bottom + parseFloat(getComputedStyle(label).paddingBottom);
    const outer = second.getBoundingClientRect().top - field.bottom;
    return field.height >= 44 && inner >= 4 && inner <= 6 && outer >= 20 && outer > inner;
  }));
  assert.equal(await submit.isDisabled(), true);
  await username.evaluate(node => { node.value = ' owner '; });
  assert.equal(await submit.isDisabled(), true);
  await password.evaluate(node => { node.value = 'sample-password'; });
  await page.waitForFunction(() => !document.getElementById('login').disabled);
  assert.equal(await submit.isEnabled(), true);
  const { promise: arrived, resolve: captured } = Promise.withResolvers();
  const { promise: hold, resolve: release } = Promise.withResolvers();
  await page.route('**/api/app/v1/session', async route => {
    if (route.request().method() !== 'POST') return route.continue();
    captured(); await hold;
    await route.fulfill({ status: 401, json: { error: { code: 'INVALID_CREDENTIALS' } } });
  }, { times: 1 });
  try {
    await password.press('Enter'); await arrived;
    for (const control of [username, password, submit, language]) assert.equal(await control.isDisabled(), true);
  } finally { release(); }
  await page.locator('#auth-error').waitFor();
  assert.equal(await username.inputValue(), ' owner ');
  assert.equal(await password.inputValue(), 'sample-password');
  assert.equal(await submit.isEnabled(), true);
  await submit.click();
  await page.locator('#workspace').waitFor();
  assert.equal(await password.inputValue(), '');
});

test('mounted timeline colophons roll over in place without refetching or moving the editor', async t => {
  const { page, state, url } = await fixture(t);
  await page.clock.install({ time: new Date('2026-10-29T15:58:00Z') });
  await page.clock.setSystemTime(new Date('2026-10-29T15:58:00Z'));
  await page.goto(url); await login(page);
  const card = page.locator('#notes [data-name="memos/n00"]');
  const date = card.locator('.note-colophon time').filter({ hasText: '12:59' });
  await date.waitFor();
  await page.locator('#content').fill('未提交的新笔记');
  const editing = page.locator('#notes [data-name="memos/n05"]');
  await editing.getByRole('button', { name: '更多操作' }).click();
  await editing.getByRole('menuitem', { name: '编辑', exact: true }).click();
  await replaceEditorText(page.locator(`.editor ${editField}`), '未提交的编辑');
  const scroll = await page.evaluate(() => {
    const editor = document.querySelector('.editor');
    globalThis.midnightView = { editor, date: document.querySelector('[data-name="memos/n00"] time') };
    return scrollY;
  });
  const reads = state.requests.filter(item => item.path === '/notes').length;
  await page.clock.fastForward(121_000);
  await card.locator('time').filter({ hasText: '10月29日' }).waitFor({ state: 'attached' });
  await setUILanguage(page, 'en');
  assert.equal(await card.locator('time').textContent(), 'Oct 29');
  await page.evaluate(() => {
    Object.defineProperty(document, 'hidden', { configurable: true, value: true });
    document.dispatchEvent(new Event('visibilitychange'));
  });
  await page.clock.setSystemTime(new Date('2027-01-01T00:00:00Z'));
  assert.equal(await card.locator('time').textContent(), 'Oct 29');
  await page.evaluate(() => {
    Reflect.deleteProperty(document, 'hidden');
    document.dispatchEvent(new Event('visibilitychange'));
  });
  assert.equal(await card.locator('time').textContent(), '2026-10-29');
  assert.deepEqual(await page.evaluate(() => {
    const { editor, date } = globalThis.midnightView;
    return [editor === document.querySelector('.editor'), date === document.querySelector('[data-name="memos/n00"] time'),
      editor.querySelector('.cm-content') === document.activeElement, scrollY];
  }), [true, true, true, scroll]);
  assert.equal(await editorValue(page.locator(`.editor ${editField}`)), '未提交的编辑');
  assert.equal(await editorValue(page.locator('#content')), '未提交的新笔记');
  assert.equal(state.requests.filter(item => item.path === '/notes').length, reads);
});

test('service midnight keeps sidebar focus and an active date filter', async t => {
  const { page, state, url } = await fixture(t);
  await page.clock.install({ time: new Date('2026-10-29T15:58:00Z') });
  await page.clock.setSystemTime(new Date('2026-10-29T15:58:00Z'));
  await page.goto(url); await login(page);
  const day = value => page.locator(`#calendar [data-date="${value}"]`);
  const aggregates = () => state.requests.filter(({ path }) => path === '/calendar' || path === '/tags').length;
  await page.locator('#tags .tag-row').first().waitFor();
  const today = day('2026-10-29');
  assert.match(await today.getAttribute('class'), /\btoday\b/);
  await today.focus();
  const before = aggregates();
  await page.clock.fastForward(121_000);
  assert.match(await day('2026-10-30').getAttribute('class'), /\btoday\b/);
  assert.doesNotMatch(await today.getAttribute('class'), /\btoday\b/);
  assert.equal(await today.evaluate(node => node === document.activeElement), true);
  assert.equal(aggregates(), before);

  await page.clock.setSystemTime(new Date('2026-10-31T15:58:00Z'));
  await page.goto(`${url}/?date=2026-10-31`);
  const selected = day('2026-10-31');
  await page.locator('#calendar .today.sel').waitFor();
  await page.locator('#tags .tag-row').first().waitFor();
  await selected.focus();
  const filtered = aggregates();
  await page.clock.fastForward(121_000);
  assert.equal(new URL(page.url()).searchParams.get('date'), '2026-10-31');
  assert.equal(await page.locator('#calendar-title').textContent(), '2026年10月');
  assert.equal(await selected.getAttribute('aria-pressed'), 'true');
  assert.doesNotMatch(await selected.getAttribute('class'), /\btoday\b/);
  assert.equal(await selected.evaluate(node => node === document.activeElement), true);
  assert.equal(aggregates(), filtered);

  await page.clock.setSystemTime(new Date('2026-10-31T15:58:00Z'));
  await page.goto(url);
  await page.locator('#calendar .today').waitFor();
  const tag = page.locator('#tags .tag-row').first();
  await tag.focus();
  const unfiltered = aggregates();
  await page.clock.fastForward(121_000);
  await day('2026-11-01').and(page.locator('.today:enabled')).waitFor();
  assert.equal(await tag.evaluate(node => node === document.activeElement), true);
  assert.equal(aggregates(), unfiltered);
});

test('one visibility event after service midnight refreshes the sidebar without taking focus', async t => {
  const { page, state, url } = await fixture(t);
  await page.clock.install({ time: new Date('2026-10-29T15:58:00Z') });
  await page.clock.setSystemTime(new Date('2026-10-29T15:58:00Z'));
  await page.goto(url); await login(page);
  const tag = page.locator('#tags [title="想法"]');
  const day = page.locator('#calendar [data-date="2026-10-29"]');
  await tag.waitFor();
  await day.and(page.locator(':enabled')).waitFor();
  await tag.focus();
  assert.equal(await tag.locator('em').textContent(), '47');
  state.notes.set('external', { ...state.notes.get('n00'), name: 'memos/external', tags: ['想法'] });

  const result = page.waitForResponse(response => {
    const url = new URL(response.url());
    return response.ok() && url.pathname === '/api/app/v1/sync/notes';
  }, { timeout: 5_000 });
  await page.clock.setSystemTime(new Date('2026-10-29T16:00:01Z'));
  await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
  await result;
  await day.and(page.getByRole('button', { name: '2026-10-29，48 条笔记', exact: true })).waitFor({ timeout: 5_000 });
  assert.equal(await tag.evaluate(node => node === document.activeElement), true);
  await day.focus();
  await tag.locator('em').filter({ hasText: /^48$/ }).waitFor({ timeout: 5_000 });
  assert.equal(await day.evaluate(node => node === document.activeElement), true);
});

test('a delayed edit receipt updates tags after the service month rollover', { timeout: 20_000 }, async t => {
  const { page, url } = await fixture(t);
  await page.clock.install({ time: new Date('2026-10-31T15:59:20Z') });
  await page.clock.setSystemTime(new Date('2026-10-31T15:59:20Z'));
  await page.goto(url); await login(page);
  await page.locator('#tags .tag-row').first().waitFor();
  await page.locator('#calendar .today:enabled').waitFor();
  const card = page.locator('#notes [data-name="memos/n00"]');
  await card.getByRole('button', { name: '更多操作' }).click();
  await card.getByRole('menuitem', { name: '编辑', exact: true }).click();
  await replaceEditorText(page.locator(`form.editor ${editField}`), '保存后刷新 #跨月');

  const { promise: arrived, resolve: captured } = Promise.withResolvers();
  const { promise: hold, resolve: release } = Promise.withResolvers();
  await page.route('**/api/app/v1/notes/n00', async route => {
    const response = await route.fetch();
    captured(); await hold;
    await route.fulfill({ response });
  }, { times: 1 });
  try {
    await page.locator('form.editor button.save').click();
    await arrived;
    await page.clock.fastForward(41_000);
    await page.locator('#calendar .today:enabled[data-date="2026-11-01"]').waitFor({ timeout: 5_000 });
  } finally { release(); }
  await page.locator('#tags [title="跨月"] em').filter({ hasText: /^1$/ }).waitFor({ timeout: 5_000 });
});

test('CSRF renewal discards drafts and never replays a note after an instance or author change', async t => {
  const { page, state, url } = await fixture(t);
  await page.goto(url);
  for (const [field, value] of [['instance', 'second'], ['user', 'users/2']]) {
    await login(page);
    await page.locator('[data-name="memos/n00"]').waitFor();
    await page.locator('#content').fill(`private-${field}`);
    state.csrfRejected = true;
    state[field] = value;
    await page.locator('#save').click();
    await page.locator('#login-form').waitFor({ state: 'visible' });
    assert.equal(await page.locator('#notes article').count(), 0);
    assert.equal(await editorValue(page.locator('#content')), '');
    assert.equal(state.created, 0);
  }
  assert.equal(state.requests.filter(item => item.path === '/notes' && item.method === 'POST').length, 2);
});

test('large tag lists share sidebar scrolling and reveal account controls on upward scrolling and keyboard focus', { timeout: 90_000 }, async t => {
  const { page, state, errors, url } = await fixture(t);
  const extra = Array.from({ length: 180 }, (_, index) => `分类-${String(index).padStart(3, '0')}`);
  state.notes.get('n00').tags.push(...extra);
  await page.goto(url); await login(page);
  await page.locator('#tags button').nth(181).waitFor({ state: 'attached' });
  assert.match(await page.locator('#tags button').first().innerText(), /想法/);
  assert.equal(await page.locator('#sidebar input[type="search"]').count(), 1);
  await page.locator('#tags button', { hasText: '分类-179' }).click();
  await page.waitForURL('**/?tag=*');
  await page.locator('#tags button[aria-pressed="true"]').waitFor({ state: 'attached' });
  assert.match(await page.locator('#tags button').first().innerText(), /想法/);
  assert.equal(await page.locator('#tags button', { hasText: '分类-179' }).getAttribute('aria-pressed'), 'true');
  // In-place DOM & focus stability across multi-select
  const tag178 = page.locator('#tags button', { hasText: '分类-178' });
  const beforePos = await tag178.evaluate(node => {
    window.__tag178Node = node;
    return { top: node.getBoundingClientRect().top, scroll: document.querySelector('.sidebar-body').scrollTop };
  });
  await tag178.focus();
  await page.keyboard.press('Enter');
  await page.waitForFunction(() => document.querySelector('#tags button[data-tag="分类-178"]')?.getAttribute('aria-pressed') === 'true');
  const afterPos = await tag178.evaluate(node => ({
    sameNode: node === window.__tag178Node,
    focused: document.activeElement === node,
    top: node.getBoundingClientRect().top,
    scroll: document.querySelector('.sidebar-body').scrollTop,
  }));
  assert.equal(afterPos.sameNode, true);
  assert.equal(afterPos.focused, true);
  assert.ok(Math.abs(afterPos.top - beforePos.top) <= 1);
  assert.equal(afterPos.scroll, beforePos.scroll);
  await tag178.click();
  await page.waitForFunction(() => document.querySelector('#tags button[data-tag="分类-178"]')?.getAttribute('aria-pressed') === 'false');
  const body = page.locator('.sidebar-body');
  const accountVisible = hidden => page.waitForFunction(hidden => {
    const side = document.getElementById('sidebar'), account = document.getElementById('account');
    const frame = document.querySelector('.sidebar-content').getBoundingClientRect();
    const bounds = account.getBoundingClientRect(), sidebar = side.getBoundingClientRect();
    return hidden ? side.classList.contains('account-hidden') && bounds.top >= frame.bottom - 1 :
      !side.classList.contains('account-hidden') && getComputedStyle(account).transform === 'none' &&
      bounds.bottom === sidebar.bottom && bounds.left === sidebar.left &&
      bounds.right === sidebar.right - parseFloat(getComputedStyle(side).borderRightWidth);
  }, hidden);
  const metrics = () => body.evaluate(node => ({
    top: node.scrollTop, height: node.clientHeight, extent: node.scrollHeight, page: window.scrollY,
  }));
  for (const language of ['zh-CN', 'en']) {
    await setUILanguage(page, language);
    await page.emulateMedia({ reducedMotion: language === 'en' ? 'reduce' : 'no-preference' });
    for (const viewport of [{ width: 1360, height: 960 }, { width: 390, height: 844 }, { width: 932, height: 430 }]) {
      await page.setViewportSize(viewport);
      const mobile = viewport.width <= 960;
      if (mobile) await page.locator('#navigation-toggle').click();
      if (language === 'zh-CN' && !mobile) await body.evaluate(node => { node.scrollTop = 0; });
      await accountVisible(false);
      await body.evaluate(node => { node.scrollTop = 0; });
      await page.waitForFunction(() => document.querySelector('.sidebar-body').scrollTop === 0);
      assert.deepEqual(await page.locator('#sidebar *').evaluateAll(nodes => nodes
        .filter(node => /^(auto|scroll)$/.test(getComputedStyle(node).overflowY) && node.scrollHeight > node.clientHeight)
        .map(node => node.className)), ['sidebar-body']);
      const scrollbarInset = await body.evaluate(node => {
        const sidebar = node.closest('.side');
        return sidebar.getBoundingClientRect().right - parseFloat(getComputedStyle(sidebar).borderRightWidth) -
          node.getBoundingClientRect().right;
      });
      assert.equal(scrollbarInset, 0);
      assert.equal(await page.locator('#tags').evaluate(node => node.scrollTop), 0);
      assert.ok((await page.locator('#account').boundingBox()).y > viewport.height - 140);
      if (language === 'en') {
        assert.equal(await page.locator('#account-settings').getAttribute('aria-label'), 'Settings');
        assert.equal(await page.locator('#account').evaluate(node => getComputedStyle(node).transitionDuration), '0s');
      }

      await body.hover({ position: { x: 40, y: 60 } });
      const before = await metrics();
      await page.mouse.wheel(0, 720);
      await accountVisible(true);
      const down = await metrics();
      assert.ok(down.top > before.top);
      assert.equal(down.page, before.page);
      await body.evaluate(() => new Promise(resolve => {
        let frames = 12;
        function next() { if (--frames) requestAnimationFrame(next); else resolve(); }
        requestAnimationFrame(next);
      }));
      assert.deepEqual(await metrics(), down);
      await page.mouse.wheel(0, -32);
      await accountVisible(false);
      const up = await metrics();
      assert.ok(up.top > 0 && up.top < down.top);
      assert.equal(up.height, down.height);
      assert.equal(up.extent, down.extent);

      await page.mouse.wheel(0, 256);
      await accountVisible(true);
      await page.locator('#tags button').last().focus();
      await page.keyboard.press('Tab');
      assert.equal(await page.locator('#account-settings').evaluate(node => node === document.activeElement), true);
      await accountVisible(false);
      assert.equal(await page.locator('.sidebar-content').evaluate(node => node.scrollTop), 0);
      await page.keyboard.press('Shift+Tab');
      assert.equal(await page.locator('#tags button').last().evaluate(node => node === document.activeElement), true);
      const focusedTag = await page.locator('#tags button').last().boundingBox();
      assert.ok(focusedTag.y + focusedTag.height <= (await page.locator('#account').boundingBox()).y);
      assert.equal(await page.locator('#account :is(button,a)').count(), 1);

      await page.locator('#tags button').last().focus();
      await page.keyboard.press('Control+Home');
      await page.waitForFunction(() => document.querySelector('.sidebar-body').scrollTop === 0);
      await accountVisible(false);
      await body.hover({ position: { x: 40, y: 60 } });
      await page.mouse.wheel(0, 640);
      await accountVisible(true);
      if (mobile) {
        await page.locator('#navigation-close').click();
        await page.locator('#navigation-toggle').click();
        await accountVisible(false);
        assert.ok((await metrics()).top > 0);
        await page.keyboard.press('Escape');
      }
    }
  }
  assert.deepEqual(errors, []);
});

test('browser explicit search modes, relevance pagination, filters, return and model fallback', { timeout: 120_000 }, async t => {
  const { page, state, errors, url } = await fixture(t);
  await page.goto(url);
  await login(page);
  await page.locator('[data-name="memos/n00"]').waitFor();
  assert.equal(await page.locator('#q').isHidden(), true);
  assert.deepEqual(await page.locator('#q').evaluate(node => {
    const style = getComputedStyle(node);
    return [style.borderTopWidth, style.borderRightWidth, style.borderBottomWidth, style.borderLeftWidth];
  }), ['0px', '0px', '1px', '0px']);
  await page.keyboard.press('Control+k');
  await searchMode(page, 'keyword').waitFor();
  assert.equal(await selectedMode(page), 'keyword');
  assert.equal(state.requests.some(request => request.path === '/search'), false);
  await page.locator('#q').fill('园艺联想');
  await page.keyboard.press('Tab');
  assert.equal(await page.locator('#search-mode-keyword').evaluate(node => node === document.activeElement), true);
  assert.equal(await searchMode(page, 'keyword').evaluate(node => getComputedStyle(node).outlineWidth), '2px');
  await page.keyboard.press('ArrowRight');
  await page.locator('[data-name="memos/n46"]').waitFor();
  assert.equal(await selectedMode(page), 'semantic');
  assert.equal(await page.locator('#search-mode-semantic').evaluate(node => node === document.activeElement), true);
  await page.keyboard.press('Tab');
  assert.equal(await page.locator('#search-mode').evaluate(node => node.contains(document.activeElement)), false);
  assert.equal(await page.locator('#notes [data-name]').first().getAttribute('data-name'), 'memos/n46');
  const first = state.requests.findLast(request => request.path === '/search');
  assert.deepEqual(first.body, { query: '园艺联想', mode: 'semantic', tags: [], date: '', state: 'NORMAL', page_size: 20, page_token: '' });
  await page.locator('#load-more').click();
  await page.locator('[data-name="memos/n07"]').waitFor();
  await page.locator('[data-name="memos/n07"] .dlink').click();
  await page.locator('article.note').waitFor();
  await page.reload();
  await page.locator('article.note').waitFor();
  await page.locator('#back').click();
  await page.locator('[data-name="memos/n46"]').waitFor();
  assert.equal(new URL(page.url()).searchParams.get('mode'), 'semantic');
  assert.equal(await selectedMode(page), 'semantic');
  await page.locator('#tags button', { hasText: '灵感' }).click();
  await page.locator('#calendar button[aria-label^="2026-10-29"]').click();
  await page.waitForFunction(() => new URL(location.href).searchParams.get('date') === '2026-10-29');
  await page.waitForFunction(() => new URL(location.href).searchParams.get('date') === '2026-10-29' &&
    document.querySelector('#notes [data-name]') && document.getElementById('notes').getAttribute('aria-busy') === 'false');
  const combined = state.requests.findLast(request => request.path === '/search');
  assert.deepEqual(combined.body.tags, ['灵感']);
  assert.equal(combined.body.date, '2026-10-29');
  assert.equal(combined.body.mode, 'semantic');
  state.embeddingFailure = 'INDEX_NOT_READY';
  await searchMode(page, 'hybrid').click();
  await page.locator('#capability', { hasText: '语义检索暂不可用' }).waitFor();
  await searchMode(page, 'semantic').click();
  await page.locator('#list-error', { hasText: '语义索引尚未就绪' }).waitFor();
  await searchMode(page, 'keyword').click();
  await page.locator('#q').fill('笔记 4');
  await page.locator('#q').press('Enter');
  await page.locator('[data-name="memos/n40"]').waitFor();
  assert.equal(await page.locator('#capability').isHidden(), true);
  await page.setViewportSize({ width: 390, height: 844 });
  if (await page.locator('#q').isHidden()) await page.locator('#search-toggle').click();
  await searchMode(page, 'hybrid').click();
  await page.locator('#capability', { hasText: '语义检索暂不可用' }).waitFor();
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth), true);
  const modes = page.getByRole('group', { name: '搜索方式' });
  assert.equal(await modes.getByRole('radio', { name: '混合' }).isChecked(), true);
  await page.emulateMedia({ forcedColors: 'active', reducedMotion: 'reduce' });
  await setUILanguage(page, 'en');
  assert.equal(await page.getByRole('group', { name: 'Search mode' }).getByRole('radio', { name: 'Hybrid' }).isChecked(), true);
  const segments = await page.locator('#search-mode label').evaluateAll(nodes => nodes.map(node => {
    const style = getComputedStyle(node);
    return [node.offsetWidth, node.offsetHeight, style.backgroundColor, style.transitionDuration];
  }));
  assert.ok(segments.every(([width, height, , transition]) => width >= 44 && height >= 40 && transition === '0s'));
  assert.notEqual(segments[0][2], segments[2][2]);
  await setUILanguage(page, 'zh-CN');
  await page.emulateMedia({ forcedColors: 'none', reducedMotion: 'no-preference' });
  await screenshot(page, 'search-mobile.png');
  state.embeddingFailure = '';
  await page.goto(`${url}/archived?query=归档&mode=semantic`);
  await page.locator('[data-name="memos/old"]').waitFor();
  assert.equal(state.requests.findLast(request => request.path === '/search').body.state, 'ARCHIVED');
  state.searchDelay = 250;
  const delayed = page.waitForRequest(request => request.url().endsWith('/search'));
  await openSearch(page);
  await page.locator('#q').fill('迟到的查询');
  await page.locator('#q').press('Enter');
  await delayed;
  await page.locator('#navigation-toggle').click();
  await page.locator('a[href="/"]').click();
  await page.locator('[data-name="memos/n00"]').waitFor();
  await page.waitForTimeout(350);
  assert.equal(await page.locator('[data-name="memos/old"]').count(), 0);
  assert.deepEqual(errors, []);
});

test('empty timelines stay quiet and search hides unavailable modes', async t => {
  const { page, state, url } = await fixture(t);
  state.notes.clear();
  state.searchConfigured = false;
  await page.goto(url); await login(page);
  await page.locator('#notes[aria-busy="false"]').waitFor({ state: 'attached' });
  assert.equal(await page.locator('#empty').isHidden(), true);
  await page.locator('nav a[href="/archived"]').click();
  await page.locator('#notes[aria-busy="false"]').waitFor({ state: 'attached' });
  assert.equal(await page.locator('#empty').isHidden(), true);
  await page.keyboard.press('/');
  const query = page.locator('#q');
  await query.and(page.locator(':focus')).waitFor();
  assert.equal(await page.locator('#search-mode').isHidden(), true);
  await query.fill('找不到'); await query.press('Enter');
  await page.locator('#empty').waitFor();
  await query.fill(''); await query.press('Enter'); await query.press('Escape');
  assert.equal(await query.isHidden(), true);
  assert.equal(await page.locator('#empty').isHidden(), true);
});

test('dismissing search clears text while retaining timeline filters', async t => {
  const { page, url } = await fixture(t);
  const scope = { tag: '灵感', date: '2026-10-29' };
  await page.goto(`${url}/?${new URLSearchParams({ query: '笔记 4', ...scope })}`);
  await login(page);
  const field = page.locator('#q'), toggle = page.locator('#search-toggle');
  const otherNote = page.locator('[data-name="memos/n38"]');
  await page.locator('[data-name="memos/n40"]').waitFor();
  assert.equal(await otherNote.count(), 0);
  await page.locator('nav a[href="/map"]').click();
  await field.waitFor({ state: 'hidden' });
  await page.goBack();
  await field.waitFor();
  assert.equal(await field.inputValue(), '笔记 4');
  await toggle.click();
  await field.waitFor({ state: 'hidden' });
  await otherNote.waitFor();
  assert.deepEqual(Object.fromEntries(new URL(page.url()).searchParams), scope);
  assert.equal(await field.inputValue(), '');

  await toggle.click();
  await field.fill('笔记 4');
  await field.press('Enter');
  await otherNote.waitFor({ state: 'detached' });
  await field.evaluate(node => {
    node.value = '尚未提交的搜索词';
    node.dispatchEvent(new Event('input', { bubbles: true }));
    node.dispatchEvent(new KeyboardEvent('keydown', { key: 'Escape', bubbles: true, cancelable: true }));
  });
  await field.waitFor({ state: 'hidden' });
  await otherNote.waitFor();
  assert.equal(await field.inputValue(), '');
  assert.deepEqual(Object.fromEntries(new URL(page.url()).searchParams), scope);
});

test('archive uses the timeline inset and retains a screen-reader heading', async t => {
  const { page, url } = await fixture(t);
  await page.goto(url); await login(page);
  const inset = () => page.locator('#main > .feed').evaluate(node => getComputedStyle(node).paddingBlockStart);
  const homeInset = await inset();
  await page.locator('nav a[href="/archived"]').click();
  await page.locator('[data-name="memos/old"]').waitFor();
  const heading = page.getByRole('heading', { name: '归档', exact: true });
  assert.equal(await heading.getAttribute('class'), 'vt sr');
  assert.equal(await inset(), homeInset);
});

test('disabled embeddings clear semantic modes from initial and historical searches', async t => {
  const { page, state, url } = await fixture(t);
  const params = { query: '笔记 4', tag: '灵感', date: '2026-10-29' };
  const keyword = new URLSearchParams(params).toString();
  state.searchConfigured = false;
  await page.goto(`${url}/?${new URLSearchParams({ ...params, mode: 'semantic' })}`);
  await login(page);
  await page.waitForURL(`${url}/?${keyword}`);
  await page.locator('#notes [data-name="memos/n40"]').waitFor();
  assert.equal(state.requests.some(request => request.path === '/search'), false);

  state.searchConfigured = true;
  await page.locator('#search-toggle').click();
  const query = await openSearch(page);
  await query.fill(params.query);
  await searchMode(page, 'semantic').click();
  await page.waitForURL(value => value.searchParams.get('mode') === 'semantic');
  await page.locator('#notes[aria-busy="false"]').waitFor();
  await page.locator('nav a[href="/archived"]').click();
  state.searchConfigured = false;
  await page.locator('#search-toggle').click();
  await openSearch(page);
  await page.locator('#search-mode').waitFor({ state: 'hidden' });
  const requests = state.requests.filter(request => request.path === '/search').length;
  await page.goBack();
  await page.waitForURL(`${url}/?${keyword}`);
  await query.fill('笔记 42');
  await query.press('Enter');
  await page.locator('#notes [data-name="memos/n42"]').waitFor();
  assert.deepEqual([...new URL(page.url()).searchParams], [['query', '笔记 42'], ['tag', '灵感'], ['date', '2026-10-29']]);
  assert.equal(state.requests.filter(request => request.path === '/search').length, requests);
});

for (const mode of ['semantic', 'hybrid']) {
  test(`an open search falls back to keywords after embeddings are disabled elsewhere (${mode})`, async t => {
    const { page, state, url } = await fixture(t);
    const params = { query: '笔记 4', tag: '灵感', date: '2026-10-29' };
    await page.goto(`${url}/?${new URLSearchParams({ ...params, mode })}`);
    await login(page);
    await page.locator('#capability', { hasText: '搜索结果按相关度排列' }).waitFor();
    assert.equal(await selectedMode(page), mode);
    const query = page.locator('#q');
    assert.equal(await query.isVisible(), true);
    const start = state.requests.length;
    state.searchConfigured = false;

    const response = page.waitForResponse(value => value.url().endsWith('/search') &&
      value.request().postDataJSON().query === '笔记 42');
    await query.fill('笔记 42');
    await query.press('Enter');
    assert.equal((await response).status(), mode === 'semantic' ? 503 : 200);
    await page.waitForURL(`${url}/?${new URLSearchParams({ ...params, query: '笔记 42' })}`);
    await page.locator('#notes [data-name="memos/n42"]').waitFor();
    assert.equal(await page.locator('#search-mode').isHidden(), true);
    assert.equal(await query.isVisible(), true);
    assert.equal(await page.locator('#list-error').isHidden(), true);
    assert.equal(state.requests.slice(start).filter(request => request.path === '/models').length, 0);
    const searches = state.requests.slice(start).filter(request => request.path === '/search');
    assert.equal(searches.length, 1);
    assert.deepEqual(searches[0].body, { query: '笔记 42', mode, tags: ['灵感'], date: '2026-10-29',
      state: 'NORMAL', page_size: 20, page_token: '' });
  });
}

async function clickDesktopServerReturn(page, caption = '‹ 更换服务器') {
  const change = await page.evaluate(() => {
    const buttons = [...document.querySelectorAll('#change-server'), ...window.desktopShadow.querySelectorAll('#desktop-change-server')];
    const [button] = buttons;
    const { x, y, width, height } = button.getBoundingClientRect();
    return { count: buttons.length, caption: button.textContent, x: x + width / 2, y: y + height / 2 };
  });
  assert.equal(change.count, 1);
  assert.equal(change.caption, caption);
  await page.mouse.click(change.x, change.y);
  assert.equal(await page.evaluate(() => window.desktopMessages.at(-1).action), 'change-server');
}

async function assertDesktopLanguageClearance(page) {
  await page.mouse.move(page.viewportSize().width / 2, 100);
  const controls = await page.locator('moerise-window').boundingBox();
  const language = page.locator('#auth .language-select');
  const bounds = await language.boundingBox();
  assert.equal(controls.width, 138);
  assert.equal(controls.height, 32);
  assert.ok(bounds.y >= controls.y + controls.height || bounds.x + bounds.width <= controls.x, JSON.stringify({ bounds, controls }));
  const styles = await language.evaluate(node => {
    const measure = control => {
      const { y, height } = control.getBoundingClientRect();
      const { fontSize, lineHeight, borderTopWidth, backgroundColor } = getComputedStyle(control);
      return { y, height, fontSize, lineHeight, borderTopWidth, backgroundColor };
    };
    const server = window.desktopShadow.querySelector('#desktop-change-server');
    return { language: measure(node), server: server ? measure(server) : null };
  });
  assert.deepEqual(styles.language, { y: 40, height: 44, fontSize: '14px', lineHeight: 'normal', borderTopWidth: '0px', backgroundColor: 'rgba(0, 0, 0, 0)' });
  if (styles.server) assert.deepEqual(styles.server, styles.language);
  await language.click();
  assert.equal(await language.evaluate(node => node === document.activeElement), true);
  await page.keyboard.press('Escape');
  return controls;
}

test('viewport and sidebar scrollbars appear with interaction and retain contrast preferences', async t => {
  const { page, url } = await fixture(t);
  await page.goto(url);
  await login(page);
  const root = page.locator('html'), sidebar = page.locator('.sidebar-body');
  const color = locator => locator.evaluate(node => getComputedStyle(node).scrollbarColor);
  const transparent = 'rgba(0, 0, 0, 0) rgba(0, 0, 0, 0)';
  await page.mouse.move(420, 160);
  await page.waitForFunction(() => !document.documentElement.dataset.scrolling);
  assert.equal(await color(root), transparent);
  assert.equal(await color(sidebar), transparent);
  await sidebar.hover({ position: { x: 12, y: 12 } });
  assert.notEqual(await color(sidebar), transparent);
  assert.equal(await color(root), transparent);
  await page.mouse.move(420, 160);
  await page.mouse.wheel(0, 200);
  await page.waitForFunction(() => document.documentElement.dataset.scrolling === '1');
  assert.notEqual(await color(root), transparent);
  await page.waitForFunction(() => !document.documentElement.dataset.scrolling);
  assert.equal(await color(root), transparent);
  await page.mouse.move(page.viewportSize().width - 14, 160);
  assert.notEqual(await color(root), transparent);
  await page.mouse.move(420, 160);
  await page.emulateMedia({ contrast: 'more' });
  assert.notEqual(await color(root), transparent);
  assert.notEqual(await color(sidebar), transparent);
  await page.emulateMedia({ forcedColors: 'active' });
  assert.equal(await color(root), 'auto');
  assert.equal(await color(sidebar), 'auto');
});

test('the desktop host adds one server return to the 0.6.0 login and removes it in the workspace', async t => {
  const { page, url } = await fixture(t);
  await page.goto(url);
  await page.locator('#login-form').waitFor();
  assert.equal(await page.locator('#login-form input[placeholder]').count(), 0);
  assert.deepEqual(await page.locator('#login').evaluate(node => {
    const style = getComputedStyle(node);
    return [style.backgroundColor, style.color, style.opacity];
  }), ['rgb(236, 234, 228)', 'rgb(117, 112, 105)', '1']);
  assert.equal(await page.locator('#change-server, moerise-window').count(), 0);
  await injectDesktopChrome(page, true);
  const controls = await assertDesktopLanguageClearance(page);
  await clickDesktopServerReturn(page);
  await page.mouse.dblclick(controls.x / 2, controls.y + 16);
  await page.mouse.click(controls.x + controls.width - 23, controls.y + 16);
  await page.waitForFunction(() => window.desktopMessages.at(-1).action === 'window-close');
  assert.deepEqual(await page.evaluate(() => window.desktopMessages.map(message => message.action)),
    ['theme', 'change-server', 'window-maximize', 'window-close']);
  await page.evaluate(() => window.__moeriseWindowActionHandled(window.desktopMessages.at(-1).windowActionId));
  await login(page);
  await page.waitForFunction(() => !window.desktopShadow.querySelector('#desktop-change-server'));
  await page.locator('[data-name="memos/n00"]').waitFor();
  await page.context().setOffline(true);
  const offlineBanner = page.locator('#offline-session');
  await offlineBanner.waitFor();
  assert.ok((await offlineBanner.boundingBox()).y >= controls.y + controls.height);
  const viewport = page.viewportSize();
  await page.setViewportSize({ width: 560, height: viewport.height });
  await page.waitForFunction(() => {
    const status = document.querySelector('#offline-session'), logout = document.querySelector('#offline-logout');
    const bounds = logout.getBoundingClientRect();
    const header = document.querySelector('#mobile-header').getBoundingClientRect();
    return status.getBoundingClientRect().top >= header.bottom &&
      logout.contains(document.elementFromPoint(bounds.x + bounds.width / 2, bounds.y + bounds.height / 2));
  });
  await page.setViewportSize(viewport);
  await page.context().setOffline(false);
  await offlineBanner.waitFor({ state: 'hidden' });
  await menu(page, 'n00', '编辑');
  await page.locator('form.editor').waitFor();
  await page.waitForFunction(() => window.desktopShadow.querySelector('.controls').matches(':popover-open'));
  assert.deepEqual(await page.evaluate(() => {
    const controls = window.desktopShadow.querySelector('.controls'), dialog = document.querySelector('.note-edit-dialog');
    const style = getComputedStyle(dialog);
    return [getComputedStyle(controls).backgroundColor, style.borderRadius, style.padding];
  }), ['rgba(0, 0, 0, 0)', '14px', '24px']);
  await page.mouse.click(controls.x + controls.width - 23, controls.y + 16);
  await page.waitForFunction(() => window.desktopMessages.filter(message => message.action === 'window-close').length === 2);
  await page.evaluate(() => {
    window.__moeriseChooseClose('close-test');
    window.__moeriseWindowActionHandled(window.desktopMessages.at(-1).windowActionId);
  });
  assert.deepEqual(await page.evaluate(() => {
    const shadow = window.desktopShadow, dialog = shadow.querySelector('dialog');
    const actions = [...dialog.querySelector('.actions').children];
    const [left, right] = actions.map(button => button.getBoundingClientRect());
    return [getComputedStyle(shadow.querySelector('.controls')).backgroundColor, getComputedStyle(dialog).borderRadius,
      getComputedStyle(dialog).padding, dialog.querySelector('label').textContent,
      actions.map(button => button.textContent), shadow.activeElement.value,
      Math.abs(left.top - right.top) <= 0.5,
      Math.abs(left.height - right.height) <= 0.5,
      Math.abs(left.width - right.width) <= 0.5];
  }), ['rgba(0, 0, 0, 0)', '14px', '24px', '记住我的选择', ['直接退出', '最小化到托盘'], 'tray', true, true, true]);
  await page.keyboard.press('Enter');
  await page.waitForFunction(() => window.desktopMessages.at(-1).action === 'close-choice');
  const { windowActionId, ...choice } = await page.evaluate(() => window.desktopMessages.at(-1));
  assert.ok(windowActionId);
  assert.deepEqual(choice, {
    action: 'close-choice', requestId: 'close-test', choice: 'tray', remember: false,
  });
});

test('desktop controls stay clear while caption or native close waits for the host', async t => {
  const { page, url } = await fixture(t);
  await page.goto(url);
  await injectDesktopChrome(page, false);
  const bounds = await page.locator('moerise-window').boundingBox();
  const y = bounds.y + 16;
  const background = index => page.evaluate(index => getComputedStyle(window.desktopShadow.querySelectorAll('.controls button')[index]).backgroundColor, index);
  const clear = 'rgba(0, 0, 0, 0)';
  await page.clock.install();
  await page.clock.pauseAt(new Date(await page.evaluate(() => Date.now()) + 100));
  for (const [index, action, native] of [[0, 'window-minimize', false], [2, 'window-close', false], [2, 'window-close', true]]) {
    const x = bounds.x + 23 + 46 * index;
    await page.mouse.move(x - 4, y);
    assert.notEqual(await background(index), clear);
    const messages = await page.evaluate(() => window.desktopMessages.length);
    if (native) await page.evaluate(() => window.__moeriseCloseAfterPaint());
    else await page.mouse.click(x, y);
    await page.mouse.move(x + 4, y);
    assert.equal(await page.evaluate(() => window.desktopMessages.length), messages);
    assert.equal(await background(index), clear);
    await page.clock.runFor(40);
    const sent = await page.evaluate(messages => window.desktopMessages.slice(messages), messages);
    assert.equal(sent.length, 1);
    assert.equal(sent[0].action, action);
    assert.ok(sent[0].windowActionId);
    await page.mouse.move(x + 6, y);
    assert.equal(await background(index), clear);
    await page.evaluate(id => window.__moeriseWindowActionHandled(id), sent[0].windowActionId);
    assert.equal(await background(index), clear);
    await page.mouse.move(x + 8, y);
    assert.notEqual(await background(index), clear);
  }
});

test('desktop controls retry after the host rejects an old same-document address', async t => {
  const { page, url } = await fixture(t);
  await page.goto(url);
  await login(page);
  await injectDesktopChrome(page, false);
  const bounds = await page.locator('moerise-window').boundingBox();
  const y = bounds.y + 16, close = bounds.x + bounds.width - 23, minimize = bounds.x + 23;
  const windowActions = () => page.evaluate(() => window.desktopMessages.filter(message => message.windowActionId));
  const waitForAction = async count => {
    await page.waitForFunction(expected => window.desktopMessages.filter(message => message.windowActionId).length === expected, count);
    return (await windowActions()).at(-1);
  };
  const reply = id => page.evaluate(id => window.__moeriseWindowActionHandled(id), id);

  for (const [scheme, next] of [['light', '/?query=笔记'], ['dark', '/archived']]) {
    await page.emulateMedia({ colorScheme: scheme });
    await page.waitForFunction(scheme => document.documentElement.dataset.theme === scheme, scheme);
    await page.mouse.move(close - 4, y);
    await screenshot(page, `window-action-${scheme}-hover.png`);
    const count = (await windowActions()).length;
    const source = page.url();
    await page.mouse.click(close, y);
    const rejected = await waitForAction(count + 1);
    assert.equal(rejected.action, 'window-close');
    await page.evaluate(next => history.pushState(history.state, '', next), next);
    assert.notEqual(page.url(), source);
    await reply(rejected.windowActionId);

    await page.mouse.click(minimize, y);
    const minimized = await waitForAction(count + 2);
    assert.equal(minimized.action, 'window-minimize');
    assert.notEqual(minimized.windowActionId, rejected.windowActionId);
    await reply(rejected.windowActionId);
    await page.mouse.move(minimize + 4, y);
    assert.equal(await page.evaluate(() => window.desktopShadow.querySelector('.controls').classList.contains('dormant')), true);
    await reply(minimized.windowActionId);

    await page.evaluate(() => window.__moeriseCloseAfterPaint());
    const native = await waitForAction(count + 3);
    assert.equal(native.action, 'window-close');
    await reply(native.windowActionId);
    await page.evaluate(() => window.__moeriseChooseClose('retry-close'));
    await page.waitForFunction(() => window.desktopShadow.querySelector('.controls').matches(':popover-open'));
    await screenshot(page, `window-action-${scheme}-dialog.png`);
    await page.keyboard.press('Enter');
    const tray = await waitForAction(count + 4);
    assert.deepEqual([tray.action, tray.choice, tray.requestId], ['close-choice', 'tray', 'retry-close']);
    await reply(tray.windowActionId);
  }
});

test('the desktop host clears the caption area on 0.5.2 login and claim pages', async t => {
  const { page } = await fixture(t);
  const html = await readFile(new URL('./fixtures/windows-login-v052.html', import.meta.url), 'utf8');
  for (const colorScheme of ['light', 'dark']) {
    for (const width of [1100, 560]) {
      await page.setViewportSize({ width, height: 600 });
      await page.emulateMedia({ colorScheme });
      await page.goto('about:blank');
      await page.setContent(html);
      assert.equal((await page.locator('#auth .language-select').boundingBox()).y, 16);
      await injectDesktopChrome(page, true);
      await assertDesktopLanguageClearance(page);
      await clickDesktopServerReturn(page);
      await page.evaluate(() => {
        document.getElementById('login-form').hidden = true;
        document.getElementById('setup-form').hidden = false;
        document.documentElement.lang = 'en';
      });
      await assertDesktopLanguageClearance(page);
      await clickDesktopServerReturn(page, '‹ Change server');
      assert.equal(await page.locator('moerise-window').getAttribute('dark'), colorScheme === 'dark' ? '' : null);
    }
  }
  await page.goto('about:blank');
  await page.setContent(html);
  await injectDesktopChrome(page, false);
  await assertDesktopLanguageClearance(page);
  assert.equal(await page.evaluate(() => window.desktopShadow.querySelector('#desktop-change-server')), null);
});

test('the local chooser and offline page render live window controls with their first actions', async t => {
  const { page, url, errors } = await fixture(t);
  const assets = new URL('../../cmd/moerise-desktop/ui/', import.meta.url);
  const [html, css, chrome, app] = await Promise.all(['desktop.html', 'desktop.css', 'chrome.js', 'desktop.js']
    .map(name => readFile(new URL(name, assets), 'utf8')));
  await page.addInitScript(installDesktopProbe);
  await page.route('**/desktop.css', route => route.fulfill({ contentType: 'text/css', body: css }));
  await page.route('**/window-chrome.js', route => route.fulfill({ contentType: 'text/javascript', body: `${chrome}(false, false);` }));
  await page.route(/\/(choose|offline)$/, route => route.fulfill({ contentType: 'text/html', body: html, headers: {
    'Content-Security-Policy': "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'",
  } }));
  for (const [path, action] of [['choose', 'local'], ['offline', 'retry']]) {
    const appResponse = Promise.withResolvers();
    t.after(() => appResponse.resolve());
    await page.route('**/desktop.js', async route => {
      await appResponse.promise;
      await route.fulfill({ contentType: 'text/javascript', body: app });
    }, { times: 1 });
    await page.goto(`${url}/${path}`, { waitUntil: 'commit' });
    const control = page.locator('moerise-window');
    await control.waitFor();
    const bounds = await control.boundingBox();
    assert.deepEqual([bounds.width, bounds.height], [138, 32]);
    assert.deepEqual(await page.evaluate(() => [...window.desktopShadow.querySelectorAll('.controls button')].map(button =>
      [button.getAttribute('aria-label'), button.offsetWidth, button.offsetHeight])), [
      ['最小化', 46, 32], ['最大化', 46, 32], ['关闭', 46, 32],
    ]);
    await page.mouse.click(bounds.x + 23, bounds.y + 16);
    await page.waitForFunction(() => window.desktopMessages.at(-1).action === 'window-minimize');
    appResponse.resolve();
    if (path === 'choose') {
      await page.locator('#welcome h1').waitFor();
      assert.equal(await page.locator('#welcome h1').innerText(), 'Moerise');
      const width = await page.evaluate(() => 22 * parseFloat(getComputedStyle(document.documentElement).fontSize));
      const left = (page.viewportSize().width - width) / 2;
      assert.deepEqual(await page.locator('#choose button').evaluateAll(buttons => buttons.map(button => {
        const style = getComputedStyle(button);
        const { x, width } = button.getBoundingClientRect();
        return [x, width, style.borderTopWidth, style.borderRightWidth, style.borderBottomWidth, style.borderLeftWidth];
      })), [[left, width, '0px', '0px', '0px', '0px'], [left, width, '1px', '0px', '0px', '0px']]);
      await page.getByRole('button', { name: /连接服务器/ }).click();
      assert.equal(await page.locator('#origin').evaluate(input => input === document.activeElement), true);
      await page.getByRole('button', { name: '返回' }).click();
    }
    await page.getByRole('button', { name: path === 'choose' ? /本机使用/ : '重试连接' }).click();
    assert.equal(await page.evaluate(() => window.desktopMessages.at(-1).action), action);
  }
  assert.deepEqual(errors, []);
});

test('filtered hybrid results follow local edits and restart pagination after a replica reset', async t => {
  const { page, state, url } = await fixture(t);
  await page.goto(`${url}/?${new URLSearchParams({ query: '任意联想', mode: 'hybrid', tag: '灵感' })}`);
  await login(page);
  await page.locator('#notes[aria-busy="false"] article[data-name="memos/n46"]').waitFor();
  await menu(page, 'n46', '编辑');
  const editor = page.getByRole('dialog', { name: '编辑笔记' });
  await editor.getByRole('textbox').fill('保留正文 #想法');
  await editor.getByRole('button', { name: '保存', exact: true }).click();
  await page.locator('#notes article[data-name="memos/n46"]').waitFor({ state: 'detached' });
  await page.locator('#notes article[data-name="memos/n44"]').waitFor();

  const delayed = Promise.withResolvers(), captured = Promise.withResolvers();
  const isPagination = request => request.url().endsWith('/search') && !!request.postDataJSON().page_token;
  await page.route('**/api/app/v1/search', async route => {
    if (!isPagination(route.request())) return route.continue();
    const response = await route.fetch({ timeout: 10_000 }).catch(async error => {
      captured.reject(error);
      await route.abort().catch(() => {});
    });
    if (!response) return;
    captured.resolve();
    await delayed.promise;
    await route.fulfill({ response }).catch(() => {});
  });
  const restored = { ...state.notes.get('n44'), name: 'memos/restored', content: '恢复后的混合搜索结果',
    source_hash: 'restored', revision: 1 };
  const captureTimeout = setTimeout(() => captured.reject(new Error('Timed out capturing the pagination response')), 10_000);
  try {
    await Promise.all([
      page.waitForRequest(isPagination, { timeout: 10_000 }),
      captured.promise,
      page.locator('#load-more').evaluate(button => button.click()),
    ]);
    state.notes.clear();
    state.notes.set('restored', restored);
    state.syncGeneration = 'restored-backup';
    const [restarted] = await Promise.all([
      page.waitForRequest(request => request.url().endsWith('/search') && !request.postDataJSON().page_token, { timeout: 10_000 }),
      page.evaluate(() => window.dispatchEvent(new Event('focus'))),
    ]);
    assert.deepEqual(restarted.postDataJSON().tags, ['灵感']);
    await page.locator('#notes').getByText(restored.content, { exact: true }).waitFor();
  } finally {
    clearTimeout(captureTimeout);
    delayed.resolve();
  }
  assert.deepEqual(await page.locator('#notes article').evaluateAll(cards => cards.map(card => card.dataset.name)), ['memos/restored']);
  assert.equal(await page.locator('#load-more').isHidden(), true);
});

test('archive tags stay scoped to archive while calendar dates always filter home', async t => {
  const { page, state, url } = await fixture(t);
  const archived = state.notes.get('old');
  archived.tags = ['归档标签'];
  await page.goto(url); await login(page);
  const day = page.locator('#calendar [data-date="2026-10-29"]');
  const archiveTag = page.locator('#tags button[title="归档标签"]');
  const normalTag = page.locator('#tags button[title="想法"]');
  for (const route of ['/settings', '/review']) {
    await page.locator('nav a[href="/archived"]').click();
    await archiveTag.click();
    await page.waitForURL(value => value.pathname === '/archived' && value.searchParams.get('tag') === '归档标签');
    assert.equal(await day.getAttribute('aria-label'), '2026-10-29，47 条笔记');
    await page.locator(route === '/settings' ? '#account-settings' : 'nav a[href="/review"]').click();
    await normalTag.waitFor();
    assert.equal(await archiveTag.count(), 0);
    assert.equal(await day.getAttribute('aria-label'), '2026-10-29，47 条笔记');
    await day.click();
    await page.waitForURL(value => value.pathname === '/' && value.search === '?date=2026-10-29');
    await page.locator('[data-name="memos/n00"]').waitFor();
    await day.click();
    await page.waitForURL(value => value.pathname === '/' && !value.search);
  }
  assert.deepEqual(state.requests.filter(({ method, path }) => method === 'GET' && ['/tags', '/calendar', '/notes'].includes(path)), []);
});

test('scope switches replace tags locally and home detail preserves source filters', async t => {
  const { page, state, url } = await fixture(t);
  state.notes.get('old').tags = ['归档专属'];
  await page.goto(url); await login(page);
  const normal = page.locator('#tags button[title="想法"]');
  const archived = page.locator('#tags button[title="归档专属"]');
  await normal.waitFor();
  await page.locator('nav a[href="/archived"]').click();
  await archived.waitFor();
  assert.equal(await normal.count(), 0);
  await archived.click();
  await page.waitForURL(value => value.pathname === '/archived' && value.searchParams.get('tag') === '归档专属');
  await page.locator('nav a[href="/"]').click();
  await normal.waitFor();
  assert.equal(await archived.count(), 0);
  const parameters = new URLSearchParams({ query: '笔记', mode: 'hybrid', tag: '想法', date: '2026-10-29' });
  await page.goto(`${url}/?${parameters}`);
  await page.locator('#notes .note-colophon .dlink').first().click();
  await page.locator('article.note').waitFor();
  await page.locator('#tags button[title="灵感"]').click();
  await page.waitForURL(value => value.pathname === '/' && value.searchParams.getAll('tag').includes('灵感'));
  const applied = new URL(page.url()).searchParams;
  assert.deepEqual(applied.getAll('tag'), ['想法', '灵感']);
  for (const key of ['query', 'mode', 'date']) assert.equal(applied.get(key), parameters.get(key));
});

test('timeline colophons align with full touch targets below both tagged and untagged bodies', async t => {
  const { page, state, url } = await fixture(t);
  state.notes.get('n00').content = '带标签正文\n\n#想法';
  state.notes.get('n00').tags = ['想法'];
  state.notes.get('n01').content = '正文';
  state.notes.get('n01').tags = [];
  state.notes.get('n02').content = Array.from({ length: 24 }, (_, index) => `长笔记 ${index}`).join('\n\n') + '\n\n#末尾';
  state.notes.get('n02').tags = ['末尾'];
  state.notes.get('n02').attachments = [];
  state.notes.get('n03').content = Array.from({ length: 24 }, (_, index) =>
    `${index + 1}. 第 ${index + 1} 项记录，包含可见的正文与标点。`).join('\n');
  state.notes.get('n03').tags = [];
  await page.goto(url); await login(page);
  for (const [id, tagged] of [['n00', true], ['n01', false]]) {
    const layout = await page.locator(`article[data-name="memos/${id}"]`).evaluate(node => {
      const rect = selector => node.querySelector(selector).getBoundingClientRect();
      const content = rect('.note-content'), tags = rect('.note-tags'), body = rect('.note-fold-body');
      const date = rect('.note-colophon .dlink'), more = rect('.note-colophon .more');
      const dots = rect('.note-colophon .more svg');
      const bodyBottom = tags.height ? tags.bottom : body.bottom;
      return {
        tags: tags.height ? tags.top - content.bottom : null,
        margin: getComputedStyle(node.querySelector('.note-content').lastElementChild).marginBottom,
        dateTop: date.top - bodyBottom, dateBottom: node.getBoundingClientRect().bottom - date.bottom,
        hitTop: more.top - bodyBottom, width: more.width, height: more.height,
        icon: (dots.top + dots.bottom - date.top - date.bottom) / 2,
      };
    });
    assert.equal(layout.tags, tagged ? 6 : null);
    assert.equal(layout.margin, '0px');
    assert.ok(layout.dateTop >= 8 && layout.dateTop <= 10, JSON.stringify(layout));
    assert.ok(layout.dateBottom >= 14 && layout.dateBottom <= 16, JSON.stringify(layout));
    assert.ok(layout.hitTop >= 0, JSON.stringify(layout));
    assert.equal(layout.width, 44);
    assert.equal(layout.height, 44);
    assert.ok(Math.abs(layout.icon) <= 1, JSON.stringify(layout));
  }
  const folded = page.locator('article[data-name="memos/n02"]');
  const checkFold = async (card, caption) => {
    const toggle = card.getByRole('button', { name: caption, exact: true });
    await toggle.waitFor();
    await toggle.hover();
    const layout = await toggle.evaluate(button => {
      const card = button.closest('article');
      const date = card.querySelector('.note-colophon time');
      const printed = node => {
        const range = document.createRange(); range.selectNodeContents(node);
        return range.getBoundingClientRect();
      };
      const dateHit = date.closest('.dlink').getBoundingClientRect();
      const more = card.querySelector('.note-colophon .more').getBoundingClientRect();
      const hit = button.getBoundingClientRect();
      const body = button.previousElementSibling.getBoundingClientRect();
      const caption = button.firstElementChild;
      const hover = caption.getBoundingClientRect();
      const text = printed(caption);
      const style = getComputedStyle(button);
      const reference = card.querySelector('.note-content');
      const compare = getComputedStyle(reference);
      return {
        centered: Math.abs((text.top + text.bottom - hover.top - hover.bottom) / 2) < 1 &&
          Math.abs((text.left + text.right - hover.left - hover.right) / 2) < 1,
        hoverBackground: getComputedStyle(caption).backgroundColor,
        aligned: Math.abs(text.left - reference.getBoundingClientRect().left) < 1 &&
          Math.abs(text.left - printed(date).left) < 1,
        type: [parseFloat(style.fontSize), parseFloat(getComputedStyle(date).fontSize), style.letterSpacing,
          parseFloat(style.fontSize) * parseFloat(compare.getPropertyValue('--body-ls'))],
        bodyGap: text.top - body.bottom, dateGap: printed(date).top - text.bottom,
        height: hit.height, width: hit.width,
        separate: body.bottom <= hit.top && hit.bottom <= dateHit.top && hit.bottom <= more.top && hit.right <= more.left };
    });
    assert.ok(layout.centered && layout.aligned && layout.bodyGap >= 0 && layout.bodyGap <= 7, JSON.stringify(layout));
    assert.notEqual(layout.hoverBackground, 'rgba(0, 0, 0, 0)');
    assert.ok(layout.separate && layout.height >= 36 && layout.width >= 44, JSON.stringify(layout));
    return { toggle, layout };
  };
  for (const card of [folded, page.locator('article[data-name="memos/n03"]')]) {
    const { layout } = await checkFold(card, '展开');
    const [font, dateFont, spacing, expectedSpacing] = layout.type;
    assert.ok(font >= 14 && font === dateFont && Math.abs(parseFloat(spacing) - expectedSpacing) < .01, JSON.stringify(layout));
    const preview = card.locator('.note-fold-collapsed');
    const png = await preview.screenshot({ scale: 'css' });
    const fadedTail = await page.evaluate(async screenshot => {
      const image = await createImageBitmap(new Blob([Uint8Array.from(atob(screenshot), char => char.charCodeAt(0))]));
      const canvas = new OffscreenCanvas(image.width, image.height);
      const context = canvas.getContext('2d');
      context.drawImage(image, 0, 0);
      const { data } = context.getImageData(0, 0, image.width, image.height);
      for (let row = image.height - 1; row >= 0; row--) {
        const paper = (row * image.width + image.width - 1) * 4;
        for (let column = 0; column < image.width - 1; column++) {
          const pixel = (row * image.width + column) * 4;
          if (Math.abs(data[pixel + 1] - data[paper + 1]) >= 24) return image.height - 1 - row;
        }
      }
      return image.height;
    }, png.toString('base64'));
    const gap = fadedTail + layout.bodyGap;
    assert.ok(gap <= 16 && gap < layout.dateGap, JSON.stringify({ gap, fadedTail, ...layout }));
  }
  for (const largeDarkNarrow of [false, true]) {
    if (largeDarkNarrow) {
      await page.setViewportSize({ width: 360, height: 880 });
      await page.emulateMedia({ colorScheme: 'dark' });
      await page.evaluate(() => { document.documentElement.style.fontSize = '24px'; });
    }
    await (await checkFold(folded, '展开')).toggle.click();
    const { toggle: collapse } = await checkFold(folded, '收起');
    const tagGap = await folded.evaluate(node =>
      node.querySelector('.note-tags').getBoundingClientRect().top - node.querySelector('.note-fold-toggle').getBoundingClientRect().bottom);
    assert.equal(tagGap, 6);
    await collapse.click();
  }
});

test('note images share the left edge of body text and file attachments', async t => {
  const { page, state, url } = await fixture(t);
  const note = state.notes.get('n02');
  const source = note.content;
  note.content = '图片与文件';
  await page.goto(url); await login(page);
  const card = page.locator('article[data-name="memos/n02"]');
  const image = card.locator('.attachment-list img');
  await image.waitFor();
  const aligned = node => {
    const bounds = node.getBoundingClientRect();
    const parent = node.closest('.attachment-list, .note-content').getBoundingClientRect();
    return Math.abs(bounds.left - parent.left) <= 1;
  };
  assert.equal(await image.evaluate(aligned), true);
  const file = card.locator('.attachment-list .attachment');
  assert.equal(await file.evaluate(node => node.getBoundingClientRect().left ===
    node.closest('.attachment-list').getBoundingClientRect().left), true);
  note.content = source;
  await page.reload();
  const inline = card.locator('.note-content img');
  await inline.waitFor();
  assert.equal(await inline.evaluate(aligned), true);
  await inline.click();
  const gallery = page.locator('.image-gallery[open]');
  await gallery.locator('img').evaluate(image => image.decode());
  assert.equal(await gallery.locator('.gallery-count').textContent(), '1 / 1');
  await page.keyboard.press('Escape');
  await gallery.waitFor({ state: 'detached' });

  const portrait = await page.evaluate(() => {
    const canvas = document.createElement('canvas'); canvas.width = 80; canvas.height = 160;
    return canvas.toDataURL('image/png').split(',')[1];
  });
  const endpoint = '/api/app/v1/notes/n02/attachments/portrait/content';
  state.attachmentFixtures.set(endpoint.slice('/api/app/v1'.length), { filename: 'portrait.png', bytes: Buffer.from(portrait, 'base64') });
  note.content = '多图与文件';
  note.attachments.push({ name: 'attachments/portrait', filename: 'portrait.png', type: 'image/png', content_url: endpoint });
  await page.reload();
  const grid = card.locator('.attachment-grid');
  const tall = grid.getByAltText('portrait.png');
  await tall.waitFor();
  await page.waitForFunction(() => document.querySelector('.attachment-grid img[alt="portrait.png"]')?.naturalHeight === 160);
  assert.equal(await grid.evaluate(aligned), true);
  assert.deepEqual(await tall.evaluate(node => {
    const style = getComputedStyle(node);
    const width = parseFloat(style.width) - 2, height = parseFloat(style.height) - 2;
    return [style.objectFit, Math.abs(height / width - node.naturalHeight / node.naturalWidth) < .03];
  }), ['contain', true]);
  await tall.click();
  assert.equal(await gallery.locator('.gallery-count').textContent(), '2 / 2');
  const download = page.waitForEvent('download');
  await gallery.getByRole('link', { name: '保存原图' }).click();
  const original = await download;
  assert.equal(original.suggestedFilename(), 'portrait.png');
  assert.deepEqual(await readFile(await original.path()), Buffer.from(portrait, 'base64'));
  await page.keyboard.press('ArrowLeft');
  assert.equal(await gallery.locator('.gallery-count').textContent(), '1 / 2');
  await page.mouse.click(4, 4);
  await gallery.waitFor({ state: 'detached' });
  await card.locator('.dlink').click();
  const detail = page.locator('article.note[data-name="memos/n02"]');
  await detail.getByAltText('portrait.png').click();
  await gallery.locator('img').evaluate(image => image.decode());
  assert.equal(page.context().pages().length, 1);
  await page.keyboard.press('Escape');
  await gallery.waitFor({ state: 'detached' });
  await page.route('**/api/app/v1/notes/n02/attachments/portrait/content', route =>
    route.fulfill({ contentType: 'image/png', body: 'invalid image' }));
  await page.reload();
  await detail.getByText('portrait.png，打开原图').click();
  await gallery.getByText('图片暂时无法加载').waitFor();
  await gallery.getByRole('button', { name: '关闭', exact: true }).click();
  await gallery.waitFor({ state: 'detached' });
});

test('dark note headings and strong text use the optical weight', async t => {
  const { page, state, url } = await fixture(t);
  state.notes.get('n00').content = '# 一级\n\n## 二级\n\n### 三级\n\n**加粗**';
  await page.goto(url); await login(page);
  const ink = page.locator('[data-name="memos/n00"] .note-content :is(h1,h2,h3,strong)');
  await ink.first().waitFor();
  const weights = () => ink.evaluateAll(nodes => nodes.map(node => getComputedStyle(node).fontWeight));
  assert.deepEqual(await weights(), Array(4).fill('600'));
  await page.emulateMedia({ colorScheme: 'dark' });
  await page.waitForFunction(() => document.documentElement.dataset.theme === 'dark');
  assert.deepEqual(await weights(), Array(4).fill('500'));
});
async function menu(page, id, label) {
  const card = page.locator(`[data-name="memos/${id}"]`);
  await card.getByRole('button', { name: '更多操作' }).click();
  await card.getByRole('menuitem', { name: label, exact: true }).click();
}
async function screenshot(page, filename) {
  if (!process.env.MOERISE_SCREENSHOT_DIR) return;
  await mkdir(process.env.MOERISE_SCREENSHOT_DIR, { recursive: true });
  await page.screenshot({ path: join(process.env.MOERISE_SCREENSHOT_DIR, filename), fullPage: false });
}

test('mobile navigation, touch gestures, search and rotation preserve drafts and keyboard access', { timeout: 60_000 }, async t => {
  const { page, context, state, errors, url } = await fixture(t, 'zh-CN', {
    viewport: { width: 390, height: 844 }, hasTouch: true, isMobile: true,
  });
  await page.goto(url); await login(page);
  await page.locator('[data-name="memos/n00"]').waitFor();
  const drawer = page.getByRole('dialog', { name: '主导航' });
  const toggle = page.locator('#navigation-toggle'), search = page.locator('#q');
  assert.equal(await drawer.isVisible(), false);
  assert.equal(await search.isVisible(), false);
  assert.equal((await page.locator('.mobile-toolbar').boundingBox()).height, 56);
  assert.ok((await page.locator('#composer').boundingBox()).y < 90);
  await page.locator('#content').fill('旋转与筛选保留这份草稿');
  await page.locator('#content').blur();
  await screenshot(page, 'home-touch.png');

  await toggle.tap();
  await drawer.waitFor({ state: 'visible' });
  assert.equal(await page.locator('#navigation-close').evaluate(node => node === document.activeElement), true);
  await page.locator('#calendar').waitFor({ state: 'visible' });
  await drawer.evaluate(node => Promise.all(node.getAnimations().map(animation => animation.finished)));
  await screenshot(page, 'navigation-mobile.png');
  await page.locator('#account-settings').focus();
  await page.keyboard.press('Tab');
  assert.equal(await page.evaluate(() => document.activeElement === document.body ||
    document.querySelector('#navigation-dialog').contains(document.activeElement)), true);
  await page.locator('#navigation-close').focus();
  await page.locator('#content').evaluate(node => node.focus());
  assert.equal(await page.locator('#navigation-close').evaluate(node => node === document.activeElement), true);
  await page.keyboard.press('Escape');
  await drawer.waitFor({ state: 'hidden' });
  assert.equal(await toggle.evaluate(node => node === document.activeElement), true);
  await toggle.tap();
  await page.touchscreen.tap(380, 120);
  await drawer.waitFor({ state: 'hidden' });
  await toggle.tap();
  await page.locator('a[data-route][href="/"]').tap();
  await drawer.waitFor({ state: 'hidden' });
  assert.equal(await editorValue(page.locator('#content')), '旋转与筛选保留这份草稿');

  await toggle.tap();
  await page.locator('#tags button', { hasText: '灵感' }).tap();
  await drawer.waitFor({ state: 'hidden' });
  await page.waitForURL('**/?tag=*');
  await toggle.tap();
  await page.locator('#calendar button[aria-label^="2026-10-29"]').tap();
  await drawer.waitFor({ state: 'hidden' });
  await page.waitForFunction(() => new URL(location.href).searchParams.get('date') === '2026-10-29');
  assert.equal(await editorValue(page.locator('#content')), '旋转与筛选保留这份草稿');
  await page.locator('#filters').getByRole('button', { name: '清除全部' }).tap();

  await page.getByRole('button', { name: '搜索笔记', exact: true }).tap();
  assert.equal(await search.evaluate(node => node === document.activeElement), true);
  await search.fill('笔记 4'); await search.press('Enter');
  await page.locator('[data-name="memos/n40"]').waitFor();
  await searchMode(page, 'hybrid').click();
  await page.locator('[data-name="memos/n46"]').waitFor();
  await screenshot(page, 'search-touch.png');
  await toggle.tap();
  await drawer.waitFor({ state: 'visible' });
  await drawer.getByRole('button', { name: '关闭导航' }).tap();
  await page.locator('#search-toggle').tap();
  assert.equal(await search.inputValue(), '笔记 4');
  await page.getByRole('button', { name: '收起搜索', exact: true }).tap();
  assert.equal(await search.isVisible(), false);
  await page.waitForURL(value => !value.searchParams.has('query'));
  await page.locator('#search-toggle').tap();
  assert.equal(await search.inputValue(), '');
  assert.equal(await selectedMode(page), 'hybrid');
  await search.fill('笔记 4'); await search.press('Enter');
  await page.waitForURL(value => value.searchParams.get('query') === '笔记 4');
  await search.evaluate(node => {
    node.value = '';
    node.dispatchEvent(new Event('input', { bubbles: true }));
    document.getElementById('navigation-toggle').click();
  });
  await page.waitForTimeout(300);
  assert.equal(new URL(page.url()).searchParams.get('query'), '笔记 4');
  assert.equal(await drawer.isVisible(), true);
  await drawer.getByRole('button', { name: '关闭导航' }).tap();

  const client = await context.newCDPSession(page);
  const swipe = async (from, to) => {
    await client.send('Input.dispatchTouchEvent', { type: 'touchStart', touchPoints: [{ x: from[0], y: from[1], id: 1 }] });
    for (let step = 1; step <= 8; step++) {
      const fraction = step / 8;
      await client.send('Input.dispatchTouchEvent', { type: 'touchMove', touchPoints: [{
        x: from[0] + (to[0] - from[0]) * fraction, y: from[1] + (to[1] - from[1]) * fraction, id: 1,
      }] });
      await page.waitForTimeout(16);
    }
    await client.send('Input.dispatchTouchEvent', { type: 'touchEnd', touchPoints: [] });
  };
  await swipe([8, 600], [10, 450]);
  assert.equal(await drawer.isVisible(), false);
  await swipe([8, 220], [125, 220]);
  await drawer.waitFor({ state: 'visible' });
  await drawer.evaluate(node => Promise.all(node.getAnimations().map(animation => animation.finished)));
  await swipe([220, 220], [90, 220]);
  await drawer.waitFor({ state: 'hidden' });

  await toggle.tap();
  await setUILanguage(page, 'en');
  await page.getByRole('button', { name: 'Close navigation', exact: true }).tap();
  await page.getByRole('button', { name: 'Search notes', exact: true }).tap();
  await page.getByRole('button', { name: 'Close search', exact: true }).waitFor();
  assert.equal(await search.inputValue(), '笔记 4');
  await screenshot(page, 'search-en-mobile.png');
  await toggle.tap();
  await page.getByRole('dialog', { name: 'Main navigation' })
    .getByRole('button', { name: 'Close navigation', exact: true }).tap();
  for (const size of [{ width: 320, height: 568 }, { width: 430, height: 932 }, { width: 932, height: 430 }]) {
    await page.setViewportSize(size);
    await page.getByRole('button', { name: 'Open navigation', exact: true }).waitFor();
    assert.equal(await search.isVisible(), false);
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  }
  await screenshot(page, 'home-landscape.png');
  await toggle.tap();
  await page.locator('#account-settings').scrollIntoViewIfNeeded();
  assert.ok((await page.locator('#account-settings').boundingBox()).y < 430);
  await page.getByRole('button', { name: 'Close navigation', exact: true }).tap();
  await page.setViewportSize({ width: 1280, height: 900 });
  await search.waitFor({ state: 'visible' });
  assert.equal(await page.locator('#mobile-header').isVisible(), false);
  assert.equal(await search.inputValue(), '笔记 4');
  await search.focus();
  await page.setViewportSize({ width: 390, height: 844 });
  await search.waitFor({ state: 'visible' });
  assert.equal(await search.evaluate(node => node === document.activeElement), true);
  assert.equal(await editorValue(page.locator('#content')), '旋转与筛选保留这份草稿');

  await toggle.tap();
  state.session = false;
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await page.locator('#login-form').waitFor({ state: 'visible' });
  assert.equal(await page.locator('#navigation-dialog').isVisible(), false);
  assert.notEqual(await page.evaluate(() => getComputedStyle(document.documentElement).overflow), 'hidden');
  assert.equal(await page.locator('#notes').textContent(), '');
  assert.deepEqual(errors, []);
});

test('mobile sync conflict has one cloud status and no sidebar refresh button', async t => {
  const { page, state, url } = await fixture(t, 'zh-CN', {
    viewport: { width: 390, height: 844 }, hasTouch: true, isMobile: true,
  });
  await page.goto(url); await login(page);
  await page.locator('[data-name="memos/n00"]').waitFor();
  await menu(page, 'n00', '编辑');
  const editor = page.locator('form.editor');
  await replaceEditorText(editor.locator(editField), '引发冲突的修改');
  state.conflict = true;
  await editor.locator(editField).press('Control+Enter');
  await editor.getByRole('alert').waitFor();
  await editor.getByRole('button', { name: '取消' }).click();
  await page.getByRole('button', { name: '放弃修改' }).click();
  const conflict = page.getByRole('img', { name: '同步冲突' });
  await conflict.waitFor();
  await page.locator('#navigation-toggle').tap();
  assert.equal(await page.locator('#account :is(button,a)').count(), 1);
  assert.equal(await page.locator('#sync-status[data-sync="conflict"]').count(), 1);
  assert.equal(await conflict.locator('.sync-dot').count(), 0);
  assert.equal(await conflict.evaluate(node => getComputedStyle(node).color), 'rgb(180, 35, 24)');
});

test('successful writes are silent, failed and unconfirmed writes use the warning cloud, and offline is visible', async t => {
  const { page, context, url } = await fixture(t);
  await page.goto(url); await login(page);
  const status = page.locator('#sync-status');
  assert.equal(await status.isHidden(), true);
  let release;
  t.after(() => release?.());
  const gate = new Promise(resolve => { release = resolve; });
  const writes = route => route.request().method() === 'POST';
  const endpoint = '**/api/app/v1/notes';
  const delayed = async route => {
    if (writes(route)) await gate;
    await route.continue();
  };
  await page.route(endpoint, delayed);
  const request = page.waitForRequest(req => req.url().endsWith('/notes') && req.method() === 'POST');
  await page.locator('#content').fill('测试同步');
  await page.locator('#save').click();
  await request;
  assert.equal(await status.isHidden(), true);
  release();
  await page.locator('[data-name="memos/created-1"]').waitFor();
  assert.equal(await status.isHidden(), true);
  await page.unroute(endpoint, delayed);
  await page.locator('#content').fill('测试失败与重试');
  for (const [error, mode] of [['UPSTREAM_UNAVAILABLE', 'failure'], ['REQUEST_TIMEOUT', 'unknown']]) {
    const fail = route => writes(route) ? route.fulfill({ status: 503, json: { error: { code: error } } }) : route.continue();
    await page.route(endpoint, fail);
    const retry = page.locator('#create-failures').getByRole('button', { name: '重试原提交' });
    if (await retry.isVisible()) await retry.click();
    else await page.locator('#save').click();
    await status.and(page.locator(`[data-sync="${mode}"]`)).waitFor();
    assert.equal(await status.locator('.sync-dot').count(), 0);
    await page.unroute(endpoint, fail);
  }
  await context.setOffline(true);
  await page.locator('#offline-session').getByText('离线只读').waitFor();
  assert.equal(await status.isHidden(), true);
  await context.setOffline(false);
});

test('a reachable Core keeps writes available when the browser reports offline', async t => {
  const { page, url } = await fixture(t);
  await page.goto(url); await login(page);
  const probe = page.waitForResponse(response => response.url().endsWith('/session') && response.request().method() === 'GET');
  await page.evaluate(() => {
    Object.defineProperty(navigator, 'onLine', { get: () => false });
    window.dispatchEvent(new Event('offline'));
  });
  assert.equal((await probe).status(), 200);
  await page.locator('#content').fill('浏览器离线提示不影响连接 Core');
  await page.locator('#save').click();
  await page.locator('[data-name="memos/created-1"]').waitFor();
  assert.equal(await page.locator('#offline-session').isHidden(), true);
});

test('a create committed before reload replays the stored key and preserves the next draft', async t => {
  const { page, state, url } = await fixture(t);
  await page.goto(url); await login(page);
  const endpoint = '**/api/app/v1/notes';
  async function holdCreateReceipt() {
    const received = Promise.withResolvers(), release = Promise.withResolvers();
    t.after(release.resolve);
    await page.route(endpoint, async route => {
      if (route.request().method() !== 'POST') return route.fallback();
      const response = await route.fetch();
      received.resolve();
      await release.promise;
      await route.fulfill({ response }).catch(() => {});
    }, { times: 1 });
    return { received, release };
  }
  const original = await holdCreateReceipt();
  const input = page.locator('#content');
  const protectedByGuard = () => page.evaluate(() =>
    !window.dispatchEvent(new Event('beforeunload', { cancelable: true })));
  await input.fill('第一条等待确认');
  await page.locator('#save').click();
  await original.received.promise;
  assert.equal(await editorValue(input), '');
  assert.equal(await protectedByGuard(), true);
  await input.fill('第二条尚在输入');
  assert.equal(state.created, 1);
  page.once('dialog', dialog => dialog.accept());
  await page.reload();
  const failure = page.locator('#create-failures');
  await failure.getByText('保存结果尚未确认。').waitFor();
  assert.equal(await editorValue(input), '第二条尚在输入');
  assert.equal(await protectedByGuard(), true);
  await page.locator('#account-settings').click();
  await page.locator('#settings-tab-account').click();
  await page.locator('#logout').click();
  await page.getByRole('button', { name: '继续编辑' }).click();
  await page.locator('nav a[href="/"]').click();
  await page.locator('article[data-name="memos/created-1"]').waitFor();
  original.release.resolve();
  const replay = await holdCreateReceipt();
  await failure.getByRole('button', { name: '重试原提交' }).click();
  await replay.received.promise;
  assert.equal(await page.locator('#notes article').filter({ hasText: '第一条等待确认' }).count(), 1);
  replay.release.resolve();
  await page.waitForFunction(() => !Object.keys(localStorage).some(key => key.startsWith('moerise.pending-creates:')));
  assert.equal(state.created, 1);
  assert.equal(await editorValue(input), '第二条尚在输入');
  const writes = state.requests.filter(({ path, method }) => path === '/notes' && method === 'POST');
  assert.equal(writes.length, 2);
  assert.deepEqual(writes[0].body, writes[1].body);
  assert.equal(writes[0].headers['idempotency-key'], writes[1].headers['idempotency-key']);
  page.once('dialog', dialog => dialog.accept());
  await page.reload();
  await page.waitForFunction(() => document.getElementById('content')?.textContent === '第二条尚在输入');
  assert.equal(await failure.getByRole('button', { name: '重试原提交' }).count(), 0);
});

test('reopening between enqueue and draft removal restores only the original submission', async t => {
  const { page, state, url } = await fixture(t);
  await page.goto(url); await login(page);
  await page.evaluate(() => {
    const remove = Storage.prototype.removeItem;
    Storage.prototype.removeItem = function (key) {
      if (key.startsWith('moerise.draft:')) {
        Storage.prototype.removeItem = remove;
        throw new Error('Interrupted draft cleanup');
      }
      return remove.call(this, key);
    };
  });
  state.unknownCreate = true;
  const input = page.locator('#content'), failure = page.locator('#create-failures');
  await input.fill('原提交正文');
  await page.waitForFunction(() => Object.keys(localStorage).some(key => key.startsWith('moerise.composer-draft.v1:')));
  const saved = await page.evaluate(storedComposer);
  await page.locator('#save').click();
  await failure.getByRole('button', { name: '重试原提交' }).waitFor();
  assert.deepEqual(await page.evaluate(storedComposer), saved);
  page.once('dialog', dialog => dialog.accept());
  await page.reload();
  await failure.getByText('保存结果尚未确认。').waitFor();
  assert.equal(await editorValue(input), '');
  assert.equal(await page.evaluate(storedComposer), null);
  await input.fill('原提交正文');
  await page.waitForFunction(() => Object.keys(localStorage).some(key => key.startsWith('moerise.composer-draft.v1:')));
  assert.notEqual((await page.evaluate(storedComposer)).key, saved.key);
  page.once('dialog', dialog => dialog.accept());
  await page.reload();
  await failure.getByRole('button', { name: '重试原提交' }).click();
  await failure.getByRole('button', { name: '重试原提交' }).waitFor({ state: 'hidden' });
  assert.equal(state.created, 1);
  assert.equal(await editorValue(input), '原提交正文');
  const writes = state.requests.filter(({ path, method }) => path === '/notes' && method === 'POST');
  assert.deepEqual(writes.map(write => write.headers['idempotency-key']), [saved.key, saved.key]);
});

test('discarding a deleted create removes only its pending submission across reloads', async t => {
  const { page, state, url } = await fixture(t);
  await page.goto(url); await login(page);
  const input = page.locator('#content'), failures = page.locator('#create-failures');
  const removed = failures.locator('.note-error').filter({ hasText: '已从手机删除的笔记' });
  const retained = failures.locator('.note-error').filter({ hasText: '仍待确认的笔记' });
  state.unknownCreate = true;
  await input.fill('已从手机删除的笔记');
  await page.locator('#save').click();
  await removed.getByRole('button', { name: '重试原提交' }).waitFor();
  state.notes.delete('created-1');
  state.unknownCreate = true;
  await input.fill('仍待确认的笔记');
  await page.locator('#save').click();
  await retained.getByRole('button', { name: '重试原提交' }).waitFor();
  await input.fill('下一条草稿');
  await removed.getByRole('button', { name: '重试原提交' }).click();
  await removed.getByText('这条提交对应的笔记已不存在。').waitFor();
  assert.deepEqual(await removed.getByRole('button').allTextContents(), ['放弃这条']);
  await removed.getByRole('button', { name: '放弃这条' }).click();
  await page.getByRole('dialog', { name: '放弃未保存的修改？' }).getByRole('button', { name: '放弃修改' }).click();
  await removed.waitFor({ state: 'detached' });
  page.once('dialog', dialog => dialog.accept());
  await page.reload();
  await retained.getByRole('button', { name: '重试原提交' }).waitFor();
  assert.equal(await removed.count(), 0);
  assert.equal(await editorValue(input), '下一条草稿');
  assert.equal(state.created, 2);
});

test('kept notes filter only the unfiltered active timeline and disappear at zero', async t => {
  const { page, state, url } = await fixture(t);
  state.notes.get('old').pinned = true;
  await page.goto(url); await login(page);
  const filters = page.locator('#kept-filter');
  assert.equal(await filters.isHidden(), true);
  await menu(page, 'n00', '珍藏');
  const kept = filters.getByRole('button', { name: '珍藏 1' });
  await kept.click();
  assert.deepEqual(await page.locator('#notes > article').evaluateAll(cards => cards.map(card => card.dataset.name)), ['memos/n00']);
  assert.equal(await page.locator('#notes > article').getByText('珍藏', { exact: true }).filter({ visible: true }).count(), 0);
  await page.locator('#tags [title="想法"]').click();
  await filters.waitFor({ state: 'hidden' });
  await page.getByRole('button', { name: '清除全部' }).click();
  await kept.waitFor();
  assert.equal(await kept.getAttribute('aria-pressed'), 'true');
  await menu(page, 'n00', '归档');
  await filters.waitFor({ state: 'hidden' });
  await page.locator('#notes > article[data-name="memos/n01"]').waitFor();
  await menu(page, 'n01', '珍藏');
  await kept.waitFor();
  assert.equal(await kept.getAttribute('aria-pressed'), 'false');
  assert.ok(state.notes.get('n00').pinned);
  assert.ok(state.requests.filter(item => item.method === 'PATCH').every(item => item.headers['idempotency-key']));
});

test('writing suggestions preserve Tab, hand composition keys to the IME, and dismiss before the edit dialog', async t => {
  const { page, url } = await fixture(t);
  await page.goto(url); await login(page);
  await page.locator('[data-name="memos/n00"]').waitFor();
  const input = page.locator('#content');
  const found = page.locator('#composer .writing-tags');
  await replaceEditorText(input, '正文');
  await page.locator('#insert-tag').click();
  assert.equal(await editorValue(input), '正文 #');
  await found.waitFor();
  await page.locator('#insert-tag').click();
  assert.equal(await editorValue(input), '正文 #');
  await replaceEditorText(input, '中文，#');
  await found.waitFor();
  assert.deepEqual(await found.getByRole('option').allTextContents(), ['#想法', '#灵感']);
  assert.equal(await found.evaluate(node => getComputedStyle(node).position), 'fixed');
  assert.ok(await found.evaluate(node => {
    const caret = getSelection().getRangeAt(0).getBoundingClientRect(), menu = node.getBoundingClientRect();
    return Math.abs(menu.x - caret.right) < 2 && Math.abs(menu.top - caret.bottom) < 8;
  }));
  await input.press('Tab');
  assert.equal(await page.locator('#add-attachment').evaluate(node => node === document.activeElement), true);
  await found.waitFor({ state: 'hidden' });
  await page.keyboard.press('Shift+Tab');
  assert.equal(await found.isHidden(), true);
  await page.locator('#insert-tag').click();
  await found.waitFor();
  await input.press('ArrowDown');
  assert.equal(await found.locator('[aria-selected="true"]').textContent(), '#灵感');
  await input.evaluate(node => node.dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true })));
  const ime = await input.evaluate(node => ['ArrowDown', 'Enter', 'Escape'].map(key =>
    node.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true, cancelable: true, isComposing: true }))));
  assert.deepEqual(ime, [true, true, true]);
  assert.equal(await found.locator('[aria-selected="true"]').textContent(), '#灵感');
  await input.evaluate(node => node.dispatchEvent(new CompositionEvent('compositionend', { bubbles: true })));
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  await input.press('Enter');
  assert.equal(await editorValue(input), '中文，#灵感 ');
  await replaceEditorText(input, '中间，#想尾：后文');
  for (let step = 0; step < 4; step++) await input.press('ArrowLeft');
  assert.equal(await found.isHidden(), true);
  await page.locator('#insert-tag').click();
  await found.getByRole('option', { name: '#想法' }).click();
  assert.equal(await editorValue(input), '中间，#想法：后文');
  assert.equal(await found.isHidden(), true);
  await replaceEditorText(input, '#想法，#');
  await found.waitFor();
  assert.deepEqual(await found.getByRole('option').allTextContents(), ['#灵感']);
  await replaceEditorText(input, '`#想`');
  await input.press('ArrowLeft');
  assert.equal(await found.isHidden(), true);
  await replaceEditorText(input, '```\n#想');
  assert.equal(await found.isHidden(), true);

  await menu(page, 'n00', '编辑');
  const editor = page.locator('form.editor[data-name="memos/n00"]');
  const field = editor.locator(editField), tags = editor.locator('.writing-tags');
  await replaceEditorText(field, '内容');
  await editor.getByRole('button', { name: '插入标签' }).click();
  assert.equal(await editorValue(field), '内容 #');
  await tags.waitFor();
  await replaceEditorText(field, '正文，#想');
  await tags.waitFor();
  await field.press('Escape');
  assert.equal(await tags.isHidden(), true);
  assert.equal(await editor.isVisible(), true);
  assert.equal(await page.locator('.leave-dialog').count(), 0);
  assert.deepEqual(await page.evaluate(async () => [
    window.__moeriseHasUnsavedChanges(), await window.__moeriseFocusComposer(),
  ]), [true, false]);
  await field.press('Escape');
  await page.getByRole('button', { name: '放弃修改' }).click();
  await editor.waitFor({ state: 'detached' });
  await page.locator('nav a[href="/archived"]').click();
  assert.deepEqual(await page.evaluate(async () => [
    await window.__moeriseFocusComposer(), location.pathname, document.activeElement.id,
  ]), [true, '/', 'content']);
});

test('a unique exact tag match ignores case and leaves Enter available for a newline', async t => {
  const { page, state, url } = await fixture(t);
  state.notes.get('n00').tags.push('Work');
  await page.goto(url); await login(page);
  await page.locator('#tags [title="Work"]').waitFor();
  const field = page.locator('#content'), suggestions = page.locator('#composer .writing-tags');
  await replaceEditorText(field, '正文 #wor');
  await suggestions.getByRole('option', { name: '#Work' }).waitFor();
  await page.keyboard.insertText('k');
  await suggestions.waitFor({ state: 'hidden' });
  await field.press('Enter');
  assert.equal(await editorValue(field), '正文 #work\n');
});

test('timeline keeps full images outside the fold and preserves their layout during save', async t => {
  const { page, state, url } = await fixture(t);
  const portrait = Buffer.from(await page.evaluate(() => {
    const canvas = document.createElement('canvas');
    canvas.width = 310; canvas.height = 620;
    canvas.getContext('2d').fillRect(0, 0, 310, 620);
    return canvas.toDataURL('image/png').split(',')[1];
  }), 'base64');
  const note = state.notes.get('n02');
  note.attachments[0].filename = '大图.png';
  state.attachmentFixtures.set('/notes/n02/attachments/pic/content', { filename: 'portrait.png', bytes: portrait });
  const imageMarkdown = '![大图](/file/attachments/pic/image.png)';
  const steps = `3. 先拍一张\n4. ${imageMarkdown}\n5. 再看一遍`;
  const text = Array.from({ length: 24 }, (_, index) => `第 ${index + 1} 段正文`).join('\n\n');
  note.content = `${steps}\n\n${imageMarkdown}`;
  await page.goto(url); await login(page);
  const card = page.locator('#notes article[data-name="memos/n02"]');
  const expand = card.getByRole('button', { name: '展开', exact: true });
  const inline = card.locator('.note-content img');
  const list = card.locator('.note-content ol');
  const size = node => [node.offsetWidth, node.offsetHeight];
  const readSize = image => image.evaluate(async node => {
    await node.decode();
    return [node.offsetWidth, node.offsetHeight];
  });
  await readSize(inline.first());
  assert.equal(await inline.count(), 2);
  assert.equal(await list.getAttribute('start'), '3');
  assert.equal(await list.locator('li').count(), 3);
  assert.equal(await list.locator('li').nth(1).locator('img').count(), 1);
  assert.equal(await expand.isVisible(), false);
  assert.equal(await card.locator('.attachment-list img').count(), 0);
  note.content = `${steps}\n\n${text}\n\n${imageMarkdown}`;
  await page.reload();
  await expand.waitFor();
  const foldedImage = card.locator('.attachment-list img');
  const longSize = await readSize(foldedImage);
  assert.equal(longSize[1], 340);
  assert.ok((await foldedImage.boundingBox()).y > (await expand.boundingBox()).y);
  assert.ok(await card.locator('.note-fold-body').evaluate(node =>
    node.getBoundingClientRect().bottom <= node.querySelector('img').getBoundingClientRect().top + 1));
  await expand.click();
  assert.equal(await foldedImage.count(), 0);
  assert.equal(await inline.count(), 2);
  assert.equal(await list.locator('li').count(), 3);
  assert.deepEqual(await readSize(inline.first()), longSize);

  for (const count of [1, 2]) {
    const files = [{ name: '竖图.png', mimeType: 'image/png', buffer: portrait }];
    if (count === 2) files.push({ name: files[0].name, mimeType: 'image/png', buffer: png });
    const upload = Promise.withResolvers(), contents = Promise.withResolvers();
    t.after(upload.resolve);
    t.after(contents.resolve);
    await page.route('**/api/app/v1/attachments', async route => {
      await upload.promise; await route.continue();
    }, { times: 1 });
    await page.route(`**/notes/created-${count}/attachments/*/content`, async route => {
      const buffer = files[Number(route.request().url().match(/upload-(\d+)/)[1])].buffer;
      await contents.promise;
      await route.fulfill({ contentType: 'image/png', body: buffer });
    });
    await page.locator('#attachment-input').setInputFiles(files);
    await page.locator('#content').fill(count === 1 ? '照片\n\n#旅行\n\n#街景' : text);
    if (count === 2) {
      state.unknownCreate = true;
      upload.resolve();
    }
    await page.locator('#save').click();
    const replay = Promise.withResolvers();
    t.after(replay.resolve);
    if (count === 2) {
      const retry = page.getByRole('button', { name: '重试原提交' });
      await retry.waitFor();
      await page.route('**/api/app/v1/notes', async route => {
        if (route.request().method() === 'POST') await replay.promise;
        await route.continue();
      });
      await retry.click();
    }
    const pending = page.locator('#notes article[data-saving]');
    const pendingImages = pending.locator('.attachment-list img');
    const sizes = [];
    for (let i = 0; i < count; i++) sizes.push(await readSize(pendingImages.nth(i)));
    if (count === 1) assert.deepEqual(sizes[0], longSize);
    assert.equal(await pending.locator('.attachment-grid').count(), count - 1);
    const pendingExpand = pending.getByRole('button', { name: '展开', exact: true });
    if (count === 2) await pendingExpand.waitFor();
    else {
      assert.equal(await pendingExpand.isVisible(), false);
      assert.deepEqual(await pending.locator('.note-tags .tag').allTextContents(), ['#旅行', '#街景']);
    }
    const pendingHeight = await pending.evaluate(node => node.offsetHeight);
    const imageTop = image => image.evaluate(node => node.offsetTop);
    const pendingImageTop = await imageTop(pendingImages.first());
    upload.resolve();
    replay.resolve();
    const saved = page.locator(`#notes article[data-name="memos/created-${count}"]`);
    await saved.waitFor();
    const savedExpand = saved.getByRole('button', { name: '展开', exact: true });
    if (count === 2) await savedExpand.waitFor();
    else assert.equal(await savedExpand.isVisible(), false);
    const savedImages = saved.locator('.attachment-list img');
    for (let i = 0; i < count; i++) {
      assert.match(await savedImages.nth(i).getAttribute('src'), new RegExp(`/upload-${i}/content$`));
      assert.deepEqual(await savedImages.nth(i).evaluate(size), sizes[i]);
    }
    assert.equal(await imageTop(savedImages.first()), pendingImageTop);
    if (count === 1) assert.deepEqual(await saved.locator('.note-tags .tag').allTextContents(), ['#旅行', '#街景']);
    contents.resolve();
    for (let i = 0; i < count; i++) assert.deepEqual(await readSize(savedImages.nth(i)), sizes[i]);
    assert.equal(await saved.evaluate(node => node.offsetHeight), pendingHeight);
  }
});

test('composer and editor share a mixed attachment gallery through removal, retry and save', async t => {
  const { page, state, url, errors } = await fixture(t, 'zh-CN', { viewport: { width: 390, height: 844 } });
  state.notes.get('n02').attachments[0].filename = '访客照片';
  await page.goto(url); await login(page);
  const staged = name => ({ name, mimeType: 'image/png', buffer: png });
  const file = { name: '说明.txt', mimeType: 'text/plain', buffer: Buffer.from('说明') };
  const composer = page.locator('#draft-attachments');
  const pick = scope => name => scope.getByRole('button', { name, exact: true });
  const preview = page.locator('.image-gallery[open]');
  const source = (scope, name) => scope.locator('img').evaluate(async (image, expected) => {
    await image.decode();
    if (expected && image.alt !== expected) throw new Error(`Expected ${expected}, got ${image.alt}`);
    return image.src;
  }, name);
  const alive = url => page.evaluate(value => {
    const image = new Image();
    image.src = value;
    return image.decode().then(() => true, () => false);
  }, url);
  await page.locator('#attachment-input').setInputFiles([staged('一.png'), file, staged('二.png')]);
  assert.equal(await composer.locator('.composer-image-tile').count(), 2);
  assert.equal(await composer.locator('.attachment').count(), 1);
  const tile = await pick(composer)('二.png').boundingBox();
  assert.deepEqual([tile.width, tile.height], [64, 64]);
  await pick(composer)('二.png').click();
  const second = await source(preview, '二.png');
  assert.match(second, /^blob:/);
  assert.equal(await preview.locator('.gallery-count').textContent(), '2 / 2');
  await page.keyboard.press('ArrowLeft');
  await source(preview, '一.png');
  await page.keyboard.press('Escape');
  await preview.waitFor({ state: 'detached' });
  assert.equal(await alive(second), true);
  await pick(composer)('移除附件 二.png').click();
  assert.equal(await alive(second), false);
  const first = await pick(composer)('一.png').locator('img').getAttribute('src');
  const upload = Promise.withResolvers();
  t.after(upload.resolve);
  await page.route('**/api/app/v1/attachments', async route => {
    await upload.promise;
    await route.continue();
  }, { times: 1 });
  await page.locator('#save').click();
  const saving = page.locator('#notes article[data-saving]');
  await saving.getByText('保存中…').waitFor();
  await saving.getByText('说明.txt').waitFor();
  const thumbnail = await source(saving, '一.png');
  assert.match(thumbnail, /^blob:/);
  assert.equal(await composer.locator('.composer-image-tile').count(), 0);
  await page.route('**/notes/created-1/attachments/upload-0/content', route =>
    route.fulfill({ contentType: 'image/png', body: png }));
  upload.resolve();
  await page.locator('[data-name="memos/created-1"]').waitFor();
  await saving.waitFor({ state: 'detached' });
  assert.equal(await alive(first), false);
  assert.equal(await alive(thumbnail), false);

  await menu(page, 'n02', '编辑');
  const editor = page.getByRole('dialog', { name: '编辑笔记' });
  await editor.locator('input[type=file]').setInputFiles([staged('待传.png'), file]);
  await pick(editor)('访客照片').click();
  assert.match(await source(preview, '访客照片'), /\/notes\/n02\/attachments\/pic\/content$/);
  await pick(preview)('下一张图片').click();
  const pending = await source(preview, '待传.png');
  await page.keyboard.press('Escape');
  await pick(editor)('移除附件 访客照片').click();
  assert.equal(await editor.locator('.composer-image-tile[data-removed]').count(), 1);
  await pick(editor)('恢复附件 访客照片').click();
  assert.equal(await editor.locator('.composer-image-tile[data-removed]').count(), 0);
  assert.equal(await editor.locator('.attachment').count(), 2);
  state.failUpload = name => name === '待传.png' && state.uploadCounts.get(name) === 1;
  await pick(editor)('保存').click();
  await editor.getByRole('alert').waitFor({ state: 'visible' });
  await pick(editor)('待传.png').click();
  assert.equal(await source(preview, '待传.png'), pending);
  await page.keyboard.press('Escape');
  await pick(editor)('重试原提交').click();
  await editor.waitFor({ state: 'detached' });
  assert.equal(await alive(pending), false);
  assert.equal(state.uploadCounts.get('待传.png'), 2);
  const reject = Promise.withResolvers();
  t.after(reject.resolve);
  await page.route('**/api/app/v1/attachments', async route => {
    await reject.promise;
    await route.fulfill({ status: 409, json: { error: { code: 'WRITE_CONFLICT' } } });
  }, { times: 1 });
  await page.locator('#attachment-input').setInputFiles(staged('保存失败.png'));
  await page.locator('#save').click();
  const rejectedPreview = await source(saving, '保存失败.png');
  reject.resolve();
  await page.locator('#create-failures').getByText('笔记内容存在冲突。').waitFor();
  await saving.waitFor({ state: 'detached' });
  assert.equal(await alive(rejectedPreview), false);
  const retryUpload = Promise.withResolvers();
  t.after(retryUpload.resolve);
  await page.route('**/api/app/v1/attachments', async route => {
    await retryUpload.promise;
    await route.continue();
  }, { times: 1 });
  await page.locator('#create-failures').getByRole('button', { name: '重试原提交' }).click();
  await saving.getByText('保存中…').waitFor();
  const retryPreview = await source(saving, '保存失败.png');
  assert.notEqual(retryPreview, rejectedPreview);
  await page.route('**/notes/created-2/attachments/upload-0/content', route =>
    route.fulfill({ contentType: 'image/png', body: png }));
  retryUpload.resolve();
  await page.locator('[data-name="memos/created-2"]').waitFor();
  await saving.waitFor({ state: 'detached' });
  assert.equal(await alive(retryPreview), false);
  assert.deepEqual(errors, []);
});

test('dropping onto CodeMirror and pasting an image attach files without changing the note text', async t => {
  const { page, state, url } = await fixture(t);
  await page.goto(url); await login(page);
  const input = page.locator('#content');
  await input.fill('保留这行正文');
  async function drop(field, name) {
    return field.evaluate((node, filename) => {
      const dataTransfer = new DataTransfer();
      dataTransfer.items.add(new File(['拖入文件里的正文'], filename, { type: 'text/plain' }));
      node.dispatchEvent(new DragEvent('dragenter', { bubbles: true, cancelable: true, dataTransfer }));
      const highlighted = node.closest('form').classList.contains('is-drop-target');
      const consumed = !node.dispatchEvent(new DragEvent('drop', { bubbles: true, cancelable: true, dataTransfer }));
      return { highlighted, consumed, reset: !node.closest('form').classList.contains('is-drop-target') };
    }, name);
  }
  assert.deepEqual(await drop(input.locator('.cm-line'), 'drop.txt'), { highlighted: true, consumed: true, reset: true });
  await page.locator('#draft-attachments').getByRole('button', { name: '移除附件 drop.txt' }).waitFor();
  assert.equal(await editorValue(input), '保留这行正文');
  assert.equal(await input.evaluate((node, base64) => {
    const clipboardData = new DataTransfer();
    const bytes = Uint8Array.from(atob(base64), char => char.charCodeAt(0));
    clipboardData.items.add(new File([bytes], 'clipboard.png', { type: 'image/png' }));
    return !node.dispatchEvent(new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData }));
  }, png.toString('base64')), true);
  await page.locator('#draft-attachments').getByRole('button', { name: 'clipboard.png', exact: true }).click();
  const preview = page.getByRole('dialog', { name: 'clipboard.png', exact: true });
  const blob = await preview.getByRole('img', { name: 'clipboard.png' }).evaluate(async image => {
    await image.decode();
    return image.src;
  });
  assert.match(blob, /^blob:/);
  await preview.getByRole('button', { name: '关闭', exact: true }).click();
  await preview.waitFor({ state: 'detached' });
  await page.locator('#save').click();
  await page.locator('[data-name="memos/created-1"]').waitFor();
  const created = state.requests.find(({ path, method }) => path === '/notes' && method === 'POST').body;
  assert.equal(created.content, '保留这行正文');
  assert.deepEqual(created.uploaded_attachments.map(({ token }) => state.uploads.get(token).filename), ['drop.txt', 'clipboard.png']);

  const original = state.notes.get('n00').content;
  await menu(page, 'n00', '编辑');
  const editor = page.locator('form.editor[data-name="memos/n00"]');
  const field = editor.locator(editField);
  assert.deepEqual(await drop(field.locator('.cm-line').first(), 'late.txt'), { highlighted: true, consumed: true, reset: true });
  await editor.getByRole('button', { name: '移除附件 late.txt' }).waitFor();
  assert.equal(await editor.getAttribute('aria-busy'), 'false');
  await editor.getByRole('button', { name: '取消' }).click();
  await page.getByRole('button', { name: '放弃修改' }).click();
  await editor.waitFor({ state: 'detached' });
  await menu(page, 'n00', '编辑');
  assert.equal(await editorValue(field), original);
  assert.equal(await editor.getByRole('button', { name: '移除附件 late.txt' }).count(), 0);
  assert.deepEqual(await drop(field.locator('.cm-line').first(), 'edit.txt'), { highlighted: true, consumed: true, reset: true });
  await editor.getByRole('button', { name: '移除附件 edit.txt' }).waitFor();
  await editor.locator('.save').click();
  await editor.waitFor({ state: 'detached' });
  const edited = state.requests.find(({ path, method }) => path === '/notes/n00' && method === 'PATCH').body;
  assert.equal(edited.content, original);
  assert.deepEqual(edited.uploaded_attachments.map(({ token }) => state.uploads.get(token).filename), ['edit.txt']);
});

test('the embedded Go page exposes a standalone manifest with decodable icons', async t => {
  const { page, url } = await fixture(t);
  const response = await page.goto(url);
  assert.match(response.headers()['content-security-policy'], /manifest-src 'self'/);
  const manifest = await page.locator('link[rel="manifest"]').evaluate(async node => {
    const response = await fetch(node.href);
    const data = await response.json();
    return {
      status: response.status, type: response.headers.get('content-type'), display: data.display,
      icons: await Promise.all(data.icons.map(async ({ src }) => {
        const image = new Image();
        image.src = src;
        await image.decode();
        return [image.naturalWidth, image.naturalHeight];
      })),
    };
  });
  assert.deepEqual(manifest, { status: 200, type: 'application/manifest+json; charset=utf-8',
    display: 'standalone', icons: [[192, 192], [512, 512]] });
});

test('a rejected create keeps recovery edits through session expiry and confirms discard', async t => {
  const { page, state, url } = await fixture(t);
  await page.goto(url); await login(page);
  const composer = page.locator('#content'), files = page.locator('#attachment-input');
  await files.setInputFiles({ name: 'empty.txt', mimeType: 'text/plain', buffer: Buffer.alloc(0) });
  await page.locator('#save-error').filter({ hasText: '请选择非空附件。' }).waitFor();
  assert.equal(await page.locator('#draft-attachments .attachment').count(), 0);

  const reject = async text => {
    await page.route('**/api/app/v1/notes', route =>
      route.fulfill({ status: 422, json: { error: { code: 'INVALID_ARGUMENT' } } }), { times: 1 });
    await composer.fill(text);
    await page.locator('#save').click();
    await page.locator('#create-failures').getByRole('button', { name: '取回编辑' }).waitFor();
  };
  await files.setInputFiles({ name: 'remove.txt', mimeType: 'text/plain', buffer: Buffer.from('bad') });
  await reject('第一条需要修改');
  await composer.fill('保留第二条草稿');
  const failure = page.locator('#create-failures');
  await failure.getByRole('button', { name: '取回编辑' }).click();
  const recovery = page.getByRole('dialog', { name: '编辑未发送的笔记' });
  const text = recovery.getByRole('textbox');
  assert.equal(await editorValue(text), '第一条需要修改');
  await recovery.getByRole('button', { name: '移除附件 remove.txt' }).click();
  await text.fill('第一条已修改');
  state.session = false;
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await page.locator('#login-form').waitFor({ state: 'visible' });
  await recovery.waitFor({ state: 'detached' });
  await login(page);
  await failure.getByRole('button', { name: '取回编辑' }).click();
  assert.equal(await editorValue(text), '第一条已修改');
  assert.equal(await recovery.getByRole('button', { name: '移除附件 remove.txt' }).count(), 0);
  await recovery.getByRole('button', { name: '保存', exact: true }).click();
  await page.locator('#notes').getByText('第一条已修改', { exact: true }).waitFor();
  assert.equal(state.requests.findLast(({ method, path }) => method === 'POST' && path === '/notes').body.uploaded_attachments, undefined);
  assert.equal(await editorValue(composer), '保留第二条草稿');
  assert.equal((await page.evaluate(storedComposer)).content, '保留第二条草稿');

  await files.setInputFiles({ name: 'keep.txt', mimeType: 'text/plain', buffer: Buffer.from('keep') });
  await reject('这条不再提交');
  const protectedByGuard = () => page.evaluate(() =>
    !window.dispatchEvent(new Event('beforeunload', { cancelable: true })));
  assert.equal(await protectedByGuard(), true);
  const discard = failure.getByRole('button', { name: '放弃这条' });
  const confirmation = page.getByRole('dialog', { name: '放弃未保存的修改？' });
  await discard.click();
  await confirmation.getByRole('button', { name: '继续编辑' }).click();
  assert.equal(await protectedByGuard(), true);
  await failure.getByRole('button', { name: '取回编辑' }).click();
  assert.equal(await editorValue(text), '这条不再提交');
  assert.equal(await recovery.getByRole('button', { name: '移除附件 keep.txt' }).count(), 1);
  await recovery.getByRole('button', { name: '取消', exact: true }).click();
  await discard.click();
  await confirmation.getByRole('button', { name: '放弃修改' }).click();
  assert.equal(await failure.locator('button').count(), 0);
  assert.equal(await protectedByGuard(), false);
});

test('refreshing a conflicted edit preserves its baseline and comparison across browser reload', async t => {
  const { page, state, url } = await fixture(t);
  await page.clock.install();
  await page.goto(url); await login(page);
  await page.locator('#notes [data-name="memos/n00"]').waitFor();
  const unrelated = state.notes.get('n01');
  unrelated.content = '与冲突无关的在途更新';
  unrelated.source_hash = 'in-flight-neighbor';
  const capturedSync = Promise.withResolvers(), releaseSync = Promise.withResolvers();
  await page.route('**/api/app/v1/sync/notes?*', async route => {
    const response = await route.fetch();
    capturedSync.resolve();
    await releaseSync.promise;
    await route.fulfill({ response });
  }, { times: 1 });
  await page.clock.fastForward(30_100);
  await capturedSync.promise;
  const source = state.notes.get('n00');
  const baseline = source.source_hash;
  source.content = '另一端写入的内容';
  source.source_hash = 'external-hash';
  const dialog = page.getByRole('dialog', { name: '编辑笔记' });
  const text = dialog.getByRole('textbox', { name: '编辑笔记内容' });
  try {
    await menu(page, 'n00', '编辑');
    await replaceEditorText(text, '浏览器保留的编辑');
    await dialog.getByRole('button', { name: '保存', exact: true }).click();
    await dialog.getByText('笔记已在其他入口修改，请刷新后再编辑。').waitFor();
    const submitted = state.requests.findLast(({ method }) => method === 'PATCH').body;
    assert.equal(submitted.source_hash, baseline);
    assert.equal(submitted.content, '浏览器保留的编辑');
    const received = page.waitForResponse('**/api/app/v1/sync/notes?*');
    releaseSync.resolve();
    await (await received).finished();
    assert.equal(await page.locator('#notes [data-name="memos/n01"]').getAttribute('data-source-hash'), 'v-n01');
    await dialog.getByRole('button', { name: '刷新笔记' }).click();
    await dialog.getByText('另一端写入的内容', { exact: true }).waitFor();
    assert.equal(await editorValue(text), '浏览器保留的编辑');
  } finally { releaseSync.resolve(); }
  const savedDraft = () => page.evaluate(() => {
    const key = Object.keys(localStorage).find(key => key.endsWith('memos%2Fn00'));
    return JSON.parse(localStorage.getItem(key));
  });
  assert.deepEqual(await savedDraft(), { content: '浏览器保留的编辑', baselineSourceHash: baseline });
  page.once('dialog', pending => pending.accept());
  await page.reload();
  await page.locator('[data-name="memos/n00"]').filter({ hasText: source.content }).waitFor();
  await menu(page, 'n00', '编辑');
  await dialog.getByText('另一端写入的内容', { exact: true }).waitFor();
  assert.equal(await editorValue(text), '浏览器保留的编辑');
  await text.press('Control+Enter');
  assert.equal(state.requests.filter(({ method }) => method === 'PATCH').length, 1);
  assert.equal(source.content, '另一端写入的内容');
  assert.equal(await editorValue(text), '浏览器保留的编辑');
  await replaceEditorText(text, '浏览器保留的编辑与另一端内容');
  assert.equal((await savedDraft()).baselineSourceHash, baseline);
  let releaseMerge, captureMerge;
  const mergeRelease = new Promise(resolve => { releaseMerge = resolve; });
  const mergeSent = new Promise(resolve => { captureMerge = resolve; });
  t.after(releaseMerge);
  await page.route('**/api/app/v1/notes/n00', async route => {
    captureMerge(); await mergeRelease; await route.continue();
  }, { times: 1 });
  const merge = dialog.getByRole('button', { name: '合并并保存', exact: true });
  await merge.click();
  await mergeSent;
  assert.equal(await merge.isDisabled(), true);
  assert.equal(await dialog.getByRole('button', { name: '重试原提交', exact: true }).count(), 0);
  releaseMerge();
  await page.locator('#notes [data-name="memos/n00"]').filter({ hasText: '浏览器保留的编辑与另一端内容' }).waitFor();
  assert.equal(state.requests.filter(({ method }) => method === 'PATCH').length, 2);
  const merged = state.requests.findLast(({ method }) => method === 'PATCH').body;
  assert.equal(merged.source_hash, 'external-hash');
  assert.equal(merged.content, '浏览器保留的编辑与另一端内容');
});

test('a conflicting write stays visible during another write and after its success', async t => {
  const { page, url } = await fixture(t);
  await page.goto(url); await login(page);
  const editor = page.locator('form.editor[data-name="memos/n00"]');
  const gate = Promise.withResolvers();
  t.after(() => gate.resolve());
  await page.route('**/api/app/v1/notes', async route => {
    if (route.request().method() === 'POST') await gate.promise;
    await route.continue();
  });
  const endpoint = '**/api/app/v1/notes/n00';
  const conflict = route => route.fulfill({ status: 409, json: { error: { code: 'WRITE_CONFLICT' } } });
  await page.route(endpoint, conflict);
  const create = page.waitForRequest(request => request.url().endsWith('/notes') && request.method() === 'POST');
  await page.locator('#content').fill('另一条写入');
  await page.locator('#save').click();
  await create;
  await menu(page, 'n00', '编辑');
  await replaceEditorText(editor.locator(editField), '相同笔记重试');
  await editor.locator(editField).press('Control+Enter');
  const warning = page.locator('#sync-status[data-sync="conflict"]');
  await warning.waitFor();
  gate.resolve();
  await page.locator('[data-name="memos/created-1"]').waitFor();
  assert.equal(await warning.isVisible(), true);
  await page.unroute(endpoint, conflict);
  await editor.locator('button.save').click();
  await page.locator('article[data-name="memos/n00"]').filter({ hasText: '相同笔记重试' }).waitFor();
  assert.equal(await page.locator('#sync-status').isHidden(), true);
});

test('search composition, menu keyboard, route focus and refresh protection preserve input', async t => {
  const { page, state, url, errors } = await fixture(t);
  await page.goto(url); await login(page);
  const query = await openSearch(page);
  await query.focus();
  await query.evaluate(node => {
    node.dispatchEvent(new CompositionEvent('compositionstart', { bubbles: true }));
    node.value = '组词中的文字';
    node.dispatchEvent(new InputEvent('input', { bubbles: true, isComposing: true }));
    node.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', isComposing: true, keyCode: 229, bubbles: true }));
  });
  await page.waitForTimeout(300);
  assert.equal(new URL(page.url()).search, '');
  await query.evaluate(node => { node.value = '笔记'; node.dispatchEvent(new CompositionEvent('compositionend', { bubbles: true })); });
  await page.waitForURL(value => value.searchParams.get('query') === '笔记');
  assert.ok(await query.evaluate(node => node === document.activeElement));
  await query.fill(''); await query.press('Enter');
  await page.waitForURL(value => !value.search);
  await page.locator('#notes[aria-busy="false"]').waitFor();
  const more = page.locator('[data-name="memos/n00"] .more');
  await more.focus(); await page.keyboard.press('ArrowDown');
  await page.locator('[data-name="memos/n00"] .more[aria-expanded="true"]').waitFor();
  await page.getByRole('menuitem', { name: '编辑', exact: true }).waitFor();
  assert.equal(await page.evaluate(() => document.activeElement.textContent), '编辑');
  await page.keyboard.press('End');
  assert.equal(await page.evaluate(() => document.activeElement.textContent), '删除');
  await page.keyboard.press('Home');
  await page.keyboard.press('ArrowDown');
  assert.equal(await page.evaluate(() => document.activeElement.textContent), '珍藏');
  await page.keyboard.press('ArrowDown');
  assert.equal(await page.evaluate(() => document.activeElement.textContent), '打开笔记');
  await page.keyboard.press('Escape');
  assert.ok(await more.evaluate(node => node === document.activeElement));
  const link = page.locator('[data-name="memos/n00"] .dlink');
  await link.focus(); await page.keyboard.press('Enter');
  await page.locator('article.note').waitFor();
  assert.equal(await page.evaluate(() => document.activeElement.id), 'main');
  await page.locator('#back').click();
  await page.waitForFunction(() => document.activeElement.matches('.dlink'));
  await page.locator('#content').fill('刷新保护正文');
  const rejected = page.waitForEvent('dialog').then(dialog => { assert.equal(dialog.type(), 'beforeunload'); return dialog.dismiss(); });
  const reload = page.reload({ timeout: 1500 }).catch(() => {});
  await rejected; await reload;
  assert.equal(await editorValue(page.locator('#content')), '刷新保护正文');
  await page.locator('#account-settings').click();
  await page.locator('#settings-tab-account').click();
  await page.locator('#logout').click();
  await page.getByRole('button', { name: '继续编辑', exact: true }).click();
  assert.equal(state.session, true);
  assert.equal(await editorValue(page.locator('#content')), '刷新保护正文');
  assert.deepEqual(await page.evaluate(() => Object.keys(localStorage)
    .map(key => key.split(':')[0]).sort()), ['moerise.composer-draft.v1', 'moerise.draft', 'moerise.privacy.v1']);
  assert.equal((await page.evaluate(storedComposer)).content, '刷新保护正文');
  assert.equal(await page.evaluate(() => sessionStorage.length), 0);
  assert.deepEqual(errors, []);
});

for (const mode of ['no-popover', 'no-anchor']) test(`menu fallback follows scrolling and viewport changes with ${mode}`, async t => {
  const { page, url } = await fixture(t);
  await page.addInitScript(mode => {
    if (mode === 'no-popover') delete HTMLElement.prototype.popover;
    else {
      const supports = CSS.supports.bind(CSS);
      CSS.supports = (...args) => String(args[0]).includes('position-area') ? false : supports(...args);
    }
    delete HTMLElement.prototype.focusGroup;
  }, mode);
  await page.goto(url); await login(page);
  const more = page.locator('[data-name="memos/n00"] .more');
  await more.waitFor();
  if (mode === 'no-anchor') await page.locator('.menu').evaluateAll(nodes => {
    for (const menu of nodes) { menu.style.setProperty('position-area', 'none'); menu.style.positionAnchor = 'auto'; }
  });
  await more.focus(); await page.keyboard.press('ArrowDown');
  const edit = page.getByRole('menuitem', { name: '编辑', exact: true });
  await edit.and(page.locator(':focus')).waitFor();
  assert.equal(await edit.evaluate(node => node === document.activeElement), true);
  const anchor = await more.boundingBox(), menu = await page.locator('.menu').filter({ has: edit }).boundingBox();
  assert.ok(Math.abs(menu.y - anchor.y - anchor.height - 4) < 2);
  assert.ok(menu.x >= 8 && menu.x + menu.width <= 1360 - 8);
  await page.keyboard.press('End');
  assert.equal(await page.evaluate(() => document.activeElement.textContent), '删除');
  await page.keyboard.press('Escape');
  assert.equal(await more.evaluate(node => node === document.activeElement), true);

  await more.click(); await edit.waitFor();
  await page.evaluate(() => scrollBy(0, 80));
  await page.waitForFunction(() => {
    const trigger = document.querySelector('[data-name="memos/n00"] .more').getBoundingClientRect();
    const menu = document.querySelector('[data-name="memos/n00"] .menu').getBoundingClientRect();
    return Math.abs(menu.top - trigger.bottom - 4) < 2;
  });
  await page.setViewportSize({ width: 800, height: 700 });
  await page.waitForFunction(() => {
    const menu = document.querySelector('[data-name="memos/n00"] .menu').getBoundingClientRect();
    return menu.left >= 8 && menu.right <= innerWidth - 8 && menu.top >= 8 && menu.bottom <= innerHeight - 8;
  });
  await page.evaluate(() => scrollBy(0, 500));
  await edit.waitFor({ state: 'hidden' });
  assert.equal(await more.getAttribute('aria-expanded'), 'false');
});

test('browser timeline management, attachment retries, history, conflicts and private cleanup', { timeout: 120_000 }, async t => {
  const { page, context, state, errors, url } = await fixture(t);
  await page.goto(`${url}/notes/n02?from=${encodeURIComponent('/?tag=想法')}`);
  await login(page);
  await page.locator('article.note').waitFor();
  assert.equal(new URL(page.url()).pathname, '/notes/n02');
  assert.equal(await page.locator('article.note img').count(), 1);
  assert.equal(await page.locator('.attachment-list img').count(), 0);
  assert.equal(await page.locator('a[download="document.pdf"]').count(), 1);
  const nativeLink = page.locator('.note-content a', { hasText: '资料' });
  assert.equal(await nativeLink.getAttribute('href'), '/api/app/v1/notes/n02/attachments/doc/content');
  assert.equal(await page.locator('.note-content img').getAttribute('src'), '/api/app/v1/notes/n02/attachments/pic/content');
  const downloaded = page.waitForEvent('download');
  await nativeLink.click();
  assert.equal((await downloaded).url(), `${url}/api/app/v1/notes/n02/attachments/doc/content`);
  await page.reload();
  await page.locator('article.note').waitFor();
  await page.locator('#back').click();
  await page.waitForURL('**/?tag=*');
  await page.locator('[data-name="memos/n00"]').waitFor();
  await screenshot(page, 'desktop.png');
  await page.locator('#tags button', { hasText: '灵感' }).waitFor();
  await page.evaluate(() => {
    const search = document.getElementById('q');
    search.value = '笔记';
    search.dispatchEvent(new Event('input', { bubbles: true }));
    [...document.querySelectorAll('#tags button')].find(button => button.textContent.includes('灵感')).click();
  });
  await page.waitForFunction(() => new URL(location.href).searchParams.getAll('tag').length === 2);
  await page.locator('#calendar button[aria-label^="2026-10-29"]').click();
  await page.waitForFunction(() => new URL(location.href).searchParams.get('date') === '2026-10-29');
  await page.locator('[data-name="memos/n00"]').waitFor();
  const combined = new URL(page.url()).searchParams;
  assert.deepEqual(combined.getAll('tag'), ['想法', '灵感']);
  assert.equal(combined.get('query'), '笔记');
  assert.equal(combined.get('date'), '2026-10-29');
  await page.locator('#load-more').scrollIntoViewIfNeeded();
  await page.locator('[data-name="memos/n46"]').waitFor();
  await page.locator('[data-name="memos/n40"] .dlink').click();
  await page.locator('article.note').waitFor();
  await page.locator('#back').click();
  await page.locator('[data-name="memos/n46"]').waitFor();
  await page.waitForFunction(() => window.scrollY > 100);
  await page.goForward();
  await page.locator('article.note').waitFor();
  await page.reload();
  await page.locator('article.note').waitFor();
  await page.locator('#back').click();
  await page.locator('[data-name="memos/n46"]').waitFor();
  await page.waitForFunction(() => window.scrollY > 100);
  await page.locator('a[href="/review"]').click();
  await page.locator('.review-positions').waitFor();
  await openSearch(page);
  await page.locator('#q').fill('笔记 4');
  await page.locator('#q').press('Enter');
  await page.waitForFunction(() => location.pathname === '/' && new URL(location.href).searchParams.get('query') === '笔记 4');
  await page.locator('[data-name="memos/n40"]').waitFor();
  await page.locator('#q').fill('');
  await page.locator('#q').press('Enter');
  await page.getByRole('button', { name: '清除全部', exact: true }).click();
  await page.locator('[data-name="memos/n00"]').waitFor();
  await menu(page, 'n00', '编辑');
  const editor = page.locator('form.editor');
  const raw = '  **保留 Markdown**\n#原生标签 #第二标签\n<script>globalThis.pwned = true</script>\n[危险](javascript:alert(1))';
  await replaceEditorText(editor.locator(editField), raw);
  await editor.locator(editField).press('ControlOrMeta+a');
  await editor.locator(editField).press('Escape');
  await page.getByRole('button', { name: '放弃修改' }).click();
  await editor.waitFor({ state: 'detached' });
  await page.locator('[data-name="memos/n00"] .note-content').waitFor();
  assert.equal(state.notes.get('n00').content.includes('保留 Markdown'), false);
  await menu(page, 'n00', '编辑');
  await replaceEditorText(editor.locator(editField), raw);
  state.csrfRejected = true;
  await editor.locator(editField).press('Control+Enter');
  await page.locator('[data-name="memos/n00"] strong').waitFor();
  assert.equal(state.notes.get('n00').content, raw);
  assert.equal(await page.evaluate(() => globalThis.pwned), undefined);
  assert.equal(await page.locator('[data-name="memos/n00"] a[href^="javascript:"]').count(), 0);
  await menu(page, 'n00', '编辑');
  await replaceEditorText(editor.locator(editField), '覆盖之前');
  state.conflict = true;
  await editor.locator(editField).press('Control+Enter');
  await editor.getByText('笔记已在其他入口修改，请刷新后再编辑。').waitFor();
  await editor.getByRole('button', { name: '刷新笔记' }).click();
  await editor.getByText('查看服务端正文').waitFor();
  assert.equal(await editorValue(editor.locator(editField)), '覆盖之前');
  await editor.getByRole('button', { name: '取消', exact: true }).click();
  await page.getByRole('button', { name: '放弃修改' }).click();
  await page.locator('[data-name="memos/n00"] .note-content', { hasText: '外部修改' }).waitFor();
  await menu(page, 'n00', '归档');
  await page.locator('[data-name="memos/n00"]').waitFor({ state: 'detached' });
  await page.locator('a[href="/archived"]').click();
  await page.locator('[data-name="memos/n00"]').waitFor();
  await page.getByText('笔记已归档。', { exact: true }).waitFor();
  await menu(page, 'n00', '恢复');
  await page.locator('[data-name="memos/n00"]').waitFor({ state: 'detached' });
  await page.locator('a[href="/"]').click();
  await page.locator('[data-name="memos/n00"]').waitFor();
  await page.locator('#attachment-input').setInputFiles({ name: 'only.txt', mimeType: 'text/plain', buffer: Buffer.from('附件原字节') });
  state.unknownCreate = true;
  await page.locator('#save').click();
  const retryCreate = page.locator('#create-failures').getByRole('button', { name: '重试原提交' });
  await retryCreate.waitFor();
  assert.equal(await page.locator('#content').getAttribute('contenteditable'), 'true');
  await retryCreate.click();
  await page.locator('[data-name="memos/created-1"]').waitFor();
  const writes = state.requests.filter(item => item.path === '/notes' && item.method === 'POST');
  assert.equal(writes.length, 2);
  assert.equal(writes[0].headers['idempotency-key'], writes[1].headers['idempotency-key']);
  assert.deepEqual(writes[0].body, writes[1].body);
  assert.equal(writes[0].body.content, '');
  assert.equal(state.uploads.get(writes[0].body.uploaded_attachments[0].token).contents.toString(), '附件原字节');
  assert.equal(state.created, 1);
  await menu(page, 'created-1', '编辑');
  await editor.locator('input[type="file"]').setInputFiles({ name: 'replace.txt', mimeType: 'text/plain', buffer: Buffer.from('new bytes') });
  await editor.getByRole('button', { name: '移除附件 only.txt' }).click();
  state.unknownPatch = true;
  await editor.locator(editField).press('Control+Enter');
  await editor.getByText('保存结果尚未确认。').waitFor();
  await editor.getByRole('button', { name: '取消', exact: true }).click();
  await page.getByRole('button', { name: '放弃修改' }).click();
  await page.locator('[data-name="memos/created-1"]').getByRole('button', { name: '重试原提交' }).click();
  await page.locator('a[download="replace.txt"]').waitFor();
  assert.equal(state.notes.get('created-1').content, '');
  const patch = state.requests.filter(item => item.path === '/notes/created-1' && item.method === 'PATCH').at(-1);
  assert.deepEqual(patch.body.remove_attachments, ['attachments/upload-0']);
  const patches = state.requests.filter(item => item.path === '/notes/created-1' && item.method === 'PATCH');
  assert.equal(patches.length, 2);
  assert.deepEqual(patches[0].body, patches[1].body);
  assert.equal(patches[0].headers['idempotency-key'], patches[1].headers['idempotency-key']);
  await menu(page, 'created-1', '删除');
  assert.equal(state.notes.has('created-1'), true);
  const deleted = page.waitForResponse(response => response.request().method() === 'DELETE' && response.url().endsWith('/notes/created-1'));
  await page.locator('[data-name="memos/created-1"] .cfm .danger').click();
  await page.locator('[data-name="memos/created-1"]').waitFor({ state: 'detached' });
  assert.equal((await deleted).status(), 204);
  assert.equal(state.notes.has('created-1'), false);
  await page.setViewportSize({ width: 390, height: 844 });
  await page.evaluate(() => scrollTo(0, 0));
  await screenshot(page, 'mobile.png');
  await page.locator('#navigation-toggle').click();
  await page.locator('#calendar').waitFor({ state: 'visible' });
  assert.equal(await page.evaluate(() => document.documentElement.scrollWidth > innerWidth), false);
  await page.locator('#navigation-close').click();
  await page.locator('#content').fill('退出应清理的草稿');
  await page.locator('#attachment-input').setInputFiles({ name: 'private.txt', mimeType: 'text/plain', buffer: Buffer.from('private') });
  await page.locator('#navigation-toggle').click();
  await page.locator('#account-settings').click();
  await page.locator('#settings-tab-account').click();
  await page.locator('#logout').click();
  await page.getByRole('button', { name: '放弃修改', exact: true }).click();
  await page.locator('#login-form').waitFor({ state: 'visible' });
  assert.equal(await page.locator('#notes').textContent(), '');
  assert.equal(await editorValue(page.locator('#content')), '');
  assert.equal(await page.locator('#draft-attachments').textContent(), '');
  await login(page);
  await page.locator('#navigation-toggle').click();
  await page.locator('nav a[href="/"]').click();
  await page.locator('[data-name="memos/n00"]').waitFor();
  assert.equal(await page.locator('#draft-attachments').textContent(), '');
  assert.deepEqual(await page.evaluate(() => [...Object.keys(localStorage), ...Object.keys(sessionStorage)]), ['moerise.privacy.v1']);
  assert.deepEqual(errors, []);
  await context.close();
});

test('late list and upload responses cannot restore private data or overwrite a newer route', { timeout: 60_000 }, async t => {
  const { page, state, errors, url } = await fixture(t);
  await page.goto(url);
  await login(page);
  await page.locator('[data-name="memos/n00"]').waitFor();
  let release;
  const delayed = new Promise(resolve => { release = resolve; });
  let captured;
  const hasRequest = new Promise(resolve => { captured = resolve; });
  await page.route('**/api/app/v1/search', async route => {
    captured();
    await delayed;
    await route.fulfill({ json: { notes: [state.notes.get('n00')], next_page_token: '',
      mode: 'semantic', semantic: { used: true, reason: '' } } }).catch(() => {});
  });
  await (await openSearch(page)).fill('slow');
  await searchMode(page, 'semantic').click();
  await hasRequest;
  await page.locator('a[href="/archived"]').click();
  await page.locator('[data-name="memos/old"]').waitFor();
  release();
  await page.waitForFunction(() => document.querySelector('#notes')?.getAttribute('aria-busy') === 'false');
  assert.equal(await page.locator('[data-name="memos/n00"]').count(), 0);
  await page.locator('a[href="/"]').click();
  await page.locator('[data-name="memos/n00"]').waitFor();
  let finishUpload, uploaded;
  const holdUpload = new Promise(resolve => { finishUpload = resolve; });
  const uploadStarted = new Promise(resolve => { uploaded = resolve; });
  t.after(finishUpload);
  await page.route('**/api/app/v1/attachments', async route => {
    uploaded(); await holdUpload;
    await route.fulfill({ status: 201, json: { token: 'late-private' } }).catch(() => {});
  });
  await page.locator('#attachment-input').setInputFiles({ name: 'late.txt', mimeType: 'text/plain', buffer: Buffer.from('private late bytes') });
  await page.locator('#save').click();
  await uploadStarted;
  await page.locator('#account-settings').click();
  await page.locator('#settings-tab-account').click();
  await page.locator('#logout').click();
  await page.getByRole('button', { name: '放弃修改', exact: true }).click();
  await page.locator('#login-form').waitFor({ state: 'visible' });
  finishUpload();
  await login(page);
  await page.locator('nav a[href="/"]').click();
  await page.locator('[data-name="memos/n00"]').waitFor();
  assert.equal(await page.locator('#draft-attachments').textContent(), '');
  assert.equal(await editorValue(page.locator('#content')), '');
  assert.deepEqual(errors, []);
});

test('session renewal restores unsaved drafts and replays ambiguous creates and edits with the original body and key', { timeout: 60_000 }, async t => {
  const { page, state, errors, url } = await fixture(t);
  await page.goto(url); await login(page);
  await page.locator('[data-name="memos/n00"]').waitFor();
  await page.locator('#content').fill('创建草稿原文');
  await page.locator('#attachment-input').setInputFiles({ name: 'draft.txt', mimeType: 'text/plain', buffer: Buffer.from('draft bytes') });
  await menu(page, 'n00', '编辑');
  const editor = page.locator('[data-name="memos/n00"].editor'), text = editor.locator(editField);
  await replaceEditorText(text, '编辑草稿原文');
  await editor.locator('input[type="file"]').setInputFiles({ name: 'edit.txt', mimeType: 'text/plain', buffer: Buffer.from('edit bytes') });
  async function expireViaSync() {
    await page.route('**/api/app/v1/sync/notes?*', route => { state.session = false; return route.continue(); }, { times: 1 });
    await page.evaluate(() => window.dispatchEvent(new Event('focus')));
    await page.locator('#login-form').waitFor({ state: 'visible' });
    assert.equal(await page.locator('#notes').textContent(), '');
    assert.equal(await editorValue(page.locator('#content')), '');
    await login(page); await editor.waitFor();
  }
  await expireViaSync();
  assert.equal(await editorValue(page.locator('#content')), '创建草稿原文');
  assert.match(await page.locator('#draft-attachments').textContent(), /draft.txt/);
  assert.equal(await editorValue(text), '编辑草稿原文');
  assert.equal(await text.getAttribute('aria-readonly'), 'false');
  assert.match(await editor.textContent(), /edit.txt/);

  state.unknownCreate = true;
  await page.locator('#composer').evaluate(node => node.requestSubmit());
  const retryCreate = page.locator('#create-failures').getByRole('button', { name: '重试原提交', includeHidden: true });
  await page.locator('#create-failures button').waitFor({ state: 'attached' });
  await expireViaSync();
  assert.equal(await page.locator('#content').getAttribute('aria-readonly'), 'false');
  const createRetry = page.waitForResponse(response => response.url().endsWith('/notes') && response.ok());
  await retryCreate.evaluate(node => node.click());
  await createRetry;
  await page.locator('#composer-editor.is-empty').waitFor({ state: 'attached' });
  const creates = state.requests.filter(item => item.path === '/notes' && item.method === 'POST');
  assert.equal(creates.length, 2); assert.equal(state.created, 1);
  assert.equal(creates[0].headers['idempotency-key'], creates[1].headers['idempotency-key']);
  assert.deepEqual(creates[0].body, creates[1].body);
  assert.equal(state.uploads.get(creates[1].body.uploaded_attachments[0].token).contents.toString(), 'draft bytes');

  state.unknownPatch = true;
  await text.press('Control+Enter'); await editor.getByText('保存结果尚未确认。').waitFor();
  await expireViaSync();
  assert.equal(await text.getAttribute('aria-readonly'), 'true');
  assert.equal(await editorValue(text), '编辑草稿原文');
  await text.press('Control+Enter');
  await page.waitForFunction(() => !document.querySelector('form.editor'));
  const patches = state.requests.filter(item => item.path === '/notes/n00' && item.method === 'PATCH');
  assert.equal(patches.length, 2);
  assert.equal(patches[0].headers['idempotency-key'], patches[1].headers['idempotency-key']);
  assert.deepEqual(patches[0].body, patches[1].body);
  assert.equal(state.uploads.get(patches[1].body.uploaded_attachments[0].token).contents.toString(), 'edit bytes');
  assert.equal(state.notes.get('n00').attachments.length, 1);
  assert.deepEqual(errors, []);
});

test('a sync 401 interrupts an in-flight edit without losing its retry or leaving it busy', { timeout: 60_000 }, async t => {
  const { page, state, errors, url } = await fixture(t);
  await page.goto(url); await login(page);
  await page.locator('[data-name="memos/n00"]').waitFor();
  let release, captured;
  const delayed = new Promise(resolve => { release = resolve; }), submitted = new Promise(resolve => { captured = resolve; });
  t.after(release);
  await page.route('**/api/app/v1/notes/n00', async route => {
    if (route.request().method() !== 'PATCH') { await route.continue(); return; }
    const response = await route.fetch();
    captured(); await delayed;
    await route.fulfill({ response }).catch(() => {});
  });
  await menu(page, 'n00', '编辑');
  const editor = page.locator('form.editor');
  await replaceEditorText(editor.locator(editField), '来源已保存但响应尚未到达');
  await editor.locator(editField).press('Control+Enter'); await submitted;
  assert.equal(await editor.getByRole('button', { name: '保存', exact: true }).isDisabled(), true);
  assert.equal(await editor.getByRole('button', { name: '重试原提交', exact: true }).count(), 0);
  await page.route('**/api/app/v1/sync/notes?*', async route => {
    state.session = false;
    await route.continue();
  }, { times: 1 });
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await page.locator('#login-form').waitFor({ state: 'visible' });
  release(); await page.unroute('**/api/app/v1/notes/n00');
  await login(page); await editor.waitFor();
  assert.equal(await editor.getByRole('button', { name: '重试原提交' }).isEnabled(), true);
  await editor.locator(editField).press('Control+Enter');
  await page.locator('[data-name="memos/n00"] .note-content', { hasText: '来源已保存但响应尚未到达' }).waitFor();
  const patches = state.requests.filter(item => item.path === '/notes/n00' && item.method === 'PATCH');
  assert.equal(patches.length, 2);
  assert.equal(patches[0].headers['idempotency-key'], patches[1].headers['idempotency-key']);
  assert.deepEqual(patches[0].body, patches[1].body);
  assert.deepEqual(errors, []);
});

test('leaving an in-flight edit preserves refreshed content and protects the original submission until confirmation', async t => {
  const { page, state, errors, url } = await fixture(t);
  await page.clock.install();
  await page.goto(url); await login(page);
  const card = page.locator('[data-name="memos/n00"]');
  await card.locator('.note-colophon .dlink').click();
  const endpoint = '**/api/app/v1/notes/n00';
  const captured = Promise.withResolvers(), release = Promise.withResolvers();
  const retryCaptured = Promise.withResolvers(), releaseRetry = Promise.withResolvers();
  t.after(() => { release.resolve(); releaseRetry.resolve(); });
  let writes = 0;
  await page.route(endpoint, async route => {
    if (route.request().method() !== 'PATCH') { await route.continue(); return; }
    const first = ++writes === 1;
    const response = await route.fetch();
    (first ? captured : retryCaptured).resolve();
    await (first ? release : releaseRetry).promise;
    await route.fulfill({ response }).catch(() => {});
  });
  await card.getByRole('button', { name: '编辑', exact: true }).click();
  const editor = page.locator('form.editor');
  await replaceEditorText(editor.locator(editField), '返回后重试原稿');
  await editor.locator(editField).press('Control+Enter');
  await captured.promise;
  await page.evaluate(() => history.back());
  await page.getByRole('button', { name: '放弃修改' }).click();
  await page.waitForURL(`${url}/`);
  await editor.waitFor({ state: 'detached' });
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  const savedContent = card.locator('.note-content', { hasText: '返回后重试原稿' });
  await savedContent.waitFor();
  const refreshedCard = await card.elementHandle();
  await page.clock.fastForward(65_001);
  await card.getByText('请求超时，保存结果可能尚未确认。').waitFor();
  assert.ok(await refreshedCard.evaluate(node => node.isConnected));
  assert.equal(await savedContent.innerText(), '返回后重试原稿');
  release.resolve();
  await card.getByRole('button', { name: '重试原提交' }).click();
  await retryCaptured.promise;
  assert.ok(await refreshedCard.evaluate(node => node.isConnected));
  const rejected = page.waitForEvent('dialog', { timeout: 5_000 }).then(dialog => {
    assert.equal(dialog.type(), 'beforeunload');
    return dialog.dismiss();
  });
  await Promise.all([rejected, page.reload({ timeout: 5_000 }).catch(() => {})]);
  assert.ok(await refreshedCard.evaluate(node => node.isConnected));
  releaseRetry.resolve();
  await page.locator('#sync-status').waitFor({ state: 'hidden' });
  const patches = state.requests.filter(item => item.path === '/notes/n00' && item.method === 'PATCH');
  assert.equal(patches.length, 2);
  assert.equal(patches[0].headers['idempotency-key'], patches[1].headers['idempotency-key']);
  assert.deepEqual(patches[0].body, patches[1].body);
  assert.ok((await page.reload({ timeout: 5_000 })).ok());
  assert.deepEqual(errors, []);
});

test('refreshing an unconfirmed edit preserves its submission and uploads each attachment once', async t => {
  const { page, state, errors, url } = await fixture(t);
  await page.goto(url); await login(page);
  await menu(page, 'n00', '编辑');
  const editor = page.locator('form.editor');
  const text = editor.locator(editField);
  state.unknownPatch = true;
  await replaceEditorText(text, '待确认的正文');
  await editor.locator('input[type="file"]').setInputFiles({ name: 'once.txt', mimeType: 'text/plain', buffer: Buffer.from('once') });
  await editor.getByRole('button', { name: '移除附件 once.txt' }).waitFor();
  await text.press('Control+Enter');
  await editor.getByText('保存结果尚未确认。').waitFor();
  const card = page.locator('[data-name="memos/n00"]');
  await editor.getByRole('button', { name: '刷新笔记' }).click();
  await card.locator('.note-content', { hasText: '待确认的正文' }).waitFor({ state: 'attached' });
  assert.equal(await text.getAttribute('aria-readonly'), 'true');
  assert.equal(await editor.getByRole('button', { name: '重试原提交' }).isEnabled(), true);
  await editor.getByRole('button', { name: '取消', exact: true }).click();
  await page.getByRole('button', { name: '放弃修改' }).click();
  await editor.waitFor({ state: 'detached' });
  const refreshing = page.waitForResponse('**/api/app/v1/sync/notes?*');
  await card.getByRole('button', { name: '刷新笔记' }).click();
  await (await refreshing).finished();
  await card.getByRole('button', { name: '重试原提交' }).click();
  await card.locator('.note-error').waitFor({ state: 'detached' });
  assert.deepEqual(state.notes.get('n00').attachments.map(file => file.filename), ['once.txt']);
  const [first, retry] = state.requests.filter(({ method, path }) => method === 'PATCH' && path === '/notes/n00');
  assert.deepEqual(retry.body, first.body);
  assert.equal(retry.headers['idempotency-key'], first.headers['idempotency-key']);
  assert.ok((await page.reload({ timeout: 5_000 })).ok());
  assert.deepEqual(errors, []);
});

test('automatic pagination preserves the connected editor, focus and selection across equal-time resource names', { timeout: 60_000 }, async t => {
  const { page, state, errors, url } = await fixture(t);
  const ids = [...Array.from({ length: 19 }, (_, i) => `z${i}`), 'a', 'Z'];
  for (const id of ids) state.notes.set(id, {
    ...state.notes.get('n00'), name: `memos/${id}`, source_hash: `v-${id}`, create_time: '2026-10-30T00:00:00Z',
  });
  await page.goto(url); await login(page);
  await page.locator('[data-name="memos/a"]').waitFor();
  await menu(page, 'a', '编辑');
  const text = page.locator(`form.editor ${editField}`);
  await replaceEditorText(text, '分页时连续输入');
  await text.press('Home');
  await text.press('ArrowRight');
  await text.press('ArrowRight');
  for (let count = 0; count < 3; count++) await text.press('Shift+ArrowRight');
  await page.evaluate(() => {
    globalThis.activeEditor = document.querySelector('form.editor');
    globalThis.editorRemoved = false;
    new MutationObserver(records => {
      if (records.some(record => [...record.removedNodes].includes(globalThis.activeEditor))) globalThis.editorRemoved = true;
    }).observe(document.getElementById('notes'), { childList: true });
  });
  await page.locator('#load-more').evaluate(node => node.click());
  await page.locator('[data-name="memos/Z"]').waitFor();
  assert.deepEqual(await page.evaluate(() => ({
    connected: globalThis.activeEditor.isConnected,
    same: globalThis.activeEditor === document.querySelector('form.editor'),
    removed: globalThis.editorRemoved,
    focused: document.activeElement === globalThis.activeEditor.querySelector('.cm-content'),
    selection: getSelection().toString(),
  })), { connected: true, same: true, removed: false, focused: true, selection: '时连续' });
  assert.deepEqual(await page.locator('#notes > [data-name]').evaluateAll(nodes => nodes.slice(0, 21).map(node => node.dataset.name)),
    ids.sort((a, b) => a < b ? 1 : a > b ? -1 : 0).map(id => `memos/${id}`));
  await text.press('End'); await text.press('Control+Enter');
  await page.locator('[data-name="memos/a"] .note-content', { hasText: '分页时连续输入' }).waitFor();
  assert.deepEqual(errors, []);
});

test('a hydrated replica serves pages, tags, months, archives and detail offline with zero business GETs', async t => {
  const { page, state, errors, url } = await fixture(t);
  state.notes.get('n46').create_time = '2025-12-31T12:00:00Z';
  await page.goto(url);
  await page.evaluate(() => window.addEventListener('moerisesync', () => { document.body.dataset.synced = 'true'; }, { once: true }));
  await login(page);
  await page.locator('body[data-synced="true"]').waitFor();
  await page.context().setOffline(true);
  await page.locator('#offline-session').waitFor();
  const reads = [];
  page.on('request', request => {
    if (request.method() === 'GET' && /\/api\/app\/v1\/(?:sync\/notes|tags|calendar|notes(?:\/[^/]+)?)$/.test(new URL(request.url()).pathname)) {
      reads.push(request.url());
    }
  });
  await page.locator('#load-more').scrollIntoViewIfNeeded();
  await page.locator('[data-name="memos/n35"]').waitFor();
  await page.locator('[data-name="memos/n35"] .dlink').click();
  await page.locator('article.note[data-name="memos/n35"]').waitFor();
  await page.locator('#back').click();
  await page.locator('[data-name="memos/n35"]').waitFor();
  await page.locator('#month-next').click();
  await page.locator('#calendar [data-date="2026-11-01"]:enabled').waitFor();
  assert.ok(await page.locator('#calendar-today').isVisible());
  const navTop = async () => (await page.locator('nav.sidebar-nav').boundingBox()).y;
  const initialTop = await navTop();
  const initialURL = page.url();
  await page.locator('#calendar-title').click();
  assert.equal(await page.locator('#calendar-title').textContent(), '2026年');
  const hotMonth = page.locator('#calendar [data-month="2026-10"].h2');
  await hotMonth.waitFor();
  assert.ok(Math.abs(await navTop() - initialTop) <= 1);
  assert.deepEqual(await hotMonth.locator('.ym-chip').evaluate(node => [node.offsetWidth, node.offsetHeight]), [48, 28]);
  await page.locator('#calendar-title').click();
  assert.equal(await page.locator('#calendar-title').textContent(), '2016–2027');
  const currentYear = page.locator('#calendar [data-year="2026"].sel');
  assert.equal(await currentYear.getAttribute('aria-label'), '2026，46 条笔记');
  assert.equal(await page.locator('#calendar [data-year="2025"].h1').getAttribute('aria-label'), '2025，1 条笔记');
  assert.ok(Math.abs(await navTop() - initialTop) <= 1);
  await page.locator('#calendar [data-year="2025"].h1').click();
  assert.equal(await page.locator('#calendar-title').textContent(), '2025年');
  await page.locator('#calendar [data-month="2025-12"].h1').click();
  assert.equal(await page.locator('#calendar-title').textContent(), '2025年12月');
  await page.locator('#calendar-title').click();
  await page.locator('#calendar-title').click();
  await page.locator('#calendar [data-year="2026"].h2.today').waitFor();
  await page.locator('#month-prev').click();
  assert.equal(await page.locator('#calendar-title').textContent(), '2004–2015');
  await page.locator('#month-next').click();
  await page.locator('#calendar-today').click();
  assert.equal(await page.locator('#calendar-title').textContent(), '2026年10月');
  assert.equal(page.url(), initialURL);
  assert.ok(await page.locator('#calendar-today').isHidden());
  await page.locator('#calendar [data-date="2026-10-29"].h2').click();
  await page.locator('#tags [title="灵感"]').click();
  await page.locator('[data-name="memos/n00"]').waitFor();
  assert.equal(await page.locator('[data-name="memos/n01"]').count(), 0);
  await page.locator('nav a[href="/archived"]').click();
  await page.locator('[data-name="memos/old"]').waitFor();
  assert.equal(await page.locator('#tags [title="想法"] em').textContent(), '1');
  await page.setViewportSize({ width: 390, height: 844 });
  await setUILanguage(page, 'en');
  await page.emulateMedia({ colorScheme: 'dark' });
  await page.locator('#navigation-toggle').click();
  const narrowTop = await navTop();
  await page.locator('#calendar-title').click();
  const october = page.locator('#calendar [data-month="2026-10"].today.sel');
  assert.equal(await october.textContent(), 'Oct');
  assert.deepEqual(await october.evaluate(node => {
    const chip = node.querySelector('.ym-chip');
    return [node.offsetHeight, chip.offsetWidth, chip.offsetHeight, getComputedStyle(chip, '::after').width];
  }), [44, 48, 28, '3px']);
  assert.ok(Math.abs(await navTop() - narrowTop) <= 1);
  await page.locator('#calendar-title').click();
  assert.equal(await page.locator('#calendar-title').textContent(), '2016–2027');
  assert.ok(Math.abs(await navTop() - narrowTop) <= 1);
  assert.deepEqual(reads, []);
  assert.ok(state.requests.some(({ path }) => path === '/sync/notes'));
  assert.deepEqual(errors, []);
});

test('sidebar hover and selection use distinct cool tones and retain the current-day marker', async t => {
  const { page, state, url } = await fixture(t);
  state.notes.get('n46').create_time = '2026-10-30T02:00:00Z';
  await page.goto(url); await login(page);
  const activeStyle = node => {
    const { color, backgroundColor, fontWeight } = getComputedStyle(node);
    return [color, backgroundColor, fontWeight];
  };
  const accent = 'rgb(47, 93, 98)', muted = 'rgb(226, 236, 234)';
  const hover = page.locator('nav a[href="/archived"]');
  await hover.hover();
  assert.equal((await hover.evaluate(activeStyle))[1], 'rgb(236, 241, 240)');
  assert.deepEqual(await page.locator('nav .ent.on').evaluate(activeStyle), [accent, muted, '600']);
  await page.locator('#tags .tag-row').first().click();
  assert.deepEqual(await page.locator('#tags .tag-row.on').evaluate(activeStyle), [accent, muted, '600']);
  const current = page.locator('#calendar .today');
  const marker = node => {
    const { boxShadow, paddingBlockEnd } = getComputedStyle(node);
    return [boxShadow, paddingBlockEnd, getComputedStyle(node, '::after').content];
  };
  assert.deepEqual(await current.evaluate(activeStyle), [accent, 'rgb(227, 231, 227)', '600']);
  assert.deepEqual(await page.locator('#calendar .h2').evaluate(activeStyle), [accent, 'rgb(204, 215, 211)', '500']);
  assert.deepEqual(await current.evaluate(marker), [`${accent} 0px 0px 0px 1px inset`, '0px', 'none']);
  const luminance = values => values.map(value => value / 255)
    .map(value => value <= .04045 ? value / 12.92 : ((value + .055) / 1.055) ** 2.4)
    .reduce((sum, value, index) => sum + value * [.2126, .7152, .0722][index], 0);
  for (const background of [[227, 231, 227], [204, 215, 211], [226, 236, 234]]) {
    assert.ok((luminance(background) + .05) / (luminance([47, 93, 98]) + .05) >= 4.5);
  }
  await current.click();
  const today = page.locator('#calendar .today.sel');
  await today.waitFor();
  assert.deepEqual(await today.evaluate(activeStyle), ['rgb(255, 255, 255)', accent, '600']);
  const selectedMarker = await today.evaluate(marker);
  assert.match(selectedMarker[0], /1px inset$/);
  assert.notEqual(selectedMarker[0], `${accent} 0px 0px 0px 1px inset`);
  assert.deepEqual(selectedMarker.slice(1), ['0px', 'none']);
  await page.locator('#account-settings').click();
  assert.deepEqual(await page.locator('#account-settings').evaluate(activeStyle), [accent, muted, '600']);
});

test('primary actions retain white text and note lists sit close to top-level paragraphs', async t => {
  const { page, state, url } = await fixture(t);
  state.notes.get('n00').content = '段落\n\n- 无序列表\n\n1.有序列表\n2、普通写法';
  await page.goto(url);
  await page.locator('#username').fill('test'); await page.locator('#password').fill('test');
  const primaryStyle = node => {
    const { backgroundColor, color } = getComputedStyle(node);
    return [backgroundColor, color];
  };
  const signIn = page.locator('#login');
  await signIn.hover();
  assert.deepEqual(await signIn.evaluate(primaryStyle), ['rgb(37, 75, 79)', 'rgb(255, 255, 255)']);
  await signIn.click();
  await page.locator('#content').fill('未保存正文');
  assert.ok((await page.locator('#composer').boundingBox()).y >= 32);
  const save = page.locator('#save');
  assert.deepEqual(await save.evaluate(primaryStyle), ['rgb(47, 93, 98)', 'rgb(255, 255, 255)']);
  assert.equal(await save.textContent(), '保存');
  const body = page.locator('article[data-name="memos/n00"] .note-content');
  await body.waitFor();
  const layout = await body.evaluate(node => {
    const [intro, list, ordinary] = [...node.children].map(child => child.getBoundingClientRect());
    return { gap: list.top - intro.bottom, left: intro.left, ordinaryLeft: ordinary.left };
  });
  assert.ok(layout.gap >= 6 && layout.gap <= 8);
  assert.equal(layout.left, layout.ordinaryLeft);
  assert.match(await body.locator('p').last().innerText(), /^1\.有序列表\n2、普通写法$/);
  const divider = page.locator('#notes > article.card + article.card').first();
  assert.deepEqual(await divider.evaluate(node => {
    const rule = getComputedStyle(node, '::before');
    const text = node.querySelector('.note-content').getBoundingClientRect();
    const card = node.getBoundingClientRect();
    return [rule.left, rule.right, text.left === card.left, text.right === card.right];
  }), ['0px', '0px', true, true]);
});

test('a failed foreground delta preserves cards, tags and calendar until a retry succeeds', async t => {
  const { page, state, errors, url } = await fixture(t);
  await page.goto(url); await login(page);
  await page.locator('#calendar .h2').waitFor();
  await page.locator('#tags button', { hasText: '想法' }).click();
  await page.locator('#tags button.on').waitFor();
  const snapshot = () => page.evaluate(() => ['tags', 'calendar', 'notes'].map(id => document.getElementById(id).textContent));
  const displayed = await snapshot();
  const gate = Promise.withResolvers();
  t.after(() => gate.resolve());
  state.holdSync = gate.promise;
  state.syncError = 503;
  const requested = page.waitForRequest('**/api/app/v1/sync/notes?*');
  await page.evaluate(() => {
    window.dispatchEvent(new Event('focus'));
    document.dispatchEvent(new Event('visibilitychange'));
  });
  await requested;
  assert.deepEqual(await snapshot(), displayed);
  gate.resolve();
  await page.locator('#list-error').waitFor();
  assert.deepEqual(await snapshot(), displayed);
  state.syncError = null;
  state.notes.set('sidebar-new', { ...state.notes.get('n00'), name: 'memos/sidebar-new', tags: ['后台标签'] });
  await page.locator('#list-retry').click();
  await page.locator('#tags button', { hasText: '后台标签' }).waitFor();
  assert.equal(await page.locator('#tags button.on').count(), 1);
  const normalCount = [...state.notes.values()].filter(note => note.state === 'NORMAL').length;
  assert.equal(await page.locator('#calendar .h2').getAttribute('aria-label'), `2026-10-29，${normalCount} 条笔记`);
  await page.locator('#list-error').waitFor({ state: 'hidden' });
  assert.deepEqual(await page.locator('.app, .side, #account').evaluateAll(nodes =>
    nodes.map(node => getComputedStyle(node).backgroundColor)), Array(3).fill('rgb(247, 246, 242)'));
  assert.deepEqual(errors, []);
});

test('idle replica checks wait thirty seconds and stop for writing, visibility and session changes', async t => {
  const { page, state, url } = await fixture(t);
  await page.clock.install();
  await page.addInitScript(() => {
    window.syncReceipts = 0;
    window.addEventListener('moerisesync', () => { window.syncReceipts++; });
  });
  await page.goto(url); await login(page);
  await page.waitForFunction(() => window.syncReceipts > 0);
  const reads = () => state.requests.filter(request => request.path === '/sync/notes');
  const tick = () => page.clock.fastForward(30_100);
  const withoutSync = async () => {
    const before = reads().length;
    await tick();
    assert.equal(reads().length, before);
  };
  const setHidden = hidden => page.evaluate(value => {
    Object.defineProperty(document, 'hidden', { configurable: true, value });
    document.dispatchEvent(new Event('visibilitychange'));
  }, hidden);
  const composer = page.locator('#content');
  await composer.fill('在写');
  await withoutSync();
  assert.equal(await editorValue(composer), '在写');
  assert.equal(await composer.evaluate(node => node === document.activeElement), true);
  await composer.blur();
  await withoutSync();
  await composer.focus();
  await replaceEditorText(composer, '');
  await withoutSync();
  const query = await openSearch(page);
  await query.focus();
  await withoutSync();
  assert.equal(await query.evaluate(node => node === document.activeElement), true);

  const card = page.locator('[data-name="memos/n00"]');
  await card.getByRole('button', { name: '更多操作' }).click();
  await card.getByRole('menuitem', { name: '编辑', exact: true }).click();
  await withoutSync();
  await page.getByRole('dialog', { name: '编辑笔记' }).getByRole('button', { name: '取消', exact: true }).click();

  const posted = Promise.withResolvers(), finishSave = Promise.withResolvers();
  await page.route('**/api/app/v1/notes', async route => {
    posted.resolve();
    await finishSave.promise;
    await route.continue();
  }, { times: 1 });
  try {
    await composer.fill('等待保存回执');
    await composer.press('Control+Enter');
    await posted.promise;
    await composer.blur();
    await withoutSync();
  } finally { finishSave.resolve(); }
  await page.locator('#notes').getByText('等待保存回执', { exact: true }).waitFor();

  await page.clock.fastForward(15_000);
  await setHidden(true);
  await withoutSync();
  const foreground = page.waitForResponse('**/api/app/v1/sync/notes?*');
  await setHidden(false);
  await page.clock.fastForward(150);
  await foreground;
  const resumed = reads().length;
  await page.clock.fastForward(20_000);
  assert.equal(reads().length, resumed);
  state.notes.set('idle', { ...state.notes.get('n00'), name: 'memos/idle', content: '来自另一端' });
  await page.mouse.click(5, 5);
  const scroll = await page.evaluate(() => scrollY);
  await page.clock.fastForward(10_000);
  await page.getByText('来自另一端', { exact: true }).waitFor();
  assert.equal(reads().length, resumed + 1);
  assert.ok(reads().at(-1).query.get('cursor'));
  assert.equal(await page.evaluate(() => scrollY), scroll);

  state.syncError = 503;
  const failed = page.waitForResponse(response => response.url().includes('/sync/notes?') && response.status() === 503);
  await tick();
  await failed;
  assert.equal(await page.locator('#sync-status').isHidden(), true);
  assert.equal(await page.locator('#list-error').isHidden(), true);
  assert.equal(await page.getByText('来自另一端', { exact: true }).isVisible(), true);
  state.syncError = null;

  await page.locator('#account-settings').click();
  await page.locator('#settings-tab-account').click();
  await page.locator('#logout').click();
  await page.locator('#login-form').waitFor();
  await withoutSync();
  await login(page);
  await page.waitForFunction(() => window.syncReceipts >= 4);
  state.session = false;
  await tick();
  await page.locator('#login-form').waitFor();
  await withoutSync();
  await login(page);
  await page.waitForFunction(() => window.syncReceipts >= 5);
  await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pagehide')));
  await withoutSync();
});

test('a silent response leaves an in-use card and its menu focused until the interaction ends', async t => {
  const { page, state, url } = await fixture(t);
  await page.clock.install();
  await page.goto(url); await login(page);
  const card = page.locator('#notes [data-name="memos/n00"]');
  const trigger = card.getByRole('button', { name: '更多操作' });
  await trigger.waitFor();
  const started = Promise.withResolvers(), release = Promise.withResolvers();
  await page.route('**/api/app/v1/sync/notes?*', async route => {
    const response = await route.fetch();
    started.resolve();
    await release.promise;
    await route.fulfill({ response });
  }, { times: 1 });
  const original = state.notes.get('n00');
  state.notes.set('n00', { ...original, content: '菜单关闭后更新', source_hash: 'menu-update' });
  const refreshed = page.waitForResponse('**/api/app/v1/sync/notes?*');
  try {
    await page.clock.fastForward(30_100);
    await started.promise;
    await trigger.press('Enter');
    const action = card.getByRole('menuitem', { name: '编辑', exact: true });
    await action.and(page.locator(':focus')).waitFor();
    release.resolve();
    await (await refreshed).finished();
    await action.waitFor();
    assert.equal(await action.evaluate(node => node === document.activeElement), true);
    assert.equal(await card.getAttribute('data-source-hash'), original.source_hash);
    await action.press('Escape');
    await (await openSearch(page)).focus();
    await page.locator('#q').blur();
    await card.getByText('菜单关闭后更新', { exact: true }).waitFor();
  } finally { release.resolve(); }
});

test('quiet success clears the read warning and a manual join reports the shared request failure', async t => {
  const { page, state, url } = await fixture(t);
  await page.clock.install();
  await page.goto(url); await login(page);
  await page.locator('#notes [data-name="memos/n00"]').waitFor();
  const status = page.locator('#sync-status');
  state.syncError = 503;
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await status.waitFor();
  assert.equal(await status.getAttribute('data-sync'), 'failure');
  await page.locator('#list-error').waitFor();

  state.syncError = null;
  await page.clock.fastForward(30_100);
  await status.waitFor({ state: 'hidden' });
  await page.locator('#list-error').waitFor({ state: 'hidden' });
  await page.locator('#account-settings').click();
  await page.locator('#settings-tab-account').click();
  const trigger = page.getByRole('button', { name: '立即同步' });
  await trigger.waitFor();

  const captured = Promise.withResolvers(), release = Promise.withResolvers();
  await page.route('**/api/app/v1/sync/notes?*', async route => {
    const result = await route.fetch();
    captured.resolve();
    await release.promise;
    await route.fulfill({ response: result });
  }, { times: 1 });
  const reads = () => state.requests.filter(request => request.path === '/sync/notes').length;
  state.syncError = 503;
  const before = reads();
  try {
    await page.clock.fastForward(30_100);
    await captured.promise;
    await trigger.click();
    assert.equal(await trigger.isDisabled(), true);
    assert.equal(reads(), before + 1);
    await page.locator('nav a[href="/"]').click();
    release.resolve();
    await status.waitFor();
    assert.equal(await status.getAttribute('data-sync'), 'failure');
    await page.locator('#list-error').waitFor();
    assert.equal(reads(), before + 1);
  } finally { release.resolve(); }
});

test('a silent generation reset reruns ranked search without counting another search', async t => {
  const { page, state, url } = await fixture(t);
  state.telemetry = true;
  await page.clock.install();
  await page.addInitScript(() => {
    localStorage.setItem('moerise.privacy.v1', 'on');
    localStorage.setItem('moerise.sent.v1', String(Date.now()));
  });
  await page.goto(url); await login(page);
  await page.locator('#notes [data-name="memos/n00"]').waitFor();
  await page.waitForFunction(() => !!JSON.parse(localStorage.getItem('moerise.aggregate.v1'))?.owner);
  const count = () => page.evaluate(() => JSON.parse(localStorage.getItem('moerise.aggregate.v1')).rows
    .filter(row => row.operation === 'search_hybrid').reduce((total, row) => total + row.count, 0));
  await (await openSearch(page)).fill('跨代检索');
  await searchMode(page, 'hybrid').click();
  await page.locator('#notes[aria-busy="false"] [data-name="memos/n46"]').waitFor();
  assert.equal(await count(), 1);
  await page.mouse.click(5, 5);
  const expected = { ...state.notes.get('n46'), content: '跨代后的结果', source_hash: 'reset' };
  state.notes.set('n46', expected);
  state.syncGeneration = 'silent-backup';
  const search = page.waitForRequest(request => request.url().endsWith('/search') && request.postDataJSON().mode === 'hybrid');
  await page.clock.fastForward(30_100);
  await search;
  await page.locator('#notes[aria-busy="false"]').getByText(expected.content, { exact: true }).waitFor();
  assert.equal(await count(), 1);
});

test('referenced attachment rejection keeps the draft editable so its body can be corrected and saved', { timeout: 60_000 }, async t => {
  const { page, state, errors, url } = await fixture(t);
  await page.goto(`${url}/notes/n02`); await login(page);
  await page.locator('article.note').waitFor();
  await page.getByRole('button', { name: '编辑', exact: true }).click();
  const editor = page.locator('form.editor'), text = editor.locator(editField);
  const original = await editorValue(text);
  await editor.getByRole('button', { name: '移除附件 image.png' }).click();
  await text.press('Control+Enter');
  await editor.getByText('正文仍在引用该图片，请先移除图片引用再保存。').waitFor();
  assert.equal(await text.getAttribute('aria-readonly'), 'false');
  assert.equal(await editorValue(text), original);
  await replaceEditorText(text, original.replace('![原图](/file/attachments/pic/image.png)', ''));
  await text.press('Control+Enter');
  await editor.waitFor({ state: 'detached' });
  const patches = state.requests.filter(item => item.path === '/notes/n02' && item.method === 'PATCH');
  assert.equal(patches.length, 2);
  assert.notEqual(patches[0].headers['idempotency-key'], patches[1].headers['idempotency-key']);
  assert.deepEqual(state.notes.get('n02').attachments.map(item => item.name), ['attachments/doc']);
  assert.deepEqual(errors, []);
});

test('attachment quota rejection keeps the edit and attachments available for correction', async t => {
  const { page, state, url } = await fixture(t);
  await page.goto(url); await login(page);
  await menu(page, 'n00', '编辑');
  const editor = page.getByRole('dialog', { name: '编辑笔记' });
  const text = editor.getByRole('textbox');
  const content = '附件配额不足时保留的正文';
  await replaceEditorText(text, content);
  assert.equal(await editorValue(text), content);
  await editor.locator('input[type="file"]').setInputFiles({
    name: 'quota.txt', mimeType: 'text/plain', buffer: Buffer.from('quota'),
  });
  const remove = editor.getByRole('button', { name: '移除附件 quota.txt' });
  await remove.waitFor();
  const endpoint = '**/api/app/v1/notes/n00';
  const rejected = [];
  await page.route(endpoint, route => {
    rejected.push(route.request());
    return route.fulfill({ status: 413, json: { error: { code: 'ATTACHMENT_QUOTA', retryable: false } } });
  }, { times: 1 });
  const save = editor.getByRole('button', { name: '保存', exact: true });
  await save.click();
  await editor.getByText('附件存储空间已满。').waitFor();
  assert.equal(await text.getAttribute('aria-readonly'), 'false');
  assert.equal(await editorValue(text), content);
  await editor.getByRole('button', { name: '刷新笔记' }).click();
  await editor.getByText('附件存储空间已满。').waitFor({ state: 'hidden' });
  await remove.click();
  await save.click();
  await editor.waitFor({ state: 'detached' });
  assert.equal(rejected[0].postDataJSON().content, content);
  assert.equal(state.uploads.get(rejected[0].postDataJSON().uploaded_attachments[0].token).filename, 'quota.txt');
  const patch = state.requests.findLast(item => item.path === '/notes/n00' && item.method === 'PATCH');
  assert.notEqual(patch.headers['idempotency-key'], rejected[0].headers()['idempotency-key']);
  assert.equal(patch.body.uploaded_attachments, undefined);
  assert.equal(state.notes.get('n00').content, content);
});

test('refreshing an unchanged note clears failed mutation controls', { timeout: 60_000 }, async t => {
  const { page, errors, url } = await fixture(t);
  await page.goto(url); await login(page);
  await page.locator('[data-name="memos/n00"]').waitFor();
  await page.route('**/api/app/v1/notes/n00', async route => {
    if (route.request().method() === 'PATCH') {
      await route.fulfill({ status: 503, json: { error: { code: 'UPSTREAM_UNAVAILABLE', retryable: true } } });
    } else await route.continue();
  });
  await menu(page, 'n00', '归档');
  const card = page.locator('[data-name="memos/n00"]');
  await card.getByRole('button', { name: '重试原提交' }).waitFor();
  await card.getByRole('button', { name: '刷新笔记' }).click();
  await card.locator('.note-error').waitFor({ state: 'detached' });
  await card.getByRole('button', { name: '更多操作' }).click();
  assert.equal(await card.getByRole('menuitem', { name: '归档', exact: true }).isEnabled(), true);
  assert.deepEqual(errors, []);
});

test('an old note refresh cannot clear the draft and warning after another unconfirmed submission', async t => {
  const { page, state, url } = await fixture(t);
  const endpoint = '**/api/app/v1/notes/n00';
  const release = Promise.withResolvers();
  t.after(() => release.resolve());
  await page.goto(url); await login(page);
  await menu(page, 'n00', '编辑');
  const editor = page.locator('form.editor[data-name="memos/n00"]');
  const text = editor.locator(editField), save = editor.locator('button.save');
  const warning = page.locator('#sync-status[data-sync="unknown"]');
  const content = '等待确认的编辑草稿';
  state.unknownPatch = true;
  await replaceEditorText(text, content); await save.click();
  await warning.waitFor();
  const intercept = route => route.fulfill({ status: 502, json: { error: { code: 'WRITE_OUTCOME_UNKNOWN' } } });
  await page.route(endpoint, intercept);
  const syncEndpoint = '**/api/app/v1/sync/notes?*';
  await page.route(syncEndpoint, async route => {
    const response = await route.fetch();
    await release.promise;
    await route.fulfill({ response });
  }, { times: 1 });
  const refresh = page.waitForRequest(syncEndpoint);
  await editor.getByRole('button', { name: '刷新笔记' }).click();
  await refresh;
  await save.click();
  await editor.getByText('保存结果尚未确认。').waitFor();
  const response = page.waitForResponse(syncEndpoint);
  release.resolve();
  assert.equal(await (await response).finished(), null);
  await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  assert.equal(await editorValue(text), content);
  assert.equal(await warning.isVisible(), true);
  assert.equal((await editor.locator('.edit-comparison').isVisible()), false);
  await page.unroute(endpoint, intercept);
  await save.click();
  await page.locator('article[data-name="memos/n00"]').filter({ hasText: content }).waitFor();
  await warning.waitFor({ state: 'hidden' });
  const patches = state.requests.filter(request => request.path === '/notes/n00' && request.method === 'PATCH');
  assert.equal(patches.length, 2);
  assert.deepEqual(patches[1].body, patches[0].body);
  assert.equal(patches[1].headers['idempotency-key'], patches[0].headers['idempotency-key']);
});

test('foreground sync verifies an unconfirmed deletion after its card leaves the timeline', async t => {
  const { page, state, url } = await fixture(t);
  await page.goto(url); await login(page);
  const card = page.locator('article[data-name="memos/n00"]');
  await card.waitFor();
  const warning = page.locator('#sync-status[data-sync="unknown"]');
  state.unknownDelete = true;
  await menu(page, 'n00', '删除');
  await card.getByRole('button', { name: '删除', exact: true }).click();
  await warning.waitFor();
  assert.equal(state.notes.has('n00'), false);
  state.unknownCreate = true;
  const content = '另一条未确认写入';
  await page.locator('#content').fill(content); await page.locator('#save').click();
  const retryCreate = page.locator('#create-failures').getByRole('button', { name: '重试原提交' });
  await retryCreate.waitFor();
  const syncRead = page.waitForResponse(response => response.url().includes('/sync/notes?') && response.ok());
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await syncRead;
  await card.waitFor({ state: 'detached' });
  assert.equal(await warning.isVisible(), true);
  assert.equal(await editorValue(page.locator('#content')), '');
  await retryCreate.click();
  await page.locator('#sync-status').waitFor({ state: 'hidden' });
  assert.equal(await page.locator('#list-error').isHidden(), true);
  assert.equal(state.requests.filter(request => request.path === '/notes/n00' && request.method === 'DELETE').length, 1);
});

test('retrying a failed manual sync from the timeline clears only the sync warning', async t => {
  const { page, state, url } = await fixture(t);
  await page.goto(url); await login(page);
  await page.locator('article[data-name="memos/n00"]').waitFor();
  const endpoint = '**/api/app/v1/sync/notes?*';
  const unavailable = route => route.fulfill({ status: 503, json: { error: { code: 'UPSTREAM_UNAVAILABLE' } } });
  await page.route(endpoint, unavailable);
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await page.locator('#sync-status[data-sync="failure"]').waitFor();
  state.unknownCreate = true;
  await page.locator('#content').fill('同步重试期间的待确认写入');
  await page.locator('#save').click();
  const warning = page.locator('#sync-status[data-sync="unknown"]');
  await warning.waitFor();
  await page.unroute(endpoint, unavailable);
  await page.locator('#list-retry').click();
  await page.locator('.snackbar').getByText('已从 Core 刷新笔记。').waitFor();
  assert.equal(await warning.isVisible(), true);
  await page.locator('#create-failures').getByRole('button', { name: '重试原提交' }).click();
  await page.locator('#sync-status').waitFor({ state: 'hidden' });
});

test('inserting a saved note keeps the edit dialog and keyboard focus', { timeout: 60_000 }, async t => {
  const { page, state, errors, url } = await fixture(t);
  await page.goto(url); await login(page);
  await page.locator('[data-name="memos/n00"]').waitFor();
  await page.locator('#content').fill('触发时间线刷新');
  const composer = page.locator('#composer');
  const composerBounds = await composer.boundingBox();
  await menu(page, 'n00', '编辑');
  const text = page.locator(`[data-name="memos/n00"].editor ${editField}`);
  assert.equal(await composer.evaluate(node => getComputedStyle(node).visibility), 'visible');
  assert.deepEqual(await composer.boundingBox(), composerBounds);
  assert.equal(await text.evaluate(node => node === document.activeElement), true);
  assert.equal(await composer.evaluate(node => {
    node.querySelector('.cm-content').focus();
    return document.activeElement.closest('.note-edit-dialog')?.matches(':modal');
  }), true);
  await replaceEditorText(text, '连续输入中的草稿');
  const listReads = state.requests.filter(item => item.path === '/notes' && item.method === 'GET').length;
  await page.evaluate(() => {
    globalThis.focusedForm = document.activeElement.closest('form.editor');
    globalThis.focusedRemoved = false;
    new MutationObserver(records => {
      if (records.some(record => [...record.removedNodes].includes(globalThis.focusedForm))) globalThis.focusedRemoved = true;
    }).observe(document.querySelector('.note-edit-dialog'), { childList: true });
    document.getElementById('composer').requestSubmit();
  });
  await page.waitForFunction(() => document.querySelector('#notes > :first-child')?.dataset.name === 'memos/created-1');
  assert.equal(state.requests.filter(item => item.path === '/notes' && item.method === 'GET').length, listReads);
  assert.deepEqual(await page.evaluate(() => ({
    removed: globalThis.focusedRemoved,
    focused: document.activeElement.closest('form.editor') === globalThis.focusedForm,
  })), { removed: false, focused: true });
  assert.equal(await editorValue(text), '连续输入中的草稿');
  assert.deepEqual(errors, []);
});

test('a filtered-out save echoes at the composer without clearing the filter or blocking the next draft', async t => {
  const { page, url } = await fixture(t);
  await page.goto(`${url}/?query=${encodeURIComponent('不匹配的关键词')}`); await login(page);
  const composer = page.locator('#content'), saved = page.locator('#composer-status');
  assert.equal(await composer.getAttribute('aria-placeholder'), '此刻……');
  const hint = composer.locator('.cm-placeholder');
  const placeholderColor = await hint.evaluate(node => getComputedStyle(node).color);
  const hintPosition = await hint.boundingBox();
  await composer.fill('另记一条');
  await composer.press('Control+Enter');
  await page.waitForFunction(() => document.querySelector('#composer-status').textContent === '已记录');
  assert.equal(await saved.evaluate(node => getComputedStyle(node).color), placeholderColor);
  const echoPosition = await saved.boundingBox();
  assert.ok(Math.abs(echoPosition.x - hintPosition.x) < 1);
  assert.equal(await hint.isVisible(), false);
  assert.equal(new URL(page.url()).searchParams.get('query'), '不匹配的关键词');
  assert.equal(await page.locator('#notes [data-name="memos/created-1"]').count(), 0);
  await composer.fill('紧接着写');
  assert.equal(await editorValue(composer), '紧接着写');
});

test('English fallback, live language switching and stored preference preserve original notes and unsaved forms', { timeout: 60_000 }, async t => {
  const { page, state, errors, url } = await fixture(t, 'fr-FR');
  await page.goto(url);
  await page.getByRole('button', { name: 'Sign in', exact: true }).waitFor();
  assert.equal(await page.locator('html').getAttribute('lang'), 'en');
  await login(page);
  const note = page.locator('[data-name="memos/n00"]'); await note.waitFor();
  const renderedParagraphs = await note.locator('.note-content p').allTextContents();
  await page.getByRole('button', { name: 'Previous month' }).waitFor();
  await page.locator('#calendar-title').filter({ hasText: /^October 2026$/ }).waitFor();
  assert.equal(await note.locator('time').first().textContent(), 'Oct 29');
  await page.locator('#content').fill('未保存的想法 #标签');
  await page.locator('#attachment-input').setInputFiles({ name: '图片.png', mimeType: 'image/png', buffer: png });
  await note.getByRole('button', { name: 'More actions' }).click();
  await note.getByRole('menuitem', { name: 'Edit', exact: true }).click();
  const editor = page.locator('form.editor'), field = editor.locator(editField);
  await replaceEditorText(field, '');
  assert.equal(await field.getAttribute('aria-placeholder'), 'Right now…');
  await field.fill('Editing 原文');
  await page.evaluate(() => { globalThis.languageEditor = document.querySelector('form.editor'); });
  await setUILanguage(page, 'zh-CN');
  assert.equal(await page.locator('#add-attachment').getAttribute('aria-label'), '添加附件');
  assert.equal(await page.locator('#calendar-title').textContent(), '2026年10月');
  assert.equal(await page.evaluate(() => globalThis.languageEditor === document.querySelector('form.editor')), true);
  assert.equal(await editorValue(field), 'Editing 原文');
  assert.equal(await field.getAttribute('aria-placeholder'), '此刻……');
  assert.equal(await field.getAttribute('aria-label'), '编辑笔记内容');
  assert.equal(await editorValue(page.locator('#content')), '未保存的想法 #标签');
  assert.equal(await page.locator('#draft-attachments').getByRole('button', { name: '图片.png', exact: true }).count(), 1);
  await setUILanguage(page, 'en');
  assert.equal(await page.locator('#draft-attachments').getByRole('button', { name: 'Remove attachment 图片.png' }).count(), 1);
  await editor.getByRole('button', { name: 'Cancel', exact: true }).click();
  await page.getByRole('button', { name: 'Discard changes', exact: true }).click();
  assert.deepEqual(await note.locator('.note-content p').allTextContents(), renderedParagraphs);
  await page.route('**/api/app/v1/search', route => route.fulfill({ status: 503, json: {
    error: { code: 'INDEX_NOT_READY', message: '敏感诊断 must not appear' },
  } }));
  await (await openSearch(page)).fill('test'); await searchMode(page, 'semantic').click();
  await page.locator('#list-error').filter({ hasText: 'The semantic index is not ready' }).waitFor();
  assert.doesNotMatch(await page.locator('#list-error').textContent(), /敏感诊断/);
  await setUILanguage(page, 'zh-CN');
  assert.match(await page.locator('#list-error').textContent(), /语义索引尚未就绪/);
  page.once('dialog', prompt => prompt.accept());
  await page.reload(); await page.locator('#workspace').waitFor({ state: 'visible' });
  assert.equal(await page.locator('html').getAttribute('lang'), 'zh-CN');
  assert.equal(await editorValue(page.locator('#content')), '未保存的想法 #标签');
  const preferences = await page.evaluate(() => Object.fromEntries(Object.entries(localStorage)
    .filter(([key]) => !['moerise.draft:', 'moerise.composer-draft.v1:'].some(prefix => key.startsWith(prefix)))));
  assert.deepEqual(preferences, { 'moerise.language': 'zh-CN', 'moerise.privacy.v1': 'off' });
  await page.addInitScript(() => Object.defineProperty(window, 'localStorage', { get() { throw new Error('Storage blocked'); } }));
  page.once('dialog', prompt => prompt.accept());
  await page.reload(); await page.locator('#workspace').waitFor({ state: 'visible' });
  assert.equal(await page.locator('html').getAttribute('lang'), 'en');
  await setUILanguage(page, 'zh-CN');
  assert.equal(await page.locator('html').getAttribute('lang'), 'zh-CN');
  assert.deepEqual(errors, []);
});

test('attachment queue streams large files, preserves the next draft and replaces only expired tokens', async t => {
  const { page, state, url } = await fixture(t);
  await page.goto(url); await login(page);
  let release, reached;
  const blocked = new Promise(resolve => { release = resolve; });
  const pending = new Promise(resolve => { reached = resolve; });
  t.after(release);
  state.failUpload = async name => {
    if (name !== 'second.txt' || state.uploadCounts.get(name) !== 1) return false;
    reached(); await blocked;
    state.uploads.delete('upload-1-first.bin');
    return true;
  };
  const big = Buffer.alloc(12 * 1024 * 1024, 0xa6);
  const input = page.locator('#attachment-input');
  await input.setInputFiles([
    { name: 'first.bin', mimeType: 'application/octet-stream', buffer: big },
    { name: 'second.txt', mimeType: 'text/plain', buffer: Buffer.from('second') },
    ...Array.from({ length: 9 }, (_, i) => ({ name: `other-${i}.txt`, mimeType: 'text/plain', buffer: Buffer.from(`${i}`) })),
  ]);
  await page.locator('#save').click();
  await pending;
  const composer = page.locator('#content');
  await replaceEditorText(composer, '下一条仍在写');
  release();
  await page.locator('#create-failures').getByRole('button', { name: '重试原提交' }).click();
  await page.locator('[data-name="memos/created-1"]').waitFor();
  assert.equal(await editorValue(composer), '下一条仍在写');
  assert.equal(state.notes.get('created-1').attachments.length, 11);
  assert.equal(state.uploadCounts.get('first.bin'), 2);
  assert.equal(state.uploadCounts.get('second.txt'), 2);
  assert.equal(state.uploadCounts.get('other-8.txt'), 1);
  assert.deepEqual(state.uploads.get('upload-2-first.bin').contents, big);
  const creates = state.requests.filter(({ method, path }) => method === 'POST' && path === '/notes');
  assert.equal(creates.length, 2);
  assert.equal(creates[0].headers['idempotency-key'], creates[1].headers['idempotency-key']);
  assert.deepEqual(creates[0].body.uploaded_attachments.slice(1), creates[1].body.uploaded_attachments.slice(1));
  await menu(page, 'created-1', '编辑');
  const editor = page.getByRole('dialog', { name: '编辑笔记' });
  await editor.locator('input[type=file]').setInputFiles({name: 'edit-large.bin', mimeType: 'application/octet-stream', buffer: big});
  await editor.getByRole('button', { name: '保存', exact: true }).click();
  await page.locator('a[download="edit-large.bin"]').waitFor();
  assert.equal(state.notes.get('created-1').attachments.at(-1).size, big.length);
});

function limitComposerStorage() {
  const setItem = Storage.prototype.setItem;
  Storage.prototype.setItem = function (key, value) {
    if (value.length > 4096 && (key.startsWith('moerise.draft:') || key.startsWith('moerise.pending-creates:'))) {
      throw new DOMException('Storage is full', 'QuotaExceededError');
    }
    return setItem.call(this, key, value);
  };
}

test('storage quota preserves the long composer through relogin and clears its old draft on receipt', async t => {
  const { page, state, url } = await fixture(t);
  await page.addInitScript(limitComposerStorage);
  await page.goto(url); await login(page);
  await page.locator('[data-name="memos/n00"]').waitFor();
  const composer = page.locator('#content'), short = '已落盘的短稿';
  await replaceEditorText(composer, short);
  await page.waitForFunction(content => Object.entries(localStorage).some(([key, value]) =>
    key.startsWith('moerise.composer-draft.v1:') && JSON.parse(value).content === content), short);
  const content = '长篇笔记原文'.repeat(32_000);
  await replaceEditorText(composer, content);
  assert.equal((await page.evaluate(storedComposer)).content, short);
  await page.route('**/api/app/v1/sync/notes?*', route => { state.session = false; return route.continue(); }, { times: 1 });
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await login(page);
  assert.equal(await editorValue(composer), content);
  assert.equal(state.created, 0);
  let release, reached;
  const blocked = new Promise(resolve => { release = resolve; });
  const pending = new Promise(resolve => { reached = resolve; });
  t.after(release);
  await page.route('**/api/app/v1/notes', async route => {
    reached(); await blocked; await route.continue();
  }, { times: 1 });
  await page.locator('#save').click();
  await pending;
  assert.equal(await editorValue(composer), content);
  release();
  await page.locator('[data-name="memos/created-1"]').waitFor();
  assert.equal(await editorValue(composer), '');
  assert.equal(state.notes.get('created-1').content, content);
  await page.reload();
  await page.locator('#workspace').waitFor({ state: 'visible' });
  assert.equal(await editorValue(composer), '');
});

test('a composer saved in quota fallback preserves another tab’s newer draft version with identical text', async t => {
  const { page, context, state, url } = await fixture(t);
  await page.addInitScript(limitComposerStorage);
  await page.goto(url); await login(page);
  const composer = page.locator('#content'), short = '两次写入的短稿';
  await replaceEditorText(composer, short);
  await page.waitForFunction(() => Object.keys(localStorage).some(key => key.startsWith('moerise.composer-draft.v1:')));
  const previous = await page.evaluate(storedComposer);
  const content = '超出本地配额的正文'.repeat(600);
  await replaceEditorText(composer, content);
  assert.deepEqual(await page.evaluate(storedComposer), previous);

  const other = await context.newPage();
  await other.goto(url);
  await other.locator('#workspace').waitFor({ state: 'visible' });
  const otherComposer = other.locator('#content');
  assert.equal(await editorValue(otherComposer), short);
  await replaceEditorText(otherComposer, '另一标签页的修改');
  await replaceEditorText(otherComposer, short);
  await other.waitForFunction(({ content, key }) => Object.entries(localStorage).some(([name, value]) => {
    if (!name.startsWith('moerise.composer-draft.v1:')) return false;
    const saved = JSON.parse(value);
    return saved.content === content && saved.key !== key;
  }), previous);
  const replacement = await other.evaluate(storedComposer);

  await page.locator('#save').click();
  await page.locator('[data-name="memos/created-1"]').waitFor();
  assert.equal(await editorValue(composer), '');
  assert.equal(state.notes.get('created-1').content, content);
  assert.deepEqual(await page.evaluate(storedComposer), replacement);
  await page.reload();
  await page.locator('#workspace').waitFor({ state: 'visible' });
  assert.equal(await editorValue(composer), short);
});

test('desktop previews images in the workspace and releases each URL when its attachment leaves', async t => {
  const { page, context, errors, state, url } = await fixture(t, 'zh-CN', { viewport: { width: 1080, height: 720 } });
  await page.addInitScript(() => {
    const revoke = URL.revokeObjectURL;
    window.revokedPreviews = [];
    URL.revokeObjectURL = url => { window.revokedPreviews.push(url); revoke(url); };
  });
  await page.goto(url); await login(page);
  await injectDesktopChrome(page, false);
  const { violations } = await observeBrowserErrors(page);
  const buffer = await readFile(new URL('../../docs/assets/review-light.png', import.meta.url));
  const filename = '待提交原图.png', file = { name: filename, mimeType: 'image/png', buffer };
  const preview = page.getByRole('dialog', { name: filename, exact: true });
  const close = preview.getByRole('button', { name: '关闭', exact: true });
  const composer = page.locator('#composer');
  const open = form => form.getByRole('button', { name: filename, exact: true });
  async function show(form) {
    await open(form).click();
    assert.equal(await preview.evaluate(node => node.matches(':modal') && node.parentElement.id === 'workspace'), true);
    const objectURL = await preview.getByRole('img', { name: filename }).evaluate(async image => {
      await image.decode();
      return image.src;
    });
    const bounds = await preview.boundingBox(), image = await preview.getByRole('img', { name: filename }).boundingBox();
    assert.ok(Math.abs(image.x - bounds.x - (bounds.x + bounds.width - image.x - image.width)) <= 2);
    assert.match(objectURL, /^blob:/);
    assert.equal(context.pages().length, 1);
    return objectURL;
  }
  const revocations = objectURL => page.evaluate(url => window.revokedPreviews.filter(value => value === url).length, objectURL);
  async function released(objectURL) {
    await page.locator('#workspace > dialog').waitFor({ state: 'detached' });
    assert.equal(await revocations(objectURL), 1);
  }
  for (const theme of ['light', 'dark']) {
    await page.emulateMedia({ colorScheme: theme });
    await page.waitForFunction(theme => document.documentElement.dataset.theme === theme, theme);
    await composer.locator('#attachment-input').setInputFiles(file);
    const homeURL = await show(composer);
    await close.hover();
    await screenshot(page, `pending-image-${theme}-home.png`);
    await close.click();
    await preview.waitFor({ state: 'detached' });
    assert.equal(await revocations(homeURL), 0);
    assert.equal(await open(composer).evaluate(node => node === document.activeElement), true);
    await composer.getByRole('button', { name: `移除附件 ${filename}` }).click();
    await released(homeURL);

    const note = page.locator('[data-name="memos/n00"]');
    await note.getByRole('button', { name: '更多操作' }).click();
    const edit = note.getByRole('menuitem', { name: '编辑', exact: true });
    await edit.hover();
    await screenshot(page, `pending-image-${theme}-menu.png`);
    await edit.click();
    const editor = page.getByRole('dialog', { name: '编辑笔记', exact: true });
    await editor.locator('input[type=file]').setInputFiles(file);
    const editURL = await show(editor);
    await screenshot(page, `pending-image-${theme}-edit.png`);
    await page.keyboard.press('Escape');
    await preview.waitFor({ state: 'detached' });
    assert.equal(await revocations(editURL), 0);
    assert.equal(await open(editor).evaluate(node => node === document.activeElement), true);
    await editor.getByRole('button', { name: `移除附件 ${filename}` }).click();
    await released(editURL);
    await editor.getByRole('button', { name: '取消' }).click();
    await editor.waitFor({ state: 'detached' });
  }
  await page.setViewportSize({ width: 390, height: 500 });
  await composer.locator('#attachment-input').setInputFiles(file);
  const narrowURL = await show(composer);
  assert.ok(await close.isVisible());
  state.session = false;
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await page.locator('#login-form').waitFor({ state: 'visible' });
  await released(narrowURL);
  assert.deepEqual(errors, []);
  assert.deepEqual(violations, []);
});

test('attachment upload preserves quoted and percent-encoded filenames distinctly', async t => {
  const { page, state, url } = await fixture(t);
  await page.goto(url); await login(page);
  const names = ['原图"+100%.txt', '原图%22+100%.txt'];
  await page.locator('#attachment-input').setInputFiles(names.map(name => ({
    name, mimeType: 'text/plain', buffer: Buffer.from(name),
  })));
  await page.locator('#save').click();
  const note = page.locator('[data-name="memos/created-1"]');
  await note.waitFor();
  assert.deepEqual(await note.locator('a[download]').evaluateAll(links => links.map(link => link.download)), names);
  assert.deepEqual([...state.uploads.values()].map(item => item.filename), names);
});

function readNoteCache(match) {
  return new Promise((resolve, reject) => {
    const open = indexedDB.open('moerise.note-cache.v1', 1);
    open.onupgradeneeded = () => open.transaction.abort();
    open.onerror = () => open.error.name === 'AbortError' ? resolve(false) : reject(open.error);
    open.onsuccess = () => {
      const db = open.result;
      if (!db.objectStoreNames.contains('snapshots')) { db.close(); resolve(false); return; }
      const tx = db.transaction('snapshots');
      tx.oncomplete = () => db.close();
      const request = tx.objectStore('snapshots').getAll();
      request.onerror = () => reject(request.error);
      request.onsuccess = () => {
        const snapshots = request.result.filter(value => value.notes);
        resolve(match === 'populated' ? !!snapshots[0]?.cursor : match === 'empty' ? !snapshots.length : snapshots);
      };
    };
  });
}

async function waitForNoteCache(page, match) {
  const deadline = Date.now() + 5_000;
  do {
    if (await page.evaluate(readNoteCache, match)) return;
    await delay(25);
  } while (Date.now() < deadline);
  assert.fail(`Note cache did not become ${match}`);
}

test('cached notes paint during session confirmation and survive an offline cold reopen', { timeout: 35_000 }, async t => {
  const { page, context, state, url } = await fixture(t, 'zh-CN', { cacheSession: true });
  const taskNote = state.notes.get('n00');
  taskNote.content = '#想法\r\n\r\n- [ ] 重读\r\n\r\n`- [ ] 字面`';
  state.notes.get('n01').content += '\n\n- [ ] 另一项';
  await page.goto(url); await login(page);
  const draftKey = `moerise.draft:${encodeURIComponent(`${state.instance}\0${state.user}`)}:${encodeURIComponent('memos/n01')}`;
  const savedDraft = JSON.stringify({ content: '未提交的编辑', baselineSourceHash: 'v-n01' });
  await page.evaluate(([key, draft]) => localStorage.setItem(key, draft), [draftKey, savedDraft]);
  await waitForNoteCache(page, 'populated');
  const [snapshot] = await page.evaluate(readNoteCache);
  await page.waitForFunction(() => navigator.serviceWorker.controller);
  const gate = Promise.withResolvers(), requested = Promise.withResolvers();
  t.after(gate.resolve);
  await page.route('**/api/app/v1/session', async route => {
    requested.resolve();
    await gate.promise;
    await route.continue().catch(() => {});
  }, { times: 1 });
  await page.reload({ waitUntil: 'domcontentloaded' });
  await requested.promise;
  const task = page.locator('article[data-name="memos/n00"]').getByRole('checkbox');
  await task.waitFor();
  assert.ok(await task.isDisabled());
  await page.locator('#add-attachment').click();
  await page.getByText('正在确认会话，请稍后再提交。').waitFor();
  assert.equal(state.requests.filter(request => request.method === 'POST' && request.path === '/attachments').length, 0);
  const resumed = page.waitForRequest(request => request.url().includes('/sync/notes?'));
  gate.resolve();
  assert.equal(new URL((await resumed).url()).searchParams.get('cursor'), snapshot.cursor);
  assert.ok(await page.locator('article[data-name="memos/n01"]').getByRole('checkbox').isDisabled());
  const patched = page.waitForResponse(response => response.request().method() === 'PATCH' && response.url().endsWith('/notes/n00'));
  await task.click();
  assert.ok((await patched).ok());
  await task.and(page.locator('[aria-checked="true"]')).waitFor();
  assert.equal(taskNote.content, '#想法\r\n\r\n- [x] 重读\r\n\r\n`- [ ] 字面`');
  assert.equal(await page.evaluate(key => localStorage.getItem(key), draftKey), savedDraft);
  await page.locator('#content[contenteditable="true"]').fill('断网前还没有提交的草稿');
  await page.waitForFunction(() => Object.values(localStorage).includes('断网前还没有提交的草稿'));
  await page.evaluate(async () => {
    const name = (await caches.keys()).find(name => name.startsWith('moerise.shell.'));
    const cache = await caches.open(name);
    const css = document.querySelector('link[rel="stylesheet"]').href;
    for (const url of [new URL('/index.html', location.href), new URL(css)]) {
      const response = await cache.match(url, { ignoreVary: true });
      const headers = new Headers(response.headers);
      headers.delete('Content-Encoding');
      headers.delete('Content-Length');
      headers.set('Vary', 'X-Proxy-Variant');
      await cache.put(new Request(url, { headers: { 'X-Proxy-Variant': 'cached' } }), new Response(response.body, { headers }));
      if (await cache.match(url)) throw new Error('Expected a different proxy cache variant');
    }
  });
  await page.close();
  await context.setOffline(true);
  const cold = await context.newPage();
  const response = await cold.goto(url);
  assert.equal(response.fromServiceWorker(), true);
  await cold.locator('#offline-session').waitFor();
  await cold.locator('article[data-name="memos/n00"]').waitFor();
  const field = cold.locator('#content');
  await cold.getByText('断网前还没有提交的草稿', { exact: true }).waitFor();
  assert.equal(await field.getAttribute('contenteditable'), 'false');
  await cold.locator('#save').click();
  await cold.getByText('离线只读，请重连后再提交。').waitFor();
  await cold.locator('#attachment-input').setInputFiles({ name: 'offline.txt', mimeType: 'text/plain', buffer: Buffer.from('offline') });
  assert.equal(await cold.locator('#draft-attachments').textContent(), '');
  assert.equal(await editorValue(field), '断网前还没有提交的草稿');
  assert.equal(state.requests.filter(request => request.method === 'POST' && ['/notes', '/attachments'].includes(request.path)).length, 0);
  await (await openSearch(cold)).fill('笔记 1：');
  const match = cold.locator('article[data-name="memos/n01"]');
  await match.locator('.dlink').click();
  await match.locator('.note-content').waitFor();
  assert.match(await match.innerText(), /笔记 1：/);
  await cold.locator('#offline-logout').click();
  await cold.getByRole('button', { name: '放弃修改', exact: true }).click();
  await cold.locator('#login-form').waitFor();
  await waitForNoteCache(cold, 'empty');
  await context.setOffline(false);
  await cold.reload();
  await cold.locator('#login-form').waitFor();
  assert.equal(await cold.locator('#notes article').count(), 0);
});

for (const mode of ['semantic', 'hybrid']) {
  test(`cached keyword preview preserves the pending ${mode} search`, async t => {
    const { page, state, url } = await fixture(t, 'zh-CN', { cacheSession: true });
    await page.goto(url); await login(page);
    await waitForNoteCache(page, 'populated');
    const gate = Promise.withResolvers();
    t.after(gate.resolve);
    await page.route('**/api/app/v1/session', async route => {
      await gate.promise;
      await route.continue().catch(() => {});
    }, { times: 1 });
    const target = `${url}/?${new URLSearchParams({ query: '笔记 0：', mode })}`;
    await page.goto(target);
    await page.locator('article[data-name="memos/n00"]').waitFor();
    assert.equal(page.url(), target);
    assert.equal(state.requests.some(request => request.path === '/search'), false);
    const search = page.waitForRequest(request => request.url().endsWith('/search'));
    gate.resolve();
    assert.equal((await search).postDataJSON().mode, mode);
    await page.locator('article[data-name="memos/n46"]').waitFor();
    assert.equal(page.url(), target);
  });
}

test('a session 401 removes confirmed notes across tabs and rejects a late replica response', { timeout: 30_000 }, async t => {
  const { page, context, state, url } = await fixture(t, 'zh-CN', { cacheSession: true });
  await page.goto(url); await login(page);
  await waitForNoteCache(page, 'populated');
  const late = Promise.withResolvers(), requested = Promise.withResolvers();
  t.after(late.resolve);
  await page.route('**/api/app/v1/sync/notes?*', async route => {
    requested.resolve();
    await late.promise;
    await route.continue().catch(() => {});
  });
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await requested.promise;
  const tab = await context.newPage();
  const deny = Promise.withResolvers(), checking = Promise.withResolvers();
  t.after(deny.resolve);
  await tab.route('**/api/app/v1/session', async route => {
    checking.resolve();
    await deny.promise;
    await route.fulfill({ status: 401, json: { error: { code: 'SESSION_UNAUTHORIZED' } } }).catch(() => {});
  });
  await tab.goto(url);
  await checking.promise;
  await tab.locator('article[data-name="memos/n00"]').waitFor();
  deny.resolve();
  await tab.locator('#login-form').waitFor();
  await page.locator('#login-form').waitFor();
  late.resolve();
  await waitForNoteCache(page, 'empty');
  assert.equal(await page.locator('#notes article').count(), 0);
  assert.equal(await tab.locator('#notes article').count(), 0);
  assert.ok(state.session);
});

test('optimistic note actions stay in memory while held and roll back on failure', { timeout: 35_000 }, async t => {
  const { page, url } = await fixture(t, 'zh-CN', { cacheSession: true });
  await page.goto(url); await login(page);
  await waitForNoteCache(page, 'populated');
  const hold = (path, method, code) => {
    const reply = Promise.withResolvers(), requested = Promise.withResolvers();
    t.after(reply.resolve);
    return page.route(path, async route => {
      if (route.request().method() !== method) return route.fallback();
      requested.resolve();
      await reply.promise;
      await route.fulfill({ status: 409, json: { error: { code } } }).catch(() => {});
    }).then(() => ({ reply, requested }));
  };
  const create = await hold('**/api/app/v1/notes', 'POST', 'WRITE_CONFLICT');
  await page.locator('#content').fill('等待保存的纯文本');
  await page.locator('#save').click();
  await create.requested.promise;
  const saving = page.locator('#notes article').first();
  assert.match(await saving.innerText(), /等待保存的纯文本[\s\S]*保存中…/);
  assert.ok(!(await page.evaluate(readNoteCache))[0].notes.some(note => note.content === '等待保存的纯文本'));
  create.reply.resolve();
  await page.locator('#notes article[data-saving]').waitFor({ state: 'detached' });
  await page.locator('#create-failures').getByText('等待保存的纯文本').waitFor();

  const note = page.locator('article[data-name="memos/n00"]');
  const archive = await hold('**/api/app/v1/notes/n00', 'PATCH', 'WRITE_CONFLICT');
  await menu(page, 'n00', '归档');
  await archive.requested.promise;
  await note.waitFor({ state: 'detached' });
  await page.locator('nav a[href="/archived"]').click();
  await note.waitFor();
  assert.equal((await page.evaluate(readNoteCache))[0].notes.find(item => item.name === 'memos/n00').state, 'NORMAL');
  archive.reply.resolve();
  await note.waitFor({ state: 'detached' });
  await page.locator('nav a[href="/"]').click();
  await note.getByText('笔记内容存在冲突。').waitFor();

  const deletion = await hold('**/api/app/v1/notes/n01', 'DELETE', 'WRITE_CONFLICT');
  const removed = page.locator('article[data-name="memos/n01"]');
  await menu(page, 'n01', '删除');
  await removed.getByRole('button', { name: '删除', exact: true }).click();
  await deletion.requested.promise;
  await removed.waitFor({ state: 'detached' });
  assert.ok((await page.evaluate(readNoteCache))[0].notes.some(item => item.name === 'memos/n01'));
  deletion.reply.resolve();
  await removed.getByText('笔记内容存在冲突。').waitFor();
});

test('sidebar keeps the compact calendar visible and buttons follow the three-tier slim paper hierarchy', async t => {
  const { page, url } = await fixture(t);
  await page.goto(url);
  await login(page);
  await page.locator('[data-name="memos/n00"]').waitFor();
  assert.equal(await page.locator('#search-panel').isVisible(), false);
  assert.equal(await page.locator('#sidebar-calendar').isVisible(), true);
  const calendar = await page.locator('#sidebar-calendar').boundingBox();
  const firstNav = await page.locator('.sidebar-nav a[href="/"]').boundingBox();
  assert.ok(firstNav.y > calendar.y + calendar.height, 'notes nav sits below the sidebar calendar');

  await menu(page, 'n00', '编辑');
  const editor = page.locator('form.editor');
  await replaceEditorText(editor.locator(editField), '验证按钮层级');
  const cancel = editor.getByRole('button', { name: '取消', exact: true });
  const save = editor.locator('button.save');
  const metrics = node => {
    const style = getComputedStyle(node);
    const rect = node.getBoundingClientRect();
    return {
      height: Math.round(rect.height),
      radius: style.borderRadius,
      bg: style.backgroundColor,
      clip: style.backgroundClip,
      borderWidth: style.borderTopWidth,
    };
  };
  assert.deepEqual(await cancel.evaluate(metrics), {
    height: 34, radius: '8px', bg: 'rgb(252, 251, 248)', clip: 'border-box', borderWidth: '1px',
  });
  assert.deepEqual(await save.evaluate(metrics), {
    height: 34, radius: '8px', bg: 'rgb(47, 93, 98)', clip: 'padding-box', borderWidth: '1px',
  });
  await cancel.click();
  const confirm = page.locator('dialog.leave-dialog');
  await confirm.waitFor({ state: 'visible' });
  assert.deepEqual(await confirm.getByRole('button', { name: '继续编辑', exact: true }).evaluate(metrics), {
    height: 34, radius: '8px', bg: 'rgb(252, 251, 248)', clip: 'border-box', borderWidth: '1px',
  });
  assert.deepEqual(await confirm.getByRole('button', { name: '放弃修改', exact: true }).evaluate(metrics), {
    height: 34, radius: '8px', bg: 'rgb(253, 243, 242)', clip: 'border-box', borderWidth: '1px',
  });
  await confirm.getByRole('button', { name: '放弃修改', exact: true }).click();
});
