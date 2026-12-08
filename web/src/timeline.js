import { l, setText } from './i18n.js';
import { filters, enhancedSearch, searchBody, validNote } from './routes.js';
import { usage, resultOf } from './privacy.js';

const pageSize = 20;
const element = id => document.getElementById(id);

export function createTimeline({ store, viewport, sessionRequest, timezone, render, showError, handleFailure, waitForReplicaIdle,
  onEmbeddingDisabled, keptFilter }) {
  const path = location.pathname, values = filters(location.search);
  const filtered = !!(values.query.trim() || values.tags.length || values.date);
  const enhanced = enhancedSearch(values), state = path === '/archived' ? 'ARCHIVED' : 'NORMAL';
  const keepControls = element('kept-filter');
  const [all, kept] = keepControls.children;
  const keepAvailable = path === '/' && !filtered;
  let limit = viewport.limit || pageSize;
  let ranked = new Map(), nextToken = '', status = '';
  let active = null, closed = false, restartSearch = true, searching = enhanced, hasMore = false;
  let scrollFrame;
  const observer = new IntersectionObserver(entries => {
    if (entries.some(entry => entry.isIntersecting)) loadMore();
  }, { rootMargin: '200px' });

  function remember(writeHistory = true) {
    viewport.scroll = window.scrollY;
    viewport.limit = limit;
    viewport.focusedName = document.activeElement?.closest('article[data-name]')?.dataset.name || viewport.focusedName;
    if (writeHistory) history.replaceState({ ...history.state, viewport }, '');
  }
  function controls() {
    element('notes').setAttribute('aria-busy', String(enhanced ? searching : !store.hydrated));
    element('load-more').hidden = !hasMore; element('load-more').disabled = searching;
    observer.disconnect();
    if (hasMore && !searching && element('list-retry').hidden) observer.observe(element('page-end'));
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
    const items = enhanced ? [...ranked.values()].map(note => {
      const current = store.getVisibleNote(note.name);
      if (current === null) return null;
      return current && (current.revision || 0) >= (note.revision || 0) ? current : note;
    }).filter(note => note && (!store.hydrated || store.getVisibleNote(note.name)) && store.matchesFilters(note, selection)) :
      store.selectNotes(selection);
    hasMore = enhanced ? !!nextToken : items.length > limit;
    render(enhanced ? items : items.slice(0, limit), change.entering);
    setText(element('capability'), status); element('capability').hidden = !status;
    element('empty').hidden = !filtered || !!items.length || hasMore || (enhanced ? searching : !store.hydrated);
    for (const [name, top] of nearby) {
      const card = [...element('notes').children].find(node => node.dataset.name === name);
      if (card) { window.scrollBy(0, card.getBoundingClientRect().top - top); break; }
    }
    controls();
    return items.some(note => note.name === change.entering);
  }
  async function search(reset, silent = false) {
    if (closed || active) return;
    const owner = active = new AbortController();
    const started = performance.now();
    searching = true;
    showError(element('list-error'), null);
    element('list-retry').hidden = element('empty').hidden = true;
    display();
    try {
      const page = await sessionRequest('/search', { method: 'POST',
        body: searchBody(path, values, reset ? '' : nextToken), controller: owner });
      if (silent) {
        const waiting = waitForReplicaIdle();
        if (waiting) await waiting;
      }
      if (closed || active !== owner) return;
      if (!Array.isArray(page?.notes) || page.notes.some(note => !validNote(note) || note.state !== state) ||
          !['keyword', values.mode].includes(page.mode) || typeof page.semantic?.reason !== 'string' ||
          page.semantic?.used !== (page.mode !== 'keyword') || (page.mode === 'keyword' && values.mode !== 'hybrid')) {
        throw Object.assign(new Error('Invalid search response'), { code: 'NOTE_LIST_INVALID' });
      }
      if (reset) {
        if (!silent) usage(`search_${values.mode}`, 'success', performance.now() - started);
        ranked = new Map();
      }
      if (page.mode === 'keyword' && page.semantic.reason === 'EMBEDDING_DISABLED') {
        onEmbeddingDisabled();
        return;
      }
      for (const note of page.notes) ranked.set(note.name, note);
      nextToken = typeof page.next_page_token === 'string' && (reset || page.next_page_token !== nextToken)
        ? page.next_page_token : '';
      status = page.mode === 'keyword' ? l("语义检索暂不可用，当前显示按相关度排列的关键词结果。") :
        l("搜索结果按相关度排列。");
    } catch (error) {
      if (closed || active !== owner) return;
      if (silent && error.status !== 401) {
        const waiting = waitForReplicaIdle();
        if (waiting) await waiting;
        if (closed || active !== owner) return;
      }
      if (reset && !silent) usage(`search_${values.mode}`, resultOf(error), performance.now() - started);
      if (error.code === 'EMBEDDING_DISABLED') {
        onEmbeddingDisabled();
        return;
      }
      handleFailure(element('list-error'), error.code === 'SOURCE_CHANGED' ? { ...error, code: 'SEARCH_SOURCE_CHANGED' } : error);
      if (closed) return;
      restartSearch = reset || ['INVALID_PAGE_TOKEN', 'SOURCE_CHANGED'].includes(error.code);
      setText(element('list-retry'), restartSearch ? l("刷新主页") : l("重试加载")); element('list-retry').hidden = false;
    } finally {
      if (active === owner) {
        active = null; searching = false;
        if (!closed) { display(); restoreViewport(); }
      }
    }
  }
  function loadMore() {
    if (!hasMore || searching || closed) return;
    if (enhanced) return search(false);
    limit += pageSize;
    display();
    remember();
  }
  let restoring = false;
  function restoreViewport() {
    if (restoring || searching || (!store.hydrated && viewport.scroll > 0 && !enhanced)) return;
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
  all.addEventListener('click', selectKept);
  kept.addEventListener('click', selectKept);
  window.addEventListener('scroll', onScroll, { passive: true });
  return {
    remember,
    async open() {
      if (enhanced) await search(true);
      else {
        const started = performance.now();
        display({}, false);
        if (values.query && store.hydrated) usage('search_keyword', 'success', performance.now() - started);
      }
      if (!closed) restoreViewport();
    },
    loadMore,
    retry: () => search(restartSearch),
    get enhanced() { return enhanced; },
    update(change) {
      if (enhanced && change.replaced) {
        active?.abort(); active = null;
        ranked.clear(); nextToken = status = '';
        search(true, change.silent);
        return false;
      }
      const visible = display(change);
      restoreViewport();
      return visible;
    },
    destroy() {
      closed = true; active?.abort(); observer.disconnect();
      all.removeEventListener('click', selectKept);
      kept.removeEventListener('click', selectKept);
      window.removeEventListener('scroll', onScroll); clearTimeout(scrollTimer); cancelAnimationFrame(scrollFrame);
    },
  };
}
