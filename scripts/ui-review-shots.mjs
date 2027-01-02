import { mkdir, readFile } from 'node:fs/promises';
import { fileURLToPath } from 'node:url';
import { settingsFixture, loginSettings } from '../web/test/settings-fixture.mjs';
import { assertPaperPopup, selectPaperOption, setUILanguage } from '../web/test/browser-helpers.mjs';
import { injectDesktopChrome, installDesktopProbe } from '../web/test/desktop-browser-helpers.mjs';
import { boughFixture } from '../web/test/bough-fixture.mjs';

const output = new URL('../.local/tmp/ui-review/', import.meta.url);
const desktop = new URL('../cmd/moerise-desktop/', import.meta.url);
const cleanups = [];
await mkdir(output, { recursive: true });
if (process.argv.includes('--oauth')) {
  try {
    const { page, state, url, errors } = await settingsFixture({ after: action => cleanups.push(action) }, {
      viewport: { width: 1200, height: 920 },
    });
    const shot = async name => {
      await page.evaluate(() => document.fonts.ready.then(() => new Promise(resolve => requestAnimationFrame(resolve))));
      await page.screenshot({ path: fileURLToPath(new URL(`${name}.png`, output)), animations: 'disabled' });
    };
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
    await page.emulateMedia({ colorScheme: 'light' });
    await loginSettings(page, url);
    await page.locator('#settings-tab-ai').click();
    await page.getByRole('button', { name: /访问令牌/ }).click();
    await page.getByRole('dialog', { name: '访问令牌' }).getByText('ChatGPT', { exact: true }).waitFor();
    await shot('oauth-01-tokens-light');
    await page.emulateMedia({ colorScheme: 'dark' });
    await shot('oauth-02-tokens-dark');

    await page.emulateMedia({ colorScheme: 'light' });
    await page.goto(`${url}/oauth/authorize?response_type=code&client_id=https%3A%2F%2Fchatgpt.com%2Foauth%2Fclient.json`);
    await page.getByRole('heading', { name: '授权应用访问', level: 2 }).waitFor();
    await shot('oauth-03-consent-light');
    await page.emulateMedia({ colorScheme: 'dark' });
    await shot('oauth-04-consent-dark');

    await page.emulateMedia({ colorScheme: 'light' });
    await page.setViewportSize({ width: 390, height: 844 });
    await setUILanguage(page, 'en');
    await page.evaluate(() => { document.documentElement.style.fontSize = '125%'; });
    await shot('oauth-05-consent-en-narrow');

    state.oauthInspect = () => ({ error: 'INVALID_CLIENT', status: 422 });
    await page.setViewportSize({ width: 1200, height: 920 });
    await page.evaluate(() => { document.documentElement.style.fontSize = ''; });
    await setUILanguage(page, 'zh-CN');
    await page.goto(`${url}/oauth/authorize?response_type=code&client_id=bad`);
    await page.getByRole('heading', { name: '无法完成授权', level: 2 }).waitFor();
    await shot('oauth-06-error-light');
    if (errors.length) throw new Error(errors.join('\n'));
    console.log(fileURLToPath(output));
  } finally {
    for (const cleanup of cleanups.reverse()) await cleanup();
  }
} else if (process.argv.includes('--lan')) {
  try {
    const { page, state, url, errors } = await settingsFixture({ after: action => cleanups.push(action) }, {
      viewport: { width: 1200, height: 920 },
    });
    const shot = async name => {
      await page.evaluate(() => document.fonts.ready.then(() => new Promise(resolve => requestAnimationFrame(resolve))));
      await page.screenshot({ path: fileURLToPath(new URL(`${name}.png`, output)), animations: 'disabled' });
    };
    state.account.desktop_local = true;
    state.lanAddresses = ['192.168.1.10', '192.168.2.10'];
    await page.emulateMedia({ colorScheme: 'light' });
    await loginSettings(page, url);
    await injectDesktopChrome(page, false);
    await page.evaluate(() => window.__moeriseDesktopState({ mode: 'local', closeAction: '', shortcutEnabled: true, version: '0.7.0' }));
    await page.locator('#settings-tab-account').click();
    const toggle = page.getByRole('switch', { name: '允许局域网手机连接' });
    await toggle.scrollIntoViewIfNeeded();
    await shot('lan-01-off-light');
    await toggle.check();
    const qr = page.getByRole('img', { name: '手机配对二维码' });
    await qr.waitFor();
    const refresh = page.getByRole('button', { name: '刷新二维码' });
    await refresh.hover();
    await shot('lan-02-code-light');
    const network = page.getByRole('combobox', { name: '局域网地址' });
    await network.click();
    await assertPaperPopup(network);
    await shot('lan-02a-network-picker');
    await network.press('Escape');
    await page.emulateMedia({ colorScheme: 'dark' });
    await refresh.hover();
    await shot('lan-03-code-dark');
    state.lan.paired = true;
    state.lan.pairing_pending = false;
    const addDevice = page.getByRole('button', { name: '配对其他设备' });
    await addDevice.hover();
    await shot('lan-04-paired-dark');
    await page.emulateMedia({ colorScheme: 'light' });
    await shot('lan-05-paired-light');
    await addDevice.click();
    await refresh.hover();
    await qr.waitFor();
    await shot('lan-06-add-device-light');
    await page.emulateMedia({ colorScheme: 'dark' });
    await shot('lan-07-add-device-dark');
    await page.locator('.settings-lan').getByRole('button', { name: '收起' }).click();
    await page.getByRole('button', { name: '断开连接', exact: true }).click();
    const revoke = page.getByRole('dialog', { name: '断开手机连接？' });
    await revoke.waitFor();
    await shot('lan-08-revoke-dark');
    await page.emulateMedia({ colorScheme: 'light' });
    await shot('lan-09-revoke-light');
    await revoke.getByRole('button', { name: '取消' }).click();
    await page.setViewportSize({ width: 390, height: 844 });
    await setUILanguage(page, 'en');
    await page.evaluate(() => { document.documentElement.style.fontSize = '125%'; });
    await page.getByRole('button', { name: 'Pair another device' }).click();
    await page.locator('.settings-lan').evaluate(node => node.scrollIntoView({ block: 'center' }));
    await shot('lan-10-add-device-narrow');
    if (errors.length) throw new Error(errors.join('\n'));
    console.log(fileURLToPath(output));
  } finally {
    for (const cleanup of cleanups.reverse()) await cleanup();
  }
} else try {
  const { page, state, url, errors } = await settingsFixture({ after: action => cleanups.push(action) }, {
    viewport: { width: 1200, height: 920 },
  });
  const shot = async name => {
    await page.evaluate(() => document.fonts.ready.then(() => new Promise(resolve => requestAnimationFrame(resolve))));
    await page.screenshot({ path: fileURLToPath(new URL(`${name}.png`, output)), animations: 'disabled' });
  };
  const files = {
    '/choose': ['ui/desktop.html', 'text/html'], '/starting': ['ui/desktop.html', 'text/html'],
    '/desktop.css': ['ui/desktop.css', 'text/css'],
    '/desktop.js': ['ui/desktop.js', 'text/javascript'], '/window-chrome.js': ['ui/chrome.js', 'text/javascript'],
    '/Moerise.ico': ['resources/Moerise.ico', 'image/x-icon'],
  };
  await page.addInitScript(installDesktopProbe);
  await page.route(request => request.origin === url && Object.hasOwn(files, request.pathname), async route => {
    const path = new URL(route.request().url()).pathname;
    const [file, contentType] = files[path], body = await readFile(new URL(file, desktop));
    await route.fulfill({ contentType, body: path === '/window-chrome.js' ? `${body}(false, false);` : body });
  });
  await page.goto(`${url}/starting`);
  await page.mouse.move(1177, 16);
  await shot('00-starting-light-hover');
  await page.emulateMedia({ colorScheme: 'dark' });
  await page.mouse.move(20, 16);
  await page.mouse.down();
  await page.mouse.move(38, 20, { steps: 4 });
  await page.mouse.up();
  if (!await page.evaluate(() => window.desktopMessages.some(message => message.action === 'window-drag'))) {
    throw new Error('Starting page drag did not reach the desktop bridge');
  }
  await page.mouse.click(1177, 16);
  await page.waitForFunction(() => window.desktopMessages.some(message => message.action === 'window-close'));
  await shot('00-starting-dark');
  const [rememberAt, trayAt] = await page.evaluate(() => {
    const close = window.desktopMessages.find(message => message.action === 'window-close');
    window.__moeriseWindowActionHandled(close.windowActionId);
    window.__moeriseChooseClose('starting-review');
    return ['input[type="checkbox"]', 'button[value="tray"]'].map(selector => {
      const { x, y, width, height } = window.desktopShadow.querySelector(selector).getBoundingClientRect();
      return [x + width / 2, y + height / 2];
    });
  });
  await page.mouse.click(...rememberAt);
  await page.mouse.move(...trayAt);
  await shot('00a-starting-close-dark');
  await page.emulateMedia({ colorScheme: 'light' });
  await shot('00a-starting-close-light');
  await page.mouse.click(...trayAt);
  await page.waitForFunction(() => window.desktopMessages.some(message =>
    message.action === 'close-choice' && message.requestId === 'starting-review' && message.remember));
  await page.goto(`${url}/choose`);
  await page.getByRole('button', { name: /本机使用/ }).waitFor();
  await shot('01-start');

  await page.clock.setFixedTime(new Date('2026-12-07T09:30:00Z'));
  state.telemetry = true;
  state.mapData = boughFixture();
  state.notes = state.mapData.points.map((point, index) => ({
    name: point.name, pinned: index === 0 || index === 2, content: index ? `旧日的随笔 ${index}，${point.tags.join(' ')}` :
      '午后读完了那本旅行笔记。窗边的桂花刚开，合上书时想起去海边的路。\n\n#阅读 #散步',
    state: 'NORMAL', source_hash: `review-${index}`, revision: 1, create_time: new Date(Date.parse('2026-12-07T09:00:00Z') - index * 600_000).toISOString(),
    tags: index === 0 ? ['阅读', '散步'] : point.tags.map(tag => tag.replace(/^#/, '')), attachments: [],
  }));
  state.notes.push({ ...state.notes.at(-1), name: 'memos/archived-review', state: 'ARCHIVED', pinned: false,
    content: '上个月读过的那本书，还夹着一张便签。', source_hash: 'archived-review' });
  const galleryFiles = await Promise.all(['home-light.png', 'review-dark.png'].map(async name => ({
    name, mimeType: 'image/png', buffer: await readFile(new URL(`../docs/assets/${name}`, import.meta.url)),
  })));
  const notesImages = state.notes[0];
  for (const [index, file] of [{ ...galleryFiles[0], name: '窗边随笔.png' }, { ...galleryFiles[1], name: '冬日回顾.png' },
    { name: '暂不可用.png', buffer: Buffer.from('invalid image') }].entries()) {
    const id = `gallery-${index}`;
    const endpoint = `/api/app/v1/notes/${notesImages.name.split('/').at(-1)}/attachments/${id}/content`;
    notesImages.attachments.push({ name: `attachments/${id}`, filename: file.name, type: 'image/png', content_url: endpoint });
    await page.route(`**${endpoint}`, route => route.fulfill({ contentType: 'image/png', body: file.buffer }));
  }
  const tallImage = Buffer.from(await page.evaluate(() => {
    const canvas = document.createElement('canvas');
    canvas.width = 400; canvas.height = 670;
    const context = canvas.getContext('2d'), wash = context.createLinearGradient(0, 0, 400, 670);
    wash.addColorStop(0, '#d5d0c3'); wash.addColorStop(1, '#2f5d62');
    context.fillStyle = wash; context.fillRect(0, 0, 400, 670);
    return canvas.toDataURL('image/png').split(',')[1];
  }), 'base64');
  state.value.settings.embedding.enabled = true;
  state.value.secrets.embedding_api_key.configured = true;
  state.index = 'ready';
  state.tokens = [{ id: 'reading-client', name: '阅读客户端', scopes: ['notes:read'] }];
  state.trash = [{ name: 'memos/trash', content: '回收站里的旧草稿' }];
  const pushDesktop = (status = 'idle', extra = {}) => page.evaluate(({ status, extra }) => window.__moeriseDesktopState({
    mode: 'remote', remoteOrigin: 'https://notes.example.org', closeAction: '', shortcutEnabled: true,
    version: '0.6.2', update: { status, latestVersion: 'v0.7.0', progress: 42,
      releaseUrl: 'https://github.com/Fermin214/Moerise/releases/tag/v0.7.0', ...extra },
  }), { status, extra });
  const popupShot = async (trigger, name) => {
    await trigger.click();
    await assertPaperPopup(trigger);
    await shot(name);
    await trigger.press('Escape');
  };
  const hoverShot = async (trigger, name) => {
    await trigger.hover();
    if (!await trigger.evaluate(node => node.matches(':hover'))) throw new Error(`Hover missed ${name}`);
    await shot(name);
  };
  const theme = page.locator('#settings-theme');
  const selectTab = id => page.locator(`#settings-tab-${id}`).click();
  await page.goto(url);
  await injectDesktopChrome(page, true);
  await page.locator('#username').waitFor();
  await shot('02-login');
  await popupShot(page.locator('.language-select'), '03-login-language-light');
  await page.emulateMedia({ colorScheme: 'dark' });
  await popupShot(page.locator('.language-select'), '04-login-language-dark');
  await page.emulateMedia({ colorScheme: 'light' });
  await page.locator('#username').fill('test'); await page.locator('#password').fill('test');
  await page.locator('#login').click();
  await page.locator('#notes article').first().waitFor();
  await pushDesktop();
  for (const name of ['窗边随笔.png', '冬日回顾.png']) {
    await page.getByAltText(name, { exact: true }).evaluate(image => image.decode());
  }
  await shot('05-home-light');
  await page.emulateMedia({ colorScheme: 'dark' });
  await shot('06-home-dark');
  const calendarTitle = page.locator('#calendar-title');
  const currentMonth = page.locator('#calendar-today');
  await calendarTitle.click();
  await shot('06a-calendar-month-dark');
  await calendarTitle.click();
  await shot('06a-calendar-year-dark');
  await page.locator('#calendar [data-year="2024"]').click();
  await shot('06a-calendar-history-month-dark');
  await page.emulateMedia({ colorScheme: 'light' });
  await shot('06a-calendar-history-month-light');
  await page.locator('#calendar [data-month="2024-05"]').click();
  await shot('06a-calendar-history-day-light');
  await currentMonth.click();
  await calendarTitle.click();
  await shot('06a-calendar-month-light');
  await calendarTitle.click();
  await shot('06a-calendar-year-light');
  await page.locator('#calendar [data-year="2026"]').click();
  await page.locator('#calendar [data-month="2026-12"]').click();
  await page.setViewportSize({ width: 390, height: 844 });
  await setUILanguage(page, 'en');
  await page.locator('#navigation-toggle').click();
  await calendarTitle.click();
  await shot('06a-calendar-month-mobile-english');
  await calendarTitle.click();
  await shot('06a-calendar-year-mobile-english');
  await page.locator('#calendar [data-year="2026"]').click();
  await page.locator('#calendar [data-month="2026-12"]').click();
  await page.locator('#navigation-close').click();
  await setUILanguage(page, 'zh-CN');
  await page.setViewportSize({ width: 1200, height: 920 });
  await page.emulateMedia({ colorScheme: 'dark' });
  const keep = page.locator('#kept-filter').getByRole('button', { name: '珍藏 2' });
  await keep.click();
  await hoverShot(keep, '06a-kept-dark-hover');
  await page.emulateMedia({ colorScheme: 'light' });
  await page.locator('#kept-filter').getByRole('button', { name: '全部' }).click();
  await page.locator('#search-toggle').click();
  const search = page.locator('#q');
  await search.waitFor();
  await shot('06b-search-focus');
  await page.emulateMedia({ forcedColors: 'active' });
  await shot('06c-search-forced-colors');
  await page.emulateMedia({ forcedColors: 'none' });
  await page.keyboard.press('Escape');
  const note = page.locator('#notes article').first();
  const lightbox = page.locator('.image-gallery[open]');
  await note.getByAltText('窗边随笔.png', { exact: true }).click();
  await lightbox.locator('img').evaluate(image => image.decode());
  await hoverShot(lightbox.getByRole('link', { name: '保存原图' }), '06e-card-gallery-light');
  await page.keyboard.press('Escape');
  await note.hover();
  await note.locator('.more').click();
  const keepAction = page.getByRole('menuitem', { name: '取消珍藏', exact: true });
  await hoverShot(keepAction, '06d-note-menu-light');
  await page.getByRole('menuitem', { name: '编辑', exact: true }).click();
  const noteEditor = page.locator('.note-edit-dialog[open]');
  await noteEditor.waitFor();
  if (await noteEditor.locator('.writing-tags').isVisible()) throw new Error('Suggestions opened upon editor focus');
  await noteEditor.locator('input[type=file]').setInputFiles([...galleryFiles,
    { name: '行间注记.txt', mimeType: 'text/plain', buffer: Buffer.from('行间注记') }]);
  await noteEditor.getByRole('button', { name: 'home-light.png', exact: true }).locator('img').evaluate(image => image.decode());
  await shot('07-note-editor');
  await page.emulateMedia({ colorScheme: 'dark' });
  await shot('07a-note-editor-dark');
  const editImage = noteEditor.getByRole('button', { name: 'home-light.png', exact: true });
  await editImage.click();
  await lightbox.locator('img').evaluate(image => image.decode());
  await hoverShot(lightbox.getByRole('button', { name: '下一张图片' }), '07a1-gallery-dark-hover');
  await page.setViewportSize({ width: 390, height: 844 });
  await page.emulateMedia({ colorScheme: 'light' });
  await setUILanguage(page, 'en');
  await page.keyboard.press('ArrowRight');
  await lightbox.locator('img').evaluate(image => image.decode());
  await shot('07a2-gallery-mobile-english');
  await page.keyboard.press('Escape');
  await hoverShot(noteEditor.getByRole('button', { name: 'Remove attachment home-light.png' }), '07a3-attachment-mobile-hover');
  await setUILanguage(page, 'zh-CN');
  await page.setViewportSize({ width: 1200, height: 920 });
  await page.emulateMedia({ colorScheme: 'dark' });

  await noteEditor.getByRole('button', { name: '插入标签' }).click();
  const suggestion = noteEditor.getByRole('option').first();
  const tags = noteEditor.locator('.writing-tags');
  await tags.waitFor();
  const tagsBounds = await tags.boundingBox();
  const toolbarBounds = await noteEditor.locator('.bar').boundingBox();
  if (tagsBounds.y + tagsBounds.height > toolbarBounds.y) throw new Error('Suggestions cover the editor toolbar');
  await hoverShot(suggestion, '07c-tag-suggestion-dark');
  await page.emulateMedia({ colorScheme: 'light' });
  await hoverShot(suggestion, '07d-tag-suggestion-light');
  await page.keyboard.press('Escape');
  await page.keyboard.press('Escape');
  const discard = page.getByRole('button', { name: '放弃修改' });
  await discard.waitFor();
  await shot('07e-edit-discard');
  await discard.click();
  await noteEditor.waitFor({ state: 'hidden' });
  await note.locator('.dlink').click();
  await page.locator('.note-actions .note-keep').waitFor();
  await hoverShot(page.locator('.note-actions .note-keep'), '07b-note-detail');
  const detail = page.locator('article.note').filter({ has: page.locator('.note-actions') });
  await page.emulateMedia({ colorScheme: 'dark' });
  await detail.getByAltText('冬日回顾.png', { exact: true }).click();
  await lightbox.locator('img').evaluate(image => image.decode());
  await hoverShot(lightbox.getByRole('button', { name: '上一张图片' }), '07b1-detail-gallery-dark');
  await page.keyboard.press('ArrowRight');
  await lightbox.getByText('图片暂时无法加载').waitFor();
  await shot('07b2-detail-gallery-unavailable');
  await page.keyboard.press('Escape');
  await page.emulateMedia({ colorScheme: 'light' });
  await page.locator('#back').click();

  const archivedNote = page.locator('#notes [data-name="memos/archived-review"]');
  await page.locator('nav a[href="/archived"]').click();
  await archivedNote.waitFor();
  await shot('07f-archive-desktop-light');
  await page.setViewportSize({ width: 390, height: 844 });
  await setUILanguage(page, 'en');
  await page.emulateMedia({ colorScheme: 'dark' });
  await shot('07g-archive-narrow-dark-en');
  await page.setViewportSize({ width: 1200, height: 920 });
  await setUILanguage(page, 'zh-CN');
  await page.emulateMedia({ colorScheme: 'light' });

  const settingsLink = page.locator('#account-settings');
  const settings = page.locator('#settings-panel-general');
  await settingsLink.click();
  await settings.locator('.settings-desktop').waitFor();
  await shot('08-settings-desktop');
  const updateRow = settings.locator('#settings-desktop-update');
  await hoverShot(updateRow.getByRole('button', { name: '检查更新' }), '08a-update-check-hover-light');
  await updateRow.getByRole('button', { name: '检查更新' }).click();
  await pushDesktop('checking');
  await shot('08b-update-checking-light');
  await pushDesktop('current');
  await shot('08b1-update-current-light');
  await pushDesktop('');
  await shot('08b2-update-idle-light');
  await pushDesktop('available');
  await updateRow.getByRole('button', { name: '更新到 v0.7.0' }).click();
  await pushDesktop('downloading');
  await page.emulateMedia({ colorScheme: 'dark' });
  await hoverShot(updateRow.getByRole('button', { name: '取消下载' }), '08c-update-downloading-dark');
  await pushDesktop('ready');
  await hoverShot(updateRow.getByRole('button', { name: '重启以完成更新' }), '08d-update-ready-dark');
  await page.setViewportSize({ width: 390, height: 844 });
  await pushDesktop('available', { error: '安装目录不可写，请从发行页面手动更新。' });
  await settings.locator('.settings-desktop > .error').scrollIntoViewIfNeeded();
  await hoverShot(updateRow.getByRole('button', { name: '打开发行页面' }), '08e-update-error-mobile-dark');
  await setUILanguage(page, 'en');
  await page.evaluate(() => { document.documentElement.style.fontSize = '125%'; });
  await pushDesktop('downloading');
  await hoverShot(updateRow.getByRole('button', { name: 'Cancel download' }), '08f-update-mobile-english');
  await page.evaluate(() => document.documentElement.style.removeProperty('font-size'));
  await setUILanguage(page, 'zh-CN');
  await page.setViewportSize({ width: 1200, height: 920 });
  await page.emulateMedia({ colorScheme: 'light' });
  await pushDesktop();
  await popupShot(theme, '09-appearance');
  await popupShot(page.locator('#settings-language'), '10-settings-language');
  await popupShot(page.locator('#settings-desktop-close'), '11-desktop-close-picker');
  await selectTab('account');
  await popupShot(page.locator('#settings-desktop-mode'), '11b-desktop-mode-picker');
  await page.locator('#view-title').click();
  await hoverShot(page.locator('#logout'), '12-sign-out-hover');
  await hoverShot(page.locator('#settings-panel-account').getByRole('button', { name: '立即同步' }), '13-sync-hover');
  await selectTab('ai');
  await shot('13b-settings-ai-desktop');
  await page.locator('#settings-panel-ai').getByRole('button', { name: /向量模型/ }).click();
  const edit = page.getByRole('dialog', { name: '向量模型' });
  const editorBounds = await edit.boundingBox();
  if (editorBounds.y < 8 || editorBounds.y + editorBounds.height > page.viewportSize().height - 8) {
    throw new Error('Settings dialog is clipped by the viewport');
  }
  await popupShot(edit.getByRole('combobox'), '14-settings-editor-picker');
  await edit.getByRole('button', { name: '关闭' }).click();

  for (const [suffix, labels] of [
    ['desktop-light-zh', ['访问令牌', '删除', '删除这个令牌？', '回收站', '永久删除', '清空回收站', '清空回收站？', '取消', '关闭']],
    ['narrow-dark-en', ['Access tokens', 'Delete', 'Delete this token?', 'Trash', 'Delete permanently', 'Empty trash', 'Empty trash?', 'Cancel', 'Close']],
  ]) {
    if (suffix === 'narrow-dark-en') {
      await page.setViewportSize({ width: 390, height: 844 });
      await page.emulateMedia({ colorScheme: 'dark' });
      await setUILanguage(page, 'en');
    }
    const [tokens, remove, removeTitle, trash, purge, empty, emptyTitle, cancel, close] = labels;
    await selectTab('general');
    await shot(`14a-general-${suffix}`);
    await selectTab('ai');
    await page.locator('#settings-panel-ai').getByRole('button', { name: tokens, exact: true }).click();
    const tokenList = page.getByRole('dialog', { name: tokens, exact: true });
    const removeToken = tokenList.getByRole('button', { name: remove, exact: true });
    await hoverShot(removeToken, `14b-tokens-${suffix}`);
    await removeToken.click();
    await shot(`14c-token-confirm-${suffix}`);
    await page.getByRole('dialog', { name: removeTitle }).getByRole('button', { name: cancel }).click();
    await tokenList.getByRole('button', { name: close, exact: true }).click();
    await selectTab('account');
    await page.locator('#settings-panel-account').getByRole('button', { name: trash, exact: true }).click();
    const trashList = page.getByRole('dialog', { name: trash, exact: true });
    await hoverShot(trashList.getByRole('button', { name: purge, exact: true }), `14d-trash-${suffix}`);
    await trashList.getByRole('button', { name: empty, exact: true }).click();
    await shot(`14e-trash-confirm-${suffix}`);
    await page.getByRole('dialog', { name: emptyTitle }).getByRole('button', { name: cancel }).click();
    await trashList.getByRole('button', { name: close, exact: true }).click();
  }
  await page.setViewportSize({ width: 1200, height: 920 });
  await page.emulateMedia({ colorScheme: 'light' });
  await setUILanguage(page, 'zh-CN');

  await selectTab('review');
  await page.getByRole('switch', { name: '开启回顾推送' }).click();
  await page.getByText('请先配置任一消息渠道').waitFor();
  await shot('15-review-channel-guidance');
  state.value.secrets.bot_token.configured = true;
  state.value.secrets.webhook_url.configured = true;
  state.value.version++;
  await page.reload();
  await injectDesktopChrome(page, true);
  await page.locator('#settings-theme').waitFor();
  await pushDesktop();
  await selectTab('review');
  await popupShot(page.locator('#settings-channel-kind'), '16-review-destination');
  await page.getByRole('button', { name: /飞书应用机器人/ }).click();
  const channelEditor = page.getByRole('dialog', { name: '飞书应用机器人' });
  await popupShot(channelEditor.getByRole('combobox', { name: '接收方式' }), '16b-channel-editor-picker');
  await channelEditor.getByRole('button', { name: '关闭', exact: true }).click();
  const destination = page.locator('#settings-channel-kind');
  const savedTelegram = page.waitForResponse(response => response.request().method() === 'PATCH' &&
    response.request().postDataJSON()?.settings?.channel?.kind === 'telegram');
  await selectPaperOption(destination, 'telegram');
  await savedTelegram;
  await page.getByText('等待建立私聊').waitFor();
  const gate = Promise.withResolvers();
  const savingFeishu = page.waitForRequest(request => request.method() === 'PATCH' &&
    request.postDataJSON()?.settings?.channel?.kind === 'feishu-webhook');
  state.hold = gate.promise;
  try {
    await selectPaperOption(destination, 'feishu-webhook');
    await savingFeishu;
    await page.locator('nav a[href="/"]').click();
    await page.locator('#settings-page').waitFor({ state: 'detached' });
    await settingsLink.click();
    await selectTab('review');
    await shot('16c-review-reopened-pending-destination');
    await page.getByRole('switch', { name: '开启回顾推送' }).check();
  } finally {
    state.hold = null;
    gate.resolve();
  }
  await page.getByText('最近发送记录', { exact: true }).waitFor();
  await shot('16d-review-enabled-after-reopening');
  const channelSummary = page.locator('.settings-channels > summary');
  if (await channelSummary.evaluate(node => node.parentElement.open)) await channelSummary.scrollIntoViewIfNeeded();
  else await channelSummary.click();
  await shot('16e-review-channels-light');
  await selectTab('account');
  await shot('17-account-data-light');
  await page.getByRole('button', { name: '查看诊断摘要' }).click();
  await shot('17a-diagnostics-desktop-light');
  await page.getByRole('dialog', { name: '诊断摘要' }).getByRole('button', { name: '关闭', exact: true }).click();
  await selectTab('general');
  await selectPaperOption(theme, 'dark');
  await selectTab('account');
  await shot('18-account-data-dark');
  await setUILanguage(page, 'en');
  await page.setViewportSize({ width: 390, height: 844 });
  await page.getByRole('button', { name: 'View diagnostic summary' }).click();
  await shot('18a-diagnostics-narrow-dark-en');
  await page.getByRole('dialog', { name: 'Diagnostic summary' }).getByRole('button', { name: 'Close' }).click();
  await selectTab('review');
  await shot('18b-review-narrow-dark-en');
  await page.setViewportSize({ width: 1200, height: 920 });
  await setUILanguage(page, 'zh-CN');
  await page.evaluate(() => window.__moeriseChooseClose('ui-review'));
  await page.waitForFunction(() => window.desktopShadow.querySelector('dialog:modal'));
  await shot('19-close-dialog-dark');
  await page.keyboard.press('Escape');
  await selectTab('general');
  await selectPaperOption(theme, 'light');
  await page.locator('nav a[href="/map"]').click();
  await page.locator('#map-field[data-rendered="true"]').waitFor();
  await page.locator('.snackbar').waitFor({ state: 'hidden' });
  await page.setViewportSize({ width: 1080, height: 680 });
  await shot('20-bough');
  const field = page.locator('#map-field');
  const reader = page.locator('.map-reader');
  const more = reader.getByRole('button', { name: '更多操作' });
  async function openReader() {
    await field.press('Tab');
    await page.keyboard.press('Enter');
    await reader.locator('.map-note').waitFor();
  }
  async function shotFullscreenGallery(name) {
    const fullscreen = page.getByRole('button', { name: '全屏预览' });
    await fullscreen.click();
    const map = page.locator('.map-page:fullscreen');
    await map.waitFor();
    await reader.getByAltText('窗边随笔.png', { exact: true }).click();
    await lightbox.locator('img').evaluate(image => image.decode());
    await hoverShot(lightbox.getByRole('button', { name: '下一张图片' }), `${name}-open`);
    await page.keyboard.press('Escape');
    await lightbox.waitFor({ state: 'detached' });
    await map.locator('.map-reader').waitFor();
    await shot(`${name}-closed`);
    await fullscreen.click();
    await map.waitFor({ state: 'hidden' });
  }
  async function shotFullscreenConflict(name) {
    const fullscreen = page.getByRole('button', { name: '全屏预览' });
    await fullscreen.click();
    const map = page.locator('.map-page:fullscreen');
    await map.waitFor();
    await page.route('**/api/app/v1/notes/n0', route => route.fulfill({
      status: 409, json: { error: { code: 'SOURCE_CHANGED' } },
    }), { times: 1 });
    await more.click();
    await reader.getByRole('menuitem', { name: '取消珍藏', exact: true }).click();
    const refresh = map.locator('.snackbar').getByRole('button', { name: '刷新笔记' });
    await hoverShot(refresh, name);
    await refresh.click();
    await fullscreen.click();
    await map.waitFor({ state: 'hidden' });
  }
  await openReader();
  const floating = await reader.boundingBox();
  const canvas = await field.boundingBox();
  if (floating.y >= canvas.y + 60 || floating.x <= canvas.x + canvas.width / 2) throw new Error('Reader did not float at 1080px');
  await shot('20a-bough-reader-light');
  await more.click();
  const walk = reader.getByRole('menuitem', { name: '从这里漫步' });
  await hoverShot(walk, '20b-bough-menu-light');
  await page.keyboard.press('Escape');
  await shotFullscreenGallery('20b0-bough-gallery-light');
  await shotFullscreenConflict('20b1-bough-fullscreen-conflict-light');
  await page.keyboard.press('Escape');
  await reader.waitFor({ state: 'hidden' });
  const controls = await page.locator('moerise-window').boundingBox();
  await page.mouse.move(controls.x + controls.width - 23, controls.y + 16);
  await shot('20c-desktop-close-hover');
  await page.mouse.click(controls.x + controls.width - 23, controls.y + 16);
  await page.waitForFunction(() => window.desktopMessages.at(-1).action === 'window-close');
  await page.mouse.move(controls.x + controls.width - 19, controls.y + 16);
  await shot('20d-desktop-close-before-hide');
  const closeMessages = await page.evaluate(() => {
    window.__moeriseWindowActionHandled(window.desktopMessages.at(-1)?.windowActionId);
    window.__moeriseCloseAfterPaint();
    return window.desktopMessages.length;
  });
  await page.mouse.move(controls.x + controls.width - 16, controls.y + 16);
  await page.waitForFunction(count => window.desktopMessages.length > count, closeMessages);
  await shot('20e-desktop-native-close-before-hide');
  await page.evaluate(() => {
    window.__moeriseChooseClose('ui-review');
    window.__moeriseWindowActionHandled(window.desktopMessages.at(-1)?.windowActionId);
  });
  await page.waitForFunction(() => window.desktopShadow.querySelector('dialog:modal'));
  await shot('21-close-dialog-light');
  await page.keyboard.press('Escape');
  await settingsLink.click();
  await selectPaperOption(theme, 'dark');
  await page.locator('nav a[href="/map"]').click();
  await page.locator('#map-field[data-rendered="true"]').waitFor();
  await page.locator('.snackbar').waitFor({ state: 'hidden' });
  await shot('22-bough-dark');
  await openReader();
  await shot('22a-bough-reader-dark');
  await more.click();
  await hoverShot(walk, '22b-bough-menu-dark');
  await page.keyboard.press('Escape');
  await shotFullscreenGallery('22b0-bough-gallery-dark');
  await shotFullscreenConflict('22b1-bough-fullscreen-conflict-dark');
  await page.locator('.snackbar').waitFor({ state: 'hidden' });
  await page.setViewportSize({ width: 390, height: 740 });
  await shot('22c-bough-reader-mobile');
  await more.click();
  await hoverShot(walk, '22d-bough-menu-mobile');
  state.notes.splice(0, 1);
  await page.evaluate(() => window.dispatchEvent(new Event('focus')));
  await reader.getByText('这条笔记已不存在或无法访问。').waitFor();
  await shot('22e-bough-note-removed-mobile');

  await page.setViewportSize({ width: 1200, height: 920 });
  await page.emulateMedia({ colorScheme: 'light' });
  await page.goto(`${url}/settings`);
  await selectPaperOption(theme, 'auto');
  await page.goto(url);
  await injectDesktopChrome(page, true);
  await page.locator('#notes article').first().waitFor();
  await pushDesktop();
  await page.context().setOffline(true);
  const reconnect = page.locator('#offline-reconnect');
  await hoverShot(reconnect, '23-offline-light');
  await page.emulateMedia({ colorScheme: 'dark' });
  await page.setViewportSize({ width: 390, height: 844 });
  await hoverShot(page.locator('#offline-logout'), '24-offline-mobile-dark');
  await page.context().setOffline(false);
  await page.locator('#offline-session').waitFor({ state: 'hidden' });
  await page.setViewportSize({ width: 1200, height: 920 });
  const reply = Promise.withResolvers();
  try {
    await page.route('**/api/app/v1/attachments', async route => {
      await reply.promise;
      await route.fulfill({ status: 409, json: { error: { code: 'WRITE_CONFLICT' } } });
    }, { times: 1 });
    await page.locator('#attachment-input').setInputFiles([galleryFiles[0],
      { name: '路边片段.txt', mimeType: 'text/plain', buffer: Buffer.from('路边片段') }]);
    await page.locator('#content').fill('走过街角，面包店刚开门。');
    await page.locator('#save').click();
    await page.locator('#notes article[data-saving] img').evaluate(image => image.decode());
    await shot('25-saving-dark');
    await page.emulateMedia({ colorScheme: 'light' });
    await shot('26-saving-light');
  } finally { reply.resolve(); }
  await page.locator('#create-failures').getByText('笔记内容存在冲突。').waitFor();
  const retry = page.getByRole('button', { name: '重试原提交' });
  await hoverShot(retry, '27-save-retry-hover-light');
  const retryUpload = Promise.withResolvers();
  try {
    await page.route('**/api/app/v1/attachments', async route => {
      await retryUpload.promise;
      await route.fulfill({ status: 409, json: { error: { code: 'WRITE_CONFLICT' } } });
    }, { times: 1 });
    await retry.click();
    const saving = page.locator('#notes article[data-saving]');
    await saving.locator('img').evaluate(image => image.decode());
    await shot('28-save-retry-upload-light');
    await page.emulateMedia({ colorScheme: 'dark' });
    await shot('29-save-retry-upload-dark');
  } finally { retryUpload.resolve(); }
  await retry.waitFor();
  const portrait = { name: '长幅照片.png', mimeType: 'image/png', buffer: tallImage };
  for (const { name, scheme, body, images } of [
    { name: '30-single-light', scheme: 'light', body: '留下一张长幅照片。\n\n#旅行\n\n#街景', images: [portrait] },
    { name: '31-fold-dark', scheme: 'dark', images: [portrait],
      body: Array.from({ length: 22 }, (_, index) => `第 ${index + 1} 段记下了沿途的光影。`).join('\n\n') },
    { name: '32-grid-dark', scheme: 'dark', body: '把两张图放在一起。', images: [portrait, galleryFiles[1]] },
  ]) {
    const release = Promise.withResolvers();
    const id = `shot-${name}`;
    const note = { name: `memos/${id}`, content: body, state: 'NORMAL', source_hash: id, revision: 1,
      create_time: new Date().toISOString(), tags: name.includes('single') ? ['旅行', '街景'] : [], attachments: images.map((file, index) => ({
        name: `attachments/image-${index}`, filename: file.name, type: file.mimeType,
        content_url: `/api/app/v1/notes/${id}/attachments/image-${index}/content`,
      })) };
    for (const [index, item] of note.attachments.entries()) {
      await page.route(`**${item.content_url}`, route => route.fulfill({ contentType: item.type, body: images[index].buffer }));
    }
    await page.route('**/api/app/v1/attachments', route => route.fulfill({ status: 201, json: { token: 'shot-image' } }));
    const noteRoute = async route => {
      if (route.request().method() !== 'POST') return route.fallback();
      await release.promise;
      state.notes.unshift(note);
      await route.fulfill({ status: 201, json: note });
    };
    await page.route('**/api/app/v1/notes', noteRoute);
    try {
      await page.emulateMedia({ colorScheme: scheme });
      await page.locator('#attachment-input').setInputFiles(images);
      await page.locator('#content').fill(body);
      await page.locator('#save').click();
      const pending = page.locator('#notes article[data-saving]');
      const saved = page.locator(`#notes article[data-name="${note.name}"]`);
      const cardShot = async (card, phase) => {
        for (const image of await card.locator('.attachment-list img').all()) await image.evaluate(node => node.decode());
        await card.screenshot({ path: fileURLToPath(new URL(`${name}-${phase}.png`, output)), animations: 'disabled' });
      };
      await pending.locator('.attachment-list img').first().waitFor();
      await cardShot(pending, 'saving');
      release.resolve();
      await saved.locator('.attachment-list img').first().waitFor();
      const expand = saved.getByRole('button', { name: '展开', exact: true });
      if (name.includes('fold')) await expand.hover();
      await cardShot(saved, 'saved');
      if (name.includes('fold')) {
        await expand.click();
        await cardShot(saved, 'expanded');
        const image = '![长幅照片](/file/attachments/image-0/photo.png)';
        const steps = `3. 到街角停一停\n4. ${image}\n5. 继续往前走`;
        note.content = `${steps}\n\n${image}`;
        note.source_hash += '-short';
        note.revision++;
        await page.reload();
        await saved.getByAltText('长幅照片', { exact: true }).last().evaluate(node => node.decode());
        await cardShot(saved, 'inline-short');
        note.content = `先走过几段老街。\n\n这是途中记下的照片和路线。\n\n${steps}\n\n${body}\n\n${image}`;
        note.source_hash += '-long';
        note.revision++;
        await page.reload();
        await expand.hover();
        await cardShot(saved, 'inline-collapsed');
        await expand.click();
        await cardShot(saved, 'inline-expanded');
      }
    } finally {
      release.resolve();
      await page.unroute('**/api/app/v1/notes', noteRoute);
    }
  }
  state.notes.unshift({ name: 'memos/writing-polish', source_hash: 'writing-polish', revision: 1, state: 'NORMAL',
    create_time: '2026-12-07T09:15:00Z', tags: ['摘录'], attachments: [],
    content: '  > 把走过的路读成一段风景。\n  >\n  > 再留一行给明天。\n\n- [ ] 重读 ==河岸一节==\n- [x] 记下书名\n\n---\n\n参见 https://example.org/notes。\n窗边随手摘录#摘录',
  });
  await page.goto(`${url}/?${new URLSearchParams({ tag: '摘录' })}`);
  await page.locator('#filters .fc').getByText('#摘录').waitFor();
  await page.locator('#notes [data-name="memos/writing-polish"] mark').waitFor();
  await page.mouse.move(0, 0);
  const desktopViewport = page.viewportSize();
  for (const [size, viewport] of [['wide', desktopViewport], ['narrow', { width: 390, height: 844 }]]) {
    await page.setViewportSize(viewport);
    for (const scheme of ['light', 'dark']) {
      await page.emulateMedia({ colorScheme: scheme });
      await shot(`33-writing-polish-${size}-${scheme}`);
    }
  }
  if (errors.length) throw new Error(errors.join('\n'));
  console.log(fileURLToPath(output));
} finally {
  for (const cleanup of cleanups.reverse()) await cleanup();
}
