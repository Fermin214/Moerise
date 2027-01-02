import { injectDesktopChrome } from './desktop-browser-helpers.mjs';
import { boughFixture } from './bough-fixture.mjs';
import assert from 'node:assert/strict';
import { test } from 'node:test';
import webPackage from '../package.json' with { type: 'json' };
import { returningBrowser, selectPaperOption, assertPaperPopup } from './browser-helpers.mjs';
import { settingsFixture as fixture, loginSettings as login } from './settings-fixture.mjs';

const tabs = page => page.getByRole('tablist');
const tab = (page, id) => page.locator(`#settings-tab-${id}`).click();
const settingsField = (page, path) => page.locator(`[name="${path}"]:not([type="hidden"])`);
const timezoneRow = page => page.locator('#settings-timezone');
const accountRow = page => page.locator('#settings-account-names');
const disclosure = (page, panel = 'review') => page.locator(`#settings-panel-${panel} > details`);
async function expand(page, panel = 'review') {
  const details = disclosure(page, panel);
  await details.locator('summary').waitFor();
  if (await details.getAttribute('open') === null) await details.locator('summary').click();
}
async function chooseTimezone(page, zone, key = false) {
  await tab(page, 'general');
  await timezoneRow(page).click();
  const picker = page.getByRole('dialog', { name: '时区' });
  const search = picker.getByRole('searchbox');
  await search.fill(zone);
  if (key) await search.press('Enter');
  else await picker.getByRole('button', { name: zone, exact: true }).click();
}
async function edit(page, title) {
  const entry = page.locator('button.settings-entry').filter({ hasText: title });
  await entry.waitFor({ state: 'attached' });
  const panelId = await entry.evaluate(node => node.closest('[role="tabpanel"]')?.id?.replace('settings-panel-', '') || '');
  if (panelId) await tab(page, panelId);
  const summary = entry.locator('xpath=ancestor::details[not(@open)]/summary');
  if (await summary.count()) await summary.click();
  await entry.click();
}
const dialog = page => page.locator('dialog.settings-edit[open]');
const save = page => dialog(page).locator('button.save').click();
const credential = (page, label) => dialog(page).getByLabel(label, { exact: true });
const secretButton = (page, label, name = '清除') => dialog(page).locator('.paper-field')
  .filter({ has: page.getByLabel(label, { exact: true }) }).getByRole('button', { name, exact: true });
const confirmation = (page, text) => page.locator('.snackbar').getByText(text, { exact: true }).waitFor();

async function beginOfflineLogout(page) {
  await page.locator('#notes[aria-busy="false"]').waitFor({ state: 'attached' });
  await page.context().setOffline(true);
  await page.locator('#account-settings').click();
  await page.locator('#logout').click();
  await page.locator('#retry-logout').waitFor();
  assert.equal(await page.locator('#login-form').isHidden(), true);
  assert.equal(await page.locator('#app').isHidden(), true);
  await page.context().setOffline(false);
}

test('first offline settings visit offers logout and retries without restoring private content', async t => {
  const { page, state, url } = await fixture(t);
  await login(page, url, '/');
  await beginOfflineLogout(page);
  assert.equal(state.sessions.size, 1);
  await page.locator('#retry-logout').click();
  await page.locator('#login-form').waitFor();
  assert.equal(state.sessions.size, 0);
});

test('reloading after offline logout revokes the session while upstream authentication is unavailable', async t => {
  const { page, state, url } = await fixture(t);
  await login(page, url, '/');
  await beginOfflineLogout(page);
  assert.equal(state.sessions.size, 1);
  state.sessionReadUnavailable = true;
  const before = state.sessionRequests.length;
  let release;
  state.holdLogout = new Promise(resolve => { release = resolve; });
  try {
    const revoking = page.waitForRequest(request => request.method() === 'DELETE' && request.url().endsWith('/session'), { timeout: 5000 });
    await page.reload();
    await revoking;
    assert.equal(await page.locator('#app').isHidden(), true);
    assert.equal(await page.locator('#login-form').isHidden(), true);
    assert.equal(state.sessions.size, 1);
  } finally { release(); state.holdLogout = null; }
  await page.locator('#login-form').waitFor();
  assert.equal(state.sessions.size, 0);
  assert.deepEqual(state.sessionRequests.slice(before), [{ method: 'DELETE', sessionId: '1', csrf: 'csrf-settings-1' }]);
  assert.equal(await page.evaluate(() => sessionStorage.length), 0);
});

test('a tab retrying its old logout cannot revoke a new login of the same user in another tab', async t => {
  const { page, state, url } = await fixture(t);
  const newTab = await page.context().newPage();
  await returningBrowser(newTab);
  await newTab.goto(url);
  await newTab.locator('#login-form').waitFor();
  await login(page, url, '/');
  await beginOfflineLogout(page);
  await newTab.locator('#username').fill('test');
  await newTab.locator('#password').fill('test');
  await newTab.locator('#login').click();
  await newTab.locator('#workspace').waitFor();
  const before = state.sessionRequests.length;
  await page.reload();
  await page.locator('#login-form').waitFor();
  assert.equal(await page.locator('#app').isHidden(), true);
  assert.equal(await page.evaluate(() => sessionStorage.length), 0);
  assert.deepEqual(state.sessionRequests.slice(before), [{ method: 'DELETE', sessionId: '2', csrf: 'csrf-settings-1' }]);
  await newTab.reload();
  await newTab.locator('#workspace').waitFor();
  assert.equal(state.sessions.get('2'), 'csrf-settings-2');
});

test('settings request failure leaves the account and logout usable', async t => {
  const { page, state, url } = await fixture(t);
  await page.route('**/api/app/v1/settings', route => route.fulfill({ status: 500, json: { error: { code: 'HTTP_500' } } }));
  await login(page, url);
  await page.locator('#settings-page').getByRole('alert').waitFor();
  await page.locator('#settings-account').getByText('设置测试').waitFor();
  assert.equal(await accountRow(page).isDisabled(), true);
  await page.locator('#logout').click();
  await page.locator('#login-form').waitFor();
  assert.equal(state.sessions.size, 0);
});

test('settings uses frameless book rows and keeps secondary dialog controls', async t => {
  const { page, state, url } = await fixture(t);
  state.value.settings.embedding.enabled = true;
  state.index = 'ready';
  await login(page, url);
  async function assertSecondaryAction(control) {
    await control.waitFor();
    assert.deepEqual(await control.evaluate(node => {
      const { backgroundColor, color, borderTopWidth } = getComputedStyle(node);
      return [backgroundColor, color, borderTopWidth];
    }), ['rgb(252, 251, 248)', 'rgb(31, 30, 28)', '1px']);
  }
  const timezone = timezoneRow(page);
  assert.deepEqual(await tabs(page).getByRole('tab').allTextContents(), ['常规', '连接与 AI', '回顾与推送', '账号与数据']);
  assert.equal(await page.locator('#settings-panel-general > details').count(), 0);
  for (const label of ['界面', '外观', '语言', '显示折枝', '时区']) {
    await page.locator('#settings-panel-general').getByText(label, { exact: true }).waitFor();
  }
  await timezone.waitFor();
  const choiceStyles = await page.locator('#settings-language, #settings-theme, #settings-timezone .sub').evaluateAll(nodes =>
    nodes.map(node => {
      const { fontFamily, fontSize, color } = getComputedStyle(node);
      return [fontFamily, fontSize, color];
    }));
  assert.deepEqual(choiceStyles, Array(3).fill(choiceStyles[0]));
  assert.equal(choiceStyles[0][1], '13px');
  assert.equal(await page.locator('#settings-panel-general').evaluate(node => getComputedStyle(node).borderTopWidth), '0px');
  await tab(page, 'ai');
  for (const label of ['AI 与外部访问', '访问令牌', 'AI 修改记录', '语义搜索', '向量模型']) {
    await page.locator('#settings-panel-ai').getByText(label, { exact: true }).waitFor();
  }
  const model = page.locator('#settings-embedding-status');
  assert.equal(await model.innerText(), 'qwen3.7-text-embedding');
  assert.equal(await model.evaluate(node => node.scrollWidth === node.clientWidth &&
    getComputedStyle(node).whiteSpace === 'nowrap'), true);
  await tab(page, 'account');
  for (const label of ['账号与连接', '显示名称', '修改密码', '数据', '回收站', '导入与导出', '立即同步', '隐私']) {
    await page.locator('#settings-panel-account').getByText(label, { exact: true }).waitFor();
  }
  assert.equal(await page.getByRole('button', { name: '手机连接指引' }).count(), 0);
  for (const control of [page.locator('#settings-account #logout'), page.getByRole('button', { name: '立即同步' })]) {
    assert.equal(await control.evaluate(node => getComputedStyle(node).backgroundColor), 'rgba(0, 0, 0, 0)');
  }
  const logout = page.locator('#settings-account #logout');
  assert.equal(await logout.evaluate(node => node.parentElement.querySelector('#settings-account-names > span').textContent === '显示名称' &&
    node.getBoundingClientRect().right - parseFloat(getComputedStyle(node).paddingRight) === node.parentElement.getBoundingClientRect().right), true);
  await edit(page, '向量模型');
  await assertSecondaryAction(dialog(page).getByRole('button', { name: '关闭' }));
  const input = dialog(page).getByLabel('模型名称');
  await input.focus();
  assert.deepEqual(await input.evaluate(node => {
    const style = getComputedStyle(node);
    return [style.borderTopWidth, style.borderBottomWidth, style.boxShadow !== 'none', style.outlineStyle];
  }), ['0px', '1px', true, 'none']);
  const apiKey = dialog(page).getByLabel('Embedding API Key', { exact: true });
  const showKey = dialog(page).getByRole('button', { name: '显示密码' });
  assert.equal(await showKey.count(), 0);
  await apiKey.fill('new-key');
  await showKey.click();
  assert.equal(await apiKey.getAttribute('type'), 'text');
  await apiKey.fill('');
  assert.equal(await showKey.count(), 0);
  await dialog(page).getByRole('button', { name: '关闭' }).click();
  await tab(page, 'general');
  await page.getByLabel('显示折枝', { exact: true }).waitFor();
  assert.equal(await page.locator('#settings-rebuild-map').count(), 0);
});

