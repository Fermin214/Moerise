import { l, setText, setAttr, resolveText, locale, monthLabel, weekdays, initI18n, localize } from './i18n.js';
import { Draft, readAttachments, readDraft, readPendingCreates, rejectedDraft, restorePendingCreate, updatePendingCreates, withComposerDraft, writeComposerDraft, writeDraft } from './draft.js';
import { errorMessage as errorText } from './errors.js';
import { pages, notePath, filters, timelineURL, safeFrom, detailURL, noteID, validNote, rasterImage, attachmentURL } from './routes.js';
import { el, button } from './dom.js';
import { observeFoldedBodies, renderNoteCard, renderReadingCard } from './notes.js';
import { bindAttachmentDrop, createMarkdownEditor } from './editor.js';
import { createTimeline } from './timeline.js';
import { createNoteStore } from './store.js';
import { cachedIdentity, createNoteCache, snapshotKey } from './note-cache.js';
import { createImageCache } from './image-cache.js';
import { createClient, validIdentity, sessionOwner } from './client.js';
import { closeMenus } from './menus.js';
import { bindSearchInput } from './search-input.js';
import { createLeaveGuard } from './leave-guard.js';
import { createModal } from './modal.js';
import { passwordVisibility } from './forms.js';
import { createRouter } from './router.js';
import { bindImageCache, carryImageSize, clearMedia, exportImageSizes, hydrateImageSizes, onImageSize, withEagerImages } from './media.js';
import { flipTaskAtOffset, markdownTags } from './markdown.js';
import { initShell } from './shell.js';
import { connectPrivacy, disconnectPrivacy, diagnose, resultOf, usage } from './privacy.js';
import { syncStatus } from './sync-status.js';
import { dismissSnackbar, snackbar } from './snackbar.js';
import { animateMotion, motionPositions, moveFrom } from './motion.js';
import { serviceDate, nextServiceDay, timelineTime } from './timeline-time.js';
import { createPaperPicker, closePaperPicker } from './picker.js';
import { initTheme } from './theme.js';
import { createComposerAttachments } from './composer-attachments.js';
import { closeGallery } from './gallery.js';

const $ = id => document.getElementById(id);
const isOAuthPage = location.pathname === '/oauth/authorize';
const authEyes = ['password', 'setup-token', 'setup-password'].map(id => passwordVisibility($(id)));
const logoutKey = 'moerise.logout-pending';
let logoutCSRF = null;
try { logoutCSRF = sessionStorage.getItem(logoutKey); } catch {}
function setLogoutCSRF(token) {
  logoutCSRF = token;
  try {
    if (token) sessionStorage.setItem(logoutKey, token);
    else sessionStorage.removeItem(logoutKey);
  } catch {}
}
const shell = initShell(() => {
  searchInput.cancel();
  $('q').value = sourceTimeline().values.query;
  loadSidebar();
}, updateSearchModes, dismissSearch);
const draft = new Draft(), viewports = new Map(), createQueue = new Map();
const composerAttachments = createComposerAttachments($('draft-attachments'), draft, updateComposer, $('workspace'));
let composerDraftKey = null, storedComposerDraft = null;
const writingTags = () => store?.selectWritingTags() ?? [];
const composerEditor = createMarkdownEditor({
  host: $('composer-editor'), id: 'content', ariaLabel: l("写点什么"), placeholder: l("此刻……"),
  onFiles: readComposerFiles, writingTags, writingToolbar: $('composer').querySelector('.bar'),
  onChange: value => {
    if (!identity || draft.content === value) return;
    draft.content = value;
    composerDraftKey = value ? crypto.randomUUID() : null;
    const owner = sessionOwner(identity);
    writeComposerDraft(owner, { key: composerDraftKey, content: value }).then(saved => {
      if (saved !== undefined && (sessionOwner(identity) ?? draftOwner) === owner) storedComposerDraft = saved;
    });
    updateComposer();
  },
  onSubmit: () => { if (!$('save').disabled) $('composer').requestSubmit(); },
});
const resetComposerDrop = bindAttachmentDrop($('composer'), readComposerFiles);
const editors = new Map(), pendingWrites = new Map(), failures = new Map();
const noteRefreshes = new Map();
const refreshSync = Symbol('refresh');
const noteSizes = new Map();
const expandedNotes = new Set();
const measuredCards = new Map();
let cardMeasureFrame = null;
const cardObserver = new ResizeObserver(entries => {
  for (const entry of entries) {
    const card = entry.target;
    if (!card.isConnected || card.skipped) continue;
    const height = entry.borderBoxSize?.[0]?.blockSize || card.getBoundingClientRect().height;
    const width = entry.borderBoxSize?.[0]?.inlineSize || card.clientWidth;
    const key = `${card.dataset.name}:${card.dataset.sourceHash}:${Math.round(width)}`;
    noteSizes.delete(key); noteSizes.set(key, height);
    measuredCards.set(card, height);
  }
  while (noteSizes.size > 512) noteSizes.delete(noteSizes.keys().next().value);
  if (cardMeasureFrame === null) cardMeasureFrame = requestAnimationFrame(() => {
    cardMeasureFrame = null;
    for (const [card, height] of measuredCards) {
      if (!card.isConnected) continue;
      const size = `auto ${height}px`;
      if (card.style.containIntrinsicBlockSize !== size) card.style.containIntrinsicBlockSize = size;
      if ([...card.parentElement.children].indexOf(card) >= 6 && card.getBoundingClientRect().top >= innerHeight) card.classList.add('timeline-deferred');
    }
    measuredCards.clear();
  });
});
const sidebarCommits = new Map();
let serviceDay = '', serviceDayTimer = null, focusSyncTimer = null, foregroundSyncTimer = null;
let epoch = 0, viewSequence = 0;
let identity = null, authBusy = false, store = null;
let activeCreate = null, createRecovery = null, backgroundSync = null;
let manualSync = false;
const replicaIdleWaiters = new Map();
let replicaIdleFrame = null;
let loginAutofillTimer;
let savedEcho;
let draftOwner = null;
let timeline = null;
const keptFilter = { selected: false };
let month = '', calendarMode = 'day', calendarYear = 0, calendarYearPageStart = 0, routeReturnKey = null;
const shortMonths = ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'];
let monthDirection = 0, lastSyncAt = null;
let moduleReload = false;
let lastTimeline = { path: '/', values: filters('') };
let settingsPage = null, sessionSettings = null;
let settingsAccount = null;
let mapPage = null, mapView = null, mapSnapshot = null;
let mapReplicaRevision = 0, mapSnapshotRevision = -1;
let settingsModule, mapModule, discoveryModule, warmController, cancelWarmIdle;
let discoveryPage = null, discovery = null;
let sessionPhase = 'checking', sessionProbe, sessionExpiryTimer, cachedDrafts;
const sessionOnline = () => sessionPhase === 'online';
let oauthController = null;
const imageCache = createImageCache({
  onUnauthorized: () => expire({ code: 'SESSION_UNAUTHORIZED' }),
});
bindImageCache(imageCache);
const noteCache = createNoteCache(signedOut => {
  imageCache.invalidate();
  if (isOAuthPage) {
    client.cancel();
    oauthController?.handleSignOut(signedOut);
    return;
  }
  expire(signedOut ? null : { code: 'SESSION_UNAUTHORIZED' }, true, false);
});
const client = createClient({
  generation: () => epoch, session: () => identity, canRequest: sessionOnline,
  onSession: refreshIdentity,
  onUnauthorized: expire,
  onOwnerChange: () => expire({ code: 'SESSION_UNAUTHORIZED' }, false),
});
const { request, sessionRequest } = client;
let capabilitiesRequest;
let searchModels, embeddingAvailable = null;
function setEmbeddingAvailability(available) {
  embeddingAvailable = available;
  timeline?.semanticAvailabilityChanged?.();
}
function updateSearchModes() {
  if (!identity || !sessionOnline()) return;
  if (searchModels) return searchModels;
  const pending = sessionRequest('/models').catch(() => null).then(models => {
    if (searchModels !== pending) return;
    searchModels = null;
    const embedding = models?.embedding;
    if (embedding?.enabled === false || embedding?.configured === false) {
      setEmbeddingAvailability(false);
      return;
    }
    if (embedding?.enabled === true && embedding.configured === true) {
      const status = models?.index_status;
      if (typeof status === 'string') {
        setEmbeddingAvailability(status === 'ready');
        return;
      }
      const idx = models?.vector_index;
      if (idx && typeof idx.ready === 'boolean') {
        setEmbeddingAvailability(idx.ready);
        return;
      }
      const unavailable = idx && !idx.active_generation && (idx.state === 'waiting' || idx.state === 'unavailable');
      setEmbeddingAvailability(!unavailable);
    }
  });
  searchModels = pending;
  return pending;
}
function readCapabilities(timeout) {
  if (!capabilitiesRequest) {
    const pending = request('/capabilities', { timeout }).catch(error => {
      if (capabilitiesRequest === pending) capabilitiesRequest = null;
      throw error;
    });
    capabilitiesRequest = pending;
  }
  return capabilitiesRequest;
}
const searchInput = bindSearchInput($('q'), {
  onInput: query => sidebarFilter({ query }),
  onSubmit: async query => {
    const current = sourceTimeline();
    if (query !== current.values.query || !isTimeline()) {
      await navigate(timelineURL(current.path, { ...current.values, query }));
    }
    const submittedTimeline = timeline;
    if (query.trim() && submittedTimeline) {
      if (embeddingAvailable === null && sessionOnline()) await updateSearchModes();
      if (timeline === submittedTimeline && sourceTimeline().values.query === query) {
        submittedTimeline.requestRelated?.({ explicit: true });
      }
    }
  },
});
const discoveryCard = (note, className, bottomTags = true, showOpenButton = true) => renderReadingCard(note, {
  className, formatTime, formatDate, openNote, bottomTags, showOpenButton,
  onTag: tag => navigate(timelineURL('/', { tags: [tag] })),
});
const pageDirty = () => settingsPage?.hasChanges();
const dirtyEditor = () => [...editors.values()].some(editor => editor.hasChanges());
const leaveGuard = createLeaveGuard(() => createQueue.size || [...pendingWrites.values()].some(operation => operation.busy || operation.editAttempt) ||
  (!!identity && (pageDirty() || !!draft.content || !!draft.attachments.length || dirtyEditor())));
const router = createRouter({
  isDirty: () => pageDirty() || dirtyEditor(), confirmLeave: () => leaveGuard.confirm(),
  beforeNavigate: (writeHistory = true) => { shell.closeNavigation(); searchInput.cancel(); rememberView(writeHistory); },
  onChange: kind => {
    if (!identity) return;
    for (const editor of editors.values()) editor.discard();
    showRoute({ focus: kind !== 'filter' });
  },
});

const canFocusComposer = () => identity && !pageDirty() && !editors.size && !document.querySelector('dialog[open]');
Object.defineProperties(window, {
  __moeriseFocusComposer: {
    async value() {
      if (!canFocusComposer()) return false;
      if (router.url !== '/') await navigate('/');
      if (!canFocusComposer() || $('composer').hidden) return false;
      composerEditor.focus();
      return composerEditor.isFocused();
    },
  },
  __moeriseHasUnsavedChanges: { value: () => leaveGuard.hasChanges() || sessionSettings?.hasPendingWrites() === true },
});

