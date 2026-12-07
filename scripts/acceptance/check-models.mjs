import { selectPaperOption } from '../../web/test/browser-helpers.mjs';
import assert from 'node:assert/strict';
import http from 'node:http';
import { once } from 'node:events';
import { text as readRequestText } from 'node:stream/consumers';
import { randomBytes, randomUUID } from 'node:crypto';
import { mkdir, readFile, writeFile, rm, realpath, lstat } from 'node:fs/promises';
import { resolve, dirname, basename } from 'node:path';
import { pathToFileURL, fileURLToPath } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';
import { runProcess } from '../lib/process.mjs';

assert.ok(process.env.MOERISE_PLAYWRIGHT_MODULE, '需要 MOERISE_PLAYWRIGHT_MODULE');
const { chromium } = await import(pathToFileURL(process.env.MOERISE_PLAYWRIGHT_MODULE).href);
const repo = fileURLToPath(new URL('../../', import.meta.url));
const dockerUser = process.platform === 'linux' ? ['--user', `${process.getuid()}:${process.getgid()}`] : [];
const id = randomBytes(8).toString('hex'), name = `moerise-models-${id}`;
const root = resolve(repo, '.local', `models-acceptance-${id}`);
const core = `${name}-core`;
const cancellation = new AbortController();
for (const signal of ['SIGINT', 'SIGTERM']) process.on(signal, () => cancellation.abort(new Error(signal)));
const evidence = { checks: [], pageErrors: [], modelChecks: [] };
let browser, page, web, mock, cookie = '', csrf = '', url, coreURL;
const username = 'models-owner', password = randomBytes(24).toString('hex');
const setupToken = randomBytes(32).toString('hex');
const embeddingKey = randomBytes(24).toString('hex');
const machineKey = randomBytes(24).toString('hex');
const fixture = { failure: 0, remaining: 1, successes: new Map(), violations: [] };
const containers = new Set();
let network = false, step = '初始化', success = false;

