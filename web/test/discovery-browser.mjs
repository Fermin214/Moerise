import { returningBrowser, syncFixture } from './browser-helpers.mjs';
import assert from 'node:assert/strict';
import http from 'node:http';
import { once } from 'node:events';
import { text as readRequestText } from 'node:stream/consumers';
import { pathToFileURL } from 'node:url';
import { test } from 'node:test';
import { createWebServer } from './fixture-server.mjs';

const runtime = process.env.MOERISE_PLAYWRIGHT_MODULE;
const { [process.env.MOERISE_PLAYWRIGHT_ENGINE || 'chromium']: browserType } = runtime ? await import(pathToFileURL(runtime).href) : await import('playwright');
const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aP9sAAAAASUVORK5CYII=', 'base64');
const card = page => page.locator('.discovery-note:visible');
const route = (page, path) => page.locator(`a[data-route][href="${path}"]`);
const syncFromFocus = page => page.evaluate(() => new Promise(resolve => {
  window.addEventListener('moerisesync', () => resolve(), { once: true });
  window.dispatchEvent(new Event('focus'));
}));
const until = async predicate => {
  for (let attempt = 0; attempt < 150 && !predicate(); attempt++) await new Promise(resolve => setTimeout(resolve, 20));
  assert.ok(predicate(), 'Expected request or cancellation');
};

async function listen(server) {
  server.listen(0, '127.0.0.1'); await once(server, 'listening');
  return `http://127.0.0.1:${server.address().port}`;
}

