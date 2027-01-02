import assert from 'node:assert/strict';
import test from 'node:test';
import { settingsFixture, loginSettings } from './settings-fixture.mjs';

test('oauth authorize flow logs in without opening workspace and preserves equal button geometry & accessibility', async t => {
  const { page, state, url, errors } = await settingsFixture(t);
  state.oauthInspect = {
    client_id: 'https://chatgpt.com/oauth/client.json',
    client_name: 'ChatGPT',
    client_host: 'chatgpt.com',
    redirect_host: 'chatgpt.com',
    requested_scopes: ['notes:read', 'notes:create'],
    default_scopes: ['notes:read'],
    available_scopes: ['notes:read', 'reviews:read', 'notes:create', 'notes:organize', 'notes:edit'],
    offline_access: true,
  };
  let redirectedTo = '';
  await page.route('https://chatgpt.com/**', route => {
    redirectedTo = route.request().url();
    return route.fulfill({ status: 200, contentType: 'text/plain', body: 'ok' });
  });
  state.oauthAuthorize = body => ({
    redirect_to: `https://chatgpt.com/connector_platform_oauth_redirect?code=ok&decision=${body.decision}&scopes=${(body.scopes || []).join(',')}`,
  });

  await page.goto(`${url}/oauth/authorize?response_type=code&client_id=https%3A%2F%2Fchatgpt.com%2Foauth%2Fclient.json&state=st-1`);
  await page.locator('#username').fill('owner');
  await page.locator('#password').fill('secret');
  await page.locator('#login').click();

  const heading = page.getByRole('heading', { name: '授权应用访问', level: 2 });
  await heading.waitFor();
  assert.equal(await page.locator('#app').isHidden(), true);
  assert.equal(state.notesReads.length, 0);

  // Accessibility: region name updated to '授权应用访问' and heading received focus.
  assert.equal(await page.locator('#auth-title').textContent(), '授权应用访问');
  assert.equal(await heading.evaluate(node => document.activeElement === node), true);

  // Default checkboxes: notes:read checked, write scopes unchecked, Allow enabled immediately.
  assert.equal(await page.locator('input[name="scopes"][value="notes:read"]').isChecked(), true);
  assert.equal(await page.locator('input[name="scopes"][value="notes:create"]').isChecked(), false);
  const denyButton = page.getByRole('button', { name: '拒绝' });
  const allowButton = page.getByRole('button', { name: '同意授权' });
  assert.equal(await allowButton.isDisabled(), false);
  await page.getByText('应用请求').waitFor();

  // Verify Deny and Allow have distinct secondary/primary colors AND exact matching rendered height (38px).
  const [denyStyle, allowStyle, denyBox, allowBox] = await Promise.all([
    denyButton.evaluate(node => getComputedStyle(node).backgroundColor),
    allowButton.evaluate(node => getComputedStyle(node).backgroundColor),
    denyButton.boundingBox(),
    allowButton.boundingBox(),
  ]);
  assert.notEqual(denyStyle, allowStyle);
  assert.equal(Math.round(denyBox.height), 38);
  assert.equal(Math.round(allowBox.height), 38);

  // Unchecking all scopes disables Allow button.
  await page.locator('input[name="scopes"][value="notes:read"]').uncheck();
  assert.equal(await allowButton.isDisabled(), true);

  // Re-check notes:read + notes:create and approve.
  await page.locator('input[name="scopes"][value="notes:read"]').check();
  await page.locator('input[name="scopes"][value="notes:create"]').check();
  await allowButton.click();
  await page.waitForFunction(() => location.hostname === 'chatgpt.com');
  assert.match(redirectedTo, /code=ok&decision=allow&scopes=notes:read,notes:create/);
  assert.deepEqual(errors, []);
});