test('desktop account can change names and set its first access password without signing out', async t => {
  const { page, state, url } = await fixture(t);
  const settingsRead = Promise.withResolvers(), passwordReply = Promise.withResolvers(), passwordWrite = Promise.withResolvers();
  state.hold = settingsRead.promise;
  t.after(() => { settingsRead.resolve(); passwordReply.resolve(); });
  const local = { user: { name: 'users/1', display_name: '原名' }, username: 'owner',
    csrf_token: ['csrf-settings', '1'].join('-'), timezone: 'Asia/Hong_Kong', desktop_local: true, password_configured: false };
  await page.addInitScript(() => {
    window.addEventListener('moerisesync', () => { window.initialSyncCompleted = true; }, { once: true });
    const json = Response.prototype.json;
    Response.prototype.json = async function () {
      const data = await json.call(this);
      if (this.status === 401 && new URL(this.url).pathname.endsWith('/sync/notes')) {
        setTimeout(() => { window.oldSyncRejectionRead = true; });
      }
      return data;
    };
  });
  await page.route('**/api/app/v1/session', async route => {
    if (route.request().method() !== 'POST') return route.continue();
    const response = await route.fetch();
    await route.fulfill({ response, json: local });
  });
  await page.route('**/api/app/v1/account', route => {
    assert.equal(route.request().method(), 'PATCH');
    if (local.user.display_name === '原名') {
      assert.deepEqual(route.request().postDataJSON(), { display_name: '纸上笔记' });
      local.user.display_name = '纸上笔记';
    } else {
      assert.deepEqual(route.request().postDataJSON(), { username: 'new-owner' });
      local.username = 'new-owner';
    }
    return route.fulfill({ json: local });
  });
  await page.route('**/api/app/v1/account/password', async route => {
    assert.deepEqual(route.request().postDataJSON(), { new_password: 'first passphrase' });
    assert.equal(route.request().headers()['x-csrf-token'], local.csrf_token);
    state.sessions.delete('1');
    local.password_configured = true; local.csrf_token = 'renewed-token';
    state.sessions.set('2', local.csrf_token);
    passwordWrite.resolve();
    await passwordReply.promise;
    return route.fulfill({ headers: { 'Set-Cookie': 'settings-session=2; HttpOnly; SameSite=Lax; Path=/' }, json: local });
  });
  await login(page, url);
  assert.equal(await page.locator('#logout').isHidden(), true);
  const account = accountRow(page);
  await account.waitFor();
  assert.equal(await account.isDisabled(), true);
  await account.evaluate(button => button.click());
  assert.equal(await dialog(page).count(), 0);
  settingsRead.resolve(); state.hold = null;
  await tab(page, 'account');
  await account.click();
  const displayName = dialog(page).getByLabel('显示名称', { exact: true });
  const signInName = dialog(page).getByLabel('登录名', { exact: true });
  assert.equal(await displayName.evaluate(input => input === document.activeElement), true);
  assert.equal(await signInName.isVisible(), false);
  await displayName.fill('纸上笔记');
  await save(page);
  await account.getByText('纸上笔记').waitFor();
  assert.equal(await page.locator('#account-name').innerText(), '纸上笔记');
  await account.click();
  await dialog(page).locator('summary').click();
  assert.equal(await signInName.inputValue(), 'owner');
  await signInName.fill('new-owner');
  await save(page);
  await dialog(page).waitFor({ state: 'hidden' });
  assert.equal(await account.locator('.sub').innerText(), '纸上笔记');
  await page.context().grantPermissions(['clipboard-read', 'clipboard-write'], { origin: url });
  await edit(page, '手机连接指引');
  const guide = page.getByRole('dialog', { name: '手机连接指引' });
  await guide.waitFor();
  assert.equal(await guide.locator('ol li').count(), 3);
  assert.match(await guide.getByRole('link', { name: '完整连接说明' }).getAttribute('href'), /\/blob\/main\/docs\/WINDOWS.md#/);
  await guide.getByRole('button', { name: '复制登录名' }).click();
  assert.equal(await page.evaluate(() => navigator.clipboard.readText()), 'new-owner');
  await guide.getByRole('button', { name: '复制本机服务地址' }).click();
  assert.equal(await page.evaluate(() => navigator.clipboard.readText()), new URL(url).origin);
  await guide.getByText('未设置', { exact: true }).waitFor();
  await guide.getByRole('button', { name: '设置访问密码' }).click();
  assert.equal(await guide.count(), 0);
  assert.equal(await dialog(page).getByLabel('当前密码', { exact: true }).count(), 0);
  await dialog(page).getByLabel('新密码', { exact: true }).fill('first passphrase');
  await page.waitForFunction(() => window.initialSyncCompleted);
  await save(page);
  await passwordWrite.promise;
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await page.waitForFunction(() => window.oldSyncRejectionRead);
  assert.equal(await page.locator('#auth').isHidden(), true);
  const renewedSync = page.waitForResponse(response => response.url().includes('/sync/notes?') && response.ok());
  passwordReply.resolve();
  assert.equal((await renewedSync).request().headers()['x-csrf-token'], 'renewed-token');
  await dialog(page).waitFor({ state: 'hidden' });
  await edit(page, '手机连接指引');
  await guide.getByText('已设置', { exact: true }).waitFor();
  assert.equal(await guide.getByRole('button', { name: '设置访问密码' }).count(), 0);
  await guide.getByRole('button', { name: '关闭' }).click();
  await edit(page, '修改密码');
  assert.equal(await dialog(page).getByLabel('当前密码', { exact: true }).isVisible(), true);
  assert.equal(await page.locator('#auth').isHidden(), true);
});

test('the desktop leave check protects queued settings after returning to the timeline', async t => {
  const { page, state, url } = await fixture(t);
  const gate = Promise.withResolvers();
  t.after(() => gate.resolve());
  await login(page, url);
  await tabs(page).waitFor();
  state.hold = gate.promise;
  const first = page.waitForRequest(request => request.method() === 'PATCH' && request.url().endsWith('/settings'));
  await settingsField(page, 'stargazing.enabled').uncheck();
  await first;
  await chooseTimezone(page, 'UTC');
  await page.locator('nav a[href="/"]').click();
  await page.locator('#settings-page').waitFor({ state: 'detached' });
  assert.equal(state.patches.length, 1);
  assert.equal(await page.evaluate(() => window.__moeriseHasUnsavedChanges()), true);
  gate.resolve(); state.hold = null;
  await page.waitForFunction(() => window.__moeriseHasUnsavedChanges() === false);
  assert.deepEqual(state.patches.map(patch => patch.settings), [{ stargazing: { enabled: false } }, { timezone: 'UTC' }]);
});

test('settings editors separate fields with space and retain a single control underline', async t => {
  const { page, url, state } = await fixture(t);
  state.value.secrets.bot_token.configured = true;
  await login(page, url);
  await tab(page, 'review');
  const rule = page.locator('#settings-panel-review .settings-entry').first();
  assert.equal(await rule.evaluate(node => getComputedStyle(node).borderBottomWidth), '1px');
  for (const title of ['每日回顾', 'QQ 私聊', 'Telegram', '飞书应用机器人', '飞书群 Webhook', '推送时段', '向量模型']) {
    if (title === '向量模型') await tab(page, 'general');
    await edit(page, title);
    const form = dialog(page).locator('.settings-edit-form');
    await form.waitFor();
    const fields = await form.locator('.paper-field:visible').evaluateAll(nodes => nodes.map(node => {
      const [label, control] = node.children;
      const labelStyle = getComputedStyle(label), controlStyle = getComputedStyle(control);
      const bounds = node.getBoundingClientRect(), controlBounds = control.getBoundingClientRect();
      return { height: bounds.height, top: bounds.top, bottom: bounds.bottom,
        innerGap: controlBounds.top - label.getBoundingClientRect().bottom + parseFloat(labelStyle.paddingBottom),
        endPadding: parseFloat(controlStyle.paddingBottom), labelSize: parseFloat(labelStyle.fontSize),
        inputSize: parseFloat(controlStyle.fontSize), border: getComputedStyle(node).borderBottomWidth };
    }));
    assert.ok(fields.length > 0, title);
    for (const field of fields) {
      assert.equal(field.border, '0px', title);
      assert.ok(field.height >= 44 && field.innerGap >= 4 && field.innerGap <= 6, title);
      assert.ok(field.labelSize < field.inputSize && field.endPadding <= 4, title);
    }
    for (let index = 1; index < fields.length; index++) {
      const gap = fields[index].top - fields[index - 1].bottom;
      assert.ok(gap >= 20 && gap > fields[index].innerGap, title);
    }
    const control = form.locator('input:not([type=checkbox],[type=hidden]), .paper-picker').filter({ visible: true }).first();
    assert.deepEqual(await control.evaluate(node => {
      const style = getComputedStyle(node);
      return [style.borderTopWidth, style.borderBottomWidth];
    }), ['0px', '1px'], title);
    await dialog(page).getByRole('button', { name: '关闭' }).click();
  }
});

test('appearance changes immediately, persists locally and follows the system when reset', async t => {
  const { page, state, url } = await fixture(t, { language: 'en' });
  await page.emulateMedia({ colorScheme: 'light' });
  await login(page, url);
  const select = page.locator('#settings-theme');
  await select.waitFor();
  assert.equal(await page.getByLabel('Appearance', { exact: true }).getAttribute('id'), 'settings-theme');
  assert.equal(await select.evaluate(node => node.value), 'auto');
  await selectPaperOption(select, 'dark');
  const palette = await page.evaluate(() => {
    const root = getComputedStyle(document.documentElement);
    const color = selector => getComputedStyle(document.querySelector(selector)).backgroundColor;
    return [root.colorScheme, root.backgroundColor, color('.settings-card'), color('.settings-tabs'),
      root.getPropertyValue('--sheet-surface').trim(), getComputedStyle(document.getElementById('view-title')).fontWeight];
  });
  assert.deepEqual(palette, ['dark', 'rgb(22, 22, 20)', 'rgba(0, 0, 0, 0)', 'rgba(0, 0, 0, 0)', '#262521', '500']);
  assert.equal(await page.evaluate(() => localStorage.getItem('moerise-theme')), 'dark');
  await page.reload();
  await select.waitFor();
  assert.equal(await select.evaluate(node => node.value), 'dark');
  await selectPaperOption(select, 'light');
  await page.emulateMedia({ colorScheme: 'dark' });
  assert.equal(await page.locator('html').getAttribute('data-theme'), 'light');
  await selectPaperOption(select, 'auto');
  assert.equal(await page.locator('html').getAttribute('data-theme'), 'dark');
  await page.emulateMedia({ colorScheme: 'light' });
  await page.waitForFunction(() => document.documentElement.dataset.theme === 'light');
  assert.equal(await page.evaluate(() => localStorage.getItem('moerise-theme')), null);
  assert.equal(state.patches.length, 0);
});

test('an incomplete successful settings response keeps logout and settings recovery usable', async t => {
  const { page, state, url, errors } = await fixture(t);
  const incomplete = structuredClone(state.value);
  delete incomplete.settings.stargazing;
  state.nextSettingsRead = incomplete;
  await login(page, url);
  await page.getByRole('alert').filter({ hasText: '服务返回的设置不完整' }).waitFor({ timeout: 5000 });
  await page.locator('#settings-account').getByText('设置测试').waitFor();
  assert.equal(await page.locator('#logout').isVisible(), true);
  await page.getByRole('button', { name: '重新加载设置' }).click();
  await tab(page, 'account');
  await page.locator('#settings-panel-account #logout').click();
  await page.locator('#login-form').waitFor();
  assert.equal(state.sessions.size, 0);
  assert.deepEqual(errors, []);
});

for (const language of ['zh-CN', 'en-US']) for (const mobile of [false, true]) {
  test(`stargazing is atomic and independent of embeddings (${language}, ${mobile ? 'mobile' : 'desktop'})`, async t => {
    const { page, state, url, errors } = await fixture(t, { language, mobile });
    await login(page, url);
    await tab(page, 'general');
    const saved = language === 'zh-CN' ? '设置已保存。' : 'Settings saved.';
    const link = page.locator('nav a[href="/map"]');
    const embedding = structuredClone(state.value.settings.embedding);
    await settingsField(page, 'stargazing.enabled').uncheck();
    await confirmation(page, saved);
    assert.equal(await link.evaluate(node => node.hidden), true);
    assert.deepEqual(state.patches[0], { version: 1, settings: { stargazing: { enabled: false } }, secrets: {} });
    assert.equal(await page.locator('#settings-rebuild-map').isVisible(), false);
    const mapReads = state.mapReads;
    await page.goto(`${url}/map`);
    await page.locator('#capability').filter({ hasText: language === 'zh-CN' ? '折枝已关闭。' : 'Bough is disabled.' }).waitFor();
    assert.equal(state.mapReads, mapReads);
    await page.goto(`${url}/settings`); await tab(page, 'general');
    await settingsField(page, 'stargazing.enabled').check();
    await confirmation(page, saved);
    assert.equal(await link.evaluate(node => node.hidden), false);
    assert.deepEqual(state.value.settings.embedding, embedding);
    assert.equal(state.patches[1].version, 2);
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth));
    assert.deepEqual(errors, []);
  });
}

test('atomic saves advance versions, restore CSRF and keep daily settings in their own commits', async t => {
  const { page, state, url } = await fixture(t);
  state.account.username = 'owner';
  await login(page, url);
  await tab(page, 'account');
  const displayName = accountRow(page);
  await displayName.getByText('设置测试', { exact: true }).waitFor();
  state.account.user.display_name = '纸上设置';
  state.account.username = 'renamed-owner';
  state.csrf = true;
  await chooseTimezone(page, 'UTC');
  await confirmation(page, '设置已保存。');
  assert.equal(await page.locator('#account-name').textContent(), '纸上设置');
  await tab(page, 'account');
  assert.equal(await displayName.locator('.sub').textContent(), '纸上设置');
  await displayName.click();
  assert.equal(await dialog(page).getByLabel('登录名', { exact: true }).inputValue(), 'renamed-owner');
  await dialog(page).getByRole('button', { name: '关闭', exact: true }).click();
  assert.equal(await dialog(page).count(), 0);
  await tab(page, 'review');
  assert.equal(await settingsField(page, 'notifications.enabled').isEnabled(), true);
  state.value.secrets.bot_token.configured = true;
  await edit(page, '每日回顾');
  await settingsField(page, 'review.count').fill('5');
  await settingsField(page, 'review.include_archived').check();
  await save(page); await dialog(page).waitFor({ state: 'hidden' });
  await page.getByRole('combobox', { name: '定时回顾发往' }).waitFor();
  await edit(page, '推送时段');
  await page.getByRole('button', { name: '添加时段' }).click();
  await page.getByLabel('推送时段 2').fill('18:00');
  await save(page); await dialog(page).waitFor({ state: 'hidden' });
  assert.deepEqual(state.patches.map(({ version, settings }) => [version, settings]), [
    [1, { timezone: 'UTC' }], [2, { review: { count: 5, include_archived: true } }],
    [3, { notifications: { times: ['09:00', '18:00'] } }],
  ]);
  await tab(page, 'general');
  let release;
  state.hold = new Promise(resolve => { release = resolve; });
  const submitting = page.waitForRequest(request => request.method() === 'PATCH' && request.url().endsWith('/settings'));
  await settingsField(page, 'stargazing.enabled').uncheck();
  await settingsField(page, 'stargazing.enabled').check();
  await submitting;
  const next = page.waitForResponse(response => response.url().endsWith('/settings') &&
    response.request().method() === 'PATCH' && response.request().postDataJSON().version === 5);
  release(); state.hold = null;
  await next;
  await confirmation(page, '设置已保存。');
  assert.deepEqual(state.patches.slice(-2).map(({ version, settings }) => [version, settings.stargazing.enabled]), [[4, false], [5, true]]);
});

