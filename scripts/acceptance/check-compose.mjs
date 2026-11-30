import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { createServer } from 'node:net';
import { mkdir, rm, stat, writeFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';
import { runProcess } from '../lib/process.mjs';

const flags = new Set(process.argv.slice(2));
if (flags.has('--help')) {
  console.log('node scripts/acceptance/check-compose.mjs [--skip-build] [--keep] [--browser]');
  process.exit(0);
}
assert.ok([...flags].every(flag => ['--skip-build', '--keep', '--browser'].includes(flag)), '未知参数');
const repo = fileURLToPath(new URL('../../', import.meta.url));
const project = `moerise-native-${randomBytes(6).toString('hex')}`;
const directory = resolve(repo, '.local/tmp', project);
const envFile = resolve(directory, '.env');
const prebuilt = flags.has('--skip-build');
const imageTag = prebuilt ? process.env.MOERISE_IMAGE_TAG : project;
assert.ok(imageTag && /^[\w][\w.-]{0,127}$/.test(imageTag));
const image = `ghcr.io/fermin214/moerise:${imageTag}`;
const control = new AbortController();
for (const signal of ['SIGINT', 'SIGTERM']) process.once(signal, () => control.abort());
const username = 'acceptance-owner';
const password = randomBytes(24).toString('hex');
const setupToken = randomBytes(32).toString('hex');
const token = randomBytes(32).toString('hex');
const socket = createServer().listen(0, '127.0.0.1');
await once(socket, 'listening');
const port = socket.address().port;
await new Promise(resolveClose => socket.close(resolveClose));
const origin = `http://127.0.0.1:${port}`;
const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !/^(COMPOSE_|MOERISE_)/.test(key)));
await mkdir(directory, { recursive: true, mode: 0o700 });
await writeFile(envFile, [
  `MOERISE_IMAGE_TAG=${imageTag}`, `MOERISE_PORT=${port}`, `MOERISE_PUBLIC_ORIGIN=${origin}`,
  `MOERISE_SETUP_TOKEN=${setupToken}`, `MOERISE_CURSOR_SECRET=${randomBytes(32).toString('hex')}`,
  `MOERISE_STATE_ENCRYPTION_KEY=${randomBytes(32).toString('base64')}`, `MOERISE_ACCESS_TOKEN=${token}`,
].join('\n') + '\n', { mode: 0o600 });
env.MOERISE_ENV_FILE = envFile;
const runDocker = (args, options = {}) => runProcess('docker', args, { cwd: repo, env, ...options });
const compose = (args, options = {}) => runDocker(['compose', '--file', resolve(repo, 'compose.yaml'),
  '--project-name', project, '--env-file', envFile, ...args], options);
async function runCompose(args) {
  let diagnostics = '';
  try {
    return await compose(args, { signal: control.signal, timeout: 300_000,
      onStderr: chunk => { diagnostics = (diagnostics + chunk.toString()).slice(-8000); } });
  } catch (error) {
    throw new Error(`Compose ${args.join(' ')}: ${diagnostics}`, { cause: error });
  }
}
let cookie, csrf;
async function api(method, path, body, status = 200, key = 'compose-native-note') {
  const headers = { Origin: origin, 'Idempotency-Key': key };
  if (cookie) Object.assign(headers, { Cookie: cookie, 'X-CSRF-Token': csrf });
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  const response = await fetch(origin + path, { method, headers, signal: AbortSignal.timeout(30_000),
    body: body === undefined ? undefined : JSON.stringify(body) });
  assert.equal(response.status, status, `${method} ${path}`);
  const nextCookie = response.headers.get('set-cookie');
  if (nextCookie) cookie = nextCookie.split(';')[0];
  return response.status === 204 ? null : response.json();
}

async function ready() {
  const timeout = AbortSignal.any([control.signal, AbortSignal.timeout(60_000)]);
  while (!timeout.aborted) {
    try { if ((await fetch(origin + '/health/ready', { signal: timeout })).ok) return; }
    catch { timeout.throwIfAborted(); }
    await delay(250, undefined, { signal: timeout });
  }
  timeout.throwIfAborted();
}

