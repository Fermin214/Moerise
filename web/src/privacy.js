import { el, button } from './dom.js';
import { l, locale, setAttr, t } from './i18n.js';
import { createModal } from './modal.js';
import { snackbar } from './snackbar.js';

const choiceKey = 'moerise.privacy.v1', batchKey = 'moerise.aggregate.v1', quotaKey = 'moerise.sent.v1';
const ownerKey = 'moerise.aggregate-owner.v1';
const day = 86400000;
const operations = new Set('create edit enqueue save_ack sync search_keyword search_semantic search_hybrid review walk stars startup client_error request_error crash anr'.split(' '));
const results = new Set('success failure canceled conflict unknown timeout over_limit'.split(' '));
const sources = new Set(['user', 'prefetch', 'background']);
const codes = new Set('SOURCE_CHANGED WRITE_CONFLICT IDEMPOTENCY_CONFLICT CHAT_MATERIAL_CHANGED WRITE_OUTCOME_UNKNOWN NETWORK_ERROR REQUEST_TIMEOUT SESSION_UNAUTHORIZED CORE_UNAVAILABLE UPSTREAM_UNAVAILABLE RATE_LIMITED SEARCH_RESOURCE_LIMIT'.split(' '));
const consentLabel = l("分享使用与故障统计");
const explanation = l("开启后，发送功能使用次数、等待时间和错误类型等汇总，帮助改进 Moerise。不含笔记或搜索内容。");
let account = '', api, allowed = false, coreVersion = 'unknown', revision = 0, welcome, diagnostic, sending;
let memoryChoice = '', timer;
function get(key) { try { return localStorage.getItem(key); } catch { return null; } }
function put(key, value) {
  try { if (value == null) localStorage.removeItem(key); else localStorage.setItem(key, value); return true; }
  catch { return false; }
}
function version(value) { return /^(?:0|[1-9]\d{0,2})(?:\.(?:0|[1-9]\d{0,2})){2}$/.test(value || '') ? value : 'unknown'; }
function choice() { return get(choiceKey) || memoryChoice; }
function enabled() { return !!account && get(ownerKey) === account && allowed && choice() === 'on'; }
function discardBatch() {
  sending?.abort(); clearTimeout(timer); timer = null;
  put(ownerKey, null); put(batchKey, null);
}
function choose(on) {
  memoryChoice = on && allowed ? 'on' : 'off';
  put(choiceKey, memoryChoice);
  if (memoryChoice === 'on') put(ownerKey, account);
  else discardBatch();
  window.dispatchEvent(new Event('moeriseprivacy'));
}
function batch() {
  try { return JSON.parse(get(batchKey)) || {}; } catch { return {}; }
}
function duration(ms) {
  if (!Number.isFinite(ms) || ms < 0) return 'unknown';
  return ms < 300 ? 'lt300ms' : ms < 1000 ? 'lt1s' : ms < 3000 ? 'lt3s' : ms < 10000 ? 'lt10s' : 'ge10s';
}
function browserVersion() {
  for (const [brand, name] of [['Edg', 'Edge'], ['Firefox', 'Firefox'], ['Chrome', 'Chrome'], ['Version', 'Safari']]) {
    const match = navigator.userAgent.match(new RegExp(`${brand}/(\\d{1,3})(?:\\.| )`));
    if (match) return { name, major: match[1] };
  }
}
function metadata(browser = browserVersion()) {
  return { schema: 1, platform: 'web', client_version: version(document.querySelector('meta[name="moerise-version"]')?.content),
    core_version: coreVersion, system_major: browser?.major || 'unknown' };
}
export function resultOf(error) {
  if (error?.name === 'AbortError') return 'canceled';
  if (error?.status === 409 || /CONFLICT|SOURCE_CHANGED/.test(error?.code || '')) return 'conflict';
  if (error?.code === 'REQUEST_TIMEOUT') return 'timeout';
  if (/NETWORK_ERROR|UNCONFIRMED|OUTCOME_UNKNOWN/.test(error?.code || '')) return 'unknown';
  return 'failure';
}
export function diagnose(error) {
  if (!account || error?.name === 'AbortError') return;
  diagnostic = { time: new Date().toISOString(), result: resultOf(error),
    code: codes.has(error?.code) ? error.code : 'unknown' };
  if (/^(?:[a-f0-9]{16,32}|[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12})$/i.test(error?.requestId || '')) {
    diagnostic.request_id = error.requestId;
  }
  usage('request_error', diagnostic.result);
}
export function usage(operation, result, elapsed, source = 'user') {
  if (!enabled() || !operations.has(operation) || !results.has(result) || !sources.has(source)) return;
  const data = batch(), now = Date.now(), meta = metadata();
  if (data.owner !== account) return;
  const rows = (data.rows || []).filter(row => now - row.since < 2 * day && row.since <= now);
  const bucket = duration(elapsed);
  const same = rows.find(row => row.operation === operation && row.result === result && row.duration === bucket && row.source === source);
  if (same) same.count = Math.min(65535, same.count + 1);
  else if (rows.length < 256) rows.push({ operation, result, duration: bucket, source, count: 1, since: now });
  put(batchKey, JSON.stringify({ owner: account, meta, rows }));
  if (!timer && !document.hidden) timer = setTimeout(flush, 1000);
}
async function flush() {
  clearTimeout(timer); timer = null;
  const stored = batch();
  if (!enabled() || document.hidden || sending || stored.owner !== account || !stored.rows?.length ||
      Date.now() - Number(get(quotaKey) || 0) < day) return;
  const stamp = revision;
  try {
    const cap = await api('/capabilities');
    if (stamp !== revision || !enabled() || document.hidden) return;
    if (cap?.telemetry?.allowed !== true || cap.telemetry.schema !== 1) {
      allowed = false; discardBatch(); window.dispatchEvent(new Event('moeriseprivacy')); return;
    }
    const now = Date.now(), data = batch();
    if (data.owner !== account) return;
    const rows = (data.rows || []).filter(row => row.since <= now && now - row.since < 2 * day);
    if (!rows.length || now - Number(get(quotaKey) || 0) < day) return;
    if (!put(quotaKey, String(now))) return;
    put(batchKey, JSON.stringify({ owner: account, rows: [] }));
    const payload = { ...data.meta, rows: rows.map(({ since, ...row }) => row) };
    sending = new AbortController();
    await api('/telemetry', { method: 'POST', body: payload, controller: sending });
  } catch {} finally { sending = null; }
}
function prepareBatch() {
  if (!enabled()) return;
  const data = batch();
  const meta = metadata(), now = Date.now();
  const rows = data.owner === account && JSON.stringify(data.meta) === JSON.stringify(meta)
    ? (data.rows || []).filter(row => row.since <= now && now - row.since < 2 * day) : [];
  put(batchKey, JSON.stringify({ owner: account, meta, rows }));
}
export function disconnectPrivacy(clear = false) {
  revision++; sending?.abort(); clearTimeout(timer); timer = null;
  if (clear && account && get(ownerKey) === account) discardBatch();
  account = ''; allowed = false; diagnostic = null;
  welcome?.destroy();
}
export async function connectPrivacy(identity, request, editorReadyAt, readCapabilities) {
  const stamp = ++revision;
  api = request;
  const name = `${identity.instance_id || ''}\0${identity.user.name}`;
  let caps;
  try { caps = await readCapabilities(); } catch {}
  if (stamp !== revision) return;
  coreVersion = version(caps?.version);
  allowed = caps?.telemetry?.schema === 1 && caps.telemetry.allowed === true;
  try {
    const bytes = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(name));
    if (stamp !== revision) return;
    account = Array.from(new Uint8Array(bytes), byte => byte.toString(16).padStart(2, '0')).join('');
  } catch { if (stamp !== revision) return; allowed = false; }
  if (account && allowed && choice() === 'on') {
    if (batch().owner !== account) put(batchKey, null);
    put(ownerKey, account);
  } else discardBatch();
  prepareBatch();
  if (enabled()) flush();
  if (editorReadyAt != null) usage('startup', 'success', editorReadyAt);
  if (!choice()) showWelcome();
  window.dispatchEvent(new Event('moeriseprivacy'));
}
function issues() {
  const link = el('a', 'dlink settings-description-link', l("反馈问题"));
  link.href = 'https://github.com/Fermin214/Moerise/issues'; link.target = '_blank'; link.rel = 'noopener noreferrer';
  return link;
}
function issuesRow() {
  const link = issues();
  link.className = 'row settings-row settings-entry';
  const title = el('span', '', l("反馈问题"));
  link.replaceChildren(title, el('span', 'settings-value'));
  return link;
}
function toggle(onChange) {
  const label = el('label', 'privacy-switch'), control = el('input', 'settings-switch');
  control.type = 'checkbox'; control.setAttribute('role', 'switch'); control.dataset.privacy = '';
  control.checked = allowed && choice() === 'on'; control.disabled = !allowed;
  control.addEventListener('change', () => onChange?.(control.checked));
  label.append(el('span', '', consentLabel), control);
  return { label, control };
}
function information(parent) {
  parent.append(el('p', '', l("Moerise 项目维护者接收按日汇总的计数，用于改善功能、等待时间和可靠性。")),
    el('p', '', l("字段示例：Web、客户端版本、Core 版本、浏览器大版本、保存成功、耗时小于 1 秒、用户操作、3 次。")),
    el('p', '', l("本机最多缓存 48 小时，每 24 小时最多发送一次。接收端保留 30 天的日汇总。关闭后清除未发送的计数。")));
}
function preview() {
  const modal = createModal({ parent: document.body, className: 'card privacy-dialog', label: l("诊断摘要") });
  const area = el('textarea'); area.rows = 9; setAttr(area, 'aria-label', l("诊断摘要"));
  const browser = browserVersion();
  const { client_version, core_version } = metadata(browser);
  const { desktopFrameless, desktopRemote } = document.documentElement.dataset;
  const desktop = window.__moeriseDesktop?.getState?.();
  const mode = desktop?.mode ??
    (desktopRemote === '1' ? 'remote' : desktopFrameless === '1' ? 'local' : null);
  const platform = mode ? `windows-desktop (${mode})` : 'web';
  const lines = [
    `Moerise ${desktop?.version ?? client_version}`,
    t("运行环境：{0}", { 0: platform }),
    `Core ${core_version}`,
    t("浏览器／内核版本：{0}", { 0: browser ? `${browser.name} ${browser.major}` : t("未知") }),
  ];
  if (diagnostic && Date.now() - Date.parse(diagnostic.time) < day) {
    const { time, result, code, request_id } = diagnostic;
    const outcomes = { failure: l("失败"), conflict: l("冲突"), timeout: l("超时"), unknown: l("未确认") };
    lines.push('', t("时间：{0}", { 0: new Date(time).toLocaleString(locale(), { timeZoneName: 'short' }) }),
      t("操作：请求服务端"), t("结果：{0}", { 0: outcomes[result] }), t("错误码：{0}", { 0: code }));
    if (request_id) lines.push(t("请求 ID：{0}", { 0: request_id }));
  } else lines.push(t("近期无异常"));
  area.value = lines.join('\n');
  const copy = button(l("复制诊断摘要"), 'save', async () => {
    try { await navigator.clipboard.writeText(area.value); snackbar(l("已复制")); }
    catch { area.focus(); area.select(); }
  });
  const actions = el('div', 'dialog-actions'), links = el('div', 'privacy-links');
  links.append(issues());
  actions.append(links, button(l("关闭"), 'secondary', () => modal.close()), copy);
  modal.dialog.append(el('h2', '', l("诊断摘要")), el('p', '', l("反馈问题时可复制以下基础环境信息。")),
    area, actions);
  modal.show();
}
function showWelcome() {
  const modal = welcome = createModal({ parent: document.body, className: 'card privacy-dialog', label: l("欢迎使用 Moerise"),
    onClose: () => { if (!choice()) choose(false); welcome = null; } });
  const { label, control } = toggle();
  const details = button(l("查看统计说明"), 'dlink settings-description-link', () => {
    const info = createModal({ parent: document.body, className: 'card privacy-dialog', label: l("统计说明") });
    info.dialog.append(el('h2', '', l("统计说明"))); information(info.dialog);
    const actions = el('div', 'dialog-actions');
    actions.append(button(l("关闭"), 'secondary', () => info.close()));
    info.dialog.append(actions); info.show();
  });
  const enter = button(l("进入 Moerise"), 'save', () => { choose(control.checked); prepareBatch(); modal.close(); });
  modal.dialog.append(el('h2', '', l("欢迎使用 Moerise")), label, el('p', 'sub', explanation));
  if (!allowed) modal.dialog.append(el('p', 'sub', l("此实例无法发送统计。")));
  const links = el('div', 'privacy-links'); links.append(issues(), details);
  const actions = el('div', 'dialog-actions'); actions.append(links, enter);
  modal.dialog.append(actions); modal.show(); enter.focus();
}
export function privacySettings(parent, entryRow) {
  const { label, control } = toggle(on => { choose(on); prepareBatch(); });
  label.classList.add('row', 'settings-row');
  const unavailable = el('p', 'sub', l("此实例无法发送统计。"));
  function update() {
    control.checked = allowed && choice() === 'on'; control.disabled = !allowed; unavailable.hidden = allowed;
  }
  window.addEventListener('moeriseprivacy', update); update();
  parent.append(label, unavailable,
    el('p', 'sub settings-privacy-copy', l("仅发送按日汇总的使用与故障计数（保留 30 天），不含笔记与搜索内容。")));
  entryRow(parent, l("查看诊断摘要"), preview);
  parent.append(issuesRow());
  return () => window.removeEventListener('moeriseprivacy', update);
}
if (typeof window !== 'undefined') {
  window.addEventListener('storage', event => {
    if (event.key !== choiceKey && event.key !== null) return;
    memoryChoice = '';
    if (choice() !== 'on') sending?.abort();
    if (choice()) welcome?.close();
    window.dispatchEvent(new Event('moeriseprivacy'));
  });
  window.addEventListener('error', () => usage('client_error', 'failure'));
  window.addEventListener('unhandledrejection', () => usage('client_error', 'failure'));
  document.addEventListener('visibilitychange', () => { if (!document.hidden) { prepareBatch(); flush(); } });
}
