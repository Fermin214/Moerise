((remote, maximized) => {
  const root = document.documentElement;
  if (root.dataset.desktopFrameless === '1') return;
  root.dataset.desktopFrameless = '1';
  if (remote) root.dataset.desktopRemote = '1';

  const post = (action, payload = {}) => window.chrome.webview.postMessage(JSON.stringify({ action, ...payload }));
  const host = document.createElement('moerise-window');
  const shadow = host.attachShadow({ mode: 'closed' });
  const sheet = new CSSStyleSheet();
  sheet.replaceSync(`
    :host {
      position: fixed; z-index: 2147483647; top: 0; right: 0; pointer-events: none;
      color: var(--window-ink, #1f1e1c); font: 14px/1.5 system-ui, sans-serif;
    }
    :host([dark]) { --window-ink: #e3e0d8; --window-paper: #161614; --window-accent: #73acae; color-scheme: dark; }
    :host(:not([dark])) { color-scheme: light; }
    .controls { display: flex; pointer-events: auto; background: var(--window-paper, #f7f6f2); }
    .controls[popover] {
      position: fixed; inset: 0 0 auto auto; margin: 0; padding: 0; border: 0;
      color: inherit;
    }
    button { font: inherit; color: inherit; background: transparent; cursor: pointer; }
    button:focus-visible, input:focus-visible { outline: 2px solid var(--window-accent, #2f5d62); outline-offset: -2px; }
    .controls button { display: grid; place-items: center; width: 46px; height: 32px; padding: 0; border: 0; }
    .controls button:hover { background: color-mix(in srgb, currentColor 9%, transparent); }
    .controls button:last-child:hover { background: #a63833; color: #fff; }
    svg { width: 14px; height: 14px; fill: none; stroke: currentColor; }
    dialog {
      box-sizing: border-box; width: min(390px, calc(100% - 48px)); padding: 24px; border-radius: 16px;
      border: 1px solid color-mix(in srgb, currentColor 18%, transparent); color: inherit;
      background: var(--window-paper, #f7f6f2); box-shadow: 0 16px 56px #0003; pointer-events: auto;
    }
    dialog:modal { overscroll-behavior: contain; }
    dialog::backdrop { background: #0005; overflow: hidden; overscroll-behavior: contain; }
    h1 { font-size: 18px; font-weight: 600; margin: 0 0 20px; }
    label { display: flex; align-items: center; gap: 8px; min-height: 44px; cursor: pointer; }
    input { accent-color: var(--window-accent, #2f5d62); margin: 0; }
    .choice {
      display: block; text-align: start; width: 100%; min-height: 44px; margin-block: 6px; padding: 9px 12px;
      border-radius: 8px; border: 1px solid color-mix(in srgb, currentColor 18%, transparent);
    }
    .choice:hover { background: color-mix(in srgb, currentColor 7%, transparent); }
    small { display: block; opacity: .8; }
  `);
  shadow.adoptedStyleSheets = [sheet];
  const controls = document.createElement('div');
  controls.className = 'controls';
  const buttons = {};
  const icons = {
    minimize: 'M2 7.5h10',
    maximize: 'M2.5 2.5h9v9h-9z',
    restore: 'M2.5 5.5h6v6h-6z M5.5 5.5v-3h6v6h-3',
    close: 'm3 3 8 8m0-8-8 8',
  };
  for (const action of ['minimize', 'maximize', 'close']) {
    const button = document.createElement('button');
    button.type = 'button';
    const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
    svg.setAttribute('viewBox', '0 0 14 14');
    svg.setAttribute('aria-hidden', 'true');
    const path = document.createElementNS(svg.namespaceURI, 'path');
    svg.append(path);
    button.append(svg);
    button.addEventListener('click', () => {
      if (action === 'maximize' && document.fullscreenElement) document.exitFullscreen().catch(() => {});
      else post(`window-${action}`);
    });
    controls.append(button);
    buttons[action] = { button, path };
  }
  shadow.append(controls);
  const modalOpen = () => shadow.querySelector('dialog:modal');
  function placeControls() {
    if (modalOpen()) return;
    const modal = [...document.querySelectorAll('dialog:modal')].at(-1);
    const parent = modal ?? document.fullscreenElement ?? document.body;
    if (host.parentNode === parent) return;
    if (controls.hasAttribute('popover')) {
      controls.hidePopover();
      controls.removeAttribute('popover');
    }
    parent.append(host);
    if (modal) {
      controls.popover = 'manual';
      controls.showPopover();
    }
  }

  const scheme = matchMedia('(prefers-color-scheme: dark)');
  let dark;
  const english = () => root.lang.toLowerCase().startsWith('en');
  const sync = () => {
    const theme = root.dataset.theme;
    const nextDark = theme === 'dark' || (theme !== 'light' && scheme.matches);
    if (nextDark !== dark) {
      dark = nextDark;
      host.toggleAttribute('dark', dark);
      post('theme', { dark });
    }
    const labels = english()
      ? { minimize: 'Minimize', maximize: 'Maximize', restore: 'Restore', close: 'Close' }
      : { minimize: '最小化', maximize: '最大化', restore: '还原', close: '关闭' };
    for (const [action, { button, path }] of Object.entries(buttons)) {
      const icon = action === 'maximize' && (maximized || document.fullscreenElement) ? 'restore' : action;
      path.setAttribute('d', icons[icon]);
      button.title = labels[icon];
      button.setAttribute('aria-label', labels[icon]);
    }
  };
  window.__moeriseWindowMaximized = value => { maximized = value; sync(); };
  window.__moerisePreviewTheme = value => { root.dataset.theme = value ? 'dark' : 'light'; };
  new MutationObserver(sync).observe(root, { attributes: true, attributeFilter: ['data-theme', 'lang'] });
  scheme.addEventListener('change', sync);
  document.addEventListener('fullscreenchange', () => { placeControls(); sync(); });
  placeControls();
  new MutationObserver(records => {
    if (records.some(record => record.type === 'attributes' || [...record.removedNodes].some(node => node.contains(host)))) {
      placeControls();
    }
  }).observe(document.body, { subtree: true, childList: true, attributes: true, attributeFilter: ['open'] });
  sync();

  const canDrag = event => event.isTrusted && event.button === 0 && event.clientY < 32 &&
    !document.fullscreenElement && !document.querySelector('dialog:modal') &&
    !modalOpen() && !event.composedPath().some(element => element === host ||
      element.matches?.('a,button,input,select,textarea,label,summary,[tabindex]:not([tabindex="-1"]),[role="button"],[contenteditable],.map-canvas'));
  let press;
  document.addEventListener('pointerdown', event => {
    press = canDrag(event) && event.pointerType === 'mouse' ? event : null;
  }, true);
  document.addEventListener('pointermove', event => {
    if (!press || !(event.buttons & 1) || Math.hypot(event.clientX - press.clientX, event.clientY - press.clientY) < 4) return;
    press = null;
    post('window-drag');
  }, true);
  document.addEventListener('pointerup', () => { press = null; }, true);
  document.addEventListener('pointercancel', () => { press = null; }, true);
  document.addEventListener('dblclick', event => {
    if (!canDrag(event)) return;
    event.preventDefault();
    post('window-maximize');
  }, true);

  window.__moeriseChooseClose = (requestId, shortcut) => {
    if (modalOpen()) return;
    placeControls();
    const en = english();
    const dialog = document.createElement('dialog');
    dialog.setAttribute('aria-labelledby', 'close-title');
    const title = document.createElement('h1');
    title.id = 'close-title';
    title.textContent = en ? 'Close Moerise' : '关闭 Moerise';
    const form = document.createElement('form');
    form.method = 'dialog';
    const tray = document.createElement('button');
    tray.className = 'choice';
    tray.value = 'tray';
    tray.autofocus = true;
    tray.textContent = en ? 'Minimize to tray' : '最小化到托盘';
    const hint = document.createElement('small');
    hint.textContent = en
      ? (shortcut ? 'Keeps running. Reopen with Ctrl+Alt+M.' : 'Keeps running. Reopen from the system tray.')
      : (shortcut ? '保持后台运行，可按 Ctrl+Alt+M 呼出' : '保持后台运行，可从系统托盘打开');
    tray.append(hint);
    const quit = document.createElement('button');
    quit.className = 'choice';
    quit.value = 'quit';
    quit.textContent = en ? 'Quit' : '直接退出';
    const label = document.createElement('label');
    const remember = document.createElement('input');
    remember.type = 'checkbox';
    label.append(remember, en ? 'Remember my choice' : '记住我的选择');
    form.append(tray, quit, label);
    dialog.append(title, form);
    dialog.addEventListener('close', () => {
      post('close-choice', { requestId, choice: dialog.returnValue, remember: remember.checked });
      dialog.remove();
      placeControls();
    }, { once: true });
    shadow.append(dialog);
    dialog.showModal();
  };
})