test('oauth authorize never reads IndexedDB or flashes workspace during slow session check and shows local error', async t => {
  const { page, state, url, errors } = await settingsFixture(t);
  state.notes = [{
    name: 'memos/cached-1',
    content: 'private cached note content',
    state: 'NORMAL',
    source_hash: 'h1',
    revision: 1,
    create_time: '2026-11-24T01:02:03Z',
    tags: [],
    attachments: [],
  }];
  // Log in on main app first to populate IndexedDB note cache.
  await loginSettings(page, url, '/');
  await page.getByText('private cached note content').waitFor();
  state.notesReads.length = 0;

  // Instrument IndexedDB.open and observe #app visibility across the entire /oauth/authorize lifecycle.
  await page.addInitScript(() => {
    window.__oauthAudit = { idbOpens: 0, appEverVisible: false };
    const origOpen = indexedDB.open.bind(indexedDB);
    indexedDB.open = (...args) => {
      window.__oauthAudit.idbOpens++;
      return origOpen(...args);
    };
    document.addEventListener('DOMContentLoaded', () => {
      const app = document.getElementById('app');
      if (!app) return;
      const check = () => { if (!app.hidden) window.__oauthAudit.appEverVisible = true; };
      check();
      new MutationObserver(check).observe(app, { attributes: true, attributeFilter: ['hidden'] });
    });
  });

  // Deterministically hold /session until we confirm it arrived at the server.
  let releaseSession, markArrived;
  const sessionArrived = new Promise(resolve => { markArrived = resolve; });
  state.onSessionGet = () => markArrived();
  state.holdSession = new Promise(resolve => { releaseSession = resolve; });
  state.oauthInspect = () => ({ error: 'INVALID_CLIENT', status: 422 });

  const nav = page.goto(`${url}/oauth/authorize?response_type=code&client_id=bad`);
  await sessionArrived;
  const midAudit = await page.evaluate(() => window.__oauthAudit);
  assert.equal(midAudit.idbOpens, 0);
  assert.equal(midAudit.appEverVisible, false);
  assert.equal(state.notesReads.length, 0);

  releaseSession();
  await nav;
  const errHeading = page.getByRole('heading', { name: '无法完成授权', level: 2 });
  await errHeading.waitFor();
  await page.getByRole('alert').filter({ hasText: '应用身份信息无效或不受支持。' }).waitFor();
  assert.equal(await page.locator('#auth-title').textContent(), '无法完成授权');
  assert.equal(await errHeading.evaluate(node => document.activeElement === node), true);

  const finalAudit = await page.evaluate(() => window.__oauthAudit);
  assert.equal(finalAudit.idbOpens, 0);
  assert.equal(finalAudit.appEverVisible, false);
  assert.equal(state.notesReads.length, 0);
  assert.equal(new URL(page.url()).pathname, '/oauth/authorize');
  assert.deepEqual(errors, []);
});

