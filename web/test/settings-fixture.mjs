import { boughFixture } from './bough-fixture.mjs';
import assert from 'node:assert/strict';
import http from 'node:http';
import { once } from 'node:events';
import { text as readRequestText } from 'node:stream/consumers';
import { pathToFileURL, fileURLToPath } from 'node:url';
import { returningBrowser, syncFixture } from './browser-helpers.mjs';
import { createWebServer } from './fixture-server.mjs';

const runtime = process.env.MOERISE_PLAYWRIGHT_MODULE;
const { [process.env.MOERISE_PLAYWRIGHT_ENGINE || 'chromium']: browserType } = runtime
  ? await import(pathToFileURL(runtime).href) : await import('playwright');
const dates = ['09:00'];

function settings() {
  return {
    version: 1,
    settings: {
      timezone: 'Asia/Hong_Kong',
      review: { count: 3, min_age_hours: 72, recent_days: 7, include_archived: false },
      notifications: { enabled: false, times: [...dates] },
      embedding: { enabled: false, provider: 'bailian', protocol: 'dashscope', base_url: null,
        model: 'qwen3.7-text-embedding', dimensions: 1024, send_dimensions: false, batch_size: 20,
        timeout_seconds: 30, max_concurrency: 2, max_retries: 2, query_instruction: null },
      channel: { kind: 'none', app_id: null, user_open_id: null, destination: null, feishu_mode: 'websocket',
        qq_app_id: null, webhook_images: false, webhook_app_id: null },
      stargazing: { enabled: true },
    },
    secrets: Object.fromEntries(['embedding_api_key', 'app_secret', 'verification_token', 'encrypt_key', 'webhook_url',
      'webhook_secret', 'bot_token', 'qq_app_secret', 'webhook_app_secret'].map(name => [name, { configured: false }])),
    channel_status: {}, channel_capabilities: { text: false, images: false, record: false },
  };
}

