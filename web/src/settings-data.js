import { el, button, icon } from './dom.js';
import { l, setAttr, setText } from './i18n.js';
import { createConfirmModal, createModal } from './modal.js';
import { errorMessage } from './errors.js';
import { passwordVisibility } from './forms.js';

const ghost = 'ghost settings-text-action';
const warnings = {
  memos_metadata: l("Memos 的空间、评论层级和反应仅保留在导出元数据中。"),
  external_attachments: l("外部附件只保留链接。"),
  markdown_metadata: l("缺少创建日期时使用导入时间。"),
  flomo_html: l("flomo 的富文本样式转换为 Markdown。"),
};
const conflicts = {
  identical: l("内容相同，跳过"),
  changed: l("内容不同，默认跳过"),
  id_collision: l("ID 冲突，分配新 ID"),
};

export function createDataModal(title, options, onDismiss = () => {}) {
  const controller = new AbortController();
  const modal = createModal({ parent: options.root, className: 'card settings-edit', label: title,
    canClose: options.canClose,
    onClose() { controller.abort(); onDismiss(); options.onClose(); } });
  const status = el('p', 'sub'); status.setAttribute('role', 'status');
  const error = el('p', 'error'); error.setAttribute('role', 'alert'); error.hidden = true;
  const body = el('div', 'settings-edit-form paper-form-stack');
  body.append(status, error);
  modal.dialog.append(el('h2', '', title), body);
  function fail(err) {
    if (err.name === 'AbortError') return;
    if (err.status === 401) {
      options.handleFailure(error, err);
      return;
    }
    setText(error, errorMessage(err)); error.hidden = false;
  }
  const request = (path, config = {}) => options.sessionRequest(path, { ...config, controller });
  let readGen = 0;
  function invalidateReads() { readGen++; }
  function firstPage(path, render, { onFresh } = {}) {
    if (options.firstPages.has(path)) render(options.firstPages.get(path), { cached: true });
    else setText(status, l("正在加载…"));
    return reloadPage(path, render, { onFresh });
  }
  async function reloadPage(path, render, { onFresh } = {}) {
    const gen = ++readGen;
    const data = await request(path);
    controller.signal.throwIfAborted();
    if (gen !== readGen) return data;
    options.firstPages.set(path, data);
    onFresh?.(data);
    render(data, { cached: false });
    return data;
  }
  const close = button(l("关闭"), 'secondary', () => modal.close());
  return { modal, body, status, error, fail, request, close, controller, firstPage, reloadPage, invalidateReads };
}

function passwordField(id, name, title, autocomplete) {
  const field = el('div', 'paper-field');
  const label = el('label', '', title); label.htmlFor = id;
  const input = el('input');
  input.id = id; input.name = name; input.type = 'password'; input.autocomplete = autocomplete;
  input.required = true;
  field.append(label, input);
  passwordVisibility(input);
  return field;
}

export function openPasswordDialog(options) {
  const first = options.identity.desktop_local === true && options.identity.password_configured === false;
  const title = first ? l("设置访问密码") : l("修改密码");
  let saving = false;
  const { modal, body, error, fail, controller, close } = createDataModal(title, { ...options, canClose: () => !saving });
  const form = el('form', 'paper-form-stack');
  form.method = 'post'; form.action = '/api/app/v1/account/password';
  const actions = el('div', 'settings-inline-actions settings-edit-actions');
  const save = el('button', 'save', title); save.type = 'submit';
  actions.append(close, save);
  if (!first) form.append(passwordField('account-current-password', 'current_password', l("当前密码"), 'current-password'));
  form.append(passwordField('account-new-password', 'new_password', l("新密码"), 'new-password'), actions);
  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (save.disabled) return;
    saving = save.disabled = close.disabled = true; error.hidden = true;
    options.onDirtyChange();
    try {
      const identity = await options.changePassword(Object.fromEntries(new FormData(form)), controller);
      form.reset(); modal.close(true); options.onPasswordChanged(identity);
    } catch (err) { fail(err); }
    finally { saving = save.disabled = close.disabled = false; options.onDirtyChange(); }
  });
  body.append(form); modal.show();
  return { ...modal, hasChanges: () => saving };
}

