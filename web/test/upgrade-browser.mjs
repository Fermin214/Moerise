import { boughFixture } from './bough-fixture.mjs';
import assert from 'node:assert/strict';
import { execFileSync } from 'node:child_process';
import { once } from 'node:events';
import { cp, mkdtemp, readFile, rename, rm, symlink, writeFile } from 'node:fs/promises';
import http from 'node:http';
import { tmpdir } from 'node:os';
import { basename, join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { createWebServer } from './fixture-server.mjs';
import { observeBrowserErrors, syncFixture } from './browser-helpers.mjs';

const runtime = process.env.MOERISE_PLAYWRIGHT_MODULE;
const { [process.env.MOERISE_PLAYWRIGHT_ENGINE || 'chromium']: browserType } = runtime ? await import(pathToFileURL(runtime).href) : await import('playwright');
const close = server => new Promise(resolve => { server.close(resolve); server.closeAllConnections(); });

test('an open page recovers lazy modules after replacing the deployed build', { timeout: 60_000 }, async t => {
  const root = await mkdtemp(join(tmpdir(), 'moerise-upgrade-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  const build = join(root, 'build'), active = join(root, 'active'), rollback = join(root, 'rollback');
  await cp(fileURLToPath(new URL('../src/', import.meta.url)), join(build, 'src'), { recursive: true });
  await cp(fileURLToPath(new URL('../build.mjs', import.meta.url)), join(build, 'build.mjs'));
  await cp(fileURLToPath(new URL('../package.json', import.meta.url)), join(build, 'package.json'));
  await symlink(fileURLToPath(new URL('../node_modules', import.meta.url)), join(build, 'node_modules'), 'junction');
  const deploy = async () => {
    execFileSync(process.execPath, [join(build, 'build.mjs')], { stdio: 'pipe' });
    await rm(active, { recursive: true, force: true });
    await cp(join(build, 'dist'), active, { recursive: true });
    return /app\.([a-f0-9]+)\.js/.exec(await readFile(join(active, 'index.html'), 'utf8'))[1];
  };
  const before = await deploy();
  await cp(active, rollback, { recursive: true, filter: path => !/^sw\.js(?:\.(?:br|gz))?$/.test(basename(path)) });
  const sync = syncFixture();
  const core = http.createServer((req, res) => {
    const url = new URL(req.url, 'http://localhost');
    const data = {
      '/api/app/v1/session': { user: { name: 'users/owner', display_name: 'Owner' }, csrf_token: 'csrf', timezone: 'UTC' },
      '/api/app/v1/capabilities': { version: '0.5.0', telemetry: { schema: 1, allowed: false } },
      '/api/app/v1/sync/notes': url.pathname.endsWith('/sync/notes') ? sync(url.searchParams, []) : null,
      '/api/app/v1/models': { embedding: { enabled: false } },
      '/api/app/v1/reviews/daily': { id: 'upgrade-review', date: '2026-10-30', timezone: 'UTC', items: [] },
      '/api/app/v1/map': boughFixture(),
    }[url.pathname];
    res.writeHead(data ? 200 : 404, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify(data || {}));
  });
  core.listen(0, '127.0.0.1'); await once(core, 'listening');
  t.after(() => close(core));
  const web = createWebServer({ dist: active, coreOrigin: `http://127.0.0.1:${core.address().port}` });
  web.listen(0, '127.0.0.1'); await once(web, 'listening');
  t.after(() => close(web));
  const url = `http://127.0.0.1:${web.address().port}`;
  const browser = await browserType.launch({ headless: true, channel: process.env.MOERISE_PLAYWRIGHT_CHANNEL || undefined });
  t.after(() => browser.close());
  const page = await browser.newPage({ locale: 'zh-CN', serviceWorkers: 'block' }), failures = [];
  const offlineShell = await browser.newPage({ locale: 'zh-CN' });
  await page.addInitScript(() => { window.requestIdleCallback = () => 1; });
  const errors = await observeBrowserErrors(page);
  page.on('response', response => {
    if (response.status() === 404) failures.push(new URL(response.url()).pathname);
  });
  const response = await page.goto(url);
  assert.match(response.headers()['content-security-policy'], /(?:^|;\s*)style-src 'self'(?:;|$)/);
  await page.locator('#notes[aria-busy="false"]').waitFor({ state: 'attached' });
  await page.getByRole('button', { name: '进入 Moerise' }).click();
  await page.locator('#content').fill('**升级前的编辑器**\n正文');
  assert.equal(await page.locator('#content .cm-md-strong').textContent(), '升级前的编辑器');
  await page.locator('#content').fill('');
  assert.deepEqual(errors, { violations: [], pageErrors: [], consoleErrors: [] });
  const lazyModule = `map.${before}.js`;
  const variants = [lazyModule, `${lazyModule}.br`, `${lazyModule}.gz`];
  for (const file of variants) await rename(join(active, file), join(root, file));
  await offlineShell.goto(url);
  await offlineShell.waitForFunction(() => navigator.serviceWorker.controller);
  const lazyCached = () => offlineShell.evaluate(async path => !!await caches.match(path), `/${lazyModule}`);
  assert.equal(await lazyCached(), false);
  for (const file of variants) await rename(join(root, file), join(active, file));
  assert.equal((await offlineShell.evaluate(path => fetch(path).then(response => response.status), `/${lazyModule}`)), 200);
  assert.equal(await lazyCached(), true);
  await writeFile(join(build, 'build.mjs'), (await readFile(join(build, 'build.mjs'), 'utf8')) + '\n// Upgraded build pipeline.\n');
  const after = await deploy();
  assert.notEqual(before, after);
  await offlineShell.evaluate(async () => {
    await new Promise(async resolve => {
      navigator.serviceWorker.addEventListener('controllerchange', resolve, { once: true });
      await (await navigator.serviceWorker.ready).update();
    });
  });
  assert.ok((await offlineShell.locator('script[type="module"]').getAttribute('src')).includes(before));
  await offlineShell.reload();
  assert.ok((await offlineShell.locator('script[type="module"]').getAttribute('src')).includes(after));
  await page.locator('nav a[href="/map"]').click();
  await page.locator('#list-error').waitFor({ state: 'visible' });
  assert.match(await page.locator('#list-error').textContent(), /刷新页面/);
  assert.ok(failures.includes(`/map.${before}.js`));
  assert.equal(await page.locator('.map-page').count(), 0);
  const navigation = page.waitForEvent('load');
  await page.getByRole('button', { name: '刷新页面', exact: true }).click();
  await navigation; await page.locator('#map-field').waitFor();
  assert.ok((await page.locator('script[type="module"]').getAttribute('src')).includes(after));
  assert.equal(failures.filter(path => path === `/map.${before}.js`).length, 1);
  await page.locator('nav a[href="/"]').click();
  await page.locator('#content').fill('**升级后的编辑器**\n正文');
  assert.equal(await page.locator('#content .cm-md-strong').textContent(), '升级后的编辑器');
  assert.deepEqual(errors.violations, []);
  assert.deepEqual(errors.pageErrors, []);
  assert.deepEqual(errors.consoleErrors.filter(error =>
    error.url !== `${url}/map.${before}.js` || !/\b404\b/.test(error.text)), []);
  await rm(active, { recursive: true });
  await cp(rollback, active, { recursive: true });
  assert.equal((await offlineShell.reload()).fromServiceWorker(), true);
  await offlineShell.waitForFunction(async () => !(await navigator.serviceWorker.getRegistration()));
  await offlineShell.reload();
  assert.ok((await offlineShell.locator('script[type="module"]').getAttribute('src')).includes(before));
});
