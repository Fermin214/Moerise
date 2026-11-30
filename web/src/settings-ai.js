import { button, el } from './dom.js';
import { l, locale, setAttr, setText } from './i18n.js';
import { createModal } from './modal.js';
import { createDataModal } from './settings-data.js';

const ghost = 'ghost settings-text-action';
const danger = 'ghost settings-danger';
const scopes = {
  'notes:read': l("阅读笔记"),
  'reviews:read': l("阅读回顾"),
  'sync:read': l("查看同步状态"),
  'notes:create': l("创建笔记"),
  'notes:organize': l("整理笔记"),
  'notes:edit': l("编辑正文"),
};
const operations = { create: l("创建"), organize: l("整理"), edit: l("编辑") };
const when = value => new Date(value).toLocaleString(locale());

function confirm(parent, title, action, run) {
  const prompt = createModal({ parent, className: 'settings-edit', label: title });
  const cancel = button(l("取消"), ghost, () => prompt.close());
  cancel.autofocus = true;
  const actions = el('div', 'settings-inline-actions settings-edit-actions');
  actions.append(cancel, button(action, danger, () => { prompt.close(); run(); }));
  prompt.dialog.append(el('h2', '', title), actions);
  prompt.show();
}

function book(title, metadata, ...controls) {
  const line = el('div', 'settings-ai-row');
  const detail = el('div', 'settings-ai-detail');
  detail.append(el('div', '', title), ...metadata.map(value => el('div', 'sub', value)));
  const actions = el('div', 'settings-inline-actions');
  actions.append(...controls);
  line.append(detail, actions);
  return line;
}

export function openTokensDialog(options) {
  const { modal, body, status, error, fail, close, request } = createDataModal(l("访问令牌"), options);
  const items = el('div', 'settings-ai-list');
  const actions = el('div', 'settings-inline-actions settings-edit-actions');
  let pending = false;
  const create = button(l("创建令牌"), '', openCreate);
  actions.append(close, create);
  body.append(items, actions);
  async function load() {
    const { tokens } = await request('/ai/tokens');
    items.replaceChildren();
    setText(status, tokens.length ? '' : l("暂无访问令牌。"));
    for (const token of tokens) {
      const metadata = token.scopes.filter(scope => scopes[scope]).map(scope => scopes[scope]);
      metadata.push(token.last_used_at ? l("最近使用：{0}", { 0: () => when(token.last_used_at) }) : l("尚未使用"));
      if (token.revoked_at) metadata.push(l("已吊销"));
      const revoke = button(l("吊销"), danger, () => confirm(modal.dialog, l("吊销这个令牌？"), l("吊销"), async () => {
        if (pending) return;
        pending = true; revoke.disabled = true; error.hidden = true;
        try { await request(`/ai/tokens/${token.id}`, { method: 'DELETE' }); await load(); }
        catch (err) { fail(err); }
        finally { pending = false; revoke.disabled = false; }
      }));
      items.append(book(token.name, [() => metadata.map(label => label()).join(' · ')],
        ...(token.revoked_at ? [] : [revoke])));
    }
  }
  function openCreate() {
    let submitting = false;
    const title = l("创建令牌");
    const prompt = createModal({ parent: modal.dialog, className: 'settings-edit', label: title, canClose: () => !submitting });
    const form = el('form', 'paper-form-stack settings-ai-form');
    const field = el('div', 'paper-field');
    const label = el('label', '', l("名称")); label.htmlFor = 'ai-token-name';
    const name = el('input'); name.id = label.htmlFor; name.required = true; name.maxLength = 80;
    name.autofocus = true; name.autocomplete = 'off';
    field.append(label, name);
    const permissions = el('fieldset', 'settings-ai-scopes');
    permissions.append(el('legend', 'sub', l("权限")));
    for (const [scope, title] of Object.entries(scopes)) {
      const row = el('label', 'settings-inline-actions');
      const check = el('input'); check.type = 'checkbox'; check.name = 'scopes'; check.value = scope;
      row.append(check, el('span', '', title));
      permissions.append(row);
    }
    const buttons = el('div', 'settings-inline-actions settings-edit-actions');
    const save = el('button', '', title); save.type = 'submit'; save.disabled = true;
    const cancel = button(l("取消"), ghost, () => prompt.close());
    const message = el('p', 'error'); message.setAttribute('role', 'alert'); message.hidden = true;
    const update = () => { save.disabled = submitting || !name.value.trim() || !form.querySelector('input:checked'); };
    form.addEventListener('input', update);
    buttons.append(cancel, save);
    form.append(field, permissions, message, buttons);
    form.addEventListener('submit', async event => {
      event.preventDefault();
      if (save.disabled) return;
      const selected = new FormData(form).getAll('scopes');
      submitting = true; cancel.disabled = true; message.hidden = true; update();
      try {
        const { token } = await request('/ai/tokens', { method: 'POST', body: { name: name.value, scopes: selected } });
        showToken(prompt, token);
        load().catch(fail);
      } catch (err) {
        if (err.name === 'AbortError') return;
        if (err.status === 401) { fail(err); prompt.close(true); return; }
        setText(message, l("无法创建令牌。")); message.hidden = false;
      } finally { submitting = false; cancel.disabled = false; update(); }
    });
    prompt.dialog.append(el('h2', '', title), form);
    prompt.show();
  }
  modal.show(); load().catch(fail);
  return modal;
}