export function accountNames(identity) {
  const username = identity.username || identity.user.name.replace(/^users\//, '');
  return { username, display_name: identity.user.display_name?.trim() || username };
}

export function openAccountDialog(options) {
  let saving = false;
  const { modal, body, error, fail, request, close } = createDataModal(l("账号"), { ...options, canClose: () => !saving });
  const form = el('form', 'paper-form-stack');
  const original = accountNames(options.identity);
  function field(name, title, autocomplete) {
    const wrapper = el('div', 'paper-field'), label = el('label', '', title), input = el('input');
    label.htmlFor = input.id = `account-${name}`;
    input.name = name; input.value = original[name]; input.required = true; input.maxLength = 256;
    input.autocomplete = autocomplete;
    wrapper.append(label, input);
    return wrapper;
  }
  const display = field('display_name', l("显示名称"), 'nickname');
  display.querySelector('input').autofocus = true;
  const secondary = el('details', 'settings-advanced account-login-name');
  const summary = el('summary', '', l("登录名"));
  summary.append(icon('M6 9l6 6 6-6'));
  const login = field('username', l("登录名"), 'username');
  login.firstChild.classList.add('sr');
  login.querySelector('input').addEventListener('invalid', () => { secondary.open = true; });
  secondary.append(summary, login);
  form.append(display, secondary);
  const actions = el('div', 'settings-inline-actions settings-edit-actions');
  const save = el('button', 'save', l("保存")); save.type = 'submit';
  actions.append(close, save); form.append(actions);
  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (saving) return;
    const patch = Object.fromEntries([...new FormData(form)].filter(([name, value]) => value.trim() !== original[name]));
    if (!Object.keys(patch).length) { modal.close(); return; }
    saving = save.disabled = close.disabled = true; error.hidden = true;
    options.onDirtyChange();
    try {
      const identity = await request('/account', { method: 'PATCH', body: patch });
      modal.close(true); options.onAccountChanged(identity);
    } catch (err) { fail(err); }
    finally { saving = save.disabled = close.disabled = false; options.onDirtyChange(); }
  });
  body.append(form); modal.show();
  return { ...modal, hasChanges: () => saving };
}

export function openMobileGuide(options, setPassword) {
  const title = l("手机连接指引");
  const modal = createModal({ parent: options.root, className: 'card settings-edit settings-mobile-guide',
    label: title, onClose: options.onClose });
  const credentials = el('dl'), status = el('p', 'sub');
  status.setAttribute('role', 'status');
  function detail(label, value, action) {
    const row = el('div'), description = el('dd');
    description.append(el('span', 'sub', value));
    if (action) description.append(action);
    row.append(el('dt', '', label), description);
    credentials.append(row);
  }
  function copy(label, value) {
    const action = button(l("复制"), ghost, async () => {
      try {
        await navigator.clipboard.writeText(value);
        setText(status, l("已复制"));
      } catch { setText(status, l("复制失败")); }
    });
    setAttr(action, 'aria-label', label);
    return action;
  }
  const { username } = accountNames(options.identity);
  const origin = window.location.origin;
  const unset = options.identity.password_configured === false;
  detail(l("登录名"), username, copy(l("复制登录名"), username));
  detail(l("访问密码"), unset ? l("未设置") : l("已设置"), unset ? button(l("设置访问密码"), ghost, () => {
    modal.close();
    setPassword();
  }) : null);
  detail(l("本机服务地址"), origin, copy(l("复制本机服务地址"), origin));
  const steps = el('ol', 'sub');
  for (const step of [
    l("设置访问密码。"),
    l("用 Cloudflare Tunnel 或 Tailscale Serve 将本机地址映射为 HTTPS，把 HTTPS 地址加入数据目录 config.json 的 web.extra_origins，然后重启 Moerise。"),
    l("在 Android 客户端输入 HTTPS 地址、登录名和密码。"),
  ]) steps.append(el('li', '', step));
  const docs = el('a', 'dlink settings-description-link', l("完整连接说明"));
  docs.href = 'https://github.com/Fermin214/Moerise/blob/main/docs/WINDOWS.md#让-android-连接本机模式';
  docs.target = '_blank'; docs.rel = 'noopener noreferrer';
  const actions = el('div', 'settings-inline-actions settings-edit-actions');
  const close = button(l("关闭"), 'secondary', () => modal.close());
  close.autofocus = true;
  actions.append(docs, close);
  modal.dialog.append(el('h2', '', title), credentials, status, steps, actions);
  modal.show();
  return modal;
}

