import { el, button, icon } from './dom.js';
import { l, setText, setAttr, resolveText, languagePreference, setLanguage, locale } from './i18n.js';
import { setTheme, themePreference } from './theme.js';
import { createPaperPicker, closePaperPicker } from './picker.js';
import { createModal } from './modal.js';
import { passwordVisibility } from './forms.js';
import { privacySettings } from './privacy.js';
import { snackbar } from './snackbar.js';
import { accountNames, openAccountDialog, openDataDialog, openMobileGuide, openPasswordDialog, openTrashDialog } from './settings-data.js';
import { openTokensDialog, openRevisionsDialog } from './settings-ai.js';
import { clearLANPairing, createLANSettings } from './settings-lan.js';

const fields = {
  review: ['count', 'min_age_hours', 'recent_days', 'include_archived'],
  notifications: ['enabled', 'times'],
  embedding: ['enabled', 'provider', 'protocol', 'base_url', 'model', 'dimensions', 'send_dimensions', 'batch_size', 'timeout_seconds', 'max_concurrency', 'max_retries', 'query_instruction'],
  stargazing: ['enabled'],
  channel: ['kind', 'qq_app_id', 'app_id', 'user_open_id', 'destination', 'feishu_mode', 'webhook_images', 'webhook_app_id'],
};
const secretLabels = {
  embedding_api_key: 'Embedding API Key', qq_app_secret: 'QQ AppSecret',
  app_secret: 'App Secret', verification_token: 'Verification Token', encrypt_key: 'Encrypt Key',
  webhook_url: 'Webhook URL', webhook_secret: 'Webhook Secret', webhook_app_secret: 'Webhook App Secret',
  bot_token: 'Telegram Bot Token',
};
const channels = {
  qq: [l("QQ 私聊"), 'qq_app_secret'],
  telegram: ['Telegram', 'bot_token'],
  'feishu-app': [l("飞书应用机器人"), 'app_secret'],
  'feishu-webhook': [l("飞书群 Webhook"), 'webhook_url'],
};
const destinations = [['none', l("不推送")], ...Object.entries(channels).map(([key, [label]]) => [key, label])];
const connectionLabels = {
  disabled: l("未配置"), connecting: l("连接中"), connected: l("已连接"), disconnected: l("连接已断开"), error: l("连接失败"),
  awaiting_verification: l("等待回调验证"),
  BOT_CREDENTIALS: l("请检查机器人凭据。"), BOT_CONNECTION: l("网络连接中断。"), QQ_SESSION_LOST: l("离线期间可能有消息未收到。"),
  BOT_RATE_LIMITED: l("平台限制了请求频率。"), BOT_PROTOCOL: l("平台响应异常。"), TELEGRAM_WEBHOOK: l("外部 Webhook 已占用收件。"),
  BOT_STORAGE: l("收件记录写入失败。"), STATE_KEY_REQUIRED: l("请配置状态加密密钥。"), FEISHU_CONNECTION_ERROR: l("连接飞书失败。"),
};
const deliveryLabels = { pending: l("等待发送"), running: l("发送中"), sent: l("已发送"), failed: l("发送失败") };
const same = (left, right) => JSON.stringify(left) === JSON.stringify(right);
const fieldValue = (settings, [group, key]) => (key ? settings[group]?.[key] : settings[group]) ?? '';
const readField = ({ input, type }) => type === 'checkbox' ? input.checked :
  type === 'number' ? input.valueAsNumber : input.value.trim();

function embeddingOrigin(address) {
  try {
    const url = new URL(address);
    return ['https:', 'http:'].includes(url.protocol) ? url.origin : '';
  } catch { return ''; }
}

function invalid(message) {
  return Object.assign(new Error(resolveText(message)), { code: 'SETTINGS_INPUT_INVALID', localizedMessage: message });
}

export function buildSettingsPatch(snapshot, draft, operations = {}) {
  const settings = {}, secrets = {};
  if (!Number.isSafeInteger(snapshot.version) || snapshot.version < 1) throw invalid(l("设置版本无效，请重新加载。"));
  if (draft.timezone === null) throw invalid(l("设置不能是空值。"));
  if (draft.timezone !== undefined && draft.timezone !== snapshot.settings.timezone) settings.timezone = draft.timezone;
  for (const [group, names] of Object.entries(fields)) {
    for (const name of names) {
      const value = draft[group]?.[name];
      if (value !== undefined && !same(value, snapshot.settings[group]?.[name])) {
        if (value === null) throw invalid(l("设置不能是空值。"));
        (settings[group] ||= {})[name] = value;
      }
    }
  }
  for (const name of Object.keys(secretLabels)) {
    const operation = operations[name];
    if (!operation) continue;
    if (!['keep', 'replace', 'clear'].includes(operation.action)) throw invalid(l("请检查密钥设置。"));
    if (operation.action === 'replace') {
      const value = operation.value;
      if (typeof value !== 'string' || !value.trim() || /[*•●…]/u.test(value)) {
        throw invalid(l("请直接粘贴完整的 {0}。", { 0: secretLabels[name] }));
      }
      secrets[name] = { action: 'replace', value };
    } else {
      if (operation.value !== undefined) throw invalid(l("请检查密钥设置。"));
      secrets[name] = { action: operation.action };
    }
  }
  return { version: snapshot.version, settings, secrets };
}

function row(parent, label, control, hint = '') {
  const wrapper = el('div', 'row settings-row'), title = el('div', 'settings-label');
  const associated = control.id && control.matches('input, textarea, .paper-picker');
  const caption = el(associated ? 'label' : 'span', '', label);
  if (associated) caption.htmlFor = control.id;
  title.append(caption);
  if (hint) title.append(el('span', 'sub', hint));
  wrapper.append(title, control); parent.append(wrapper);
  if (control.matches('.paper-picker')) {
    wrapper.classList.add('settings-choice');
    wrapper.addEventListener('click', event => {
      if (!event.target.closest('button, label, [role=listbox]') && !control.disabled) {
        control.focus(); control.click();
      }
    });
  }
  return wrapper;
}

function paperField(parent, title, input, { hint, action } = {}) {
  const wrapper = el('div', 'paper-field');
  const label = el('label', '', title);
  label.htmlFor = input.id;
  wrapper.append(label, input);
  if (action) wrapper.append(action);
  if (hint) {
    const description = el('span', 'sub', hint);
    description.id = `${input.id}-hint`;
    input.setAttribute('aria-describedby', description.id);
    wrapper.append(description);
  }
  parent.append(wrapper);
  return wrapper;
}

function statusAction(parent, label, status, action) {
  const entry = row(parent, label, action, status);
  entry.classList.add('settings-status-action');
  return entry;
}

function switchInput(id, value) {
  const control = el('input', 'settings-switch');
  control.id = id; control.type = 'checkbox'; control.checked = value;
  control.setAttribute('role', 'switch');
  return control;
}

function linkedDraft(snapshot, draft, operations, target) {
  const cleared = secret => operations[secret]?.action === 'clear';
  if (cleared('embedding_api_key')) (draft.embedding ||= {}).enabled = false;
  if (cleared('webhook_app_secret')) (draft.channel ||= {}).webhook_images = false;
  if (cleared('verification_token') && (draft.channel?.feishu_mode ?? snapshot.settings.channel.feishu_mode) === 'callback' &&
      (snapshot.secrets.app_secret?.configured || operations.app_secret?.action === 'replace')) {
    if (!cleared('app_secret')) throw invalid(l("清空飞书回调令牌前，请明确选择清空 App Secret，以停用飞书应用机器人。"));
  }
  const kind = draft.channel?.kind ?? snapshot.settings.channel.kind;
  const disabled = target in channels && cleared(channels[target][1]);
  if ((kind === 'none' || disabled && kind === target) && snapshot.settings.notifications.enabled) {
    (draft.notifications ||= {}).enabled = false;
  }
}

