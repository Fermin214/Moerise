import assert from 'node:assert/strict';
import http from 'node:http';
import { once } from 'node:events';
import { readFile } from 'node:fs/promises';
import { pathToFileURL } from 'node:url';
import { test } from 'node:test';
import { returningBrowser, setUILanguage, syncFixture } from './browser-helpers.mjs';
import { boughFixture } from './bough-fixture.mjs';
import { flowerRadius } from '../src/bough-scene.js';
import { createWebServer } from './fixture-server.mjs';

const runtime = process.env.MOERISE_PLAYWRIGHT_MODULE;
const { [process.env.MOERISE_PLAYWRIGHT_ENGINE || 'chromium']: browserType } = runtime ? await import(pathToFileURL(runtime).href) : await import('playwright');

async function fixture(t, { colorScheme = 'light', width = 1360, height = 960, data = boughFixture(), language = 'zh-CN',
  bodies = {}, attachments = {}, reducedMotion = 'reduce' } = {}) {
  const notes = data.points.map(point => ({ name: point.name, content: bodies[point.name] ?? point.excerpt, state: 'NORMAL',
    tags: point.tags.map(tag => tag.replace(/^#/, '')),
    source_hash: point.source_hash, create_time: point.create_time, attachments: attachments[point.name] ?? [] }));
  const sync = syncFixture();
  const state = { map: data, notes };
  const core = http.createServer((req, res) => {
    const url = new URL(req.url, 'http://localhost'), path = url.pathname;
    const json = (value, status = 200) => {
      res.writeHead(status, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
      res.end(JSON.stringify(value));
    };
    if (path === '/api/app/v1/capabilities') {
      json({ version: '0.5.1', notes: 'ready', telemetry: { schema: 1, allowed: false } });
    } else if (path === '/api/app/v1/session') {
      if (req.method === 'POST') {
        res.setHeader('Set-Cookie', 'session=map; HttpOnly; SameSite=Strict; Path=/');
      } else if (!req.headers.cookie?.includes('session=map')) {
        json({ error: { code: 'SESSION_UNAUTHORIZED' } }, 401); return;
      }
      json({ user: { name: 'users/1', display_name: '作者' }, csrf_token: 'csrf', timezone: 'Asia/Hong_Kong', stargazing_enabled: true });
    } else if (path === '/api/app/v1/map') json(state.map);
    else if (path === '/api/app/v1/sync/notes') json(sync(url.searchParams, notes));
    else if (path === '/api/app/v1/models') json({ embedding: { enabled: false } });
    else if (path === '/api/app/v1/reviews/daily') json({ date: '2026-12-02', timezone: 'Asia/Hong_Kong', items: [] });
    else json({ error: { code: 'NOT_FOUND' } }, 404);
  });
  core.listen(0, '127.0.0.1');
  await once(core, 'listening');
  const probe = http.createServer();
  probe.listen(0, '127.0.0.1');
  await once(probe, 'listening');
  const port = probe.address().port;
  await new Promise(resolve => probe.close(resolve));
  const url = `http://127.0.0.1:${port}`;
  const web = createWebServer({ coreOrigin: `http://127.0.0.1:${core.address().port}`, publicOrigin: url });
  web.listen(port, '127.0.0.1');
  await once(web, 'listening');
  let browser;
  t.after(async () => {
    await browser?.close();
    for (const server of [web, core]) await new Promise(resolve => { server.close(resolve); server.closeAllConnections(); });
  });
  browser = await browserType.launch({ headless: true, channel: process.env.MOERISE_PLAYWRIGHT_CHANNEL || undefined });
  const context = await browser.newContext({ locale: language, colorScheme, viewport: { width, height }, reducedMotion });
  const page = await context.newPage(), errors = [];
  if (reducedMotion === 'no-preference') await page.clock.install();
  await returningBrowser(page);
  page.on('pageerror', error => errors.push(error.message));
  t.after(() => assert.deepEqual(errors, []));
  await page.goto(url + '/map');
  await setUILanguage(page, language);
  await page.locator('#username').fill('owner');
  await page.locator('#password').fill('fixture-pass');
  await page.locator('#login').click();
  await page.locator('#map-field').waitFor();
  return { state, page, url };
}

const field = page => page.locator('#map-field');
const point = (page, index) => page.locator(`.bough-point[data-note="memos/n${index}"]`);
const year = (page, value) => page.locator(`[data-year="${value}"]`);
const reader = page => page.locator('.map-reader');
const ready = page => page.locator('#map-field[data-rendered="true"]').waitFor();

async function assertPaperEdges(page) {
  const { expected, corners, alpha } = await page.locator('.map-canvas').evaluate(canvas => {
    const paper = getComputedStyle(canvas).getPropertyValue('--paper').trim().slice(1);
    const expected = [0, 2, 4].map(offset => parseInt(paper.slice(offset, offset + 2), 16));
    const context = canvas.getContext('2d');
    const corners = [[0, 0], [canvas.width - 1, 0], [0, canvas.height - 1], [canvas.width - 1, canvas.height - 1]]
      .map(([x, y]) => Array.from(context.getImageData(x, y, 1, 1).data).slice(0, 3));
    return { expected, corners, alpha: context.getContextAttributes().alpha };
  });
  assert.equal(alpha, true);
  for (const corner of corners) assert.deepEqual(corner, expected);
}

async function screenPosition(page, point) {
  return page.evaluate(({ x, y }) => {
    const rect = document.querySelector('.map-canvas').getBoundingClientRect(), view = history.state.mapView;
    return { x: rect.left + rect.width / 2 + (x - view.x) * view.scale * view.squeeze,
      y: rect.top + rect.height / 2 + (y - view.y) * view.scale };
  }, point);
}

test('paper, LOD, year focus, keyboard reader and a hidden cross-year echo share one view', async t => {
  const { page, state } = await fixture(t);
  await ready(page);
  assert.deepEqual(await page.locator('nav.sidebar-nav a').allTextContents(), ['随笔', '回顾', '漫步', '折枝', '归档']);
  assert.equal(await page.title(), 'Moerise');
  await assertPaperEdges(page);
  assert.equal(await point(page, 2).count(), 0);
  const hidden = await screenPosition(page, state.map.points[2]);
  await page.mouse.click(hidden.x, hidden.y);
  assert.equal(await reader(page).isVisible(), false);
  const source = await screenPosition(page, state.map.points[0]);
  await page.mouse.move(source.x, source.y);
  await page.locator('.map-preview').filter({ hasText: '<img' }).waitFor();
  assert.equal(await page.locator('.map-preview img').count(), 0);
  await year(page, 2023).click();
  await point(page, 2).waitFor({ state: 'attached' });
  assert.equal(await point(page, 3).count(), 0);
  await field(page).focus();
  await page.keyboard.press('Tab');
  await page.waitForFunction(() => document.activeElement?.dataset.note === 'memos/n0');
  await page.keyboard.press('Enter');
  await reader(page).getByRole('heading', { name: '岁月回响' }).waitFor();
  assert.equal(await reader(page).locator('img').count(), 0);
  assert.equal(await page.evaluate(() => window.boughInjected), undefined);
  await reader(page).getByRole('button', { name: '跨年回响的正文' }).click();
  await page.waitForFunction(() => history.state.mapView.selected === 'memos/n1' && document.querySelector('#map-field').dataset.lod === '2');
  assert.equal(await year(page, 'all').getAttribute('aria-pressed'), 'true');
  await page.keyboard.press('Escape');
  await reader(page).waitFor({ state: 'hidden' });
  await page.waitForFunction(() => document.activeElement?.dataset.note === 'memos/n1');
  await page.keyboard.press('Tab');
  await page.waitForFunction(() => document.activeElement?.dataset.note === 'memos/n2');
  const reset = page.getByRole('button', { name: '全图复位', includeHidden: true });
  await reset.waitFor();
  await page.keyboard.press('Home');
  await page.waitForFunction(() => document.querySelector('#map-field').dataset.lod === '0');
  await reset.waitFor({ state: 'hidden' });
  state.map = { ...state.map, layout_version: 'd'.repeat(64), layout_frame: 'c'.repeat(64) };
  await field(page).press('r');
  await page.waitForFunction(() => history.state.mapView.frame === 'c'.repeat(64));
});

test('1080px Bough keeps its floating reader and refreshes it after keeping a note', async t => {
  const { page, state } = await fixture(t, { width: 1080, height: 680 });
  await ready(page);
  const position = await screenPosition(page, state.map.points[0]);
  await page.mouse.click(position.x, position.y);
  const card = reader(page), more = card.getByRole('button', { name: '更多操作' });
  const menu = card.getByRole('menu');
  await card.waitFor();
  const [bounds, canvas] = await Promise.all([card.boundingBox(), field(page).boundingBox()]);
  assert.ok(bounds.y < canvas.y + 60 && bounds.x > canvas.x + canvas.width / 2);
  assert.equal(await card.evaluate(node => node === document.activeElement && getComputedStyle(node).outlineStyle === 'none'), true);
  assert.equal(await card.locator('.map-note').getByRole('button', { name: '打开笔记' }).count(), 0);
  await page.keyboard.press('Tab');
  assert.equal(await more.evaluate(node => node === document.activeElement), true);
  await page.keyboard.press('Enter');
  await card.getByRole('menuitem', { name: '珍藏', exact: true }).waitFor();
  await page.keyboard.press('Escape');
  await menu.waitFor({ state: 'hidden' });
  assert.equal(await card.isVisible(), true);
  assert.equal(await more.evaluate(node => node === document.activeElement), true);
  let rejectOnce = true;
  await page.route('**/api/app/v1/notes/n0', async route => {
    assert.equal(route.request().method(), 'PATCH');
    assert.ok(route.request().headers()['idempotency-key']);
    assert.deepEqual(route.request().postDataJSON(), { pinned: true, source_hash: state.notes[0].source_hash });
    if (rejectOnce) {
      rejectOnce = false;
      await route.fulfill({ status: 503, json: { error: { code: 'SOURCE_UNAVAILABLE' } } });
      return;
    }
    state.notes[0].pinned = true;
    state.notes[0].source_hash = 'kept-n0';
    state.map = { ...state.map, layout_version: '9'.repeat(64), projection_revision: 4 };
    await route.fulfill({ json: state.notes[0] });
  });
  await more.click();
  await card.getByRole('menuitem', { name: '珍藏', exact: true }).click();
  await page.locator('.snackbar').waitFor();
  await more.click();
  const refresh = page.waitForResponse(response => response.url().endsWith('/api/app/v1/map') && response.ok());
  await card.getByRole('menuitem', { name: '珍藏', exact: true }).click();
  await refresh;
  await more.click();
  await card.getByRole('menuitem', { name: '取消珍藏' }).waitFor();
  await page.keyboard.press('Escape');
  await menu.waitFor({ state: 'hidden' });
  assert.equal(await card.isVisible(), true);
  assert.equal(await more.evaluate(node => node === document.activeElement), true);
  await page.keyboard.press('Escape');
  await card.waitFor({ state: 'hidden' });
  assert.equal(await point(page, 0).evaluate(node => node === document.activeElement), true);
});

test('fullscreen Bough shows a keep conflict and closes the menu when refresh removes its note', async t => {
  const { page, state } = await fixture(t, { width: 1080, height: 680 });
  await ready(page);
  const position = await screenPosition(page, state.map.points[0]);
  await page.mouse.click(position.x, position.y);
  const card = reader(page), more = card.getByRole('button', { name: '更多操作' });
  await card.locator('.map-note').waitFor();
  await page.getByRole('button', { name: '全屏预览' }).click();
  const fullscreen = page.locator('.map-page:fullscreen');
  await fullscreen.waitFor();
  await page.route('**/api/app/v1/notes/n0', route => route.fulfill({
    status: 409, json: { error: { code: 'SOURCE_CHANGED' } },
  }), { times: 1 });
  await more.click();
  await card.getByRole('menuitem', { name: '珍藏', exact: true }).click();
  const refresh = fullscreen.locator('.snackbar').getByRole('button', { name: '刷新笔记' });
  const requested = Promise.withResolvers(), release = Promise.withResolvers();
  await page.route('**/api/app/v1/sync/notes?*', async route => {
    requested.resolve();
    await release.promise;
    await route.continue();
  }, { times: 1 });
  try {
    await refresh.click();
    await requested.promise;
    await more.press('Enter');
    await card.getByRole('menuitem', { name: '珍藏', exact: true }).and(page.locator(':focus')).waitFor();
    state.notes.splice(0, 1);
    release.resolve();
    await card.getByText('这条笔记已不存在或无法访问。').waitFor();
    assert.equal(await more.isHidden(), true);
    assert.equal(await card.getByRole('menu').count(), 0);
    assert.equal(await card.evaluate(node => node === document.activeElement), true);
  } finally { release.resolve(); }
});

test('Escape closes the fullscreen Bough gallery before closing the reader', async t => {
  const images = ['first.png', 'second.png'].map((filename, index) => ({
    name: `attachments/image-${index}`, filename, type: 'image/png',
    content_url: `/api/app/v1/notes/n0/attachments/image-${index}/content`,
  }));
  const { page } = await fixture(t, { attachments: { 'memos/n0': images } });
  const image = await page.evaluate(() => document.createElement('canvas').toDataURL().split(',')[1]);
  await page.route('**/notes/n0/attachments/*/content', route =>
    route.fulfill({ contentType: 'image/png', body: Buffer.from(image, 'base64') }));
  await ready(page);
  await field(page).press('Tab');
  await page.keyboard.press('Enter');
  const card = reader(page);
  const thumbnail = card.getByAltText('second.png');
  await thumbnail.waitFor();
  await page.getByRole('button', { name: '全屏预览' }).click();
  const fullscreen = page.locator('.map-page:fullscreen');
  await fullscreen.waitFor();
  const gallery = fullscreen.locator('.image-gallery[open]');
  await thumbnail.click();
  await gallery.locator('img').evaluate(node => node.decode());
  await page.keyboard.press('Escape');
  await gallery.waitFor({ state: 'detached' });
  assert.equal(await card.isVisible(), true);
  assert.equal(await fullscreen.isVisible(), true);
  await page.keyboard.press('Escape');
  await card.waitFor({ state: 'hidden' });
});

test('dark Bough, English navigation and fixed document title across routes', async t => {
  const { page, url } = await fixture(t, { colorScheme: 'dark', width: 390, height: 844, language: 'en-US' });
  await ready(page);
  assert.equal(await page.locator('.mobile-toolbar b').textContent(), 'Bough');
  assert.equal(await page.locator('#search-toggle').isVisible(), false);
  assert.equal(await page.locator('#view-title').isVisible(), false);
  const reset = page.locator('.map-tools [aria-label="Reset view"]');
  assert.equal(await reset.isVisible(), false);
  const overview = await page.evaluate(() => history.state.mapView);
  const canvas = await field(page).boundingBox();
  const blank = { x: canvas.x + 28, y: canvas.y + 100 };
  await page.mouse.move(blank.x, blank.y);
  await page.mouse.wheel(0, -35);
  await page.waitForFunction(scale => history.state.mapView.scale > scale, overview.scale);
  assert.equal(await reset.isVisible(), false);
  await field(page).press('+');
  await reset.waitFor();
  const tools = await page.locator('.map-tools').boundingBox(), years = await page.locator('.bough-years').boundingBox();
  assert.equal(canvas.width - tools.x - tools.width, 16);
  assert.equal(canvas.y + canvas.height - tools.y - tools.height, 16);
  assert.ok(years.y + years.height <= tools.y);
  await page.mouse.dblclick(blank.x, blank.y);
  await reset.waitFor({ state: 'hidden' });
  assert.deepEqual(await page.evaluate(() => history.state.mapView), overview);
  assert.equal(await page.locator('.map-tools .btn:visible').count(), 2);
  await assertPaperEdges(page);
  await page.locator('#navigation-toggle').click();
  await page.locator('#navigation-dialog a[href="/"]').click();
  await page.locator('#search-toggle').waitFor();
  assert.equal(await page.locator('.mobile-toolbar b').textContent(), 'Moerise');
  assert.deepEqual(await page.locator('nav.sidebar-nav a').allTextContents(), ['Notes', 'Review', 'Walk', 'Bough', 'Archive']);
  for (const path of ['/', '/review', '/walk', '/map', '/archived', '/settings', '/notes/n0']) {
    await page.goto(url + path);
    await page.locator('main[aria-label]').waitFor();
    assert.equal(await page.title(), 'Moerise', path);
  }
});

test('the desktop sidebar navigation stays fixed when Bough hides search', async t => {
  const { page } = await fixture(t);
  await ready(page);
  await page.locator('nav.sidebar-nav a[href="/"]').waitFor();
  assert.equal(await page.locator('#sidebar-calendar').isVisible(), false);
  const coordinates = () => page.evaluate(() => ['.sidebar-heading', 'nav.sidebar-nav a[href="/"]'].map(selector =>
    document.querySelector(selector).getBoundingClientRect().y));
  const nav = page.locator('nav.sidebar-nav');
  const map = await coordinates();
  assert.equal(await page.locator('#search-toggle').isHidden(), true);
  await nav.locator('a[href="/"]').click();
  await page.locator('#search-toggle').waitFor();
  assert.deepEqual(await coordinates(), map);
  await nav.locator('a[href="/map"]').click();
  await field(page).waitFor();
  assert.equal(await page.locator('#search-toggle').isHidden(), true);
  assert.deepEqual(await coordinates(), map);
});

test('desktop Bough keeps its reader and fullscreen canvas below the window controls', async t => {
  const { page, state } = await fixture(t, { width: 1440, height: 900 });
  const source = await readFile(new URL('../../cmd/moerise-desktop/ui/chrome.js', import.meta.url), 'utf8');
  await page.evaluate(() => {
    window.chrome ??= {};
    window.chrome.webview = { postMessage() {} };
  });
  await page.evaluate(`${source}(false, false)`);
  await ready(page);
  const controls = page.locator('moerise-window'), toggle = page.getByRole('button', { name: '全屏预览' });
  await page.locator('body > moerise-window').waitFor();
  const blossom = await screenPosition(page, state.map.points[0]);
  await page.mouse.click(blossom.x, blossom.y);
  await reader(page).waitFor();
  assert.ok((await reader(page).boundingBox()).y >= 36);
  await toggle.click();
  await page.locator('.map-page:fullscreen > moerise-window').waitFor();
  const bounds = await controls.boundingBox();
  assert.ok((await field(page).boundingBox()).y >= bounds.y + bounds.height);
  assert.ok((await reader(page).boundingBox()).y >= bounds.y + bounds.height);
  assert.equal(await toggle.getAttribute('aria-pressed'), 'true');
  await page.mouse.click(bounds.x + 69, bounds.y + 16);
  await page.locator('body > moerise-window').waitFor();
  assert.equal(await page.evaluate(() => document.fullscreenElement), null);
  assert.equal(await toggle.getAttribute('aria-pressed'), 'false');
  assert.ok((await reader(page).boundingBox()).y >= 36);
});

test('an initial load failure keeps retry at the top while the replacement request is pending', async t => {
  const { page } = await fixture(t, { width: 390, height: 670, data: { ...boughFixture(), algorithm: 'umap-balanced-v1' } });
  const status = page.locator('.map-status'), retry = page.getByRole('button', { name: '重试' });
  await status.getByRole('alert').filter({ hasText: '折枝版本不匹配' }).waitFor();
  assert.equal(await page.locator('.bough-point').count(), 0);
  const before = await status.boundingBox();
  const { promise: response, resolve: release } = Promise.withResolvers();
  const endpoint = '**/api/app/v1/map';
  await page.route(endpoint, async route => {
    await response;
    await route.fulfill({ json: boughFixture() });
  }, { times: 1 });
  try {
    await Promise.all([page.waitForRequest(endpoint), retry.press('Enter')]);
    await status.getByRole('status').filter({ hasText: '正在加载折枝' }).waitFor();
    assert.equal(await field(page).getAttribute('aria-busy'), 'true');
    assert.equal((await status.boundingBox()).y, before.y);
    assert.equal(await retry.evaluate(button => button === document.activeElement), true);
  } finally { release(); }
  await ready(page);
  await retry.waitFor({ state: 'hidden' });
});

test('a stale Bough snapshot draws immediately after a replica change', async t => {
  const { page, state } = await fixture(t);
  await ready(page);
  await page.evaluate(() => { window.requestIdleCallback = () => 1; });
  await page.locator('nav.sidebar-nav a[href="/"]').click();
  state.notes[0] = { ...state.notes[0], content: '同步后修改的笔记', source_hash: 'edited' };
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await page.locator('article[data-name="memos/n0"]').getByText(state.notes[0].content).waitFor();
  const endpoint = '**/api/app/v1/map';
  const { promise: response, resolve: release } = Promise.withResolvers();
  const fresh = { ...state.map, layout_version: 'd'.repeat(64), layout_frame: 'c'.repeat(64) };
  await page.route(endpoint, async route => {
    await response;
    await route.fulfill({ json: fresh });
  }, { times: 1 });
  try {
    await Promise.all([page.waitForRequest(endpoint), page.locator('nav.sidebar-nav a[href="/map"]').dispatchEvent('click')]);
    assert.equal(await field(page).getAttribute('aria-busy'), 'false');
    assert.equal(await page.locator('.map-status .sub').isVisible(), false);
    assert.equal(await field(page).getAttribute('data-rendered'), 'true');
    assert.equal(await page.evaluate(() => history.state.mapView.frame), state.map.layout_frame);
  } finally {
    release();
  }
  await page.waitForFunction(frame => history.state.mapView.frame === frame, fresh.layout_frame);
});

test('an idle refresh after a replica change supplies the next Bough first frame', async t => {
  const { page, state } = await fixture(t);
  await ready(page);
  await page.locator('nav.sidebar-nav a[href="/"]').click();
  const note = page.locator('article[data-name="memos/n0"]');
  await note.waitFor();
  await page.evaluate(() => new Promise(resolve => requestIdleCallback(resolve)));
  const endpoint = '**/api/app/v1/map';
  const fresh = { ...state.map, layout_version: 'd'.repeat(64), layout_frame: 'c'.repeat(64) };
  const warmed = page.waitForResponse(async response => response.url().endsWith('/api/app/v1/map') &&
    response.ok() && (await response.json()).layout_frame === fresh.layout_frame);
  await page.route('**/api/app/v1/sync/notes?*', async route => {
    const response = await route.fetch();
    state.map = fresh;
    await route.fulfill({ response });
  }, { times: 1 });
  state.notes[0] = { ...state.notes[0], content: '后台刷新后的笔记', source_hash: 'edited-in-background' };
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await note.getByText(state.notes[0].content).waitFor();
  await (await warmed).finished();
  await page.evaluate(() => new Promise(resolve => requestIdleCallback(resolve)));
  const gate = Promise.withResolvers();
  await page.route(endpoint, async route => {
    await gate.promise;
    await route.fulfill({ json: fresh });
  }, { times: 1 });
  try {
    await Promise.all([page.waitForRequest(endpoint), page.locator('nav.sidebar-nav a[href="/map"]').dispatchEvent('click')]);
    assert.equal(await field(page).getAttribute('aria-busy'), 'false');
    assert.equal(await field(page).getAttribute('data-rendered'), 'true');
    assert.equal(await page.evaluate(() => history.state.mapView.frame), fresh.layout_frame);
  } finally {
    gate.resolve();
  }
});

test('reconnecting refreshes a Bough opened offline without leaving the page', async t => {
  const { page, state } = await fixture(t, { width: 460 });
  await ready(page);
  const oldFrame = state.map.layout_frame;
  state.map = { ...state.map, layout_version: 'd'.repeat(64), layout_frame: 'c'.repeat(64) };
  await page.locator('nav.sidebar-nav a[href="/"]').dispatchEvent('click');
  await page.waitForURL('**/');
  const endpoint = '**/api/app/v1/map';
  let reads = 0;
  page.on('request', request => { if (request.url().endsWith('/api/app/v1/map')) reads++; });
  await page.context().setOffline(true);
  await page.waitForFunction(() => !navigator.onLine);
  await page.locator('nav.sidebar-nav a[href="/map"]').dispatchEvent('click');
  await ready(page);
  assert.equal(await page.evaluate(() => history.state.mapView.frame), oldFrame);
  assert.equal(reads, 0);
  await Promise.all([page.waitForResponse(endpoint), page.context().setOffline(false)]);
  await page.waitForFunction(frame => history.state.mapView.frame === frame, state.map.layout_frame);
  assert.equal(reads, 1);
});

test('a failed refresh on a narrow screen leaves the canvas tools and retry clickable', async t => {
  const { page, state } = await fixture(t, { width: 320, height: 670, language: 'en-US' });
  await ready(page);
  await field(page).press('+');
  const reset = page.getByRole('button', { name: 'Reset view', includeHidden: true });
  await reset.waitFor();
  state.map = { ...state.map, algorithm: 'umap-balanced-v1' };
  await field(page).press('r');
  const alert = page.getByRole('alert').filter({ hasText: 'Bough versions differ' });
  const retry = page.getByRole('button', { name: 'Retry' });
  await alert.waitFor();
  const notice = await alert.boundingBox(), tools = await page.locator('.map-tools').boundingBox();
  assert.ok(notice.y + notice.height <= tools.y);
  await reset.click();
  await reset.waitFor({ state: 'hidden' });
  state.map = { ...state.map, algorithm: 'bough-v1' };
  await retry.click();
  await alert.waitFor({ state: 'hidden' });
  await retry.waitFor({ state: 'hidden' });
});

for (const [width, height] of [[1440, 900], [390, 670]]) {
  test(`a long reader at ${width}px zooms out to fit both echo flowers and their curve`, async t => {
    const { page, state } = await fixture(t, { width, height,
      bodies: { 'memos/n1': Array.from({ length: 40 }, (_, index) => `第 ${index} 段跨年笔记正文`).join('\n\n') } });
    await ready(page);
    await year(page, 2023).click();
    for (let step = 0; step < 4; step++) await field(page).press('+');
    await field(page).press('Tab');
    await page.keyboard.press('Enter');
    const before = await page.evaluate(() => history.state.mapView.scale);
    await reader(page).getByRole('button', { name: '跨年回响的正文' }).click();
    await reader(page).getByText('第 39 段跨年笔记正文').waitFor();
    await page.waitForFunction(() => history.state.mapView.selected === 'memos/n1' && document.querySelector('#map-field').dataset.lod === '2');
    await page.evaluate(() => new Promise(requestAnimationFrame));
    const view = await page.evaluate(() => history.state.mapView);
    const canvas = await field(page).boundingBox(), card = await reader(page).boundingBox();
    const [source, target] = state.map.points;
    const start = await screenPosition(page, source), end = await screenPosition(page, target);
    const controlY = (start.y + end.y) / 2 - Math.min(65, Math.abs(end.x - start.x) * .22);
    const top = width > 1000 ? card.y + card.height : canvas.y;
    const bottom = width > 1000 ? canvas.y + canvas.height : card.y;
    for (const [spot, flower, selected] of [[start, source, false], [end, target, true]]) {
      const radius = flowerRadius(flower, flower.kind, 1, selected) * view.scale;
      const halfWidth = radius * view.squeeze;
      assert.ok(spot.x - halfWidth >= canvas.x && spot.x + halfWidth <= canvas.x + canvas.width,
        JSON.stringify({ start, end, canvas, card, view }));
      assert.ok(spot.y - radius > top && spot.y + radius < bottom);
    }
    assert.ok(view.scale < before);
    const curveY = progress => (1 - progress) ** 2 * start.y + 2 * progress * (1 - progress) * controlY + progress ** 2 * end.y;
    const turn = (start.y - controlY) / (start.y + end.y - 2 * controlY);
    if (turn > 0 && turn < 1) assert.ok(curveY(turn) > top);
    const samples = [.25, .5, .75].map(progress => {
      const x = start.x + (end.x - start.x) * progress;
      const y = curveY(progress);
      assert.ok(y > top && y < bottom);
      return { x: x - canvas.x, y: y - canvas.y };
    });
    const curveInk = () => page.locator('.map-canvas').evaluate((element, samples) => {
      const context = element.getContext('2d'), scale = element.width / element.clientWidth;
      return samples.map(({ x, y }) => Array.from(context.getImageData(x * scale - 2, y * scale - 2, 5, 5).data));
    }, samples);
    const withEcho = await curveInk();
    await page.keyboard.press('Escape');
    await reader(page).waitFor({ state: 'hidden' });
    await page.evaluate(() => new Promise(requestAnimationFrame));
    const withoutEcho = await curveInk();
    withEcho.forEach((pixels, index) => assert.notDeepEqual(pixels, withoutEcho[index]));
  });
}

test('resizing during an animated reset settles on the new overview', async t => {
  const { page } = await fixture(t, { width: 390, height: 844, reducedMotion: 'no-preference' });
  await ready(page);
  await page.clock.pauseAt(new Date(Date.now() + 2000));
  const portrait = await page.evaluate(() => history.state.mapView);
  assert.equal(portrait.squeeze, .72);
  for (let step = 0; step < 4; step++) await field(page).press('+');
  await page.clock.runFor(32);
  const zoomed = await page.evaluate(() => history.state.mapView.scale);
  const reset = page.getByRole('button', { name: '全图复位' });
  await reset.press('Enter');
  await page.clock.runFor(144);
  const inFlight = await page.evaluate(() => history.state.mapView.scale);
  assert.ok(inFlight > portrait.scale && inFlight < zoomed);

  await page.setViewportSize({ width: 844, height: 600 });
  await page.clock.runFor(520);
  const settled = await page.evaluate(() => history.state.mapView);
  await field(page).press('Home');
  const expected = await page.evaluate(() => history.state.mapView);
  assert.equal(expected.squeeze, 1);
  assert.notEqual(expected.scale, portrait.scale);
  assert.deepEqual(settled, expected);
});

test('focusing a visible branch finishes replay immediately', async t => {
  const { page } = await fixture(t, { reducedMotion: 'no-preference' });
  await ready(page);
  await page.clock.pauseAt(new Date(Date.now() + 2000));
  const replay = page.getByRole('button', { name: '生长重演' });
  const branch = page.getByRole('button', { name: '春', exact: true });
  await replay.press('Enter');
  await page.clock.runFor(1800);
  assert.equal(await branch.isVisible(), true);
  assert.equal(await point(page, 0).count(), 0);
  await branch.press('Enter');
  await page.clock.runFor(400);
  assert.equal(await branch.getAttribute('aria-pressed'), 'true');
  assert.equal(await point(page, 0).count(), 1);
});

test('tapping during replay cannot open a flower that has not been drawn yet', async t => {
  const { page, state } = await fixture(t, { reducedMotion: 'no-preference' });
  await ready(page);
  await page.clock.pauseAt(new Date(Date.now() + 2000));
  const spot = await screenPosition(page, state.map.points[0]);
  await page.getByRole('button', { name: '生长重演' }).press('Enter');
  await page.clock.runFor(1000);
  assert.equal(await point(page, 0).count(), 0);
  await page.mouse.click(spot.x, spot.y);
  await page.clock.runFor(32);
  assert.equal(await reader(page).isVisible(), false);
  assert.equal(await point(page, 0).count(), 1);
  await page.mouse.click(spot.x, spot.y);
  assert.equal(await reader(page).isVisible(), true);
});

test('a double click on a visible petal beyond the note hit radius leaves the view zoomed', async t => {
  const { page, state } = await fixture(t);
  await ready(page);
  const blossom = state.map.points[0];
  for (let zoom = 0; zoom < 7; zoom++) await field(page).press('+');
  await page.keyboard.press('Tab');
  await page.evaluate(() => new Promise(requestAnimationFrame));
  const before = await page.evaluate(() => history.state.mapView);
  const spot = await screenPosition(page, blossom);
  const petal = { x: spot.x + Math.cos(blossom.rotation) * 27, y: spot.y + Math.sin(blossom.rotation) * 27 };
  const canvas = page.locator('.map-canvas');
  const ink = await canvas.evaluate((element, position) => {
    const rect = element.getBoundingClientRect(), scale = element.width / rect.width;
    const [red, green] = element.getContext('2d').getImageData((position.x - rect.x) * scale, (position.y - rect.y) * scale, 1, 1).data;
    return red - green;
  }, petal);
  assert.ok(ink > 20, `expected red petal at ${JSON.stringify(petal)}, got ${ink}`);
  await page.mouse.dblclick(petal.x, petal.y);
  await page.evaluate(() => new Promise(requestAnimationFrame));
  assert.deepEqual(await page.evaluate(() => history.state.mapView), before);
  assert.equal(await reader(page).isVisible(), false);
});

test('refresh replaces an open card’s echo list and jump coordinates', async t => {
  const { page, state } = await fixture(t);
  await ready(page);
  await field(page).focus();
  await page.keyboard.press('Tab');
  await page.keyboard.press('Enter');
  await reader(page).getByRole('button', { name: '跨年回响的正文' }).waitFor();
  const longEcho = '新回响'.repeat(40);
  state.map.points = state.map.points.map((entry, index) =>
    index === 3 ? { ...entry, x: 130, y: -100, excerpt: longEcho } : entry);
  state.map.links = [{ source: 'memos/n0', target: 'memos/n3', weight: .87 }];
  state.map.layout_version = 'd'.repeat(64);
  await field(page).press('r');
  const echo = reader(page).getByRole('button', { name: longEcho });
  await echo.waitFor();
  assert.equal(await reader(page).getByRole('button', { name: '跨年回响的正文' }).count(), 0);
  assert.equal(await echo.evaluate(button => getComputedStyle(button).borderRadius), '8px');
  assert.equal(await echo.locator('span').evaluate(span => span.scrollHeight > span.clientHeight &&
    getComputedStyle(span).webkitLineClamp === '2'), true);
  await echo.click();
  await page.waitForFunction(() => history.state.mapView.selected === 'memos/n3' && document.querySelector('#map-field').dataset.lod === '2');
  const spot = await screenPosition(page, state.map.points[3]);
  const card = await reader(page).boundingBox(), canvas = await field(page).boundingBox();
  assert.ok((spot.x + 12 < card.x || spot.y - 12 > card.y + card.height) &&
    spot.x - 12 > canvas.x && spot.y - 12 > canvas.y, JSON.stringify({ spot, card, canvas }));
});

test('refreshing after an echo jump fits the new frame and keeps the reader open', async t => {
  const { page, state } = await fixture(t);
  await ready(page);
  const overview = await page.evaluate(() => history.state.mapView);
  await field(page).focus();
  await page.keyboard.press('Tab');
  await page.keyboard.press('Enter');
  await reader(page).getByRole('button', { name: '跨年回响的正文' }).click();
  await page.waitForFunction(() => history.state.mapView.selected === 'memos/n1' && document.querySelector('#map-field').dataset.lod === '2');
  state.map = { ...state.map, layout_version: 'd'.repeat(64), layout_frame: 'c'.repeat(64) };
  await field(page).press('r');
  await page.waitForFunction(() => history.state.mapView.frame === 'c'.repeat(64) && document.querySelector('#map-field').dataset.lod === '0');
  assert.equal(await reader(page).isVisible(), true);
  assert.deepEqual(await page.evaluate(() => history.state.mapView),
    { ...overview, frame: 'c'.repeat(64), selected: 'memos/n1' });
});

test('blank canvas clears the reader ink while Escape keeps the flower keyboard cursor', async t => {
  const data = boughFixture();
  data.points[1].lod = 0;
  const { page } = await fixture(t, { data, width: 1440, height: 900, bodies: { 'memos/n0': '短笺正文' } });
  await ready(page);
  const canvas = page.locator('.map-canvas');
  const base = await canvas.evaluate(element => element.toDataURL());
  const box = await canvas.boundingBox();
  const source = await screenPosition(page, data.points[0]), target = await screenPosition(page, data.points[1]);
  const curve = { x: (source.x + target.x) / 2 - box.x,
    y: (source.y + target.y) / 2 - Math.min(65, Math.abs(source.x - target.x) * .22) / 2 - box.y };
  const echoInk = () => canvas.evaluate((element, { x, y }) => {
    const ratio = element.width / element.clientWidth;
    return Array.from(element.getContext('2d').getImageData(x * ratio - 3, y * ratio - 3, 7, 7).data);
  }, curve);
  const before = await echoInk();
  await page.mouse.click(source.x, source.y);
  await reader(page).getByText('短笺正文').waitFor();
  const card = await reader(page).boundingBox();
  assert.equal(card.y - box.y, 20);
  assert.equal(box.x + box.width - card.x - card.width, 20);
  assert.ok(card.height >= 160 && card.height < box.height / 2);
  assert.equal(await reader(page).getByText('#tag0', { exact: true }).count(), 1);
  assert.notDeepEqual(await echoInk(), before);
  await page.mouse.click(box.x + 28, box.y + 100);
  await reader(page).waitFor({ state: 'hidden' });
  await page.waitForFunction(base => document.querySelector('.map-canvas').toDataURL() === base, base);
  assert.equal(await field(page).evaluate(element => element === document.activeElement), true);
  await page.mouse.click(source.x, source.y);
  await reader(page).waitFor();
  await page.keyboard.press('Escape');
  await reader(page).waitFor({ state: 'hidden' });
  await page.waitForFunction(() => document.activeElement?.dataset.note === 'memos/n0');
  await page.evaluate(() => new Promise(requestAnimationFrame));
  assert.deepEqual(await echoInk(), before);
  assert.notEqual(await canvas.evaluate(element => element.toDataURL()), base);
  await page.keyboard.press('Tab');
  await page.waitForFunction(() => document.activeElement?.dataset.note === 'memos/n1');
  await field(page).press('+');
  await page.evaluate(() => new Promise(requestAnimationFrame));
  const zoomedSource = await screenPosition(page, data.points[0]);
  await page.mouse.click(zoomedSource.x, zoomedSource.y);
  await reader(page).waitFor();
  await page.mouse.dblclick(box.x + 28, box.y + 100);
  await reader(page).waitFor({ state: 'hidden' });
  await page.waitForFunction(base => document.querySelector('.map-canvas').toDataURL() === base, base);
  assert.equal(new URL(page.url()).pathname, '/map');
});

test('zooming out over a focused bud returns focus to the canvas for keyboard navigation', async t => {
  const { page } = await fixture(t);
  await ready(page);
  await field(page).focus();
  await page.keyboard.press('+');
  await page.keyboard.press('+');
  await page.keyboard.press('+');
  await point(page, 2).waitFor({ state: 'attached' });
  await point(page, 2).focus();
  await page.keyboard.press('-');
  await point(page, 2).waitFor({ state: 'detached' });
  await page.waitForFunction(() => document.activeElement?.id === 'map-field');
  const before = await page.evaluate(() => history.state.mapView.x);
  await page.keyboard.press('ArrowRight');
  assert.notEqual(await page.evaluate(() => history.state.mapView.x), before);
  await page.keyboard.press('Home');
  await page.waitForFunction(() => document.querySelector('#map-field').dataset.lod === '0');
  await page.keyboard.press('Tab');
  await page.waitForFunction(() => document.activeElement?.dataset.note === 'memos/n0');
});
