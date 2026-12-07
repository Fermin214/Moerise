import { l, setAttr, setText } from './i18n.js';
import { createBoughScene, echoBend, fitBounds, flowerCenter, flowerRadius, lodBucket, pointAppearance, transformMapView, visiblePoints } from './bough-scene.js';
import { usage, resultOf } from './privacy.js';

import { buildAssets } from './bough-ink.js';

export function preheatMapInk() {
  const theme = getComputedStyle(document.documentElement).colorScheme === 'dark' ? 'dark' : 'light';
  buildAssets(theme);
}

const resource = /^memos\/[A-Za-z0-9_-]+$/;
const digest = /^[a-f0-9]{64}$/;
const finite = (object, keys) => object && keys.every(key => Number.isFinite(object[key]));
const unit = value => Number.isFinite(value) && value >= 0 && value <= 1;

export function validMap(data) {
  if (!data || data.algorithm !== 'bough-v1' || !['ready', 'empty', 'disabled'].includes(data.status) ||
      !Number.isSafeInteger(data.projection_revision) || data.projection_revision < 0 ||
      !['years', 'branches', 'moss', 'labels', 'points', 'links'].every(key => Array.isArray(data[key]))) return false;
  const { status, years, branches, moss, labels, points, links, bounds } = data;
  if (status === 'disabled') {
    return data.disabled_reason === 'stargazing' && data.layout_version === '' && data.layout_frame === '' &&
      !bounds && ![years, branches, moss, labels, points, links].some(items => items.length);
  }
  if (!digest.test(data.layout_version) || !digest.test(data.layout_frame) ||
      !['tags', 'seasons'].includes(data.grouping) || data.disabled_reason !== undefined) return false;
  if (status === 'empty') return !bounds && ![years, branches, moss, labels, points, links].some(items => items.length);
  if (!points.length || !branches.length || !labels.length || !years.length ||
      !finite(bounds, ['min_x', 'max_x', 'min_y', 'max_y']) || bounds.min_x >= bounds.max_x || bounds.min_y >= bounds.max_y ||
      years.some((year, index) => !Number.isInteger(year) || (index > 0 && year <= years[index - 1]))) return false;
  const groups = new Set(labels.map(label => label?.id));
  if (groups.size !== labels.length || labels.some(label => !finite(label, ['x', 'y']) ||
      typeof label.id !== 'string' || typeof label.label !== 'string' || !Number.isInteger(label.count) || label.count < 1 || !unit(label.birth))) return false;
  if (branches.some(branch => !finite(branch, ['w0', 'w1', 'seed']) || ![0, 1, 2, 3].includes(branch.depth) ||
      typeof branch.id !== 'string' || !(groups.has(branch.group_id) || branch.group_id === 'trunk') || !years.includes(branch.year) ||
      branch.w0 <= 0 || branch.w1 <= 0 || !unit(branch.birth_start) || !unit(branch.birth_end) || branch.birth_end <= branch.birth_start ||
      !Array.isArray(branch.points) || branch.points.length < 2 ||
      branch.points.some(point => !finite(point, ['x', 'y', 'angle']) || !unit(point.t)))) return false;
  if (moss.some(item => !finite(item, ['x', 'y', 'rx', 'ry', 'rot']) || item.rx <= 0 || item.ry <= 0 || !unit(item.birth))) return false;
  const names = new Map();
  for (const point of points) {
    if (!finite(point, ['x', 'y', 'out_angle', 'rotation', 'size']) || !resource.test(point.name) || names.has(point.name) ||
        !['bud', 'red_bud', 'blossom'].includes(point.kind) || ![0, 1, 2].includes(point.lod) || point.size <= 0 ||
        !groups.has(point.group_id) || !years.includes(point.year) || !Number.isInteger(point.sprite) || point.sprite < 0 ||
        !Number.isInteger(point.month) || point.month < 1 || point.month > 12 || !unit(point.birth) ||
        !Number.isInteger(point.word_count) || point.word_count < 0 || typeof point.source_hash !== 'string' || !point.source_hash ||
        !Array.isArray(point.tags) || point.tags.some(tag => typeof tag !== 'string') ||
        (point.excerpt !== undefined && typeof point.excerpt !== 'string') ||
        (point.create_time !== undefined && typeof point.create_time !== 'string')) return false;
    names.set(point.name, point.group_id);
  }
  const degrees = new Map(), edges = new Set();
  for (const link of links) {
    if (!link || !names.has(link.source) || !names.has(link.target) || names.get(link.source) === names.get(link.target) ||
        !(link.weight >= .60 && link.weight <= 1)) return false;
    const pair = [link.source, link.target].sort().join('|');
    if (edges.has(pair)) return false;
    edges.add(pair);
    for (const name of [link.source, link.target]) {
      const degree = (degrees.get(name) || 0) + 1;
      if (degree > 2) return false;
      degrees.set(name, degree);
    }
  }
  return true;
}