async function fixture(t, options = {}) {
  const notes = Array.from({ length: 110 }, (_, index) => ({
    name: `memos/n${index}`, content: `真实笔记 ${index}\n\n${index === 0 ? '完整正文段落\n\n'.repeat(90) : '第二段内容'}\n\n末尾文字 ${index}`,
    state: 'NORMAL', tags: ['原始标签'], source_hash: `hash-${index}`,
    create_time: '2026-10-19T18:00:00Z', attachments: [],
  }));
  notes[0].attachments.push({ name: 'attachments/image', filename: 'photo.png', type: 'image/png', size: png.length,
    content_url: '/api/app/v1/notes/n0/attachments/image/content' });
  const state = { notes, requests: [], aborts: [], pending: [], signedIn: false, embedding: true, reviewId: 'day', random: 0,
    reviewUnavailable: new Set(['memos/n3']) };
  const sync = syncFixture();
  const core = http.createServer(async (req, res) => {
    const url = new URL(req.url, 'http://localhost'), path = url.pathname.replace('/api/app/v1', '');
    const raw = await readRequestText(req);
    const body = raw ? JSON.parse(raw) : undefined;
    state.requests.push({ path, body, method: req.method });
    res.on('close', () => { if (!res.writableEnded) state.aborts.push(path); });
    const reply = (value, status = 200) => {
      const send = () => {
        if (res.destroyed) return;
        res.writeHead(status, { 'Content-Type': 'application/json' }); res.end(JSON.stringify(value));
      };
      if (state.hold === path) state.pending.push(send); else send();
    };
    const error = (code, status = 503) => reply({ error: { code, retryable: status >= 500 } }, status);
    const identity = { user: { name: 'users/1', display_name: '测试作者' }, csrf_token: 'token', timezone: 'Asia/Hong_Kong' };
    if (path === '/session' && req.method === 'POST') {
      state.signedIn = true; res.setHeader('Set-Cookie', 'session=discovery; HttpOnly; SameSite=Strict; Path=/');
    }
    if (!state.signedIn) return error('SESSION_UNAUTHORIZED', 401);
    if (path === '/session') return reply(identity);
    if (path === '/sync/notes') return reply(sync(url.searchParams, notes.filter(note => !state.reviewUnavailable.has(note.name))));
    if (path === '/notes' && req.method === 'POST') {
      const created = { ...notes[0], name: 'memos/created', content: body.content, source_hash: 'created',
        create_time: '2026-10-29T18:00:00Z', revision: 1, attachments: [] };
      notes.push(created);
      return reply(created, 201);
    }
    const index = notes.findIndex(note => path === `/notes/${note.name.slice(6)}`);
    if (index >= 0 && req.method === 'PATCH') {
      const prior = notes[index];
      const revision = (prior.revision || 0) + 1;
      notes[index] = { ...prior, content: body.content ?? prior.content, state: body.state ?? prior.state,
        source_hash: `${prior.source_hash}-${revision}`, revision };
      return reply(notes[index]);
    }
    if (index >= 0 && req.method === 'DELETE') {
      notes.splice(index, 1);
      res.writeHead(204); res.end(); return;
    }
    if (path === '/models') return state.modelError ? error(state.modelError) : reply({ embedding: { enabled: state.embedding } });
    if (path === '/reviews/daily') {
      return state.reviewError ? error(state.reviewError) : reply({ id: state.reviewId, date: state.reviewDate || '2026-10-30',
        timezone: identity.timezone, items: state.emptyReview ? [] : notes.slice(0, 6).map(note => state.reviewUnavailable.has(note.name) ?
          { name: note.name, unavailable: true } : { name: note.name, unavailable: false, note }) });
    }
    if (path === '/notes/n0/attachments/image/content') {
      res.writeHead(200, { 'Content-Type': 'image/png' }); res.end(png); return;
    }
    if (path === '/walks/start' || path === '/walks/next') {
      assert.equal(req.method, 'POST'); assert.equal(req.headers['x-csrf-token'], 'token'); assert.ok(req.headers.origin);
      const start = path.endsWith('/start'), visited = body.path || [];
      if (start && body.name && state.seedError) return error(state.seedError, state.seedError === 'WALK_ARCHIVED' ? 422 : 404);
      if (start && state.walkStartError) return error(state.walkStartError);
      if (!start && state.walkError) return error(state.walkError);
      if (state.technical) return reply({ mode: 'continue', path: visited, exhausted: false, warnings: ['RESOURCE_LIMIT'] });
      const normal = notes.filter(item => item.state === 'NORMAL' && !state.reviewUnavailable.has(item.name));
      const note = start ? (body.name ? normal.find(item => item.name === body.name) : normal[state.random++]) :
        !state.exhausted && visited.length < (state.walkLimit ?? Infinity) && normal.find(item => !visited.includes(item.name));
      return reply({ mode: start ? 'random' : 'continue', path: note ? [...visited, note.name] : visited,
        item: note ? { note } : null, exhausted: !note, warnings: [] });
    }
    error('NOT_FOUND', 404);
  });
  const coreOrigin = await listen(core);
  const probe = http.createServer(), url = await listen(probe);
  await new Promise(resolve => probe.close(resolve));
  const web = createWebServer({ coreOrigin, publicOrigin: url });
  web.listen(Number(new URL(url).port), '127.0.0.1'); await once(web, 'listening');
  let browser;
  t.after(async () => {
    state.pending.splice(0).forEach(send => send());
    await browser?.close();
    await Promise.all([web, core].map(server => new Promise(resolve => { server.close(resolve); server.closeAllConnections(); })));
  });
  browser = await browserType.launch({ headless: true, channel: process.env.MOERISE_PLAYWRIGHT_CHANNEL || undefined });
  const page = await browser.newPage({ locale: 'zh-CN', viewport: { width: 1360, height: 960 }, ...options });
  const errors = [];
  page.on('pageerror', error => errors.push(error.message));
  t.after(() => assert.deepEqual(errors, []));
  await returningBrowser(page);
  await page.clock.setFixedTime(new Date('2026-10-30T04:00:00Z'));
  async function login(path) {
    await page.goto(url + path);
    await page.locator('#username').fill('author'); await page.locator('#password').fill('password');
    await page.locator('#login').click(); await page.locator('#workspace').waitFor();
  }
  const requests = path => state.requests.filter(request => request.path === path);
  return { page, state, login, requests };
}

