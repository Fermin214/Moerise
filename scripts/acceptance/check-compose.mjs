import assert from 'node:assert/strict';
import { randomBytes } from 'node:crypto';
import { once } from 'node:events';
import { createServer } from 'node:net';
import { mkdir, readFile, rm, stat, writeFile } from 'node:fs/promises';
import { resolve } from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';
import { selectPaperOption } from '../../web/test/browser-helpers.mjs';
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
const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !/^(COMPOSE_|MOERISE_)/.test(key)));
const runDocker = (args, options = {}) => runProcess('docker', args, { cwd: repo, env, ...options });
const dependencyCheck = { signal: control.signal, timeout: 10_000 };
await runProcess('python3', ['-c', 'import sys, zipfile; assert sys.version_info.major == 3'], dependencyCheck)
  .catch(error => { throw new Error('Compose 验收需要 Python 3（python3，含标准库 zipfile）。', { cause: error }); });
const version = await runDocker(['compose', 'version', '--short'], dependencyCheck)
  .catch(error => { throw new Error('Compose 验收需要 Docker Compose 2.24.4 或更高版本。', { cause: error }); });
const [, major, minor, patch] = /^v?(\d+)\.(\d+)\.(\d+)(?:[-+].*)?$/.exec(version) || [];
assert.ok(Number(major) > 2 || Number(major) === 2 && (Number(minor) > 24 || Number(minor) === 24 && Number(patch) >= 4),
  `Compose 验收需要 Docker Compose 2.24.4 或更高版本，检测到 ${version}。`);
const username = 'acceptance-owner';
const password = randomBytes(24).toString('hex');
const setupToken = randomBytes(32).toString('hex');
const token = randomBytes(32).toString('hex');
const socket = createServer().listen(0, '127.0.0.1');
await once(socket, 'listening');
const port = socket.address().port;
await new Promise(resolveClose => socket.close(resolveClose));
const origin = `http://127.0.0.1:${port}`;
await mkdir(directory, { recursive: true, mode: 0o700 });
await writeFile(envFile, [
  `MOERISE_IMAGE_TAG=${imageTag}`, `MOERISE_PORT=${port}`, `MOERISE_PUBLIC_ORIGIN=${origin}`,
  `MOERISE_SETUP_TOKEN=${setupToken}`, `MOERISE_ACCESS_TOKEN=${token}`,
].join('\n') + '\n', { mode: 0o600 });
env.MOERISE_ENV_FILE = envFile;
const compose = (args, { override, ...options } = {}) => runDocker(['compose', '--file', resolve(repo, 'compose.yaml'),
  ...(override ? ['--file', override] : []), '--project-name', project, '--env-file', envFile, ...args], options);
async function runCompose(args, override) {
  let diagnostics = '';
  try {
    return await compose(args, { override, signal: control.signal, timeout: 300_000,
      onStderr: chunk => { diagnostics = (diagnostics + chunk.toString()).slice(-8000); } });
  } catch (error) {
    throw new Error(`Compose ${args.join(' ')}: ${diagnostics}`, { cause: error });
  }
}
let cookie, csrf;
async function api(method, path, body, status = 200, key = 'compose-native-note', timeout = 30_000) {
  const headers = { Origin: origin, 'Idempotency-Key': key };
  if (cookie) Object.assign(headers, { Cookie: cookie, 'X-CSRF-Token': csrf });
  if (body !== undefined && !(body instanceof FormData)) headers['Content-Type'] = 'application/json';
  const response = await fetch(origin + path, { method, headers, signal: AbortSignal.timeout(timeout),
    body: body === undefined || body instanceof FormData ? body : JSON.stringify(body) }).catch(error => {
    throw new Error(`${method} ${path}: ${error.message}`, { cause: error });
  });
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

async function mcp(bearer, name, args, status = 200) {
  const response = await fetch(origin + '/mcp', { method: 'POST', signal: AbortSignal.timeout(30_000),
    headers: { Authorization: `Bearer ${bearer}`, 'Content-Type': 'application/json',
      Accept: 'application/json, text/event-stream', 'MCP-Protocol-Version': '2025-11-25' },
    body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name, arguments: args } }) });
  assert.equal(response.status, status, name);
  if (status !== 200) return;
  const message = await response.json();
  assert.ok(!message.error && !message.result?.isError, JSON.stringify(message));
  return message.result.structuredContent;
}

