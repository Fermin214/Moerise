import assert from 'node:assert/strict';
import http from 'node:http';
import { once } from 'node:events';
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { test } from 'node:test';
import { createWebServer } from './fixture-server.mjs';

const runtime = process.env.MOERISE_PLAYWRIGHT_MODULE;
const { chromium } = runtime ? await import(pathToFileURL(runtime).href) : await import('playwright');

// Valid 1x1 PNG bytes
const pngBytes = Buffer.from(
  'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==',
  'base64',
);

test('persistent profile caches protected images in IndexedDB across cold restarts and clears on logout', { timeout: 60_000 }, async t => {
  let attachmentGets = 0;
  let delaySession = false;
  let loggedIn = false;
  const note = {
    name: 'memos/img-note',
    content: '带图随笔 #游戏',
    state: 'NORMAL',
    tags: ['游戏'],
    create_time: '2027-01-02T10:00:00Z',
    update_time: '2027-01-02T10:00:00Z',
    source_hash: 'hash-img-1',
    revision: 1,
    attachments: [{
      name: 'attachments/att-1',
      filename: 'shot.png',
      type: 'image/png',
      size: pngBytes.length,
      content_url: '/api/app/v1/notes/img-note/attachments/att-1/content',
    }],
  };
  const sessionBody = () => ({
    instance_id: 'inst-cache',
    user: { name: 'users/1', display_name: '测试' },
    username: 'owner',
    timezone: 'Asia/Hong_Kong',
    csrf_token: 'csrf-1',
    expires_at: new Date(Date.now() + 3600_000).toISOString(),
    stargazing_enabled: true,
  });

  const core = http.createServer(async (req, res) => {
    const url = new URL(req.url, 'http://127.0.0.1');
    if (url.pathname === '/api/app/v1/capabilities') {
      res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
      res.end(JSON.stringify({ login_methods: ['password'], notes: 'ready', version: '0.7.9', setup_required: false, telemetry: { schema: 1, allowed: false }, sync: { notes: true } }));
      return;
    }
    if (url.pathname === '/api/app/v1/session' && req.method === 'POST') {
      loggedIn = true;
      res.writeHead(200, {
        'Content-Type': 'application/json',
        'Cache-Control': 'no-store',
        'Set-Cookie': 'moerise_local_session=sid-1; Path=/; HttpOnly',
      });
      res.end(JSON.stringify(sessionBody()));
      return;
    }
    if (url.pathname === '/api/app/v1/session' && req.method === 'GET') {
      if (delaySession) await new Promise(r => setTimeout(r, 400));
      if (!loggedIn) {
        res.writeHead(401, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
        res.end(JSON.stringify({ error: { code: 'SESSION_UNAUTHORIZED', message: 'Unauthorized' } }));
        return;
      }
      res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
      res.end(JSON.stringify(sessionBody()));
      return;
    }
    if (url.pathname === '/api/app/v1/session' && req.method === 'DELETE') {
      loggedIn = false;
      res.writeHead(204, { 'Cache-Control': 'no-store', 'Set-Cookie': 'moerise_local_session=; Path=/; Max-Age=0' });
      res.end();
      return;
    }
    if (url.pathname === '/api/app/v1/sync/notes') {
      res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
      res.end(JSON.stringify({
        mode: 'full',
        items: [note],
        deleted: [],
        sync_generation: 'gen-1',
        has_more: false,
        next_cursor: 'cur-1',
      }));
      return;
    }
    if (url.pathname === '/api/app/v1/settings') {
      res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
      res.end(JSON.stringify({
        version: 1,
        settings: {
          timezone: 'Asia/Hong_Kong',
          review: { count: 3, min_age_hours: 72, recent_days: 7, include_archived: false },
          notifications: { enabled: false, times: ['09:00'] },
          embedding: { enabled: false, provider: 'bailian', protocol: 'dashscope', base_url: null, model: 'qwen3.7-text-embedding', dimensions: 1024, send_dimensions: false, batch_size: 20, timeout_seconds: 30, max_concurrency: 2, max_retries: 2, query_instruction: null },
          channel: { kind: 'none', app_id: null, user_open_id: null, destination: null, feishu_mode: 'websocket', qq_app_id: null, webhook_images: false, webhook_app_id: null },
          stargazing: { enabled: true },
        },
        secrets: {},
        channel_status: {},
        channel_capabilities: { text: false, images: false, record: false },
      }));
      return;
    }
    if (url.pathname === '/api/app/v1/models') {
      res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
      res.end(JSON.stringify({ embedding: { enabled: false, configured: false } }));
      return;
    }
    if (url.pathname === '/api/app/v1/notes/img-note/attachments/att-1/content') {
      attachmentGets++;
      res.writeHead(200, {
        'Content-Type': 'image/png',
        'Cache-Control': 'private, no-store',
        'Content-Security-Policy': "sandbox; default-src 'none'",
        'X-Content-Type-Options': 'nosniff',
      });
      res.end(pngBytes);
      return;
    }
    res.writeHead(200, { 'Content-Type': 'application/json', 'Cache-Control': 'no-store' });
    res.end(JSON.stringify({}));
  });
  core.listen(0, '127.0.0.1');
  await once(core, 'listening');
  const coreOrigin = `http://127.0.0.1:${core.address().port}`;
  const web = createWebServer({ coreOrigin });
  web.listen(0, '127.0.0.1');
  await once(web, 'listening');
  const serverUrl = `http://127.0.0.1:${web.address().port}`;
  t.after(() => { web.close(); core.close(); });

  const userDataDir = mkdtempSync(join(tmpdir(), 'moerise-img-cache-'));
  t.after(() => rmSync(userDataDir, { recursive: true, force: true }));
  const launchOpts = {
    channel: process.env.MOERISE_PLAYWRIGHT_CHANNEL || undefined,
    viewport: { width: 1280, height: 800 },
    locale: 'zh-CN',
  };

  // Run 1: Login, load note image once -> persists to IndexedDB despite server Cache-Control: private, no-store.
  const ctx1 = await chromium.launchPersistentContext(userDataDir, launchOpts);
  try {
    const page = ctx1.pages()[0] || await ctx1.newPage();
    await page.goto(serverUrl);
    await page.locator('#username').fill('owner');
    await page.locator('#password').fill('secret');
    await page.locator('#login').click();
    const welcome = page.getByRole('dialog', { name: '欢迎使用 Moerise' });
    await welcome.getByRole('button', { name: '进入 Moerise' }).click().catch(() => {});
    await page.locator('[data-name="memos/img-note"] img').waitFor();
    await page.waitForFunction(() => {
      const img = document.querySelector('[data-name="memos/img-note"] img');
      return img && img.complete && img.naturalWidth === 1 && img.src.startsWith('blob:');
    });
    assert.equal(attachmentGets, 1);
    // Allow noteCache (300ms) + imageCache IDB write to flush before closing process.
    await page.waitForTimeout(500);
  } finally {
    await ctx1.close();
  }

  // Run 2: Cold restart same persistent profile with delayed /session -> image renders from IDB with 0 network GETs!
  delaySession = true;
  const ctx2 = await chromium.launchPersistentContext(userDataDir, launchOpts);
  try {
    const page = ctx2.pages()[0] || await ctx2.newPage();
    await page.goto(serverUrl);
    await page.locator('[data-name="memos/img-note"] img').waitFor();
    await page.waitForFunction(() => {
      const img = document.querySelector('[data-name="memos/img-note"] img');
      return img && img.complete && img.naturalWidth === 1 && img.src.startsWith('blob:');
    });
    // Zero extra HTTP GETs for the attachment across cold restart!
    assert.equal(attachmentGets, 1);
    assert.equal(await page.locator('[data-name="memos/img-note"] img').getAttribute('data-image-loading'), null);

    // Logout clears IndexedDB image cache completely.
    await page.locator('#account-settings').click();
    await page.locator('#settings-tab-account').click();
    await page.locator('#logout').click();
    await page.locator('#login-form').waitFor({ state: 'visible' });
    const remaining = await page.evaluate(() => new Promise(resolve => {
      const req = indexedDB.open('moerise.image-cache.v1', 1);
      req.onsuccess = () => {
        const db = req.result;
        const tx = db.transaction('blobs', 'readonly');
        const count = tx.objectStore('blobs').count();
        count.onsuccess = () => { db.close(); resolve(count.result); };
        count.onerror = () => { db.close(); resolve(-1); };
      };
      req.onerror = () => resolve(-1);
    }));
    assert.equal(remaining, 0);
  } finally {
    await ctx2.close();
  }
});
