import { l, setAttr } from './i18n.js';
import { el, button } from './dom.js';
import { noteID } from './routes.js';
import { validNote } from './notes.js';
import { errorMessage as errorText } from './errors.js';
import { animateMotion, reducedMotion } from './motion.js';
import { usage, resultOf } from './privacy.js';

const unavailableSeed = new Set(['SOURCE_NOT_FOUND', 'WALK_ARCHIVED', 'NO_SOURCE_VECTORS']);

function bindReadingSwipe(surface, { start, move, end }) {
  let touchOrigin = null;
  const selectionActive = () => !!window.getSelection()?.toString();
  surface.addEventListener('touchstart', event => {
    if (touchOrigin) { end(0, false); touchOrigin = null; }
    if (event.touches.length !== 1 || selectionActive() || event.target.closest('button,a,input,textarea,select,pre,img,[contenteditable]')) return;
    const touch = event.touches[0];
    touchOrigin = { id: touch.identifier, x: touch.clientX, y: touch.clientY, time: event.timeStamp, offset: 0 };
    start?.(event.target, touch);
  }, { passive: true });
  surface.addEventListener('touchmove', event => {
    if (!touchOrigin || event.touches.length !== 1) return;
    const touch = event.touches[0], deltaX = touch.clientX - touchOrigin.x, deltaY = touch.clientY - touchOrigin.y;
    if (selectionActive() || !touchOrigin.offset && (event.timeStamp - touchOrigin.time >= 350 ||
        Math.abs(deltaY) > 10 && Math.abs(deltaY) >= Math.abs(deltaX))) {
      end(0, false, touchOrigin.id); touchOrigin = null; return;
    }
    if (touchOrigin.offset || Math.abs(deltaX) >= 10 && Math.abs(deltaX) > Math.abs(deltaY)) {
      touchOrigin.offset = deltaX;
      move?.(touch);
      if (event.cancelable) event.preventDefault();
    }
  }, { passive: false });
  for (const type of ['touchend', 'touchcancel']) surface.addEventListener(type, event => {
    const origin = touchOrigin;
    if (!origin || ![...event.changedTouches].some(touch => touch.identifier === origin.id)) return;
    touchOrigin = null;
    end(origin.offset, type === 'touchend' && !selectionActive(), origin.id);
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

export function createDiscovery({ request, sessionRequest, getIdentity, localToday, discoveryCard, startFromNote, expire }) {
  let reviewView = null, walkView = null;
  function createPage(kind, { key: pageKey, seedName }) {
    let alive = true, sequence = 0, controller = null, busy = false, failure = null, retry = null;
    let modelHint = '', configured = false, modelController = null, preparedNext = null, failedSeed = false;
    let cancelVisual = () => {};
    let positions, positionedBatch, moveReview;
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
        moveReview((reviewView.position + delta + count) % count, -delta,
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
      cancelVisual();
      sequence++; controller?.abort(); controller = null; busy = false; discardNext();
    }
    function message(text, error = false) {
      const node = el('p', error ? 'error' : 'sub', text);
      node.setAttribute('role', error ? 'alert' : 'status'); content.append(node);
    }
    function updateBusy() {
      root.setAttribute('aria-busy', String(kind === 'review' ? busy && !reviewView :
        busy || !!modelController));
    }
    function render(keepWalkPosition = false) {
      if (!alive) return;
      const scroll = keepWalkPosition ? content.querySelector('.discovery-note')?.scrollTop : null;
      cancelVisual();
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
        if (retry) content.append(button(l("重试"), 'ghost discovery-retry', () => retry?.()));
      }
      if (scroll) content.querySelector('.discovery-note')?.scrollTo({ top: scroll, behavior: 'instant' });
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
      batch.items.forEach((item, index) => {
        let card;
        if (item.unavailable) {
          card = el('article', 'discovery-note');
          card.append(el('p', 'sub', l("这条笔记已不存在或无法访问。")));
        } else card = discoveryCard(item.note);
        card.hidden = index !== selected; card.dataset.reviewIndex = String(index); stack.append(card);
      });
      content.append(stack);
      if (!positions?.isConnected) {
        positionedBatch = batch;
        positions = el('div', 'pg review-positions');
        positions.setAttribute('role', 'group'); setAttr(positions, 'aria-label', l("回顾条目"));
        batch.items.forEach((_, index) => {
          const dot = button('', 'dt', () => moveReview(index, index > reviewView.position ? -1 : 1, index));
          setAttr(dot, 'aria-label', l("第 {0} / {1} 条", { 0: index + 1, 1: batch.items.length }));
          positions.append(dot);
        });
        controls.append(positions);
      }
      for (const [index, dot] of [...positions.children].entries()) {
        dot.classList.toggle('on', index === selected);
        dot.setAttribute('aria-pressed', String(index === selected));
      }
      const actions = el('div', 'discovery-actions'), current = batch.items[selected];
      if (!current.unavailable) {
        if (current.note.state === 'NORMAL') actions.append(button(l("从这条漫步"), 'secondary', () => startFromNote(current.note)));
      }
      actions.append(button(l("下一条"), 'save', () => {
        move((selected + 1) % batch.items.length, -1, 'next');
      }));
      controls.append(actions);
      const card = stack.querySelector(`[data-review-index="${selected}"]`);
      let drag, animation;
      moveReview = move;
      function move(index, direction, focus, from = 0) {
        if (selected === index || !alive || !stack.isConnected) return;
        const scroll = card.scrollTop;
        reviewView.position = index; render();
        const nextStack = content.querySelector('.review-stack');
        const next = nextStack.querySelector(`[data-review-index="${index}"]`);
        const visual = el('div', card.className);
        visual.classList.remove('discovery-note');
        visual.classList.add('review-outgoing');
        visual.inert = true; visual.setAttribute('aria-hidden', 'true');
        const outgoingContent = el('div', 'review-outgoing-content');
        outgoingContent.append(...card.childNodes);
        visual.append(outgoingContent);
        nextStack.append(visual);
        visual.scrollTop = scroll;
        const reduce = reducedMotion(), destination = direction * nextStack.clientWidth * .92;
        const angle = direction * 2.5;
        const leaving = animateMotion(visual, reduce ? [{ opacity: 1 }, { opacity: 0 }] : [
          { transform: `translateX(${from}px) rotate(0deg)` },
          { transform: `translateX(${destination}px) rotate(${angle}deg)` },
        ], 'responsive', { fill: 'both', easing: 'linear' });
        const fade = reduce ? null : animateMotion(outgoingContent, [
          { opacity: 1 }, { opacity: 1, offset: .7 }, { opacity: 0 },
        ], 'responsive', { fill: 'both', easing: 'linear' });
        let entering, canceled = false;
        if (reduce) next.style.opacity = '0';
        else entering = animateMotion(next, [{ transform: 'translateY(8px) scale(.96)', opacity: .92 }, { transform: 'none', opacity: 1 }]);
        cancelVisual = () => { canceled = true; leaving.cancel(); fade?.cancel(); entering?.cancel(); visual.remove(); next.style.opacity = ''; };
        leaving.finished.then(() => {
          visual.remove();
          if (reduce && !canceled) {
            entering = animateMotion(next, [{ opacity: 0 }, { opacity: 1 }], 'tactile', { fill: 'backwards' });
            next.style.opacity = '';
          }
        }, () => {});
        if (focus === 'next') root.querySelector('.discovery-actions .save')?.focus({ preventScroll: true });
        else if (focus != null) root.querySelectorAll('.review-positions button')[focus]?.focus({ preventScroll: true });
      }
      function startDrag(target, x, y, id) {
        if (batch.items.length < 2 || target.closest('button,a,input,pre')) return;
        cancelVisual(); animation?.cancel();
        drag = { id, x, y, offset: 0 };
      }
      function dragTo(x, y, id) {
        if (!drag || drag.id !== id) return false;
        const offset = x - drag.x, vertical = y - drag.y;
        if (drag.offset === 0 && Math.abs(vertical) > Math.abs(offset) && Math.abs(vertical) > 10) { drag = null; return false; }
        if (Math.abs(offset) < 9 && drag.offset === 0) return false;
        if (drag.offset === 0 && !reducedMotion()) {
          const index = (selected - Math.sign(offset) + batch.items.length) % batch.items.length;
          drag.preview = stack.querySelector(`[data-review-index="${index}"]`).cloneNode(true);
          drag.preview.hidden = false; drag.preview.inert = true;
          drag.preview.classList.remove('discovery-note'); drag.preview.classList.add('review-preview');
          drag.preview.removeAttribute('data-review-index');
          stack.prepend(drag.preview);
        }
        drag.offset = offset;
        if (!reducedMotion()) {
          const progress = Math.min(1, Math.abs(offset) / stack.clientWidth);
          card.style.transform = `translateX(${offset}px)`;
          if (drag.preview) drag.preview.style.transform = `translateY(${8 * (1 - progress)}px) scale(${.96 + .04 * progress})`;
        }
        return true;
      }
      function settle(id, released) {
        if (!drag || drag.id !== id) return;
        const { offset, preview } = drag; drag = null;
        preview?.remove();
        const direction = Math.sign(offset);
        const next = (selected - direction + batch.items.length) % batch.items.length;
        if (released && Math.abs(offset) >= Math.min(96, stack.clientWidth / 4)) move(next, direction, null, offset);
        else if (offset) {
          card.style.transform = '';
          animation = animateMotion(card, [{ transform: `translateX(${offset}px)` }, { transform: 'none' }], 'tactile');
        }
      }
      stack.addEventListener('pointerdown', event => {
        if (event.pointerType === 'touch' || event.button !== 0 || event.target.closest('.note-content')) return;
        startDrag(event.target, event.clientX, event.clientY, event.pointerId);
      });
      stack.addEventListener('pointermove', event => {
        if (event.pointerType !== 'touch' && dragTo(event.clientX, event.clientY, event.pointerId)) stack.setPointerCapture(event.pointerId);
      });
      stack.addEventListener('pointerup', event => { if (event.pointerType !== 'touch') settle(event.pointerId, true); });
      stack.addEventListener('pointercancel', event => { if (event.pointerType !== 'touch') settle(event.pointerId, false); });
      bindReadingSwipe(stack, {
        start: (target, touch) => startDrag(target, touch.clientX, touch.clientY, touch.identifier),
        move: touch => dragTo(touch.clientX, touch.clientY, touch.identifier),
        end: (_, released, id) => settle(id ?? drag?.id, released),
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
        const batch = await request('/reviews/daily', { controller });
        if (!active(ticket)) return;
        if (!batch?.id || !/^\d{4}-\d{2}-\d{2}$/.test(batch.date) || !batch.timezone || !Array.isArray(batch.items) ||
            batch.items.some(item => !item || !noteID(item.name) || typeof item.unavailable !== 'boolean' ||
              (!item.unavailable && (!validNote(item.note) || item.note.name !== item.name)))) {
          throw Object.assign(new Error('Invalid daily review'), { code: 'REVIEW_RESPONSE_INVALID' });
        }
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
    const currentWalk = () => walkView?.history[walkView.cursor];
    function startWalk(name) {
      cancel();
      walkView = { key: pageKey, history: [], cursor: -1, exhausted: false, warnings: [] };
      return walkRequest('/walks/start', name ? { name } : {});
    }
    function moveWalk(delta) {
      const position = walkView?.cursor + delta;
      if (position < 0 || !walkView?.history[position]) return;
      cancel(); failure = retry = null;
      walkView.cursor = position; render();
      prepareNext();
    }
    function nextWalk() {
      const result = currentWalk();
      if (!result) return;
      if (walkView.cursor < walkView.history.length - 1) moveWalk(1);
      else if (!walkView.exhausted) return walkRequest('/walks/next', {
        name: result.item.note.name, path: [...result.path],
      });
    }
    function renderWalk() {
      if (modelHint || failure?.code === 'EMBEDDING_DISABLED') {
        message(modelHint || discoveryText(failure));
        const settings = el('a', 'dlink', l("打开设置")); settings.href = '/settings'; settings.dataset.route = ''; content.append(settings);
        return;
      }
      const result = currentWalk(), exhausted = walkView?.exhausted && walkView.cursor === walkView.history.length - 1;
      if (result?.item) {
        const notes = el('div', 'walk-cards'); notes.append(discoveryCard(result.item.note)); content.append(notes);
        bindReadingSwipe(notes, { end: (distance, released) => {
          if (!released || Math.abs(distance) < Math.min(96, notes.clientWidth / 4)) return;
          if (distance > 0) moveWalk(-1); else nextWalk();
        } });
      } else if (busy || modelController) {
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
    async function fetchWalk(path, body, pending) {
      const result = await sessionRequest(path, { method: 'POST', body, controller: pending });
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
      return result;
    }
    function prepareNext() {
      const source = currentWalk();
      if (!alive || busy || !configured || !source || walkView.exhausted ||
          walkView.cursor !== walkView.history.length - 1 || preparedNext?.source === source) return;
      discardNext();
      const body = { name: source.item.note.name, path: [...source.path] };
      const pending = { source, key: JSON.stringify(body), controller: new AbortController(), outcome: null, loadedAt: 0 };
      preparedNext = pending;
      pending.promise = fetchWalk('/walks/next', body, pending.controller).then(result => {
        pending.loadedAt = Date.now();
        return pending.outcome = { result };
      }, error => {
        if (alive && preparedNext === pending && error.status === 401) expire(error);
        return pending.outcome = { error };
      });
    }
    async function walkRequest(path, body) {
      if (busy || !configured) return;
      cancelVisual();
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
        const result = outcome.result;
        usage('walk', result.item || result.exhausted ? 'success' : 'over_limit', pending ? undefined : performance.now() - started);
        walkView.warnings = result.warnings;
        if (!result.item && !result.exhausted) {
          failure = { code: 'WALK_RESOURCE_LIMIT' };
        } else {
          if (result.item) {
            const current = content.querySelector('.walk-cards > .discovery-note');
            if (current) {
              const leaving = animateMotion(current, [{ opacity: 1 }, { transform: 'translateY(-24px)', opacity: 0 }],
                'tactile', { duration: 100, fill: 'forwards' });
              cancelVisual = () => leaving.cancel();
              if (!await leaving.finished.then(() => active(ticket), () => false)) return;
            }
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
        if (path === '/walks/start' && body.name && unavailableSeed.has(err.code)) {
          failedSeed = true; retry = null;
        }
      } finally {
        if (active(ticket)) {
          controller = null; busy = false; render(!entering);
          if (entering) {
            const next = content.querySelector('.discovery-note');
            const animation = animateMotion(next, [{ opacity: 0 }, { opacity: 1 }], 'tactile', { fill: 'backwards' });
            cancelVisual = () => animation.cancel();
          }
          if (focusNext) controls.querySelector('.save:not(:disabled)')?.focus({ preventScroll: true });
          if (!failure) prepareNext();
        }
      }
    }
    async function loadWalk() {
      const pending = new AbortController();
      modelController?.abort(); modelController = pending;
      failure = null; retry = loadWalk; failedSeed = false;
      render();
      try {
        const models = await sessionRequest('/models', { controller: pending });
        if (!alive || modelController !== pending) return;
        if (typeof models?.embedding?.enabled !== 'boolean') {
          throw Object.assign(new Error('Invalid models response'), { code: 'WALK_RESPONSE_INVALID' });
        }
        configured = models.embedding?.enabled === true;
        modelHint = configured ? '' : l("请在设置中启用 Embedding，再开始漫步。");
        if (!configured) discardNext();
      } catch (err) {
        if (!alive || modelController !== pending || err.name === 'AbortError') return;
        if (err.status === 401) { expire(err); return; }
        failure = err;
      } finally {
        if (alive && modelController === pending) {
          modelController = null;
          render();
        }
      }
      if (alive && configured && !failure) {
        if (walkView?.key !== pageKey || (!currentWalk() && !walkView.exhausted)) {
          if (seedName && !noteID(seedName)) {
            failure = { code: 'SOURCE_NOT_FOUND' }; failedSeed = true; retry = null; render(); return;
          }
          await startWalk(seedName);
        } else prepareNext();
      }
    }
    return {
      async mount(parent) {
        parent.append(root);
        document.addEventListener('keydown', keydown);
        if (kind === 'review') await loadReview();
        else {
          if (walkView?.key !== pageKey) walkView = null;
          await loadWalk();
        }
      },
      refresh() {
        cancel();
        if (kind === 'review') loadReview();
        else {
          walkView = null;
          failure = retry = null; render();
          loadWalk();
        }
      },
      destroy() { alive = false; cancel(); document.removeEventListener('keydown', keydown); modelController?.abort(); root.remove(); },
    };
  }
  return {
    createPage,
    clear() { reviewView = walkView = null; },
    invalidate({ settings = false } = {}) {
      walkView = null;
      if (!settings) reviewView = null;
    },
  };
}