async function docker(args, cleanup = false) {
  try {
    return await runProcess('docker', args, {
      cwd: repo, timeout: 180_000, signal: cleanup ? undefined : cancellation.signal,
    });
  } catch { throw new Error(`Docker ${args[0]} 失败`); }
}
async function port() {
  const server = http.createServer(); server.listen(0, '127.0.0.1'); await once(server, 'listening');
  const value = server.address().port; await new Promise(resolve => server.close(resolve)); return value;
}
async function wait(label, predicate) {
  const deadline = Date.now() + 90_000;
  while (Date.now() < deadline) {
    cancellation.signal.throwIfAborted();
    if (await predicate()) return;
    await delay(1000, undefined, { signal: cancellation.signal });
  }
  throw new Error(`等待超时：${label}`);
}
async function request(base, path, { method = 'GET', body, headers = {} } = {}, expected = 200) {
  const response = await fetch(base + path, {
    method, headers: { ...headers, ...(body === undefined ? {} : { 'Content-Type': 'application/json' }) },
    body: body === undefined ? undefined : JSON.stringify(body), redirect: 'error',
    signal: AbortSignal.any([cancellation.signal, AbortSignal.timeout(60_000)]),
  });
  const value = response.status === 204 ? null : await response.json();
  assert.equal(response.status, expected, `${method} ${path}: ${value?.error?.code || 'HTTP'}`);
  return { response, value };
}
async function api(method, path, body, expected = 200) {
  const result = await request(url, `/api/app/v1${path}`, {
    method, body, headers: { Cookie: cookie, Origin: url, 'X-CSRF-Token': csrf, 'Idempotency-Key': randomUUID() },
  }, expected);
  for (const item of result.response.headers.getSetCookie()) if (item.startsWith('moerise_local_session=')) cookie = item.split(';')[0];
  if (path === '/session' && result.value?.csrf_token) csrf = result.value.csrf_token;
  return result.value;
}
const models = () => api('GET', '/models');
async function readyIndex() {
  let result;
  await wait('语义索引', async () => { result = await models(); return result.index_status === 'ready'; });
  return result.vector_index.active;
}
async function check(label, action) {
  step = label; const started = Date.now(); console.log(label);
  await action(); evidence.checks.push({ check: label, passed: true, durationMs: Date.now() - started });
}
async function saveEvidence() {
  await writeFile(resolve(root, 'checks.json'), JSON.stringify({ ...evidence, success }, null, 2) + '\n');
}
async function close(server) {
  if (!server) return;
  await new Promise(resolve => { server.close(resolve); server.closeAllConnections(); });
}
async function cleanFiles() {
  const parent = await realpath(resolve(repo, '.local'));
  assert.equal(dirname(await realpath(root)), parent);
  assert.match(basename(root), /^models-acceptance-[0-9a-f]{16}$/);
  for (const entry of ['config.json', 'moerise', 'state', 'index']) {
    const target = resolve(root, entry);
    let info;
    try { info = await lstat(target); } catch (err) { if (err.code === 'ENOENT') continue; throw err; }
    assert.equal(info.isSymbolicLink(), false);
    assert.equal(dirname(await realpath(target)), await realpath(root));
    await rm(target, { recursive: info.isDirectory(), force: true });
  }
}
try {
  await mkdir(root, { recursive: true });
  await check('编译 Linux Core 与正式 Web', async () => {
    await runProcess(process.execPath, ['web/build.mjs'], { cwd: repo, signal: cancellation.signal });
    if (process.platform === 'linux') {
      await runProcess('go', ['build', '-o', resolve(root, 'moerise'), '.'], { cwd: repo, signal: cancellation.signal, timeout: 600_000 });
    } else {
      containers.add(`${name}-build`);
      await docker(['run', ...dockerUser, '--name', `${name}-build`, '--mount', `type=bind,source=${repo},target=/src`, '-w', '/src',
        '-e', 'GOMODCACHE=/src/.local/gomodcache', '-e', 'GOCACHE=/src/.local/linux-gocache',
        'golang:1.27.3-bookworm', 'go', 'build', '-o', `/src/.local/${basename(root)}/moerise`, '.']);
    }
  });
  const corePort = await port();
  coreURL = `http://127.0.0.1:${corePort}`; url = coreURL;
  await check('启动隔离 Core', async () => {
    network = true; await docker(['network', 'create', name]);
    const config = JSON.parse(await readFile(resolve(repo, 'config.example.json'), 'utf8'));
    config.instance_id = name;
    config.web = { enabled: true, public_origin: url, state_encryption_key: randomBytes(32).toString('base64') };
    config.state_dir = '/data/state'; config.index_dir = '/data/index'; config.cursor_secret = randomBytes(32).toString('hex');
    config.access_tokens = [{ name: 'acceptance', token: machineKey, scopes: ['notes:read', 'sync:read'] }];
    config.embedding.enabled = config.notifications.enabled = false;
    await writeFile(resolve(root, 'config.json'), JSON.stringify(config));
    containers.add(core);
    await docker(['run', ...dockerUser, '-dt', '-e', `MOERISE_SETUP_TOKEN=${setupToken}`, '--name', core, '--network', name, '--mount', `type=bind,source=${root},target=/data`,
      '--add-host', 'host.docker.internal:host-gateway',
      '-p', `127.0.0.1:${corePort}:8787`, 'golang:1.27.3-bookworm',
      '/data/moerise', 'serve', '--config', '/data/config.json', '--host', '0.0.0.0', '--port', '8787']);
    await wait('Core', async () => { try { await request(coreURL, '/health/ready'); return true; } catch { return false; } });
    await api('POST', '/setup', { username, password, setup_token: setupToken }, 204);
  });
  mock = http.createServer(async (req, res) => {
    const raw = await readRequestText(req);
    const body = JSON.parse(raw), json = value => { res.setHeader('Content-Type', 'application/json'); res.end(JSON.stringify(value)); };
    if (req.url !== '/v1/embeddings' || req.headers.authorization !== `Bearer ${embeddingKey}` ||
        body.encoding_format !== 'float' || !Array.isArray(body.input)) fixture.violations.push('Embedding request');
    const dimensions = body.model === 'embedding-b' ? 4 : 3;
    if (body.dimensions !== undefined && body.dimensions !== dimensions) fixture.violations.push('Embedding dimensions');
    const document = body.input.some(text => text.startsWith('note '));
    if (fixture.failure || (document && (fixture.documentFailure || fixture.remaining === 0))) {
      res.statusCode = fixture.failure || fixture.documentFailure || 503;
      json({ error: { message: `private provider error ${embeddingKey}` } }); return;
    }
    if (document && fixture.remaining > 0) fixture.remaining--;
    const data = body.input.map((text, index) => {
      if (document) {
        const key = `${body.model}:${text}`; fixture.successes.set(key, (fixture.successes.get(key) || 0) + 1);
      }
      const embedding = Array(dimensions).fill(0); embedding[0] = text.length; embedding[1] = 1;
      return { index, embedding };
    }).reverse();
    json({ data, usage: { total_tokens: body.input.length } });
  });
  mock.listen(0, '0.0.0.0'); await once(mock, 'listening');
  const modelURL = `http://host.docker.internal:${mock.address().port}/v1`;
  browser = await chromium.launch({ headless: true, channel: process.env.MOERISE_PLAYWRIGHT_CHANNEL || undefined });
  page = await browser.newPage({ locale: 'zh-CN', viewport: { width: 1360, height: 960 } });
  page.on('pageerror', error => evidence.pageErrors.push(error.message));
  page.on('requestfailed', request => {
    evidence.pageErrors.push(`${new URL(request.url()).pathname} ${request.failure()?.errorText}`);
  });
  page.on('response', async response => {
    const path = new URL(response.url()).pathname;
    if (response.status() >= 400 && /\.(css|js)$/.test(path)) evidence.pageErrors.push(`${response.status()} ${path}`);
    if (!response.url().endsWith('/models/embedding/check')) return;
    try {
      const body = await response.json();
      evidence.modelChecks.push({ model: 'embedding',
        status: response.status(), code: body.error?.code || body.status, version: body.version });
    } catch {}
  });
  const field = path => page.locator(`[name="${path}"]:not([type="hidden"])`);
  const settingPage = async () => {
    await page.goto(`${url}/settings`);
    await page.locator('#settings-tab-general').click();
  };
  const editor = page.locator('dialog.settings-edit');
  const advancedSettings = page.locator('#settings-panel-general > details');
  const embeddingStatus = page.locator('#settings-embedding-status');
  const openAdvanced = async () => {
    await advancedSettings.locator('summary').waitFor();
    if (await advancedSettings.getAttribute('open') === null) await advancedSettings.locator('summary').click();
  };
  const edit = async (advanced = false) => {
    await openAdvanced();
    await page.locator('button.settings-entry').filter({ hasText: '向量模型' }).click();
    if (advanced) await editor.getByText('高级参数', { exact: true }).click();
  };
  const save = async () => {
    await editor.locator('.save').click();
    await editor.waitFor({ state: 'hidden' });
    await page.getByRole('status').filter({ hasText: '设置已保存' }).waitFor();
  };
  const fillEmbedding = async (model, key) => {
    await field('embedding.enabled').check(); await field('embedding.base_url').fill(modelURL); await field('embedding.model').fill(model);
    await editor.getByLabel('Embedding API Key', { exact: true }).fill(key);
  };
  await check('模型关闭时的真实笔记、搜索和浏览器登录', async () => {
    await api('POST', '/session', { username, password });
    for (const content of ['note balcony herbs', 'note bicycle brakes', 'note reading list',
      'note first paragraph ' + '虚'.repeat(1100) + '\n\nnote second paragraph ' + '构'.repeat(1100)]) {
      await api('POST', '/notes', { content }, 201);
    }
    const list = await api('GET', '/notes?query=balcony'); assert.equal(list.notes.length, 1);
    await page.goto(`${url}/settings`); await page.locator('#username').fill(username); await page.locator('#password').fill(password);
    await page.locator('#login').click();
    await page.getByRole('button', { name: '进入 Moerise', exact: true }).click();
    await page.locator('#settings-tab-general').click();
    assert.equal(await advancedSettings.getAttribute('open'), null);
    await openAdvanced();
    await embeddingStatus.filter({ hasText: '已关闭' }).waitFor();
    await page.locator('#settings-index-status').waitFor({ state: 'hidden' });
    assert.equal((await models()).embedding.enabled, false);
    await request(url, '/api/app/v1/models', {}, 401);
    await request(url, '/api/app/v1/models', { headers: { Authorization: `Bearer ${machineKey}` } }, 403);
  });
  let initialID, firstChunk;
  await check('通用 Embedding 保存、部分构建与连接错误', async () => {
    await edit(true);
    await selectPaperOption(field('embedding.protocol'), 'openai-compatible');
    await fillEmbedding('embedding-a', embeddingKey);
    await field('embedding.dimensions').fill('3'); await field('embedding.batch_size').fill('1');
    await field('embedding.max_retries').fill('0'); await field('embedding.timeout_seconds').fill('5');
    await save();
    await wait('持久构建进度', async () => {
      const state = await models(), generation = state.vector_index.building;
      if (state.index_status !== 'unavailable' || generation.completed_chunks !== 1) return false;
      initialID = generation.id; return true;
    });
    firstChunk = [...fixture.successes.keys()][0];
    await settingPage();
    const indexStatus = page.locator('#settings-index-status').filter({ hasText: '构建失败' });
    await indexStatus.waitFor();
    assert.equal(await advancedSettings.getAttribute('open'), '');
    await advancedSettings.locator('summary').click();
    assert.equal(await advancedSettings.getAttribute('open'), null);
    assert.equal(await indexStatus.isVisible(), true);
    assert.equal(await page.locator('#settings-panel-general progress').isVisible(), true);
    fixture.failure = 401;
    await edit();
    await page.getByRole('button', { name: '检查 Embedding 连接', exact: true }).click();
    await editor.locator('.settings-connection-check').getByRole('status').filter({ hasText: '密钥被拒绝' }).waitFor();
    assert.equal((await page.locator('#settings-page').textContent()).includes(embeddingKey), false);
    const status = await models();
    const error = await api('POST', '/models/embedding/check', { version: status.version }, 503);
    assert.equal(error.error.code, 'EMBEDDING_AUTH'); assert.equal(JSON.stringify(error).includes(embeddingKey), false);
    await api('POST', '/models/embedding/check', { version: status.version - 1 }, 409);
    await editor.getByRole('button', { name: '关闭', exact: true }).click();
  });
  await check('Core 重启续建、会话保持与已提交片段复用', async () => {
    await docker(['restart', core]);
    await wait('重启后状态', async () => { try { return (await models()).vector_index.building?.id === initialID; } catch { return false; } });
    fixture.failure = 0; fixture.remaining = -1;
    const active = await readyIndex(); assert.equal(active.id, initialID); assert.equal(active.chunks, 5);
    assert.equal(fixture.successes.get(firstChunk), 1);
    await settingPage();
    await edit();
    await page.getByRole('button', { name: '检查 Embedding 连接', exact: true }).click();
    await editor.locator('.settings-connection-check').getByRole('status').filter({ hasText: '连接正常' }).waitFor();
    await editor.getByRole('button', { name: '关闭', exact: true }).click();
  });
  await check('增量编辑复用未变片段与通用语义查询', async () => {
    const beforeRev = (await readyIndex()).projection_revision;
    const notes = (await api('GET', '/notes')).notes, note = notes.find(note => note.content === 'note balcony herbs');
    await api('PATCH', `/notes/${note.name.split('/')[1]}`, { content: 'note balcony herbs edited', source_hash: note.source_hash });
    await wait('增量代次', async () => {
      const state = await models();
      return state.index_status === 'ready' && state.vector_index.active.id === initialID &&
        state.vector_index.active.projection_revision > beforeRev;
    });
    assert.equal(fixture.successes.size, 6);
    const result = (await request(coreURL, '/api/ext/v1/search', { method: 'POST',
      headers: { Authorization: `Bearer ${machineKey}` }, body: { query: 'herbs', mode: 'hybrid' } })).value;
    assert.equal(result.semantic.used, true);
  });
  await check('Embedding 空间切换期间保留旧代次并阻止混用', async () => {
    fixture.documentFailure = 503;
    await edit(true);
    await field('embedding.model').fill('embedding-b');
    await field('embedding.dimensions').fill('4'); await field('embedding.send_dimensions').check(); await save();
    await wait('新空间失败', async () => {
      const state = await models();
      return state.index_status === 'unavailable' && state.vector_index.building?.dimensions === 4;
    });
    const state = await models(); assert.equal(state.vector_index.active.id, initialID); assert.equal(state.vector_index.ready, false);
    const result = (await request(coreURL, '/api/ext/v1/search', { method: 'POST',
      headers: { Authorization: `Bearer ${machineKey}` }, body: { query: 'herbs', mode: 'hybrid' } })).value;
    assert.equal(result.semantic.used, false); assert.equal(result.semantic.reason, 'INDEX_NOT_READY');
    await page.locator('#settings-index-status').filter({ hasText: '构建失败' }).waitFor();
    fixture.documentFailure = 0;
    const active = await readyIndex(); assert.notEqual(active.id, initialID); assert.equal(active.dimensions, 4); initialID = active.id;
    const refreshed = page.waitForResponse(response => response.url() === `${url}/api/app/v1/models`);
    await settingPage();
    assert.equal((await (await refreshed).json()).index_status, 'ready');
    await openAdvanced();
    await embeddingStatus.filter({ hasText: 'embedding-b' }).waitFor();
    await page.locator('#settings-index-status').waitFor({ state: 'hidden' });
  });
  await check('Embedding 切换后连接检查正常', async () => {
    await edit();
    await page.getByRole('button', { name: '检查 Embedding 连接', exact: true }).click();
    await editor.locator('.settings-connection-check').getByRole('status').filter({ hasText: '连接正常' }).waitFor();
    await editor.getByRole('button', { name: '关闭', exact: true }).click();
  });
  await check('索引重建保留设置、密钥与真实浏览器会话', async () => {
    const before = await api('GET', '/settings');
    await page.goto('about:blank');
    await docker(['stop', core]);
    containers.add(`${name}-rebuild`);
    await docker(['run', ...dockerUser, '--name', `${name}-rebuild`, '--network', name, '--mount', `type=bind,source=${root},target=/data`,
      'golang:1.27.3-bookworm', '/data/moerise', 'rebuild-index', '--config', '/data/config.json']);
    await docker(['start', core]);
    await wait('重建后 Core', async () => { try { await request(coreURL, '/health/ready'); return true; } catch { return false; } });
    const active = await readyIndex(); assert.notEqual(active.id, initialID);
    const after = await api('GET', '/settings'); assert.equal(after.version, before.version); assert.deepEqual(after.secrets, before.secrets);
    const [response] = await Promise.all([
      page.waitForResponse(response => response.url() === `${url}/api/app/v1/models` && response.request().method() === 'GET'),
      settingPage(),
    ]);
    assert.equal(response.status(), 200);
    const browserModels = await response.json();
    assert.equal(browserModels.version, after.version);
    assert.equal(browserModels.index_status, 'ready');
    assert.equal(await advancedSettings.getAttribute('open'), null);
    await openAdvanced();
    await embeddingStatus.filter({ hasText: 'embedding-b' }).waitFor();
    await page.locator('#settings-index-status').waitFor({ state: 'hidden' });
    await page.locator('#settings-panel-general progress').waitFor({ state: 'hidden' });
    await page.screenshot({ path: resolve(root, 'models-desktop.png'), fullPage: true });
    await page.setViewportSize({ width: 390, height: 844 });
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    await page.screenshot({ path: resolve(root, 'models-mobile.png'), fullPage: true });
    await page.setViewportSize({ width: 320, height: 844 });
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
  });
  await check('关闭模型后基础操作与退出，模型请求保持独立密钥', async () => {
    await edit();
    await field('embedding.enabled').uncheck(); await save();
    assert.equal((await models()).index_status, 'disabled');
    await embeddingStatus.filter({ hasText: '已关闭' }).waitFor();
    await page.locator('#settings-index-status').waitFor({ state: 'hidden' });
    await api('POST', '/notes', { content: 'note after disabling models' }, 201);
    assert.equal((await api('GET', '/notes?query=disabling')).notes.length, 1);
    assert.deepEqual(fixture.violations, []); assert.deepEqual(evidence.pageErrors, []);
    await api('DELETE', '/session', undefined, 204); await api('GET', '/models', undefined, 401);
    await page.locator('#navigation-toggle').click();
    await page.locator('#account-settings').click();
    await page.locator('#settings-tab-general').click(); await page.locator('#logout').click();
    await page.locator('#login-form').waitFor({ state: 'visible' });
  });
  success = true;
} catch (error) {
  evidence.failure = { check: step, message: error.message };
  if (page && !page.isClosed()) {
    evidence.failure.modelResults = await page.locator('[id$="-check-result"]').allTextContents();
    await page.screenshot({ path: resolve(root, 'failure.png'), fullPage: true });
  }
  if (containers.has(core)) {
    try { await writeFile(resolve(root, 'core.log'), await docker(['logs', core], true)); } catch {}
  }
  console.error(`${step}: ${error.message}`); process.exitCode = 1;
} finally {
  await browser?.close();
  await close(web); await close(mock);
  const cleanupErrors = [];
  for (const container of [...containers].reverse()) {
    try { await docker(['rm', '-f', '-v', container], true); } catch (error) { cleanupErrors.push(error.message); }
  }
  if (network) { try { await docker(['network', 'rm', name], true); } catch (error) { cleanupErrors.push(error.message); } }
  try { await cleanFiles(); } catch (error) { cleanupErrors.push(error.message); }
  evidence.cleanupErrors = cleanupErrors;
  if (cleanupErrors.length) { success = false; process.exitCode = 1; console.error('验收资源清理失败'); }
  await saveEvidence();
}
