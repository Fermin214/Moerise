import assert from 'node:assert/strict';
import { once } from 'node:events';
import { spawn } from 'node:child_process';
import { randomBytes, randomUUID } from 'node:crypto';
import { mkdir, open, readFile, rm, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
import { parseArgs } from 'node:util';
import { setTimeout as delay } from 'node:timers/promises';
import { runProcess } from '../lib/process.mjs';

const { values } = parseArgs({ options: {
  notes: { type: 'string' }, vectors: { type: 'string' }, dimensions: { type: 'string', default: '1024' },
  keep: { type: 'boolean' }, 'skip-web-build': { type: 'boolean' }, 'fixed-snapshots': { type: 'string' },
} });
assert.ok(!values.vectors || values.notes, '--vectors 需要 --notes');
const repo = resolve(import.meta.dirname, '../..');
const root = resolve(repo, '.local/tmp', `bough-${randomBytes(6).toString('hex')}`);
const binary = resolve(root, 'moerise');
const username = 'bough-owner', password = randomBytes(24).toString('hex');
const modelKey = randomBytes(24).toString('hex');
const tags = ['想法', 'Prompt', '开发', '灵感', '摘录'];
const samples = [
  { id: '100', count: 100, from: '2026-08-02', to: '2026-12-02' },
  { id: '2200', count: 2200, from: '2022-01-12', to: '2026-12-02' },
  { id: 'seasons', count: 36, from: '2023-01-08', to: '2026-12-02', untagged: true },
];
if (values.notes) {
  const notes = JSON.parse(await readFile(values.notes, 'utf8'));
  assert.ok(Array.isArray(notes) && notes.length > 0 && notes.every(note => typeof note.content === 'string'));
  samples.splice(0, samples.length, { id: 'corpus', count: notes.length, notes });
}

let child, childExit, log, model, browser;
const stop = new AbortController();
for (const signal of ['SIGINT', 'SIGTERM']) process.once(signal, () => stop.abort());
const timings = [];

async function listen(server) {
  stop.signal.throwIfAborted();
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  return server.address().port;
}

async function closeServer(server) {
  if (server) await new Promise(resolveClose => { server.close(resolveClose); server.closeAllConnections(); });
}

async function stopCore() {
  if (!child) return;
  if (child.exitCode === null) child.kill('SIGTERM');
  await childExit;
  child = undefined;
  await log.close();
}

function makeNotes(sample) {
  const start = Date.parse(sample.from), end = Date.parse(sample.to);
  return Array.from({ length: sample.count }, (_, index) => {
    const time = new Date(start + (end - start) * index / Math.max(1, sample.count - 1));
    const tagIndex = (index * 7 + Math.floor(index / 17)) % tags.length;
    const days = [0, 1, 8, 33][index % 4] * 86_400_000;
    const theme = ['纸本留存和记录', '独立检修和走读', '季节花木和散步', '知识整理和重读'][index % 4];
    return {
      date: time.toISOString(), updated: new Date(time.getTime() + days).toISOString(),
      tags: sample.untagged ? [] : [tags[tagIndex]],
      content: `${theme}。第 ${index + 1} 篇。傍晚路过老院墙，记下那一日窗外的光和手边读完的书。${index % 11 === 0 ? '隔日重读，补了两行自己的想法。' : ''}`,
    };
  });
}

async function start(sample) {
  const directory = resolve(root, sample.id);
  await mkdir(directory);
  const probe = createServer();
  const port = await listen(probe);
  await closeServer(probe);
  const origin = `http://127.0.0.1:${port}`;
  const config = JSON.parse(await readFile(resolve(repo, 'config.example.json'), 'utf8'));
  config.instance_id = `bough-reference-${sample.id}`;
  config.timezone = 'UTC';
  config.state_dir = resolve(directory, 'state');
  config.index_dir = resolve(directory, 'index');
  config.cursor_secret = randomBytes(32).toString('hex');
  config.access_tokens = [];
  config.web = { enabled: true, public_origin: origin, state_encryption_key: randomBytes(32).toString('base64') };
  config.stargazing.enabled = true;
  config.embedding.enabled = false;
  if (model) config.embedding = { ...config.embedding, enabled: true, provider: 'openai-compatible', protocol: 'openai-compatible',
    base_url: `http://127.0.0.1:${model.address().port}/v1`, api_key: modelKey, model: 'bough-fixture',
    dimensions: Number(values.dimensions), max_retries: 0 };
  const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith('MOERISE_')));
  const path = resolve(directory, 'config.json');
  await writeFile(path, JSON.stringify(config), { mode: 0o600 });
  await runProcess(binary, ['init-account', '--config', path, '--username', username, '--password-stdin'],
    { cwd: repo, env, input: `${password}\n` });
  log = await open(resolve(directory, 'core.log'), 'w', 0o600);
  child = spawn(binary, ['serve', '--config', path, '--host', '127.0.0.1', '--port', String(port)],
    { cwd: repo, env: { ...env, GOMAXPROCS: '2' }, stdio: ['ignore', log.fd, log.fd] });
  childExit = once(child, 'exit');
  let ready = false;
  for (let attempt = 0; attempt < 100 && child.exitCode === null; attempt++) {
    try { ready = (await fetch(origin + '/health/ready', { signal: AbortSignal.timeout(250) })).ok; } catch {}
    if (ready) break;
    await delay(100);
  }
  assert.ok(ready, 'Core 启动失败');
  let cookie, csrf;
  const api = async (method, route, body, expected = 200) => {
    const headers = { Origin: origin, 'Idempotency-Key': randomUUID() };
    if (cookie) Object.assign(headers, { Cookie: cookie, 'X-CSRF-Token': csrf });
    if (body !== undefined) headers['Content-Type'] = Buffer.isBuffer(body) ? 'application/zip' : 'application/json';
    const reply = await fetch(origin + '/api/app/v1' + route, { method, headers,
      body: body == null || Buffer.isBuffer(body) ? body : JSON.stringify(body),
      signal: AbortSignal.any([stop.signal, AbortSignal.timeout(120_000)]) });
    const text = await reply.text();
    assert.equal(reply.status, expected, `${route}: ${text.slice(0, 200)}`);
    const setCookie = reply.headers.get('set-cookie');
    if (setCookie) cookie = setCookie.split(';')[0];
    return text ? JSON.parse(text) : null;
  };
  csrf = (await api('POST', '/session', { username, password })).csrf_token;
  const notes = sample.notes || makeNotes(sample);
  const archive = resolve(directory, 'notes.zip');
  const archiveEntries = notes.map((note, index) => ({
    name: `fixture-${String(index).padStart(5, '0')}.md`,
    content: note.date ? [
      '---', `created_at: ${JSON.stringify(note.date)}`, `updated_at: ${JSON.stringify(note.updated || note.date)}`,
      `tags: ${JSON.stringify(note.tags || [])}`, '---', note.content,
    ].join('\n') : note.content,
  }));
  await runProcess('python3', ['-c', [
    'import json, sys, zipfile',
    'with zipfile.ZipFile(sys.argv[1], "w", zipfile.ZIP_DEFLATED) as archive:',
    '    for item in json.load(sys.stdin):',
    '        archive.writestr(item["name"], item["content"])',
  ].join('\n'), archive], { input: JSON.stringify(archiveEntries), cwd: repo });
  const preview = await api('POST', '/import/preview?format=markdown-zip', await readFile(archive));
  assert.equal((await api('POST', '/import/commit', { preview_id: preview.preview_id })).created, notes.length);
  if (model) {
    let indexed = false;
    for (let attempt = 0; attempt < 240; attempt++) {
      const status = await api('GET', '/models');
      if (status.index_status === 'ready') { indexed = true; break; }
      await delay(500);
    }
    assert.ok(indexed, '向量索引未就绪');
  }
  const started = performance.now(), snapshot = await api('GET', '/map');
  const cold = performance.now() - started;
  const hotReads = [];
  for (let count = 0; count < 8; count++) {
    const start = performance.now();
    assert.equal((await api('GET', '/map')).layout_version, snapshot.layout_version);
    hotReads.push(performance.now() - start);
  }
  timings.push({ sample: sample.id, cold, hotMedian: hotReads.sort((a, b) => a - b)[4] });
  assert.equal(snapshot.algorithm, 'bough-v1');
  assert.equal(snapshot.points.length, sample.count);
  assert.equal(new Set(snapshot.points.map(point => point.name)).size, sample.count);
  if (sample.untagged) assert.deepEqual(snapshot.labels.map(label => label.id),
    ['season:spring', 'season:summer', 'season:autumn', 'season:winter']);
  if (values.keep) await writeFile(resolve(directory, 'snapshot.json'), JSON.stringify(snapshot));
  return { origin, cookie, api, snapshot, directory };
}