function showToken(prompt, token) {
  const field = el('div', 'paper-field settings-ai-form');
  const label = el('label', '', l("令牌仅显示一次")); label.htmlFor = 'ai-token-value';
  const value = el('input'); value.id = label.htmlFor; value.readOnly = true; value.value = token;
  const status = el('p', 'sub'); status.setAttribute('role', 'status');
  const copy = button(l("复制令牌"), ghost, () => {});
  copy.setAttribute('command', '--copy'); copy.setAttribute('commandfor', value.id);
  async function copyToken() {
    try {
      await navigator.clipboard.writeText(value.value);
      setText(status, l("已复制"));
    } catch { value.select(); setText(status, l("复制失败，请手动复制。")); }
  }
  if ('commandForElement' in HTMLButtonElement.prototype) value.addEventListener('command', copyToken);
  else copy.addEventListener('click', copyToken);
  const buttons = el('div', 'settings-inline-actions settings-edit-actions');
  buttons.append(button(l("关闭"), ghost, () => prompt.close()), copy);
  field.append(label, value);
  setAttr(prompt.dialog, 'aria-label', l("已创建令牌"));
  prompt.dialog.replaceChildren(el('h2', '', l("已创建令牌")), field, status, buttons);
  value.focus(); value.select();
}

export function openRevisionsDialog(options) {
  const { modal, body, status, error, fail, request, close } = createDataModal(l("AI 修改记录"), options);
  const detail = el('div', 'settings-ai-list');
  const items = el('div', 'settings-ai-list');
  const actions = el('div', 'settings-inline-actions settings-edit-actions');
  let revisions = [], next = 0, pending = false;
  const more = button(l("加载更多"), ghost, () => load(next).catch(fail)); more.hidden = true;
  actions.append(more, close); body.append(detail, items, actions);
  async function load(before = 0) {
    more.disabled = true;
    try {
      const page = await request('/ai/revisions' + (before ? `?before=${before}` : ''));
      revisions = before ? [...revisions, ...page.revisions] : page.revisions;
      next = page.next_before || 0; more.hidden = !next;
      render();
      if (!revisions.length && !detail.childElementCount) setText(status, l("暂无 AI 修改。"));
    } finally { more.disabled = false; }
  }
  function render() {
    const shown = new Set();
    items.replaceChildren();
    for (const item of revisions) {
      const metadata = [() => [item.actor_name, operations[item.operation](), when(item.created_at)].join(' · ')];
      if (item.batch_id) metadata.push(l("批次：{0}", { 0: item.batch_id }));
      if (item.reason) metadata.push(item.reason);
      const controls = [];
      if (item.rolled_back_at) metadata.push(l("已回滚"));
      else {
        controls.push(button(l("回滚"), ghost, () => rollback({ revision_id: item.id })));
        const key = JSON.stringify([item.actor_id, item.batch_id]);
        if (item.batch_id && !shown.has(key)) {
          shown.add(key);
          controls.push(button(l("整批回滚"), ghost, () => rollback({ actor_id: item.actor_id, batch_id: item.batch_id,
            known_revision_ids: revisions.filter(row => row.actor_id === item.actor_id && row.batch_id === item.batch_id).map(row => row.id) })));
        }
      }
      items.append(book(item.title || item.name, metadata, ...controls));
    }
  }
  async function rollback(input) {
    if (pending) return;
    pending = true; error.hidden = true;
    try {
      const result = await request('/ai/revisions/rollback', { method: 'POST', body: input });
      const { rolled_back: done, skipped_deleted: deleted, skipped_modified: modified } = result;
      setText(status, l("已回滚 {0} 条，已删除 {1} 条，有冲突 {2} 条。", { 0: done.length, 1: deleted.length, 2: modified.length }));
      const names = new Map(revisions.map(row => [row.id, row.title || row.name]));
      detail.replaceChildren();
      for (const [title, entries] of [[l("已删除"), deleted], [l("有冲突"), modified]]) {
        if (!entries.length) continue;
        const list = el('ul', 'sub');
        for (const item of entries) list.append(el('li', '', names.get(item.id) || item.name || `#${item.id}`));
        detail.append(el('p', 'sub', title), list);
      }
      if (modified.length) detail.append(button(l("覆盖冲突"), danger, () => confirm(modal.dialog,
        l("覆盖笔记之后的修改？"), l("覆盖冲突"), () => rollback({ ...input, force_conflicts: true,
          confirmed_conflicts: modified.map(({ id, source_hash }) => ({ id, source_hash })) }))));
      await load();
      if (done.length) await options.onDataChanged();
    } catch (err) { fail(err); }
    finally { pending = false; }
  }
  modal.show(); load().catch(fail);
  return modal;
}