test('review keeps complete localized dates, long content, position controls and seeded walks', async t => {
  const { page, login, requests } = await fixture(t);
  await login('/review');
  await page.locator('.review-positions button').nth(5).waitFor();
  const note = card(page);
  assert.equal(await note.locator('time').textContent(), '2026年10月20日');
  assert.match(await note.innerText(), /末尾文字 0/);
  const image = note.locator('img');
  await image.scrollIntoViewIfNeeded();
  await page.waitForFunction(() => document.querySelector('.discovery-note img')?.naturalWidth > 0);
  assert.ok(await note.evaluate(node => node.scrollHeight > node.clientHeight));
  assert.equal(await note.evaluate(node => getComputedStyle(node).borderTopWidth), '0px');
  await page.keyboard.press('ArrowRight');
  await note.filter({ hasText: '末尾文字 1' }).waitFor();
  assert.equal(await page.locator('.review-stack > article').count(), 1);
  assert.equal(await note.evaluate(node => getComputedStyle(node).opacity), '1');
  await page.waitForFunction(() => {
    const heading = document.querySelector('.discovery-heading').getBoundingClientRect();
    const body = document.querySelector('.discovery-note:not([hidden]) .reading-piece').getBoundingClientRect();
    return Math.abs(heading.left - body.left) < 0.5;
  });
  assert.deepEqual(await note.evaluate(node => {
    const left = selector => document.querySelector(selector).getBoundingClientRect().left;
    const body = node.querySelector('.reading-piece').getBoundingClientRect().left;
    return [Math.abs(left('.discovery-heading') - body) < 0.5, Math.abs(left('.discovery-controls') - body) < 0.5,
      getComputedStyle(node.querySelector('.note-content')).fontSize];
  }), [true, true, '18px']);
  assert.ok(Math.abs(await note.evaluate(node => {
    const viewport = node.getBoundingClientRect(), piece = node.querySelector('.reading-piece').getBoundingClientRect();
    const style = getComputedStyle(node), top = parseFloat(style.paddingTop), bottom = parseFloat(style.paddingBottom);
    return (piece.top - viewport.top - top) / (viewport.height - piece.height - top - bottom);
  }) - .48) < .01);
  await note.locator('.note-content').evaluate(content => {
    const selection = window.getSelection(), range = document.createRange();
    range.selectNodeContents(content); selection.removeAllRanges(); selection.addRange(range);
  });
  await page.keyboard.press('ArrowRight');
  assert.match(await note.innerText(), /末尾文字 1/);
  await page.evaluate(() => window.getSelection().removeAllRanges());
  await page.keyboard.press('ArrowLeft');
  await note.filter({ hasText: '末尾文字 0' }).waitFor();
  await page.getByRole('button', { name: '第 4 / 6 条' }).click();
  await note.filter({ hasText: '已不存在或无法访问' }).waitFor();
  await page.getByRole('button', { name: '第 6 / 6 条' }).click();
  await page.getByRole('button', { name: '从这条漫步' }).click();
  await note.filter({ hasText: '末尾文字 5' }).waitFor();
  assert.deepEqual(requests('/walks/start').filter(request => request.body.name).map(request => request.body), [{ name: 'memos/n5' }]);
  await note.getByRole('button', { name: '#原始标签' }).click();
  await page.waitForURL(value => value.pathname === '/' && value.searchParams.get('tag') === '原始标签');
});

test('walk starts automatically, replays silently, and new path resets the cursor and scroll', async t => {
  const { page, login, requests } = await fixture(t, { locale: 'en-US', viewport: { width: 390, height: 780 } });
  await login('/walk');
  const note = card(page);
  await note.filter({ hasText: '末尾文字 0' }).waitFor();
  assert.equal(await note.locator('time').textContent(), 'Oct 20, 2026');
  assert.equal(requests('/notes').length, 0);
  assert.equal(await page.locator('.walk-start,.walk-trail').count(), 0);
  const controls = page.locator('.discovery-controls');
  const position = await controls.boundingBox();
  assert.ok(position.y + position.height > 750 && position.y + position.height <= 781);
  await note.evaluate(node => { node.scrollTop = node.scrollHeight; });
  await page.getByRole('button', { name: 'Continue walk' }).click();
  await note.filter({ hasText: '末尾文字 1' }).waitFor();
  assert.equal(await note.evaluate(node => node.scrollTop), 0);
  await page.keyboard.press('ArrowLeft');
  await note.filter({ hasText: '末尾文字 0' }).waitFor();
  await controls.getByText('Step 1', { exact: true }).waitFor();
  const advances = requests('/walks/next').length;
  await page.keyboard.press('ArrowRight');
  await note.filter({ hasText: '末尾文字 1' }).waitFor();
  assert.ok(requests('/walks/next').slice(advances).every(request => request.body.path.length === 2));
  assert.deepEqual(requests('/walks/next')[0].body.path, ['memos/n0']);
  await page.getByRole('button', { name: 'New path' }).click();
  await controls.getByText('Step 1', { exact: true }).waitFor();
  await page.keyboard.press('ArrowLeft');
  assert.deepEqual(requests('/walks/start').map(request => request.body), [{}, {}]);
  await controls.getByText('Step 1', { exact: true }).waitFor();
});