test('disabled embeddings skip settings polling after session preheat and tab changes', async t => {
  const { page, state, url } = await fixture(t);
  await page.clock.install();
  await login(page, url);
  await tab(page, 'ai');
  await page.locator('#settings-embedding-status').getByText('已关闭').waitFor();
  await tab(page, 'account'); await tab(page, 'ai');
  await page.clock.fastForward(10_001);
  assert.equal(state.modelReads, 1);
  assert.equal(await page.locator('#settings-index-status').isVisible(), false);
  assert.equal(await page.locator('#settings-panel-ai progress').isVisible(), false);
  const recheck = page.waitForResponse('**/api/app/v1/models');
  await page.locator('nav a[href="/walk"]').click();
  await page.getByText('请在设置中启用 Embedding，再开始漫步。').waitFor();
  await recheck;
  assert.equal(state.modelReads, 2);
  await page.getByRole('link', { name: '打开设置' }).click();
  await edit(page, '向量模型');
  await settingsField(page, 'embedding.enabled').check();
  await credential(page, 'Embedding API Key').fill('walk-key');
  state.index = 'ready';
  await save(page); await dialog(page).waitFor({ state: 'hidden' });
  await page.locator('nav a[href="/walk"]').click();
  await page.getByText('没有可漫步的笔记。').waitFor();
});

test('index status stays silent until needed and stops reading after recovery', async t => {
  const { page, state, url } = await fixture(t);
  state.value.settings.embedding.enabled = true;
  state.index = 'ready';
  const gate = Promise.withResolvers();
  state.holdModels = gate.promise;
  t.after(() => gate.resolve());
  await page.clock.install();
  await login(page, url);
  await tab(page, 'ai');
  const status = page.locator('#settings-index-status');
  const progress = page.locator('#settings-panel-ai progress');
  assert.equal(await status.isVisible(), false);
  assert.equal(await progress.isVisible(), false);
  const initial = page.waitForResponse('**/api/app/v1/models');
  gate.resolve();
  await (await initial).finished();
  await page.clock.fastForward(10_001);
  await tab(page, 'account'); await tab(page, 'ai');
  await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
  const readyReads = state.modelReads;
  await page.clock.fastForward(10_001);
  assert.equal(state.modelReads, readyReads);
  assert.equal(await status.isVisible(), false);
  assert.equal(await progress.isVisible(), false);

  const reopenSettings = async () => { await page.reload(); await tab(page, 'ai'); };
  state.index = 'waiting';
  await reopenSettings();
  await status.filter({ hasText: '等待同步或构建' }).waitFor();
  assert.equal(await progress.isVisible(), false);

  state.index = 'building';
  await page.clock.fastForward(5000);
  await status.filter({ hasText: '构建中，4/12 个片段' }).waitFor();
  assert.equal(await progress.isVisible(), true);
  assert.equal(await progress.getAttribute('value'), '4');

  state.index = 'unavailable';
  await page.clock.fastForward(5000);
  await status.filter({ hasText: '构建失败' }).waitFor();
  assert.equal(await progress.isVisible(), true);
  const unavailableReads = state.modelReads;
  await page.clock.fastForward(15_001);
  assert.equal(state.modelReads, unavailableReads);

  state.modelError = 'SOURCE_UNAVAILABLE';
  const failed = page.waitForResponse(response => response.url().endsWith('/models') && response.status() === 503);
  await reopenSettings();
  await (await failed).finished();
  await status.waitFor();
  assert.equal(await status.isVisible(), true);
  assert.doesNotMatch(await status.textContent(), /构建失败/);

  state.modelError = null;
  state.index = 'ready';
  await reopenSettings();
  await status.waitFor({ state: 'hidden' });
  assert.equal(await status.textContent(), '');
  assert.equal(await progress.isVisible(), false);
  const recoveredReads = state.modelReads;
  await page.clock.fastForward(10_001);
  assert.equal(state.modelReads, recoveredReads);

  state.index = 'building';
  await reopenSettings();
  await status.filter({ hasText: '构建中' }).waitFor();
  const inFlight = Promise.withResolvers();
  state.holdModels = inFlight.promise;
  t.after(() => inFlight.resolve());
  const polling = page.waitForRequest('**/api/app/v1/models');
  const cancelled = page.waitForEvent('requestfailed', request => request.url().endsWith('/models'));
  await page.clock.fastForward(5000);
  await polling;
  await edit(page, '向量模型');
  state.checkFail = 'SETTINGS_CONFLICT';
  await dialog(page).getByRole('button', { name: '检查 Embedding 连接' }).click();
  await dialog(page).getByText('设置已在其他页面更新。重新加载后再编辑。', { exact: true }).waitFor();
  await cancelled;
  inFlight.resolve();
  assert.equal(await status.isVisible(), false);
  assert.equal(await progress.isVisible(), false);
  const conflictedReads = state.modelReads;
  await page.clock.fastForward(5000);
  assert.equal(state.modelReads, conflictedReads);
});

test('reopening settings reads index failures at the same settings version', async t => {
  const { page, state, url } = await fixture(t);
  const version = state.value.version;
  state.value.settings.embedding.enabled = true;
  state.index = 'waiting';
  await page.clock.install();
  await login(page, url);
  await tab(page, 'ai');
  const status = page.locator('#settings-index-status');
  await status.filter({ hasText: '等待同步或构建' }).waitFor();
  state.index = 'ready';
  await page.clock.fastForward(5000);
  await status.waitFor({ state: 'hidden' });

  await page.locator('nav a[href="/"]').click();
  await page.locator('#settings-page').waitFor({ state: 'detached' });
  state.index = 'unavailable';
  await page.locator('#account-settings').click();
  const reentry = page.waitForResponse('**/api/app/v1/models');
  await tab(page, 'ai');
  const models = await (await reentry).json();
  assert.equal(models.version, version);
  assert.equal(models.index_status, 'unavailable');
  await status.filter({ hasText: '构建失败' }).waitFor();
  assert.equal(await page.locator('#settings-panel-ai progress').isVisible(), true);
});

test('embedding tests a frozen candidate, preserves an edited draft and disables with a cleared key', async t => {
  const { page, state, url, errors } = await fixture(t, { mobile: true });
  await login(page, url); await edit(page, '向量模型');
  await settingsField(page, 'embedding.enabled').check();
  await selectPaperOption(settingsField(page, 'embedding.protocol'), 'openai-compatible');
  await settingsField(page, 'embedding.base_url').fill('https://embedding.example/v1');
  await settingsField(page, 'embedding.model').fill('fixture-embedding');
  await credential(page, 'Embedding API Key').fill('candidate-key');
  let release;
  state.holdCheck = new Promise(resolve => { release = resolve; });
  const checked = page.waitForResponse('**/models/embedding/check');
  await save(page);
  await settingsField(page, 'embedding.model').fill('replacement-model');
  release(); state.holdCheck = null;
  await checked;
  await dialog(page).locator('button.save:enabled').waitFor();
  assert.equal(state.patches.length, 0);
  assert.equal(state.checks[0].settings.embedding.model, 'fixture-embedding');
  assert.equal(await credential(page, 'Embedding API Key').inputValue(), 'candidate-key');
  state.checkFail = 'EMBEDDING_REJECTED';
  await save(page);
  await dialog(page).getByRole('alert').waitFor();
  assert.equal(await dialog(page).locator('details').getAttribute('open'), '');
  assert.equal(state.patches.length, 0);
  state.checkFail = null;
  state.index = 'waiting';
  await save(page); await dialog(page).waitFor({ state: 'hidden' });
  await page.locator('#settings-index-status').filter({ hasText: '等待同步或构建' }).waitFor();
  const { path, ...candidate } = state.checks.at(-1);
  assert.match(path, /embedding\/check$/);
  assert.deepEqual(state.patches[0], candidate);
  assert.equal(candidate.settings.embedding.model, 'replacement-model');
  assert.equal(await page.locator('#settings-rebuild-map').count(), 0);
  await edit(page, '向量模型');
  await secretButton(page, 'Embedding API Key').click();
  const total = state.checks.length;
  await save(page); await dialog(page).waitFor({ state: 'hidden' });
  assert.equal(await page.locator('#settings-index-status').isVisible(), false);
  assert.equal(state.checks.length, total);
  assert.deepEqual(state.patches.at(-1), { version: 2, settings: { embedding: { enabled: false } },
    secrets: { embedding_api_key: { action: 'clear' } } });
  assert.deepEqual(errors, []);
});

test('settings use private credential fields and report connection checks where they run', async t => {
  const { page, state, url } = await fixture(t, { mobile: true });
  Object.assign(state.value.settings.embedding, { enabled: true, base_url: 'https://embedding.example/v1' });
  state.value.secrets.embedding_api_key.configured = state.value.secrets.webhook_app_secret.configured = true;
  await login(page, url); await edit(page, '向量模型');
  const editor = dialog(page), key = credential(page, 'Embedding API Key');
  const check = editor.getByRole('button', { name: '检查 Embedding 连接' });
  const feedback = editor.locator('.settings-connection-check').getByRole('status');
  const summary = editor.locator('summary');
  assert.equal(await key.getAttribute('type'), 'password');
  assert.equal(await key.getAttribute('placeholder'), '已保存，留空保持不变');
  assert.equal(await key.inputValue(), '');
  assert.equal(await check.evaluate(button => {
    const dialog = button.closest('dialog');
    const range = document.createRange(); range.selectNodeContents(button);
    const start = range.getBoundingClientRect().left;
    return start === dialog.querySelector('label[for="settings-embedding-base_url"]').getBoundingClientRect().left &&
      start === dialog.querySelector('summary').getBoundingClientRect().left;
  }), true);
  assert.equal(await summary.locator('svg').evaluate(svg => getComputedStyle(svg).transform), 'none');
  await summary.press('Enter');
  assert.equal(await editor.locator('details').getAttribute('open'), '');
  assert.notEqual(await summary.locator('svg').evaluate(svg => getComputedStyle(svg).transform), 'none');
  await summary.press('Enter');
  await check.click();
  await feedback.getByText('连接正常（17 ms）').waitFor();
  assert.equal(await page.locator('.snackbar').filter({ hasText: '连接正常' }).count(), 0);
  state.checkFail = 'EMBEDDING_AUTH';
  await check.click();
  await feedback.getByText(/密钥被拒绝/).waitFor();
  assert.equal(state.patches.length, 0);
  await key.fill('••••');
  await check.waitFor({ state: 'hidden' });
  await save(page);
  await editor.getByRole('alert').getByText('请直接粘贴完整的 Embedding API Key。').waitFor();
  assert.equal(state.checks.length, 2);
  await key.fill('');
  await check.waitFor();
  assert.equal(await feedback.textContent(), '');
  await secretButton(page, 'Embedding API Key').click();
  assert.equal(await key.isDisabled(), true);
  assert.equal(await key.getAttribute('placeholder'), '保存后将清除');
  await secretButton(page, 'Embedding API Key', '恢复').click();
  assert.equal(await key.isEnabled(), true);
  await check.waitFor();
  await editor.getByRole('button', { name: '关闭' }).click();

  await tab(page, 'review'); await edit(page, '飞书群 Webhook');
  const webhook = credential(page, 'Webhook URL'), appSecret = credential(page, 'Webhook App Secret');
  assert.equal(await webhook.getAttribute('placeholder'), '输入 Webhook URL');
  assert.equal(await secretButton(page, 'Webhook URL').isVisible(), false);
  assert.equal(await appSecret.isDisabled(), true);
  assert.equal(await credential(page, 'Webhook App ID').isVisible(), false);
  const images = settingsField(page, 'channel.webhook_images');
  await images.check(); await appSecret.fill('discard-this-draft'); await images.uncheck();
  assert.equal(await appSecret.isDisabled(), true);
  assert.equal(await appSecret.inputValue(), '');
  await secretButton(page, 'Webhook App Secret').click();
  await secretButton(page, 'Webhook App Secret', '恢复').click();
  assert.equal(await appSecret.isDisabled(), true);
  await secretButton(page, 'Webhook App Secret').click();
  await save(page); await editor.waitFor({ state: 'hidden' });
  assert.deepEqual(state.patches.at(-1).secrets, { webhook_app_secret: { action: 'clear' } });
});

