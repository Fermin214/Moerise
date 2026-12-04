import { l, setAttr } from './i18n.js';
import { el, button } from './dom.js';
import { noteID, validNote } from './routes.js';
import { errorMessage as errorText } from './errors.js';
import { usage, resultOf } from './privacy.js';

const unavailableSeed = new Set(['SOURCE_NOT_FOUND', 'WALK_ARCHIVED', 'NO_SOURCE_VECTORS']);
const noteVersion = ({ name, revision, source_hash }) => ({ name, revision: revision || 0, source_hash });

function bindReadingSwipe(surface, end) {
  let touchOrigin = null;
  const selectionActive = () => !!window.getSelection()?.toString();
  surface.addEventListener('touchstart', event => {
    touchOrigin = null;
    if (event.touches.length !== 1 || selectionActive() || event.target.closest('button,a,input,textarea,select,pre,img,[contenteditable]')) return;
    const touch = event.touches[0];
    touchOrigin = { id: touch.identifier, x: touch.clientX, y: touch.clientY, time: event.timeStamp, offset: 0 };
  }, { passive: true });
  surface.addEventListener('touchmove', event => {
    if (!touchOrigin || event.touches.length !== 1) return;
    const touch = event.touches[0], deltaX = touch.clientX - touchOrigin.x, deltaY = touch.clientY - touchOrigin.y;
    if (!event.cancelable || selectionActive() || !touchOrigin.offset && (event.timeStamp - touchOrigin.time >= 350 ||
        Math.abs(deltaY) > 10 && Math.abs(deltaY) >= Math.abs(deltaX))) {
      touchOrigin = null; return;
    }
    if (touchOrigin.offset || Math.abs(deltaX) >= 10 && Math.abs(deltaX) > Math.abs(deltaY)) {
      touchOrigin.offset = deltaX;
      event.preventDefault();
    }
  }, { passive: false });
  for (const type of ['touchend', 'touchcancel']) surface.addEventListener(type, event => {
    const origin = touchOrigin;
    if (!origin || ![...event.changedTouches].some(touch => touch.identifier === origin.id)) return;
    touchOrigin = null;
    if (type === 'touchend' && !selectionActive()) end(origin.offset);
  }, { passive: true });
}

function discoveryText(value) {
  const code = typeof value === 'string' ? value : value?.code;
  return {
    EMBEDDING_DISABLED: l("请在设置中启用 Embedding。"),
    EMBEDDING_UNAVAILABLE: l("Embedding 暂时无法连接，请重试或在设置中检查连接。"),
    EMBEDDING_RATE_LIMITED: l("Embedding 调用受限，请稍后重试。"),
    EMBEDDING_PROTOCOL: l("Embedding 返回格式或维度与配置不符，请在设置中检查连接。"),
    INDEX_NOT_READY: l("语义索引尚未就绪，请在设置中查看构建进度后重试。"),
    NO_SOURCE_VECTORS: l("这条笔记没有可用的正文向量，请从其他笔记开始。"),
    SEMANTIC_UNAVAILABLE: l("语义索引暂时不可用，请稍后重试。"),
    WALK_RESOURCE_LIMIT: l("漫步暂时达到技术资源限制，请重试。"),
    WALK_ARCHIVED: l("归档笔记不参与漫步，请选择其他笔记。"),
    RESOURCE_LIMIT: l("漫步暂时达到技术资源限制，请重试。"),
    WALK_RESPONSE_INVALID: l("服务返回的漫步内容不完整，请重试。"),
    REVIEW_RESPONSE_INVALID: l("服务返回的回顾内容不完整，请重试。"),
    REQUEST_TIMEOUT: l("读取超时，请重试。"),
  }[code] || (typeof value === 'string' ? l("服务提示：{0}", { 0: value }) : errorText(value));
}

