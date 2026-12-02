import { el, button } from './dom.js';
import { l, setText } from './i18n.js';
import { createModal } from './modal.js';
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
  function firstPage(path, render) {
    if (options.firstPages.has(path)) render(options.firstPages.get(path));
    else setText(status, l("正在加载…"));
    return reloadPage(path, render);
  }
  async function reloadPage(path, render) {
    const data = await request(path);
    controller.signal.throwIfAborted();
    options.firstPages.set(path, data);
    render(data);
  }
  const close = button(l("关闭"), ghost, () => modal.close());
  return { modal, body, status, error, fail, request, close, controller, firstPage, reloadPage };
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
  const title = l("修改密码");
  const { modal, body, error, fail, request, close } = createDataModal(title, options);
  const form = el('form', 'paper-form-stack');
  form.method = 'post'; form.action = '/api/app/v1/account/password';
  const actions = el('div', 'settings-inline-actions settings-edit-actions');
  const save = el('button', 'save', l("修改密码")); save.type = 'submit';
  actions.append(close, save);
  form.append(passwordField('account-current-password', 'current_password', l("当前密码"), 'current-password'),
    passwordField('account-new-password', 'new_password', l("新密码"), 'new-password'), actions);
  form.addEventListener('submit', async event => {
    event.preventDefault();
    if (save.disabled) return;
    save.disabled = true; error.hidden = true;
    try {
      await request('/account/password', { method: 'POST', body: Object.fromEntries(new FormData(form)) });
      form.reset(); modal.close(); options.onPasswordChanged();
    } catch (err) { fail(err); }
    finally { save.disabled = false; }
  });
  body.append(form); modal.show();
  return modal;
}

export function openDataDialog(options) {
  let previewID, committing = false;
  const { modal, body, status, error, fail, close, controller, request } = createDataModal(l("导入与导出"), options, () => {
    if (previewID && !committing) options.sessionRequest('/import/cancel', {
      method: 'POST', body: { preview_id: previewID },
    }).catch(() => {});
  });
  const exportButton = button(l("导出 ZIP"), ghost, async () => {
    exportButton.disabled = true; error.hidden = true;
    try {
      await request('/export?check=1', { timeout: 0 });
      controller.signal.throwIfAborted();
      const link = el('a');
      link.href = '/api/app/v1/export'; link.download = 'moerise-notes.zip';
      link.click();
    } catch (err) {
      fail(err);
    } finally {
      exportButton.disabled = false;
    }
  });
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
  body.append(exportButton, form);
  modal.show();
  return modal;
}

export function openTrashDialog(options) {
  const { modal, body, status, error, fail, request, close, firstPage, reloadPage } = createDataModal(l("回收站"), options);
  modal.dialog.classList.add('settings-list-dialog');
  const items = el('div', 'paper-form-stack settings-list-scroll');
  const actions = el('div', 'settings-inline-actions settings-edit-actions');
  let changing = false;
  actions.append(close);
  body.append(items, actions);
  function confirm(title, action) {
    const prompt = createModal({ parent: modal.dialog, className: 'card settings-edit', label: title });
    const buttons = el('div', 'settings-inline-actions settings-edit-actions');
    buttons.append(button(l("取消"), ghost, () => prompt.close()), button(l("永久删除"), 'ghost settings-danger', async () => {
      prompt.close();
      await action();
    }));
    prompt.dialog.append(el('h2', '', title), buttons); prompt.show();
  }
  function render(result) {
    items.replaceChildren();
    clear.hidden = !result.notes.length;
    setText(status, result.notes.length ? l("{0} 条", { 0: result.notes.length }) : l("回收站为空。"));
    async function change(path, method) {
      if (changing) return;
      changing = true;
      error.hidden = true;
      try {
        await options.sessionRequest(path, { method });
        if (method === 'POST') options.onDataChanged();
        await reloadPage('/trash', render);
      }
      catch (err) { fail(err); }
      finally { changing = false; }
    }
    for (const note of result.notes) {
      const path = '/trash/' + encodeURIComponent(note.name.split('/').at(-1));
      const line = el('div', 'settings-trash-row');
      const controls = el('div', 'settings-inline-actions');
      controls.append(button(l("恢复"), ghost, () => change(path + '/restore', 'POST')),
        button(l("永久删除"), 'ghost settings-danger', () => confirm(l("永久删除这条笔记？"), () => change(path, 'DELETE'))));
      line.append(el('span', '', note.content.trim().split('\n')[0].slice(0, 100) || l("附件笔记")), controls);
      items.append(line);
    }
    clear.onclick = () => confirm(l("清空回收站？"), () => change('/trash', 'DELETE'));
  }
  const clear = el('button', 'ghost settings-danger', l("清空回收站")); clear.type = 'button'; clear.hidden = true;
  actions.prepend(clear);
  modal.show(); firstPage('/trash', render).catch(fail);
  return modal;
}