function showError(element, err) {
  setText(element, err ? errorText(err) : '');
  element.hidden = !err;
}
function aborted() { return new DOMException('Stale request', 'AbortError'); }
function stale(generation) { if (generation !== epoch) throw aborted(); }
function invalidate() {
  epoch++; viewSequence++;
  sessionProbe = cachedDrafts = null;
  clearTimeout(sessionExpiryTimer);
  keptFilter.selected = false;
  cancelRoutePreheat();
  noteRefreshes.clear();
  syncStatus.reset();
  dismissSnackbar(); lastSyncAt = null;
  capabilitiesRequest = null;
  searchModels = null;
  embeddingAvailable = null;
  clearTimeout(focusSyncTimer); stopForegroundSync(); backgroundSync = null; store = null;
  manualSync = false;
  cancelAnimationFrame(replicaIdleFrame); replicaIdleFrame = null;
  for (const release of replicaIdleWaiters.keys()) release();
  replicaIdleWaiters.clear();
  closeGallery();
  for (const task of createQueue.values()) releaseCreatePreview(task);
  createRecovery?.destroy();
  timeline?.destroy(); timeline = null;
  sessionSettings?.dispose(); settingsPage = sessionSettings = null;
  settingsAccount?.remove(); settingsAccount = null;
  mapPage?.destroy(); mapPage = null;
  discoveryPage?.destroy(); discoveryPage = null;
  sidebarCommits.clear();
  client.cancel();
  searchInput.cancel();
  activeCreate = null;
  resetComposerDrop();
  return epoch;
}
function updateStargazing(enabled = identity?.stargazing_enabled !== false) {
  if (identity) identity.stargazing_enabled = enabled;
  document.querySelectorAll('a[data-route][href="/map"]').forEach(link => { link.hidden = !enabled; });
  if (enabled) { scheduleRoutePreheat(); return; }
  mapView = mapSnapshot = null;
  if (identity && location.pathname === '/map') {
    mapPage?.destroy(); mapPage = null;
    if (history.state?.mapView || history.state?.mapReader) {
      history.replaceState({ ...history.state, mapView: null, mapReader: null }, '');
    }
    setText($('capability'), l("折枝已关闭。")); $('capability').hidden = false;
  }
}
function clearDrafts({ discard = false } = {}) {
  let discardedDraft;
  if (discard) {
    const owner = sessionOwner(identity);
    discardedDraft = writeComposerDraft(owner, null);
    try { updatePendingCreates(owner, { clear: true }); } catch {}
    for (const [name, operation] of pendingWrites) {
      if (operation.editAttempt) writeDraft(owner, name, null);
    }
  }
  for (const editor of editors.values()) editor.discard(discard);
  editors.clear(); pendingWrites.clear(); failures.clear(); draft.clear();
  composerDraftKey = storedComposerDraft = null;
  createQueue.clear();
  draftOwner = null;
  return discardedDraft;
}
function hidePrivate({ resume = false, probing = false, discard = false } = {}) {
  shell.reset();
  composerAttachments.reset();
  clearTimeout(savedEcho);
  $('composer-status').classList.remove('shown'); setText($('composer-status'), '');
  let discardedDraft;
  if (resume) {
    draftOwner ||= sessionOwner(identity);
    for (const [name, operation] of pendingWrites) {
      if (operation.method === 'DELETE' && operation.busy) operation.unconfirmed = true;
      operation.busy = false;
      failures.set(name, { code: 'NOTE_SAVE_UNCONFIRMED' });
    }
    for (const editor of editors.values()) editor.suspend();
    for (const task of createQueue.values()) if (task.status === 'sending') {
      task.status = 'failed'; task.error = { code: 'NOTE_SAVE_UNCONFIRMED' };
    }
  } else discardedDraft = clearDrafts({ discard });
  $('app').hidden = $('workspace').hidden = $('oauth-consent').hidden = true;
  $('oauth-consent').replaceChildren();
  setSessionPhase('checking');
  $('auth').hidden = probing;
  $('retry-session').hidden = true;
  for (const id of ['notes', 'related-notes', 'tags', 'filters', 'calendar', 'create-failures']) $(id).replaceChildren();
  $('related-search').hidden = true;
  composerEditor.setValue('');
  for (const id of ['q', 'attachment-input', 'username', 'password']) $(id).value = '';
  for (const update of authEyes) update(true);
  for (const id of ['save-error', 'list-error']) showError($(id), null);
  $('empty').hidden = $('account').hidden = true;
  setText($('account-name'), setText($('calendar-title'), ''));
  $('calendar-today').hidden = true;
  $('calendar').classList.remove('ym');
  cardObserver.disconnect(); observeFoldedBodies($('notes')); noteSizes.clear(); expandedNotes.clear(); measuredCards.clear(); clearMedia();
  viewports.clear();
  discovery?.clear();
  discovery = null;
  mapView = mapSnapshot = null;
  clearTimeout(serviceDayTimer);
  month = serviceDay = ''; calendarMode = 'day'; calendarYear = calendarYearPageStart = 0; identity = null; routeReturnKey = null;
  lastTimeline = { path: '/', values: filters('') };
  closeMenus(); closePaperPicker(); leaveGuard.update();
  return discardedDraft;
}
function loginReady() { return !!$('username').value.trim() && !!$('password').value; }
function updateLoginButton() { $('login').disabled = authBusy || !loginReady(); }
function monitorLoginAutofill() {
  clearInterval(loginAutofillTimer);
  updateLoginButton();
  if (!authBusy && !$('auth').hidden && !$('login-form').hidden && !document.hidden) {
    loginAutofillTimer = setInterval(updateLoginButton, 150);
  }
}
function authControls({ busy = false, login = true, setup = false } = {}) {
  authBusy = busy;
  $('auth').setAttribute('aria-busy', String(busy));
  $('login-form').hidden = !login || setup;
  $('setup-form').hidden = !setup;
  for (const input of $('setup-form').elements) input.disabled = busy;
  $('retry-logout').hidden = !logoutCSRF || busy;
  for (const id of ['username', 'password']) $(id).disabled = busy;
  $('auth').querySelector('[data-language]').disabled = busy;
  for (const update of authEyes) update();
  monitorLoginAutofill();
}
function expire(err, resume = true, clearCache = true) {
  if (clearCache) {
    noteCache.invalidate();
    imageCache.invalidate();
  }
  disconnectPrivacy(true);
  leaveGuard.cancel(); router.cancel();
  invalidate(); hidePrivate({ resume }); authControls();
  showError($('auth-error'), err);
  $('username').focus();
}
function handleFailure(element, err) {
  if (err.name === 'AbortError') return;
  diagnose(err);
  if (err.status === 401) expire(err);
  else showError(element, err);
}
function localToday() {
  const now = Date.now();
  try { return serviceDate(identity?.timezone, now); }
  catch { return serviceDate('UTC', now); }
}
function refreshServiceDay(timezoneChanged = false) {
  clearTimeout(serviceDayTimer);
  if (!identity) return;
  const now = Date.now();
  let timezone = identity.timezone, day;
  try { day = serviceDate(timezone, now); }
  catch { timezone = 'UTC'; day = serviceDate(timezone, now); }
  const changed = serviceDay !== day;
  const previous = serviceDay;
  if (changed) {
    serviceDay = day;
    const calendar = $('calendar');
    if (calendarMode === 'day') {
      calendar.querySelector('.today')?.classList.remove('today');
      calendar.querySelector(`[data-date="${day}"]`)?.classList.add('today');
    }
    if (!timezoneChanged && month === previous.slice(0, 7) && month && month !== day.slice(0, 7) &&
        calendarMode === 'day' && !sidebarDate() && !calendar.contains(document.activeElement)) {
      month = day.slice(0, 7);
      loadSidebar(null, { calendarOnly: true });
    } else if (month && previous.slice(0, 7) !== day.slice(0, 7)) {
      loadSidebar(null, { calendarOnly: true, preserveFocus: true });
    }
  }
  if (changed || timezoneChanged) $('notes').querySelectorAll('.note-colophon time').forEach(localize);
  if (!document.hidden) serviceDayTimer = setTimeout(refreshServiceDay,
    Math.max(1, nextServiceDay(timezone, now, day) - Date.now()));
}
function formatTimelineTime(value) {
  return () => timelineTime(value, identity?.timezone, serviceDay, locale() === 'en');
}
function formatTime(value) {
  if (!Number.isFinite(Date.parse(value))) return '';
  return () => {
    try {
      const parts = Object.fromEntries(new Intl.DateTimeFormat('en-CA-u-ca-gregory-nu-latn', {
        timeZone: identity?.timezone, year: 'numeric', month: '2-digit', day: '2-digit',
        hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
      }).formatToParts(new Date(value)).map(part => [part.type, part.value]));
      return `${parts.year}-${parts.month}-${parts.day} ${parts.hour}:${parts.minute}`;
    } catch { return ''; }
  };
}
function formatDate(value) {
  if (!Number.isFinite(Date.parse(value))) return '';
  return () => {
    try {
      const { year, month, day } = Object.fromEntries(new Intl.DateTimeFormat('en-CA-u-ca-gregory-nu-latn', {
        timeZone: identity?.timezone, year: 'numeric', month: '2-digit', day: '2-digit',
      }).formatToParts(new Date(value)).map(part => [part.type, part.value]));
      return locale() === 'en' ? new Intl.DateTimeFormat('en-US', {
        timeZone: identity?.timezone, year: 'numeric', month: 'short', day: 'numeric',
      }).format(new Date(value)) : `${year}年${Number(month)}月${Number(day)}日`;
    } catch { return ''; }
  };
}
const isTimeline = () => location.pathname === '/' || location.pathname === '/archived';
function sourceTimeline() {
  const detail = notePath.test(location.pathname);
  const source = detail ? safeFrom(new URLSearchParams(location.search).get('from')) : router.url;
  const url = new URL(source, location.origin);
  if (!['/', '/archived'].includes(url.pathname)) return lastTimeline;
  return { path: url.pathname, values: filters(url.search) };
}
function sidebarFilter(change) {
  const source = sourceTimeline();
  navigate(timelineURL(source.path, { ...source.values, query: $('q').value, ...change }));
}
function dismissSearch() {
  searchInput.cancel();
  if (!$('q').value && !sourceTimeline().values.query) return;
  $('q').value = '';
  sidebarFilter({ query: '' });
}
function sidebarTagContext() {
  if (isTimeline()) return { path: location.pathname, values: filters(location.search) };
  if (notePath.test(location.pathname)) {
    const from = new URL(safeFrom(new URLSearchParams(location.search).get('from')), location.origin);
    if (from.pathname === '/' || from.pathname === '/archived') return { path: from.pathname, values: filters(from.search) };
  }
  return { path: '/', values: filters('') };
}
const sidebarDate = () => location.pathname === '/' ? filters(location.search).date : '';
function recordSync() {
  lastSyncAt = Date.now();
  window.dispatchEvent(new Event('moerisesync'));
}
function rememberView(writeHistory = true) {
  if (writeHistory && identity && (mapPage || notePath.test(location.pathname))) {
    const state = mapPage ? { mapView } : { returnKey: routeReturnKey };
    history.replaceState({ ...history.state, ...state }, '');
  }
  timeline?.remember(writeHistory);
}
function navigate(url, options) { return router.navigate(url, options); }
function openNote(note) { navigate(detailURL(note.name, router.url), { returnKey: router.key }); }
function renderDetail() {
  const detail = notePath.exec(location.pathname);
  if (!detail || !store) return;
  const name = `memos/${detail[1]}`;
  const note = store.getVisibleNote(name);
  $('notes').setAttribute('aria-busy', String(!note && !store.hydrated));
  renderList(note ? [note] : []);
  $('empty').hidden = !!note || !store.hydrated;
}
function replicaChanged(change) {
  mapReplicaRevision++;
  if (!timeline && keptFilter.selected && !store.countPinned('NORMAL')) keptFilter.selected = false;
  scheduleRoutePreheat();
  composerEditor.refreshTags();
  for (const editor of editors.values()) editor.refreshTags();
  const visible = timeline?.update(change);
  if (!change.optimistic && change.entering && timeline && !visible && !$('composer').hidden) echoSaved();
  renderDetail();
  loadSidebar(null, { preserveFocus: true });
  discoveryPage?.updateNotes();
  mapPage?.updateNote();
}
function setSessionPhase(phase) {
  sessionPhase = phase;
  composerEditor.setReadOnly(phase !== 'online');
  for (const card of $('notes').children) refreshTaskControls(card);
  for (const control of $('composer').querySelectorAll('[data-format]')) control.disabled = !sessionOnline();
  $('offline-session').hidden = phase !== 'offline';
  $('offline-reconnect').disabled = !!sessionProbe;
  if (phase !== 'online') {
    stopForegroundSync();
    cancelRoutePreheat();
  }
}
function allowWrite(element) {
  if (sessionOnline()) return true;
  const error = { code: sessionPhase === 'checking' ? 'SESSION_CHECKING' : 'SESSION_READ_ONLY' };
  if (element) showError(element, error);
  else snackbar(errorText(error));
  return false;
}
function watchSessionExpiry() {
  clearTimeout(sessionExpiryTimer);
  if (sessionOnline() || !identity) return;
  const remaining = Date.parse(identity.expires_at) - Date.now();
  if (remaining <= 0) expire({ code: 'SESSION_UNAUTHORIZED' });
  else if (remaining > 0) sessionExpiryTimer = setTimeout(watchSessionExpiry, Math.min(remaining, 2_147_483_647));
}
let lastPrunedAttachmentKey = '';
function saveNoteSnapshot() {
  if (!sessionOnline() || !identity || !store) return;
  const current = store;
  noteCache.schedule(identity, () => {
    const snapshot = current.snapshot();
    if (snapshot && imageCache.active) {
      const valid = new Set();
      for (const note of snapshot.notes) {
        for (const item of note.attachments || []) {
          if (item?.name && rasterImage(item.type)) valid.add(item.name);
        }
      }
      const pruneKey = [...valid].sort().join('\0');
      if (pruneKey !== lastPrunedAttachmentKey) {
        lastPrunedAttachmentKey = pruneKey;
        imageCache.pruneMissing(valid).catch(() => {});
      }
    }
    return snapshot ? { ...snapshot, imageSizes: exportImageSizes() } : null;
  });
}
onImageSize(saveNoteSnapshot);
function refreshIdentity(value) {
  const timezoneChanged = identity.timezone !== value.timezone;
  identity = value; updateAccountName(); updateStargazing();
  if (timezoneChanged) {
    refreshServiceDay(true); month = sidebarDate().slice(0, 7) || serviceDay.slice(0, 7);
    loadSidebar();
    timeline?.update({});
  }
  saveNoteSnapshot();
}
async function loadSessionDraft(session) {
  const owner = sessionOwner(session), opening = epoch;
  const { savedDraft, pending } = await withComposerDraft(owner, ({ read, clear }) => {
    const pending = readPendingCreates(owner);
    if (draftOwner === owner) return { savedDraft: null, pending };
    const saved = read();
    if (saved?.key && pending.some(item => item.key === saved.key)) {
      clear();
      return { savedDraft: { key: null, content: '' }, pending };
    }
    return { savedDraft: saved, pending };
  }).catch(() => ({ savedDraft: null, pending: readPendingCreates(owner) }));
  stale(opening);
  if (draftOwner && draftOwner !== owner) clearDrafts();
  if (savedDraft) {
    draft.content = savedDraft.content;
    composerDraftKey = savedDraft.key;
    storedComposerDraft = savedDraft.content ? savedDraft : null;
  }
  for (const item of pending) {
    if (!createQueue.has(item.key)) {
      createQueue.set(item.key, {
        attempt: restorePendingCreate(item), tokens: [], status: 'failed', error: { code: 'NOTE_SAVE_UNCONFIRMED' },
      });
      syncStatus.start(item.key, { write: true })('unknown');
    }
  }
  draftOwner = null;
  composerEditor.setValue(draft.content);
  updateComposer(); renderCreateFailures();
}
function firstScreenImageNames(notes) {
  const ordered = (notes || [])
    .filter(note => !note.state || note.state === 'NORMAL')
    .slice()
    .sort((a, b) => Date.parse(b.create_time || '') - Date.parse(a.create_time || ''));
  const names = [];
  for (const note of ordered) {
    for (const item of note.attachments || []) {
      if (item?.name && rasterImage(item.type)) names.push(item.name);
      if (names.length >= 6) return names;
    }
  }
  return names;
}
function preheatFirstScreenBounded(notes, budgetMs = 80) {
  const names = firstScreenImageNames(notes);
  if (!names.length) return Promise.resolve();
  return Promise.race([
    imageCache.preheat(names),
    new Promise(resolve => setTimeout(resolve, budgetMs)),
  ]);
}
function openWorkspace(session, snapshot) {
  identity = session;
  imageCache.configure(snapshotKey(location.origin, session), noteCache.epoch(), !session.desktop_local);
  hydrateImageSizes(snapshot?.imageSizes);
  store = createNoteStore({ request: sessionRequest, onChange: replicaChanged, onConfirmed: saveNoteSnapshot, snapshot });
  updateStargazing();
  $('auth').hidden = true;
  $('app').hidden = $('workspace').hidden = false;
  $('password').value = '';
  for (const update of authEyes) update(true);
  monitorLoginAutofill();
  updateAccountName();
  $('account').hidden = false;
  updateComposer(); renderCreateFailures();
  refreshServiceDay(); month = serviceDay.slice(0, 7);
  return showRoute();
}
async function enter(value, restored = false, snapshot = null) {
  const session = validIdentity(value), key = snapshotKey(location.origin, session);
  let sameOwner = identity && sessionOwner(identity) === sessionOwner(session);
  const cachedKey = noteCache.key();
  if ((identity && !sameOwner) || (cachedKey && cachedKey !== key)) {
    const clearing = Promise.all([noteCache.invalidate(), imageCache.invalidate()]);
    invalidate(); hidePrivate({ probing: true });
    sameOwner = false;
    const opening = epoch;
    await clearing;
    stale(opening);
  }
  noteCache.signedIn();
  lastPrunedAttachmentKey = '';
  imageCache.configure(key, noteCache.epoch(), !session.desktop_local);
  imageCache.setOnline(true);
  const generation = epoch;
  if (snapshot?.key === key && !sameOwner) {
    await preheatFirstScreenBounded(snapshot.notes);
    stale(generation);
  }
  await (sameOwner ? cachedDrafts : loadSessionDraft(session));
  stale(generation);
  const reconnecting = sameOwner && !sessionOnline();
  setSessionPhase('online');
  clearTimeout(sessionExpiryTimer);
  let opened;
  if (sameOwner) {
    refreshIdentity(session);
    if (reconnecting) {
      if (mapPage) mapPage.reconnect();
      else if (!settingsPage && !discoveryPage && !isTimeline() && !notePath.test(location.pathname)) opened = showRoute();
      if (isTimeline() && sourceTimeline().values.query.trim() && embeddingAvailable === null) updateSearchModes();
      timeline?.semanticAvailabilityChanged?.();
    }
    showError($('save-error'), null); showError($('list-error'), null);
  } else {
    opened = openWorkspace(session, snapshot?.key === key ? snapshot : null);
    if (store.hydrated) saveNoteSnapshot();
  }
  sendCreates();
  connectPrivacy(identity, sessionRequest, restored && location.pathname === '/' ? performance.now() : null, readCapabilities);
  const initialSync = syncReplica({ silent: store.hydrated });
  startForegroundSync();
  scheduleRoutePreheat();
  Promise.resolve(opened).then(async () => {
    const module = await import('./discovery.js');
    if (!identity || generation !== epoch) return;
    getDiscovery(module).preheat({
      review: location.pathname !== '/review', walk: location.pathname !== '/walk',
    }, initialSync);
  }).catch(() => {});
  await opened;
  if (generation === epoch && identity) for (const editor of editors.values()) editor.show();
}
function updateAccountName() {
  const name = identity.user.display_name?.trim() || identity.username || identity.user.name.replace(/^users\//, '');
  setText($('account-name'), name);
  settingsPage?.updateAccount();
}
function connectionFailure(error) { return ['NETWORK_ERROR', 'REQUEST_TIMEOUT'].includes(error.code); }
function offline() {
  if (!identity) return;
  setSessionPhase('offline');
  imageCache.setOnline(false);
  watchSessionExpiry();
  timeline?.semanticAvailabilityChanged?.();
}
function reconnect() {
  if (!identity || sessionOnline() || sessionProbe) return;
  const generation = epoch;
  const probe = sessionProbe = request('/session', { timeout: 8_000 });
  $('offline-reconnect').disabled = true;
  probe.then(value => enter(value, true)).catch(error => {
    if (generation !== epoch || error.name === 'AbortError') return;
    if (error.status === 401) expire(error);
    else offline();
  }).finally(() => {
    if (sessionProbe === probe) sessionProbe = null;
    $('offline-reconnect').disabled = !!sessionProbe;
  });
}
async function restore() {
  if (logoutCSRF) {
    authBusy = false;
    return logout();
  }
  let generation = invalidate();
  hidePrivate({ probing: true }); authControls({ busy: true, login: false }); showError($('auth-error'), null);
  if (noteCache.signedOut()) {
    $('auth').hidden = false;
    authControls();
    return;
  }
  const probe = sessionProbe = request('/session', { timeout: 8_000 });
  imageCache.setOnline(false);
  let confirmed = false;
  const cache = noteCache.read().then(async snapshot => {
    if (!snapshot || generation !== epoch) return null;
    if (!confirmed) {
      const session = cachedIdentity(snapshot);
      imageCache.configure(snapshot.key, snapshot.cacheEpoch, true);
      await preheatFirstScreenBounded(snapshot.notes);
      if (generation !== epoch || confirmed) return snapshot;
      cachedDrafts = loadSessionDraft(session).catch(() => {});
      openWorkspace(session, snapshot).catch(() => {});
      watchSessionExpiry();
    }
    return snapshot;
  });
  try {
    const value = await probe;
    stale(generation); confirmed = true;
    const snapshot = await cache;
    stale(generation); authControls();
    await enter(value, true, snapshot);
  } catch (err) {
    if (generation !== epoch || err.name === 'AbortError') return;
    if (connectionFailure(err)) {
      await cache;
      if (generation !== epoch) return;
      if (identity) { authControls(); offline(); return; }
    }
    confirmed = true;
    if (err.status === 401) {
      expire(null);
      generation = epoch;
    } else if (identity) {
      invalidate(); hidePrivate(); generation = epoch;
    }
    let capabilities, failure = err;
    if (err.status === 401 || err.status === 503) {
      try { capabilities = await readCapabilities(4_000); }
      catch (error) {
        if (error.name === 'AbortError') return;
        if (err.status !== 401) failure = error;
      }
    }
    if (generation !== epoch) return;
    $('auth').hidden = false;
    if (capabilities?.setup_required) {
      authControls({ setup: true });
      return;
    }
    if (capabilities?.notes === 'migrating_from_memos') {
      authControls({ login: false });
      showError($('auth-error'), { code: 'MIGRATING_FROM_MEMOS' });
      return;
    }
    const needsRetry = failure.status !== 401;
    authControls({ login: !needsRetry });
    showError($('auth-error'), needsRetry ? failure : null);
    $('retry-session').hidden = !needsRetry;
  } finally {
    if (sessionProbe === probe) sessionProbe = null;
    $('offline-reconnect').disabled = !!sessionProbe;
  }
}
if (!isOAuthPage) $('setup-form').addEventListener('submit', async event => {
  event.preventDefault();
  if (authBusy) return;
  const body = Object.fromEntries(new FormData(event.currentTarget));
  const generation = invalidate();
  authControls({ busy: true, setup: true }); showError($('auth-error'), null);
  let claimed = false;
  try {
    await request('/setup', { method: 'POST', body });
    claimed = true;
    $('setup-form').reset();
    $('username').value = body.username;
    const capabilities = await readCapabilities();
    if (capabilities.notes === 'ready') {
      const value = await request('/session', { method: 'POST', body: { username: body.username, password: body.password } });
      stale(generation); authControls();
      await enter(value);
    } else {
      authControls({ login: false });
      showError($('auth-error'), { code: 'MIGRATING_FROM_MEMOS' });
    }
  } catch (err) {
    if (generation !== epoch || err.name === 'AbortError') return;
    authControls({ setup: !claimed });
    showError($('auth-error'), err);
  } finally {
    body.password = body.setup_token = '';
  }
});
$('login-form').addEventListener('input', updateLoginButton);
$('login-form').addEventListener('change', updateLoginButton);
$('login-form').addEventListener('keydown', event => {
  if (event.key === 'Enter') updateLoginButton();
});
if (!isOAuthPage) $('login-form').addEventListener('submit', async event => {
  event.preventDefault();
  if (authBusy || logoutCSRF || !loginReady()) return;
  const generation = invalidate();
  authControls({ busy: true }); showError($('auth-error'), null);
  const body = { username: $('username').value.trim(), password: $('password').value };
  try {
    const value = await request('/session', { method: 'POST', body });
    stale(generation); authControls();
    await enter(value);
  } catch (err) {
    if (generation !== epoch || err.name === 'AbortError') return;
    authControls(); showError($('auth-error'), err); $('password').focus();
  } finally { body.password = ''; }
});
async function logout({ localOnly = false } = {}) {
  if (authBusy) return;
  if (identity && !(await leaveGuard.confirm())) return;
  if (authBusy) return;
  const token = localOnly ? null : logoutCSRF || identity?.csrf_token;
  if (!token && !identity) return;
  const clearing = identity && Promise.all([
    noteCache.invalidate({ signedOut: !token || !!noteCache.key() }),
    imageCache.invalidate(),
  ]);
  setLogoutCSRF(token);
  disconnectPrivacy(true);
  history.replaceState({ ...history.state, mapView: null }, '');
  const generation = invalidate();
  const discardedDraft = hidePrivate({ discard: true });
  authControls({ busy: true, login: false }); showError($('auth-error'), null);
  try {
    await Promise.all([discardedDraft, clearing]);
    stale(generation);
    if (token) await request('/session', { method: 'DELETE', headers: { 'X-CSRF-Token': token } });
  } catch (err) {
    if (generation !== epoch) return;
    if (err.status !== 401 && (err.status !== 403 || err.code !== 'CSRF_REJECTED')) {
      authControls({ login: false });
      showError($('auth-error'), err);
      $('retry-logout').focus();
      return;
    }
  }
  setLogoutCSRF(null); authControls(); $('username').focus();
}

function renderFilters() {
  const values = filters(location.search), box = $('filters');
  const previous = [...box.querySelectorAll('.fc')];
  box.hidden = false;
  const positions = motionPositions(previous);
  box.replaceChildren();
  const chips = [
    ...values.tags.map(tag => ({ label: `#${tag}`, remove: () => sidebarFilter({ tags: values.tags.filter(item => item !== tag) }) })),
    ...(values.date ? [{ label: values.date, remove: () => sidebarFilter({ date: '' }) }] : []),
  ];
  box.hidden = !chips.length;
  if (chips.length) box.append(el('span', '', l("筛选")));
  for (const chip of chips) {
    const span = el('span', 'fc', chip.label);
    span.dataset.name = chip.label;
    const remove = button('×', '', chip.remove);
    setAttr(remove, 'aria-label', l("移除筛选 {0}", { 0: chip.label }));
    span.append(remove); box.append(span);
  }
  if (chips.length) box.append(button(l("清除全部"), 'ghost', () => sidebarFilter({ tags: [], date: '' })));
  const next = box.querySelectorAll('.fc');
  moveFrom(next, positions);
  for (const chip of next) if (!previous.some(node => node.dataset.name === chip.dataset.name)) {
    animateMotion(chip, [{ transform: 'scale(.92)', opacity: 0 }, { transform: 'none', opacity: 1 }], 'tactile');
  }
  for (const chip of previous) {
    const position = positions.get(chip.dataset.name);
    if (!position || [...next].some(node => node.dataset.name === chip.dataset.name)) continue;
    chip.inert = true;
    Object.assign(chip.style, { position: 'fixed', inset: 'auto', top: `${position.top}px`, left: `${position.left}px`, zIndex: '11' });
    document.body.append(chip);
    animateMotion(chip, [{ transform: 'none', opacity: 1 }, { transform: 'scale(.92)', opacity: 0 }], 'tactile')
      .finished.catch(() => {}).then(() => chip.remove());
  }
}
function commitSidebar(host, preserveFocus, render) {
  if (preserveFocus && host.contains(document.activeElement)) sidebarCommits.set(host, render);
  else {
    sidebarCommits.delete(host);
    render();
  }
}
function loadSidebar(_event, { calendarOnly = false, preserveFocus = false } = {}) {
  if (!store) return;
  const { path, values } = sidebarTagContext();
  if (!calendarOnly) commitSidebar($('tags'), preserveFocus, () =>
    renderTags(store.selectTags(path === '/archived' ? 'ARCHIVED' : 'NORMAL'), values.tags));
  commitSidebar($('calendar'), preserveFocus, () => renderCalendar(sidebarDate()));
}
function renderTags(items, selectedTags) {
  const host = $('tags');
  const selected = new Set(selectedTags);
  const matches = items.filter(item => typeof item?.tag === 'string' && Number.isInteger(item.count) && item.count >= 0)
    .sort((a, b) => b.count - a.count || a.tag.localeCompare(b.tag));
  const existing = [...host.children];
  if (matches.length && existing.length === matches.length &&
      matches.every((item, index) => existing[index].dataset.tag === item.tag && existing[index].dataset.count === String(item.count))) {
    for (let index = 0; index < matches.length; index++) {
      const on = selected.has(matches[index].tag);
      existing[index].classList.toggle('on', on);
      existing[index].setAttribute('aria-pressed', String(on));
    }
    return;
  }
  const fragment = document.createDocumentFragment();
  for (const item of matches) {
    const on = selected.has(item.tag);
    const link = button('', `ent tag-row${on ? ' on' : ''}`, () => {
      const { path, values } = sidebarTagContext();
      const tags = values.tags.includes(item.tag) ? values.tags.filter(tag => tag !== item.tag) : [...values.tags, item.tag];
      navigate(timelineURL(path, { ...values, query: isTimeline() ? $('q').value : values.query, tags }));
    });
    link.dataset.tag = item.tag;
    link.dataset.count = String(item.count);
    link.setAttribute('aria-pressed', String(on)); link.title = item.tag;
    link.append(el('span', '', item.tag), el('em', '', String(item.count)));
    fragment.append(link);
  }
  if (!matches.length && store.hydrated) fragment.append(el('p', 'sub', l("暂无标签")));
  host.replaceChildren(fragment);
}
function renderCalendar(selected) {
  const [year, number] = month.split('-').map(Number);
  const currentMonth = serviceDay.slice(0, 7);
  const offset = (new Date(year, number - 1, 1).getDay() + 6) % 7, size = new Date(year, number, 0).getDate();
  const currentYear = Number(currentMonth.slice(0, 4)) || year;
  const currentMonthNumber = Number(currentMonth.slice(5, 7)) || number;
  const calendar = $('calendar');
  calendar.dataset.rows = String(Math.ceil((offset + size) / 7));
  const title = $('calendar-title');
  const todayBtn = $('calendar-today');
  const prevBtn = $('month-prev');
  const nextBtn = $('month-next');
  const offCurrent = calendarMode === 'day' ? month !== currentMonth
    : calendarMode === 'month' ? (calendarYear !== currentYear || month !== currentMonth)
    : (month !== currentMonth || calendarYearPageStart > currentYear || calendarYearPageStart + 11 < currentYear);
  todayBtn.hidden = !currentMonth || !offCurrent;
  if (calendarMode === 'day') {
    calendar.classList.remove('ym');
    setText(title, monthLabel(year, number, true));
    setAttr(title, 'aria-label', l("选择年月"));
    setAttr(prevBtn, 'aria-label', l("上个月"));
    setAttr(nextBtn, 'aria-label', l("下个月"));
    const days = store.selectCalendar('NORMAL', month, identity.timezone);
    calendar.replaceChildren(...weekdays.map(label => el('span', '', label)));
    const counts = new Map(days.map(day => [day.date, day.count]));
    for (let i = 0; i < offset; i++) {
      const blank = button('', 'blank', () => {}); blank.disabled = true; blank.tabIndex = -1; calendar.append(blank);
    }
    const today = serviceDay;
    for (let day = 1; day <= size; day++) {
      const date = `${month}-${String(day).padStart(2, '0')}`, count = counts.get(date) || 0;
      const cell = button(String(day), [selected === date ? 'sel' : count > 1 ? 'h2' : count ? 'h1' : '', date === today ? 'today' : ''].join(' '),
        () => navigate(timelineURL('/', location.pathname === '/'
          ? { ...filters(location.search), query: $('q').value, date: sidebarDate() === date ? '' : date }
          : { date })));
      cell.dataset.date = date;
      setAttr(cell, 'aria-label', l("{0}，{1} 条笔记", { 0: date, 1: count }));
      cell.setAttribute('aria-pressed', String(selected === date));
      calendar.append(cell);
    }
  } else if (calendarMode === 'month') {
    calendar.classList.add('ym');
    setText(title, l("{0}年", { 0: calendarYear }));
    setAttr(title, 'aria-label', l("选择年份"));
    setAttr(prevBtn, 'aria-label', l("上一年"));
    setAttr(nextBtn, 'aria-label', l("下一年"));
    const counts = store.selectCalendarMonths('NORMAL', calendarYear, identity.timezone);
    const items = [];
    for (let m = 1; m <= 12; m++) {
      const ym = `${String(calendarYear).padStart(4, '0')}-${String(m).padStart(2, '0')}`;
      const count = counts.get(m) || 0;
      const isSelected = calendarYear === year && m === number;
      const isToday = calendarYear === currentYear && m === currentMonthNumber;
      const cell = button('', [isSelected ? 'sel' : count >= 5 ? 'h2' : count > 0 ? 'h1' : '', isToday ? 'today' : ''].join(' '), () => {
        month = ym;
        calendarMode = 'day';
        monthDirection = 0;
        loadSidebar(null, { calendarOnly: true });
      });
      cell.dataset.month = ym;
      setAttr(cell, 'aria-label', l("{0}，{1} 条笔记", { 0: ym, 1: count }));
      cell.setAttribute('aria-pressed', String(isSelected));
      const chip = el('span', 'ym-chip');
      setText(chip, () => locale() === 'en' ? shortMonths[m - 1] : `${m}月`);
      cell.append(chip);
      items.push(cell);
    }
    calendar.replaceChildren(...items);
  } else {
    calendar.classList.add('ym');
    const start = calendarYearPageStart, end = start + 11;
    setText(title, `${start}–${end}`);
    setAttr(title, 'aria-label', l("返回选月"));
    setAttr(prevBtn, 'aria-label', l("上十二年"));
    setAttr(nextBtn, 'aria-label', l("下十二年"));
    const counts = store.selectCalendarYears('NORMAL', identity.timezone);
    const items = [];
    for (let y = start; y <= end; y++) {
      const count = counts.get(y) || 0;
      const isSelected = y === year;
      const isToday = y === currentYear;
      const cell = button('', [isSelected ? 'sel' : count >= 20 ? 'h2' : count > 0 ? 'h1' : '', isToday ? 'today' : ''].join(' '), () => {
        calendarYear = y;
        calendarMode = 'month';
        monthDirection = 0;
        loadSidebar(null, { calendarOnly: true });
      });
      cell.dataset.year = String(y);
      setAttr(cell, 'aria-label', l("{0}，{1} 条笔记", { 0: String(y), 1: count }));
      cell.setAttribute('aria-pressed', String(isSelected));
      cell.append(el('span', 'ym-chip', String(y)));
      items.push(cell);
    }
    calendar.replaceChildren(...items);
  }
  if (monthDirection) {
    animateMotion(calendar, [{ transform: `translateX(${monthDirection * 12}px)`, opacity: .45 }, { transform: 'none', opacity: 1 }]);
    monthDirection = 0;
  }
}
function changeMonth(delta) {
  if (calendarMode === 'month') {
    const next = calendarYear + delta;
    if (next < 1000 || next > 9999) return;
    calendarYear = next;
    monthDirection = delta;
    loadSidebar(null, { calendarOnly: true });
    return;
  }
  if (calendarMode === 'year') {
    const next = Math.max(1000, Math.min(9988, calendarYearPageStart + delta * 12));
    if (next === calendarYearPageStart) return;
    calendarYearPageStart = next;
    monthDirection = delta;
    loadSidebar(null, { calendarOnly: true });
    return;
  }
  const [year, number] = month.split('-').map(Number), date = new Date(year, number - 1 + delta, 1);
  if (date.getFullYear() < 1000 || date.getFullYear() > 9999) return;
  month = `${date.getFullYear()}-${String(date.getMonth() + 1).padStart(2, '0')}`;
  monthDirection = delta;
  loadSidebar(null, { calendarOnly: true });
}
function toggleCalendarMode() {
  if (!month) return;
  if (calendarMode === 'day') {
    calendarYear = Number(month.slice(0, 4));
    calendarMode = 'month';
  } else if (calendarMode === 'month') {
    calendarYearPageStart = Math.max(1000, Math.min(9988, Math.floor(calendarYear / 12) * 12));
    calendarMode = 'year';
  } else {
    calendarMode = 'month';
  }
  monthDirection = 0;
  loadSidebar(null, { calendarOnly: true });
}
function jumpToCurrentMonth() {
  if (!serviceDay) return;
  month = serviceDay.slice(0, 7);
  calendarMode = 'day';
  monthDirection = 0;
  loadSidebar(null, { calendarOnly: true });
}
function renderNote(note, detail = false) {
  const actions = [
    [l("编辑"), () => startEdit(note), ''],
    [note.pinned ? l("取消珍藏") : l("珍藏"), () => togglePinned(note), 'note-keep'],
    ...(!detail ? [[l("打开笔记"), () => openNote(note), '']] : []),
    [note.state === 'ARCHIVED' ? l("恢复") : l("归档"), () => changeState(note), ''],
    ...(note.state === 'NORMAL' ? [[l("从这条漫步"), () => startFromNote(note), '']] : []),
    [l("删除"), () => confirmDelete(card, note), 'dg'],
  ];
  const card = renderNoteCard(note, {
    detail, formatTime, formatTimelineTime, href: detailURL(note.name, router.url), actions,
    expandedNotes: !detail && !sourceTimeline().values.query.trim() && !pendingWrites.has(note.name) ? expandedNotes : null,
    onToggleTask: note.state !== 'ARCHIVED' ? offset => toggleNoteTask(note.name, offset) : undefined,
    onTag: tag => {
      const source = sourceTimeline();
      sidebarFilter({ tags: [...new Set([...source.values.tags, tag])] });
    },
  });
  card.dataset.state = note.state;
  if (note.taskPending) card.dataset.taskPending = '';
  renderNoteWriteState(note, card);
  return card;
}
function renderList(items, entering) {
  const list = $('notes'), names = new Set(items.map(note => note.name));
  const positions = entering ? motionPositions(list.children) : null;
  cardObserver.disconnect();
  const existing = new Map([...list.children].map(node => [node.dataset.name, node]));
  for (const [name, node] of existing) if (!names.has(name)) node.remove();
  let cursor = list.firstElementChild;
  withEagerImages(2, () => {
    for (const note of items) {
      const previous = existing.get(note.name);
      const node = previous?.dataset.sourceHash === note.source_hash && previous.dataset.state === note.state &&
        previous.hasAttribute('data-task-pending') === !!note.taskPending
        ? previous : renderNote(note, notePath.test(location.pathname));
      if (node === previous) refreshTaskControls(node);
      if (node !== cursor) list.insertBefore(node, cursor);
      if (previous && previous !== node) previous.remove();
      cursor = node.nextElementSibling;
    }
  });
  if (isTimeline()) {
    const width = Math.round(list.getBoundingClientRect().width);
    [...list.children].forEach((card, index) => {
      const height = noteSizes.get(`${card.dataset.name}:${card.dataset.sourceHash}:${width}`);
      if (index >= 6 && height && card.getBoundingClientRect().top >= innerHeight) {
        card.style.containIntrinsicBlockSize = `auto ${height}px`; card.classList.add('timeline-deferred');
      }
      if (!card.hasAttribute('data-visibility-bound')) {
        card.dataset.visibilityBound = '';
        card.addEventListener('contentvisibilityautostatechange', event => { card.skipped = event.skipped; });
      }
      cardObserver.observe(card);
    });
  }
  observeFoldedBodies(list, $('related-notes'));
  if (positions) {
    moveFrom(list.children, positions);
    const created = [...list.children].find(node => node.dataset.name === entering);
    if (created && !positions.has(entering)) animateMotion(created, [
      { transform: 'translateY(-18px) scale(.985)', opacity: .4 }, { transform: 'none', opacity: 1 },
    ], 'spatial');
  }
}
function visibleNoteCard(name) {
  return [...$('notes').children, ...$('related-notes').children].find(node => node.dataset.name === name);
}
function taskWritable(name) {
  return sessionOnline() && !backgroundSync && !editors.has(name) && !pendingWrites.has(name) && !failures.has(name) &&
    !readDraft(sessionOwner(identity), name);
}
function refreshTaskControls(card) {
  const boxes = card?.querySelectorAll('.task-toggle');
  if (!boxes?.length) return;
  const disabled = card.dataset.state === 'ARCHIVED' || card.hasAttribute('data-saving') || !taskWritable(card.dataset.name);
  for (const box of boxes) box.disabled = disabled;
}
window.addEventListener('storage', event => {
  if (event.key === null || event.key.startsWith('moerise.draft:')) {
    for (const card of [...$('notes').children, ...$('related-notes').children]) refreshTaskControls(card);
  }
});
function toggleNoteTask(name, offset) {
  if (!allowWrite() || !taskWritable(name)) return;
  const note = store.getNote(name), card = visibleNoteCard(name);
  if (!note || note.state === 'ARCHIVED' || card?.dataset.sourceHash !== note.source_hash) return;
  const content = flipTaskAtOffset(note.content, offset);
  if (content === null) return;
  pendingWrites.set(name, { method: 'PATCH', key: crypto.randomUUID(),
    body: Object.freeze({ content, source_hash: note.source_hash }), busy: false });
  performWrite(note);
}
function replaceCard(note) {
  const card = visibleNoteCard(note.name);
  if (card) {
    const next = renderNote(note, notePath.test(location.pathname));
    if (card === next) return;
    card.replaceWith(next);
    observeFoldedBodies($('notes'));
  }
}
function renderNoteWriteState(note, card = visibleNoteCard(note.name)) {
  if (!card) return;
  refreshTaskControls(card);
  const operation = pendingWrites.get(note.name);
  for (const control of card.querySelectorAll('[data-note-mutation]')) control.disabled = !!operation;
  card.querySelector(':scope > .note-error')?.remove();
  const err = failures.get(note.name);
  if (!err) return;
  const box = el('div', 'note-error'), message = el('p', 'error');
  message.setAttribute('role', 'alert'); showError(message, err); box.append(message);
  if (operation) box.append(button(l("重试原提交"), 'ghost', () => performWrite(note)));
  box.append(button(l("刷新笔记"), 'ghost', async () => {
    if (operation?.editAttempt && err.code === 'SOURCE_CHANGED' && !(await leaveGuard.confirm(true))) return;
    if (card.isConnected) await refreshNote(note);
  }));
  card.append(box);
}
function publishNoteWrite(note, updated) {
  const { name } = note;
  const editor = editors.get(name);
  const editAttempt = pendingWrites.get(name)?.editAttempt;
  pendingWrites.delete(name); failures.delete(name);
  if (editAttempt) editor?.discard();
  syncStatus.clear(name);
  leaveGuard.update();
  if (updated) {
    store.applyNote(updated);
    renderNoteWriteState(store.getNote(name));
    if (editor && document.activeElement === document.body) {
      visibleNoteCard(name)?.querySelector('.more, .note-actions button')?.focus({ preventScroll: true });
    }
  } else {
    store.applyDeleted(name);
    if (location.pathname === `/notes/${noteID(name)}`) navigate(safeFrom(new URLSearchParams(location.search).get('from')));
  }
  if (store.pendingSync) syncReplica();
}
async function refreshNote(note) {
  const generation = epoch, sequence = viewSequence;
  const { name } = note, operation = pendingWrites.get(name);
  if (operation?.busy) return;
  const attempt = Symbol();
  noteRefreshes.set(name, attempt);
  const current = () => generation === epoch && sequence === viewSequence && noteRefreshes.get(name) === attempt;
  const unconfirmedDelete = operation?.method === 'DELETE' && operation.unconfirmed;
  const editUnconfirmed = operation?.editAttempt && failures.get(name)?.code !== 'SOURCE_CHANGED';
  const inFlight = backgroundSync;
  const previous = store.getNote(name);
  try {
    publishReplicaNow(inFlight);
    await store.sync();
    if (!current()) return;
    if (inFlight && store.getNote(name) === previous) await store.sync();
    if (!current()) return;
    if (editUnconfirmed) return;
    const updated = store.getNote(name);
    if (unconfirmedDelete && updated) return;
    if (!updated && !unconfirmedDelete) throw { code: 'SOURCE_NOT_FOUND', status: 404 };
    const editor = editors.get(name);
    if (editor) {
      pendingWrites.delete(name); failures.delete(name); syncStatus.clear(name);
      editor.compareWith(updated);
    } else {
      if (operation?.editAttempt) writeDraft(sessionOwner(identity), name, null);
      publishNoteWrite(note, updated);
    }
  } catch (err) {
    if (!current()) return;
    if (err.status !== 401 && editors.has(name)) editors.get(name).showFailure(err);
    else handleFailure($('list-error'), err);
  } finally {
    if (noteRefreshes.get(name) === attempt) noteRefreshes.delete(name);
  }
}
function confirmDelete(card, note) {
  if (card.querySelector('.cfm') || pendingWrites.has(note.name) || !allowWrite()) return;
  const confirm = el('div', 'cfm'); confirm.setAttribute('role', 'alert');
  confirm.append(el('span', '', l("删除这条笔记？删除后无法恢复。")));
  const controls = el('span', 'editor-actions');
  const cancel = button(l("取消"), 'secondary', () => { confirm.remove(); card.querySelector('.more, .note-actions button')?.focus(); });
  const remove = button(l("删除"), 'danger', () => {
    if (!allowWrite()) return;
    pendingWrites.set(note.name, { method: 'DELETE', note, body: Object.freeze({ source_hash: note.source_hash }), busy: false });
    performWrite(note);
  });
  controls.append(cancel, remove); confirm.append(controls);
  confirm.addEventListener('keydown', event => { if (event.key === 'Escape') { event.preventDefault(); cancel.click(); } });
  card.append(confirm); cancel.focus();
  animateMotion(confirm, [{ transform: 'scaleY(.92)', opacity: 0 }, { transform: 'none', opacity: 1 }]);
}
function changeState(note) {
  if (pendingWrites.has(note.name) || !allowWrite()) return;
  pendingWrites.set(note.name, {
    method: 'PATCH', key: crypto.randomUUID(),
    body: Object.freeze({ source_hash: note.source_hash, state: note.state === 'ARCHIVED' ? 'NORMAL' : 'ARCHIVED' }), busy: false,
  });
  performWrite(note);
}
function togglePinned(note) {
  if (pendingWrites.has(note.name) || editors.has(note.name) || !allowWrite()) return;
  pendingWrites.set(note.name, {
    method: 'PATCH', key: crypto.randomUUID(),
    body: Object.freeze({ source_hash: note.source_hash, pinned: !note.pinned }), busy: false,
  });
  return performWrite(note);
}
async function performWrite(note) {
  const operation = pendingWrites.get(note.name);
  if (!operation || operation.busy || !allowWrite()) return;
  noteRefreshes.delete(note.name);
  const generation = epoch;
  const started = performance.now();
  const transfer = syncStatus.start(note.name, { write: true });
  operation.busy = true; failures.delete(note.name);
  const pinning = typeof operation.body.pinned === 'boolean';
  const pinFocus = pinning && visibleNoteCard(note.name)?.contains(document.activeElement);
  const currentEditor = () => editors.get(note.name);
  const editor = currentEditor();
  if (operation.method === 'DELETE' || operation.body.state) {
    store.setOptimistic(note.name, operation.method === 'DELETE' ? null : { ...note, state: operation.body.state });
  } else if (!operation.editAttempt && typeof operation.body.content === 'string') {
    store.setOptimistic(note.name, { ...note, content: operation.body.content, taskPending: true });
  } else if (editor) editor.update();
  else renderNoteWriteState(note);
  leaveGuard.update();
  try {
    const path = `/notes/${noteID(note.name)}`;
    const updated = operation.editAttempt
      ? await client.writeNote(path, operation.method, operation.editAttempt, operation.tokens)
      : await sessionRequest(path, { method: operation.method, body: operation.body, headers: operation.key ? { 'Idempotency-Key': operation.key } : {} });
    stale(generation);
    if (operation.method !== 'DELETE' && !validNote(updated)) throw Object.assign(new Error('Invalid save response'), { code: 'NOTE_SAVE_UNCONFIRMED' });
    transfer('success');
    if (operation.body.state === 'ARCHIVED' && updated.state === 'ARCHIVED') snackbar(l("笔记已归档。"), {
      label: l("撤销"),
      action: () => {
        if (generation !== epoch || pendingWrites.has(note.name)) return;
        changeState(updated);
      },
    });
    else if (operation.body.state === 'NORMAL') snackbar(l("笔记已恢复。"));
    if (operation.editAttempt) { usage('edit', 'success'); usage('save_ack', 'success', performance.now() - started); }
    if (operation.editAttempt && !currentEditor()) writeDraft(sessionOwner(identity), note.name, null);
    publishNoteWrite(note, updated);
    if (pinning) {
      if (pinFocus && document.activeElement === document.body) {
        const control = visibleNoteCard(note.name)?.querySelector('.more, .note-actions button') ||
          ($('kept-filter').hidden ? $('main') : $('kept-filter').firstElementChild);
        control.focus({ preventScroll: true });
      }
      mapPage?.refresh();
    }
  } catch (err) {
    const result = resultOf(err);
    transfer(result);
    if (operation.editAttempt && generation === epoch) { usage('edit', result); usage('save_ack', result, performance.now() - started); }
    if (generation !== epoch || err.name === 'AbortError') return;
    if (operation.method === 'DELETE' && ['unknown', 'timeout'].includes(result)) operation.unconfirmed = true;
    operation.busy = false;
    if (err.status === 401) { expire(err); return; }
    if (pinning) {
      pendingWrites.delete(note.name);
      syncStatus.clear(note.name);
      renderNoteWriteState(store.getNote(note.name) || note);
      snackbar(errorText(err), err.code === 'SOURCE_CHANGED' ? {
        label: l("刷新笔记"), action: () => refreshNote(note),
      } : undefined);
      return;
    }
    failures.set(note.name, err);
    store.clearOptimistic(note.name);
    const editor = currentEditor();
    if (operation.editAttempt && rejectedDraft(err.code)) {
      pendingWrites.delete(note.name);
      editor?.draft.reject(operation.editAttempt, err.code);
    }
    if (editor) {
      editor.update(); editor.showFailure(err);
    } else if (operation.editAttempt) renderNoteWriteState(note);
    else replaceCard(note);
  } finally {
    if (generation === epoch) {
      operation.busy = false;
      currentEditor()?.update();
      leaveGuard.update();
      releaseReplicaWhenIdle();
    }
  }
}
function updateSaveCaption(button, caption) {
  if (button.textContent !== resolveText(caption) || !button.firstChild) setText(button, caption);
}
function bindWritingFormats(tools, editor, allowed) {
  for (const control of tools.querySelectorAll('[data-format]')) {
    control.addEventListener('click', () => { if (allowed()) editor()?.insertFormat(control.dataset.format); });
  }
}
function startEdit(note) {
  if (!allowWrite()) return;
  const existing = editors.get(note.name);
  if (existing) { existing.show(); return; }
  if (pendingWrites.has(note.name)) return;
  const owner = sessionOwner(identity), saved = readDraft(owner, note.name);
  const model = new Draft(); model.content = saved?.content ?? note.content;
  const baselineSourceHash = saved?.baselineSourceHash ?? note.source_hash;
  const baselineContent = saved ? null : note.content;
  let comparisonHash = null;
  const removed = new Set();
  let modal, editor, closing = false;
  const form = el('form', 'composer editor');
  form.dataset.name = note.name; setAttr(form, 'aria-label', l("编辑笔记"));
  const text = el('div', 'writing-editor'); text.setAttribute('data-user-content', '');
  const files = el('div', 'attachment-list');
  const attachments = createComposerAttachments(files, model, changed, $('workspace'));
  const bar = el('div', 'bar'), actions = el('div', 'editor-actions'), input = el('input', 'sr');
  input.type = 'file'; input.multiple = true; input.tabIndex = -1;
  const add = button('+', 'btn', () => { if (allowWrite(message)) input.click(); }); setAttr(add, 'aria-label', l("添加附件"));
  const tag = button('', 'btn', () => editor?.insertTag()); setAttr(tag, 'aria-label', l("插入标签"));
  tag.append($('insert-tag').firstElementChild.cloneNode(true));
  const cancel = button(l("取消"), 'secondary', requestClose);
  const save = el('button', 'save'); save.type = 'submit';
  const message = el('p', 'error'); message.hidden = true; message.setAttribute('role', 'alert');
  const comparison = el('details', 'edit-comparison'), serverContent = el('pre');
  comparison.hidden = true;
  comparison.append(el('summary', '', l("查看服务端正文")), serverContent);
  const refresh = button(l("刷新笔记"), 'ghost', () => refreshNote(note));
  refresh.hidden = true;
  async function requestClose() {
    if (closing || pendingWrites.get(note.name)?.busy) return;
    closing = true;
    try {
      if (await leaveGuard.confirm(context.hasChanges()) && modal) {
        context.discard();
        renderNoteWriteState(note);
      }
    } finally { closing = false; }
  }
  function update() {
    const busy = !!pendingWrites.get(note.name)?.busy;
    editor?.setReadOnly(model.locked || busy);
    add.disabled = input.disabled = model.locked || busy;
    tag.disabled = model.locked || busy;
    for (const control of tools.querySelectorAll('[data-format]')) control.disabled = tag.disabled;
    cancel.disabled = busy;
    refresh.disabled = busy;
    save.disabled = busy || (!model.locked && !model.content.trim() && !model.attachments.length && !(note.attachments || []).some(item => !removed.has(item.name)));
    form.setAttribute('aria-busy', String(busy));
    updateSaveCaption(save, model.locked && failures.has(note.name) ? l("重试原提交") :
      comparisonHash ? l("合并并保存") : l("保存"));
    leaveGuard.update();
    attachments.update(model.locked || busy, note, removed);
  }
  function changed() {
    noteRefreshes.delete(note.name);
    writeDraft(owner, note.name, model.content === baselineContent ? null : { content: model.content, baselineSourceHash });
    update();
  }
  function readEditFiles(files) {
    if (!files.length || add.disabled || editors.get(note.name) !== context || !allowWrite(message)) return;
    try {
      model.attachments.push(...readAttachments(files));
      showError(message, null); changed();
    } catch (err) { handleFailure(message, err); }
  }
  const resetDrop = bindAttachmentDrop(form, readEditFiles);
  const context = {
    draft: model, update,
    refreshTags: () => editor?.refreshTags(),
    hasChanges: () => model.locked || model.content !== baselineContent || !!model.attachments.length || !!removed.size,
    suspend() {
      attachments.reset();
      resetDrop();
      editor?.destroy(); editor = null;
      modal?.destroy(); modal = null;
    },
    discard(persist = true) {
      context.suspend(); model.clear(); editors.delete(note.name);
      if (persist && !pendingWrites.has(note.name)) writeDraft(owner, note.name, null);
      noteRefreshes.delete(note.name);
      if (!pendingWrites.has(note.name)) {
        failures.delete(note.name); syncStatus.clear(note.name);
      }
      leaveGuard.update();
      refreshTaskControls(visibleNoteCard(note.name));
    },
    show() {
      if (modal) { editor.focus(); return; }
      modal = createModal({ parent: document.body, className: 'note-edit-dialog', label: l("编辑笔记"),
        canClose: () => { if (!editor?.handleEscape()) requestClose(); return false; } });
      editor = createMarkdownEditor({
        host: text, ariaLabel: l("编辑笔记内容"), placeholder: l("此刻……"), initialValue: model.content,
        onFiles: readEditFiles, writingTags, writingToolbar: bar,
        onChange: value => { model.content = value; changed(); },
        onSubmit: () => { if (!save.disabled && (!comparisonHash || model.locked)) form.requestSubmit(); },
      });
      modal.dialog.append(el('h2', '', l("编辑笔记")), form);
      if (saved && baselineSourceHash !== note.source_hash && !model.locked) context.compareWith(note);
      modal.show(); update();
      if (failures.has(note.name)) context.showFailure(failures.get(note.name));
      editor.focus(); editor.moveCursorToInitial();
    },
    showFailure(err) {
      showError(message, err); refresh.hidden = false;
    },
    compareWith(updated) {
      note = updated;
      model.abandon();
      for (const name of removed) if (!updated.attachments?.some(item => item.name === name)) removed.delete(name);
      comparisonHash = updated.source_hash !== baselineSourceHash ? updated.source_hash : null;
      comparison.hidden = !comparisonHash;
      comparison.open = !!comparisonHash;
      serverContent.textContent = comparisonHash ? updated.content : '';
      showError(message, null); refresh.hidden = true;
      changed();
    },
  };
  editors.set(note.name, context);
  refreshTaskControls(visibleNoteCard(note.name));
  input.addEventListener('change', () => {
    const files = [...input.files]; input.value = '';
    readEditFiles(files);
  });
  form.addEventListener('submit', event => {
    event.preventDefault();
    if (save.disabled || !allowWrite(message)) return;
    let attempt;
    try {
      attempt = model.begin({ source_hash: comparisonHash ?? baselineSourceHash, ...(removed.size ? { remove_attachments: [...removed] } : {}) },
        { retained: (note.attachments || []).filter(item => !removed.has(item.name)).length });
    } catch (err) { showError(message, err); return; }
    if (!pendingWrites.has(note.name)) pendingWrites.set(note.name, {
      method: 'PATCH', body: attempt.body, key: attempt.key, editAttempt: attempt, tokens: [], busy: false,
    });
    showError(message, null); performWrite(note);
  });
  const tools = el('div', 'composer-tools');
  tools.append(add, tag, $('writing-formats').content.cloneNode(true), input);
  bindWritingFormats(tools, () => editor, () => allowWrite(message));
  bar.append(tools, actions); actions.append(cancel, save);
  form.append(text, files, message, refresh, comparison, bar);
  context.show();
}
function startFromNote(note) {
  navigate(`/walk?${new URLSearchParams({ name: note.name })}`);
}
async function routeModule(load, generation, sequence) {
  try {
    const module = await load();
    return identity && generation === epoch && sequence === viewSequence ? module : null;
  } catch {
    if (identity && generation === epoch && sequence === viewSequence) {
      moduleReload = true;
      handleFailure($('list-error'), { code: 'WEB_MODULE_UNAVAILABLE' });
      setText($('list-retry'), l("刷新页面")); $('list-retry').hidden = false;
    }
    return null;
  }
}
function getDiscovery(module) {
  return discovery ||= module.createDiscovery({ request: sessionRequest, sessionRequest, getIdentity: () => identity,
    localToday, getNote: name => store?.getNote(name), hydrated: () => store?.hydrated,
    async syncNotes(needsSync) {
      const current = store;
      const inFlight = backgroundSync;
      publishReplicaNow(inFlight);
      if (inFlight) await inFlight.promise;
      return current === store && (!needsSync() || syncReplica({ immediate: true }));
    },
    discoveryCard, startFromNote, expire, onModelsChanged: () => discoveryPage?.updateModels() });
}
function renderRelatedList(items) {
  const list = $('related-notes');
  if (!items.length) {
    list.replaceChildren();
    return;
  }
  const existing = new Map([...list.children].map(node => [node.dataset.name, node]));
  const names = new Set(items.map(note => note.name));
  for (const [name, node] of existing) if (!names.has(name)) node.remove();
  let cursor = list.firstElementChild;
  for (const note of items) {
    const previous = existing.get(note.name);
    const node = previous?.dataset.sourceHash === note.source_hash && previous.dataset.state === note.state
      ? previous : renderNote(note, false);
    if (node === previous) refreshTaskControls(node);
    if (node !== cursor) list.insertBefore(node, cursor);
    if (previous && previous !== node) previous.remove();
    cursor = node.nextElementSibling;
  }
  observeFoldedBodies($('notes'), list);
}
async function reopenTimeline() {
  const values = filters(location.search);
  timeline?.remember();
  timeline?.destroy();
  showError($('list-error'), null); $('list-retry').hidden = true;
  const viewport = viewports.get(router.key) || history.state?.viewport || {};
  viewports.delete(router.key); viewports.set(router.key, viewport);
  if (viewports.size > 12) viewports.delete(viewports.keys().next().value);
  timeline = createTimeline({
    store, values, viewport, sessionRequest, timezone: () => identity.timezone,
    render: renderList, renderRelatedNotes: renderRelatedList, showError, handleFailure, keptFilter,
    canSemantic: () => sessionOnline() && embeddingAvailable === true,
    isSyncing: () => !!backgroundSync,
    onEmbeddingDisabled() {
      searchModels = null;
      setEmbeddingAvailability(false);
    },
  });
  if (values.query.trim() && embeddingAvailable === null && sessionOnline()) updateSearchModes();
  return timeline.open();
}
function cancelRoutePreheat() {
  cancelWarmIdle?.(); cancelWarmIdle = null;
  warmController?.abort(); warmController = null;
}

function scheduleRoutePreheat() {
  if (!identity || !sessionOnline() || document.hidden || !navigator.onLine || cancelWarmIdle || warmController) return;
  const settings = location.pathname !== '/settings' && !sessionSettings?.hasSnapshot();
  const needDiscovery = !discoveryModule && location.pathname !== '/review' && location.pathname !== '/walk';
  const map = location.pathname !== '/map' && identity.stargazing_enabled !== false &&
    (!mapSnapshot || mapSnapshotRevision !== mapReplicaRevision);
  if (!settings && !map && !needDiscovery) return;
  const generation = epoch, sequence = viewSequence;
  const run = async () => {
    cancelWarmIdle = null;
    if (generation !== epoch || sequence !== viewSequence || document.hidden || !navigator.onLine) return;
    const owner = warmController = new AbortController();
    const revision = mapReplicaRevision;
    await Promise.allSettled([
      settings && (async () => {
        settingsModule ||= await import('./settings.js');
        if (!owner.signal.aborted) await getSettings(settingsModule).preheat(owner);
      })(),
      needDiscovery && (async () => {
        discoveryModule ||= await import('./discovery.js');
      })(),
      map && (async () => {
        mapModule ||= await import('./map.js');
        if (owner.signal.aborted || identity.stargazing_enabled === false) return;
        mapModule.preheatMapInk();
        const data = await sessionRequest('/map', { controller: owner, priority: 'low' });
        if (owner.signal.aborted || identity.stargazing_enabled === false || !mapModule.validMap(data)) return;
        mapSnapshot = data; mapSnapshotRevision = revision;
      })(),
    ]);
    if (warmController !== owner) return;
    warmController = null;
    if (revision !== mapReplicaRevision) scheduleRoutePreheat();
  };
  if ('requestIdleCallback' in window) {
    const id = requestIdleCallback(run);
    cancelWarmIdle = () => cancelIdleCallback(id);
  } else {
    const id = setTimeout(run, 150);
    cancelWarmIdle = () => clearTimeout(id);
  }
}

async function showRoute(options) {
  cancelRoutePreheat();
  const opened = mountRoute(options), sequence = viewSequence;
  await opened;
  if (sequence === viewSequence) scheduleRoutePreheat();
}

async function mountRoute({ focus = false } = {}) {
  if (!identity) return;
  shell.closeNavigation();
  closeGallery();
  timeline?.destroy(); timeline = null;
  settingsPage?.destroy(); settingsPage = null;
  settingsAccount?.remove(); settingsAccount = null;
  mapPage?.destroy(); mapPage = null;
  discoveryPage?.destroy(); discoveryPage = null;
  cardObserver.disconnect();
  const generation = epoch, sequence = ++viewSequence;
  $('main').dataset.page = location.pathname.slice(1) || 'home';
  const mapRoute = location.pathname === '/map';
  setText($('mobile-header').querySelector('b'), mapRoute ? l("折枝") : 'Moerise');
  $('search-toggle').hidden = mapRoute;
  if (mapRoute) shell.closeSearch();
  moduleReload = false;
  $('notes').setAttribute('aria-busy', 'false');
  $('notes').replaceChildren(); closeMenus(); closePaperPicker();
  observeFoldedBodies($('notes'));
  $('notes').hidden = $('page-end').hidden = ['/settings', '/review', '/walk', '/map'].includes(location.pathname);
  for (const id of ['back', 'view-title', 'capability', 'empty', 'list-retry', 'filters', 'kept-filter', 'load-more']) $(id).hidden = true;
  showError($('list-error'), null); $('composer').hidden = location.pathname !== '/';
  const detail = notePath.exec(location.pathname);
  if (!store.hydrated && (isTimeline() || detail)) syncReplica();
  const title = detail ? l("笔记") : pages.get(location.pathname) || l("页面不存在");
  setAttr($('main'), 'aria-label', title);
  const quietTitle = isTimeline() || !!detail;
  $('view-title').classList.toggle('sr', quietTitle);
  if (quietTitle) { setText($('view-title'), title); $('view-title').hidden = false; }
  if (focus) $('main').focus({ preventScroll: true });
  if ($('q').value !== sourceTimeline().values.query) $('q').value = sourceTimeline().values.query;
  if ($('q').value.trim() && (!shell.isCompact() || focus)) shell.openSearch({ focus: false });
  lastTimeline = sourceTimeline();
  if (sidebarDate()) { month = sidebarDate().slice(0, 7); calendarMode = 'day'; }
  document.querySelectorAll('[data-route]').forEach(link => {
    const active = link.getAttribute('href') === location.pathname; link.classList.toggle('on', active);
    if (active) link.setAttribute('aria-current', 'page'); else link.removeAttribute('aria-current');
  });
  loadSidebar();
  if (isTimeline()) {
    renderFilters();
    await reopenTimeline();
  } else if (detail) {
    const from = safeFrom(new URLSearchParams(location.search).get('from'));
    const label = pages.get(new URL(from, location.origin).pathname) || l("随笔");
    routeReturnKey = history.state?.returnKey || null;
    setText($('back'), l("‹ 返回{0}", { 0: label })); $('back').hidden = false; window.scrollTo(0, 0);
    renderDetail();
  } else if (!sessionOnline() && !identity.csrf_token && location.pathname !== '/settings') {
    $('view-title').hidden = false;
    setText($('view-title'), title);
  } else if (location.pathname === '/review' || location.pathname === '/walk') {
    window.scrollTo(0, 0);
    const module = discoveryModule || await routeModule(() => import('./discovery.js'), generation, sequence);
    if (module) discoveryModule = module;
    if (!module) return;
    discoveryPage = getDiscovery(module).createPage(location.pathname === '/review' ? 'review' : 'walk', {
      key: router.key, seedName: new URLSearchParams(location.search).get('name'),
    });
    await discoveryPage.mount($('workspace'));
  } else if (location.pathname === '/map') {
    setText($('view-title'), l("折枝")); $('view-title').hidden = false;
    window.scrollTo(0, 0);
    if (identity.stargazing_enabled === false) {
      setText($('capability'), l("折枝已关闭。")); $('capability').hidden = false;
      return;
    }
    const module = mapModule || await routeModule(() => import('./map.js'), generation, sequence);
    if (module) mapModule = module;
    if (!module || identity.stargazing_enabled === false) return;
    const owner = sessionOwner(identity);
    const saved = history.state?.mapView?.owner === owner ? history.state.mapView :
      mapView?.owner === owner ? mapView : null;
    mapPage = module.createMapPage({
      request: sessionRequest, handleFailure, getNote: name => store?.getNote(name), hydrated: () => store?.hydrated,
      renderNote: note => discoveryCard(note, 'card map-note', false, false),
      openNote, startFromNote, togglePinned,
      initialView: saved, pushLayer: router.pushLayer,
      initialData: mapSnapshot,
      replicaRevision: () => mapReplicaRevision,
      onData: (value, revision) => {
        if (identity && generation === epoch && sequence === viewSequence) {
          mapSnapshot = value;
          mapSnapshotRevision = revision;
          if (value.disabled_reason === 'stargazing') updateStargazing(false);
        }
      },
      onViewChange: value => {
        if (!identity || generation !== epoch || sequence !== viewSequence) return;
        mapView = { ...value, owner };
        history.replaceState({ ...history.state, mapView }, '');
      },
    });
    await mapPage.mount($('workspace'));
  } else if (location.pathname === '/settings') {
    setText($('view-title'), l("设置")); $('view-title').hidden = false;
    window.scrollTo(0, 0);
    const account = settingsAccount = el('div', 'settings-data-group'); account.id = 'settings-account';
    const signOut = button(l("退出登录"), 'ghost settings-sign-out', logout); signOut.id = 'logout';
    signOut.hidden = identity.desktop_local === true;
    account.append(signOut);
    $('workspace').append(account);
    if (!sessionOnline()) return;
    const module = settingsModule || await routeModule(() => import('./settings.js'), generation, sequence);
    if (module) settingsModule = module;
    if (!module) return;
    settingsPage = getSettings(module);
    await settingsPage.mount($('workspace'), account);
  } else {
    setText($('view-title'), pages.get(location.pathname) || l("页面不存在")); $('view-title').hidden = false;
    setText($('capability'), pages.has(location.pathname) ? l("{0}尚未开放。", { 0: pages.get(location.pathname) }) : l("请从侧栏打开主页。"));
    $('capability').hidden = false; window.scrollTo(0, 0);
  }
}
function getSettings(module) {
  return sessionSettings ||= module.createSettingsPage({
    sessionRequest, changePassword: client.changePassword, handleFailure, onDirtyChange: () => leaveGuard.update(),
    confirmDiscard: dirty => leaveGuard.confirm(dirty),
    getIdentity: () => identity,
    onAccountChanged(value) {
      identity = validIdentity(value);
      updateAccountName();
    },
    onPasswordChanged(value) {
      if (!value) expire({ code: 'PASSWORD_CHANGED' });
    },
    sync: synchronize, lastSync: () => lastSyncAt,
    onNotesChanged() {
      const current = store;
      if (!current) return;
      current.markPendingSync();
      syncReplica().then(synced => {
        if (synced && store === current && current.pendingSync) syncReplica();
      });
    },
    onSaved: (data, previous, body) => {
      const before = previous.settings;
      identity.timezone = data.settings.timezone;
      updateStargazing(data.settings.stargazing.enabled);
      if (body?.secrets.embedding_api_key || JSON.stringify(before.embedding) !== JSON.stringify(data.settings.embedding) ||
          JSON.stringify(previous.secrets.embedding_api_key) !== JSON.stringify(data.secrets.embedding_api_key)) {
        discovery?.settingsChanged();
        searchModels = null;
        setEmbeddingAvailability(data.settings.embedding.enabled === false ? false : null);
        updateSearchModes();
      }
      if (before.timezone !== data.settings.timezone) {
        refreshServiceDay(true);
        month = sourceTimeline().values.date?.slice(0, 7) || localToday().slice(0, 7);
        loadSidebar();
      }
    },
  });
}
function updateComposer() {
  $('save').disabled = !identity || createQueue.has(composerDraftKey) || (!draft.content.trim() && !draft.attachments.length);
  composerAttachments.update(draft.locked);
  leaveGuard.update();
  releaseReplicaWhenIdle();
}
function syncReplica({ silent = false, immediate = false } = {}) {
  if (!store || !sessionOnline()) return Promise.resolve(false);
  if (backgroundSync) {
    if (!silent) backgroundSync.reportResult = true;
    if (immediate) publishReplicaNow(backgroundSync);
    return backgroundSync.promise;
  }
  const current = store;
  const operation = { reportResult: !silent, immediate };
  const transfer = syncStatus.start(refreshSync);
  operation.promise = current.sync(silent ? { silent, beforePublish: () => waitForReplicaIdle(() => operation.immediate) } : undefined).then(() => {
    if (current !== store) return false;
    transfer('success');
    recordSync();
    if (isTimeline() || notePath.test(location.pathname)) {
      showError($('list-error'), null); $('list-retry').hidden = true;
    }
    for (const [name, operation] of pendingWrites) {
      if (operation.method === 'DELETE' && operation.unconfirmed && !operation.busy && !current.getNote(name)) {
        publishNoteWrite(operation.note, null);
      }
    }
    return true;
  }, error => {
    if (current !== store) return false;
    if (operation.reportResult) transfer(resultOf(error));
    if (error.status === 401) handleFailure($('list-error'), error);
    else if (operation.reportResult && (isTimeline() || notePath.test(location.pathname))) {
      handleFailure($('list-error'), error);
      setText($('list-retry'), l("重试")); $('list-retry').hidden = false;
      $('notes').setAttribute('aria-busy', 'false');
    }
    return false;
  }).finally(() => {
    if (backgroundSync !== operation) return;
    backgroundSync = null;
    for (const card of [...$('notes').children, ...$('related-notes').children]) refreshTaskControls(card);
    timeline?.semanticAvailabilityChanged?.();
  });
  backgroundSync = operation;
  for (const card of [...$('notes').children, ...$('related-notes').children]) refreshTaskControls(card);
  return operation.promise;
}
function publishReplicaNow(operation) {
  if (!operation) return;
  operation.immediate = true;
  releaseReplicaWhenIdle();
}
function replicaInteraction() {
  const active = document.activeElement;
  return document.hidden || activeCreate || editors.size || createRecovery ||
    draft.content || draft.attachments.length || [...pendingWrites.values()].some(operation => operation.busy) ||
    active?.isContentEditable || active?.matches('input, textarea, select, #notes *, #discovery-page *, .map-reader .map-note *') ||
    !!$('notes').querySelector('.menu:not([hidden])');
}
function waitForReplicaIdle(immediate) {
  if (immediate?.() || !replicaInteraction()) return;
  const generation = epoch;
  return new Promise(resolve => replicaIdleWaiters.set(resolve, immediate)).then(() => generation === epoch);
}
function releaseReplicaWhenIdle() {
  if (!replicaIdleWaiters.size || replicaIdleFrame !== null) return;
  replicaIdleFrame = requestAnimationFrame(() => {
    replicaIdleFrame = null;
    const interacting = replicaInteraction();
    for (const [release, immediate] of replicaIdleWaiters) {
      if (!interacting || immediate?.()) {
        replicaIdleWaiters.delete(release);
        release();
      }
    }
  });
}
function startForegroundSync() {
  if (foregroundSyncTimer !== null || !identity || !sessionOnline() || document.hidden) return;
  foregroundSyncTimer = setInterval(() => {
    releaseReplicaWhenIdle();
    if (!identity || backgroundSync || replicaInteraction()) return;
    syncReplica({ silent: true });
  }, 30_000);
}
function stopForegroundSync() {
  clearInterval(foregroundSyncTimer);
  foregroundSyncTimer = null;
}
function syncOnFocus() {
  refreshServiceDay();
  clearTimeout(focusSyncTimer);
  if (identity && !document.hidden) focusSyncTimer = setTimeout(() => {
    if (!sessionOnline()) { reconnect(); return; }
    syncReplica();
    discovery?.recheckModels(location.pathname !== '/walk');
  }, 100);
}
async function synchronize() {
  if (!identity || manualSync) return;
  const generation = epoch;
  manualSync = true;
  try {
    const synced = await syncReplica({ immediate: true });
    if (synced && generation === epoch) {
      discovery?.recheckModels(location.pathname !== '/walk');
      snackbar(l("已从 Core 刷新笔记。"));
    }
  } finally {
    if (generation === epoch) manualSync = false;
  }
}

$('add-attachment').addEventListener('click', () => { if (allowWrite($('save-error'))) $('attachment-input').click(); });
$('insert-tag').addEventListener('click', () => { if (allowWrite($('save-error'))) composerEditor.insertTag(); });
const composerTools = $('composer').querySelector('.composer-tools');
composerTools.insertBefore($('writing-formats').content.cloneNode(true), $('attachment-input'));
bindWritingFormats(composerTools, () => composerEditor, () => allowWrite($('save-error')));
$('attachment-input').addEventListener('change', event => {
  const files = [...event.target.files]; event.target.value = '';
  readComposerFiles(files);
});
function readComposerFiles(files) {
  if (!files.length || !identity || draft.locked || !allowWrite($('save-error'))) return;
  try {
    draft.attachments.push(...readAttachments(files));
    showError($('save-error'), null); updateComposer();
  } catch (err) { handleFailure($('save-error'), err); }
}
function echoSaved() {
  const status = $('composer-status');
  clearTimeout(savedEcho);
  setText(status, l("已记录"));
  status.classList.add('shown');
  savedEcho = setTimeout(() => { status.classList.remove('shown'); setText(status, ''); }, 1000);
}
function sameComposerDraft(left, right) {
  return !!left && !!right && left.key === right.key && left.content === right.content;
}
$('composer').addEventListener('submit', async event => {
  event.preventDefault();
  if (draft.locked || !identity || createQueue.has(composerDraftKey) || !allowWrite($('save-error'))) return;
  const owner = sessionOwner(identity), generation = epoch, key = composerDraftKey;
  let attempt;
  try { attempt = draft.begin({}, { key: draft.attachments.length ? null : key }); }
  catch (err) { showError($('save-error'), err); return; }
  try {
    await withComposerDraft(owner, ({ read, write, clear }) => {
      stale(generation);
      if (!allowWrite($('save-error'))) { draft.abandon(); return; }
      const saved = read();
      const ownsDraft = saved?.key === key && saved.content === attempt.content;
      const sameDraft = composerDraftKey === key;
      let stored = ownsDraft ? saved : storedComposerDraft;
      if (ownsDraft && !key && !attempt.attachments.length) {
        stored = write({ key: attempt.key, content: attempt.content }) ?? stored;
        if (sameDraft) composerDraftKey = attempt.key;
      }
      const persisted = updatePendingCreates(owner, { add: attempt });
      if (!persisted && sameDraft) {
        draft.abandon();
        composerDraftKey = attempt.key;
        enqueueCreate(attempt, { storedDraft: stored });
        showError($('save-error'), null); updateComposer();
        return;
      }
      if ((ownsDraft || sameComposerDraft(saved, stored)) && clear() === null) storedComposerDraft = null;
      const returnFocus = composerEditor.isFocused() || document.activeElement === $('save');
      const newerContent = sameDraft ? null : draft.content;
      draft.confirm(attempt);
      if (newerContent !== null) draft.content = newerContent;
      else {
        composerDraftKey = null;
        composerEditor.setValue('');
      }
      showError($('save-error'), null); updateComposer();
      if (returnFocus) composerEditor.focus();
      enqueueCreate(attempt);
    });
  } catch (err) {
    if (draft.pending === attempt) draft.abandon();
    if (generation === epoch && err.name !== 'AbortError') showError($('save-error'), { code: 'DRAFT_STORAGE' });
  }
});
function enqueueCreate(attempt, composer = null) {
  const task = { attempt, composer, tokens: [], status: 'queued' };
  createQueue.set(attempt.key, task);
  showPendingCreate(task);
  leaveGuard.update();
  sendCreates();
}
function showPendingCreate(task) {
  const { attempt } = task;
  const name = task.optimisticName = `memos/pending-${attempt.key}`;
  const pendingAttachments = task.previews = attempt.attachments.map(file => ({
    name: file.name, preview: rasterImage(file.type) ? URL.createObjectURL(file) : '',
  }));
  store.setOptimistic(name, { name, source_hash: name, saving: true, state: 'NORMAL',
    content: attempt.content,
    create_time: new Date().toISOString(), tags: markdownTags(attempt.content), attachments: [], pendingAttachments }, { entering: name });
}
function releaseCreatePreview(task) {
  for (const { preview } of task.previews || []) if (preview) URL.revokeObjectURL(preview);
  task.previews = null;
  task.optimisticName = null;
}
function forgetCreate(task) {
  createQueue.delete(task.attempt.key);
  try { updatePendingCreates(sessionOwner(identity), { remove: task.attempt.key }); } catch {}
}
function removeCreate(task) {
  forgetCreate(task); updateComposer();
  syncStatus.clear(task.attempt.key);
  renderCreateFailures();
  leaveGuard.update();
}
function recoverCreate(task) {
  if (createRecovery) return;
  const { attempt } = task, title = l("编辑未发送的笔记");
  const model = task.recovery ??= Object.assign(new Draft(), {
    content: attempt.content, attachments: [...attempt.attachments],
  });
  const form = el('form', 'composer');
  const host = el('div', 'writing-editor'); host.setAttribute('data-user-content', '');
  const files = el('div', 'attachment-list');
  const attachments = createComposerAttachments(files, model, update, $('workspace'));
  const message = el('p', 'error'); message.setAttribute('role', 'alert'); message.hidden = true;
  const bar = el('div', 'bar'), actions = el('div', 'editor-actions');
  const save = el('button', 'save', l("保存")); save.type = 'submit';
  let closing = false;
  async function close() {
    if (closing) return;
    closing = true;
    try {
      const changed = model.content !== attempt.content || model.attachments.length !== attempt.attachments.length;
      if (await leaveGuard.confirm(changed)) {
        delete task.recovery;
        modal.close(true);
      }
    } finally { closing = false; }
  }
  const modal = createRecovery = createModal({
    parent: document.body, label: title, className: 'note-edit-dialog',
    canClose() { close(); return false; },
    onClose() { attachments.reset(); editor.destroy(); createRecovery = null; },
  });
  function update() {
    save.disabled = !model.content.trim() && !model.attachments.length;
    attachments.update();
  }
  const editor = createMarkdownEditor({
    host, ariaLabel: l("写点什么"), placeholder: l("此刻……"), initialValue: model.content,
    onChange(value) { model.content = value; update(); },
    onSubmit() { if (!save.disabled) form.requestSubmit(); },
  });
  form.addEventListener('submit', event => {
    event.preventDefault();
    if (save.disabled || !allowWrite(message)) return;
    let replacement;
    try { replacement = model.begin(); }
    catch (error) { showError(message, error); return; }
    try { updatePendingCreates(sessionOwner(identity), { add: replacement, remove: attempt.key }); }
    catch { model.abandon(); showError(message, { code: 'DRAFT_STORAGE' }); return; }
    modal.close(true);
    enqueueCreate(replacement);
    removeCreate(task);
  });
  actions.append(button(l("取消"), 'secondary', close), save);
  bar.append(el('span'), actions);
  form.append(host, files, message, bar);
  modal.dialog.append(el('h2', '', title), form);
  modal.show(); update(); editor.focus(); editor.moveCursorToEnd();
}
function renderCreateFailures() {
  const box = $('create-failures');
  box.replaceChildren();
  for (const task of createQueue.values()) {
    if (task.status !== 'failed') continue;
    const row = el('div', 'note-error'), message = el('p', 'error');
    message.setAttribute('role', 'alert');
    const missing = task.error.code === 'SOURCE_NOT_FOUND';
    if (missing) setText(message, l("这条提交对应的笔记已不存在。"));
    else showError(message, task.error);
    const label = task.attempt.content.trim().split('\n', 1)[0] || task.attempt.attachments[0]?.name;
    if (label) row.append(el('span', 'create-failure-title', label));
    const actions = el('div', 'editor-actions');
    const editable = rejectedDraft(task.error.code) || task.error.code === 'IDEMPOTENCY_CONFLICT';
    if (editable || missing) {
      if (editable) actions.append(button(l("取回编辑"), 'ghost', () => recoverCreate(task)));
      actions.append(button(l("放弃这条"), 'ghost dg', async () => {
        if (await leaveGuard.confirm(true)) removeCreate(task);
      }));
    } else {
      actions.append(button(l("重试原提交"), 'ghost', () => {
        if (!allowWrite($('save-error'))) return;
        task.status = 'queued';
        if (task.attempt.attachments.length) showPendingCreate(task);
        renderCreateFailures(); sendCreates();
      }));
    }
    row.append(message, actions);
    box.append(row);
  }
}
async function sendCreates() {
  if (!identity || !sessionOnline() || activeCreate) return;
  const task = [...createQueue.values()].find(item => item.status === 'queued');
  if (!task) return;
  const { attempt } = task;
  const generation = epoch;
  const started = performance.now(), transfer = syncStatus.start(attempt.key, { write: true });
  activeCreate = task; task.status = 'sending';
  try {
    const note = await client.writeNote('/notes', 'POST', attempt, task.tokens);
    stale(generation);
    if (!validNote(note)) throw Object.assign(new Error('Invalid create response'), { code: 'NOTE_SAVE_UNCONFIRMED' });
    transfer('success'); usage('create', 'success'); usage('save_ack', 'success', performance.now() - started);
    if (task.composer) {
      const owner = sessionOwner(identity);
      await withComposerDraft(owner, ({ read, clear }) => {
        if (generation !== epoch) return;
        const { storedDraft } = task.composer;
        if (sameComposerDraft(read(), storedDraft) && clear() === null && sameComposerDraft(storedComposerDraft, storedDraft)) {
          storedComposerDraft = null;
        }
        if (composerDraftKey === attempt.key) {
          draft.content = ''; composerDraftKey = null; composerEditor.setValue('');
        }
      });
      stale(generation); updateComposer();
    }
    if (note.attachment_receipts?.length) {
      const attachments = new Map(note.attachments.map(item => [item.name, item]));
      const ordered = [];
      for (const { position, name } of note.attachment_receipts) {
        const attachment = attachments.get(name);
        if (!attachment) continue;
        const preview = task.previews?.[position]?.preview;
        if (preview) carryImageSize(preview, attachment.name || attachmentURL(note, attachment));
        ordered[position] = attachment;
        attachments.delete(name);
      }
      note.attachments = [...ordered.filter(Boolean), ...attachments.values()];
    }
    store.applyNote(note, { created: true, optimisticName: task.optimisticName });
    if (task.optimisticName && timeline && !visibleNoteCard(note.name) && !$('composer').hidden) echoSaved();
    releaseCreatePreview(task);
    forgetCreate(task);
    if (store.pendingSync) syncReplica();
  } catch (err) {
    transfer(resultOf(err));
    if (generation !== epoch) return;
    usage('create', resultOf(err)); usage('save_ack', resultOf(err), performance.now() - started);
    diagnose(err);
    task.status = 'failed'; task.error = err;
    if (task.optimisticName) store.clearOptimistic(task.optimisticName);
    releaseCreatePreview(task);
    if (err.status === 401) expire(err);
  } finally {
    if (generation === epoch) {
      activeCreate = null; renderCreateFailures(); leaveGuard.update(); sendCreates();
      releaseReplicaWhenIdle();
    }
  }
}
$('calendar-title').addEventListener('click', toggleCalendarMode);
$('calendar-today').addEventListener('click', jumpToCurrentMonth);
$('month-prev').addEventListener('click', () => changeMonth(-1));
$('month-next').addEventListener('click', () => changeMonth(1));
$('load-more').addEventListener('click', () => timeline?.loadMore());
$('list-retry').addEventListener('click', () => {
  if (moduleReload) location.reload();
  else synchronize();
});
$('back').addEventListener('click', () => {
  if (routeReturnKey) history.back();
  else navigate(safeFrom(new URLSearchParams(location.search).get('from')));
});
$('retry-logout').addEventListener('click', logout);
if (!isOAuthPage) {
  $('retry-session').addEventListener('click', restore);
  document.addEventListener('click', event => {
    const link = event.target.closest('a[data-route]');
    if (link && !event.ctrlKey && !event.metaKey && !event.shiftKey && !event.altKey && event.button === 0) {
      event.preventDefault();
      if (identity) {
        const url = new URL(link.href), isDetail = notePath.test(url.pathname);
        navigate(url.pathname + url.search, { returnKey: isDetail ? router.key : null });
      }
    }
  });
  $('navigation-dialog').addEventListener('close', closeMenus);
  for (const host of [$('tags'), $('calendar')]) host.addEventListener('focusout', event => {
    if (host.contains(event.relatedTarget)) return;
    const commit = sidebarCommits.get(host);
    sidebarCommits.delete(host);
    commit?.();
  });
  window.addEventListener('pagehide', () => { noteCache.flush(); clearInterval(loginAutofillTimer); disconnectPrivacy(); invalidate(); hidePrivate(); });
  window.addEventListener('pageshow', event => { if (event.persisted) restore(); });
  window.addEventListener('focus', syncOnFocus);
  window.addEventListener('moerisedownloadstart', () => snackbar(l("已开始下载")));
  window.addEventListener('online', () => { reconnect(); scheduleRoutePreheat(); });
  window.addEventListener('offline', () => {
    if (sessionOnline()) setSessionPhase('checking');
    reconnect();
  });
  $('offline-reconnect').addEventListener('click', reconnect);
  $('offline-logout').addEventListener('click', () => logout({ localOnly: true }));
  document.addEventListener('focusout', releaseReplicaWhenIdle);
  document.addEventListener('close', releaseReplicaWhenIdle, true);
  document.addEventListener('visibilitychange', () => {
    if (document.hidden) stopForegroundSync();
    else { startForegroundSync(); releaseReplicaWhenIdle(); scheduleRoutePreheat(); }
    syncOnFocus();
  });
}
document.addEventListener('visibilitychange', monitorLoginAutofill);
initTheme();
const authLanguage = createPaperPicker([['zh-CN', '简体中文'], ['en', 'English']]);
authLanguage.classList.add('language-select');
authLanguage.dataset.language = '';
setAttr(authLanguage, 'aria-label', l("语言"));
$('auth-language').replaceWith(authLanguage);
initI18n();
if (isOAuthPage) {
  import('./oauth.js').then(({ startOAuthAuthorize }) => {
    oauthController = startOAuthAuthorize({
      $,
      request,
      authControls,
      showError,
      loginReady,
      updateLoginButton,
      readCapabilities,
      setOAuthSession: value => { identity = value; },
      isSignedOut: () => noteCache.signedOut(),
      markSignedIn: () => noteCache.signedIn(),
      hasPendingLogout: () => Boolean(logoutCSRF),
      runPendingLogout: () => { authBusy = false; return logout(); },
    });
  }).catch(err => {
    $('auth').hidden = false;
    authControls({ login: false });
    showError($('auth-error'), { code: 'WEB_MODULE_UNAVAILABLE' });
    diagnose(err);
  });
} else {
  restore();
}
if ('serviceWorker' in navigator && window.isSecureContext) {
  navigator.serviceWorker.register('/sw.js', { updateViaCache: 'none' }).catch(error => {
    console.warn('Moerise service worker registration failed', error);
    diagnose(error);
  });
}