test('Embedding connection results belong to the saved settings version', async t => {
  const { page, state, url } = await fixture(t);
  Object.assign(state.value.settings.embedding, { enabled: true, base_url: 'https://embedding.example/v1' });
  state.index = 'waiting';
  await login(page, url);
  await tab(page, 'ai');
  await page.locator('#settings-index-status').filter({ hasText: '等待同步或构建' }).waitFor();
  await edit(page, '向量模型');
  const editor = dialog(page);
  const target = '/models/embedding/check';
  const check = editor.getByRole('button', { name: '检查 Embedding 连接' });
  const feedback = editor.locator('.settings-connection-check').getByRole('status');
  const reload = editor.getByRole('button', { name: '重新加载设置' });
  async function reloadUpdatedSettings() {
    state.value.settings.embedding.model = `model-${++state.value.version}`;
    await page.evaluate(() => document.dispatchEvent(new Event('visibilitychange')));
    await reload.click();
    await reload.waitFor({ state: 'hidden' });
    assert.equal(await settingsField(page, 'embedding.model').inputValue(), state.value.settings.embedding.model);
    assert.equal(await feedback.textContent(), '');
    assert.equal(await check.isEnabled(), true);
  }
  await check.click();
  await feedback.getByText('连接正常（17 ms）').waitFor();
  await reloadUpdatedSettings();

  for (const code of [null, 'EMBEDDING_AUTH']) {
    const { promise: hold, resolve: release } = Promise.withResolvers();
    const { promise: arrived, resolve: captured, reject: captureFailed } = Promise.withResolvers();
    state.checkFail = code;
    await page.route(`**${target}`, async route => {
      try {
        const response = await route.fetch();
        captured();
        await hold;
        await route.fulfill({ response });
      } catch (error) { captureFailed(error); }
    }, { times: 1 });
    const completed = page.waitForResponse(response => response.url().endsWith(target));
    try {
      await check.click();
      await arrived;
      await reloadUpdatedSettings();
    } finally { release(); }
    assert.equal((await completed).status(), code ? 503 : 200);
    await page.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
    assert.equal(await feedback.textContent(), '');
    assert.equal(await check.isEnabled(), true);
  }
  state.checkFail = null;
  await check.click();
  await feedback.getByText('连接正常（17 ms）').waitFor();
  assert.deepEqual(state.checks.map(request => request.version), [1, 2, 3, 4]);
});

test('settings conflicts preserve secrets across reload and require confirmation to discard the dialog', async t => {
  const { page, state, url } = await fixture(t);
  await login(page, url); await tab(page, 'review'); await edit(page, 'QQ 私聊');
  await settingsField(page, 'channel.qq_app_id').fill('12345');
  await credential(page, 'QQ AppSecret').fill('uncommitted-credential');
  state.fail = 'SETTINGS_CONFLICT';
  await save(page); await dialog(page).getByRole('alert').waitFor();
  assert.equal(await dialog(page).locator('button.save').isDisabled(), true);
  assert.equal(await credential(page, 'QQ AppSecret').inputValue(), 'uncommitted-credential');
  await dialog(page).getByRole('button', { name: '重新加载设置' }).click();
  assert.equal(await settingsField(page, 'channel.qq_app_id').inputValue(), '12345');
  await page.keyboard.press('Escape');
  const discard = page.getByRole('dialog', { name: '放弃未保存的修改？' });
  await discard.getByRole('button', { name: '继续编辑' }).click();
  assert.equal(await credential(page, 'QQ AppSecret').inputValue(), 'uncommitted-credential');
  await dialog(page).getByRole('button', { name: '关闭' }).click();
  await discard.getByRole('button', { name: '放弃修改' }).click();
  await dialog(page).waitFor({ state: 'hidden' });
  assert.equal(await page.getByLabel('QQ AppSecret', { exact: true }).count(), 0);
  assert.doesNotMatch(await page.evaluate(() => JSON.stringify(localStorage)), /uncommitted-credential/);
});

test('review delivery guides unconfigured, single-channel and multiple-channel accounts', async t => {
  const { page, state, url } = await fixture(t);
  await login(page, url); await tab(page, 'review');
  const details = disclosure(page, 'review');
  const enabled = settingsField(page, 'notifications.enabled'), destination = settingsField(page, 'channel.kind');
  const history = page.getByText('最近发送记录', { exact: true });
  assert.equal(await details.getAttribute('open'), null);
  await enabled.click();
  await page.getByText('请先配置任一消息渠道').waitFor();
  await details.getByText('Telegram').waitFor();
  assert.equal(await enabled.isChecked(), false);
  assert.equal(await destination.isVisible(), false);
  assert.equal(await history.isVisible(), false);
  assert.deepEqual(state.patches, []);

  state.value.secrets.bot_token.configured = true;
  await page.reload(); await tab(page, 'review');
  assert.equal(await details.getAttribute('open'), '');
  await enabled.click();
  await history.waitFor();
  assert.deepEqual(state.patches.at(-1).settings, { channel: { kind: 'telegram' }, notifications: { enabled: true } });
  assert.equal(await destination.evaluate(node => node.value), 'telegram');
  await destination.click();
  await assertPaperPopup(destination);
  await page.keyboard.press('Escape');

  state.value.settings.notifications.enabled = false;
  state.value.settings.channel.kind = 'none';
  state.value.secrets.webhook_url.configured = true;
  await page.reload(); await tab(page, 'review');
  await enabled.click();
  await page.getByText('请先选择发往渠道').waitFor();
  assert.equal(await destination.evaluate(node => node === document.activeElement), true);
  await selectPaperOption(destination, 'feishu-webhook');
  await history.waitFor();
  assert.deepEqual(state.patches.at(-1).settings, { channel: { kind: 'feishu-webhook' }, notifications: { enabled: true } });

  state.value.settings.notifications.enabled = false;
  state.deliveries.push({ id: 'delivery', status: 'failed', date: '2026-11-25', clock: '09:00', channel_kind: 'telegram' });
  await page.reload(); await tab(page, 'review');
  await history.waitFor();
  await page.getByText(/发送失败/).waitFor();
});

test('review delivery uses a queued destination and stays off after a later destination change', async t => {
  const { page, state, url } = await fixture(t);
  state.value.secrets.bot_token.configured = true;
  state.value.secrets.webhook_url.configured = true;
  await login(page, url); await tab(page, 'review');
  const enabled = settingsField(page, 'notifications.enabled'), destination = settingsField(page, 'channel.kind');
  const gate = Promise.withResolvers();
  const destinationPatch = page.waitForRequest(request => request.method() === 'PATCH' && request.url().endsWith('/settings'));
  state.hold = gate.promise;
  try {
    await selectPaperOption(destination, 'telegram');
    await destinationPatch;
    await enabled.click();
    assert.equal(await enabled.isChecked(), true);
    assert.equal(await page.getByText('请先选择发往渠道').isVisible(), false);
  } finally {
    state.hold = null;
    gate.resolve();
  }
  const history = page.getByText('最近发送记录', { exact: true });
  await history.waitFor();
  await enabled.uncheck();
  await history.waitFor({ state: 'hidden' });
  const saved = page.waitForResponse(response => response.request().method() === 'PATCH' &&
    response.request().postDataJSON()?.settings?.channel?.kind === 'feishu-webhook');
  await selectPaperOption(destination, 'feishu-webhook');
  assert.equal((await saved).ok(), true);
  assert.deepEqual(state.patches.map(({ version, settings }) => [version, settings]), [
    [1, { channel: { kind: 'telegram' } }],
    [2, { notifications: { enabled: true } }],
    [3, { notifications: { enabled: false } }],
    [4, { channel: { kind: 'feishu-webhook' } }],
  ]);
  assert.equal(state.value.settings.notifications.enabled, false);
  assert.equal(await enabled.isChecked(), false);
});

test('review delivery keeps the pending destination after reopening settings', async t => {
  const { page, state, url } = await fixture(t);
  state.value.settings.channel.kind = 'telegram';
  state.value.secrets.bot_token.configured = true;
  state.value.secrets.webhook_url.configured = true;
  await login(page, url); await tab(page, 'review');
  const enabled = settingsField(page, 'notifications.enabled'), destination = settingsField(page, 'channel.kind');
  const gate = Promise.withResolvers();
  const destinationPatch = page.waitForRequest(request => request.method() === 'PATCH' && request.url().endsWith('/settings'));
  state.hold = gate.promise;
  let reopenedDestination;
  try {
    await selectPaperOption(destination, 'feishu-webhook');
    await destinationPatch;
    await page.locator('nav a[href="/"]').click();
    await page.locator('#settings-page').waitFor({ state: 'detached' });
    await page.locator('#account-settings').click();
    await tab(page, 'review');
    reopenedDestination = await destination.evaluate(node => node.value);
    await enabled.check();
  } finally {
    state.hold = null;
    gate.resolve();
  }
  await page.getByText('最近发送记录', { exact: true }).waitFor();
  assert.deepEqual(state.patches.map(({ version, settings }) => [version, settings]), [
    [1, { channel: { kind: 'feishu-webhook' } }],
    [2, { notifications: { enabled: true } }],
  ]);
  assert.equal(reopenedDestination, 'feishu-webhook');
  assert.equal(await destination.evaluate(node => node.value), 'feishu-webhook');
  assert.equal(state.value.settings.channel.kind, 'feishu-webhook');
  assert.equal(state.value.settings.notifications.enabled, true);
});

test('channel checks are isolated and disabling the selected destination turns off review delivery atomically', async t => {
  const { page, state, url } = await fixture(t);
  state.value.settings.channel.kind = 'telegram';
  state.value.settings.notifications.enabled = true;
  state.value.secrets.bot_token.configured = true;
  state.value.secrets.app_secret.configured = true;
  state.value.channel_status = { telegram: { state: 'connected', detail: '', peer: '42', link: 'https://t.me/MoeriseBot?start=sample' } };
  state.deliveries.push({ id: 'delivery', status: 'failed', date: '2026-11-25', clock: '09:00', channel_kind: 'telegram' });
  await login(page, url); await tab(page, 'review');
  await page.getByRole('link', { name: '打开机器人' }).waitFor();
  await page.getByRole('button', { name: '重试', exact: true }).click();
  assert.deepEqual(state.retries, ['delivery']);
  await edit(page, 'QQ 私聊');
  await settingsField(page, 'channel.qq_app_id').fill('12345');
  await credential(page, 'QQ AppSecret').fill('qq-credential');
  await save(page); await dialog(page).waitFor({ state: 'hidden' });
  assert.deepEqual(state.checks[0], { path: '/api/app/v1/channels/check', target: 'qq', version: 1,
    settings: { channel: { qq_app_id: '12345' } }, secrets: { qq_app_secret: { action: 'replace', value: 'qq-credential' } } });
  assert.equal(state.value.secrets.app_secret.configured, true);
  await edit(page, 'Telegram');
  await secretButton(page, 'Telegram Bot Token').click();
  await save(page); await confirmation(page, '已保存，回顾推送已关闭。');
  assert.equal(state.checks.length, 1);
  assert.deepEqual(state.patches.at(-1), { version: 2, settings: { notifications: { enabled: false } },
    secrets: { bot_token: { action: 'clear' } } });
  assert.equal(state.value.secrets.qq_app_secret.configured, true);
  assert.equal(state.value.secrets.app_secret.configured, true);
});

