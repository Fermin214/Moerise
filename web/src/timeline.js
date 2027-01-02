import { l, setText } from './i18n.js';
import { searchBody, validNote } from './routes.js';
import { usage, resultOf } from './privacy.js';

const pageSize = 20;
const relatedLimit = 8;
const autoSemanticDelay = 400;
const element = id => document.getElementById(id);

export function createTimeline({
  store, values, viewport, sessionRequest, timezone, render, renderRelatedNotes,
  showError, handleFailure, keptFilter, canSemantic, isSyncing, onEmbeddingDisabled,
}) {
  const path = location.pathname;
  const queryText = values.query.trim();
  const hasQuery = !!queryText;
  const filtered = !!(hasQuery || values.tags.length || values.date);
  const state = path === '/archived' ? 'ARCHIVED' : 'NORMAL';
  const keepControls = element('kept-filter');
  const [all, kept] = keepControls.children;
  const keepAvailable = path === '/' && !filtered;
  const relatedSection = element('related-search');
  const relatedTrigger = element('related-trigger');
  const relatedHeader = element('related-header');
  const relatedStatus = element('related-status');
  const relatedErrorEl = element('related-error');
  const relatedList = element('related-notes');

  let limit = viewport.limit || pageSize;
  let closed = false, hasMore = false;
  let directNames = new Set();
  let relatedSources = [];
  let relatedActive = null;
  let relatedDone = false;
  let relatedExplicit = false;
  let relatedError = null;
  let autoTimer = null;
  let scrollFrame;

  const observer = new IntersectionObserver(entries => {
    if (entries.some(entry => entry.isIntersecting)) loadMore();
  }, { rootMargin: '200px' });

  function cancelAutoTimer() {
    if (autoTimer !== null) {
      clearTimeout(autoTimer);
      autoTimer = null;
    }
  }

  function currentSelection() {
    const count = store.countPinned('NORMAL');
    const pinnedOnly = keepAvailable && count > 0 && keptFilter.selected;
    return { ...values, state, pinnedOnly, timezone: timezone() };
  }

  function remember(writeHistory = true) {
    viewport.scroll = window.scrollY;
    viewport.limit = limit;
    viewport.focusedName = document.activeElement?.closest('article[data-name]')?.dataset.name || viewport.focusedName;
    if (writeHistory) history.replaceState({ ...history.state, viewport }, '');
  }

  function controls() {
    element('notes').setAttribute('aria-busy', String(!store.hydrated));
    element('load-more').hidden = !hasMore;
    element('load-more').disabled = false;
    observer.disconnect();
    if (hasMore && element('list-retry').hidden) observer.observe(element('page-end'));
  }

  function projectRelated(selection, sources = relatedSources) {
    const projected = [];
    const seen = new Set();
    for (const note of sources) {
      if (directNames.has(note.name) || seen.has(note.name)) continue;
      const current = store.getVisibleNote(note.name);
      if (current === null) continue;
      if (store.hydrated && !current) continue;
      const effective = current && (current.revision || 0) >= (note.revision || 0) ? current : note;
      if (!store.matchesFilters(effective, selection)) continue;
      seen.add(effective.name);
      projected.push(effective);
      if (projected.length >= relatedLimit) break;
    }
    return projected;
  }

  function renderRelatedUI(selection) {
    if (!hasQuery) {
      relatedSection.hidden = true;
      relatedTrigger.hidden = true;
      relatedHeader.hidden = true;
      relatedStatus.hidden = true;
      showError(relatedErrorEl, null);
      relatedList.replaceChildren();
      return { projectedCount: 0, loading: false };
    }
    const projected = projectRelated(selection);
    const loading = !!relatedActive;
    const available = !!canSemantic?.();
    const showTrigger = !loading && !relatedDone && directNames.size > 0 && available;
    const showHeader = projected.length > 0;
    const showEmptyExplicit = !loading && relatedDone && relatedExplicit && !relatedError && projected.length === 0;
    const showErrorNotice = !loading && !!relatedError && relatedExplicit;

    relatedTrigger.hidden = !showTrigger;
    relatedHeader.hidden = !showHeader;
    if (loading) {
      setText(relatedStatus, l("正在查找相关随笔…"));
      relatedStatus.hidden = false;
    } else if (showEmptyExplicit) {
      setText(relatedStatus, l("没有找到更多相关随笔。"));
      relatedStatus.hidden = false;
    } else {
      relatedStatus.hidden = true;
    }
    showError(relatedErrorEl, showErrorNotice ? relatedError : null);
    renderRelatedNotes(projected);
    relatedSection.hidden = !showTrigger && !showHeader && relatedStatus.hidden && !showErrorNotice;
    return { projectedCount: projected.length, loading };
  }

  function scheduleAutoSemantic() {
    if (!hasQuery || directNames.size > 0) {
      cancelAutoTimer();
      return;
    }
    if (!store.hydrated || isSyncing?.() || !canSemantic?.() || relatedDone || relatedActive || autoTimer !== null) return;
    autoTimer = setTimeout(() => {
      autoTimer = null;
      if (!closed && directNames.size === 0 && !isSyncing?.()) requestRelated({ explicit: false });
    }, autoSemanticDelay);
  }

  function display(change = {}, anchor = true) {
    const cards = anchor && window.scrollY > 0 ? [...element('notes').children] : [];
    const first = cards.findIndex(card => card.getBoundingClientRect().bottom > 0);
    const nearby = first < 0 ? [] : [cards[first], cards[first + 1], cards[first - 1]].filter(Boolean)
      .map(card => [card.dataset.name, card.getBoundingClientRect().top]);
    const count = store.countPinned('NORMAL');
    if (!count) keptFilter.selected = false;
    keepControls.hidden = !keepAvailable || !count;
    const pinnedOnly = keepAvailable && keptFilter.selected;
    all.setAttribute('aria-pressed', String(!pinnedOnly));
    kept.setAttribute('aria-pressed', String(pinnedOnly));
    if (!keepControls.hidden) setText(kept, l("珍藏 {0}", { 0: count }));

    const selection = { ...values, state, pinnedOnly, timezone: timezone() };
    const items = store.selectNotes(selection);
    directNames = new Set(items.map(note => note.name));
    hasMore = items.length > limit;
    render(items.slice(0, limit), change.entering);

    scheduleAutoSemantic();
    const { projectedCount, loading } = renderRelatedUI(selection);
    const waitingAuto = hasQuery && directNames.size === 0 && autoTimer !== null;

    setText(element('capability'), '');
    element('capability').hidden = true;
    element('empty').hidden = !filtered || !!items.length || hasMore || !store.hydrated || loading || waitingAuto || projectedCount > 0;

    for (const [name, top] of nearby) {
      const card = [...element('notes').children].find(node => node.dataset.name === name);
      if (card) { window.scrollBy(0, card.getBoundingClientRect().top - top); break; }
    }
    controls();
    return items.some(note => note.name === change.entering);
  }

  async function requestRelated({ explicit = false } = {}) {
    cancelAutoTimer();
    if (closed || !hasQuery) return;
    if (explicit) relatedExplicit = true;
    if (!canSemantic?.()) {
      display({}, false);
      return;
    }
    if (relatedActive) {
      display({}, false);
      return;
    }
    if (relatedDone && !relatedError) {
      display({}, false);
      return;
    }
    const owner = relatedActive = new AbortController();
    relatedError = null;
    const started = performance.now();
    display({}, false);
    try {
      const collected = [];
      const seen = new Set();
      let token = '';
      for (let attempt = 0; attempt < 2; attempt++) {
        const page = await sessionRequest('/search', {
          method: 'POST',
          body: searchBody(path, values, token, 'semantic', pageSize),
          controller: owner,
        });
        if (closed || relatedActive !== owner) return;
        if (!Array.isArray(page?.notes) || page.notes.some(note => !validNote(note) || note.state !== state)) {
          throw Object.assign(new Error('Invalid search response'), { code: 'NOTE_LIST_INVALID' });
        }
        for (const note of page.notes) {
          if (seen.has(note.name)) continue;
          seen.add(note.name);
          collected.push(note);
        }
        const visibleExtra = projectRelated(currentSelection(), collected);
        token = typeof page.next_page_token === 'string' && page.next_page_token !== token ? page.next_page_token : '';
        if (visibleExtra.length >= relatedLimit || !token) break;
      }
      if (closed || relatedActive !== owner) return;
      relatedSources = collected;
      relatedDone = true;
      usage('search_semantic', 'success', performance.now() - started);
    } catch (error) {
      if (closed || relatedActive !== owner) return;
      usage('search_semantic', resultOf(error), performance.now() - started);
      if (error.status === 401) {
        handleFailure(relatedErrorEl, error);
        return;
      }
      if (error.code === 'EMBEDDING_DISABLED') {
        relatedDone = true;
        onEmbeddingDisabled?.();
        return;
      }
      relatedError = error;
      relatedDone = true;
    } finally {
      if (relatedActive === owner) {
        relatedActive = null;
        if (!closed) display({}, false);
      }
    }
  }

  function loadMore() {
    if (!hasMore || closed) return;
    limit += pageSize;
    display();
    remember();
  }

  let restoring = false;
  function restoreViewport() {
    if (restoring || (!store.hydrated && viewport.scroll > 0)) return;
    restoring = true;
    scrollFrame = requestAnimationFrame(() => {
      window.scrollTo(0, viewport.scroll || 0);
      if (viewport.focusedName) [...element('notes').children].find(card =>
        card.dataset.name === viewport.focusedName)?.querySelector('.dlink')?.focus({ preventScroll: true });
    });
  }

  let scrollTimer = null;
  function onScroll() {
    if (scrollTimer !== null) return;
    scrollTimer = setTimeout(() => { scrollTimer = null; remember(); }, 150);
  }
  function selectKept(event) {
    if (!keepAvailable || keepControls.hidden) return;
    keptFilter.selected = event.target === kept;
    limit = pageSize;
    display({}, false);
    remember();
  }
  function onTriggerRelated() {
    requestRelated({ explicit: true });
  }

  all.addEventListener('click', selectKept);
  kept.addEventListener('click', selectKept);
  relatedTrigger.addEventListener('click', onTriggerRelated);
  window.addEventListener('scroll', onScroll, { passive: true });

  return {
    remember,
    async open() {
      const started = performance.now();
      display({}, false);
      if (hasQuery && store.hydrated) usage('search_keyword', 'success', performance.now() - started);
      if (!closed) restoreViewport();
    },
    loadMore,
    requestRelated: () => requestRelated({ explicit: true }),
    semanticAvailabilityChanged() {
      if (closed) return;
      if (!canSemantic?.()) {
        cancelAutoTimer();
        relatedActive?.abort();
        relatedActive = null;
      }
      display({}, false);
    },
    update(change) {
      const visible = display(change);
      restoreViewport();
      return visible;
    },
    destroy() {
      closed = true;
      cancelAutoTimer();
      relatedActive?.abort();
      relatedActive = null;
      observer.disconnect();
      all.removeEventListener('click', selectKept);
      kept.removeEventListener('click', selectKept);
      relatedTrigger.removeEventListener('click', onTriggerRelated);
      window.removeEventListener('scroll', onScroll);
      clearTimeout(scrollTimer);
      cancelAnimationFrame(scrollFrame);
      relatedSection.hidden = true;
      relatedList.replaceChildren();
    },
  };
}