export function openDataDialog(options) {
  let previewID, committing = false;
  const { modal, body, status, error, fail, close, controller, request } = createDataModal(l("导入与导出"), options, () => {
    if (previewID && !committing) options.sessionRequest('/import/cancel', {
      method: 'POST', body: { preview_id: previewID },
    }).catch(() => {});
  });
  const exportLink = el('a', 'secondary', l("导出 ZIP"));
  exportLink.href = '/api/app/v1/export'; exportLink.download = 'moerise-notes.zip';
  const form = el('form', 'paper-form-stack');
  const field = el('div', 'paper-field');
  const label = el('label', '', l("导入文件")); label.htmlFor = 'notes-import-file';
  const file = el('input'); file.id = 'notes-import-file'; file.name = 'archive'; file.type = 'file';
  file.accept = '.zip,.html,application/zip,text/html'; file.required = true;
  field.append(label, file);
  const preview = el('button', 'save', l("预览导入")); preview.type = 'submit';
  const details = el('div', 'paper-form-stack'); details.hidden = true;
  const actions = el('div', 'settings-inline-actions settings-edit-actions');
  actions.append(close, preview);
  form.append(field, details, actions);
  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (preview.disabled) return;
    preview.disabled = true; error.hidden = true;
    try {
      const selected = file.files[0];
      const format = /\.html$/i.test(selected.name) ? 'flomo' : 'auto';
      const result = await request(`/import/preview?format=${format}`, { method: 'POST', file: selected, timeout: 0 });
      previewID = result.preview_id;
      file.disabled = true; preview.hidden = true;
      setText(status, l("{0} 条笔记，{1} 个附件", { 0: result.notes, 1: result.attachments }));
      const keep = el('input'); keep.type = 'checkbox'; keep.id = 'import-keep-both'; keep.name = 'keep_both';
      const keepLabel = el('label', 'settings-inline-actions');
      keepLabel.append(keep, el('span', '', l("将不同内容另存为新笔记")));
      const confirm = button(l("确认导入"), 'save', async () => {
        confirm.disabled = true; committing = true; error.hidden = true;
        try {
          const report = await options.sessionRequest('/import/commit', { method: 'POST',
            body: { preview_id: previewID, keep_both: keep.checked }, timeout: 0 });
          previewID = null;
          options.onDataChanged();
          if (controller.signal.aborted) return;
          details.hidden = true;
          setText(status, l("已导入 {0} 条，跳过 {1} 条。", { 0: report.created, 1: report.skipped }));
        } catch (err) {
          if (!controller.signal.aborted) {
            previewID = null; details.hidden = true;
            file.disabled = false; preview.hidden = false;
          }
          if (err.status === 401 || !controller.signal.aborted) fail(err);
        } finally { committing = false; }
      });
      const list = el('ul', 'sub');
      for (const item of result.conflicts) list.append(el('li', '', l("{0} · {1}", { 0: item.name.split('/').at(-1), 1: conflicts[item.reason] })));
      details.replaceChildren(...result.warnings.map(warning => el('p', 'sub', warnings[warning])), list);
      if (result.conflicts.some(conflict => conflict.reason === 'changed')) details.append(keepLabel);
      details.append(confirm); details.hidden = false;
    } catch (err) { fail(err); }
    finally { preview.disabled = false; }
  });
  body.append(exportLink, form);
  modal.show();
  return modal;
}

export function openTrashDialog(options) {
  const { modal, body, status, error, fail, close, firstPage, reloadPage, invalidateReads } = createDataModal(l("回收站"), options);
  modal.dialog.classList.add('settings-list-dialog');
  const items = el('div', 'paper-form-stack settings-list-scroll');
  const actions = el('div', 'settings-inline-actions settings-edit-actions');
  let changing = false;
  let trashValidated = false;
  actions.append(close);
  body.append(items, actions);
  function render(result, { cached = false } = {}) {
    if (!cached) trashValidated = true;
    items.replaceChildren();
    clear.hidden = !result.notes.length;
    clear.disabled = !trashValidated || changing;
    setText(status, result.notes.length ? l("{0} 条", { 0: result.notes.length }) : l("回收站为空。"));
    async function change(path, method) {
      if (changing) return;
      changing = true;
      clear.disabled = true;
      invalidateReads();
      error.hidden = true;
      try {
        await options.sessionRequest(path, { method });
        if (method === 'POST') options.onDataChanged();
        await reloadPage('/trash', render);
      }
      catch (err) {
        fail(err);
        if (!trashValidated) reloadPage('/trash', render).catch(() => {});
      }
      finally { changing = false; clear.disabled = !trashValidated || changing; }
    }
    for (const note of result.notes) {
      const path = '/trash/' + encodeURIComponent(note.name.split('/').at(-1));
      const line = el('div', 'settings-trash-row');
      const controls = el('div', 'settings-inline-actions');
      controls.append(button(l("恢复"), ghost, () => change(path + '/restore', 'POST')),
        button(l("永久删除"), 'ghost settings-danger', () => createConfirmModal({
          parent: modal.dialog, title: l("永久删除这条笔记？"), cancelLabel: l("取消"), confirmLabel: l("永久删除"),
          onConfirm: () => change(path, 'DELETE'),
        }).show()));
      line.append(el('span', '', note.content.trim().split('\n')[0].slice(0, 100) || l("附件笔记")), controls);
      items.append(line);
    }
    clear.onclick = () => {
      if (!trashValidated || changing) return;
      createConfirmModal({
        parent: modal.dialog, title: l("清空回收站？"), cancelLabel: l("取消"), confirmLabel: l("永久删除"),
        onConfirm: () => {
          if (!trashValidated || changing) return;
          return change('/trash', 'DELETE');
        },
      }).show();
    };
  }
  const clear = el('button', 'danger', l("清空回收站")); clear.type = 'button'; clear.hidden = true;
  actions.prepend(clear);
  modal.show(); firstPage('/trash', render).catch(err => { clear.disabled = true; fail(err); });
  return modal;
}