test('local language and privacy stay local and diagnostics can still be edited or copied offline', async t => {
  const { page, state, url } = await fixture(t, { returning: false });
  state.telemetry = true;
  await login(page, url);
  const welcome = page.getByRole('dialog', { name: '欢迎使用 Moerise' });
  const welcomeSwitch = welcome.getByRole('switch');
  const capsule = node => node.offsetWidth / node.offsetHeight > 1.4;
  const linkStyle = node => {
    const style = getComputedStyle(node);
    return [style.textDecorationLine, style.fontSize, style.fontFamily === getComputedStyle(document.body).fontFamily];
  };
  for (const action of [welcome.getByRole('link', { name: '反馈问题' }), welcome.getByRole('button', { name: '查看统计说明' })]) {
    assert.deepEqual(await action.evaluate(linkStyle), ['none', '13px', true]);
  }
  assert.equal(await welcomeSwitch.isChecked(), false);
  assert.equal(await welcomeSwitch.evaluate(capsule), true);
  await page.keyboard.press('Escape');
  await selectPaperOption(page.locator('#settings-language'), 'en');
  await tabs(page).getByRole('tab', { name: 'Account & Data' }).click();
  const sharing = page.getByRole('switch', { name: 'Share usage and error statistics' });
  assert.equal(await sharing.isChecked(), false);
  assert.equal(await sharing.evaluate(capsule), true);
  assert.equal(state.patches.length, 0);
  await page.context().grantPermissions(['clipboard-read', 'clipboard-write'], { origin: url });
  await page.context().setOffline(true);
  assert.deepEqual(await page.getByRole('link', { name: 'Give feedback' }).evaluate(linkStyle), ['none', '15px', true]);
  await page.getByRole('button', { name: 'View diagnostic summary' }).click();
  const preview = page.getByRole('dialog', { name: 'Diagnostic summary' });
  const summary = await preview.getByRole('textbox').inputValue();
  const [heading, ...details] = summary.split('\n');
  assert.equal(heading, `Moerise ${webPackage.version}`);
  assert.match(details.join('\n'), /^Environment: web\nCore 1\.2\.3\nBrowser \/ engine version: \w+ \d+\nNo recent errors$/);
  assert.doesNotMatch(summary, /users\/1|https?:\/\//);
  await preview.getByText('Copy the basic environment details below when reporting an issue.').waitFor();
  await preview.getByRole('textbox').fill('Environment: web');
  await preview.getByRole('button', { name: 'Copy diagnostic summary' }).click();
  assert.equal(await page.evaluate(() => navigator.clipboard.readText()), 'Environment: web');
  await preview.getByRole('button', { name: 'Close' }).click();
  assert.equal(await page.getByRole('button', { name: 'Copy diagnostic summary' }).count(), 0);
  assert.equal(state.patches.length, 0);
  assert.equal(state.batches.length, 0);
});

test('diagnostics identify the desktop shell and show recent request errors while telemetry remains web', async t => {
  const { page, state, url } = await fixture(t, { language: 'en' });
  state.telemetry = true;
  await login(page, url);
  await tab(page, 'account');
  const preview = page.getByRole('dialog', { name: 'Diagnostic summary' });
  async function diagnosticText() {
    await page.getByRole('button', { name: 'View diagnostic summary' }).click();
    const text = await preview.getByRole('textbox').inputValue();
    await preview.getByRole('button', { name: 'Close' }).click();
    return text;
  }
  await page.evaluate(() => {
    document.documentElement.dataset.desktopFrameless = '1';
  });
  assert.match(await diagnosticText(), /Environment: windows-desktop \(local\)/);
  await page.evaluate(() => {
    window.__moeriseDesktop = { getState: () => ({ mode: 'remote', version: '0.7.1' }) };
  });
  assert.match(await diagnosticText(), /^Moerise 0\.7\.1\nEnvironment: windows-desktop \(remote\)\n/);

  await page.getByRole('switch', { name: 'Share usage and error statistics' }).check();
  await tab(page, 'general');
  const requestId = 'abcdef0123456789';
  await page.route('**/api/app/v1/settings', route => route.request().method() === 'PATCH'
    ? route.fulfill({ status: 503, json: { error: { code: 'CORE_UNAVAILABLE', request_id: requestId } } })
    : route.fallback());
  const telemetry = page.waitForResponse(response => response.url().endsWith('/telemetry') && response.status() === 204);
  await page.locator('#settings-stargazing-enabled').uncheck();
  await page.locator('#settings-page [role="alert"]:visible').waitFor();
  await tab(page, 'account');
  const summary = await diagnosticText();
  assert.match(summary, new RegExp(`\\nTime: [^\\n]+\\nOperation: Server request\\nResult: Failed\\nError code: CORE_UNAVAILABLE\\nRequest ID: ${requestId}$`));
  await telemetry;
  assert.equal(state.batches[0].platform, 'web');
});

test('settings management uses primary fills, password visibility and compact rows', async t => {
  const { page, url } = await fixture(t, { mobile: true });
  await page.route('**/api/app/v1/ai/tokens', route => route.fulfill({ json: { tokens: [
    { id: 'one', name: '客户端', scopes: ['notes:read'], last_used_at: '2026-10-30T00:00:00Z' },
  ] } }));
  await page.route('**/api/app/v1/trash', route => route.fulfill({ json: { notes: [
    { name: 'memos/trash', content: '很长的笔记摘要'.repeat(20) },
  ] } }));
  await page.route('**/api/app/v1/import/preview?*', route => route.fulfill({ json: {
    preview_id: 'preview', notes: 1, attachments: 0, conflicts: [], warnings: [],
  } }));
  await login(page, url);
  const assertPrimary = async trigger => assert.equal(await trigger.evaluate(node => {
    const style = getComputedStyle(node);
    return ['rgb(47, 93, 98)', 'rgb(37, 75, 79)'].includes(style.backgroundColor) &&
      style.borderTopColor === 'rgba(0, 0, 0, 0)' && style.backgroundClip === 'padding-box';
  }), true);
  await edit(page, '修改密码');
  let sheet = page.getByRole('dialog', { name: '修改密码' });
  await assertPrimary(sheet.getByRole('button', { name: '修改密码' }));
  const field = sheet.getByLabel('当前密码', { exact: true });
  const visibility = sheet.getByRole('button', { name: '显示密码' }).first();
  await field.fill('test-value');
  await visibility.click();
  assert.equal(await field.getAttribute('type'), 'text');
  assert.equal(await visibility.getAttribute('aria-pressed'), 'true');
  await visibility.click();
  assert.equal(await field.getAttribute('type'), 'password');
  await sheet.getByRole('button', { name: '关闭' }).click();

  await edit(page, '回收站');
  sheet = page.getByRole('dialog', { name: '回收站' });
  const restore = await sheet.getByRole('button', { name: '恢复' }).boundingBox();
  const remove = await sheet.getByRole('button', { name: '永久删除' }).boundingBox();
  assert.equal(restore.y, remove.y);
  assert.ok(restore.x < remove.x);
  await sheet.getByRole('button', { name: '关闭' }).click();

  await edit(page, '访问令牌');
  sheet = page.getByRole('dialog', { name: '访问令牌' });
  const create = sheet.getByRole('button', { name: '创建令牌' });
  await assertPrimary(create);
  const token = sheet.locator('.settings-token-row');
  const [title, scopes, lastUsed, deletion] = await token.evaluate(row =>
    [...row.querySelectorAll('.settings-ai-detail > div, button')].map(node => {
      const { y, right, height } = node.getBoundingClientRect();
      return { y, right, height };
    }));
  assert.ok(Math.abs(title.y + title.height / 2 - deletion.y - deletion.height / 2) <= 2);
  assert.ok(title.y < scopes.y && scopes.y < lastUsed.y);
  await create.click();
  const createSheet = page.getByRole('dialog', { name: '创建令牌' });
  await assertPrimary(createSheet.getByRole('button', { name: '创建令牌' }));
  await createSheet.getByRole('button', { name: '取消' }).click();
  await sheet.getByRole('button', { name: '关闭' }).click();

  await edit(page, '导入与导出');
  sheet = page.getByRole('dialog', { name: '导入与导出' });
  const preview = sheet.getByRole('button', { name: '预览导入' });
  await assertPrimary(preview);
  await sheet.locator('input[type=file]').setInputFiles({ name: 'notes.zip', mimeType: 'application/zip', buffer: Buffer.from('fixture') });
  await preview.click();
  await assertPrimary(sheet.getByRole('button', { name: '确认导入' }));
});

test('leaving settings during a read discards the old response', async t => {
  const { page, state, url, errors } = await fixture(t);
  await login(page, url, '/');
  await page.locator('#notes[aria-busy="false"]').waitFor({ state: 'attached' });
  let release;
  state.hold = new Promise(resolve => { release = resolve; });
  const reading = page.waitForRequest('**/api/app/v1/settings');
  await page.locator('#account-settings').click(); await reading;
  await page.locator('nav a[href="/"]').click(); release(); state.hold = null;
  await page.locator('#notes[aria-busy="false"]').waitFor({ state: 'attached' });
  assert.equal(await page.locator('#settings-page').count(), 0);
  await page.locator('#account-settings').click(); await tabs(page).waitFor();
  assert.deepEqual(errors, []);
});

test('a queued push disable completes after navigating away from settings', async t => {
  const { page, state, url } = await fixture(t);
  state.value.settings.channel.kind = 'telegram';
  state.value.settings.notifications.enabled = true;
  await login(page, url);
  await tab(page, 'general');
  let release;
  state.hold = new Promise(resolve => { release = resolve; });
  const first = page.waitForRequest(request => request.method() === 'PATCH' && request.url().endsWith('/settings'));
  await settingsField(page, 'stargazing.enabled').uncheck(); await first;
  await tab(page, 'review');
  await settingsField(page, 'notifications.enabled').uncheck();
  await page.locator('nav a[href="/"]').click();
  await page.locator('#settings-page').waitFor({ state: 'detached' });
  assert.equal(state.patches.length, 1);
  const disabled = page.waitForResponse(response => response.url().endsWith('/settings') &&
    response.request().method() === 'PATCH' && response.request().postDataJSON().version === 2);
  release(); state.hold = null;
  assert.equal((await disabled).status(), 200);
  assert.deepEqual(state.patches[1], { version: 2, settings: { notifications: { enabled: false } }, secrets: {} });
  assert.equal(state.value.settings.notifications.enabled, false);
});

test('Feishu callback token clear preserves a replacement until App Secret clear is explicit', async t => {
  const { page, state, url } = await fixture(t);
  Object.assign(state.value.settings.channel, { kind: 'feishu-app', feishu_mode: 'callback', app_id: 'cli_configured' });
  state.value.settings.notifications.enabled = true;
  state.value.secrets.app_secret.configured = state.value.secrets.verification_token.configured = true;
  await login(page, url); await tab(page, 'review'); await edit(page, '飞书应用机器人');
  await credential(page, 'App Secret').fill('replacement-secret');
  await secretButton(page, 'Verification Token').click();
  await save(page);
  await dialog(page).getByRole('alert').getByText(/明确选择清空 App Secret/).waitFor();
  assert.equal(await credential(page, 'App Secret').inputValue(), 'replacement-secret');
  assert.deepEqual(state.patches, []);
  assert.deepEqual(state.checks, []);
  await secretButton(page, 'App Secret').click();
  await save(page);
  await confirmation(page, '已保存，回顾推送已关闭。');
  assert.deepEqual(state.patches, [{ version: 1, settings: { notifications: { enabled: false } },
    secrets: { app_secret: { action: 'clear' }, verification_token: { action: 'clear' } } }]);
});

test('an in-flight model PATCH locks the draft until the saved baseline is available', async t => {
  const { page, state, url } = await fixture(t);
  state.value.settings.embedding.enabled = true;
  state.value.secrets.embedding_api_key.configured = true;
  await login(page, url); await edit(page, '向量模型');
  const original = state.value.settings.embedding.model;
  await settingsField(page, 'embedding.model').fill('new-model');
  let release;
  state.hold = new Promise(resolve => { release = resolve; });
  const submitting = page.waitForRequest(request => request.method() === 'PATCH' && request.url().endsWith('/settings'));
  await save(page); await submitting;
  assert.equal(await settingsField(page, 'embedding.model').isDisabled(), true);
  release(); state.hold = null;
  await dialog(page).waitFor({ state: 'hidden' });
  await edit(page, '向量模型');
  assert.equal(await settingsField(page, 'embedding.model').inputValue(), 'new-model');
  await settingsField(page, 'embedding.model').fill(original);
  await save(page); await dialog(page).waitFor({ state: 'hidden' });
  assert.deepEqual(state.patches.map(patch => [patch.version, patch.settings.embedding.model]), [[1, 'new-model'], [2, original]]);
});

test('settings reload is single-flight and an older response cannot replace the current version', async t => {
  const { page, state, url } = await fixture(t);
  await login(page, url);
  const original = structuredClone(state.value);
  const timezone = timezoneRow(page);
  await chooseTimezone(page, 'Asia/Tokyo'); await confirmation(page, '设置已保存。');
  state.fail = 'SETTINGS_CONFLICT';
  await chooseTimezone(page, 'UTC');
  const reload = page.locator('#settings-page').getByRole('button', { name: '重新加载设置' });
  await reload.waitFor();
  let release;
  state.nextSettingsRead = original;
  state.hold = new Promise(resolve => { release = resolve; });
  const before = state.gets;
  const request = page.waitForRequest(request => request.method() === 'GET' && request.url().endsWith('/settings'));
  await reload.evaluate(button => { button.click(); button.click(); button.click(); });
  await request;
  const response = page.waitForResponse(response => response.request().method() === 'GET' && response.url().endsWith('/settings'));
  release(); state.hold = null; await response;
  await reload.and(page.locator(':enabled')).waitFor();
  assert.equal(state.gets, before + 1);
  await timezone.getByText('Asia/Tokyo').waitFor();
  await reload.click(); await reload.waitFor({ state: 'hidden' });
  await chooseTimezone(page, 'UTC'); await confirmation(page, '设置已保存。');
  assert.equal(state.patches.at(-1).version, 2);
});

test('time zone search rejects Local before writing, permits IANA aliases, and keeps Core validation', async t => {
  const { page, state, url } = await fixture(t);
  state.value.settings.timezone = 'Etc/GMT+5';
  await login(page, url);
  await timezoneRow(page).getByText('Etc/GMT+5').waitFor();
  await chooseTimezone(page, 'UTC');
  await timezoneRow(page).getByText('UTC', { exact: true }).waitFor();
  await chooseTimezone(page, 'Local', true);
  const picker = page.getByRole('dialog', { name: '时区' });
  await picker.getByRole('alert').filter({ hasText: '请填写有效的 IANA 时区' }).waitFor();
  assert.deepEqual(state.patches.map(patch => patch.settings.timezone), ['UTC']);
  assert.equal(state.value.settings.timezone, 'UTC');
  const search = picker.getByRole('searchbox');
  assert.equal(await search.getAttribute('aria-invalid'), 'true');
  await search.fill('Etc/GMT+5');
  assert.equal(await search.getAttribute('aria-invalid'), null);
  await search.press('Enter');
  await timezoneRow(page).getByText('Etc/GMT+5').waitFor();
  state.fail = 'INVALID_ARGUMENT';
  await chooseTimezone(page, 'Asia/Tokyo');
  await page.locator('#settings-page').getByRole('alert').waitFor();
  assert.equal(state.value.settings.timezone, 'Etc/GMT+5');
  assert.deepEqual(state.patches.map(patch => patch.settings.timezone), ['UTC', 'Etc/GMT+5', 'Asia/Tokyo']);
});

test('manual refresh waits for a successful notes read and safely handles navigation and expiry', async t => {
  const { page, state, url, errors } = await fixture(t);
  await login(page, url, '/'); await page.locator('#notes[aria-busy="false"]').waitFor({ state: 'attached' });
  state.notesFail = 503;
  await page.locator('#account-settings').click();
  await tab(page, 'account');
  const sync = page.locator('#settings-panel-account').getByRole('button', { name: '立即同步' });
  await sync.click();
  await page.locator('#sync-status[data-sync="failure"]').waitFor();
  state.notesFail = null;
  let release;
  state.holdNotes = new Promise(resolve => { release = resolve; });
  const reading = page.waitForRequest('**/api/app/v1/sync/notes?*');
  await sync.click(); await reading;
  await page.locator('nav a[href="/"]').click();
  await page.locator('#settings-page').waitFor({ state: 'detached' });
  release(); state.holdNotes = null;
  await page.locator('#notes[aria-busy="false"]').waitFor({ state: 'attached' });
  await page.locator('#account-settings').click();
  await tab(page, 'account');
  state.notesFail = 401;
  await sync.click();
  await page.locator('#login-form').waitFor();
  assert.deepEqual(errors, []);
});

test('reloading settings after an Embedding origin change requires explicit confirmation before probing', async t => {
  const { page, state, url } = await fixture(t);
  Object.assign(state.value.settings.embedding, { enabled: true, base_url: 'https://first.example/v1' });
  state.value.secrets.embedding_api_key.configured = true;
  await login(page, url); await edit(page, '向量模型');
  await credential(page, 'Embedding API Key').fill('draft-credential');
  await settingsField(page, 'embedding.model').fill('draft-model');
  state.value.version++;
  Object.assign(state.value.settings.embedding, { base_url: 'https://second.example:8443/v2', batch_size: 6 });
  await save(page); await dialog(page).getByRole('alert').waitFor();
  await dialog(page).getByRole('button', { name: '重新加载设置' }).click();
  const confirm = dialog(page).getByRole('button', { name: '确认向 https://second.example:8443 发送密钥' });
  await confirm.waitFor();
  assert.equal(await settingsField(page, 'embedding.base_url').inputValue(), 'https://second.example:8443/v2');
  assert.equal(await settingsField(page, 'embedding.batch_size').inputValue(), '6');
  assert.equal(await settingsField(page, 'embedding.model').inputValue(), 'draft-model');
  assert.equal(await credential(page, 'Embedding API Key').inputValue(), 'draft-credential');
  const checksBefore = state.checks.length;
  await save(page);
  await dialog(page).getByRole('alert').filter({ hasText: '请确认密钥的发送地址' }).waitFor();
  assert.equal(await dialog(page).getByRole('button', { name: '检查 Embedding 连接' }).count(), 0);
  assert.equal(state.checks.length, checksBefore);
  assert.deepEqual(state.patches, []);
  await confirm.click();
  await save(page); await dialog(page).waitFor({ state: 'hidden' });
  assert.equal(state.checks.length, checksBefore + 1);
  assert.deepEqual(state.checks.at(-1).settings, { embedding: { model: 'draft-model' } });
  assert.deepEqual(state.patches.at(-1).secrets, { embedding_api_key: { action: 'replace', value: 'draft-credential' } });
});

test('editing the Embedding origin requires confirmation before sending a replacement key', async t => {
  const { page, state, url } = await fixture(t);
  Object.assign(state.value.settings.embedding, { enabled: true, base_url: 'https://first.example/v1' });
  state.value.secrets.embedding_api_key.configured = true;
  await login(page, url); await edit(page, '向量模型');
  const editor = dialog(page);
  const baseURL = 'https://second.example:8443/v2';
  await settingsField(page, 'embedding.base_url').fill(baseURL);
  await credential(page, 'Embedding API Key').fill('replacement-key');
  const confirm = editor.getByRole('button', { name: '确认向 https://second.example:8443 发送密钥' });
  await save(page);
  await editor.getByRole('alert').filter({ hasText: '请确认密钥的发送地址' }).waitFor();
  assert.deepEqual(state.checks, []);
  assert.deepEqual(state.patches, []);

  const { promise: hold, resolve: release } = Promise.withResolvers();
  state.holdCheck = hold;
  const probing = page.waitForRequest('**/models/embedding/check');
  const expected = { version: 1, settings: { embedding: { base_url: baseURL } },
    secrets: { embedding_api_key: { action: 'replace', value: 'replacement-key' } } };
  try {
    await confirm.click();
    await save(page);
    assert.deepEqual((await probing).postDataJSON(), expected);
    assert.deepEqual(state.patches, []);
  } finally {
    release();
    state.holdCheck = null;
  }
  await editor.waitFor({ state: 'hidden' });
  assert.deepEqual(state.patches, [expected]);
});

test('request timeout leaves settings reload, candidate checks and PATCH retries usable', async t => {
  const { page, state, url, errors } = await fixture(t);
  await page.clock.install();
  let release;
  state.hold = new Promise(resolve => { release = resolve; });
  const loading = page.waitForRequest('**/api/app/v1/settings');
  await login(page, url); await loading;
  await page.clock.fastForward(65_100);
  const settingsPage = page.locator('#settings-page');
  await settingsPage.getByText(/请求超时/).waitFor();
  release(); state.hold = null;
  await settingsPage.getByRole('button', { name: '重新加载设置' }).click();
  await edit(page, '向量模型');
  await settingsField(page, 'embedding.enabled').check();
  await settingsField(page, 'embedding.base_url').fill('https://embedding.example/v1');
  await credential(page, 'Embedding API Key').fill('draft-credential');
  state.holdCheck = new Promise(resolve => { release = resolve; });
  const probing = page.waitForRequest('**/api/app/v1/models/embedding/check');
  await save(page); await probing;
  await page.clock.fastForward(65_100);
  await dialog(page).getByRole('alert').filter({ hasText: /请求超时/ }).waitFor();
  assert.equal(await credential(page, 'Embedding API Key').inputValue(), 'draft-credential');
  assert.deepEqual(state.patches, []);
  release(); state.holdCheck = null;
  state.modelVersion = 1;
  state.hold = new Promise(resolve => { release = resolve; });
  const patching = page.waitForRequest(request => request.method() === 'PATCH' && request.url().endsWith('/settings'));
  await save(page); await patching;
  await page.clock.fastForward(65_100);
  await dialog(page).getByRole('alert').filter({ hasText: /请求超时/ }).waitFor();
  assert.equal(await credential(page, 'Embedding API Key').inputValue(), 'draft-credential');
  release(); state.hold = null;
  await save(page);
  const reload = dialog(page).getByRole('button', { name: '重新加载设置' });
  await reload.waitFor();
  state.modelVersion = null;
  await reload.click();
  await save(page); await dialog(page).waitFor({ state: 'hidden' });
  assert.deepEqual(state.patches.map(patch => patch.version), [1, 2]);
  assert.deepEqual(errors, []);
});

test('settings sync updates the shared replica for offline history return', async t => {
  const { page, state, url, errors } = await fixture(t);
  const note = { name: 'memos/archived', content: 'Old archived content', state: 'ARCHIVED',
    source_hash: 'old-hash', create_time: '2026-11-24T01:02:03Z', tags: ['work'], attachments: [] };
  state.notes = [note];
  await login(page, url, '/archived?tag=work');
  const card = page.locator('#notes article[data-name="memos/archived"]');
  await card.getByText('Old archived content').waitFor();
  await page.locator('#account-settings').click();
  state.notes = [{ ...note, content: 'Refreshed archived content', source_hash: 'next-hash' }];
  await tab(page, 'account');
  await page.locator('#settings-panel-account').getByRole('button', { name: '立即同步' }).click();
  await confirmation(page, '已从 Core 刷新笔记。');
  assert.ok(state.notesReads.at(-1).cursor);
  await page.context().setOffline(true);
  await page.goBack();
  await card.getByText('Refreshed archived content').waitFor();
  assert.equal(await card.getByText('Old archived content').count(), 0);
  assert.deepEqual(errors, []);
});

test('settings and list dialogs display their previous data while validating again', async t => {
  const { page, state, url } = await fixture(t);
  state.tokens.push({ id: 'token', name: '已读令牌', scopes: ['notes:read'] });
  state.trash.push({ name: 'memos/archived', content: '已读回收项目' });
  state.revisions.push({ id: 1, name: 'memos/edited', title: '已读修改', actor_name: '客户端',
    operation: 'edit', created_at: '2026-11-24T01:02:03Z' });
  await login(page, url);
  for (const [panel, name, text, endpoint] of [
    ['ai', '访问令牌', '已读令牌', '/ai/tokens'], ['ai', 'AI 修改记录', '已读修改', '/ai/revisions'], ['account', '回收站', '已读回收项目', '/trash'],
  ]) {
    await tab(page, panel);
    const dialog = page.getByRole('dialog', { name });
    const entry = page.getByRole('button', { name, exact: true });
    await entry.click(); await dialog.getByText(text, { exact: true }).waitFor();
    await dialog.getByRole('button', { name: '关闭', exact: true }).click();
    const gate = Promise.withResolvers();
    t.after(() => gate.resolve());
    const pattern = `**/api/app/v1${endpoint}`;
    await page.route(pattern, async route => { await gate.promise; await route.continue(); }, { times: 1 });
    const reading = page.waitForRequest(pattern);
    await entry.click(); await reading;
    await dialog.getByText(text, { exact: true }).waitFor();
    gate.resolve();
    await dialog.getByRole('button', { name: '关闭', exact: true }).click();
  }
  await page.locator('nav a[href="/"]').click();
  const validation = Promise.withResolvers();
  t.after(() => validation.resolve());
  state.value.settings.timezone = 'UTC'; state.value.version++;
  state.hold = validation.promise;
  await page.locator('#account-settings').click();
  await timezoneRow(page).getByText('Asia/Hong_Kong').waitFor();
  assert.equal(await timezoneRow(page).isEnabled(), true);
  validation.resolve();
  await timezoneRow(page).getByText('UTC', { exact: true }).waitFor();
});

test('settings list dialogs keep end actions visible and confirmations compact at both widths', async t => {
  const { page, state, url } = await fixture(t, { showScrollbars: true });
  state.tokens = Array.from({ length: 24 }, (_, index) =>
    ({ id: `reading-client-${index}`, name: `阅读客户端 ${index + 1}`, scopes: ['notes:read'] }));
  state.trash = Array.from({ length: 24 }, (_, index) =>
    ({ name: `memos/archived-${index}`, content: '很长的归档笔记标题'.repeat(12) }));
  state.revisions = [{ id: 1, name: 'memos/edited', title: '很长的修改记录标题'.repeat(12), operation: 'edit',
    actor_name: '客户端', created_at: '2026-11-24T01:02:03Z' }];
  await login(page, url);
  for (const width of [1200, 390]) {
    await page.setViewportSize({ width, height: 844 });
    for (const [name, row, action, title] of [
      ['访问令牌', '.settings-token-row', '删除', '删除这个令牌？'],
      ['回收站', '.settings-trash-row', '永久删除', '永久删除这条笔记？'],
      ['AI 修改记录', '.settings-ai-row'],
    ]) {
      await edit(page, name);
      const list = page.getByRole('dialog', { name, exact: true });
      await list.locator(row).first().waitFor();
      const scroller = list.locator('.settings-list-scroll');
      const close = list.getByRole('button', { name: '关闭', exact: true });
      assert.ok(await scroller.evaluate(node => node.scrollWidth <= node.clientWidth));
      if (action) {
        assert.ok(await scroller.evaluate(node => node.scrollHeight > node.clientHeight));
        const trigger = list.locator(row).first().getByRole('button', { name: action, exact: true });
        await trigger.hover();
        const { left, right, textRight, visible } = await trigger.evaluate(node => {
          const bounds = node.getBoundingClientRect();
          const range = document.createRange();
          range.selectNodeContents(node);
          const text = range.getBoundingClientRect();
          return {
            left: text.left - bounds.left, right: bounds.right - text.right,
            textRight: text.right,
            visible: document.elementFromPoint(bounds.right - 1, bounds.y + bounds.height / 2) === node,
          };
        });
        assert.ok(left >= 6 && right >= 6 && Math.abs(left - right) <= 1.5 && visible);
        const footerRight = await list.locator('.settings-edit-actions > button:visible').last()
          .evaluate(node => node.getBoundingClientRect().right);
        assert.ok(Math.abs(textRight - footerRight) <= 1.5);
        await trigger.click();
        const prompt = page.getByRole('dialog', { name: title, exact: true });
        const bounds = await prompt.boundingBox();
        const parent = await list.boundingBox();
        assert.ok(bounds.width <= 420 && bounds.width < parent.width && bounds.x >= 0 &&
          bounds.x + bounds.width <= width, `${width}px ${name} / ${title}: ${JSON.stringify({ bounds, parent })}`);
        await page.keyboard.press('Escape');
        await prompt.waitFor({ state: 'detached' });
      }
      await close.click();
    }
  }
});

test('trash restore and both kinds of AI rollback sync even when refreshing the dialog fails', async t => {
  const { page, state, url, errors } = await fixture(t);
  const base = { state: 'NORMAL', revision: 3, create_time: '2026-11-24T01:02:03Z', tags: [], attachments: [] };
  state.notes = [
    { ...base, name: 'memos/edited', source_hash: 'edited', content: 'AI 编辑后的内容' },
    { ...base, name: 'memos/created', source_hash: 'created', content: 'AI 创建的内容' },
  ];
  state.trash = [{ ...base, name: 'memos/archived', state: 'ARCHIVED', source_hash: 'archived', content: '恢复归档笔记' }];
  state.revisions = [
    { id: 2, name: 'memos/edited', title: '文字编辑', operation: 'edit' },
    { id: 1, name: 'memos/created', title: '新建条目', operation: 'create' },
  ].map(item => ({ ...item, actor_name: '客户端', created_at: base.create_time }));
  await login(page, url, '/');
  await page.getByText('AI 编辑后的内容').waitFor();
  await page.locator('#account-settings').click();
  async function change(name, endpoint, action) {
    await edit(page, name);
    const dialog = page.getByRole('dialog', { name });
    await action(dialog).waitFor();
    const gate = Promise.withResolvers();
    t.after(() => gate.resolve());
    await page.route(`**/api/app/v1${endpoint}`, async route => {
      await gate.promise;
      await route.fulfill({ status: 503, json: { error: { code: 'SOURCE_UNAVAILABLE' } } });
    }, { times: 1 });
    const synced = page.waitForResponse(response => response.url().includes('/api/app/v1/sync/notes?') && response.ok());
    await action(dialog).click();
    assert.equal((await (await synced).json()).mode, 'delta');
    gate.resolve();
    await dialog.getByRole('alert').waitFor();
    await dialog.getByRole('button', { name: '关闭', exact: true }).click();
  }
  await change('回收站', '/trash', dialog => dialog.getByRole('button', { name: '恢复', exact: true }));
  await page.locator('nav a[href="/archived"]').click();
  await page.locator('#notes').getByText('恢复归档笔记').waitFor();
  await page.locator('#account-settings').click();
  const rollback = title => dialog => dialog.locator('.settings-ai-row').filter({ hasText: title })
    .getByRole('button', { name: '回滚', exact: true });
  await change('AI 修改记录', '/ai/revisions', rollback('文字编辑'));
  await page.locator('nav a[href="/"]').click();
  await page.locator('#notes').getByText('回滚后的原文').waitFor();
  await page.locator('#account-settings').click();
  await change('AI 修改记录', '/ai/revisions', rollback('新建条目'));
  await page.locator('nav a[href="/"]').click();
  await page.locator('#notes').getByText('回滚后的原文').waitFor();
  assert.equal(await page.locator('#notes').getByText('AI 创建的内容').count(), 0);
  assert.deepEqual(errors, []);
});

test('import keeps committing after the dialog closes and updates the replica', async t => {
  const { page, state, url } = await fixture(t);
  const gate = Promise.withResolvers();
  t.after(() => gate.resolve());
  state.importGate = gate.promise;
  await login(page, url);
  await tab(page, 'account');
  await page.getByRole('button', { name: '导入与导出' }).click();
  const dialog = page.getByRole('dialog', { name: '导入与导出' });
  await dialog.locator('input[type="file"]').setInputFiles({ name: 'notes.zip', mimeType: 'application/zip', buffer: Buffer.from('fixture') });
  await dialog.getByRole('button', { name: '预览导入' }).click();
  const committing = page.waitForRequest('**/api/app/v1/import/commit');
  await dialog.getByRole('button', { name: '确认导入' }).click();
  await committing;
  await dialog.getByRole('button', { name: '关闭', exact: true }).click();
  await page.locator('nav a[href="/"]').click();
  gate.resolve();
  await page.locator('#notes').getByText('关闭弹窗时完成导入').waitFor();
});

test('saving a queued stargazing disable immediately removes the already open map', async t => {
  const { page, state, url, errors } = await fixture(t);
  state.mapData = boughFixture();
  await page.addInitScript(() => { window.requestIdleCallback = () => 1; });
  await login(page, url);
  await tab(page, 'general');
  let release;
  state.hold = new Promise(resolve => { release = resolve; });
  const pending = page.waitForRequest(request => request.method() === 'PATCH' && request.url().endsWith('/settings'));
  await settingsField(page, 'stargazing.enabled').uncheck(); await pending;
  await page.locator('nav a[href="/map"]').click();
  await page.locator('#map-field[data-rendered="true"]').waitFor();
  assert.equal(state.mapReads, 1);
  release(); state.hold = null;
  await page.locator('#capability').filter({ hasText: '折枝已关闭。' }).waitFor();
  assert.equal(await page.locator('#map-field').count(), 0);
  assert.equal(await page.locator('nav a[href="/map"]').isHidden(), true);
  assert.equal(state.mapReads, 1);
  assert.deepEqual(errors, []);
});

async function assertSymmetricHover(trigger) {
  await trigger.hover();
  await trigger.evaluate(() => new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve))));
  const { left, right, decoration, hover, background } = await trigger.evaluate(button => {
    const range = document.createRange();
    range.selectNodeContents(button);
    const text = range.getBoundingClientRect(), box = button.getBoundingClientRect(), styles = getComputedStyle(button);
    return { left: text.left - box.left, right: box.right - text.right, decoration: styles.textDecorationLine,
      hover: button.matches(':hover'), background: styles.backgroundColor };
  });
  assert.ok(left >= 6 && right >= 6 && Math.abs(left - right) <= 1.5, JSON.stringify({ left, right }));
  assert.equal(decoration, 'none');
  assert.equal(hover, true);
  assert.notEqual(background, 'rgba(0, 0, 0, 0)');
}