export async function settingsFixture(t, { language = 'zh-CN', mobile = false, returning = true, viewport, showScrollbars = false } = {}) {
  const state = { value: settings(), sessions: new Map(), sessionRequests: [], sessionReadUnavailable: false,
    account: { user: { name: 'users/1', display_name: '设置测试' } },
    gets: 0, patches: [], checks: [], telemetry: false, batches: [],
    index: 'disabled', modelReads: 0, modelError: null, holdModels: null,
    mapReads: 0, rebuilds: 0, deliveries: [], retries: [], fail: null, checkFail: null,
    hold: null, holdCheck: null, holdNotes: null, notesFail: null, nextSettingsRead: null, csrf: false,
    notes: [], notesReads: [], trash: [], revisions: [], tokens: [], importGate: null,
    mapData: null, modelVersion: null, holdLogout: null, holdSession: null, onSessionGet: null,
    oauthInspect: null, oauthAuthorize: null, oauthRequests: [],
    lan: { enabled: false, paired: false }, pairingCount: 0 };
  const sync = syncFixture();
  const core = http.createServer(async (req, res) => {
    const path = new URL(req.url, 'http://localhost').pathname;
    const raw = await readRequestText(req);
    const json = (data, status = 200) => {
      if (res.destroyed) return;
      res.writeHead(status, { 'Content-Type': 'application/json' }); res.end(JSON.stringify(data));
    };
    const error = (code, status) => json({ error: { code } }, status);
    let sessionId = /(?:^|;\s*)settings-session=(\d+)/.exec(req.headers.cookie || '')?.[1];
    let csrf = state.sessions.get(sessionId);
    if (path === '/api/app/v1/session') {
      state.sessionRequests.push({ method: req.method, sessionId, csrf: req.headers['x-csrf-token'] });
      if (req.method === 'POST') {
        sessionId = String(state.sessionRequests.filter(request => request.method === 'POST').length);
        csrf = `csrf-settings-${sessionId}`;
        state.sessions.set(sessionId, csrf);
        res.setHeader('Set-Cookie', `settings-session=${sessionId}; HttpOnly; SameSite=Lax; Path=/`);
      }
      if (req.method === 'DELETE') {
        if (state.holdLogout) await state.holdLogout;
        if (csrf && req.headers['x-csrf-token'] !== csrf) { error('CSRF_REJECTED', 403); return; }
        state.sessions.delete(sessionId);
        res.setHeader('Set-Cookie', 'settings-session=; Max-Age=0; HttpOnly; SameSite=Lax; Path=/');
        res.writeHead(204); res.end(); return;
      }
      if (!csrf) { error('SESSION_UNAUTHORIZED', 401); return; }
      if (req.method === 'GET') {
        state.onSessionGet?.();
        if (state.holdSession) await state.holdSession;
      }
      if (req.method === 'GET' && state.sessionReadUnavailable) { error('SOURCE_UNAVAILABLE', 503); return; }
      json({ ...state.account, timezone: state.value.settings.timezone,
        stargazing_enabled: state.value.settings.stargazing.enabled, csrf_token: csrf });
      return;
    }
    if (!csrf) { error('SESSION_UNAUTHORIZED', 401); return; }
    if (path.startsWith('/api/app/v1/desktop/lan')) {
      if (!state.account.desktop_local) { error('NOT_FOUND', 404); return; }
      if (req.method !== 'GET') assert.equal(req.headers['x-csrf-token'], csrf);
      if (path.endsWith('/lan')) {
        if (req.method === 'PATCH') {
          const { enabled = state.lan.enabled, address = state.lanAddresses?.[0] || '192.168.1.10' } = JSON.parse(raw);
          state.lan = { enabled, paired: false, pairing_pending: false,
            ...(enabled && { origin: `https://${address}:8788`, addresses: state.lanAddresses || [address] }) };
        }
        json(state.lan);
      } else if (req.method === 'DELETE') {
        state.lan.paired = false;
        state.lan.pairing_pending = false;
        res.writeHead(204); res.end();
      } else {
        const host = new URL(state.lan.origin).hostname;
        const token = String(++state.pairingCount).padStart(43, 'a');
        const expires = state.lanClock || Date.now();
        state.lan.pairing_pending = true;
        json({ lan_ips: [host], port: 8788, ca_sha256: 'b'.repeat(64),
          expires_at: new Date(expires + 300_000).toISOString(),
          qr_payload: `moerise-pair://v1?fp=${'b'.repeat(64)}&hosts=${host}&port=8788&token=${token}` });
      }
      return;
    }
    if (path === '/api/app/v1/capabilities') {
      json({ version: '1.2.3', telemetry: { schema: 1, allowed: state.telemetry } }); return;
    }
    if (path === '/api/app/v1/telemetry') {
      assert.equal(req.headers['x-csrf-token'], csrf);
      state.batches.push(JSON.parse(raw)); res.writeHead(204); res.end(); return;
    }
    if (path === '/api/app/v1/models') {
      state.modelReads++;
      await state.holdModels;
      if (state.modelError) { error(state.modelError, 503); return; }
      json({ version: state.modelVersion ?? state.value.version, embedding: state.value.settings.embedding, index_status: state.index,
        vector_index: { building: ['building', 'unavailable'].includes(state.index) ? { chunks: 12, completed_chunks: 4 } : null } }); return;
    }
    if (path === '/api/app/v1/reviews/daily') {
      json({ id: 'settings-review', date: '2026-10-30', timezone: state.value.settings.timezone, items: [] }); return;
    }
    if (path === '/api/app/v1/walks/start') {
      json({ mode: 'random', path: [], exhausted: true, warnings: [] }); return;
    }
    if (path === '/api/app/v1/map') {
      state.mapReads++;
      json(state.mapData || boughFixture('disabled')); return;
    }
    if (path === '/api/app/v1/map/rebuild') {
      assert.equal(req.headers['x-csrf-token'], csrf);
      state.rebuilds++; json({ status: 'queued' }); return;
    }
    if (['/api/app/v1/models/embedding/check', '/api/app/v1/channels/check'].includes(path)) {
      assert.equal(req.headers['x-csrf-token'], csrf);
      const body = JSON.parse(raw);
      state.checks.push({ path, ...body });
      if (body.version !== state.value.version) { error('SETTINGS_CONFLICT', 409); return; }
      await state.holdCheck;
      if (state.checkFail) { error(state.checkFail, 503); return; }
      json({ version: body.version, status: 'ok', duration_ms: 17 }); return;
    }
    if (path === '/api/app/v1/sync/notes') {
      const params = new URL(req.url, 'http://localhost').searchParams;
      state.notesReads.push(Object.fromEntries(params));
      await state.holdNotes;
      if (state.notesFail) { error('NOTE_LIST_INVALID', state.notesFail); return; }
      json(sync(params, state.notes)); return;
    }
    if (path === '/api/app/v1/trash') { json({ notes: state.trash }); return; }
    if (path === '/api/app/v1/trash/archived/restore') {
      state.notes.push(state.trash.shift());
      res.writeHead(204); res.end(); return;
    }
    if (path === '/api/app/v1/ai/tokens') { json({ tokens: state.tokens }); return; }
    if (path.startsWith('/api/app/v1/ai/tokens/') && req.method === 'DELETE') {
      assert.equal(req.headers['x-csrf-token'], csrf);
      const id = path.slice('/api/app/v1/ai/tokens/'.length);
      state.tokens = state.tokens.filter(item => item.id !== id);
      res.writeHead(204); res.end(); return;
    }
    if (path === '/api/app/v1/oauth/inspect' && req.method === 'POST') {
      assert.equal(req.headers['x-csrf-token'], csrf);
      const body = JSON.parse(raw);
      state.oauthRequests.push({ path, body });
      if (typeof state.oauthInspect === 'function') {
        const result = state.oauthInspect(body);
        if (result.error) { error(result.error, result.status || 422); return; }
        json(result); return;
      }
      if (state.oauthInspect) { json(state.oauthInspect); return; }
      error('NOT_FOUND', 404); return;
    }
    if (path === '/api/app/v1/oauth/authorize' && req.method === 'POST') {
      assert.equal(req.headers['x-csrf-token'], csrf);
      const body = JSON.parse(raw);
      state.oauthRequests.push({ path, body });
      if (typeof state.oauthAuthorize === 'function') {
        const result = state.oauthAuthorize(body);
        if (result.error) { error(result.error, result.status || 422); return; }
        json(result); return;
      }
      json({ redirect_to: 'https://chatgpt.com/connector_platform_oauth_redirect?code=test-code&state=st1&iss=http%3A%2F%2F127.0.0.1' }); return;
    }
    if (path === '/api/app/v1/ai/revisions') { json({ revisions: state.revisions, batches: state.revisionBatches || [], next_before: 0 }); return; }
    if (path === '/api/app/v1/ai/revisions/rollback') {
      const body = JSON.parse(raw);
      if (state.rollbackFail) {
        const code = state.rollbackFail; state.rollbackFail = null;
        error(code, code === 'BATCH_CHANGED' ? 409 : 422); return;
      }
      state.rollbacks = [...(state.rollbacks || []), body];
      if (body.batch_id) {
        const targets = state.revisions.filter(item => item.actor_id === body.actor_id && item.batch_id === body.batch_id && !item.rolled_back_at);
        const now = new Date().toISOString();
        for (const revision of targets) revision.rolled_back_at = now;
        for (const summary of state.revisionBatches || []) {
          if (summary.actor_id === body.actor_id && summary.batch_id === body.batch_id) summary.active = 0;
        }
        json({ rolled_back: targets.map(r => ({ id: r.id, name: r.name })), skipped_deleted: [], skipped_modified: [] }); return;
      }
      const { revision_id: id } = body;
      const revision = state.revisions.find(item => item.id === id);
      if (revision.operation === 'create') state.notes = state.notes.filter(note => note.name !== revision.name);
      else {
        const note = state.notes.find(note => note.name === revision.name);
        note.content = '回滚后的原文'; note.source_hash = 'rolled-back'; note.revision++;
      }
      revision.rolled_back_at = new Date().toISOString();
      json({ rolled_back: [{ id, name: revision.name }], skipped_deleted: [], skipped_modified: [] }); return;
    }
    if (path === '/api/app/v1/import/preview') {
      json({ preview_id: 'browser-import', notes: 1, attachments: 0, conflicts: [], warnings: [] }); return;
    }
    if (path === '/api/app/v1/import/commit') {
      await state.importGate;
      state.notes.push({ name: 'memos/imported', content: '关闭弹窗时完成导入', state: 'NORMAL',
        source_hash: 'imported', revision: 1, create_time: '2026-11-24T01:02:03Z', tags: [], attachments: [] });
      json({ created: 1, skipped: 0 }); return;
    }
    if (path === '/api/app/v1/admin/notifications') { json({ notifications: state.deliveries }); return; }
    if (path.endsWith('/retry')) {
      const id = path.split('/').at(-2);
      state.retries.push(id); state.deliveries.find(item => item.id === id).status = 'pending';
      json({ notification: state.deliveries.find(item => item.id === id) }); return;
    }
    if (path !== '/api/app/v1/settings') { error('SOURCE_NOT_FOUND', 404); return; }
    if (req.method === 'GET') {
      state.gets++;
      const reply = structuredClone(state.nextSettingsRead || state.value);
      state.nextSettingsRead = null;
      await state.hold;
      json(reply); return;
    }
    assert.equal(req.method, 'PATCH');
    assert.equal(req.headers['x-csrf-token'], csrf);
    if (state.csrf) { state.csrf = false; error('CSRF_REJECTED', 403); return; }
    const body = JSON.parse(raw);
    state.patches.push(body);
    if (state.fail) {
      const code = state.fail; state.fail = null;
      error(code, code === 'SETTINGS_CONFLICT' ? 409 : code === 'SETTINGS_BUSY' ? 503 : 422); return;
    }
    if (body.version !== state.value.version) { error('SETTINGS_CONFLICT', 409); return; }
    for (const [key, value] of Object.entries(body.settings)) {
      if (typeof value === 'object') Object.assign(state.value.settings[key], value);
      else state.value.settings[key] = value;
    }
    for (const [key, operation] of Object.entries(body.secrets)) {
      if (operation.action !== 'keep') state.value.secrets[key].configured = operation.action === 'replace';
    }
    state.value.version++;
    const reply = structuredClone(state.value);
    await state.hold;
    json(reply);
  });
  core.listen(0, '127.0.0.1'); await once(core, 'listening');
  const probe = http.createServer(); probe.listen(0, '127.0.0.1'); await once(probe, 'listening');
  const port = probe.address().port;
  await new Promise(resolve => probe.close(resolve));
  const url = `http://127.0.0.1:${port}`;
  const web = createWebServer({ coreOrigin: `http://127.0.0.1:${core.address().port}`, publicOrigin: url,
    dist: fileURLToPath(new URL('../dist/', import.meta.url)) });
  web.listen(port, '127.0.0.1'); await once(web, 'listening');
  let browser;
  t.after(async () => {
    await browser?.close();
    await Promise.all([web, core].map(server => new Promise(resolve => { server.close(resolve); server.closeAllConnections(); })));
  });
  browser = await browserType.launch({ headless: true, channel: process.env.MOERISE_PLAYWRIGHT_CHANNEL || undefined,
    ignoreDefaultArgs: showScrollbars ? ['--hide-scrollbars'] : undefined });
  const context = await browser.newContext({ locale: language, serviceWorkers: 'block', viewport: viewport || (mobile ? { width: 390, height: 844 } : { width: 1360, height: 960 }) });
  const page = await context.newPage(), errors = [];
  if (returning) await returningBrowser(page);
  page.on('pageerror', err => errors.push(err.message));
  return { page, state, url, errors };
}

export async function loginSettings(page, url, path = '/settings') {
  await page.goto(url + path);
  await page.locator('#username').fill('test'); await page.locator('#password').fill('test');
  await page.locator('#login').click();
  await page.locator('#workspace').waitFor();
}
