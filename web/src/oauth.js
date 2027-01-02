import { button, el } from './dom.js';
import { errorMessage } from './errors.js';
import { l, setText } from './i18n.js';

const scopeLabels = {
  'notes:read': l("阅读笔记"),
  'reviews:read': l("阅读回顾"),
  'notes:create': l("创建笔记"),
  'notes:organize': l("整理笔记"),
  'notes:edit': l("编辑正文"),
};

export function startOAuthAuthorize({
  $,
  request,
  authControls,
  showError,
  loginReady,
  updateLoginButton,
  readCapabilities,
  setOAuthSession,
  isSignedOut,
  markSignedIn,
  hasPendingLogout,
  runPendingLogout,
}) {
  const host = $('oauth-consent');
  let runId = 0;
  let submitting = false;

  function setAuthTitle(label) {
    setText($('auth-title'), label);
  }

  function showConsentHost(visible) {
    host.hidden = !visible;
    if (!visible) host.replaceChildren();
  }

  function resetToLogin(err = null) {
    runId++;
    submitting = false;
    setOAuthSession(null);
    showConsentHost(false);
    setAuthTitle(l("登录"));
    $('retry-session').hidden = true;
    authControls({ login: true });
    showError($('auth-error'), err);
    $('username').focus();
  }

  function renderLocalError(messageText) {
    authControls({ login: false });
    $('retry-session').hidden = true;
    showError($('auth-error'), null);
    setAuthTitle(l("无法完成授权"));
    showConsentHost(true);
    const title = el('h2', 'oauth-heading', l("无法完成授权"));
    title.tabIndex = -1;
    const detail = el('p', 'sub oauth-message', messageText);
    detail.setAttribute('role', 'alert');
    const back = el('a', 'ghost oauth-back', l("‹ 返回主页"));
    back.href = '/';
    host.replaceChildren(title, detail, back);
    title.focus();
  }

  function renderConsent(session, data) {
    authControls({ login: false });
    $('retry-session').hidden = true;
    showError($('auth-error'), null);
    setAuthTitle(l("授权应用访问"));
    showConsentHost(true);

    const form = el('form', 'paper-form-stack oauth-form');
    const heading = el('h2', 'oauth-heading', l("授权应用访问"));
    heading.tabIndex = -1;
    const clientBlock = el('div', 'oauth-client');
    clientBlock.append(el('div', 'oauth-client-name', data.client_name));
    if (data.client_host === data.redirect_host) {
      clientBlock.append(el('div', 'sub oauth-client-host', l("来源与回调：{0}", { 0: data.client_host })));
    } else {
      clientBlock.append(
        el('div', 'sub oauth-client-host', l("来源：{0}", { 0: data.client_host })),
        el('div', 'sub oauth-client-host', l("回调：{0}", { 0: data.redirect_host })),
      );
    }

    const defaults = new Set(data.default_scopes || []);
    const requested = new Set(data.requested_scopes || []);
    const permissions = el('fieldset', 'settings-ai-scopes oauth-scopes');
    permissions.append(el('legend', 'sub', l("授予权限")));
    for (const scope of data.available_scopes || Object.keys(scopeLabels)) {
      if (!scopeLabels[scope]) continue;
      const row = el('label', 'settings-inline-actions oauth-scope-row');
      const check = el('input');
      check.type = 'checkbox';
      check.name = 'scopes';
      check.value = scope;
      check.checked = defaults.has(scope);
      row.append(check, el('span', '', scopeLabels[scope]));
      if (requested.has(scope) && !defaults.has(scope)) {
        row.append(el('span', 'sub oauth-requested', l("应用请求")));
      }
      permissions.append(row);
    }

    const error = el('p', 'error');
    error.setAttribute('role', 'alert');
    error.hidden = true;

    const actions = el('div', 'oauth-actions');
    const deny = button(l("拒绝"), 'secondary', () => decide('deny'));
    const allow = el('button', 'save', l("同意授权"));
    allow.type = 'submit';
    actions.append(deny, allow);

    const syncButtons = () => {
      const checked = form.querySelectorAll('input[name="scopes"]:checked').length;
      allow.disabled = submitting || checked === 0;
      deny.disabled = submitting;
    };
    form.addEventListener('input', syncButtons);

    async function decide(decision) {
      if (submitting) return;
      const scopes = decision === 'allow' ? new FormData(form).getAll('scopes') : [];
      if (decision === 'allow' && scopes.length === 0) return;
      submitting = true;
      error.hidden = true;
      syncButtons();
      try {
        const result = await request('/oauth/authorize', {
          method: 'POST',
          headers: { 'X-CSRF-Token': session.csrf_token },
          body: decision === 'allow'
            ? { raw_query: location.search, decision: 'allow', scopes }
            : { raw_query: location.search, decision: 'deny' },
        });
        if (result?.redirect_to) {
          window.location.replace(result.redirect_to);
          return;
        }
        setText(error, l("无法完成授权，请重试。"));
        error.hidden = false;
      } catch (err) {
        if (err.status === 401) {
          resetToLogin(err);
          return;
        }
        if (err.code === 'CSRF_REJECTED') {
          submitting = false;
          checkSession();
          return;
        }
        setText(error, errorMessage(err));
        error.hidden = false;
      } finally {
        submitting = false;
        syncButtons();
      }
    }

    form.addEventListener('submit', event => {
      event.preventDefault();
      decide('allow');
    });

    form.append(clientBlock, permissions, error, actions);
    syncButtons();
    host.replaceChildren(heading, form);
    heading.focus();
  }

  async function inspectWithSession(session, currentRun) {
    setOAuthSession(session);
    $('auth').hidden = false;
    $('app').hidden = true;
    authControls({ login: false });
    $('retry-session').hidden = true;
    showError($('auth-error'), null);
    setAuthTitle(l("授权应用访问"));
    showConsentHost(true);
    const loading = el('p', 'sub oauth-loading', l("正在验证授权请求…"));
    loading.setAttribute('role', 'status');
    host.replaceChildren(loading);
    try {
      const data = await request('/oauth/inspect', {
        method: 'POST',
        headers: { 'X-CSRF-Token': session.csrf_token },
        body: { raw_query: location.search },
      });
      if (currentRun !== runId) return;
      renderConsent(session, data);
    } catch (err) {
      if (currentRun !== runId || err.name === 'AbortError') return;
      if (err.status === 401) {
        resetToLogin(err);
        return;
      }
      if (err.code === 'CSRF_REJECTED') {
        checkSession();
        return;
      }
      if (err.status === 404) {
        renderLocalError(l("当前实例未启用 OAuth 授权。"));
        return;
      }
      renderLocalError(errorMessage(err));
    }
  }

  async function checkSession() {
    if (hasPendingLogout?.()) {
      setAuthTitle(l("登录"));
      showConsentHost(false);
      return runPendingLogout();
    }
    const currentRun = ++runId;
    submitting = false;
    $('app').hidden = true;
    $('auth').hidden = false;
    setAuthTitle(l("登录"));
    showConsentHost(false);
    if (isSignedOut?.()) {
      authControls({ login: true });
      showError($('auth-error'), null);
      $('retry-session').hidden = true;
      return;
    }
    authControls({ busy: true, login: false });
    showError($('auth-error'), null);
    try {
      const session = await request('/session', { timeout: 8_000 });
      if (currentRun !== runId) return;
      await inspectWithSession(session, currentRun);
    } catch (err) {
      if (currentRun !== runId || err.name === 'AbortError') return;
      let capabilities;
      if (err.status === 401 || err.status === 503) {
        try { capabilities = await readCapabilities(4_000); }
        catch {}
      }
      if (currentRun !== runId) return;
      if (capabilities?.setup_required) {
        authControls({ setup: true });
        return;
      }
      if (capabilities?.notes === 'migrating_from_memos') {
        authControls({ login: false });
        showError($('auth-error'), { code: 'MIGRATING_FROM_MEMOS' });
        return;
      }
      const needsRetry = err.status !== 401;
      authControls({ login: !needsRetry });
      showError($('auth-error'), needsRetry ? err : null);
      $('retry-session').hidden = !needsRetry;
    }
  }

  $('login-form').addEventListener('submit', async event => {
    event.preventDefault();
    if (submitting || hasPendingLogout?.() || !loginReady()) return;
    const currentRun = ++runId;
    authControls({ busy: true });
    showError($('auth-error'), null);
    const body = { username: $('username').value.trim(), password: $('password').value };
    try {
      const session = await request('/session', { method: 'POST', body });
      if (currentRun !== runId) return;
      markSignedIn?.();
      $('password').value = '';
      updateLoginButton();
      await inspectWithSession(session, currentRun);
    } catch (err) {
      if (currentRun !== runId || err.name === 'AbortError') return;
      authControls({ login: true });
      showError($('auth-error'), err);
      $('password').focus();
    } finally {
      body.password = '';
    }
  });

  $('setup-form').addEventListener('submit', async event => {
    event.preventDefault();
    const currentRun = ++runId;
    const body = Object.fromEntries(new FormData(event.currentTarget));
    authControls({ busy: true, setup: true });
    showError($('auth-error'), null);
    let claimed = false;
    try {
      await request('/setup', { method: 'POST', body });
      claimed = true;
      $('setup-form').reset();
      $('username').value = body.username;
      const session = await request('/session', { method: 'POST', body: { username: body.username, password: body.password } });
      if (currentRun !== runId) return;
      markSignedIn?.();
      await inspectWithSession(session, currentRun);
    } catch (err) {
      if (currentRun !== runId || err.name === 'AbortError') return;
      authControls({ setup: !claimed });
      showError($('auth-error'), err);
    } finally {
      body.password = body.setup_token = '';
    }
  });

  $('retry-session').addEventListener('click', checkSession);
  window.addEventListener('pageshow', event => { if (event.persisted) checkSession(); });
  checkSession();
  return {
    handleSignOut(signedOut) {
      resetToLogin(signedOut ? null : { code: 'SESSION_UNAUTHORIZED' });
    },
  };
}