test('settings text actions have symmetric real hover bounds across dialogs', async t => {
  const { page, url, state } = await fixture(t);
  state.value.settings.embedding.enabled = true;
  state.value.secrets.embedding_api_key.configured = true;
  state.index = 'ready';
  state.tokens = [{ id: 'one', name: '客户端', scopes: ['notes:read'] }];
  state.trash = [{ name: 'memos/trash', content: '回收站里的笔记' }];
  await login(page, url);
  const close = () => dialog(page).getByRole('button', { name: '关闭', exact: true }).click();
  await tab(page, 'account');
  await assertSymmetricHover(page.locator('#logout'));
  await assertSymmetricHover(page.getByRole('button', { name: '立即同步' }));
  await edit(page, '访问令牌');
  await assertSymmetricHover(dialog(page).getByRole('button', { name: '删除', exact: true }));
  await close();
  await edit(page, '回收站');
  await assertSymmetricHover(dialog(page).getByRole('button', { name: '永久删除' }));
  await close();
  await edit(page, '向量模型');
  await assertSymmetricHover(dialog(page).getByRole('button', { name: '检查 Embedding 连接' }));
  const clear = dialog(page).getByRole('button', { name: '清除', exact: true });
  await assertSymmetricHover(clear);
  await clear.click();
  await assertSymmetricHover(dialog(page).getByRole('button', { name: '恢复', exact: true }));
  await dialog(page).getByRole('button', { name: '恢复', exact: true }).click();
  await close();
  state.account.desktop_local = true;
  state.account.password_configured = false;
  await page.reload();
  await edit(page, '手机连接指引');
  const copies = await dialog(page).getByRole('button', { name: /^复制/ }).all();
  assert.equal(copies.length, 2);
  for (const copy of copies) await assertSymmetricHover(copy);
  await assertSymmetricHover(dialog(page).getByRole('button', { name: '设置访问密码' }));
});