test('walk configuration, technical errors, interruption and exhaustion stay on the reading page', async t => {
  const { page, state, login, requests } = await fixture(t, { reducedMotion: 'reduce' });
  state.modelError = 'INDEX_NOT_READY';
  await login('/walk');
  const retry = page.getByRole('button', { name: '重试', exact: true });
  await retry.waitFor();
  state.modelError = null; state.embedding = false;
  await retry.click(); await page.getByRole('link', { name: '打开设置' }).waitFor();
  assert.equal(requests('/walks/start').length, 0);
  state.embedding = true; state.technical = true;
  await page.reload(); await retry.waitFor();
  state.technical = false; state.exhausted = true;
  await retry.click(); await card(page).waitFor();
  await page.getByRole('button', { name: '继续漫步' }).click();
  await page.getByText('能走的路都走完了。').waitFor();
  assert.ok(await page.getByRole('button', { name: '继续漫步' }).isDisabled());
  state.hold = '/walks/start';
  await page.getByRole('button', { name: '换一条路' }).click();
  await until(() => state.pending.length > 0);
  await route(page, '/review').click();
  await until(() => state.aborts.includes('/walks/start'));
  await page.locator('.review-positions').waitFor();
  state.pending.splice(0).forEach(send => send());
  assert.equal(await page.locator('.walk-page').count(), 0);
});

test('review and walk refresh missing or older replica entries before reading', async t => {
  const { page, login, state, requests } = await fixture(t);
  state.reviewError = state.walkStartError = 'INDEX_NOT_READY';
  await page.addInitScript(() => window.addEventListener('moerisesync', () => {
    document.body.dataset.synced = 'true';
  }, { once: true }));
  await login('/');
  await page.locator('body[data-synced="true"]').waitFor();
  await until(() => requests('/reviews/daily').length === 1 && requests('/walks/start').length === 1);
  assert.equal(await page.locator('#workspace [role="alert"]:visible').count(), 0);
  state.reviewError = state.walkStartError = null;
  const added = { ...state.notes[1], name: 'memos/external-review', revision: 1, source_hash: 'external-review',
    content: '另一端新增的回顾正文' };
  state.notes.unshift(added);
  async function check(path, content) {
    state.hold = '/sync/notes';
    await route(page, path).click();
    await until(() => state.pending.length === 1);
    assert.equal(await page.getByText('这条笔记已不存在或无法访问。', { exact: true }).count(), 0);
    assert.equal(await card(page).filter({ hasText: content }).count(), 0);
    state.hold = null;
    state.pending.shift()();
    await card(page).getByText(content, { exact: true }).waitFor();
  }
  await check('/review', added.content);
  await route(page, '/').click();
  const updated = state.notes[2];
  updated.content = '另一端更新的漫步正文';
  updated.source_hash = 'external-walk';
  updated.revision = 2;
  state.random = 2;
  await check('/walk', updated.content);
});

