((remote, maximized) => {
  const root = document.documentElement;
  if (window.__moeriseWindowMaximized) {
    window.__moeriseWindowMaximized(maximized);
    return;
  }
  root.dataset.desktopFrameless = '1';
  if (remote) root.dataset.desktopRemote = '1';

  const post = (action, payload = {}) => window.chrome.webview.postMessage(JSON.stringify({ action, ...payload }));
  const host = document.createElement('moerise-window');
  const shadow = host.attachShadow({ mode: 'closed' });
  const sheet = new CSSStyleSheet();
  sheet.replaceSync(`
    :host {
      position: fixed; z-index: 2147483647; top: 0; right: 0; pointer-events: none;
      color: var(--window-ink, #1f1e1c);
      font: .9375rem/1.6 'PingFang SC','Noto Sans SC','Hiragino Sans GB','Microsoft YaHei',sans-serif;
    }
    :host([dark]) {
      --window-ink: #e3e0d8; --window-muted: #a6a299; --window-accent: #73acae; --window-on-accent: #161614;
      --window-sheet: #262521; --window-line: rgb(235 230 218 / .08); --window-shadow: 0 8px 24px rgb(10 10 9 / .3);
      --window-scrim: rgb(10 10 9 / .52); --window-heading: 500; --window-danger: #ffaaa2; color-scheme: dark;
    }
    :host(:not([dark])) { color-scheme: light; }
    .controls { display: flex; pointer-events: auto; background: transparent; }
    .controls[popover] {
      position: fixed; inset: 0 0 auto auto; margin: 0; padding: 0; border: 0;
      color: inherit;
    }
    button { font: inherit; color: inherit; border: 0; background: transparent; cursor: pointer; }
    button:focus-visible, input:focus-visible { outline: 2px solid var(--window-accent, #2f5d62); outline-offset: -2px; }
    .change-server {
      position: fixed; inset-block-start: var(--desktop-auth-top); inset-inline-start: max(16px, env(safe-area-inset-left));
      block-size: 44px; padding: 0 8px; border-radius: 8px; pointer-events: auto;
      font: var(--desktop-auth-font); color: var(--window-muted, #68645e);
    }
    .change-server:hover { color: var(--window-ink, #1f1e1c); background: color-mix(in srgb, currentColor 7%, transparent); }
    .change-server:disabled { opacity: .65; cursor: default; }
    .controls button { display: grid; place-items: center; width: 46px; height: 32px; padding: 0; border: 0; }
    .controls:not(.dormant) button:hover { background: color-mix(in srgb, currentColor 9%, transparent); }
    .controls:not(.dormant) button:last-child:hover { background: #a63833; color: #fff; }
    svg { width: 14px; height: 14px; fill: none; stroke: currentColor; }
    dialog {
      box-sizing: border-box; width: min(390px, calc(100% - 32px)); padding: 24px; border-radius: 14px;
      border: 1px solid var(--window-line, #e4e1d8); color: inherit;
      background: var(--window-sheet, #fcfbf8); box-shadow: var(--window-shadow, 0 8px 24px rgb(31 30 28 / .08)); pointer-events: auto;
    }
    dialog:modal { overscroll-behavior: contain; }
    dialog::backdrop { background: var(--window-scrim, rgb(31 30 28 / .32)); overflow: hidden; overscroll-behavior: contain; }
    h1 { font-size: 1rem; font-weight: var(--window-heading, 600); margin: 0 0 12px; }
    label { display: flex; align-items: center; gap: 8px; min-height: 44px; color: var(--window-muted, #68645e); cursor: pointer; }
    input { accent-color: var(--window-accent, #2f5d62); margin: 0; }
    .actions { display: grid; grid-auto-flow: column; grid-auto-columns: minmax(0, 1fr); gap: 10px; margin-block-start: 16px; }
    .actions button {
      display: inline-flex; align-items: center; justify-content: center;
      min-height: 44px; padding: 0 16px; border-radius: 10px; font-weight: 500; white-space: nowrap;
    }
    .actions [value="quit"] { border: 1px solid var(--window-line, #e4e1d8); }
    .actions [value="quit"]:hover {
      border-color: color-mix(in srgb, var(--window-danger, #b42318) 28%, transparent);
      color: var(--window-danger, #b42318); background: color-mix(in srgb, currentColor 8%, transparent);
    }
    .actions [value="tray"] { background: var(--window-accent, #2f5d62); color: var(--window-on-accent, white); }
    .actions [value="tray"]:hover { background: color-mix(in srgb, var(--window-accent, #2f5d62) 88%, var(--window-ink, #1f1e1c)); }
    .actions [value="tray"]:focus-visible { outline-offset: 3px; }
  `);
  shadow.adoptedStyleSheets = [sheet];
  const pageSheet = new CSSStyleSheet();
  pageSheet.replaceSync(`
    html[data-desktop-frameless="1"] {
      --desktop-auth-top: calc(40px + env(safe-area-inset-top));
      --desktop-auth-font: .875rem var(--font-body, 'PingFang SC','Noto Sans SC','Hiragino Sans GB','Microsoft YaHei',sans-serif);
    }
    html[data-desktop-frameless="1"] #auth.memos-auth > .language-select {
      inset-block-start: var(--desktop-auth-top); block-size: 44px; padding: 0 8px;
      border: 0; background: transparent; border-radius: 8px; font: var(--desktop-auth-font); color: var(--muted, #68645e);
    }
    html[data-desktop-frameless="1"] #auth.memos-auth > .language-select:hover {
      color: var(--ink, #1f1e1c); background: color-mix(in srgb, currentColor 7%, transparent);
    }
    html[data-desktop-remote="1"] #auth > #change-server { display: none; }
  `);
  document.adoptedStyleSheets = [...document.adoptedStyleSheets, pageSheet];
  const changeServer = document.createElement('button');
  changeServer.type = 'button';
  changeServer.id = 'desktop-change-server';
  changeServer.className = 'change-server';
  changeServer.addEventListener('click', () => post('change-server'));
  const visible = element => {
    if (!element || element.hidden || !element.getClientRects().length) return false;
    return getComputedStyle(element).visibility === 'visible';
  };
  let desktopState;
  const desktopBridge = Object.freeze({
    getState: () => ({ ...desktopState }),
    useLocal: () => post('desktop-use-local'),
    chooseServer: () => post('desktop-choose-server'),
    setCloseAction: closeAction => {
      if (['', 'tray', 'quit'].includes(closeAction)) post('desktop-close-action', { closeAction });
    },
    setShortcut: shortcutEnabled => {
      if (typeof shortcutEnabled === 'boolean') post('desktop-shortcut', { shortcutEnabled });
    },
    openDataDir: () => post('desktop-open-data-dir'),
    checkUpdate: () => post('desktop-check-update'),
    installUpdate: () => post('desktop-install-update'),
    cancelUpdate: () => post('desktop-cancel-update'),
    openReleasePage: () => post('desktop-open-release'),
  });
  function syncDesktopBridge() {
    const bridge = desktopState && visible(document.getElementById('app')) ? desktopBridge : undefined;
    if (window.__moeriseDesktop === bridge) return false;
    if (bridge) window.__moeriseDesktop = bridge;
    else delete window.__moeriseDesktop;
    window.dispatchEvent(new Event('moerisedesktopstate'));
    return true;
  }
  window.__moeriseDesktopState = state => {
    desktopState = state;
    if (!syncDesktopBridge() && window.__moeriseDesktop) window.dispatchEvent(new Event('moerisedesktopstate'));
  };
  function syncChangeServer() {
    if (!remote) return;
    const auth = document.getElementById('auth');
    const signedOut = visible(auth) || visible(document.getElementById('login-form')) || visible(document.getElementById('setup-form'));
    if (!signedOut || visible(document.getElementById('app'))) {
      changeServer.remove();
      return;
    }
    changeServer.disabled = auth?.getAttribute('aria-busy') === 'true';
    if (!changeServer.isConnected) shadow.append(changeServer);
  }
  const controls = document.createElement('div');
  controls.className = 'controls';
  const buttons = {};
  let pendingWindowAction;
  function settleControls() {
    controls.classList.add('dormant');
    if (controls.contains(shadow.activeElement)) shadow.activeElement.blur();
  }
  function postAfterPaint(action, payload) {
    if (pendingWindowAction) return;
    const windowActionId = crypto.randomUUID();
    pendingWindowAction = windowActionId;
    settleControls();
    requestAnimationFrame(() => requestAnimationFrame(() => post(action, { ...payload, windowActionId })));
  }
  window.__moeriseCloseAfterPaint = () => postAfterPaint('window-close');
  window.__moeriseWindowActionHandled = windowActionId => {
    if (pendingWindowAction === windowActionId) pendingWindowAction = undefined;
  };
  window.addEventListener('blur', settleControls);
  document.addEventListener('visibilitychange', () => { if (document.hidden) settleControls(); });
  let pointerPosition;
  document.addEventListener('pointermove', event => {
    if (!event.isTrusted || event.pointerType !== 'mouse') return;
    const position = `${event.screenX}:${event.screenY}`;
    if (position !== pointerPosition && !pendingWindowAction && !document.hidden && document.hasFocus() && event.composedPath().includes(host)) {
      if (controls.matches(':hover')) controls.classList.remove('dormant');
    }
    pointerPosition = position;
  });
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
      else if (action === 'maximize') post('window-maximize');
      else postAfterPaint(`window-${action}`);
    });
    controls.append(button);
    buttons[action] = { button, path };
  }
  shadow.append(controls);
  const modalOpen = () => shadow.querySelector('dialog:modal');
  function placeButtons(parent, topLayer) {
    if (controls.parentNode === parent && controls.hasAttribute('popover') === topLayer) return;
    if (controls.hasAttribute('popover')) {
      controls.hidePopover();
      controls.removeAttribute('popover');
    }
    parent.append(controls);
    if (topLayer) {
      controls.popover = 'manual';
      controls.showPopover();
    }
  }
  function placeControls() {
    const closeDialog = modalOpen();
    if (closeDialog) {
      placeButtons(closeDialog, true);
      return;
    }
    const modal = [...document.querySelectorAll('dialog:modal')].at(-1);
    const parent = modal ?? document.fullscreenElement ?? document.body;
    if (host.parentNode !== parent) {
      placeButtons(shadow, false);
      parent.append(host);
    }
    placeButtons(shadow, !!modal);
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
      if (path.getAttribute('d') !== icons[icon]) path.setAttribute('d', icons[icon]);
      if (button.title !== labels[icon]) {
        button.title = labels[icon];
        button.setAttribute('aria-label', labels[icon]);
      }
    }
    changeServer.textContent = english() ? '‹ Change server' : '‹ 更换服务器';
  };
  window.__moeriseWindowMaximized = value => {
    if (maximized === value) return;
    maximized = value;
    sync();
  };
  new MutationObserver(sync).observe(root, { attributes: true, attributeFilter: ['data-theme', 'lang'] });
  scheme.addEventListener('change', sync);
  document.addEventListener('fullscreenchange', () => { placeControls(); sync(); });
  placeControls();
  new MutationObserver(records => {
    if (records.some(record => record.attributeName === 'open' || [...record.removedNodes].some(node => node.contains(host)))) {
      placeControls();
    }
    if (records.some(record => record.target === document.body || record.target.matches?.('#auth,#login-form,#setup-form,#app'))) {
      syncChangeServer();
      if (desktopState) syncDesktopBridge();
    }
  }).observe(document.body, { subtree: true, childList: true, attributes: true, attributeFilter: ['open', 'hidden', 'aria-busy'] });
  sync();
  syncChangeServer();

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

  window.__moeriseChooseClose = requestId => {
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
    tray.value = 'tray';
    tray.autofocus = true;
    tray.textContent = en ? 'Minimize to tray' : '最小化到托盘';
    const quit = document.createElement('button');
    quit.value = 'quit';
    quit.textContent = en ? 'Quit' : '直接退出';
    const label = document.createElement('label');
    const remember = document.createElement('input');
    remember.type = 'checkbox';
    label.append(remember, en ? 'Remember my choice' : '记住我的选择');
    const actions = document.createElement('div');
    actions.className = 'actions';
    actions.append(quit, tray);
    form.append(label, actions);
    dialog.append(title, form);
    dialog.addEventListener('close', () => {
      const choice = dialog.returnValue;
      dialog.returnValue = '';
      const payload = { requestId, choice, remember: remember.checked };
      placeControls();
      dialog.remove();
      if (payload.choice === 'tray') postAfterPaint('close-choice', payload);
      else post('close-choice', payload);
    }, { once: true });
    shadow.append(dialog);
    dialog.showModal();
    placeControls();
  };
})