test('oauth authorize handles cross-tab signout, CSRF_REJECTED recovery, and BFCache pageshow cleanly', async t => {
  const { page, state, url, errors } = await settingsFixture(t);
  let inspectCount = 0;
  state.oauthInspect = () => {
    inspectCount++;
    return {
      client_id: 'https://chatgpt.com/oauth/client.json',
      client_name: 'ChatGPT',
      client_host: 'chatgpt.com',
      redirect_host: 'chatgpt.com',
      requested_scopes: ['notes:read'],
      default_scopes: ['notes:read'],
      available_scopes: ['notes:read', 'reviews:read', 'notes:create', 'notes:organize', 'notes:edit'],
      offline_access: true,
    };
  };
  let authAttempts = 0;
  state.oauthAuthorize = () => {
    authAttempts++;
    if (authAttempts === 1) return { error: 'CSRF_REJECTED', status: 403 };
    return { redirect_to: 'https://chatgpt.com/connector_platform_oauth_redirect?code=ok2' };
  };
  await page.route('https://chatgpt.com/**', route => route.fulfill({ status: 200, contentType: 'text/plain', body: 'ok' }));

  await page.goto(`${url}/oauth/authorize?response_type=code&client_id=https%3A%2F%2Fchatgpt.com%2Foauth%2Fclient.json`);
  await page.locator('#username').fill('owner');
  await page.locator('#password').fill('secret');
  await page.locator('#login').click();
  await page.getByRole('heading', { name: '授权应用访问', level: 2 }).waitFor();
  assert.equal(inspectCount, 1);

  // 1. CSRF_REJECTED refreshes session + re-inspects consent (does NOT auto-re-submit Allow).
  const reinspectAfterCsrf = page.waitForResponse(r => r.url().includes('/api/app/v1/oauth/inspect') && r.status() === 200);
  await page.getByRole('button', { name: '同意授权' }).click();
  await reinspectAfterCsrf;
  await page.getByRole('heading', { name: '授权应用访问', level: 2 }).waitFor();
  assert.equal(inspectCount, 2);
  assert.equal(authAttempts, 1);

  // 2. BFCache pageshow re-runs session + inspect cleanly.
  const reinspectAfterPageshow = page.waitForResponse(r => r.url().includes('/api/app/v1/oauth/inspect') && r.status() === 200);
  await page.evaluate(() => window.dispatchEvent(new PageTransitionEvent('pageshow', { persisted: true })));
  await reinspectAfterPageshow;
  await page.getByRole('heading', { name: '授权应用访问', level: 2 }).waitFor();
  assert.equal(inspectCount, 3);

  // 3. Cross-tab logout hides #oauth-consent and shows ONLY #login-form (never both at once).
  await page.evaluate(() => {
    localStorage.setItem('moerise.note-cache.v1.active', JSON.stringify({ epoch: 'signout-1', signedOut: true }));
    const channel = new BroadcastChannel('moerise.note-cache.v1');
    channel.postMessage('invalidate');
    channel.close();
  });
  await page.locator('#login-form').waitFor({ state: 'visible' });
  assert.equal(await page.locator('#oauth-consent').isHidden(), true);
  assert.equal(await page.locator('#auth-title').textContent(), '登录');

  // 4. Reloading /oauth/authorize while locally signed out does NOT reuse the old cookie; re-login clears signedOut.
  const sessionGetsBefore = state.sessionRequests.filter(r => r.method === 'GET').length;
  await page.reload();
  await page.locator('#login-form').waitFor({ state: 'visible' });
  assert.equal(state.sessionRequests.filter(r => r.method === 'GET').length, sessionGetsBefore);
  assert.equal(await page.locator('#oauth-consent').isHidden(), true);
  await page.locator('#username').fill('owner');
  await page.locator('#password').fill('secret');
  await page.locator('#login').click();
  await page.getByRole('heading', { name: '授权应用访问', level: 2 }).waitFor();
  assert.equal(inspectCount, 4);
  assert.deepEqual(errors, []);
});

test('settings tokens dialog shows and revokes OAuth grants alongside manual tokens', async t => {
  const { page, state, url, errors } = await settingsFixture(t);
  state.tokens = [
    {
      id: '11111111-1111-4111-8111-111111111111',
      name: 'ChatGPT',
      kind: 'oauth',
      client_host: 'chatgpt.com',
      scopes: ['notes:read', 'reviews:read'],
      created_at: '2027-01-01T10:00:00Z',
      last_used_at: '2027-01-01T12:00:00Z',
      revoked_at: null,
    },
    {
      id: '22222222-2222-4222-8222-222222222222',
      name: 'Codex CLI',
      kind: 'token',
      scopes: ['notes:read'],
      created_at: '2027-01-01T09:00:00Z',
      last_used_at: null,
      revoked_at: null,
    },
  ];
  await loginSettings(page, url);
  await page.locator('#settings-tab-ai').click();
  await page.getByRole('button', { name: /访问令牌/ }).click();
  const dialog = page.getByRole('dialog', { name: '访问令牌' });
  await dialog.getByText('ChatGPT', { exact: true }).waitFor();
  await dialog.getByText(/OAuth · chatgpt\.com/).waitFor();
  await dialog.getByRole('button', { name: '撤销' }).click();
  const confirm = page.getByRole('dialog', { name: '撤销这条授权？' });
  await confirm.getByRole('button', { name: '撤销' }).click();
  await dialog.getByText('ChatGPT', { exact: true }).waitFor({ state: 'detached' });
  await dialog.getByText('Codex CLI', { exact: true }).waitFor();
  assert.equal(await dialog.getByText('ChatGPT', { exact: true }).count(), 0);
  assert.deepEqual(errors, []);
});
