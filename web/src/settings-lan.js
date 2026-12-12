import { button, el } from './dom.js';
import { l, setText, resolveText } from './i18n.js';
import { createModal } from './modal.js';
import { snackbar } from './snackbar.js';
import { createPaperPicker } from './picker.js';

const statusPath = '/desktop/lan', pairingPath = '/desktop/lan-pairing';

export function mountLANSettings(parent, { row, toggle, request, signal }) {
  const section = el('section', 'settings-data-group settings-lan');
  const heading = el('h3', '', l("手机同步"));
  const details = el('div', 'settings-lan-details');
  const address = el('p', 'settings-lan-address');
  const network = el('div');
  const picker = createPaperPicker([]);
  picker.id = 'settings-lan-address';
  row(network, l("局域网地址"), picker);
  let options = [];
  const status = el('p', 'sub');
  const qr = el('div', 'settings-lan-qr');
  const expiry = el('p', 'sub');
  const error = el('p', 'error');
  error.setAttribute('role', 'alert');
  const actions = el('div', 'settings-lan-actions');
  const controls = el('div', 'settings-lan-actions');
  const hint = el('p', 'sub', l("若手机连不上，请确认两台设备在同一 Wi-Fi，并允许 Windows 防火墙的专用网络访问。"));
  let state, pairing, busy = false, pendingEnabled, dialog;

  function paint() {
    const connected = !!state?.origin;
    toggle.checked = pendingEnabled ?? state?.enabled === true;
    toggle.disabled = !state || busy;
    details.hidden = !toggle.checked;
    setText(address, state?.origin || '');
    network.hidden = (state?.addresses?.length || 0) < 2;
    address.hidden = !connected || !network.hidden;
    picker.disabled = busy;
    setText(status, !connected ? l("等待连接局域网") : state.paired ? l("已配对") : l("等待手机配对"));
    const seconds = pairing ? Math.max(0, Math.ceil((Date.parse(pairing.expires_at) - Date.now()) / 1000)) : 0;
    qr.hidden = seconds === 0;
    expiry.hidden = !pairing;
    if (pairing) {
      const remaining = `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`;
      setText(expiry, seconds ? l("配对码剩余 {0}", { 0: remaining }) : l("配对码已过期"));
    }
    for (const action of [refresh, revoke, reset]) action.disabled = busy;
    copy.disabled = busy || seconds === 0;
  }

  function applyStatus(next) {
    if (pairing && !pairing.lan_ips.some(ip => `https://${ip}:${pairing.port}` === next.origin)) pairing = null;
    state = next;
    const current = next.addresses || [];
    if (current.join(',') !== options.join(',')) {
      options = current;
      picker.setOptions(options.map(ip => [ip, ip]));
    }
    picker.value = next.origin ? new URL(next.origin).hostname : '';
  }

  async function generate() {
    const { pairingQRCode } = await import('./lan-qr.js');
    pairing = await request(pairingPath, { method: 'POST' });
    const svg = pairingQRCode(pairing.qr_payload, resolveText(l("手机配对二维码")));
    qr.replaceChildren(svg);
    applyStatus(await request(statusPath));
  }

  async function run(action) {
    if (busy || signal.aborted) return;
    busy = true;
    error.hidden = true;
    paint();
    try { await action(); }
    catch (cause) {
      if (!signal.aborted && cause.name !== 'AbortError') {
        setText(error, cause.code === 'LAN_UNAVAILABLE' ? l("电脑暂时无法开启局域网连接，请检查网络后重试。") : l("手机同步设置未能保存，请重试。"));
        error.hidden = false;
      }
    } finally {
      busy = false;
      if (!signal.aborted) paint();
    }
  }

  function confirm(title, message, actionLabel, action) {
    if (dialog) return;
    dialog = createModal({ parent: section, className: 'card settings-edit', label: title,
      onClose: () => { dialog = null; } });
    const body = el('div', 'settings-card');
    const buttons = el('div', 'settings-inline-actions settings-edit-actions');
    buttons.append(button(l("取消"), 'ghost settings-text-action', () => dialog.close()),
      button(actionLabel, 'ghost settings-danger', () => { dialog.close(); void run(action); }));
    body.append(el('h2', '', title), el('p', 'sub', message), buttons);
    dialog.dialog.append(body);
    dialog.show();
  }

  const refresh = button(l("刷新二维码"), 'ghost settings-text-action', () => run(generate));
  const copy = button(l("复制配对链接"), 'ghost settings-text-action', async () => {
    if (!pairing || Date.parse(pairing.expires_at) <= Date.now()) return;
    try {
      await navigator.clipboard.writeText(pairing.qr_payload);
      snackbar(l("配对链接已复制。"));
    } catch {
      const title = l("复制配对链接");
      if (dialog) return;
      dialog = createModal({ parent: section, className: 'card settings-edit', label: title,
        onClose: () => { dialog = null; } });
      const body = el('div', 'settings-card'), field = el('textarea', 'settings-lan-copy');
      field.value = pairing.qr_payload;
      field.readOnly = true;
      field.setAttribute('aria-label', resolveText(title));
      body.append(el('h3', '', title), field, button(l("关闭"), 'ghost settings-text-action', () => dialog.close()));
      dialog.dialog.append(body);
      dialog.show();
      field.focus(); field.select();
    }
  });
  const revoke = button(l("断开所有已配对手机"), 'ghost settings-text-action', () => confirm(
    l("断开所有已配对手机？"), l("手机下次同步前需要重新配对。"), l("断开连接"), async () => {
      await request(pairingPath, { method: 'DELETE' });
      pairing = null;
      applyStatus(await request(statusPath));
    },
  ));
  const reset = button(l("重新生成证书"), 'ghost settings-text-action', () => confirm(
    l("重新生成配对证书？"), l("已有连接将断开，手机需要扫描新的二维码。"), l("重新生成证书"), async () => {
      pairing = null;
      applyStatus(await request('/desktop/lan-certificate', { method: 'POST' }));
      if (state.origin) await generate();
    },
  ));
  toggle.addEventListener('change', () => {
    const enabled = toggle.checked;
    pendingEnabled = enabled;
    void run(async () => {
      try {
        applyStatus(await request(statusPath, { method: 'PATCH', body: { enabled } }));
        if (enabled) await generate();
      } finally { pendingEnabled = undefined; }
    });
  });
  picker.addEventListener('change', () => void run(async () => {
    try {
      applyStatus(await request(statusPath, { method: 'PATCH', body: { address: picker.value } }));
      await generate();
    } catch (error) {
      applyStatus(await request(statusPath));
      throw error;
    }
  }));
  actions.append(refresh, copy);
  controls.append(revoke, reset);
  details.append(address, network, status, qr, expiry, actions, hint, controls);
  section.append(heading);
  row(section, l("允许局域网手机连接"), toggle);
  section.append(details, error);
  parent.append(section);
  paint();
  void run(async () => {
    applyStatus(await request(statusPath));
    if (state.origin) await generate();
  });
  const clock = setInterval(paint, 1000);
  const poll = setInterval(async () => {
    if (busy || !state?.enabled) return;
    try {
      const next = await request(statusPath);
      if (!busy && !signal.aborted) { applyStatus(next); paint(); }
    } catch {}
  }, 5000);
  signal.addEventListener('abort', () => {
    clearInterval(clock);
    clearInterval(poll);
    dialog?.destroy();
  }, { once: true });
}