test('review and walk recheck the required note after an older in-flight replica snapshot', async t => {
  const { page, login, state, requests } = await fixture(t);
  state.reviewError = state.walkStartError = 'INDEX_NOT_READY';
  await page.clock.install();
  await page.addInitScript(() => window.addEventListener('moerisesync', () => {
    document.body.dataset.synced = 'true';
  }, { once: true }));
  await login('/');
  await page.locator('body[data-synced="true"]').waitFor();
  await until(() => requests('/reviews/daily').length === 1 && requests('/walks/start').length === 1);
  state.reviewError = state.walkStartError = null;
  for (const path of ['/review', '/walk']) {
    const reads = requests('/sync/notes').length;
    state.hold = '/sync/notes';
    await page.clock.fastForward(30_100);
    await until(() => state.pending.length === 1);
    const updated = state.notes[0];
    updated.revision = (updated.revision || 0) + 1;
    updated.source_hash = `new-${updated.revision}`;
    updated.content = path === '/review' ? '回顾等待的新版本' : '漫步等待的新版本';
    const readingRequest = page.waitForResponse(`**/api/app/v1/${path === '/review' ? 'reviews/daily' : 'walks/start'}`);
    await route(page, path).click();
    await (await readingRequest).finished();
    assert.equal(requests('/sync/notes').length, reads + 1);
    state.hold = null;
    state.pending.shift()();
    await card(page).getByText(updated.content, { exact: true }).waitFor();
    assert.equal(requests('/sync/notes').length, reads + 2);
    await route(page, '/').click();
  }
});

for (const [path, action] of [['/review', '下一条'], ['/walk', '继续漫步']]) {
  test(`${path} retains keyboard focus when a silent response updates the reading note`, async t => {
    const { page, login, state } = await fixture(t);
    await page.clock.install();
    await login(path);
    await card(page).getByText('末尾文字 0', { exact: true }).waitFor();
    const next = page.getByRole('button', { name: action, exact: true });
    const previous = await next.elementHandle();
    const updated = state.notes[0];
    updated.revision = 1;
    updated.source_hash = 'reading-update';
    updated.content = '阅读控件失焦后更新正文';
    state.hold = '/sync/notes';
    await page.clock.fastForward(30_100);
    await until(() => state.pending.length === 1);
    await next.focus();
    const response = page.waitForResponse('**/api/app/v1/sync/notes?*');
    state.hold = null;
    state.pending.shift()();
    await (await response).finished();
    const hasFocus = () => previous.evaluate(node => node === document.activeElement);
    assert.equal(await hasFocus(), true);
    assert.equal(await card(page).getByText(updated.content, { exact: true }).count(), 0);
    await next.blur();
    await card(page).getByText(updated.content, { exact: true }).waitFor();
  });
}

test('a fresh review response syncs deleted notes out of the replica', async t => {
  const { page, login, state, requests } = await fixture(t);
  await login('/review');
  const oldBody = card(page).getByText('末尾文字 0', { exact: true });
  await oldBody.waitFor();
  await route(page, '/').first().click();
  await syncFromFocus(page);
  const reads = requests('/sync/notes').length;
  state.reviewUnavailable.add('memos/n0');
  state.hold = '/sync/notes';
  await route(page, '/review').click();
  await until(() => state.pending.length === 1);
  assert.equal(requests('/reviews/daily').length, 2);
  assert.equal(requests('/sync/notes').length, reads + 1);
  state.hold = null;
  state.pending.shift()();
  await card(page).getByText('这条笔记已不存在或无法访问。', { exact: true }).waitFor();
  assert.equal(await oldBody.count(), 0);
});

