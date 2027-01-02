import { button, el, icon } from './dom.js';
import { l, locale, resolveText, setAttr, setText } from './i18n.js';
import { createConfirmModal, createModal } from './modal.js';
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

function book(title, metadata, ...controls) {
  const line = el('div', 'settings-ai-row');
  const detail = el('div', 'settings-ai-detail');
  detail.append(el('div', '', title), ...metadata.map(value => el('div', 'sub', value)));
  line.append(detail, ...controls);
  return line;
}

export function openTokensDialog(options) {
  const { modal, body, status, error, fail, close, request, firstPage, reloadPage, invalidateReads } = createDataModal(l("访问令牌"), options);
  modal.dialog.classList.add('settings-list-dialog');
  const items = el('div', 'settings-ai-list settings-list-scroll');
  const actions = el('div', 'settings-inline-actions settings-edit-actions');
  let pending = false;
  const create = button(l("创建令牌"), 'save', openCreate);
  actions.append(close, create);
  body.append(items, actions);
  const load = () => reloadPage('/ai/tokens', render);
  function render(data) {
    const tokens = data.tokens.filter(token => !token.revoked_at);
    items.replaceChildren();
    setText(status, tokens.length ? '' : l("暂无访问令牌。"));
    for (const token of tokens) {
      const isOAuth = token.kind === 'oauth';
      const scopeSummary = () => token.scopes.filter(scope => scopes[scope]).map(scope => scopes[scope]()).join(' · ');
      const metadata = isOAuth ? [
        () => [token.client_host ? `OAuth · ${token.client_host}` : 'OAuth', scopeSummary()].filter(Boolean).join(' · '),
        l("授权于：{0}", { 0: () => when(token.created_at) }),
        token.last_used_at ? l("最近使用：{0}", { 0: () => when(token.last_used_at) }) : l("尚未使用"),
      ] : [
        scopeSummary,
        token.last_used_at ? l("最近使用：{0}", { 0: () => when(token.last_used_at) }) : l("尚未使用"),
      ];
      const actionLabel = isOAuth ? l("撤销") : l("删除");
      const remove = button(actionLabel, danger, () => createConfirmModal({
        parent: modal.dialog,
        title: isOAuth ? l("撤销这条授权？") : l("删除这个令牌？"),
        message: isOAuth ? l("撤销后，该连接将立即失去访问权限。") : l("删除后，使用此令牌的客户端将立即失去访问权限。"),
        cancelLabel: l("取消"), confirmLabel: actionLabel,
        onConfirm: async () => {
          if (pending) return;
          pending = true; remove.disabled = true; error.hidden = true; invalidateReads();
          try { await request(`/ai/tokens/${token.id}`, { method: 'DELETE' }); await load(); }
          catch (err) { fail(err); }
          finally { pending = false; remove.disabled = false; }
        },
      }).show());
      const row = book(token.name, metadata, remove);
      row.classList.add('settings-token-row');
      items.append(row);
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
    const save = el('button', 'save', title); save.type = 'submit'; save.disabled = true;
    const cancel = button(l("取消"), 'secondary', () => prompt.close());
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
  modal.show(); firstPage('/ai/tokens', render).catch(fail);
  return modal;
}

function showToken(prompt, token) {
  const field = el('div', 'paper-field settings-ai-form');
  const label = el('label', '', l("令牌仅显示一次")); label.htmlFor = 'ai-token-value';
  const value = el('input'); value.id = label.htmlFor; value.readOnly = true; value.value = token;
  const status = el('p', 'sub'); status.setAttribute('role', 'status');
  const copy = button(l("复制令牌"), 'save', () => {});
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
  buttons.append(button(l("关闭"), 'secondary', () => prompt.close()), copy);
  field.append(label, value);
  setAttr(prompt.dialog, 'aria-label', l("已创建令牌"));
  prompt.dialog.replaceChildren(el('h2', '', l("已创建令牌")), field, status, buttons);
  value.focus(); value.select();
}

export function openRevisionsDialog(options) {
  const { modal, body, status, error, fail, request, close, firstPage, reloadPage, controller } = createDataModal(l("AI 修改记录"), options);
  modal.dialog.classList.add('settings-list-dialog');
  const scroll = el('div', 'settings-list-scroll settings-revision-scroll');
  const detail = el('div', 'settings-ai-list');
  const items = el('div', 'settings-ai-list');
  const actions = el('div', 'settings-inline-actions settings-edit-actions');
  let revisions = [], next = 0, pending = false, rollbackStatus = '', loadGen = 0, paging = false;
  const expanded = new Set();
  const summaries = new Map();
  const more = button(l("加载更多"), 'secondary', () => load(next).catch(fail)); more.hidden = true;
  scroll.append(detail, items);
  actions.append(more, close); body.append(scroll, actions);
  const batchKey = (actorId, batchId) => JSON.stringify([actorId, batchId]);
  function mergeSummaries(page, reset) {
    if (reset) {
      summaries.clear();
      for (const summary of page.batches || []) {
        summaries.set(batchKey(summary.actor_id, summary.batch_id), summary);
      }
      return false;
    }
    let drifted = false;
    for (const summary of page.batches || []) {
      const key = batchKey(summary.actor_id, summary.batch_id);
      const existing = summaries.get(key);
      if (existing) {
        if (existing.latest_id !== summary.latest_id) drifted = true;
      } else {
        summaries.set(key, summary);
      }
    }
    return drifted;
  }
  function showPage(page, before = 0, gen = loadGen) {
    if (gen !== loadGen) return;
    if (!before && paging) return;
    const drifted = mergeSummaries(page, !before);
    if (drifted) {
      error.hidden = false;
      setText(error, l("该批次已有新增修改，已刷新列表，请确认后再回滚。"));
      void load(0).catch(fail);
      return;
    }
    revisions = before ? [...revisions, ...page.revisions.filter(item => !revisions.some(row => row.id === item.id))] : page.revisions;
    next = page.next_before || 0; more.hidden = !next;
    render();
    setText(status, rollbackStatus || (revisions.length ? '' : l("暂无 AI 修改。")));
  }
  async function load(before = 0) {
    const gen = ++loadGen;
    if (before) paging = true;
    else paging = false;
    more.disabled = true;
    try {
      if (before) showPage(await request(`/ai/revisions?before=${before}`), before, gen);
      else await reloadPage('/ai/revisions', page => showPage(page, 0, gen));
    } finally {
      if (gen === loadGen) {
        paging = false;
        more.disabled = false;
      }
    }
  }
  function render() {
    const activeFocusKey = items.contains(document.activeElement) ? document.activeElement.dataset.focusKey : '';
    const groups = new Map(), latest = new Map();
    items.replaceChildren();
    for (const item of revisions) {
      if (!item.rolled_back_at && !latest.has(item.name)) latest.set(item.name, item.id);
      const key = item.batch_id ? batchKey(item.actor_id, item.batch_id) : item.id;
      if (!groups.has(key)) groups.set(key, []);
      groups.get(key).push(item);
    }
    let batchIndex = 0;
    for (const [key, group] of groups.entries()) {
      const first = group[0], section = el('section', 'settings-ai-batch');
      if (first.batch_id) {
        const summary = summaries.get(key);
        const total = summary ? summary.total : group.length;
        const active = summary ? summary.active : group.filter(item => !item.rolled_back_at).length;
        const noteCount = summary ? summary.note_count : new Set(group.map(item => item.name)).size;
        const batchReason = summary ? (summary.reason || '') : '';
        const isOpen = expanded.has(key);
        const panelId = `settings-ai-batch-panel-${++batchIndex}`;
        const header = el('div', 'settings-ai-row settings-ai-batch-header');
        const toggle = button('', 'settings-ai-batch-toggle', () => {
          if (expanded.has(key)) expanded.delete(key);
          else expanded.add(key);
          const open = expanded.has(key);
          toggle.setAttribute('aria-expanded', String(open));
          list.hidden = !open;
        });
        toggle.dataset.focusKey = `toggle:${key}`;
        toggle.setAttribute('aria-expanded', String(isOpen));
        toggle.setAttribute('aria-controls', panelId);
        const chevron = icon('M6 9l6 6 6-6');
        const detailBox = el('div', 'settings-ai-detail');
        detailBox.append(el('div', '', first.actor_name));
        const countLabel = () => {
          if (!summary) return resolveText(l("已加载 {0} 条", { 0: group.length }));
          return total > noteCount
            ? resolveText(l("涉及 {0} 篇（{1} 条修改）", { 0: noteCount, 1: total }))
            : resolveText(l("涉及 {0} 篇", { 0: noteCount }));
        };
        const metaParts = [() => [countLabel(), when(first.created_at), active === 0 ? resolveText(l("已回滚")) : ''].filter(Boolean).join(' · ')];
        if (batchReason) metaParts.push(batchReason);
        if (summary && group.length < total) metaParts.push(l("已加载 {0}/{1} 条", { 0: group.length, 1: total }));
        for (const meta of metaParts) detailBox.append(el('div', 'sub', meta));
        toggle.append(chevron, detailBox);
        header.append(toggle);
        if (active > 0) {
          const payload = {
            actor_id: first.actor_id,
            batch_id: first.batch_id,
            known_revision_ids: group.slice(0, 1000).map(row => row.id),
          };
          if (summary?.latest_id > 0) payload.expected_latest_id = summary.latest_id;
          const batchRollback = button(l("整批回滚"), ghost, () => rollback(payload));
          batchRollback.dataset.focusKey = `rollback:${key}`;
          setAttr(batchRollback, 'aria-label', l("整批回滚 {0}（涉及 {1} 篇）", { 0: first.actor_name, 1: noteCount }));
          header.append(batchRollback);
        }
        section.append(header);
        const list = el('div', 'settings-ai-batch-items');
        list.id = panelId;
        list.hidden = !isOpen;
        for (const item of group) {
          const metadata = [() => [operations[item.operation](), when(item.created_at)].join(' · ')];
          if (item.reason && item.reason !== batchReason) metadata.push(item.reason);
          if (item.rolled_back_at) metadata.push(l("已回滚"));
          const controls = latest.get(item.name) === item.id ? [button(l("回滚"), ghost, () => rollback({ revision_id: item.id }))] : [];
          list.append(book(item.title || item.name, metadata, ...controls));
        }
        section.append(list);
      } else {
        for (const item of group) {
          const metadata = [() => [item.actor_name, operations[item.operation](), when(item.created_at)].join(' · ')];
          if (item.reason) metadata.push(item.reason);
          if (item.rolled_back_at) metadata.push(l("已回滚"));
          const controls = latest.get(item.name) === item.id ? [button(l("回滚"), ghost, () => rollback({ revision_id: item.id }))] : [];
          section.append(book(item.title || item.name, metadata, ...controls));
        }
      }
      items.append(section);
    }
    if (activeFocusKey) {
      const restored = [...items.querySelectorAll('[data-focus-key]')].find(node => node.dataset.focusKey === activeFocusKey);
      restored?.focus({ preventScroll: true });
    }
  }
  async function rollback(input) {
    if (pending) return;
    pending = true; error.hidden = true;
    try {
      const result = await options.sessionRequest('/ai/revisions/rollback', { method: 'POST', body: input });
      const { rolled_back: done, skipped_deleted: deleted, skipped_modified: modified } = result;
      if (done.length) {
        const boundaries = new Map();
        for (const entry of done) {
          const prev = boundaries.get(entry.name);
          boundaries.set(entry.name, prev === undefined ? entry.id : Math.min(prev, entry.id));
        }
        const stamp = new Date().toISOString();
        const rolledCounts = new Map();
        revisions = revisions.map(item => {
          if (!item.rolled_back_at && boundaries.has(item.name) && item.id >= boundaries.get(item.name)) {
            if (item.batch_id) {
              const key = batchKey(item.actor_id, item.batch_id);
              rolledCounts.set(key, (rolledCounts.get(key) || 0) + 1);
            }
            return { ...item, rolled_back_at: stamp };
          }
          return item;
        });
        for (const [key, summary] of summaries.entries()) {
          if (input.batch_id && key === batchKey(input.actor_id, input.batch_id) && !modified.length) {
            summaries.set(key, { ...summary, active: 0 });
          } else if (rolledCounts.has(key)) {
            summaries.set(key, { ...summary, active: Math.max(0, summary.active - rolledCounts.get(key)) });
          }
        }
        options.firstPages?.delete('/ai/revisions');
        options.onDataChanged();
      }
      if (controller.signal.aborted) return;
      rollbackStatus = l("已回滚 {0} 条，已删除 {1} 条，有冲突 {2} 条。", { 0: done.length, 1: deleted.length, 2: modified.length });
      setText(status, rollbackStatus);
      const names = new Map(revisions.map(row => [row.id, row.title || row.name]));
      detail.replaceChildren();
      for (const [title, entries] of [[l("已删除"), deleted], [l("有冲突"), modified]]) {
        if (!entries.length) continue;
        const list = el('ul', 'sub');
        for (const item of entries) list.append(el('li', '', names.get(item.id) || item.name || `#${item.id}`));
        detail.append(el('p', 'sub', title), list);
      }
      if (modified.length) {
        const { expected_latest_id: _ignored, ...baseInput } = input;
        detail.append(button(l("覆盖冲突"), 'danger settings-conflict-action', () => createConfirmModal({
          parent: modal.dialog, title: l("覆盖笔记之后的修改？"),
          cancelLabel: l("取消"), confirmLabel: l("覆盖冲突"),
          onConfirm: () => rollback({ ...baseInput, force_conflicts: true,
            confirmed_conflicts: modified.map(({ id, source_hash }) => ({ id, source_hash })) }),
        }).show()));
      }
      render();
      await load();
    } catch (err) {
      if (err?.code === 'BATCH_CHANGED') {
        error.hidden = false;
        setText(error, l("该批次已有新增修改，已刷新列表，请确认后再回滚。"));
        await load().catch(fail);
      } else fail(err);
    } finally { pending = false; }
  }
  modal.show();
  const initialGen = ++loadGen;
  firstPage('/ai/revisions', page => showPage(page, 0, initialGen)).catch(fail);
  return modal;
}