function checksCandidate(snapshot, body, target) {
  if (target === 'embedding') return body.settings.embedding?.enabled ?? snapshot.settings.embedding.enabled;
  const primary = channels[target][1];
  return body.secrets[primary]?.action === 'replace' ||
    body.secrets[primary]?.action !== 'clear' && snapshot.secrets[primary]?.configured;
}

export function createSettingsPage({ sessionRequest, changePassword, handleFailure, onSaved = () => {}, onDirtyChange = () => {},
  confirmDiscard = () => Promise.resolve(true), sync = async () => {}, lastSync = () => null,
  getIdentity, onNotesChanged = () => {}, onPasswordChanged = () => {}, onAccountChanged = () => {} }) {
  let root, snapshot, lifecycle, editor, pageError, reload, timer, poll, unbindPrivacy, form, indexText, indexProgress, history, account, timezonePicker;
  let dataDialog, lanSection, historySection;
  const firstPages = new Map();
  let modelsVersion, modelsStatus;
  const modelsReadFailed = Symbol();
  let currentTab = 'general', queue = Promise.resolve(), pending = 0, conflict = false, reloading = null, disposed = false;
  let pendingDestination;
  let verified = false, validating = false;
  let refreshView = () => {};
  let tabs = new Map(), panels = new Map(), summaries = new Map();
  const retrying = new Set();
  const session = new AbortController();
  const hasChanges = () => !!(editor?.hasChanges() || dataDialog?.hasChanges?.());

  async function requestWhile(owner, path, options) {
    const controller = new AbortController();
    const abort = () => controller.abort();
    if (owner.signal.aborted) throw new DOMException('Settings view closed', 'AbortError');
    owner.signal.addEventListener('abort', abort, { once: true });
    try { return await sessionRequest(path, { ...options, controller }); }
    finally { owner.signal.removeEventListener('abort', abort); }
  }

  function failure(node, err) {
    if (err.name === 'AbortError') return;
    const messages = {
      SETTINGS_CONFLICT: l("设置已在其他页面更新。重新加载后再编辑。"),
      SETTINGS_BUSY: l("设置服务繁忙，请稍后重新保存。"),
      INVALID_ARGUMENT: l("设置不合法，请检查字段、时段和密钥配置。"),
      SETTINGS_INPUT_INVALID: err.localizedMessage,
      EMBEDDING_KEY_ORIGIN: l("API 地址更换了域名、协议或端口，请替换或清空密钥。"),
      EMBEDDING_AUTH: l("Embedding 密钥被拒绝，请检查密钥和模型权限。"),
      EMBEDDING_REJECTED: l("Embedding 请求被拒绝，请检查协议、地址、模型和维度。"),
      EMBEDDING_PROTOCOL: l("Embedding 返回格式或维度不符合配置。"),
      EMBEDDING_RATE_LIMITED: l("Embedding 调用受限，请稍后重试。"),
      EMBEDDING_UNAVAILABLE: l("Embedding 连接失败，请检查服务和地址。"),
      CHANNEL_AUTH: l("飞书拒绝了应用凭据，请检查 App ID 和 App Secret。"),
      MODEL_CHECK_TIMEOUT: l("连接检查超时，请稍后重试。"),
      MODEL_CHECK_PROTOCOL: l("无法读取连接检查结果，请重试。"),
      CHANNEL_CHECK_TIMEOUT: l("连接检查超时，请稍后重试。"),
    };
    node.hidden = false;
    if (messages[err.code] || connectionLabels[err.code]) setText(node, messages[err.code] || connectionLabels[err.code]);
    else handleFailure(node, err);
  }

  function markConflict() {
    conflict = true;
    stopPoll();
    resetIndexStatus();
    reload.hidden = false;
    if (editor) { editor.reload.hidden = false; editor.save.disabled = true; editor.update(); }
    failure(editor?.error || pageError, { code: 'SETTINGS_CONFLICT' });
  }

  function stopPoll() {
    clearTimeout(timer); timer = null;
    const request = poll; poll = null; request?.abort();
  }

  function hideIndexStatus() {
    if (!indexText) return;
    indexText.hidden = indexProgress.hidden = true;
    setText(indexText, '');
    indexProgress.removeAttribute('value');
    indexProgress.removeAttribute('max');
  }

  function resetIndexStatus() {
    modelsVersion = modelsStatus = undefined;
    hideIndexStatus();
  }

  const indexUpdating = () => ['waiting', 'building'].includes(modelsStatus);
  const retryIndexStatus = () => modelsStatus === modelsReadFailed || modelsStatus === 'unavailable' || indexUpdating();
  const syncLANActive = () => lanSection?.setActive?.(!!form && currentTab === 'account' && !document.hidden);

  function commit(intent, { target, valid, node = pageError, saved = () => {}, lock = () => {}, deferred = false } = {}) {
    const page = lifecycle;
    const owner = valid ? page : session;
    const active = () => !disposed && (!valid || !page.signal.aborted && valid());
    const channel = intent.draft.channel;
    if (channel?.kind !== undefined) pendingDestination = channel;
    pending++; stopPoll();
    const task = async () => {
      try {
        if (!active()) return;
        if (conflict) throw { code: 'SETTINGS_CONFLICT' };
        const { draft, operations = {} } = structuredClone(intent);
        linkedDraft(snapshot, draft, operations, target);
        const body = buildSettingsPatch(snapshot, draft, operations);
        if (!Object.keys(body.settings).length && !Object.keys(body.secrets).length) {
          saved(); return;
        }
        node.hidden = true;
        if (target && checksCandidate(snapshot, body, target)) {
          const endpoint = target === 'embedding' ? '/models/embedding/check' : '/channels/check';
          const candidate = {
            version: body.version,
            settings: target === 'embedding' ? { embedding: body.settings.embedding || {} } : { channel: body.settings.channel || {} },
            secrets: body.secrets,
            ...(target === 'embedding' ? {} : { target }),
          };
          const checked = await requestWhile(owner, endpoint, { method: 'POST', body: candidate });
          if (!active()) return;
          if (checked.version !== body.version) throw { code: 'SETTINGS_CONFLICT' };
        }
        const before = snapshot;
        lock();
        const data = await requestWhile(owner, '/settings', { method: 'PATCH', body });
        if (!active()) return;
        snapshot = data;
        if (data.version !== before.version) resetIndexStatus();
        const pushStopped = before.settings.notifications.enabled && body.settings.notifications?.enabled === false &&
          (target in channels || body.settings.channel?.kind === 'none');
        onSaved(data, before, body);
        saved();
        snackbar(pushStopped ? l("已保存，回顾推送已关闭。") : deferred ? l("已保存，次日生效。") : l("设置已保存。"));
      } catch (err) {
        if (!active()) return;
        if (err.code === 'SETTINGS_CONFLICT') {
          conflict = true;
          if (form) markConflict();
          else snackbar(l("设置已在其他页面更新。重新加载后再编辑。"));
        } else if (err.status === 401) handleFailure(node, err);
        else if (page.signal.aborted) snackbar(l("设置保存失败，请重试。"));
        else failure(node, err);
      } finally {
        if (pendingDestination === channel) pendingDestination = undefined;
        pending--;
        if (!pending && form && !disposed) { refreshView(); refresh(); }
      }
    };
    queue = queue.then(task);
    return queue;
  }

  function selectTab(id, focus = false) {
    const previous = currentTab;
    if (previous !== id) closePaperPicker();
    currentTab = id;
    for (const [key, tab] of tabs) {
      tab.classList.toggle('on', key === id);
      tab.setAttribute('aria-selected', String(key === id));
      tab.tabIndex = key === id ? 0 : -1;
      panels.get(key).hidden = key !== id;
    }
    const tab = tabs.get(id);
    if (focus) tab.focus({ preventScroll: true });
    tab.scrollIntoView({ block: 'nearest', inline: 'nearest' });
    if (previous !== id) stopPoll();
    syncLANActive();
    refresh();
  }

  function entryRow(parent, title, edit) {
    const info = el('span', 'sub');
    const entry = button('', 'row settings-row settings-entry', edit);
    const value = el('span', 'settings-value');
    value.append(info);
    entry.append(el('span', '', title), value);
    parent.append(entry);
    return entry;
  }

  function summary(parent, title, text, edit) {
    const info = entryRow(parent, title, edit).querySelector('.sub');
    summaries.set(info, text);
    return info;
  }

  function disclosure(parent, title) {
    const details = el('details', 'settings-advanced');
    const summary = el('summary', '', title);
    summary.append(icon('M6 9l6 6 6-6'));
    details.append(summary);
    parent.append(details);
    return details;
  }

  const passwordAction = () => getIdentity()?.desktop_local === true && getIdentity().password_configured === false
    ? l("设置访问密码") : l("修改密码");

  function openData(open) {
    if (dataDialog) return;
    dataDialog = open({ root, sessionRequest, changePassword, identity: getIdentity(), onClose: () => { dataDialog = null; },
      onDirtyChange, onAccountChanged, onPasswordChanged, onDataChanged: onNotesChanged, firstPages, handleFailure });
  }

  function updateAccount() {
    if (!account) return;
    const entry = account.querySelector('#settings-account-names');
    entry.disabled = !verified;
    setText(entry.querySelector('.sub'), accountNames(getIdentity()).display_name);
    setText(account.querySelector('#settings-password > span'), passwordAction());
  }

  function chooseTimezone(trigger) {
    if (timezonePicker || conflict) return;
    const title = l("时区");
    const zones = [...new Set([snapshot.settings.timezone, 'UTC', 'Asia/Shanghai', Intl.DateTimeFormat().resolvedOptions().timeZone,
      ...(Intl.supportedValuesOf?.('timeZone') || [])])].filter(Boolean).sort();
    const modal = timezonePicker = createModal({ parent: root, className: 'card settings-edit', label: title,
      onClose: () => { timezonePicker = null; } });
    const picker = el('form', 'settings-timezone-form'), search = el('input'), choices = el('ul', 'settings-timezone-choices');
    const error = el('p', 'error sub', l("请填写有效的 IANA 时区，例如 Asia/Hong_Kong。"));
    error.id = 'settings-timezone-error'; error.hidden = true; error.setAttribute('role', 'alert');
    search.id = 'settings-timezone-query'; search.type = 'search'; search.autofocus = true; search.autocomplete = 'off'; search.spellcheck = false;
    const searchField = paperField(picker, l("搜索或输入时区"), search);
    searchField.firstChild.classList.add('sr');
    setAttr(search, 'placeholder', l("搜索或输入时区"));
    async function choose(zone) {
      if (!zone || timezonePicker !== modal) return;
      try {
        new Intl.DateTimeFormat('en', { timeZone: zone });
      } catch {
        error.hidden = false;
        search.setAttribute('aria-invalid', 'true');
        search.setAttribute('aria-describedby', error.id);
        search.focus();
        return;
      }
      modal.close();
      trigger.disabled = true;
      try { await commit({ draft: { timezone: zone } }); }
      finally { trigger.disabled = conflict; }
    }
    function showChoices() {
      const value = search.value.trim(), lowered = value.toLowerCase();
      const matches = zones.filter(zone => zone.toLowerCase().includes(lowered));
      if (value && !matches.includes(value)) matches.unshift(value);
      choices.replaceChildren(...matches.map(zone => {
        const item = el('li');
        item.append(button(zone, 'row settings-row settings-entry', () => choose(zone)));
        return item;
      }));
    }
    search.addEventListener('input', () => {
      error.hidden = true;
      search.removeAttribute('aria-invalid'); search.removeAttribute('aria-describedby');
      showChoices();
    });
    picker.addEventListener('submit', event => { event.preventDefault(); choose(search.value.trim()); });
    picker.append(error, choices, button(l("关闭"), 'ghost settings-text-action', () => modal.close()));
    modal.dialog.append(el('h2', '', title), picker);
    showChoices(); modal.show();
  }

  function editDialog(title, populate, { target, deferred } = {}) {
    if (editor) return;
    const container = el('form', 'settings-edit-form paper-form-stack');
    container.method = 'post';
    const error = el('p', 'error sub');
    error.setAttribute('role', 'alert'); error.hidden = true;
    const reloadButton = button(l("重新加载设置"), 'secondary', reloadSettings);
    reloadButton.hidden = !conflict;
    const inputs = new Map(), secrets = new Map(), onRebase = [];
    let revision = 0, busy = false, closing = false, locked = [];
    let confirmEmbedding = false, confirmedOrigin = '', addressError = false;
    const requestClose = async () => {
      if (closing || busy) return;
      closing = true;
      if (await confirmDiscard(hasChanges())) modal.close(true);
      closing = false;
    };
    const dialogRequests = new AbortController();
    const modal = createModal({
      parent: root, className: 'card settings-edit', label: title,
      canClose: () => { requestClose(); return false; },
      onClose: () => { dialogRequests.abort(); if (editor?.modal === modal) editor = null; onDirtyChange(); },
    });
    function field(path, label, { type = 'text', options, hint, min, max, step } = {}) {
      const keys = path.split('.');
      const original = fieldValue(snapshot.settings, keys);
      const id = `settings-${path.replaceAll('.', '-')}`;
      const input = type === 'checkbox' ? switchInput(id, original === true) :
        options ? createPaperPicker(options, { align: 'start' }) : el(type === 'textarea' ? 'textarea' : 'input');
      input.id = id; input.name = path;
      if (!options && input.tagName === 'INPUT') input.type = type;
      if (type !== 'checkbox') input.value = original ?? '';
      input.autocomplete = 'off'; input.spellcheck = false;
      if (min !== undefined) input.min = min;
      if (max !== undefined) input.max = max;
      if (step !== undefined) input.step = step;
      if (type === 'number') input.required = true;
      inputs.set(path, { input, type, original, keys });
      if (type === 'checkbox') row(container, label, input, hint);
      else paperField(container, label, input, { hint });
      return input;
    }
    function secret(name, { allowReplace = () => true, visible = () => true } = {}) {
      const label = secretLabels[name];
      const input = el('input');
      input.id = `settings-secret-${name}`; input.type = 'password'; input.name = name; input.autocomplete = 'new-password';
      let clearing = false;
      const configured = () => snapshot.secrets?.[name]?.configured === true;
      const action = button('', 'ghost settings-text-action paper-field-action', () => {
        clearing = !clearing;
        input.value = '';
        update();
        changed();
      });
      const wrapper = paperField(container, label, input, { action });
      const updateVisibility = passwordVisibility(input, { onlyWhenFilled: true });
      function update() {
        wrapper.hidden = !visible();
        if (!allowReplace()) input.value = '';
        input.disabled = clearing || !allowReplace();
        updateVisibility();
        action.hidden = !configured() && !clearing;
        setText(action, clearing ? l("恢复") : l("清除"));
        setAttr(action, 'aria-describedby', input.id + '-label');
        setAttr(input, 'placeholder', clearing ? l("保存后将清除") : configured() ? l("已保存，留空保持不变") :
          l("输入 {0}", { 0: name === 'embedding_api_key' ? 'API Key' : label }));
      }
      wrapper.firstChild.id = input.id + '-label';
      const operation = () => !input.closest('[hidden]') && clearing ? { action: 'clear' } :
        !input.closest('[hidden]') && allowReplace() && input.value ? { action: 'replace', value: input.value } : null;
      onRebase.push(update); update();
      secrets.set(name, { operation, update });
    }
    const extra = populate({ container, field, secret, onRebase, dialogRequests }) || {};
    const save = el('button', 'save', target ? l("测试并保存") : l("保存"));
    const cancel = button(l("关闭"), 'secondary', requestClose);
    const address = inputs.get('embedding.base_url');
    const needsConfirmation = () => {
      if (!address || secrets.get('embedding_api_key').operation()?.action !== 'replace') return false;
      const savedOrigin = embeddingOrigin(address.original), origin = embeddingOrigin(readField(address));
      return (confirmEmbedding || savedOrigin && savedOrigin !== origin) && confirmedOrigin !== (origin || null);
    };
    const confirmAddress = address ? button('', 'ghost settings-text-action settings-confirm-address', () => {
      confirmedOrigin = embeddingOrigin(readField(address));
      if (addressError) { addressError = false; error.hidden = true; }
      updateConfirmation();
      save.focus();
    }) : null;
    if (confirmAddress) container.append(confirmAddress);
    const actions = el('div', 'settings-inline-actions settings-edit-actions');
    actions.append(cancel, reloadButton, save);
    modal.dialog.append(el('h2', '', title), container);
    container.append(error, actions);
    function updateConfirmation() {
      if (!address) return;
      const origin = embeddingOrigin(readField(address));
      if (confirmedOrigin !== origin) confirmedOrigin = '';
      const required = needsConfirmation();
      confirmAddress.hidden = !required || !origin;
      setText(confirmAddress, l("确认向 {0} 发送密钥", { 0: origin }));
    }
    const hasChanges = () => [...inputs.values()].some(field => !field.input.closest('[hidden]') && !same(field.original, readField(field))) ||
      [...secrets.values()].some(secret => secret.operation()) || !!extra.hasChanges?.();
    const update = () => {
      updateConfirmation();
      extra.update?.(hasChanges());
      if (target === 'embedding') {
        const enabled = inputs.get('embedding.enabled').input.checked && secrets.get('embedding_api_key').operation()?.action !== 'clear';
        setText(save, enabled ? l("测试并保存") : l("保存"));
      } else if (target in channels) {
        const primary = channels[target][1], operation = secrets.get(primary).operation()?.action;
        setText(save, operation === 'replace' || !operation && snapshot.secrets[primary]?.configured ?
          l("测试并保存") : l("保存"));
      }
    };
    const changed = () => {
      revision++;
      for (const field of secrets.values()) field.update();
      update();
      onDirtyChange();
    };
    container.addEventListener('input', changed);
    container.addEventListener('change', changed);
    container.addEventListener('invalid', event => {
      const advanced = event.target.closest('details');
      if (advanced) advanced.open = true;
    }, true);
    container.addEventListener('submit', async event => {
      event.preventDefault();
      if (busy) return;
      try {
        if (needsConfirmation()) {
          addressError = true;
          (confirmAddress.hidden ? address.input : confirmAddress).focus();
          throw invalid(l("Embedding API 地址已变化，请确认密钥的发送地址。"));
        }
        const draft = {}, operations = {};
        for (const field of inputs.values()) {
          if (field.input.closest('[hidden]')) continue;
          const value = readField(field);
          if (same(field.original, value)) continue;
          const [group, key] = field.keys;
          if (key) (draft[group] ||= {})[key] = value;
          else draft[group] = value;
        }
        for (const [name, secret] of secrets) {
          const operation = secret.operation();
          if (operation) operations[name] = operation;
        }
        addressError = false;
        extra.read?.(draft);
        const stamp = revision;
        busy = true; save.disabled = true;
        await commit({ draft, operations }, {
          target, node: error, deferred, valid: () => editor?.modal === modal && revision === stamp,
          lock: () => {
            locked = [...container.querySelectorAll('input:not([type=hidden]), textarea, button')].filter(control => !control.disabled);
            for (const control of locked) control.disabled = true;
          },
          saved: () => modal.close(true),
        });
      } catch (err) {
        failure(error, err);
      } finally {
        for (const control of locked) control.disabled = false;
        locked = [];
        if (!error.hidden && target === 'embedding') container.querySelector('details').open = true;
        busy = false; save.disabled = conflict;
      }
    });
    editor = {
      modal, error, reload: reloadButton, save, hasChanges, update,
      rebase() {
        const before = address && embeddingOrigin(readField(address));
        for (const field of inputs.values()) {
          const clean = same(field.original, readField(field));
          field.original = fieldValue(snapshot.settings, field.keys);
          if (clean) {
            if (field.type === 'checkbox') field.input.checked = field.original === true;
            else field.input.value = field.original;
          }
        }
        if (address && before !== embeddingOrigin(readField(address))) {
          confirmEmbedding = true; confirmedOrigin = '';
        }
        extra.rebase?.();
        for (const update of onRebase) update();
        addressError = false;
        changed();
      },
    };
    save.disabled = conflict;
    changed();
    modal.show();
  }

  function editEmbedding() {
    editDialog(l("向量模型"), ({ container, field, secret, onRebase, dialogRequests }) => {
      field('embedding.enabled', l("启用 Embedding"), { type: 'checkbox' });
      const protocol = field('embedding.protocol', l("接口协议"), {
        options: [['dashscope', 'DashScope'], ['openai-compatible', l("OpenAI 兼容 Embedding")]],
      });
      field('embedding.base_url', l("API 地址"), { type: 'url' });
      field('embedding.model', l("模型名称"));
      secret('embedding_api_key');
      const advanced = disclosure(container, l("高级参数"));
      const advancedFields = el('div', 'paper-form-stack');
      advanced.append(advancedFields);
      for (const [key, label, min, max, step] of [
        ['dimensions', l("向量维度"), 1, 16384], ['timeout_seconds', l("请求超时（秒）"), 1, 120, 'any'],
        ['max_concurrency', l("并发数"), 1, 8], ['max_retries', l("重试次数"), 0, 3], ['batch_size', l("批量大小"), 1, 20],
      ]) advancedFields.append(field(`embedding.${key}`, label, { type: 'number', min, max, step }).closest('.paper-field'));
      const send = field('embedding.send_dimensions', l("发送维度参数"), { type: 'checkbox',
        hint: l("让模型按你填写的维度生成向量。模型只支持固定维度时可以关闭。") });
      const instruction = field('embedding.query_instruction', l("查询指令"), { type: 'textarea',
        hint: l("在搜索词前加一句任务提示，帮助模型理解你想找什么。") });
      advancedFields.append(send.closest('.settings-row'), instruction.closest('.paper-field'));
      const update = () => {
        const generic = protocol.value === 'openai-compatible';
        send.closest('.settings-row').hidden = !generic;
        instruction.closest('.paper-field').hidden = generic;
      };
      protocol.addEventListener('change', update); onRebase.push(update); update();
      let checking = false, checkRevision = 0, checkVersion = snapshot.version;
      const connection = el('div', 'settings-connection-check'), result = el('p', 'sub');
      result.setAttribute('role', 'status');
      const check = button(l("检查 Embedding 连接"), 'ghost settings-text-action', async () => {
        if (check.disabled || connection.hidden) return;
        const ticket = snapshot.version, stamp = ++checkRevision;
        checking = true; check.disabled = true;
        result.classList.remove('error'); result.replaceChildren();
        const active = () => !dialogRequests.signal.aborted && stamp === checkRevision && ticket === snapshot.version;
        try {
          const data = await requestWhile(dialogRequests, '/models/embedding/check', { method: 'POST', body: { version: ticket } });
          if (!active()) return;
          if (data.version !== ticket) throw { code: 'SETTINGS_CONFLICT' };
          if (data.status !== 'ok' || !Number.isSafeInteger(data.duration_ms) || data.duration_ms < 0) throw { code: 'MODEL_CHECK_PROTOCOL' };
          setText(result, l("连接正常（{0} ms）", { 0: data.duration_ms }));
        } catch (err) {
          if (!active()) return;
          if (err.code === 'SETTINGS_CONFLICT') markConflict();
          else { result.classList.add('error'); failure(result, err); }
        } finally {
          if (active()) {
            checking = false;
            check.disabled = false;
          }
        }
      });
      connection.append(check, result);
      container.append(connection, advanced);
      function updateCheck(dirty) {
        connection.hidden = !snapshot.settings.embedding.enabled || dirty;
        if (connection.hidden || conflict || checkVersion !== snapshot.version) {
          checkVersion = snapshot.version;
          checkRevision++;
          checking = false;
          result.classList.remove('error');
          result.replaceChildren();
        }
        check.disabled = checking || conflict;
      }
      return {
        update: updateCheck,
        read(draft) {
          if (!draft.embedding) return;
          const embedding = draft.embedding, generic = protocol.value === 'openai-compatible';
          if (embedding.protocol) embedding.provider = generic ? 'openai-compatible' : 'bailian';
          if (generic) embedding.query_instruction = '';
          else embedding.send_dimensions = false;
        },
      };
    }, { target: 'embedding' });
  }

  function editReview() {
    editDialog(l("每日回顾"), ({ field }) => {
      field('review.count', l("每次数量（条）"), { type: 'number', min: 1, max: 20 });
      field('review.min_age_hours', l("等待期（小时）"), { type: 'number', min: 0, max: 87600 });
      field('review.recent_days', l("重复排除期（天）"), { type: 'number', min: 0, max: 3650 });
      field('review.include_archived', l("包含归档笔记"), { type: 'checkbox' });
    }, { deferred: true });
  }

  function editTimes() {
    editDialog(l("推送时段"), ({ container }) => {
      const list = el('div', 'paper-form-stack');
      const read = () => [...list.querySelectorAll('input')].map(input => input.value);
      const update = () => {
        const rows = [...list.children];
        rows.forEach((line, index) => {
          setText(line.firstChild, l("推送时段 {0}", { 0: index + 1 }));
          line.lastChild.disabled = rows.length === 1;
        });
        add.disabled = rows.length >= 24;
        container.dispatchEvent(new Event('input'));
      };
      let nextTime = 0;
      const append = value => {
        const input = el('input');
        input.id = `settings-time-${++nextTime}`;
        input.type = 'time'; input.required = true; input.value = value;
        const remove = button(l("移除"), 'ghost settings-text-action paper-field-action', () => { line.remove(); update(); });
        const line = paperField(list, '', input, { action: remove });
        update();
      };
      const add = button(l("添加时段"), 'ghost settings-text-action', () => append(''));
      let original = snapshot.settings.notifications.times;
      for (const clock of original) append(clock);
      container.append(list, add);
      const hasChanges = () => !same(original, read());
      return {
        hasChanges,
        rebase() {
          const edited = hasChanges();
          original = snapshot.settings.notifications.times;
          if (!edited && hasChanges()) {
            list.replaceChildren();
            for (const clock of original) append(clock);
          }
        },
        read(draft) {
          const clocks = read();
          if (!clocks.length || new Set(clocks).size !== clocks.length) throw invalid(l("请填写至少一个有效推送时段，时段不能重复。"));
          if (hasChanges()) draft.notifications = { times: clocks };
        },
      };
    }, { deferred: true });
  }

  function editChannel(target) {
    editDialog(channels[target][0], ({ container, field, secret, onRebase }) => {
      function conditional(trigger, predicate, control) {
        const wrapper = control.closest('.paper-field');
        const update = () => {
          wrapper.hidden = control.disabled = !predicate();
        };
        trigger.addEventListener('change', update); onRebase.push(update); update();
      }
      if (target === 'qq') {
        field('channel.qq_app_id', 'QQ AppID').inputMode = 'numeric';
        secret('qq_app_secret');
      } else if (target === 'telegram') {
        secret('bot_token');
        field('channel.destination', l("Telegram 接收会话"), {
          hint: l("留空使用本人私聊，也可填写群或频道的 Chat ID。"),
        });
      } else if (target === 'feishu-app') {
        const mode = field('channel.feishu_mode', l("接收方式"), { options: [['websocket', l("长连接")], ['callback', l("公网回调")]] });
        field('channel.app_id', 'App ID');
        secret('app_secret');
        field('channel.user_open_id', l("用户 Open ID"), {
          hint: l("私人应用可留空以绑定首个私聊，支持随时私聊速记与查回顾。多人应用请指定用户。"),
        });
        const callback = () => mode.value === 'callback';
        secret('verification_token', { visible: callback });
        secret('encrypt_key', { visible: callback });
      } else {
        secret('webhook_url'); secret('webhook_secret');
        const images = field('channel.webhook_images', l("推送图片"), { type: 'checkbox' });
        conditional(images, () => images.checked, field('channel.webhook_app_id', 'Webhook App ID'));
        secret('webhook_app_secret', { allowReplace: () => images.checked,
          visible: () => images.checked || snapshot.secrets.webhook_app_secret?.configured });
      }
    }, { target });
  }

  function showHistory(items) {
    const rows = items || [];
    historySection.hidden = !rows.length && !snapshot.settings.notifications.enabled;
    history.replaceChildren();
    if (!rows.length) history.append(el('p', 'sub', l("暂无发送记录")));
    for (const item of rows) {
      const line = el('div', 'row settings-row');
      line.append(el('span', '', () => [item.date, item.clock, resolveText(channels[item.channel_kind]?.[0]),
        resolveText(deliveryLabels[item.status] || item.status), item.last_error].filter(Boolean).join('，')));
      if (item.status === 'failed') {
        const retry = button(l("重试"), 'ghost', async () => {
          if (retrying.has(item.id)) return;
          const page = lifecycle;
          retrying.add(item.id); retry.disabled = true;
          try {
            await requestWhile(page, `/admin/notifications/${encodeURIComponent(item.id)}/retry`, { method: 'POST', body: {} });
          } catch (err) {
            if (!page.signal.aborted) failure(pageError, err);
          } finally {
            retrying.delete(item.id);
            if (!page.signal.aborted) { stopPoll(); refresh(); }
          }
        });
        retry.disabled = retrying.has(item.id);
        line.append(retry);
      }
      history.append(line);
    }
  }

  async function refresh() {
    if (!form || !verified || validating || pending || reloading || conflict || poll || document.hidden || currentTab === 'general' || currentTab === 'account') return;
    const readModels = currentTab === 'ai';
    if (readModels && (!snapshot.settings.embedding.enabled ||
        modelsVersion === snapshot.version && !retryIndexStatus())) return;
    clearTimeout(timer);
    const request = poll = new AbortController();
    let delivering = false;
    try {
      if (readModels) {
        const data = await requestWhile(request, '/models');
        if (poll !== request) return;
        if (data.version !== snapshot.version) { markConflict(); return; }
        modelsVersion = data.version;
        modelsStatus = data.index_status;
        if (modelsStatus === 'ready' || modelsStatus === 'disabled') { hideIndexStatus(); return; }
        const labels = { waiting: l("语义索引等待同步或构建"),
          building: l("语义索引构建中"), unavailable: l("语义索引构建失败，等待重试") };
        const generation = data.vector_index?.building;
        const showProgress = generation && ['building', 'unavailable'].includes(modelsStatus);
        indexText.hidden = false;
        indexProgress.hidden = !showProgress;
        if (showProgress) {
          indexProgress.max = Math.max(1, generation.chunks);
          indexProgress.value = generation.completed_chunks;
        }
        const label = Object.hasOwn(labels, modelsStatus) ? labels[modelsStatus] : l("索引状态不可用");
        setText(indexText, () => [resolveText(label),
          showProgress && resolveText(l("{0}/{1} 个片段", { 0: generation.completed_chunks, 1: generation.chunks })),
          showProgress && generation.last_error].filter(Boolean).join('，'));
      } else {
        const [data, deliveries] = await Promise.all([
          requestWhile(request, '/settings'),
          requestWhile(request, '/admin/notifications?kind=review'),
        ]);
        if (poll !== request) return;
        if (data.version !== snapshot.version) { markConflict(); return; }
        snapshot.channel_status = data.channel_status;
        refreshView(); showHistory(deliveries.notifications);
        delivering = deliveries.notifications.some(item => ['pending', 'running'].includes(item.status));
      }
    } catch (err) {
      if (poll !== request) return;
      if (readModels && err.code === 'SETTINGS_CONFLICT') { markConflict(); return; }
      if (readModels) {
        modelsVersion = snapshot.version;
        modelsStatus = modelsReadFailed;
        hideIndexStatus();
      }
      failure(readModels ? indexText : pageError, err);
    } finally {
      if (poll === request) {
        poll = null; request.abort();
        if (!conflict && !document.hidden && (delivering || currentTab === 'ai' && indexUpdating())) {
          timer = setTimeout(refresh, 5000);
        }
      }
    }
  }

  function desktopVersionRow(group, desktop) {
    let action = 'checkUpdate';
    const controls = el('div', 'desktop-update-actions');
    const primary = button(l("检查更新"), 'ghost settings-text-action', () => desktop[action]());
    const release = button(l("打开发行页面"), 'ghost settings-text-action', () => desktop.openReleasePage());
    release.hidden = true;
    controls.append(release, primary);
    const version = statusAction(group, l("版本"), ' ', controls);
    version.id = 'settings-desktop-update';
    const status = version.querySelector('.sub'), error = el('p', 'error');
    status.setAttribute('aria-live', 'polite');
    error.setAttribute('role', 'alert'); error.hidden = true;
    group.append(error);
    return ({ version, update = {} }) => {
      const { status: phase, latestVersion, progress, releaseUrl, error: message } = update;
      let label = l("检查更新"), detail = null;
      action = 'checkUpdate';
      primary.disabled = phase === 'checking';
      if (phase === 'checking') detail = l("正在检查更新…");
      else if (phase === 'current') detail = l("已是最新版本");
      else if (phase === 'available') {
        action = 'installUpdate'; label = l("更新到 {0}", { 0: latestVersion });
      } else if (phase === 'downloading') {
        action = 'cancelUpdate'; label = l("取消下载"); detail = l("正在下载（{0}%）", { 0: progress });
      } else if (phase === 'ready') {
        action = 'installUpdate'; label = l("重启以完成更新");
      }
      setText(primary, label);
      setText(status, () => `v${version}${detail ? ` · ${resolveText(detail)}` : ''}`);
      setText(error, message || ''); error.hidden = !message;
      release.hidden = !message || !releaseUrl;
    };
  }

  function mountDesktopWorkspace() {
    let mode, state;
    const refreshMode = () => {
      const desktop = window.__moeriseDesktop;
      const next = desktop?.getState();
      if (!next || !account) return;
      state = next;
      if (!mode) {
        mode = createPaperPicker([
          ['local', l("本机使用")], ['remote', l("连接服务器")],
        ], { display: () => state.mode === 'local' ? l("本机使用") : new URL(state.remoteOrigin).hostname,
          onSelect: value => {
            mode.value = state.mode;
            if (value === 'local') desktop.useLocal();
            else desktop.chooseServer();
          },
        });
        mode.id = 'settings-desktop-mode';
        const heading = account.querySelector('h3');
        const modeRow = row(account, l("使用方式"), mode);
        if (heading) heading.after(modeRow);
      }
      mode.value = state.mode;
    };
    window.addEventListener('moerisedesktopstate', refreshMode, { signal: lifecycle.signal });
    refreshMode();
  }

  function mountDesktopSettings(generalAnchor, accountAnchor) {
    let group, closeAction, shortcut, state, updateVersion;
    const refreshDesktop = () => {
      const desktop = window.__moeriseDesktop;
      const next = desktop?.getState();
      if (!next) return;
      state = next;
      if (!group) {
        group = el('section', 'settings-data-group settings-desktop');
        group.append(el('h3', '', l("桌面应用")));
        closeAction = createPaperPicker([['', l("每次询问")], ['tray', l("最小化到托盘")], ['quit', l("直接退出")]]);
        closeAction.id = 'settings-desktop-close';
        closeAction.addEventListener('change', () => desktop.setCloseAction(closeAction.value));
        shortcut = switchInput('settings-desktop-shortcut', state.shortcutEnabled);
        shortcut.addEventListener('change', () => desktop.setShortcut(shortcut.checked));
        row(group, l("关闭窗口时"), closeAction);
        row(group, l("全局快捷键 Ctrl+Alt+M"), shortcut);
        entryRow(group, l("打开数据目录"), () => desktop.openDataDir());
        generalAnchor.after(group);
        if (state.mode === 'local' && getIdentity()?.desktop_local === true && !lanSection) {
          const owner = lifecycle;
          lanSection = createLANSettings({ row, toggle: switchInput('settings-lan-switch', false),
            request: (path, options) => requestWhile(owner, path, options), signal: owner.signal });
          accountAnchor.after(lanSection);
          syncLANActive();
        }
      }
      if (state.version) {
        updateVersion ||= desktopVersionRow(group, desktop);
        updateVersion(state);
      }
      closeAction.value = state.closeAction;
      shortcut.checked = state.shortcutEnabled;
    };
    window.addEventListener('moerisedesktopstate', refreshDesktop, { signal: lifecycle.signal });
    refreshDesktop();
  }

  function render() {
    unbindPrivacy?.();
    lanSection?.setActive?.(false);
    lanSection = null;
    tabs = new Map(); panels = new Map(); summaries = new Map();
    form = el('div', 'settings-form'); setAttr(form, 'aria-label', l("产品设置"));
    const tablist = el('div', 'settings-tabs');
    tablist.setAttribute('role', 'tablist'); setAttr(tablist, 'aria-label', l("设置模块"));
    tablist.addEventListener('keydown', event => {
      if (!['ArrowLeft', 'ArrowRight', 'Home', 'End'].includes(event.key)) return;
      const keys = [...tabs.keys()], index = keys.indexOf(currentTab);
      const next = event.key === 'Home' ? 0 : event.key === 'End' ? keys.length - 1 :
        (index + (event.key === 'ArrowRight' ? 1 : -1) + keys.length) % keys.length;
      event.preventDefault(); selectTab(keys[next], true);
    });
    form.append(tablist);
    function section(id, title) {
      const card = el('section', 'card settings-card'), tab = button(title, 'tab', () => selectTab(id));
      card.id = `settings-panel-${id}`; tab.id = `settings-tab-${id}`;
      card.setAttribute('role', 'tabpanel'); card.setAttribute('aria-labelledby', tab.id); card.tabIndex = 0;
      tab.setAttribute('role', 'tab'); tab.setAttribute('aria-controls', card.id);
      tabs.set(id, tab); panels.set(id, card); tablist.append(tab); form.append(card);
      return card;
    }
    pageError = el('p', 'error sub'); pageError.hidden = true; pageError.setAttribute('role', 'alert');
    reload = button(l("重新加载设置"), 'secondary', reloadSettings); reload.hidden = true;
    form.append(pageError, reload);

    const general = section('general', l("常规"));
    const interfaceGroup = el('section', 'settings-data-group settings-interface');
    interfaceGroup.append(el('h3', '', l("界面")));
    const language = createPaperPicker([['auto', l("跟随浏览器")], ['zh-CN', '简体中文'], ['en', 'English']]);
    language.id = 'settings-language'; language.dataset.language = ''; language.dataset.languageAuto = ''; language.value = languagePreference();
    language.addEventListener('change', () => setLanguage(language.value, { persist: true }));
    const theme = createPaperPicker([['auto', l("跟随系统")], ['light', l("浅色")], ['dark', l("深色")]]);
    theme.id = 'settings-theme'; theme.value = themePreference();
    theme.addEventListener('change', () => setTheme(theme.value, { persist: true }));
    row(interfaceGroup, l("外观"), theme);
    row(interfaceGroup, l("语言"), language);
    const stargazing = switchInput('settings-stargazing-enabled', snapshot.settings.stargazing.enabled);
    stargazing.name = 'stargazing.enabled';
    stargazing.addEventListener('change', () => commit({ draft: { stargazing: { enabled: stargazing.checked } } }));
    row(interfaceGroup, l("显示折枝"), stargazing);
    const timezone = summary(interfaceGroup, l("时区"), () => snapshot.settings.timezone, () => chooseTimezone(timezoneEntry));
    const timezoneEntry = timezone.closest('button'); timezoneEntry.id = 'settings-timezone';
    general.append(interfaceGroup);

    const ai = section('ai', l("连接与 AI"));
    const aiAccess = el('section', 'settings-data-group settings-ai-access');
    aiAccess.append(el('h3', '', l("AI 与外部访问")));
    summary(aiAccess, l("访问令牌"), () => '', () => openData(openTokensDialog));
    summary(aiAccess, l("AI 修改记录"), () => '', () => openData(openRevisionsDialog));
    const semanticGroup = el('section', 'settings-data-group settings-semantic');
    semanticGroup.append(el('h3', '', l("语义搜索")));
    const embeddingStatus = summary(semanticGroup, l("向量模型"), () => snapshot.settings.embedding.enabled ?
      snapshot.settings.embedding.model || l("已启用，已配置") : l("已关闭"), editEmbedding);
    embeddingStatus.id = 'settings-embedding-status';
    indexText = el('p', 'sub'); indexText.id = 'settings-index-status'; indexText.hidden = true; indexText.setAttribute('role', 'status');
    indexProgress = el('progress'); indexProgress.hidden = true; setAttr(indexProgress, 'aria-label', l("语义索引进度"));
    semanticGroup.append(indexText, indexProgress);
    ai.append(aiAccess, semanticGroup);

    const review = section('review', l("回顾与推送"));
    summary(review, l("每日回顾"), () => l("{0} 条", { 0: snapshot.settings.review.count }), editReview);
    const enabled = switchInput('settings-notifications-enabled', snapshot.settings.notifications.enabled);
    enabled.name = 'notifications.enabled';
    row(review, l("开启回顾推送"), enabled);
    const guidance = el('p', 'sub settings-hint');
    guidance.setAttribute('role', 'status'); guidance.hidden = true;
    review.append(guidance);
    const schedule = el('div'); review.append(schedule);
    const destination = createPaperPicker(destinations);
    destination.id = 'settings-channel-kind'; destination.name = 'channel.kind';
    row(schedule, l("定时回顾发往"), destination);
    const destinationHint = el('p', 'sub settings-hint'); schedule.append(destinationHint);
    summary(schedule, l("推送时段"), () => () => snapshot.settings.notifications.times.join(locale() === 'en' ? ", " : "、"), editTimes);
    const channelGroup = disclosure(review, l("消息渠道"));
    channelGroup.classList.add('settings-channels');
    const telegramLink = el('a', 'dlink settings-description-link', l("打开机器人"));
    telegramLink.target = '_blank'; telegramLink.rel = 'noreferrer';
    for (const [kind, [label, secret]] of Object.entries(channels)) {
      summary(channelGroup, label, () => {
        const { state, detail, peer } = snapshot.channel_status?.[kind] || {};
        return [resolveText(connectionLabels[state] || (snapshot.secrets[secret]?.configured ? l("已配置") : l("未配置"))),
          resolveText(connectionLabels[detail] || detail), peer].filter(Boolean).join('，');
      }, () => editChannel(kind));
      if (kind === 'telegram') channelGroup.append(telegramLink);
    }
    history = el('div'); historySection = el('section', 'settings-deliveries');
    historySection.append(el('h3', '', l("最近发送记录")), history); review.append(historySection);
    showHistory([]);
    const available = () => Object.keys(channels).filter(kind => snapshot.secrets[channels[kind][1]]?.configured);
    let pickingDestination = false, previousChannelActivity = false, previousOptions, needsChannel = false;
    function clearChannelGuidance() {
      pickingDestination = needsChannel = false;
      guidance.hidden = true;
    }
    enabled.addEventListener('change', () => {
      const configured = available();
      const kind = configured.includes(destination.value) ? destination.value : configured.length === 1 ? configured[0] : '';
      if (!enabled.checked || kind) {
        clearChannelGuidance();
        const draft = { notifications: { enabled: enabled.checked } };
        if (enabled.checked) draft.channel = { kind };
        commit({ draft });
      } else {
        enabled.checked = false;
        pickingDestination = configured.length > 0;
        needsChannel = !pickingDestination;
        setText(guidance, pickingDestination ? l("请先选择发往渠道") : l("请先配置任一消息渠道"));
        guidance.hidden = false;
        if (pickingDestination) destination.focus();
        else {
          channelGroup.open = true;
          channelGroup.scrollIntoView({ block: 'nearest' });
        }
      }
    });
    destination.addEventListener('change', () => {
      const kind = destination.value;
      const draft = { channel: { kind } };
      if (pickingDestination && kind !== 'none') draft.notifications = { enabled: true };
      clearChannelGuidance();
      commit({ draft });
    });

    const accountPanel = section('account', l("账号与数据"));
    accountPanel.append(account);
    const data = el('section', 'settings-data-group settings-data');
    data.append(el('h3', '', l("数据")));
    summary(data, l("回收站"), () => '', () => openData(openTrashDialog));
    summary(data, l("导入与导出"), () => '', () => openData(openDataDialog));
    const syncButton = button(l("立即同步"), 'ghost settings-text-action settings-sync', async () => {
      const page = lifecycle;
      syncButton.disabled = true;
      try { await sync(); } finally {
        if (!page.signal.aborted) syncButton.disabled = false;
      }
    });
    const synced = statusAction(data, l("上次同步"), l("尚未同步"), syncButton).querySelector('.sub');
    summaries.set(synced, () => lastSync() ? new Date(lastSync()).toLocaleString() : l("尚未同步"));
    window.addEventListener('moerisesync', () => { if (synced.isConnected) setText(synced, summaries.get(synced)()); }, { signal: lifecycle.signal });
    const privacyGroup = el('section', 'settings-data-group settings-privacy');
    privacyGroup.append(el('h3', '', l("隐私")));
    unbindPrivacy = privacySettings(privacyGroup, entryRow);
    accountPanel.append(data, privacyGroup);
    mountDesktopSettings(interfaceGroup, account);

    refreshView = () => {
      const value = snapshot.settings, kind = pendingDestination?.kind ?? value.channel.kind;
      const readOnly = !verified || !!reloading || conflict;
      timezoneEntry.disabled = stargazing.disabled = destination.disabled = readOnly;
      embeddingStatus.closest('button').disabled = readOnly;
      review.querySelectorAll('.settings-entry').forEach(entry => { entry.disabled = readOnly; });
      stargazing.checked = value.stargazing.enabled;
      enabled.checked = value.notifications.enabled; enabled.disabled = readOnly;
      const configured = available();
      const channelActivity = configured.length > 0 || Object.values(snapshot.channel_status || {}).some(status =>
        status?.detail || status?.state && status.state !== 'disabled');
      if (channelActivity && !previousChannelActivity) channelGroup.open = true;
      previousChannelActivity = channelActivity;
      if (configured.length && needsChannel) { needsChannel = false; guidance.hidden = true; }
      schedule.hidden = !configured.length && !value.notifications.enabled;
      historySection.hidden = !history.querySelector('.row') && !value.notifications.enabled;
      const options = destinations.filter(([key]) => key === 'none' || key === kind || configured.includes(key));
      const optionsKey = options.map(([key]) => key).join(',');
      if (optionsKey !== previousOptions) { destination.setOptions(options); previousOptions = optionsKey; }
      if (destination.value !== kind) destination.value = kind;
      const peer = (kind === 'telegram' ? value.channel.destination : kind === 'feishu-app' ? value.channel.user_open_id : '') ||
        snapshot.channel_status?.[kind]?.peer;
      destinationHint.hidden = kind === 'none' || kind === 'feishu-webhook' && !peer;
      setText(destinationHint, peer ? l("接收会话：{0}", { 0: peer }) : kind !== 'feishu-webhook' ? l("等待建立私聊") : '');
      const link = snapshot.channel_status?.telegram?.link || '';
      telegramLink.hidden = !/^https:\/\/t\.me\/[a-z\d_]+(?:\?start=[a-z\d_-]{1,64})?$/i.test(link);
      if (telegramLink.hidden) telegramLink.removeAttribute('href');
      else telegramLink.href = link;
      for (const [node, text] of summaries) setText(node, text());
    };
    refreshView();
    root.replaceChildren(form);
    selectTab(currentTab);
  }

  async function readSettings(owner, options) {
    const data = await requestWhile(owner, '/settings', options), value = data?.settings;
    if (!Number.isSafeInteger(data?.version) || !value?.channel || !value.embedding || !value.review ||
        typeof value.stargazing?.enabled !== 'boolean' || typeof value.notifications?.enabled !== 'boolean' ||
        !Array.isArray(value.notifications.times) || !data.secrets) {
      throw invalid(l("服务返回的设置不完整，请重新加载。"));
    }
    return data;
  }

  async function revalidate(owner) {
    const previous = snapshot;
    try {
      const data = await readSettings(owner, { priority: 'low' });
      if (owner.signal.aborted || pending || reloading || conflict || snapshot !== previous || data.version < snapshot.version) return;
      if (data.version !== previous.version && hasChanges()) { markConflict(); refreshView(); return; }
      snapshot = data;
      if (data.version !== previous.version) {
        stopPoll(); resetIndexStatus(); onSaved(data, previous);
        editor?.rebase();
      }
      refreshView();
    } catch (err) {
      if (!owner.signal.aborted && err.status === 401) handleFailure(pageError, err);
    } finally {
      if (!owner.signal.aborted) {
        validating = false;
        refresh();
      }
    }
  }

  async function reloadSettings() {
    if (pending || reloading) return;
    const owner = lifecycle;
    reloading = owner;
    const triggers = [reload, editor?.reload].filter(Boolean);
    for (const trigger of triggers) trigger.disabled = true;
    stopPoll();
    const loading = setTimeout(() => {
      if (!snapshot && !owner.signal.aborted && !form) root.prepend(el('p', 'sub settings-loading', l("正在加载设置…")));
    }, 250);
    if (snapshot && !form) render();
    refreshView();
    try {
      const data = await readSettings(owner);
      if (owner.signal.aborted) return;
      const previous = snapshot;
      if (previous && data.version < previous.version) {
        verified = true;
        if (!form) render();
        return;
      }
      resetIndexStatus();
      snapshot = data; conflict = false; verified = true;
      if (previous) onSaved(data, previous);
      if (!form) render();
      else {
        pageError.hidden = reload.hidden = true;
        if (editor) {
          editor.rebase();
          editor.error.hidden = editor.reload.hidden = true;
          editor.save.disabled = false;
        }
      }
    } catch (err) {
      if (owner.signal.aborted) return;
      if (!form?.isConnected) {
        form = null;
        pageError = el('p', 'error sub');
        pageError.setAttribute('role', 'alert');
        reload = button(l("重新加载设置"), 'secondary', reloadSettings);
        root.replaceChildren(pageError, reload, account);
      }
      reload.hidden = false;
      failure(editor?.error || pageError, err);
    } finally {
      clearTimeout(loading);
      if (reloading === owner) {
        reloading = null;
        for (const trigger of triggers) trigger.disabled = false;
        if (!owner.signal.aborted) { updateAccount(); refreshView(); refresh(); }
      }
    }
  }
  return {
    updateAccount,
    async preheat(owner) {
      if (snapshot) return;
      const data = await readSettings(owner, { priority: 'low' });
      if (!disposed && !owner.signal.aborted && !snapshot) snapshot = data;
    },
    hasSnapshot: () => !!snapshot,
    async mount(container, accountSection) {
      const owner = lifecycle = new AbortController();
      currentTab = 'general';
      verified = !!snapshot && !conflict;
      validating = verified;
      root = el('div', 'settings-page'); root.id = 'settings-page';
      account = accountSection;
      account.classList.add('settings-account');
      const signOut = account.querySelector('#logout');
      account.replaceChildren(el('h3', '', l("账号与连接")));
      entryRow(account, l("显示名称"), () => openData(openAccountDialog)).id = 'settings-account-names';
      entryRow(account, passwordAction(), () => openData(openPasswordDialog)).id = 'settings-password';
      if (getIdentity().desktop_local === true) {
        entryRow(account, l("手机连接指引"), () => openData(options =>
          openMobileGuide(options, () => openData(openPasswordDialog))));
      }
      account.append(signOut);
      mountDesktopWorkspace();
      updateAccount();
      root.append(account); container.append(root);
      if (snapshot) render();
      document.addEventListener('visibilitychange', () => {
        syncLANActive();
        if (document.hidden) stopPoll();
        else refresh();
      }, { signal: lifecycle.signal });
      if (pending) await queue;
      if (!owner.signal.aborted) return verified ? revalidate(owner) : reloadSettings();
    },
    destroy() {
      lifecycle?.abort(); reloading = null; stopPoll(); editor?.modal.destroy(); timezonePicker?.destroy(); unbindPrivacy?.();
      lanSection?.setActive?.(false);
      resetIndexStatus();
      dataDialog?.destroy();
      root?.remove(); root = form = pageError = reload = history = indexText = indexProgress = unbindPrivacy = account = null;
      lanSection = historySection = null;
      tabs.clear(); panels.clear(); summaries.clear();
      refreshView = () => {};
    },
    dispose() { disposed = true; session.abort(); this.destroy(); clearLANPairing(); },
    hasChanges,
    hasPendingWrites: () => pending > 0,
  };
}