test('discovery warms after sign-in and preserves reading position through note writes', async t => {
  const { page, login, state, requests } = await fixture(t);
  state.notes[0].create_time = '2026-10-28T18:00:00Z';
  state.notes[1].create_time = '2026-10-27T18:00:00Z';
  const warmed = ['reviews/daily', 'walks/start'].map(endpoint =>
    page.waitForResponse(response => response.url().endsWith(`/${endpoint}`) && response.ok()));
  await login('/');
  await Promise.all(warmed);
  const reading = card(page);
  const step = page.locator('.walk-step');
  const open = path => route(page, path).first().click();
  await open('/review');
  await page.getByRole('button', { name: '第 2 / 6 条' }).click();
  await reading.getByText('末尾文字 1', { exact: true }).waitFor();
  assert.equal(requests('/reviews/daily').length, 1);
  await open('/walk');
  await page.getByRole('button', { name: '继续漫步' }).click();
  await step.filter({ hasText: /^第 2 步$/ }).waitFor();
  await open('/');

  await page.locator('#content').fill('预热后新建');
  await page.locator('#save').click();
  await page.locator('#notes').getByText('预热后新建', { exact: true }).waitFor();
  const note = page.locator('[data-name="memos/n1"]');
  const action = async (target, name) => {
    await target.getByRole('button', { name: '更多操作' }).click();
    await target.getByRole('menuitem', { name, exact: true }).click();
  };
  await action(note, '编辑');
  await page.getByRole('textbox', { name: '编辑笔记内容' }).fill('已修改的漫步正文');
  await page.locator('form.editor').getByRole('button', { name: '保存', exact: true }).click();
  await note.getByText('已修改的漫步正文', { exact: true }).waitFor();
  await open('/review');
  await reading.getByText('已修改的漫步正文', { exact: true }).waitFor();
  assert.equal(await page.getByRole('button', { name: '第 2 / 6 条' }).getAttribute('aria-pressed'), 'true');
  await page.evaluate(() => new MutationObserver(records => {
    if (records.some(record => [...record.addedNodes].some(node => node.textContent.includes('翻找中…')))) {
      document.body.dataset.walkLoading = 'true';
    }
  }).observe(document.querySelector('#workspace'), { childList: true, subtree: true }));
  await open('/walk');
  await reading.getByText('已修改的漫步正文', { exact: true }).waitFor();
  await step.filter({ hasText: /^第 2 步$/ }).waitFor();
  assert.equal(await page.locator('body').getAttribute('data-walk-loading'), null);

  await open('/');
  await action(note, '归档');
  await note.waitFor({ state: 'detached' });
  await open('/walk');
  await reading.getByText('末尾文字 0', { exact: true }).waitFor();
  assert.equal(requests('/walks/start').length, 1);
  await open('/');
  const first = page.locator('[data-name="memos/n0"]');
  await action(first, '删除');
  await first.getByRole('button', { name: '删除', exact: true }).click();
  await first.waitFor({ state: 'detached' });
  await open('/walk');
  await step.filter({ hasText: /^第 1 步$/ }).waitFor();
  assert.equal(requests('/walks/start').length, 2);
  assert.equal(requests('/models').length, 1);
});

test('walk updates externally changed embedding settings without flashing on cached navigation', async t => {
  const { page, login, state, requests } = await fixture(t);
  const disabled = page.getByText('请在设置中启用 Embedding，再开始漫步。');
  const modelsRead = () => page.waitForResponse(response => response.url().endsWith('/models') && response.ok());
  state.embedding = false;
  const warmed = modelsRead();
  await login('/');
  await (await warmed).finished();
  const firstCheck = modelsRead();
  await route(page, '/walk').click();
  await disabled.waitFor();
  await (await firstCheck).finished();
  await route(page, '/').first().click();

  state.embedding = true;
  state.hold = '/models';
  await route(page, '/walk').click();
  await disabled.waitFor();
  await until(() => state.pending.length === 1);
  state.hold = null;
  state.pending.shift()();
  const reading = card(page).filter({ hasText: '末尾文字 0' });
  await reading.waitFor();
  const modelReads = requests('/models').length;
  await route(page, '/').first().click();
  await route(page, '/walk').click();
  await reading.waitFor();
  assert.equal(requests('/models').length, modelReads);

  state.embedding = false;
  state.hold = '/models';
  await syncFromFocus(page);
  await until(() => state.pending.length === 1);
  assert.equal(await reading.isVisible(), true);
  assert.equal(await page.getByText('翻找中…', { exact: true }).count(), 0);
  state.pending.shift()();
  await disabled.waitFor();
  assert.equal(await reading.count(), 0);
});

test('exhausted walk can continue after its archived tail disappears from history', async t => {
  const { page, login, state, requests } = await fixture(t);
  state.walkLimit = 2;
  await login('/walk');
  const next = page.getByRole('button', { name: '继续漫步' });
  const reading = card(page);
  await next.click();
  await reading.getByText('末尾文字 1', { exact: true }).waitFor();
  await next.click();
  await page.getByText('能走的路都走完了。').waitFor();
  assert.equal(await next.isDisabled(), true);
  await page.keyboard.press('ArrowLeft');
  await reading.getByText('末尾文字 0', { exact: true }).waitFor();
  const readsBeforeArchive = requests('/walks/next').length;
  const archived = state.notes[1];
  state.notes[1] = { ...archived, state: 'ARCHIVED', source_hash: 'archived', revision: 2 };
  state.walkLimit = undefined;
  await syncFromFocus(page);
  await next.click();
  await reading.getByText('末尾文字 2', { exact: true }).waitFor();
  assert.deepEqual(requests('/walks/next')[readsBeforeArchive].body.path, ['memos/n0']);
});

