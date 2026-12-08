import { l } from './i18n.js';

export function sessionOwner(value) {
  return value ? `${value.instance_id || ''}\0${value.user.name}` : null;
}

export function createClient({ generation, session, onSession, onOwnerChange, onUnauthorized, canRequest = () => true }) {
  const controllers = new Set();
  let passwordChange = null, passwordRevision = 0;
  const stale = expected => {
    if (expected !== generation()) throw new DOMException('Stale request', 'AbortError');
  };
  async function request(path, { method = 'GET', body, file, headers = {}, controller = new AbortController(), maxBytes, timeout = 65_000, priority } = {}) {
    const expected = generation();
    controllers.add(controller);
    let timedOut = false;
    const timer = timeout ? setTimeout(() => { timedOut = true; controller.abort(); }, timeout) : null;
    try {
      const response = await fetch(`/api/app/v1${path}`, {
        method, credentials: 'same-origin', cache: 'no-store', redirect: 'error',
        headers: { Accept: 'application/json', ...(body === undefined ? {} : { 'Content-Type': 'application/json' }), ...headers },
        body: file ?? (body === undefined ? undefined : JSON.stringify(body)), signal: controller.signal, priority,
      });
      stale(expected);
      let data = null;
      if (response.ok && maxBytes) {
        const reader = response.body.getReader(), decoder = new TextDecoder();
        let total = 0, text = '';
        for (;;) {
          const chunk = await reader.read();
          if (chunk.done) break;
          total += chunk.value.byteLength;
          if (total > maxBytes) { await reader.cancel(); throw new DOMException('Prefetch limit', 'AbortError'); }
          text += decoder.decode(chunk.value, { stream: true });
        }
        data = JSON.parse(text + decoder.decode());
      } else if (response.status !== 204) {
        if (response.ok) data = await response.json();
        else data = await response.json().catch(() => null);
      }
      stale(expected);
      if (!response.ok) {
        const failure = data?.error || {};
        throw Object.assign(new Error(failure.message || l("请求失败，请重试。")), {
          code: failure.code || 'HTTP_ERROR', status: response.status,
          retryable: failure.retryable === true, requestId: failure.request_id,
          positions: Array.isArray(failure.positions) ? failure.positions.filter(Number.isInteger) : [],
          changed_names: Array.isArray(failure.changed_names) ? failure.changed_names.filter(name => typeof name === 'string') : [],
        });
      }
      return data;
    } catch (err) {
      stale(expected);
      if (timedOut) throw Object.assign(new Error('Request timed out'), { code: 'REQUEST_TIMEOUT', retryable: true });
      if (err.name === 'AbortError' || err.code) throw err;
      throw Object.assign(new Error('Network request failed'), { code: 'NETWORK_ERROR', retryable: true });
    } finally {
      clearTimeout(timer);
      controllers.delete(controller);
    }
  }
  async function renewCSRF() {
    const owner = sessionOwner(session());
    const revision = passwordRevision;
    const value = validIdentity(await request('/session'));
    if (revision !== passwordRevision) return session().csrf_token;
    if (!owner || owner !== sessionOwner(value)) {
      onOwnerChange();
      throw new DOMException('Session changed', 'AbortError');
    }
    onSession(value);
    return value.csrf_token;
  }
  async function sendSessionRequest(path, options) {
    const expected = generation();
    const headers = { ...options.headers, 'X-CSRF-Token': session()?.csrf_token };
    try { return await request(path, { ...options, headers }); }
    catch (err) {
      if (err.code !== 'CSRF_REJECTED' || (path === '/session' && options.method === 'DELETE')) throw err;
      stale(expected);
      const token = await renewCSRF();
      stale(expected);
      return request(path, { ...options, headers: { ...headers, 'X-CSRF-Token': token } });
    }
  }
  async function sessionRequest(path, options = {}) {
    if (!canRequest()) throw Object.assign(new Error('Session unavailable'), { code: 'SESSION_READ_ONLY' });
    const expected = generation(), revision = passwordRevision;
    try {
      try { return await sendSessionRequest(path, options); }
      catch (err) {
        if (err.status !== 401) throw err;
        await passwordChange?.catch(() => {});
        stale(expected);
        if (revision === passwordRevision) throw err;
        options.controller?.signal.throwIfAborted();
        if (!options.method || options.method === 'GET') return await sendSessionRequest(path, options);
        throw Object.assign(new Error('Session renewed'), { code: 'SESSION_RENEWED' });
      }
    } catch (err) {
      if (err.status === 401 && generation() === expected) onUnauthorized?.(err);
      throw err;
    }
  }
  function changePassword(body, controller) {
    const options = { method: 'POST', body, controller };
    if (!session()?.desktop_local) return sessionRequest('/account/password', options);
    const expected = generation();
    passwordChange = sendSessionRequest('/account/password', options).then(data => {
      stale(expected);
      const value = validIdentity(data);
      passwordRevision++;
      onSession(value);
      return value;
    }).finally(() => {
      if (expected === generation()) passwordChange = null;
    });
    return passwordChange;
  }
  async function writeNote(path, method, attempt, tokens) {
    const expected = generation();
    const headers = { 'Idempotency-Key': attempt.key };
    let renewed = false;
    for (;;) {
      for (const [index, file] of attempt.attachments.entries()) {
        if (tokens[index]) continue;
        const form = new FormData();
        form.append('file', file);
        const upload = await sessionRequest('/attachments', {
          method: 'POST', file: form, timeout: 0, headers: { 'X-Attachment-Filename': encodeURIComponent(file.name) },
        });
        stale(expected);
        if (typeof upload?.token !== 'string' || !upload.token) {
          throw Object.assign(new Error('Invalid attachment upload response'), { code: 'NOTE_SAVE_UNCONFIRMED' });
        }
        tokens[index] = upload.token;
      }
      const body = tokens.length ? { ...attempt.body, uploaded_attachments: tokens.map(token => ({ token })) } : attempt.body;
      try { return await sessionRequest(path, { method, body, headers }); }
      catch (err) {
        stale(expected);
        if (err.code !== 'ATTACHMENT_UPLOAD_EXPIRED' || !err.positions.some(index => tokens[index])) throw err;
        for (const index of err.positions) if (tokens[index]) tokens[index] = null;
        if (renewed) throw err;
        renewed = true;
      }
    }
  }
  return {
    request, sessionRequest, changePassword, renewCSRF, writeNote,
    cancel() {
      passwordChange = null;
      for (const controller of controllers) controller.abort();
      controllers.clear();
    },
  };
}

export function validIdentity(value) {
  if (!value?.user?.name || !value.csrf_token ||
      (value.stargazing_enabled !== undefined && typeof value.stargazing_enabled !== 'boolean')) {
    throw Object.assign(new Error('Invalid session response'), { code: 'SESSION_RESPONSE_INVALID' });
  }
  return value;
}