test('PaperPicker stays compact, handles keyboard navigation and carries the edit form value in both themes', async t => {
  const { page, url } = await fixture(t);
  await login(page, url);
  const theme = page.getByRole('combobox', { name: '外观' });
  await theme.press('End');
  const options = await assertPaperPopup(theme);
  assert.equal(await options.getByRole('option', { name: '跟随系统' }).getAttribute('aria-selected'), 'true');
  await theme.press('Enter');
  assert.equal(await page.locator('html').getAttribute('data-theme'), 'dark');
  await theme.press('ArrowDown');
  await assertPaperPopup(theme);
  await theme.press('Home');
  await theme.press('ArrowDown');
  await theme.press('Space');
  assert.equal(await page.locator('html').getAttribute('data-theme'), 'light');
  await theme.click();
  await page.locator('#view-title').click();
  assert.equal(await theme.getAttribute('aria-expanded'), 'false');
  await edit(page, '向量模型');
  const protocol = settingsField(page, 'embedding.protocol');
  await settingsField(page, 'embedding.enabled').focus();
  await protocol.evaluate(node => node.addEventListener('mousedown', event => event.preventDefault(), { once: true }));
  await protocol.click(); await assertPaperPopup(protocol);
  await page.keyboard.press('Escape');
  assert.equal(await protocol.getAttribute('aria-expanded'), 'false');
  assert.equal(await protocol.evaluate(node => node === document.activeElement), true);
  await dialog(page).waitFor();
  await selectPaperOption(protocol, 'openai-compatible');
  assert.deepEqual(await protocol.evaluate(node => new FormData(node.form).getAll(node.name)), ['openai-compatible']);
  assert.equal(await page.locator('select').count(), 0);
  await dialog(page).getByRole('button', { name: '关闭' }).click();
  await page.getByRole('button', { name: '放弃修改' }).click();
});

test('the desktop bridge renders four controls and sends changes through the actual window script', async t => {
  const { page, url } = await fixture(t);
  await login(page, url);
  const group = page.locator('.settings-desktop');
  await page.getByRole('combobox', { name: '外观' }).waitFor();
  assert.equal(await group.count(), 0);
  await injectDesktopChrome(page, true);
  const update = state => page.evaluate(value => window.__moeriseDesktopState(value), state);
  const remote = { mode: 'remote', remoteOrigin: 'https://notes.example.org', closeAction: '', shortcutEnabled: true };
  await update(remote);
  assert.deepEqual(
    await page.locator('#settings-panel-general > .settings-data-group > h3').allTextContents(),
    ['界面', '桌面应用'],
  );
  assert.deepEqual(
    await page.locator('#settings-panel-account > .settings-data-group > h3, #settings-panel-account > #settings-account > h3').allTextContents(),
    ['账号与连接', '数据', '隐私'],
  );
  const action = group.getByRole('combobox', { name: '关闭窗口时' });
  const shortcut = group.getByRole('switch', { name: '全局快捷键 Ctrl+Alt+M' });
  const directory = group.getByRole('button', { name: '打开数据目录' });
  await tab(page, 'account');
  const mode = page.locator('#settings-account').getByRole('combobox', { name: '使用方式' });
  assert.equal(await mode.textContent(), 'notes.example.org');
  await selectPaperOption(mode, 'local');
  await selectPaperOption(mode, 'remote');
  await tab(page, 'general');
  await selectPaperOption(action, 'tray');
  await shortcut.uncheck();
  await directory.click();
  assert.deepEqual(await page.evaluate(() => window.desktopMessages.filter(message => message.action.startsWith('desktop-'))), [
    { action: 'desktop-use-local' }, { action: 'desktop-choose-server' },
    { action: 'desktop-close-action', closeAction: 'tray' }, { action: 'desktop-shortcut', shortcutEnabled: false },
    { action: 'desktop-open-data-dir' },
  ]);
  await update(remote);
  assert.equal(await action.textContent(), '每次询问');
  assert.equal(await shortcut.isChecked(), true);
  await update({ ...remote, closeAction: 'tray', shortcutEnabled: false });
  assert.equal(await action.textContent(), '最小化到托盘');
  assert.equal(await shortcut.isChecked(), false);
  await update({ ...remote, mode: 'local', closeAction: 'quit' });
  assert.equal(await action.textContent(), '直接退出');
  assert.equal(await shortcut.isChecked(), true);
  await tab(page, 'account');
  assert.equal(await mode.textContent(), '本机使用');
});