async function fixedSnapshot(sample) {
  if (!values['fixed-snapshots'] || sample.untagged) return null;
  const path = resolve(values['fixed-snapshots'], sample.id, 'snapshot.json');
  const snapshot = JSON.parse(await readFile(path, 'utf8'));
  assert.equal(snapshot.algorithm, 'bough-v1');
  assert.equal(snapshot.points.length, sample.count);
  return snapshot;
}

async function pictures(sample, fixture, fixed) {
  for (const [width, height] of [[1600, 960], [390, 844]]) {
    for (const colorScheme of sample.untagged ? ['light'] : ['light', 'dark']) {
      const context = await browser.newContext({ locale: 'zh-CN', colorScheme, viewport: { width, height }, reducedMotion: 'reduce' });
      try {
        await context.addCookies([{ name: fixture.cookie.split('=')[0], value: fixture.cookie.split('=')[1], url: fixture.origin }]);
        const page = await context.newPage();
        await page.addInitScript(() => localStorage.setItem('moerise.privacy.v1', 'off'));
        if (fixed) await page.route('**/api/app/v1/map', route => route.fulfill({ json: fixed }));
        const errors = [];
        page.on('pageerror', error => errors.push(error.message));
        await page.goto(fixture.origin + '/map');
        await page.locator('#map-field[data-rendered="true"]').waitFor();
        assert.equal(await page.title(), 'Moerise');
        const fits = await page.evaluate(({ bounds }) => {
          const canvas = document.querySelector('.map-canvas');
          const { scale, squeeze, x, y } = history.state.mapView;
          return (bounds.min_x - x) * scale * squeeze >= -canvas.clientWidth / 2 &&
            (bounds.max_x - x) * scale * squeeze <= canvas.clientWidth / 2 &&
            (bounds.min_y - y) * scale >= -canvas.clientHeight / 2 &&
            (bounds.max_y - y) * scale <= canvas.clientHeight / 2 &&
            document.documentElement.scrollWidth <= innerWidth;
        }, fixed || fixture.snapshot);
        assert.ok(fits, `折枝裁切：${sample.id} ${width}×${height}`);
        await page.screenshot({ path: resolve(root, `${sample.id}-${width}-${colorScheme}.png`) });
        if (sample.id === '2200' && colorScheme === 'light') {
          await page.locator('[data-year="2023"]').click();
          await page.waitForFunction(() => history.state.mapView.focusYear === 2023);
          await page.evaluate(() => new Promise(requestAnimationFrame));
          await page.screenshot({ path: resolve(root, `${sample.id}-${width}-2023.png`) });
        }
        assert.deepEqual(errors, []);
      } finally { await context.close(); }
    }
  }
}