test('continuing a walk replaces an archived prefetched candidate within the same turn', async t => {
  const { page, login, state, requests } = await fixture(t);
  const prefetch = page.waitForResponse(response => response.url().endsWith('/walks/next') && response.ok());
  await login('/walk');
  const reading = card(page);
  const current = reading.getByText('末尾文字 0', { exact: true });
  await current.waitFor();
  const response = await prefetch;
  assert.equal((await response.json()).item.note.name, 'memos/n1');
  const archived = state.notes[1];
  state.notes[1] = { ...archived, state: 'ARCHIVED', source_hash: 'archived', revision: 2 };
  await syncFromFocus(page);

  state.hold = '/walks/next';
  const next = page.getByRole('button', { name: '继续漫步' });
  await next.click();
  await until(() => state.pending.length === 1);
  assert.equal(await next.isDisabled(), true);
  assert.equal(await current.isVisible(), true);
  assert.equal(await page.locator('.walk-page [role="alert"]').count(), 0);
  state.hold = null;
  state.pending.shift()();
  await reading.getByText('末尾文字 2', { exact: true }).waitFor();
  assert.deepEqual(requests('/walks/next').filter(request => request.body.name === 'memos/n0').map(request => request.body.path),
    [['memos/n0'], ['memos/n0']]);
});

test('the first visit to a warmed review reads a restored note from the hydrated replica', async t => {
  const { page, login, state, requests } = await fixture(t);
  state.reviewUnavailable.add('memos/n0');
  const warmed = page.waitForResponse(response => response.url().endsWith('/reviews/daily') && response.ok());
  await login('/');
  await (await warmed).finished();
  state.notes[0] = { ...state.notes[0], content: '从回收站恢复的正文', source_hash: 'restored', revision: 2,
    create_time: '2026-10-29T18:00:00Z' };
  state.reviewUnavailable.delete('memos/n0');
  await syncFromFocus(page);
  await page.locator('#notes').getByText('从回收站恢复的正文', { exact: true }).waitFor();
  await route(page, '/review').click();
  await card(page).getByText('从回收站恢复的正文', { exact: true }).waitFor();
  assert.equal(requests('/reviews/daily').length, 1);
});

test('review keeps cached position on same-day return and distinguishes an empty batch from an error', async t => {
  const { page, state, login } = await fixture(t);
  state.reviewError = 'UPSTREAM_UNAVAILABLE';
  await login('/review');
  const retry = page.getByRole('button', { name: '重试', exact: true });
  await retry.waitFor();
  state.reviewError = null; state.emptyReview = true;
  await retry.click();
  await page.getByText('今天没有可回顾的旧笔记。').waitFor();
  assert.equal(await page.locator('.review-positions').count(), 0);
  state.emptyReview = false;
  await page.reload();
  await page.getByRole('button', { name: '第 2 / 6 条' }).click();
  await route(page, '/').first().click();
  state.reviewError = 'UPSTREAM_UNAVAILABLE';
  await route(page, '/review').click();
  await retry.waitFor();
  await card(page).filter({ hasText: '末尾文字 1' }).waitFor();
  state.reviewError = null; state.reviewId = 'new-day';
  await retry.click();
  await card(page).filter({ hasText: '末尾文字 0' }).waitFor();
});

test('walking past 100 steps keeps the full visited path and can still replay both directions', { timeout: 60_000 }, async t => {
  const { page, login, state, requests } = await fixture(t, { reducedMotion: 'reduce' });
  await login('/walk');
  const step = page.locator('.walk-step'), next = page.getByRole('button', { name: '继续漫步' });
  await step.filter({ hasText: /^第 1 步$/ }).waitFor();
  for (let index = 2; index <= 102; index++) {
    await next.click();
    await step.filter({ hasText: new RegExp(`^第 ${index} 步$`) }).waitFor();
  }
  assert.deepEqual(requests('/walks/next').find(request => request.body.path.length === 101).body.path,
    state.notes.filter(note => !state.reviewUnavailable.has(note.name)).slice(0, 101).map(note => note.name));
  await page.keyboard.press('ArrowLeft'); await step.filter({ hasText: /^第 101 步$/ }).waitFor();
  await page.keyboard.press('ArrowRight'); await step.filter({ hasText: /^第 102 步$/ }).waitFor();
});