const groupNames = {
  misc: l("散记"), 'season:spring': l("春"), 'season:summer': l("夏"),
  'season:autumn': l("秋"), 'season:winter': l("冬"),
};

function node(tag, className = '', text = '') {
  const element = document.createElement(tag);
  element.className = className;
  setText(element, text);
  return element;
}

function button(className, label, action) {
  const element = node('button', className, label);
  element.type = 'button';
  element.addEventListener('click', action);
  return element;
}

function iconButton(parent, label, path, action) {
  const control = button('btn', '', action);
  setAttr(control, 'aria-label', label);
  setAttr(control, 'title', label);
  const ns = 'http://www.w3.org/2000/svg';
  const icon = document.createElementNS(ns, 'svg');
  icon.setAttribute('class', 'i');
  icon.setAttribute('viewBox', '0 0 24 24');
  icon.setAttribute('aria-hidden', 'true');
  const shape = document.createElementNS(ns, 'path');
  shape.setAttribute('d', path);
  icon.append(shape);
  control.append(icon);
  parent.append(control);
  return control;
}

export function createMapPage({ request, handleFailure, getNote, hydrated, renderNote, initialView, onViewChange, pushLayer,
  initialData, replicaRevision, onData }) {
  const lifecycle = new AbortController(), signal = lifecycle.signal;
  const reducedMotion = matchMedia('(prefers-reduced-motion: reduce)');
  const root = node('div', 'map-page');
  const field = node('div', 'map-field');
  const canvas = node('canvas', 'map-canvas');
  const years = node('div', 'bough-years');
  const labels = node('div', 'bough-labels');
  const semantics = node('div', 'sr');
  const tools = node('div', 'map-tools');
  const status = node('div', 'map-status');
  const message = node('p', 'sub'), preview = node('div', 'map-preview');
  const reader = node('aside', 'map-reader');
  const retry = button('ghost map-retry', l("重试"), () => load());
  field.id = 'map-field';
  field.tabIndex = 0;
  field.setAttribute('role', 'group');
  setAttr(field, 'aria-label', l("折枝"));
  setAttr(field, 'aria-description', l("拖动平移，滚轮或双指缩放。方向键平移，加减键缩放，Home 归位，R 刷新。Tab 选花，Enter 阅读。"));
  canvas.setAttribute('aria-hidden', 'true');
  years.setAttribute('role', 'group');
  setAttr(years, 'aria-label', l("年份"));
  setAttr(reader, 'aria-label', l("笔记详情"));
  for (const element of [reader, preview, years, retry, message, tools]) element.hidden = true;
  preview.setAttribute('role', 'tooltip');
  field.append(canvas, semantics, labels, tools, years, preview);
  status.append(message, retry);
  root.append(field, reader, status);

  const scene = createBoughScene(canvas);
  const pageKey = history.state?.webKey;
  const points = new Map(), semanticButtons = new Map(), labelButtons = new Map(), pointers = new Map();
  let data, view, overview, activeGroup = '', focusYear = 'all', selected = '', hovered = '', growth = 1;
  let requestController, displayFrame, motionFrame, hoverTimer, semanticKey, readerBody, readerEchoes, readerClose;
  let resetting = false;
  let refreshOnReconnect = false;
  let displayedNote, displayedMissing, framedEcho;
  let readerName = '', restoreReaderFocus, openedAt, candidate, flowerUnderPointer, origin, dragged, blankTap, viewSaveTimer;
  let currentVisible = [];
  const excerpt = point => point?.excerpt || point?.tags.map(tag => `#${tag}`).join(' ') || l("附件笔记");
  const fit = () => fitBounds(data?.bounds, field.clientWidth, field.clientHeight);
  const camera = () => view && { ...view, fitScale: overview.scale };
  const atOverview = (current, target) => current.x === target.x && current.y === target.y && current.scale === target.scale;
  const setMessage = (text = '', error = false) => {
    setText(message, text);
    message.hidden = !text;
    message.className = error ? 'error' : 'sub';
    message.setAttribute('role', error ? 'alert' : 'status');
  };
  const saveView = () => {
    clearTimeout(viewSaveTimer);
    viewSaveTimer = null;
    if (data && view) onViewChange({ frame: data.layout_frame, ...view, selected: readerName, focusYear, activeGroup });
  };
  const visible = () => data && view ? visiblePoints(data, camera(), focusYear, activeGroup, growth) : [];

  function draw() {
    displayFrame = null;
    if (signal.aborted) return;
    currentVisible = visible();
    scene.draw(data, camera(), focusYear, activeGroup, growth, selected, hovered, readerName, currentVisible);
    if (!data || !view) return;
    const zoom = view.scale / overview.scale;
    const offset = Math.hypot((view.x - overview.x) * view.squeeze, view.y - overview.y) * view.scale;
    const hideReset = !data.bounds || (!activeGroup && zoom >= .85 && zoom <= 1.20 && offset <= 40);
    if (hideReset && document.activeElement === reset) field.focus({ preventScroll: true });
    reset.hidden = hideReset;
    const nextKey = `${data.layout_version}:${focusYear}:${activeGroup}:${lodBucket(view.scale, overview.scale)}:${growth}`;
    if (nextKey !== semanticKey) {
      semanticKey = nextKey;
      const next = new Set(currentVisible.map(point => point.name));
      for (const [name, control] of semanticButtons) {
        if (!next.has(name)) {
          if (document.activeElement === control) field.focus({ preventScroll: true });
          control.remove();
          semanticButtons.delete(name);
        }
      }
      for (const point of currentVisible) {
        if (semanticButtons.has(point.name)) {
          setText(semanticButtons.get(point.name), excerpt(point));
          continue;
        }
        const control = button('bough-point', excerpt(point), () => readPoint(point.name));
        control.dataset.note = point.name;
        control.tabIndex = -1;
        semantics.append(control);
        semanticButtons.set(point.name, control);
      }
    }
    const scale = Math.max(.78, Math.min(1.2, view.scale / overview.scale)) * (field.clientWidth < 600 ? .82 : 1);
    for (const label of data.labels) {
      const control = labelButtons.get(label.id);
      const position = scene.position(label, view);
      control.hidden = growth < label.birth || position.x < 0 || position.x > field.clientWidth ||
        position.y < 0 || position.y > field.clientHeight;
      control.style.left = `${position.x}px`;
      control.style.top = `${position.y}px`;
      control.style.setProperty('--label-scale', scale);
      control.setAttribute('aria-pressed', String(activeGroup === label.id));
    }
    field.dataset.rendered = String(data.status === 'ready');
    field.dataset.lod = String(lodBucket(view.scale, overview.scale));
  }

  function scheduleDraw() {
    if (displayFrame == null) displayFrame = requestAnimationFrame(draw);
  }

  function move(next, deferSave = false) {
    view = next;
    scheduleDraw();
    if (deferSave) viewSaveTimer ??= setTimeout(saveView, 120);
    else saveView();
  }

  function animate(duration, update, done) {
    cancelAnimationFrame(motionFrame);
    if (reducedMotion.matches) { update(1); done?.(); return; }
    const start = performance.now();
    const tick = time => {
      const progress = Math.min(1, (time - start) / duration);
      update(progress);
      if (progress < 1) motionFrame = requestAnimationFrame(tick);
      else { motionFrame = null; done?.(); }
    };
    motionFrame = requestAnimationFrame(tick);
  }

  function focusCamera(target, done) {
    const before = view;
    animate(340, progress => {
      const t = 1 - (1 - progress) ** 3;
      move({ ...target, x: before.x + (target.x - before.x) * t,
        y: before.y + (target.y - before.y) * t, scale: before.scale + (target.scale - before.scale) * t }, progress < 1);
    }, done);
  }

  function finishMotion() {
    cancelAnimationFrame(motionFrame);
    motionFrame = null;
    resetting = false;
    growth = 1;
    framedEcho = undefined;
  }

  function setYear(year) {
    finishMotion();
    focusYear = year;
    for (const control of years.children) control.setAttribute('aria-pressed', String(control.dataset.year === String(year)));
    if (selected && !visible().some(point => point.name === selected)) selected = '';
    hover('');
    saveView();
    scheduleDraw();
  }

  function resetView(smooth = false) {
    if (!data?.bounds) return;
    activeGroup = '';
    finishMotion();
    hover('');
    if (smooth && !atOverview(view, overview)) {
      resetting = true;
      focusCamera(overview, () => { resetting = false; });
    } else move(overview);
  }
  const reset = iconButton(tools, l("全图复位"), 'M3 12h4m10 0h4M12 3v4m0 10v4M18 12a6 6 0 1 1-12 0 6 6 0 0 1 12 0', () => resetView(true));
  reset.hidden = true;
  const replay = iconButton(tools, l("生长重演"), 'M8 6.5v11l9-5.5-9-5.5Z', () => {
    if (!data?.bounds || reducedMotion.matches) return;
    finishMotion();
    growth = 0;
    scheduleDraw();
    animate(3800, value => { growth = value * value * (3 - 2 * value); scheduleDraw(); });
  });
  const fullscreen = iconButton(tools, l("全屏预览"), 'M8 3H3v5M16 3h5v5M21 16v5h-5M8 21H3v-5', () => {
    const active = !root.classList.contains('map-fullscreen');
    setFullscreen(active);
    if (active) root.requestFullscreen?.().catch(() => {});
    else if (document.fullscreenElement === root) document.exitFullscreen().catch(() => {});
  });
  function setFullscreen(active) {
    root.classList.toggle('map-fullscreen', active);
    fullscreen.setAttribute('aria-pressed', String(active));
  }
  document.addEventListener('fullscreenchange', () => {
    if (!document.fullscreenElement) setFullscreen(false);
  }, { signal });

  function clearReader(restoreFocus) {
    const previous = readerName;
    if (framedEcho) finishMotion();
    readerName = selected = '';
    framedEcho = undefined;
    reader.hidden = true;
    reader.replaceChildren();
    readerBody = displayedNote = displayedMissing = undefined;
    if (restoreFocus) {
      (semanticButtons.get(previous) || field).focus({ preventScroll: true });
      selected = previous;
    }
    saveView();
    scheduleDraw();
  }

  function dismissReader(restoreFocus = true) {
    if (!history.state?.mapReader) {
      clearReader(restoreFocus);
      return;
    }
    if (restoreReaderFocus !== undefined) return;
    restoreReaderFocus = restoreFocus;
    if (!restoreFocus) {
      selected = '';
      scheduleDraw();
    }
    history.back();
  }

  window.addEventListener('popstate', () => {
    if (location.pathname !== '/map' || history.state?.webKey !== pageKey) return;
    const target = history.state?.mapView?.selected;
    if (history.state?.mapReader && points.has(target)) readPoint(target);
    else if (readerName) clearReader(restoreReaderFocus ?? true);
    restoreReaderFocus = undefined;
  }, { signal });

  function updateNote() {
    if (!readerName) return;
    const note = getNote(readerName), missing = !note && hydrated();
    if (displayedNote === note && displayedMissing === missing) return;
    displayedNote = note;
    displayedMissing = missing;
    const content = note ? renderNote(note) : node('p', 'sub', missing ?
      l("这条笔记已不存在或无法访问。") : l("正在读取笔记…"));
    if (!note) content.setAttribute('role', 'status');
    readerBody.replaceChildren(content);
  }

  function echoNames(name) {
    return data.links.flatMap(link => link.source === name ? [link.target] : link.target === name ? [link.source] : []);
  }

  function echoOffsets(point, scale) {
    const names = echoNames(point.name);
    if (!names.length) return [];
    return visiblePoints(data, { ...camera(), scale }, focusYear, activeGroup, growth)
      .filter(echo => names.includes(echo.name))
      .map(echo => {
        const x = (echo.x - point.x) * scale * view.squeeze, y = (echo.y - point.y) * scale, controlY = y / 2 - echoBend(x);
        const turn = controlY < Math.min(0, y) ? controlY / (2 * controlY - y) : 0;
        return { echo, x, y, minY: 2 * (1 - turn) * turn * controlY + turn ** 2 * y };
      });
  }

  function echoCamera(point, zoom = overview.scale * 1.7) {
    const fieldRect = field.getBoundingClientRect(), card = reader.getBoundingClientRect();
    const width = fieldRect.width, height = fieldRect.height;
    const left = Math.max(0, card.left - fieldRect.left), top = Math.max(0, card.top - fieldRect.top);
    const right = Math.max(0, fieldRect.right - card.right), bottom = Math.max(0, fieldRect.bottom - card.bottom);
    const spaces = [[0, 0, left, height], [0, 0, width, top],
      [width - right, 0, right, height], [0, height - bottom, width, bottom]];
    spaces.sort((first, second) => second[2] * second[3] - first[2] * first[3]);
    const largest = spaces[0];
    const framingAt = scale => {
      const bucket = lodBucket(scale, overview.scale), horizontalScale = scale * view.squeeze;
      const flowers = [{ echo: point, x: 0, y: 0, minY: 0 }, ...echoOffsets(point, scale)];
      let minX = 0, maxX = 0, minY = 0, maxY = 0;
      for (const { echo, x, y, minY: curveTop } of flowers) {
        const appearance = pointAppearance(echo, data.years.at(-1), focusYear, activeGroup, bucket);
        const center = appearance ? flowerCenter(echo, appearance.kind, growth) : echo;
        const radius = appearance ? flowerRadius(echo, appearance.kind, growth, echo === point) : 0;
        const centerX = x + (center.x - echo.x) * horizontalScale;
        const centerY = y + (center.y - echo.y) * scale;
        minX = Math.min(minX, x - 16, centerX - radius * horizontalScale - 2);
        maxX = Math.max(maxX, x + 16, centerX + radius * horizontalScale + 2);
        minY = Math.min(minY, y - 16, centerY - radius * scale - 2, curveTop - 2);
        maxY = Math.max(maxY, y + 16, centerY + radius * scale + 2);
      }
      const space = spaces.find(([, , w, h]) => w >= maxX - minX && h >= maxY - minY);
      return { scale, space, minX, maxX, minY, maxY };
    };
    const current = framingAt(Math.max(zoom, view.scale));
    const { scale, space, minX, maxX, minY, maxY } = current.space || current.scale === zoom ? current : framingAt(zoom);
    const [x, y, w, h] = space || largest;
    const centerX = space ? Math.min(x + w - maxX, Math.max(x - minX, x + w / 2)) : x + w / 2;
    const centerY = space ? Math.min(y + h - maxY, Math.max(y - minY, y + h / 2)) : y + h / 2;
    return { ...view, x: point.x + (width / 2 - centerX) / (scale * view.squeeze),
      y: point.y + (height / 2 - centerY) / scale, scale };
  }

  function jumpTo(name) {
    const point = points.get(name);
    if (!point || !view) return;
    activeGroup = '';
    setYear('all');
    readPoint(name, false);
    framedEcho = name;
    focusCamera(echoCamera(point), () => move(echoCamera(points.get(name))));
  }

  function updateReaderSnapshot() {
    const focused = document.activeElement;
    const focusedEcho = readerEchoes.contains(focused) ? focused.dataset.note : null;
    const items = echoNames(readerName).map(name => {
      const item = node('li');
      const control = button('ghost', '', () => jumpTo(name));
      control.append(node('span', '', excerpt(points.get(name))));
      control.dataset.note = name;
      item.append(control);
      return item;
    });
    readerEchoes.hidden = items.length === 0;
    readerEchoes.firstElementChild.nextElementSibling.replaceChildren(...items);
    if (focusedEcho) {
      const replacement = items.find(item => item.firstElementChild.dataset.note === focusedEcho)?.firstElementChild;
      (replacement || readerClose).focus({ preventScroll: true });
    }
  }

  function readPoint(name, avoidCard = true) {
    const point = points.get(name);
    if (!point || signal.aborted || readerName === name) return;
    if (framedEcho) finishMotion();
    hover('');
    if (!history.state?.mapReader) pushLayer({ mapReader: true });
    selected = readerName = name;
    const header = node('div', 'map-reader-tools');
    readerClose = iconButton(header, l("关闭笔记详情"), 'M6 6l12 12M18 6L6 18', () => dismissReader());
    readerBody = node('div');
    readerEchoes = node('div', 'bough-reader-echoes');
    readerEchoes.append(node('h2', '', l("岁月回响")), node('ul', 'bough-echo-list'));
    displayedNote = displayedMissing = undefined;
    reader.replaceChildren(header, readerBody, readerEchoes);
    updateReaderSnapshot();
    reader.hidden = false;
    reader.scrollTop = 0;
    updateNote();
    if (avoidCard) keepFlowerVisible();
    readerClose.focus({ preventScroll: true });
    saveView();
    scheduleDraw();
  }

  function keepFlowerVisible() {
    const point = points.get(readerName);
    if (!point) return;
    const fieldRect = field.getBoundingClientRect(), card = reader.getBoundingClientRect();
    const x = fieldRect.left + fieldRect.width / 2 + (point.x - view.x) * view.scale * view.squeeze;
    const y = fieldRect.top + fieldRect.height / 2 + (point.y - view.y) * view.scale;
    const overlapsCard = (dx, dy, minY) =>
      x + Math.max(0, dx) + 12 > card.left && x + Math.min(0, dx) - 12 < card.right &&
      y + Math.max(0, dy) + 12 > card.top && y + Math.min(0, dy, minY) - 12 < card.bottom;
    if (overlapsCard(0, 0, 0) || echoOffsets(point, view.scale).some(offset => overlapsCard(offset.x, offset.y, offset.minY))) {
      move(echoCamera(point, view.scale));
    }
  }

  function hover(name) {
    if (hovered === name) return;
    hovered = name;
    clearTimeout(hoverTimer);
    preview.hidden = true;
    scheduleDraw();
    if (!name) return;
    hoverTimer = setTimeout(() => {
      const point = points.get(name);
      if (!point || !view || signal.aborted) return;
      const spot = scene.position(point, view);
      setText(preview, excerpt(point));
      preview.hidden = false;
      preview.style.left = `${Math.max(10, Math.min(field.clientWidth - preview.offsetWidth - 10, spot.x + 14))}px`;
      preview.style.top = `${Math.max(10, Math.min(field.clientHeight - preview.offsetHeight - 10, spot.y + 12))}px`;
    }, 120);
  }

  function apply(next, immediate = false) {
    const previousFrame = data?.layout_frame;
    const sameFrame = previousFrame === next.layout_frame;
    data = next;
    overview = fit();
    if (!view || !sameFrame) {
      const saved = initialView?.frame === next.layout_frame ? initialView : null;
      view = saved && [saved.x, saved.y, saved.scale].every(Number.isFinite) && saved.scale > 0 ?
        { x: saved.x, y: saved.y, scale: saved.scale, squeeze: overview.squeeze } : overview;
      activeGroup = next.labels.some(label => label.id === saved?.activeGroup) ? saved.activeGroup : '';
      focusYear = next.years.includes(saved?.focusYear) ? saved.focusYear : 'all';
      initialView = null;
    }
    if (!next.years.includes(focusYear)) focusYear = 'all';
    if (!next.labels.some(label => label.id === activeGroup)) activeGroup = '';
    const echo = sameFrame ? framedEcho : undefined;
    finishMotion();
    points.clear();
    for (const point of next.points) points.set(point.name, point);
    labelButtons.clear();
    labels.replaceChildren();
    for (const label of next.labels) {
      const control = button('bough-label', groupNames[label.id] || label.label, () => {
        finishMotion();
        activeGroup = activeGroup === label.id ? '' : label.id;
        hover('');
        const anchor = next.branches.find(branch => branch.id === label.id)?.points;
        const target = anchor?.[Math.floor(anchor.length * .55)] || label;
        if (activeGroup) focusCamera({ ...view, x: target.x, y: target.y, scale: Math.max(view.scale, overview.scale * 1.3) });
        else move(fit());
        scheduleDraw();
      });
      labelButtons.set(label.id, control);
      labels.append(control);
    }
    years.replaceChildren();
    years.hidden = next.years.length < 2;
    if (!years.hidden) {
      for (const year of ['all', ...next.years]) {
        const control = button('ghost', year === 'all' ? l("全岁") : String(year), () => setYear(year));
        control.dataset.year = String(year);
        control.setAttribute('aria-pressed', String(year === focusYear));
        years.append(control);
      }
    }
    reset.disabled = replay.disabled = next.status !== 'ready';
    tools.hidden = next.status === 'disabled';
    setMessage(next.status === 'empty' ? l("还没有可显示的笔记。") : next.status === 'disabled' ? l("折枝已关闭。") : '');
    if (readerName && !points.has(readerName)) clearReader(reader.contains(document.activeElement));
    else if (readerName) {
      updateReaderSnapshot();
      if (readerName === echo) {
        framedEcho = echo;
        view = echoCamera(points.get(echo));
      }
    }
    const restored = history.state?.mapView?.selected;
    if (!readerName && history.state?.mapReader && points.has(restored)) readPoint(restored);
    saveView();
    if (immediate) { cancelAnimationFrame(displayFrame); draw(); }
    else scheduleDraw();
  }

  function fail(error) {
    if (error.code === 'MAP_INCOMPATIBLE') setMessage(l("折枝版本不匹配，请将 Core 与客户端升级到相互兼容的版本。"), true);
    else if (error.code === 'MAP_RESPONSE_INVALID') setMessage(l("服务返回的折枝格式无效，请刷新页面。"), true);
    else { setMessage('', true); handleFailure(message, error); }
    retry.hidden = false;
  }

  async function load({ background = false } = {}) {
    if (signal.aborted) return;
    requestController?.abort();
    const controller = requestController = new AbortController();
    const revision = replicaRevision();
    if (!navigator.onLine && data) {
      refreshOnReconnect = true;
      requestController = null;
      field.setAttribute('aria-busy', 'false');
      return;
    }
    refreshOnReconnect = false;
    field.setAttribute('aria-busy', String(!background));
    const loading = !data && setTimeout(() => {
      if (!signal.aborted && controller === requestController) {
        setMessage(l("正在加载折枝…"));
        message.classList.add('map-loading');
      }
    }, 250);
    try {
      const next = await request('/map', { controller, priority: background ? 'low' : undefined });
      if (signal.aborted || controller !== requestController) return;
      if (next?.algorithm !== 'bough-v1') throw Object.assign(new Error('Incompatible Bough layout'), { code: 'MAP_INCOMPATIBLE' });
      if (!validMap(next)) throw Object.assign(new Error('Invalid Bough layout'), { code: 'MAP_RESPONSE_INVALID' });
      retry.hidden = true;
      onData(next, revision);
      if (signal.aborted) return;
      if (!data || data.layout_version !== next.layout_version || data.status !== next.status) apply(next);
      else setMessage(next.status === 'empty' ? l("还没有可显示的笔记。") : '');
      if (openedAt != null) { usage('stars', 'success', performance.now() - openedAt); openedAt = null; }
    } catch (error) {
      if (controller === requestController && !signal.aborted && error.name !== 'AbortError') {
        if (!background || error.status === 401) fail(error);
        else refreshOnReconnect = !navigator.onLine;
        if (openedAt != null) { usage('stars', resultOf(error), performance.now() - openedAt); openedAt = null; }
      }
    } finally {
      clearTimeout(loading);
      if (controller === requestController) {
        requestController = null;
        field.setAttribute('aria-busy', 'false');
      }
    }
  }

  function local(clientX, clientY) {
    const rect = canvas.getBoundingClientRect();
    return { x: clientX - rect.left - rect.width / 2, y: clientY - rect.top - rect.height / 2 };
  }
  function pick(event) {
    const rect = canvas.getBoundingClientRect();
    return scene.pick(event.clientX - rect.left, event.clientY - rect.top);
  }
  function gesture() {
    const [first, second] = pointers.values();
    if (!second) return { center: local(first.x, first.y), distance: 0 };
    return { center: local((first.x + second.x) / 2, (first.y + second.y) / 2),
      distance: Math.hypot(first.x - second.x, first.y - second.y) };
  }
  field.addEventListener('pointerdown', event => {
    if (event.target !== canvas) blankTap = undefined;
    if (!view || event.target !== canvas || event.button !== 0 || pointers.size >= 2) return;
    if (!pointers.size) {
      origin = { x: event.clientX, y: event.clientY };
      candidate = pick(event)?.name;
      const rect = canvas.getBoundingClientRect();
      flowerUnderPointer = !candidate && scene.hitsFlower(event.clientX - rect.left, event.clientY - rect.top);
      dragged = false;
    } else dragged = true;
    finishMotion();
    scheduleDraw();
    pointers.set(event.pointerId, { x: event.clientX, y: event.clientY });
    field.setPointerCapture(event.pointerId);
    field.classList.add('dragging', 'pointer-focus');
    field.focus({ preventScroll: true });
    hover('');
  });
  field.addEventListener('pointermove', event => {
    if (!pointers.has(event.pointerId)) {
      if (event.pointerType === 'mouse') hover(event.target === canvas ? pick(event)?.name || '' : '');
      return;
    }
    const before = gesture();
    pointers.set(event.pointerId, { x: event.clientX, y: event.clientY });
    const after = gesture();
    if (Math.hypot(event.clientX - origin.x, event.clientY - origin.y) > 5) dragged = true;
    if (!dragged) return;
    const factor = before.distance && after.distance ? after.distance / before.distance : 1;
    move(transformMapView(view, factor, before.center, after.center, overview.scale), true);
  });
  for (const type of ['pointerup', 'pointercancel', 'lostpointercapture']) field.addEventListener(type, event => {
    if (!pointers.delete(event.pointerId) || pointers.size) return;
    field.classList.remove('dragging');
    if (dragged) saveView();
    if (type !== 'pointerup' || dragged || candidate || flowerUnderPointer) {
      blankTap = undefined;
      if (type === 'pointerup' && !dragged && candidate) readPoint(candidate);
      return;
    }
    if (readerName) dismissReader(false);
    else if (selected) {
      selected = '';
      scheduleDraw();
    }
    if (blankTap && event.timeStamp - blankTap.time <= 300 &&
        Math.hypot(event.clientX - blankTap.x, event.clientY - blankTap.y) <= 24) {
      blankTap = undefined;
      resetView(true);
    } else {
      blankTap = { x: event.clientX, y: event.clientY, time: event.timeStamp };
    }
  });
  field.addEventListener('pointerleave', () => hover(''));
  field.addEventListener('wheel', event => {
    if (!view || !data?.bounds || event.target !== canvas) return;
    event.preventDefault();
    blankTap = undefined;
    finishMotion();
    hover('');
    const amount = event.deltaY * (event.deltaMode === 1 ? 16 : event.deltaMode === 2 ? field.clientHeight : 1);
    move(transformMapView(view, Math.exp(Math.max(-1, Math.min(1, -amount * .002))), local(event.clientX, event.clientY),
      undefined, overview.scale), true);
  }, { passive: false });

  root.addEventListener('keydown', event => {
    if (event.key === 'Escape' && readerName) {
      event.preventDefault(); dismissReader(); return;
    }
    if (event.key === 'Escape' && root.classList.contains('map-fullscreen')) {
      event.preventDefault(); fullscreen.click(); return;
    }
    if (event.altKey || event.metaKey || event.ctrlKey ||
        (event.target !== field && !event.target.classList.contains('bough-point'))) return;
    field.classList.remove('pointer-focus');
    const key = event.key;
    if (key.toLowerCase() === 'r') { event.preventDefault(); load(); return; }
    if (!view) return;
    if (key === 'Escape') { event.preventDefault(); (reset.hidden ? (replay.disabled ? fullscreen : replay) : reset).focus(); }
    else if (key === 'Tab') {
      const entries = visible();
      if (!entries.length) return;
      event.preventDefault();
      const index = entries.findIndex(point => point.name === event.target.dataset.note);
      const offset = index < 0 && event.shiftKey ? entries.length - 1 : (index + (event.shiftKey ? -1 : 1) + entries.length) % entries.length;
      const target = entries[offset];
      selected = target.name;
      semanticButtons.get(target.name)?.focus({ preventScroll: true });
      const spot = scene.position(target, view);
      if (spot.x < 10 || spot.x > field.clientWidth - 10 || spot.y < 10 || spot.y > field.clientHeight - 10) {
        move({ ...view, x: target.x, y: target.y });
      } else scheduleDraw();
    } else if (key === 'Enter' && event.target === field && selected && visible().some(point => point.name === selected)) {
      event.preventDefault(); readPoint(selected);
    } else if (key === 'Home') { event.preventDefault(); resetView(); }
    else if (['+', '=', '-', '_'].includes(key)) {
      event.preventDefault(); finishMotion();
      move(transformMapView(view, ['+', '='].includes(key) ? 1.25 : .8, { x: 0, y: 0 }, undefined, overview.scale));
    } else if (['ArrowLeft', 'ArrowRight', 'ArrowUp', 'ArrowDown'].includes(key)) {
      event.preventDefault(); finishMotion();
      const step = (event.shiftKey ? 100 : 40) / view.scale;
      move({ ...view, x: view.x + (key === 'ArrowLeft' ? -step : key === 'ArrowRight' ? step : 0) / view.squeeze,
        y: view.y + (key === 'ArrowUp' ? -step : key === 'ArrowDown' ? step : 0) });
    }
  });
  const resize = new ResizeObserver(() => {
    const before = overview, next = fit();
    overview = next;
    if (view && before) {
      view = atOverview(view, before) ? next :
        { ...view, scale: next.scale * view.scale / before.scale, squeeze: next.squeeze };
      if (resetting) {
        resetView(true);
        return;
      }
      if (framedEcho && motionFrame == null) view = echoCamera(points.get(framedEcho));
      saveView();
    }
    scheduleDraw();
  });
  const readerResize = new ResizeObserver(() => {
    if (framedEcho && motionFrame == null) move(echoCamera(points.get(framedEcho)));
    else if (!framedEcho && motionFrame == null) keepFlowerVisible();
  });
  matchMedia('(prefers-color-scheme: dark)').addEventListener('change', scheduleDraw, { signal });
  window.addEventListener('online', () => { if (refreshOnReconnect) load(); }, { signal });
  const theme = new MutationObserver(scheduleDraw);
  return {
    async mount(parent) {
      openedAt = performance.now();
      parent.append(root);
      resize.observe(field);
      readerResize.observe(reader);
      theme.observe(document.documentElement, { attributes: true });
      if (initialData) apply(initialData, true);
      await load({ background: !!initialData });
    },
    updateNote,
    destroy() {
      lifecycle.abort();
      requestController?.abort();
      clearTimeout(hoverTimer);
      clearTimeout(viewSaveTimer);
      cancelAnimationFrame(displayFrame);
      finishMotion();
      resize.disconnect();
      readerResize.disconnect();
      theme.disconnect();
      if (document.fullscreenElement === root) document.exitFullscreen().catch(() => {});
      scene.destroy();
      root.remove();
    },
  };
}