try {
  await mkdir(root, { recursive: true, mode: 0o700 });
  if (!values['skip-web-build']) await runProcess(process.execPath, ['web/build.mjs'], { cwd: repo, signal: stop.signal });
  await runProcess('go', ['build', '-p', '2', '-o', binary, '.'],
    { cwd: repo, env: { ...process.env, GOMAXPROCS: '2' }, signal: stop.signal });
  if (values.vectors) {
    const notes = samples[0].notes, dimensions = Number(values.dimensions), raw = await readFile(values.vectors);
    assert.equal(raw.length, notes.length * dimensions * 4);
    const vectors = new Map(notes.map((note, row) => [note.content.trim(),
      Array.from({ length: dimensions }, (_, column) => raw.readFloatLE((row * dimensions + column) * 4))]));
    model = createServer(async (request, response) => {
      try {
        assert.equal(request.headers.authorization, `Bearer ${modelKey}`);
        const parts = [];
        for await (const part of request) parts.push(part);
        const data = JSON.parse(Buffer.concat(parts)).input.map((text, index) => {
          const embedding = vectors.get(text.trim());
          assert.ok(embedding, '向量输入缺少对应笔记');
          return { index, embedding };
        });
        response.writeHead(200, { 'Content-Type': 'application/json' });
        response.end(JSON.stringify({ data }));
      } catch { response.writeHead(400); response.end('{}'); }
    });
    await listen(model);
  }
  const module = process.env.MOERISE_PLAYWRIGHT_MODULE || resolve(repo, 'web/node_modules/playwright/index.mjs');
  const { chromium } = await import(pathToFileURL(module).href);
  browser = await chromium.launch({ headless: true, channel: process.env.MOERISE_PLAYWRIGHT_CHANNEL || undefined });
  stop.signal.addEventListener('abort', () => { void browser.close().catch(() => {}); }, { once: true });
  for (const sample of samples) {
    const fixture = await start(sample);
    const fixed = await fixedSnapshot(sample);
    await pictures(sample, fixture, fixed);
    assert.equal((await fixture.api('POST', '/map/rebuild', {}, 202)).status, 'queued');
    assert.notEqual((await fixture.api('GET', '/map')).layout_frame, fixture.snapshot.layout_frame);
    await stopCore();
  }
  console.log(JSON.stringify({ samples: timings, ...(values.keep ? { artifacts: root } : {}) }));
} finally {
  await browser?.close();
  await stopCore();
  await closeServer(model);
  if (!values.keep) await rm(root, { recursive: true, force: true });
}