test('a removed or archived walk seed can be replaced without retrying the same note', async t => {
  const { page, state, login, requests } = await fixture(t);
  state.seedError = 'SOURCE_NOT_FOUND';
  await login('/walk?name=memos%2Fn99');
  const newPath = page.getByRole('button', { name: '换一条路' });
  await newPath.waitFor();
  assert.equal(await page.getByRole('button', { name: '重试', exact: true }).count(), 0);
  await newPath.click();
  await card(page).filter({ hasText: '末尾文字 0' }).waitFor();
  assert.deepEqual(requests('/walks/start').map(request => request.body), [{ name: 'memos/n99' }, {}]);
  state.seedError = 'WALK_ARCHIVED';
  await page.reload(); await newPath.waitFor(); await newPath.click();
  await card(page).filter({ hasText: '末尾文字 1' }).waitFor();
});

test('touch reading cancels short swipes and keeps one opaque card with reduced motion', async t => {
  const { page, login } = await fixture(t, { viewport: { width: 390, height: 780 }, hasTouch: true });
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await login('/review');
  const reading = card(page), step = page.locator('.walk-step');
  function swipe(deltaX, deltaY, select = false, startX = 170, nativeScroll = false) {
    return reading.evaluate((node, { deltaX, deltaY, select, startX, nativeScroll }) => {
      const target = node.querySelector('.note-content p');
      if (select) {
        const selection = window.getSelection(), range = document.createRange();
        range.selectNodeContents(target); selection.removeAllRanges(); selection.addRange(range);
      }
      function fire(type, x, y, cancelable = true) {
        const point = { clientX: x, clientY: y, identifier: 1 };
        const event = new Event(type, { bubbles: true, cancelable });
        Object.defineProperties(event, { touches: { value: type === 'touchend' ? [] : [point] }, changedTouches: { value: [point] } });
        target.dispatchEvent(event);
        return event.defaultPrevented;
      }
      fire('touchstart', startX, 120);
      if (nativeScroll) fire('touchmove', startX, 128, false);
      const intercepted = fire('touchmove', startX + deltaX, 120 + deltaY, !nativeScroll);
      if (node !== document.querySelector('.discovery-note') || getComputedStyle(node).transform !== 'none') {
        throw new Error('Reading card moved before release');
      }
      fire('touchend', startX + deltaX, 120 + deltaY);
      if (select) window.getSelection().removeAllRanges();
      return intercepted;
    }, { deltaX, deltaY, select, startX, nativeScroll });
  }
  await reading.filter({ hasText: '末尾文字 0' }).waitFor();
  assert.equal(await swipe(-26, 4), true);
  assert.match(await reading.innerText(), /末尾文字 0/);
  assert.equal(await swipe(-130, 4), true);
  await reading.filter({ hasText: '末尾文字 1' }).waitFor();
  assert.equal(await page.locator('.review-stack > article').count(), 1);
  assert.equal(await reading.evaluate(node => getComputedStyle(node).opacity), '1');
  await page.getByRole('button', { name: '从这条漫步' }).click();
  await step.filter({ hasText: '第 1 步' }).waitFor();
  assert.equal(await swipe(-130, 4), true);
  await step.filter({ hasText: '第 2 步' }).waitFor();
  assert.equal(await swipe(26, 4), true);
  assert.equal(await swipe(5, 120), false);
  assert.equal(await swipe(0, 0), false);
  assert.equal(await swipe(130, 4, true), false);
  assert.equal(await swipe(130, 45, false, 170, true), false);
  assert.equal(await step.textContent(), '第 2 步');
  assert.equal(await swipe(130, 4, false, 16), true);
  await step.filter({ hasText: '第 1 步' }).waitFor();
  assert.equal(await page.locator('.navigation-dialog[open]').count(), 0);
  assert.equal(await swipe(-130, 4), true);
  await step.filter({ hasText: '第 2 步' }).waitFor();
});