test('idle route preheat paints settings and Bough while fresh reads are held', async t => {
  const { page, url, state } = await fixture(t);
  state.mapData = boughFixture();
  const endpoints = ['**/api/app/v1/settings', '**/api/app/v1/map'];
  const warmed = endpoints.map(path => page.waitForResponse(path));
  await login(page, url, '/');
  for (const response of await Promise.all(warmed)) await response.finished();
  await page.evaluate(() => new Promise(resolve => requestIdleCallback(resolve)));
  const reads = [];
  for (const path of endpoints) {
    const gate = Promise.withResolvers(); t.after(gate.resolve);
    await page.route(path, async route => {
      const response = await route.fetch();
      await gate.promise;
      await route.fulfill({ response });
    }, { times: 1 });
    reads.push([path, gate]);
  }
  const check = async ([path, gate], link, assertFirstFrame) => {
    const response = page.waitForResponse(path);
    try {
      await Promise.all([page.waitForRequest(path), link.click()]);
      await assertFirstFrame();
    } finally { gate.resolve(); }
    await response;
  };
  await check(reads[0], page.locator('#account-settings'), async () => {
    assert.equal(await page.getByRole('switch', { name: '显示折枝' }).isEnabled(), true);
    assert.equal(await page.getByText('正在加载设置…').count(), 0);
  });
  await check(reads[1], page.locator('nav a[href="/map"]'), async () => {
    assert.equal(await page.locator('#map-field').getAttribute('data-rendered'), 'true');
    assert.equal(await page.getByText('正在加载折枝…').count(), 0);
  });
});

test('cached settings stay editable and accept a newer version before polling model status', async t => {
  const { page, state, url } = await fixture(t);
  state.value.settings.embedding.enabled = true;
  const settings = '**/api/app/v1/settings', models = '**/api/app/v1/models';
  const warmed = [page.waitForResponse(settings), page.waitForResponse(models)];
  await login(page, url, '/');
  for (const response of await Promise.all(warmed)) await response.finished();
  await page.evaluate(() => new Promise(resolve => requestIdleCallback(resolve)));
  state.value.version++;
  state.value.settings.stargazing.enabled = false;
  state.index = 'building';
  const gate = Promise.withResolvers();
  state.hold = gate.promise;
  const order = [];
  page.on('response', response => {
    if (response.url().endsWith('/api/app/v1/settings')) order.push('settings');
    if (response.url().endsWith('/api/app/v1/models')) order.push('models');
  });
  const index = page.waitForResponse(models);
  try {
    await Promise.all([page.waitForRequest(settings), page.locator('#account-settings').click()]);
    const stargazing = settingsField(page, 'stargazing.enabled');
    assert.equal(await stargazing.isEnabled(), true);
    assert.equal(await stargazing.isChecked(), true);
    await tab(page, 'ai');
  } finally {
    state.hold = null;
    gate.resolve();
  }
  await index;
  await page.getByText('语义索引构建中', { exact: false }).waitFor();
  assert.deepEqual(order, ['settings', 'models']);
  await tab(page, 'general');
  assert.equal(await settingsField(page, 'stargazing.enabled').isChecked(), false);
  assert.equal(await page.getByRole('button', { name: '重新加载设置' }).isVisible(), false);
});

test('the desktop version row follows the host and sends update actions through the bridge', async t => {
  const { page, url, errors } = await fixture(t);
  await login(page, url);
  await injectDesktopChrome(page, true);
  const row = page.locator('#settings-desktop-update');
  const push = (status, extra = {}) => page.evaluate(({ status, extra }) => {
    window.__moeriseDesktopState({ mode: 'remote', remoteOrigin: 'https://notes.example.org', closeAction: '', shortcutEnabled: true,
      version: '0.6.2', update: { status, latestVersion: 'v0.7.0', progress: 42,
        releaseUrl: 'https://github.com/Fermin214/Moerise/releases/tag/v0.7.0', ...extra } });
  }, { status, extra });
  await push('idle');
  assert.match(await row.innerText(), /v0\.6\.2/);
  await row.getByRole('button', { name: '检查更新' }).click();
  await push('checking');
  assert.equal(await row.getByRole('button', { name: '检查更新' }).isDisabled(), true);
  await push('current');
  assert.match(await row.innerText(), /已是最新版本/);
  await push('');
  assert.equal(await row.locator('.sub').innerText(), 'v0.6.2');
  assert.equal(await row.getByRole('button', { name: '检查更新' }).isEnabled(), true);
  await push('available');
  await row.getByRole('button', { name: '更新到 v0.7.0' }).click();
  await push('downloading');
  assert.match(await row.innerText(), /42%/);
  await row.getByRole('button', { name: '取消下载' }).click();
  await push('ready');
  await row.getByRole('button', { name: '重启以完成更新' }).click();
  await push('available', { error: '安装目录不可写，请从发行页面手动更新。' });
  await page.locator('.settings-desktop [role=alert]').filter({ hasText: '安装目录不可写，请从发行页面手动更新。' }).waitFor();
  await row.getByRole('button', { name: '打开发行页面' }).click();
  assert.deepEqual(await page.evaluate(() => window.desktopMessages.map(message => message.action).filter(action => action.startsWith('desktop-'))), [
    'desktop-check-update', 'desktop-install-update', 'desktop-cancel-update', 'desktop-install-update', 'desktop-open-release',
  ]);
  assert.deepEqual(errors, []);
});


test('Windows phone sync preserves live codes and collapses after each pairing', async t => {
  const { page, state, url, errors } = await fixture(t);
  state.account.desktop_local = true;
  state.lanAddresses = ['192.168.1.10', '192.168.1.11'];
  state.lanClock = Date.now();
  await page.clock.install({ time: new Date(state.lanClock) });
  await login(page, url);
  await injectDesktopChrome(page, false);
  await page.evaluate(() => window.__moeriseDesktopState({ mode: 'local', closeAction: '', shortcutEnabled: true, version: '0.7.0' }));
  // Staying on general tab does NOT activate LAN pairing or issue pairing codes prematurely
  assert.equal(state.pairingCount, 0);
  // Leaving account tab while LAN status GET is in-flight must NOT trigger pairing code creation
  state.lan.enabled = true;
  const slowLan = Promise.withResolvers();
  t.after(() => slowLan.resolve());
  await page.route('**/api/app/v1/desktop/lan', async route => {
    if (route.request().method() === 'GET') await slowLan.promise;
    await route.continue();
  }, { times: 1 });
  const lanGet = page.waitForRequest(req => req.url().endsWith('/api/app/v1/desktop/lan') && req.method() === 'GET');
  await tab(page, 'account');
  await lanGet;
  await tab(page, 'general');
  slowLan.resolve();
  await page.waitForTimeout(50);
  assert.equal(state.pairingCount, 0);
  state.lan.enabled = false;
  assert.equal(await page.locator('#settings-desktop-update').evaluate(version =>
    version.parentElement.matches('.settings-desktop') && version.previousElementSibling.textContent.includes('打开数据目录')), true);
  await tab(page, 'account');
  assert.equal(await page.locator('#settings-account').evaluate(account =>
    account.nextElementSibling.matches('.settings-lan')), true);
  const toggle = page.getByRole('switch', { name: '允许局域网手机连接' });
  await toggle.waitFor();
  assert.equal(await toggle.isChecked(), false);
  await toggle.check();
  const qr = page.getByRole('img', { name: '手机配对二维码' });
  await qr.waitFor();
  const refresh = page.getByRole('button', { name: '刷新二维码' });
  const revoke = page.getByRole('button', { name: '断开连接', exact: true });
  const addDevice = page.getByRole('button', { name: '配对其他设备' });
  const hint = page.getByText(/并允许 Windows 防火墙/);
  const code = () => qr.locator('path').last().getAttribute('d');
  const waitForNewCode = previous => page.waitForFunction(oldCode => {
    const nextCode = document.querySelector('.settings-lan-qr path:last-child')?.getAttribute('d');
    return nextCode && nextCode !== oldCode;
  }, previous);
  assert.equal(await page.locator('.settings-lan-details').evaluate(details => {
    const groups = details.querySelectorAll('.settings-lan-actions');
    const visible = [...groups[0].querySelectorAll('button:not([hidden])')];
    return groups.length === 1 && groups[0].nextElementSibling === details.lastElementChild &&
      visible.length === 2 && visible[0].offsetTop === visible[1].offsetTop;
  }), true);
  assert.equal(await revoke.isVisible(), false);
  const original = await code();
  const revisit = async () => {
    await page.locator('nav a[href="/"]').click();
    await toggle.waitFor({ state: 'detached' });
    await page.locator('#account-settings').click();
    await tab(page, 'account');
  };
  await page.clock.fastForward(6_000);
  await revisit();
  await qr.waitFor();
  assert.equal(await code(), original);
  const countdown = await page.getByText(/配对码剩余/).innerText();
  const [minutes, seconds] = countdown.match(/\d+:\d+/)[0].split(':').map(Number);
  assert.ok(minutes * 60 + seconds <= 294);
  assert.equal(state.pairingCount, 1);
  await refresh.click();
  await waitForNewCode(original);
  assert.equal(state.pairingCount, 2);
  const refreshed = await code();
  await selectPaperOption(page.locator('#settings-lan-address'), '192.168.1.11');
  await waitForNewCode(refreshed);
  assert.equal(await page.locator('#settings-lan-address').evaluate(picker => picker.value), '192.168.1.11');
  assert.equal(state.pairingCount, 3);
  const paired = async () => {
    state.lan.paired = true;
    state.lan.pairing_pending = false;
    await page.clock.fastForward(5_001);
    await addDevice.waitFor();
    assert.equal(await qr.isVisible(), false);
    assert.equal(await hint.isVisible(), false);
    assert.equal(await refresh.isVisible(), false);
  };
  await paired();
  await revisit();
  await addDevice.waitFor();
  assert.equal(state.pairingCount, 3);
  await addDevice.click();
  await qr.waitFor();
  const collapse = page.locator('.settings-lan').getByRole('button', { name: '收起' });
  await collapse.click();
  assert.equal(await qr.isVisible(), false);
  await addDevice.click();
  await qr.waitFor();
  await paired();
  await addDevice.click();
  await qr.waitFor();
  await page.clock.fastForward(301_000);
  await addDevice.waitFor();
  assert.equal(await qr.isVisible(), false);
  await revoke.click();
  const prompt = page.getByRole('dialog', { name: '断开手机连接？' });
  await prompt.getByText('已配对的手机下次同步前需要重新配对。').waitFor();
  state.lanClock = await page.evaluate(() => Date.now());
  await prompt.getByRole('button', { name: '断开连接' }).click();
  await qr.waitFor();
  assert.equal(await revoke.isVisible(), false);
  await toggle.uncheck();
  await refresh.waitFor({ state: 'hidden' });
  assert.equal(state.lan.enabled, false);
  assert.deepEqual(errors, []);
});

test('AI revisions collapse batches by default, expand in place and guard batch rollback with expected_latest_id', async t => {
  const { page, state, url, errors } = await fixture(t);
  state.revisions = [
    { id: 12, name: 'memos/b', title: '第二篇随笔', operation: 'organize', reason: '统一游戏标签',
      actor_id: 'oauth-1', actor_name: 'ChatGPT', batch_id: 'batch-games', created_at: '2027-01-02T05:00:00Z' },
    { id: 11, name: 'memos/a', title: '第一篇随笔', operation: 'organize', reason: '统一游戏标签',
      actor_id: 'oauth-1', actor_name: 'ChatGPT', batch_id: 'batch-games', created_at: '2027-01-02T05:00:00Z' },
  ];
  state.revisionBatches = [
    { actor_id: 'oauth-1', batch_id: 'batch-games', total: 2, active: 2, note_count: 2, latest_id: 12, reason: '统一游戏标签' },
  ];
  await login(page, url);
  await edit(page, 'AI 修改记录');
  const modal = page.getByRole('dialog', { name: 'AI 修改记录' });
  const toggle = modal.locator('.settings-ai-batch-toggle');
  await toggle.waitFor();
  assert.equal(await toggle.getAttribute('aria-expanded'), 'false');
  await toggle.getByText(/涉及 2 篇/).waitFor();
  await toggle.getByText('统一游戏标签').waitFor();
  assert.equal(await modal.getByText('第一篇随笔').isVisible(), false);
  await toggle.click();
  assert.equal(await toggle.getAttribute('aria-expanded'), 'true');
  assert.equal(await modal.getByText('第一篇随笔').isVisible(), true);
  // 409 BATCH_CHANGED shows error and refreshes list while preserving expanded state
  state.rollbackFail = 'BATCH_CHANGED';
  await modal.getByRole('button', { name: /整批回滚/ }).click();
  await modal.getByText('该批次已有新增修改，已刷新列表，请确认后再回滚。').waitFor();
  assert.equal(await toggle.getAttribute('aria-expanded'), 'true');
  // Retry succeeds and sends expected_latest_id
  await modal.getByRole('button', { name: /整批回滚/ }).click();
  await modal.getByText('已回滚 2 条，已删除 0 条，有冲突 0 条。').waitFor();
  assert.equal(state.rollbacks.at(-1).expected_latest_id, 12);
  assert.equal(await modal.getByRole('button', { name: /整批回滚/ }).count(), 0);
  assert.deepEqual(errors, []);
});
