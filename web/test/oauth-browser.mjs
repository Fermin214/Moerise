import assert from 'node:assert/strict';
import test from 'node:test';
import { settingsFixture, loginSettings } from './settings-fixture.mjs';

test('oauth authorize flow logs in without opening workspace and preserves secondary/primary button hierarchy', async t => {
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

  await page.getByRole('heading', { name: '授权应用访问' }).waitFor();
  assert.equal(await page.locator('#app').isHidden(), true);
  assert.equal(state.notesReads.length, 0);

  // Verify default checkboxes: notes:read checked, write scopes unchecked, Allow enabled immediately.
  assert.equal(await page.locator('input[name="scopes"][value="notes:read"]').isChecked(), true);
  assert.equal(await page.locator('input[name="scopes"][value="notes:create"]').isChecked(), false);
  assert.equal(await page.getByRole('button', { name: '同意授权' }).isDisabled(), false);
  await page.getByText('应用请求').waitFor();

  // Verify Deny button uses secondary paper styling (not overwritten by login primary accent).
  const [denyBg, allowBg] = await Promise.all([
    page.getByRole('button', { name: '拒绝' }).evaluate(node => getComputedStyle(node).backgroundColor),
    page.getByRole('button', { name: '同意授权' }).evaluate(node => getComputedStyle(node).backgroundColor),
  ]);
  assert.notEqual(denyBg, allowBg);

  // Unchecking all scopes disables Allow button.
  await page.locator('input[name="scopes"][value="notes:read"]').uncheck();
  assert.equal(await page.getByRole('button', { name: '同意授权' }).isDisabled(), true);

  // Re-check notes:read + notes:create and approve.
  await page.locator('input[name="scopes"][value="notes:read"]').check();
  await page.locator('input[name="scopes"][value="notes:create"]').check();
  await page.getByRole('button', { name: '同意授权' }).click();
  await page.waitForFunction(() => location.hostname === 'chatgpt.com');
  assert.match(redirectedTo, /code=ok&decision=allow&scopes=notes:read,notes:create/);
  assert.deepEqual(errors, []);
});

test('oauth authorize isolates cached notes during slow session check and shows local error on invalid request', async t => {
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

  // Delay /session and fail /oauth/inspect with INVALID_CLIENT.
  let releaseSession;
  state.holdSession = new Promise(resolve => { releaseSession = resolve; });
  state.oauthInspect = () => ({ error: 'INVALID_CLIENT', status: 422 });

  const nav = page.goto(`${url}/oauth/authorize?response_type=code&client_id=bad`);
  await page.waitForTimeout(150);
  // Workspace must NEVER flash open while session probe is in flight!
  assert.equal(await page.locator('#app').isHidden(), true);
  assert.equal(state.notesReads.length, 0);

  releaseSession();
  await nav;
  await page.getByRole('heading', { name: '无法完成授权' }).waitFor();
  await page.getByText('应用身份信息无效或不受支持。').waitFor();
  assert.equal(await page.locator('#app').isHidden(), true);
  assert.equal(state.notesReads.length, 0);
  assert.equal(new URL(page.url()).pathname, '/oauth/authorize');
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
  await page.getByText('高级设置').click();
  await page.getByRole('button', { name: /访问令牌/ }).click();
  const dialog = page.getByRole('dialog', { name: '访问令牌' });
  await dialog.getByText('ChatGPT', { exact: true }).waitFor();
  await dialog.getByText(/OAuth · chatgpt\.com/).waitFor();
  await dialog.getByRole('button', { name: '撤销' }).click();
  const confirm = page.getByRole('dialog', { name: '撤销这条授权？' });
  await confirm.getByRole('button', { name: '撤销' }).click();
  await dialog.getByText('Codex CLI', { exact: true }).waitFor();
  assert.equal(await dialog.getByText('ChatGPT', { exact: true }).count(), 0);
  assert.deepEqual(errors, []);
});