let succeeded = false;
try {
  if (!prebuilt) await runCompose(['build', 'moerise']);
  await runCompose(['up', '-d', '--no-build', 'moerise']);
  await ready();
  assert.equal((await api('GET', '/api/app/v1/capabilities')).setup_required, true);
  await api('POST', '/api/app/v1/setup', { username, password }, 403);
  await api('POST', '/api/app/v1/setup', { username, password, setup_token: setupToken }, 204);
  await api('POST', '/api/app/v1/setup', {}, 404);
  csrf = (await api('POST', '/api/app/v1/session', { username, password })).csrf_token;
  const note = await api('POST', '/api/app/v1/notes', { content: 'Compose 本地真源 #验收',
    attachments: [{ filename: 'readme.txt', type: 'text/plain', content: 'VGVzdA==' }] }, 201);
  const notePath = '/api/app/v1/notes/' + note.name.split('/').at(-1);
  const attachment = await fetch(origin + note.attachments[0].content_url, { headers: { Cookie: cookie } });
  assert.equal(attachment.status, 200);
  assert.equal(await attachment.text(), 'Test');
  assert.equal(attachment.headers.get('x-content-type-options'), 'nosniff');
  await api('DELETE', notePath, { source_hash: note.source_hash }, 204);
  assert.equal((await api('GET', '/api/app/v1/trash')).notes[0].name, note.name);
  await api('POST', `/api/app/v1/trash/${note.name.split('/').at(-1)}/restore`, undefined, 204);
  if (flags.has('--browser')) {
    const largeAttachment = Buffer.alloc(6 << 20, 7).toString('base64');
    for (let index = 0; index < 3; index++) {
      await api('POST', '/api/app/v1/notes', { content: `ZIP 流式验收 ${index}`,
        attachments: [{ filename: `archive-${index}.bin`, type: 'application/octet-stream', content: largeAttachment }] },
      201, `compose-large-${index}`);
    }
    const module = process.env.MOERISE_PLAYWRIGHT_MODULE || resolve(repo, 'web/node_modules/playwright/index.mjs');
    const { chromium } = await import(pathToFileURL(module).href);
    const browser = await chromium.launch({ channel: process.env.MOERISE_PLAYWRIGHT_CHANNEL || undefined });
    try {
      const page = await browser.newPage({ acceptDownloads: true, locale: 'zh-CN' });
      await page.goto(origin);
      await page.locator('#username').fill(username);
      await page.locator('#password').fill(password);
      await page.locator('#login').click();
      await page.getByText('Compose 本地真源', { exact: false }).first().waitFor();
      await page.goto(origin + '/settings');
      await page.getByRole('button', { name: '导入与导出' }).click();
      const download = page.waitForEvent('download');
      await page.getByRole('link', { name: '导出 ZIP' }).click();
      const zip = await download;
      await zip.saveAs(resolve(directory, 'export.zip'));
      assert.ok((await stat(resolve(directory, 'export.zip'))).size > 16 << 20);
      await page.locator('#notes-import-file').setInputFiles(resolve(directory, 'export.zip'));
      await page.getByRole('button', { name: '预览导入' }).click();
      await page.getByRole('button', { name: '确认导入' }).click();
      await page.getByText('已导入 0 条，跳过 4 条。').waitFor();
    } finally { await browser.close(); }
  }
  await runCompose(['stop', 'moerise']);
  await runCompose(['run', '--rm', '--no-deps', 'moerise', 'backup', '--output', '/backups/acceptance']);
  await runCompose(['run', '--rm', '--no-deps', 'moerise', 'restore', '--source', '/backups/acceptance',
    '--safety-backup', '/backups/replaced']);
  await runCompose(['up', '-d', '--no-build', 'moerise']);
  await ready();
  await api('GET', '/api/app/v1/session', undefined, 401);
  csrf = (await api('POST', '/api/app/v1/session', { username, password })).csrf_token;
  assert.equal((await api('GET', notePath)).name, note.name);
  console.log('PASS Compose 原生部署、会话、附件、回收站、备份与恢复');
  succeeded = true;
} finally {
  if (succeeded && flags.has('--keep')) {
    console.log(`已保留 ${project} 和 ${directory}`);
  } else {
    try { await compose(['down', '--volumes', '--remove-orphans', '--timeout', '10']); }
    finally {
      if (!prebuilt) {
        const found = await runDocker(['image', 'ls', '-q', image]);
        if (found) await runDocker(['image', 'rm', image]);
      }
      await rm(directory, { recursive: true, force: true });
    }
  }
}