export function createDiscovery({ request, sessionRequest, getIdentity, localToday, getNote, hydrated, syncNotes,
  discoveryCard, startFromNote, expire, onModelsChanged }) {
  let reviewView = null, walkView = null;
  let warmReview = null, warmWalk = null, modelsRequest = null, embeddingEnabled;
  let modelsNeedCheck = false;
  const reviewKey = () => `${localToday()}\0${getIdentity()?.timezone}`;
  const currentWalk = () => walkView?.history[walkView.cursor];
  const walkable = ({ item }) => !hydrated() || getNote(item.name)?.state === 'NORMAL';
  const emptyWalk = key => ({ key, history: [], cursor: -1, exhausted: false, warnings: [] });

  function repairWalk() {
    if (!currentWalk()) return false;
    const { history, cursor } = walkView;
    const available = history.filter(walkable);
    if (available.length === history.length) return false;
    walkView.history = available;
    walkView.cursor = Math.min(history.slice(0, cursor).filter(walkable).length, available.length - 1);
    if (available.at(-1) !== history.at(-1)) {
      walkView.exhausted = false;
      walkView.warnings = [];
    }
    return true;
  }

  const needsNotes = (versions, unavailable = []) => unavailable.some(name => getNote(name)) || versions.some(expected => {
    const current = getNote(expected.name), revision = current?.revision || 0;
    return !current || revision < expected.revision ||
      (revision === expected.revision && current.source_hash !== expected.source_hash);
  });
  async function refreshNotes(versions, unavailable = []) {
    const needsSync = () => needsNotes(versions, unavailable);
    if (needsSync() && !await syncNotes(needsSync)) throw Object.assign(new Error('Could not sync reading notes'), { code: 'NETWORK_ERROR' });
  }
  async function fetchReview(controller, priority) {
    const batch = await request('/reviews/daily', { controller, priority });
    if (!batch?.id || !/^\d{4}-\d{2}-\d{2}$/.test(batch.date) || !batch.timezone || !Array.isArray(batch.items) ||
        batch.items.some(item => !item || !noteID(item.name) || typeof item.unavailable !== 'boolean' ||
          (!item.unavailable && (!validNote(item.note) || item.note.name !== item.name)))) {
      throw Object.assign(new Error('Invalid daily review'), { code: 'REVIEW_RESPONSE_INVALID' });
    }
    const versions = batch.items.filter(item => !item.unavailable).map(item => noteVersion(item.note));
    const unavailable = batch.items.filter(item => item.unavailable).map(item => item.name);
    return { batch: { ...batch, items: batch.items.map(({ name, unavailable }) => ({ name, unavailable })) }, versions, unavailable };
  }
  function loadModels(priority, refresh = false) {
    if (!refresh && embeddingEnabled !== undefined) return Promise.resolve(embeddingEnabled);
    if (modelsRequest) return modelsRequest.promise;
    const pending = modelsRequest = { controller: new AbortController() };
    pending.promise = sessionRequest('/models', { controller: pending.controller, priority }).then(models => {
      if (typeof models?.embedding?.enabled !== 'boolean') {
        throw Object.assign(new Error('Invalid models response'), { code: 'WALK_RESPONSE_INVALID' });
      }
      pending.controller.signal.throwIfAborted();
      const previous = embeddingEnabled;
      embeddingEnabled = models.embedding.enabled;
      if (refresh && previous !== embeddingEnabled) onModelsChanged();
      return embeddingEnabled;
    }).finally(() => {
      if (modelsRequest === pending) modelsRequest = null;
    });
    return pending.promise;
  }
  function recheckModels(defer = false) {
    modelsNeedCheck = defer;
    if (!defer && embeddingEnabled !== undefined) loadModels('low', true).catch(() => {});
  }
  async function fetchWalk(path, body, controller, priority) {
    const result = await sessionRequest(path, { method: 'POST', body, controller, priority });
    const validPath = Array.isArray(result?.path) && result.path.every(name => typeof name === 'string' && noteID(name)) &&
      new Set(result.path).size === result.path.length;
    const prior = path === '/walks/next' ? body.path : [];
    if (!validPath || typeof result.mode !== 'string' || typeof result.exhausted !== 'boolean' ||
        !Array.isArray(result.warnings) || result.warnings.some(value => typeof value !== 'string') ||
        prior.some((name, index) => result.path[index] !== name) ||
        (result.item ? !validNote(result.item.note) || result.item.note.state !== 'NORMAL' || result.path.at(-1) !== result.item.note.name ||
          result.path.length !== prior.length + 1 || (body.name && !prior.length && result.item.note.name !== body.name)
          : result.path.length !== prior.length)) {
      throw Object.assign(new Error('Invalid walk response'), { code: 'WALK_RESPONSE_INVALID' });
    }
    return { ...result, item: result.item ? noteVersion(result.item.note) : null };
  }
  function preheat({ review, walk }, replicaReady) {
    if (review && !reviewView && !warmReview) {
      const pending = warmReview = { key: reviewKey(), controller: new AbortController() };
      pending.promise = fetchReview(pending.controller, 'low').then(async ({ batch, versions, unavailable }) => {
        if (needsNotes(versions, unavailable)) await replicaReady;
        if (warmReview === pending && pending.key === reviewKey() && !reviewView && !needsNotes(versions, unavailable)) {
          reviewView = { batch, position: 0, warmed: true };
        }
      }).catch(() => {}).finally(() => {
        if (warmReview === pending) warmReview = null;
      });
    }
    if (walk && !walkView && !warmWalk) {
      const pending = warmWalk = { controller: new AbortController() };
      pending.promise = loadModels('low').then(async enabled => {
        if (!enabled || warmWalk !== pending || walkView) return;
        const result = await fetchWalk('/walks/start', {}, pending.controller, 'low');
        if (result.item && needsNotes([result.item])) await replicaReady;
        if (warmWalk !== pending || walkView || !embeddingEnabled ||
            (result.item ? needsNotes([result.item]) || !walkable(result) : !result.exhausted)) return;
        walkView = { ...emptyWalk(null), history: result.item ? [result] : [], cursor: result.item ? 0 : -1,
          exhausted: result.exhausted, warnings: result.warnings };
      }).catch(() => {}).finally(() => {
        if (warmWalk === pending) warmWalk = null;
      });
    }
  }
  function createPage(kind, { key: pageKey, seedName }) {
    let alive = true, sequence = 0, controller = null, busy = false, failure = null, retry = null;
    let modelHint = '', configured = false, loadingModels = false, preparedNext = null, failedSeed = false;
    let positions, positionedBatch, moveReview, renderedNote, waitingForNote;
    const root = el('div', `stage discovery-page ${kind}-page`);
    root.id = 'discovery-page';
    const heading = el('header', 'discovery-heading');
    heading.append(el('h1', 'vt', kind === 'review' ? l("回顾") : l("漫步")));
    const content = el('div', 'discovery-content'), controls = el('div', 'discovery-controls');
    root.append(heading, content, controls);
    function keydown(event) {
      if (!['ArrowLeft', 'ArrowRight'].includes(event.key) || event.defaultPrevented || event.altKey ||
          event.ctrlKey || event.metaKey || event.shiftKey || window.getSelection()?.toString() ||
          event.target.closest?.('input,textarea,select,[contenteditable],dialog,pre,[role="menu"]') ||
          document.querySelector('dialog[open]')) return;
      const delta = event.key === 'ArrowRight' ? 1 : -1;
      if (kind === 'review') {
        const count = reviewView?.batch.items.length || 0;
        if (count < 2) return;
        moveReview((reviewView.position + delta + count) % count,
          controls.contains(document.activeElement) ? 'next' : null);
      } else if (delta < 0) moveWalk(-1);
      else nextWalk();
      event.preventDefault();
    }
    const active = ticket => alive && ticket === sequence;
    function discardNext() {
      preparedNext?.controller.abort(); preparedNext = null;
    }
    function cancel() {
      sequence++; controller?.abort(); controller = null; busy = false; discardNext();
    }
    function message(text, error = false) {
      const node = el('p', error ? 'error' : 'sub', text);
      node.setAttribute('role', error ? 'alert' : 'status'); content.append(node);
    }
    function updateBusy() {
      root.setAttribute('aria-busy', String(kind === 'review' ? busy && !reviewView :
        busy || loadingModels));
    }
    function render(keepWalkPosition = false) {
      if (!alive) return;
      const scroll = keepWalkPosition ? content.querySelector('.discovery-note')?.scrollTop : null;
      const name = currentName();
      renderedNote = getNote(name);
      waitingForNote = !!name && !renderedNote && !hydrated();
      content.replaceChildren();
      for (const child of [...controls.children]) {
        if (child !== positions || positionedBatch !== reviewView?.batch) child.remove();
      }
      updateBusy();
      if (kind === 'review') renderReview();
      else renderWalk();
      controls.hidden = !controls.childElementCount;
      if (failure && failure.code !== 'EMBEDDING_DISABLED') {
        message(discoveryText(failure), true);
        if (retry) content.append(button(l("重试"), 'ghost action-link discovery-retry', () => retry?.()));
      }
      if (scroll) content.querySelector('.discovery-note')?.scrollTo({ top: scroll, behavior: 'instant' });
    }
    function currentName() {
      const item = kind === 'review' ? reviewView?.batch.items[reviewView.position] : currentWalk()?.item;
      return item?.unavailable && !hydrated() ? null : item?.name;
    }
    function readingCard() {
      if (renderedNote) return discoveryCard(renderedNote);
      const card = el('article', 'discovery-note');
      card.append(el('p', 'sub', waitingForNote ? l("正在读取笔记…") : l("这条笔记已不存在或无法访问。")));
      return card;
    }
    function renderReview() {
      const batch = reviewView?.batch;
      if (!batch) {
        if (busy) message(l("正在加载回顾…"));
        return;
      }
      if (!batch.items.length) { message(l("今天没有可回顾的旧笔记。")); return; }
      const selected = reviewView.position;
      const stack = el('div', 'review-stack');
      const card = readingCard();
      card.dataset.reviewIndex = String(selected); stack.append(card);
      content.append(stack);
      if (!positions?.isConnected) {
        positionedBatch = batch;
        positions = el('div', 'pg review-positions');
        positions.setAttribute('role', 'group'); setAttr(positions, 'aria-label', l("回顾条目"));
        batch.items.forEach((_, index) => {
          const dot = button('', 'dt', () => moveReview(index, index));
          setAttr(dot, 'aria-label', l("第 {0} / {1} 条", { 0: index + 1, 1: batch.items.length }));
          positions.append(dot);
        });
        controls.append(positions);
      }
      for (const [index, dot] of [...positions.children].entries()) {
        dot.classList.toggle('on', index === selected);
        dot.setAttribute('aria-pressed', String(index === selected));
      }
      const actions = el('div', 'discovery-actions');
      if (renderedNote?.state === 'NORMAL') actions.append(button(l("从这条漫步"), 'secondary', () => startFromNote(renderedNote)));
      actions.append(button(l("下一条"), 'save', () => {
        move((selected + 1) % batch.items.length, 'next');
      }));
      controls.append(actions);
      moveReview = move;
      function move(index, focus) {
        if (selected === index || !alive || !stack.isConnected) return;
        reviewView.position = index; render();
        if (focus === 'next') root.querySelector('.discovery-actions .save')?.focus({ preventScroll: true });
        else if (focus != null) root.querySelectorAll('.review-positions button')[focus]?.focus({ preventScroll: true });
      }
      bindReadingSwipe(stack, offset => {
        if (batch.items.length < 2 || Math.abs(offset) < Math.min(96, stack.clientWidth / 4)) return;
        move((selected - Math.sign(offset) + batch.items.length) % batch.items.length);
      });
    }
    async function loadReview() {
      const started = performance.now();
      cancel();
      const ticket = sequence;
      if (reviewView?.batch.date !== localToday() || reviewView?.batch.timezone !== getIdentity()?.timezone) reviewView = null;
      controller = new AbortController(); busy = true; failure = null; retry = loadReview; render();
      let changed = false;
      try {
        if (warmReview?.key === reviewKey()) await warmReview.promise;
        if (!active(ticket)) return;
        if (reviewView?.warmed) {
          reviewView.warmed = false;
          changed = true;
          return;
        }
        const { batch, versions, unavailable } = await fetchReview(controller);
        if (!active(ticket)) return;
        await refreshNotes(versions, unavailable);
        if (!active(ticket)) return;
        changed = JSON.stringify(batch) !== JSON.stringify(reviewView?.batch);
        usage('review', 'success', performance.now() - started);
        const position = reviewView?.batch.id === batch.id ? reviewView.position : 0;
        reviewView = { batch, position: Math.min(position, Math.max(0, batch.items.length - 1)) };
      } catch (err) {
        usage('review', resultOf(err), performance.now() - started);
        if (!active(ticket) || err.name === 'AbortError') return;
        if (err.status === 401) { expire(err); return; }
        failure = err;
      } finally {
        if (active(ticket)) {
          controller = null; busy = false;
          if (changed || failure || !reviewView) render();
          else root.setAttribute('aria-busy', 'false');
        }
      }
    }
    function startWalk(name) {
      cancel();
      walkView = emptyWalk(pageKey);
      return walkRequest('/walks/start', name ? { name } : {});
    }
    function moveWalk(delta) {
      const position = walkView?.cursor + delta;
      if (position < 0 || !walkView?.history[position]) return;
      const focusNext = controls.contains(document.activeElement) && document.activeElement.matches('.save');
      cancel(); failure = retry = null;
      walkView.cursor = position; render();
      if (focusNext) (controls.querySelector('.save:not(:disabled)') || controls.querySelector('.secondary'))?.focus({ preventScroll: true });
      prepareNext();
    }
    function nextWalk() {
      const result = currentWalk();
      if (!result || !configured || busy) return;
      if (walkView.cursor < walkView.history.length - 1) moveWalk(1);
      else if (!walkView.exhausted) return walkRequest('/walks/next', {
        name: result.item.name, path: [...result.path],
      });
    }
    function renderWalk() {
      if (modelHint || failure?.code === 'EMBEDDING_DISABLED') {
        message(modelHint || discoveryText(failure));
        const settings = el('a', 'dlink action-link', l("打开设置")); settings.href = '/settings'; settings.dataset.route = ''; content.append(settings);
        return;
      }
      const result = currentWalk(), exhausted = walkView?.exhausted && walkView.cursor === walkView.history.length - 1;
      if (result?.item) {
        const notes = el('div', 'walk-cards'); notes.append(readingCard()); content.append(notes);
        bindReadingSwipe(notes, distance => {
          if (Math.abs(distance) < Math.min(96, notes.clientWidth / 4)) return;
          if (distance > 0) moveWalk(-1); else nextWalk();
        });
      } else if (busy || loadingModels) {
        message(l("翻找中…"));
      }
      for (const warning of new Set([...(result?.warnings || []), ...(walkView?.warnings || [])])) message(discoveryText(warning));
      if (exhausted) message(result ? l("能走的路都走完了。") : l("没有可漫步的笔记。"));
      if (result || configured && (exhausted || failedSeed)) {
        controls.append(el('span', 'walk-step', result ? l("第 {0} 步", { 0: walkView.cursor + 1 }) : ''));
        const actions = el('div', 'discovery-actions');
        const start = button(l("换一条路"), 'secondary', () => startWalk());
        start.disabled = !configured;
        actions.append(start);
        if (result) {
          const next = button(l("继续漫步"), 'save', nextWalk);
          next.disabled = busy || !configured || exhausted; actions.append(next);
        }
        controls.append(actions);
      }
    }
    function prepareNext() {
      const source = currentWalk();
      if (!alive || busy || !configured || !source || walkView.exhausted ||
          walkView.cursor !== walkView.history.length - 1 || preparedNext?.source === source) return;
      discardNext();
      const body = { name: source.item.name, path: [...source.path] };
      const pending = { source, key: JSON.stringify(body), controller: new AbortController(), outcome: null, loadedAt: 0 };
      preparedNext = pending;
      pending.promise = fetchWalk('/walks/next', body, pending.controller, 'low').then(result => {
        pending.loadedAt = Date.now();
        return pending.outcome = { result };
      }, error => {
        if (alive && preparedNext === pending && error.status === 401) expire(error);
        return pending.outcome = { error };
      });
    }
    async function walkRequest(path, body) {
      if (busy || !configured) return;
      let entering = false;
      const started = performance.now();
      const focusNext = controls.contains(document.activeElement) && document.activeElement.matches('.save');
      let pending = path === '/walks/next' && preparedNext && preparedNext.source === currentWalk() &&
        preparedNext.key === JSON.stringify(body) ? preparedNext : null;
      if (pending?.outcome?.error || (pending?.loadedAt && Date.now() - pending.loadedAt >= 60_000)) pending = null;
      if (pending) preparedNext = null;
      else discardNext();
      const ticket = ++sequence;
      controller = pending?.controller || new AbortController(); busy = true; failure = null; failedSeed = false;
      retry = () => walkRequest(path, body); walkView.warnings = [];
      if (!pending?.outcome?.result) render(true);
      try {
        const outcome = pending ? pending.outcome || await pending.promise : { result: await fetchWalk(path, body, controller) };
        if (!active(ticket)) return;
        if (outcome.error) throw outcome.error;
        let result = outcome.result;
        if (result.item) await refreshNotes([result.item]);
        if (!active(ticket)) return;
        if (pending && result.item && !walkable(result)) {
          pending = null;
          render(true);
          result = await fetchWalk(path, body, controller);
          if (!active(ticket)) return;
          if (result.item) await refreshNotes([result.item]);
          if (!active(ticket)) return;
        }
        if (result.item && !walkable(result)) {
          throw Object.assign(new Error('Walk note unavailable'), { code: 'SOURCE_NOT_FOUND' });
        }
        usage('walk', result.item || result.exhausted ? 'success' : 'over_limit', pending ? undefined : performance.now() - started);
        walkView.warnings = result.warnings;
        if (!result.item && !result.exhausted) {
          failure = { code: 'WALK_RESOURCE_LIMIT' };
        } else {
          if (result.item) {
            walkView.history.push(result); walkView.cursor = walkView.history.length - 1;
            entering = true;
          }
          walkView.exhausted = result.exhausted;
        }
      } catch (err) {
        usage('walk', resultOf(err), performance.now() - started);
        if (!active(ticket) || err.name === 'AbortError') return;
        if (err.status === 401) { expire(err); return; }
        failure = err;
        if (err.code === 'EMBEDDING_DISABLED') embeddingEnabled = configured = false;
        if (path === '/walks/start' && body.name && unavailableSeed.has(err.code)) {
          failedSeed = true; retry = null;
        }
      } finally {
        if (active(ticket)) {
          controller = null; busy = false; render(!entering);
          if (focusNext) controls.querySelector('.save:not(:disabled)')?.focus({ preventScroll: true });
          if (!failure) prepareNext();
        }
      }
    }
    async function loadWalk() {
      failure = null; retry = loadWalk; failedSeed = false;
      try {
        if (embeddingEnabled === undefined || (!seedName && warmWalk)) {
          loadingModels = true; render();
          if (!seedName && warmWalk) await warmWalk.promise;
        }
        configured = embeddingEnabled ?? await loadModels();
        if (!alive) return;
        modelHint = configured ? '' : l("请在设置中启用 Embedding，再开始漫步。");
      } catch (err) {
        if (!alive || err.name === 'AbortError') return;
        if (err.status === 401) { expire(err); return; }
        failure = err;
      } finally {
        loadingModels = false;
      }
      if (!alive) return;
      const lostCurrent = currentWalk() && !walkable(currentWalk());
      repairWalk();
      if (configured && !failure && !currentWalk() && !walkView?.exhausted) {
        if (seedName && !noteID(seedName)) {
          failure = { code: 'SOURCE_NOT_FOUND' }; failedSeed = true; retry = null; render(); return;
        }
        await startWalk(lostCurrent ? undefined : seedName);
      } else {
        render();
        prepareNext();
      }
    }
    return {
      async mount(parent) {
        parent.append(root);
        document.addEventListener('keydown', keydown);
        if (kind === 'review') await loadReview();
        else {
          if (seedName && walkView?.key !== pageKey) walkView = null;
          const recheck = embeddingEnabled !== undefined && (modelsNeedCheck || embeddingEnabled === false);
          modelsNeedCheck = false;
          await loadWalk();
          if (alive && recheck) recheckModels();
        }
      },
      updateModels() {
        if (kind !== 'walk' || loadingModels || configured === embeddingEnabled) return;
        cancel();
        loadWalk();
      },
      updateNotes() {
        const source = kind === 'walk' && currentWalk();
        if (kind === 'walk' && repairWalk()) {
          const sameNote = source === currentWalk();
          if (!sameNote) { cancel(); failure = retry = null; }
          if (currentWalk()) { render(sameNote); prepareNext(); }
          else if (configured) startWalk();
          return;
        }
        if (getNote(currentName()) !== renderedNote || (waitingForNote && hydrated())) render(true);
      },
      destroy() { alive = false; cancel(); document.removeEventListener('keydown', keydown); root.remove(); },
    };
  }
  function settingsChanged() {
    warmWalk?.controller.abort(); warmWalk = null;
    modelsRequest?.controller.abort(); modelsRequest = null;
    embeddingEnabled = undefined; walkView = null; modelsNeedCheck = false;
  }
  return {
    createPage, preheat, settingsChanged, recheckModels,
    clear() {
      warmReview?.controller.abort(); warmReview = null;
      reviewView = null;
      settingsChanged();
    },
  };
}