let succeeded = false;
try {
  if (!prebuilt) await runCompose(['build', 'moerise']);
  const imageContainer = await runDocker(['create', image]);
  try {
    const imageTmp = resolve(directory, 'image-tmp');
    await runDocker(['cp', `${imageContainer}:/tmp`, imageTmp]);
    assert.equal((await stat(imageTmp)).mode & 0o7777, 0o1777);
  } finally {
    await runDocker(['rm', imageContainer]);
  }
  await runCompose(['up', '-d', '--no-build', 'moerise']);
  await ready();
  assert.equal((await api('GET', '/api/app/v1/capabilities')).setup_required, true);
  await api('POST', '/api/app/v1/setup', { username, password }, 403);
  await api('POST', '/api/app/v1/setup', { username, password, setup_token: setupToken }, 204);
  await api('POST', '/api/app/v1/setup', {}, 404);
  csrf = (await api('POST', '/api/app/v1/session', { username, password })).csrf_token;
  const product = await api('GET', '/api/app/v1/settings');
  const timezone = 'Asia/Tokyo';
  await api('PATCH', '/api/app/v1/settings', { version: product.version, settings: { timezone } });
  const note = await api('POST', '/api/app/v1/notes', { content: 'Compose 本地真源 #验收',
    attachments: [{ filename: 'readme.txt', type: 'text/plain', content: 'VGVzdA==' }] }, 201);
  const bough = await api('GET', '/api/app/v1/map');
  assert.equal(bough.algorithm, 'bough-v1');
  assert.equal(bough.status, 'ready');
  assert.deepEqual(bough.points.map(point => point.name), [note.name]);
  assert.equal((await runCompose(['ps', '--services', '--status', 'running'])).trim(), 'moerise');
  const notePath = '/api/app/v1/notes/' + note.name.split('/').at(-1);
  const attachment = await fetch(origin + note.attachments[0].content_url, { headers: { Cookie: cookie } });
  assert.equal(attachment.status, 200);
  assert.equal(await attachment.text(), 'Test');
  assert.equal(attachment.headers.get('x-content-type-options'), 'nosniff');
  await api('DELETE', notePath, { source_hash: note.source_hash }, 204);
  assert.equal((await api('GET', '/api/app/v1/trash')).notes[0].name, note.name);
  await api('POST', `/api/app/v1/trash/${note.name.split('/').at(-1)}/restore`, undefined, 204);
  const coreContainer = await runCompose(['ps', '-q', 'moerise']);
  const coreSettings = await runDocker(['inspect', '--format',
    '{{.Config.User}} {{.HostConfig.ReadonlyRootfs}} {{index .HostConfig.Tmpfs "/tmp"}}', coreContainer]);
  assert.match(coreSettings, /^10001:10001 true (?=.*\bmode=1777\b).*$/);
  await runCompose(['stop', 'moerise']);
  const rebuild = await runCompose(['run', '--rm', '--no-deps', '-T', 'moerise', 'rebuild-index']);
  assert.match(rebuild, /Note index rebuilt from the local state/);
  await runCompose(['up', '-d', '--no-build', 'moerise']);
  await ready();
  assert.equal((await api('GET', '/api/app/v1/settings')).settings.timezone, timezone);
  const rebuiltSearch = await api('POST', '/api/app/v1/search', { query: '本地真源', mode: 'keyword' });
  assert.ok(rebuiltSearch.notes.some(item => item.name === note.name));
  if (flags.has('--browser')) {
    const largeAttachment = new Blob([randomBytes(18 << 20)], { type: 'application/octet-stream' });
    for (let index = 0; index < 3; index++) {
      const form = new FormData();
      form.append('file', largeAttachment, `archive-${index}.bin`);
      const { token, size } = await api('POST', '/api/app/v1/attachments', form, 201);
      assert.equal(size, largeAttachment.size);
      await api('POST', '/api/app/v1/notes', { content: `ZIP 流式验收 ${index}`, uploaded_attachments: [{ token }] },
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
      const welcome = page.getByRole('dialog', { name: '欢迎使用 Moerise' });
      const privacySwitch = welcome.getByRole('switch');
      assert.equal(await privacySwitch.isChecked(), false);
      assert.ok(await privacySwitch.evaluate(node => node.offsetWidth / node.offsetHeight > 1.4));
      await welcome.getByRole('button', { name: '进入 Moerise' }).click();
      await page.getByText('Compose 本地真源', { exact: false }).first().waitFor();
      await page.locator('nav a[href="/map"]').click();
      await page.locator('#map-field[data-rendered="true"]').waitFor();
      assert.equal(await page.title(), 'Moerise');
      await page.locator('nav a[href="/"]').click();
      await page.getByText('Compose 本地真源', { exact: false }).first().waitFor();
      const searchToggle = page.locator('#search-toggle');
      const query = page.locator('#q');
      const models = page.waitForResponse(response => response.url().endsWith('/api/app/v1/models') && response.ok());
      await searchToggle.click();
      assert.equal((await (await models).json()).embedding.enabled, false);
      await page.getByRole('group', { name: '搜索方式' }).waitFor({ state: 'hidden' });
      await query.fill('本地真源');
      await query.press('Enter');
      await page.waitForURL(url => url.searchParams.get('query') === '本地真源');
      await page.locator('#notes article').filter({ hasText: 'Compose 本地真源' }).waitFor();
      const archiveFixtures = page.locator('#notes article').filter({ hasText: 'ZIP 流式验收' });
      assert.equal(await archiveFixtures.count(), 0);
      await query.fill('');
      await query.press('Enter');
      await archiveFixtures.first().waitFor();
      await searchToggle.click();
      await page.locator('#notes[aria-busy="false"]').waitFor();
      const releaseCreate = Promise.withResolvers();
      const createEndpoint = `${origin}/api/app/v1/notes`;
      await page.route(createEndpoint, async route => {
        assert.equal(route.request().method(), 'POST');
        await releaseCreate.promise;
        await route.continue();
      }, { times: 1 });
      const composer = page.getByRole('textbox', { name: '写点什么' });
      try {
        await composer.fill('连续记录第一条');
        await Promise.all([
          page.waitForRequest(request => request.url() === createEndpoint && request.method() === 'POST', { timeout: 10_000 }),
          composer.press('Control+Enter'),
        ]);
        assert.equal(await page.locator('#composer-editor.is-empty').count(), 1);
        await composer.fill('连续记录第二条');
        await composer.press('Control+Enter');
      } finally { releaseCreate.resolve(); }
      for (const content of ['连续记录第一条', '连续记录第二条']) {
        await page.locator('#notes article').filter({ hasText: content }).waitFor();
      }
      const nativeCard = page.locator('#notes article').filter({ hasText: 'Compose 本地真源' }).first();
      await nativeCard.getByRole('button', { name: '更多操作' }).click();
      await nativeCard.getByRole('menuitem', { name: '编辑' }).click();
      const editor = page.getByRole('dialog', { name: '编辑笔记' });
      await editor.getByRole('textbox', { name: '编辑笔记内容' }).waitFor();
      assert.equal(await page.locator('#notes form').count(), 0);
      await editor.getByRole('button', { name: '取消' }).click();
      await page.goto(origin + '/settings');
      await page.locator('#settings-tab-account').click();
      await page.getByRole('button', { name: '导入与导出' }).click();
      const download = page.waitForEvent('download');
      await page.getByRole('link', { name: '导出 ZIP' }).click();
      const zip = await download;
      await zip.saveAs(resolve(directory, 'export.zip'));
      assert.ok((await stat(resolve(directory, 'export.zip'))).size > 16 << 20);
      await page.locator('#notes-import-file').setInputFiles(resolve(directory, 'export.zip'));
      await page.getByRole('button', { name: '预览导入' }).click();
      await page.getByRole('button', { name: '确认导入' }).click();
      await page.getByText('已导入 0 条，跳过 6 条。').waitFor();
      await page.getByRole('button', { name: '关闭', exact: true }).click();
      const importZip = resolve(directory, 'replica.zip');
      await runProcess('python3', ['-c',
        'import sys, zipfile\nwith zipfile.ZipFile(sys.argv[1], "w") as archive:\n    archive.writestr("replica.md", sys.argv[2])',
        importZip, '---\ntags: [独立标签, 临时筛选]\n---\n导入后编辑 #临时筛选']);
      await page.getByRole('button', { name: '导入与导出' }).click();
      await page.locator('#notes-import-file').setInputFiles(importZip);
      await page.getByRole('button', { name: '预览导入' }).click();
      await page.getByRole('button', { name: '确认导入' }).click();
      await page.getByText('已导入 1 条，跳过 0 条。').waitFor();
      await page.getByRole('button', { name: '关闭', exact: true }).click();
      await page.locator('#tags button[title="临时筛选"]').click();
      const imported = page.locator('#notes article').filter({ hasText: '导入后编辑' });
      await imported.getByRole('button', { name: '更多操作' }).click();
      await imported.getByRole('menuitem', { name: '编辑' }).click();
      await editor.getByRole('textbox', { name: '编辑笔记内容' }).fill('导入后编辑，保留独立标签');
      await editor.getByRole('button', { name: '保存' }).click();
      await page.locator('#empty').waitFor({ state: 'visible' });
      await page.locator('#tags button[title="独立标签"]').click();
      await page.getByRole('button', { name: '移除筛选 #临时筛选' }).click();
      await imported.waitFor();
      await imported.getByRole('button', { name: '更多操作' }).click();
      await imported.getByRole('menuitem', { name: '删除' }).click();
      await imported.getByRole('button', { name: '删除', exact: true }).click();
      await imported.waitFor({ state: 'detached' });
      await page.locator('#account-settings').press('Enter');
      const appearance = page.getByRole('combobox', { name: '外观' });
      await selectPaperOption(appearance, 'dark');
      assert.equal(await page.locator('html').getAttribute('data-theme'), 'dark');
      await selectPaperOption(appearance, 'auto');
      await page.locator('#settings-tab-account').click();
      await page.getByRole('button', { name: '回收站' }).click();
      const trash = page.getByRole('dialog', { name: '回收站' });
      const restore = trash.locator('.settings-trash-row').filter({ hasText: '导入后编辑' }).getByRole('button', { name: '恢复' });
      const delta = page.waitForResponse(response => response.url().includes('/api/app/v1/sync/notes?') && response.ok());
      await restore.click();
      await delta;
      await restore.waitFor({ state: 'detached' });
      await trash.getByRole('button', { name: '关闭' }).click();
      const reads = [];
      const trackReads = request => {
        const path = new URL(request.url()).pathname;
        if (request.method() === 'GET' && /^\/api\/app\/v1\/(?:notes(?:\/[^/]+)?|sync\/notes|tags|calendar)$/.test(path)) reads.push(path);
      };
      page.on('request', trackReads);
      await page.locator('#tags button[title="独立标签"]').click();
      await imported.waitFor();
      await imported.locator('.note-colophon .dlink').click();
      await page.locator('#notes article.note').filter({ hasText: '保留独立标签' }).waitFor();
      await page.locator('#back').click();
      await page.locator('#back').waitFor({ state: 'hidden' });
      await imported.waitFor();
      await imported.locator('.note-colophon .dlink:focus').waitFor();
      assert.deepEqual(reads, []);
      page.off('request', trackReads);
      await page.locator('#account-settings').press('Enter');
      await page.waitForURL(url => url.pathname === '/settings');
      await page.locator('#settings-tab-ai').click();
      await page.getByRole('button', { name: '访问令牌' }).click();
      await page.getByRole('button', { name: '创建令牌' }).click();
      const form = page.getByRole('dialog', { name: '创建令牌' });
      await form.getByLabel('名称', { exact: true }).fill('验收客户端');
      await form.getByLabel('创建笔记', { exact: true }).check();
      await form.getByRole('button', { name: '创建令牌' }).click();
      const value = page.getByLabel('令牌仅显示一次');
      await value.waitFor();
      const aiToken = await value.inputValue();
      await page.context().grantPermissions(['clipboard-read', 'clipboard-write']);
      await page.getByRole('button', { name: '复制令牌' }).click();
      await page.getByText('已复制', { exact: true }).waitFor();
      assert.equal(await page.evaluate(() => navigator.clipboard.readText()), aiToken);
      await page.getByRole('dialog', { name: '已创建令牌' }).getByRole('button', { name: '关闭' }).click();
      const tokens = page.getByRole('dialog', { name: '访问令牌' });
      const aiNote = await mcp(aiToken, 'create_note', { idempotency_key: 'compose-ai', content: 'AI 验收笔记', batch_id: 'browser' });
      await tokens.getByRole('button', { name: '关闭' }).click();
      await page.getByRole('button', { name: 'AI 修改记录' }).click();
      await page.locator('.settings-ai-batch-toggle').first().click();
      await page.getByText('AI 验收笔记', { exact: true }).last().waitFor();
      await page.getByRole('button', { name: /整批回滚/ }).click();
      await page.getByText('已回滚 1 条，已删除 0 条，有冲突 0 条。').waitFor();
      assert.ok((await api('GET', '/api/app/v1/trash')).notes.some(note => note.name === aiNote.name));
      const revisions = page.getByRole('dialog', { name: 'AI 修改记录' });
      await revisions.getByRole('button', { name: '关闭' }).click();
      async function createConflict(key, content) {
        const note = await mcp(aiToken, 'create_note', { idempotency_key: key, content, batch_id: 'conflicts' });
        await api('PATCH', '/api/app/v1/notes/' + note.name.split('/').at(-1), {
          content: '本人修改 ' + content, source_hash: note.source_hash,
        }, 200, key + '-human');
        return note.name;
      }
      const firstConflict = await createConflict('first-conflict', '已确认笔记');
      await page.getByRole('button', { name: 'AI 修改记录' }).click();
      await revisions.getByRole('button', { name: '整批回滚' }).click();
      await page.getByText('已回滚 0 条，已删除 0 条，有冲突 1 条。').waitFor();
      await revisions.getByRole('button', { name: '覆盖冲突' }).click();
      const newConflict = await createConflict('new-conflict', '后来加入的笔记');
      const newUnchanged = await mcp(aiToken, 'create_note', { idempotency_key: 'new-unchanged', content: '后来创建的笔记', batch_id: 'conflicts' });
      await page.getByRole('dialog', { name: '覆盖笔记之后的修改？' }).getByRole('button', { name: '覆盖冲突' }).click();
      await page.getByText('已回滚 1 条，已删除 0 条，有冲突 0 条。').waitFor();
      assert.ok((await api('GET', '/api/app/v1/trash')).notes.some(note => note.name === firstConflict));
      assert.equal((await api('GET', '/api/app/v1/notes/' + newConflict.split('/').at(-1))).content, '本人修改 后来加入的笔记');
      assert.equal((await api('GET', '/api/app/v1/notes/' + newUnchanged.name.split('/').at(-1))).source_hash, newUnchanged.source_hash);
      await revisions.getByRole('button', { name: '关闭' }).click();
      await page.getByRole('button', { name: '访问令牌' }).click();
      await tokens.getByText('最近使用：', { exact: false }).waitFor();
      await tokens.getByRole('button', { name: '删除', exact: true }).click();
      await page.getByRole('dialog', { name: '删除这个令牌？' }).getByRole('button', { name: '删除' }).click();
      await tokens.getByText('暂无访问令牌。').waitFor();
      await mcp(aiToken, 'create_note', { idempotency_key: 'revoked', content: 'revoked' }, 401);
      await page.goto(origin);
      const content = '>#共同\n> #想法\n\n~~#开发~~ ~~#共同~~，\n正文 #想法、#路径/子项 和 #共同。\n正文 #开发-新功能| 和 #开发';
      const writing = page.locator('#content');
      await writing.fill(content);
      const previewTags = await writing.locator('.cm-md-tag').allTextContents();
      assert.deepEqual(previewTags, ['#想法', '#想法', '#路径/子项', '#共同', '#开发']);
      assert.deepEqual(await writing.locator('.cm-md-del').allTextContents(), ['#开发', '#共同']);
      const saved = page.waitForResponse(response => response.url() === `${origin}/api/app/v1/notes` &&
        response.request().method() === 'POST' && response.status() === 201);
      await writing.press('Control+Enter');
      const written = await (await saved).json();
      assert.equal(written.content, content);
      assert.deepEqual(written.tags, ['想法', '路径', '路径/子项', '共同', '开发']);
      const rendered = page.locator(`#notes [data-name="${written.name}"]`);
      await rendered.waitFor();
      assert.deepEqual(await rendered.locator('.inline-tag').allTextContents(), previewTags);
      assert.deepEqual(await rendered.locator('del').allTextContents(), ['#开发', '#共同']);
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
  assert.equal((await api('GET', '/api/app/v1/settings')).settings.timezone, timezone);
  assert.equal((await api('GET', notePath)).name, note.name);
  assert.doesNotMatch(await runCompose(['logs', '--no-color', 'moerise']), /\b6410\b|disk I\/O error/i);
  const spillFixture = resolve(directory, 'sqlite-spill.zip');
  const fixtureSize = 440;
  await runProcess('python3', ['-c', [
    'import sys, zipfile',
    'with zipfile.ZipFile(sys.argv[1], "w", zipfile.ZIP_DEFLATED) as archive:',
    '    for index in range(int(sys.argv[2])):',
    '        paragraph = "tempfilespill " + "x" * 1020 + "\\n\\n"',
    '        content = f"Fixture {index}\\n\\n" + paragraph * 62',
    '        archive.writestr(f"spill-{index}.md", content)',
  ].join('\n'), spillFixture, String(fixtureSize)]);
  const preview = await fetch(origin + '/api/app/v1/import/preview?format=markdown-zip', {
    method: 'POST', headers: { Origin: origin, Cookie: cookie, 'X-CSRF-Token': csrf, 'Content-Type': 'application/zip' },
    body: await readFile(spillFixture), signal: AbortSignal.timeout(60_000),
  });
  assert.equal(preview.status, 200, 'SQLite spill fixture preview');
  const imported = await api('POST', '/api/app/v1/import/commit', { preview_id: (await preview.json()).preview_id },
    200, 'compose-spill-fixture', 120_000);
  assert.equal(imported.created, fixtureSize);
  const spillSearch = { query: 'tempfilespill', mode: 'keyword' };
  assert.equal((await api('POST', '/api/app/v1/search', spillSearch)).notes.length, 20);
  assert.doesNotMatch(await runCompose(['logs', '--no-color', 'moerise']), /\b6410\b|disk I\/O error/i);
  const blockedTmp = resolve(directory, 'blocked-tmp.yaml');
  await writeFile(blockedTmp, 'services:\n  moerise:\n    tmpfs: !override ["/tmp:size=16m,mode=0755"]\n');
  await runCompose(['up', '-d', '--no-build', '--force-recreate', 'moerise'], blockedTmp);
  await ready();
  assert.ok((await api('POST', '/api/app/v1/search', { query: '本地真源', mode: 'keyword' })).notes.some(item => item.name === note.name));
  const blocked = await api('POST', '/api/app/v1/search', spillSearch, 500);
  assert.equal(blocked.error.code, 'INTERNAL');
  if (flags.has('--keep')) {
    await runCompose(['up', '-d', '--no-build', '--force-recreate', 'moerise']);
    await ready();
  }
  console.log('PASS Compose 原生部署、会话、附件、回收站、只读容器索引重建、备份与恢复' +
    (flags.has('--browser') ? '、Web 内存副本与连续记录、导入标签、令牌管理与 AI 回滚' : ''));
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
