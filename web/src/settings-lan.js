import { button, el } from './dom.js';
import { l, setText, resolveText } from './i18n.js';
import { createConfirmModal, createModal } from './modal.js';
import { snackbar } from './snackbar.js';
import { createPaperPicker } from './picker.js';

const statusPath = '/desktop/lan', pairingPath = '/desktop/lan-pairing';
let cachedPairing, pairingExpiry;

export function clearLANPairing() {
  clearTimeout(pairingExpiry);
  cachedPairing = null;
}

export function createLANSettings({ row, toggle, request, signal }) {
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
  const hint = el('p', 'sub', l("若手机连不上，请确认两台设备在同一 Wi-Fi 或 Tailscale 网络，并允许 Windows 防火墙的专用网络访问。"));
  let state, busy = false, pendingEnabled, dialog, additional = false, showedCode = false;

  function paint() {
    const connected = !!state?.origin;
    const paired = state?.paired === true;
    const deadline = Date.parse(cachedPairing?.payload.expires_at);
    if (deadline <= Date.now()) clearLANPairing();
    const pairing = cachedPairing?.payload;
    if (!pairing && !busy) additional = false;
    const showActions = connected && (!paired || additional);
    toggle.checked = pendingEnabled ?? state?.enabled === true;
    toggle.disabled = !state || busy;
    details.hidden = !toggle.checked;
    setText(address, state?.origin || '');
    network.hidden = (state?.addresses?.length || 0) < 2;
    address.hidden = !connected || !network.hidden;
    picker.disabled = busy;
    setText(status, !connected ? l("等待连接局域网") : paired ? l("已连接手机") : l("等待手机配对"));
    const seconds = pairing ? Math.ceil((deadline - Date.now()) / 1000) : 0;
    qr.hidden = !showActions || !seconds;
    if (qr.hidden) qr.replaceChildren();
    expiry.hidden = !showActions || !(pairing || showedCode);
    const remaining = `${Math.floor(seconds / 60)}:${String(seconds % 60).padStart(2, '0')}`;
    setText(expiry, seconds ? l("配对码剩余 {0}", { 0: remaining }) : l("配对码已过期"));
    actions.hidden = !connected;
    refresh.hidden = copy.hidden = !showActions;
    collapse.hidden = !additional;
    addDevice.hidden = revoke.hidden = !paired || additional;
    hint.hidden = !showActions;
    for (const action of [refresh, collapse, addDevice, revoke]) action.disabled = busy;
    copy.disabled = busy || !seconds;
  }

  function applyStatus(next) {
    if (!next.enabled || next.paired || state?.origin !== next.origin) showedCode = false;
    if (!next.enabled || !next.pairing_pending || cachedPairing?.origin !== next.origin || (next.paired && !additional)) {
      clearLANPairing();
      additional = false;
    }
    state = next;
    const current = next.addresses || [];
    if (current.join(',') !== options.join(',')) {
      options = current;
      picker.setOptions(options.map(ip => [ip, ip]));
    }
    picker.value = next.origin ? new URL(next.origin).hostname : '';
  }

  let active = false, activeGen = 0, clock = null, poll = null, pendingRefresh = false;
  async function showPairing({ renew = false, extra = false, gen = activeGen } = {}) {
    if (renew) clearLANPairing();
    if (!state?.origin || !active || gen !== activeGen || signal.aborted) return;
    const { pairingQRCode } = await import('./lan-qr.js');
    if (!active || gen !== activeGen || signal.aborted) return;
    if (!cachedPairing || Date.parse(cachedPairing.payload.expires_at) <= Date.now()) {
      const payload = await request(pairingPath, { method: 'POST' });
      if (signal.aborted) return;
      const origin = `https://${payload.lan_ips[0]}:${payload.port}`;
      const next = await request(statusPath);
      if (signal.aborted) return;
      additional = extra;
      cachedPairing = { origin, payload };
      pairingExpiry = setTimeout(clearLANPairing, Date.parse(payload.expires_at) - Date.now());
      applyStatus(next);
    }
    if (cachedPairing && active && gen === activeGen && !signal.aborted) {
      showedCode = true;
      qr.replaceChildren(pairingQRCode(cachedPairing.payload.qr_payload, resolveText(l("手机配对二维码"))));
    }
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
      if (!signal.aborted) {
        paint();
        if (pendingRefresh && active) {
          pendingRefresh = false;
          refreshStatus(activeGen);
        }
      }
    }
  }

  const refresh = button(l("刷新二维码"), 'ghost settings-text-action', () =>
    run(() => showPairing({ renew: true, extra: additional })));
  const copy = button(l("复制配对链接"), 'ghost settings-text-action', async () => {
    const pairing = cachedPairing?.payload;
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
      const actions = el('div', 'settings-inline-actions settings-edit-actions');
      actions.append(button(l("关闭"), 'secondary', () => dialog.close()));
      body.append(el('h3', '', title), field, actions);
      dialog.dialog.append(body);
      dialog.show();
      field.focus(); field.select();
    }
  });
  const addDevice = button(l("配对其他设备"), 'ghost settings-text-action', () => run(() => showPairing({ extra: true })));
  const collapse = button(l("收起"), 'ghost settings-text-action', () => {
    clearLANPairing();
    paint();
  });
  const revoke = button(l("断开连接"), 'ghost settings-text-action', () => {
    if (dialog) return;
    dialog = createConfirmModal({
      parent: section, title: l("断开手机连接？"), message: l("已配对的手机下次同步前需要重新配对。"),
      cancelLabel: l("取消"), confirmLabel: l("断开连接"),
      onCancel: () => { dialog = null; },
      onConfirm: () => {
        dialog = null;
        void run(async () => {
          clearLANPairing();
          await request(pairingPath, { method: 'DELETE' });
          applyStatus(await request(statusPath));
          if (!state.paired) await showPairing();
        });
      },
    });
    dialog.show();
  });
  toggle.addEventListener('change', () => {
    const enabled = toggle.checked;
    pendingEnabled = enabled;
    void run(async () => {
      try {
        if (!enabled) clearLANPairing();
        applyStatus(await request(statusPath, { method: 'PATCH', body: { enabled } }));
        if (enabled && !state.paired) await showPairing();
      } finally { pendingEnabled = undefined; }
    });
  });
  picker.addEventListener('change', () => void run(async () => {
    clearLANPairing();
    try {
      applyStatus(await request(statusPath, { method: 'PATCH', body: { address: picker.value } }));
    } catch (error) {
      applyStatus(await request(statusPath));
      throw error;
    }
    if (!state.paired) await showPairing();
  }));
  actions.append(refresh, copy, collapse, addDevice, revoke);
  details.append(address, network, status, qr, expiry, actions, hint);
  section.append(heading);
  row(section, l("允许局域网手机连接"), toggle);
  section.append(details, error);
  paint();
  function refreshStatus(gen) {
    if (busy) {
      pendingRefresh = true;
      return;
    }
    void run(async () => {
      const next = await request(statusPath);
      if (!active || gen !== activeGen || signal.aborted) return;
      applyStatus(next);
      if (state?.enabled && !state.paired) await showPairing({ gen });
    });
  }
  function stopTimers() {
    if (clock) { clearInterval(clock); clock = null; }
    if (poll) { clearInterval(poll); poll = null; }
  }
  section.setActive = nextActive => {
    const on = !!nextActive && !signal.aborted;
    if (on === active) return;
    active = on;
    activeGen++;
    if (!active) {
      pendingRefresh = false;
      stopTimers();
      return;
    }
    const gen = activeGen;
    paint();
    refreshStatus(gen);
    clock = setInterval(paint, 1000);
    poll = setInterval(async () => {
      if (!active || gen !== activeGen || busy || !state?.enabled) return;
      const previous = state;
      try {
        const next = await request(statusPath);
        if (active && gen === activeGen && !busy && state === previous && !signal.aborted) {
          applyStatus(next);
          paint();
          if (next.origin && next.origin !== previous.origin && !next.paired) void run(() => showPairing({ gen }));
        }
      } catch {}
    }, 5000);
  };
  signal.addEventListener('abort', () => {
    active = false;
    if (additional) clearLANPairing();
    stopTimers();
    dialog?.destroy();
  }, { once: true });
  return section;
}
