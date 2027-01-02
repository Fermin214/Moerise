import { l, setAttr, setText } from './i18n.js';
import { el, button, icon } from './dom.js';
import { attachmentURL, rasterImage } from './routes.js';
import { renderMarkdown } from './markdown.js';
import { bindMenu } from './menus.js';
import { prepareImage, attachCachedImage } from './media.js';
import { snackbar } from './snackbar.js';
import { showGallery } from './gallery.js';

function bindImageGallery(link, gallery, item) {
  link.setAttribute('aria-haspopup', 'dialog');
  link.addEventListener('click', event => {
    if (event.defaultPrevented || event.button !== 0 || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
    event.preventDefault();
    showGallery(document.fullscreenElement || document.body, gallery, gallery.indexOf(item));
  });
}

function renderAttachments(note, body, foldImages = false) {
  const gallery = (note.attachments || []).flatMap(item => {
    const url = attachmentURL(note, item);
    return url && rasterImage(item.type) ? [{ url, name: item.filename, attachmentName: item.name || '' }] : [];
  });
  const byURL = new Map(gallery.map(item => [item.url, item]));
  const referenced = new Set();
  for (const image of body.querySelectorAll('img')) {
    const item = byURL.get(image.dataset.sourceUrl || image.getAttribute('src'));
    if (!item) continue;
    referenced.add(item.url);
    const enclosingLink = image.closest('a[href]');
    if (enclosingLink) {
      bindImageGallery(enclosingLink, gallery, item);
    } else {
      const link = el('a', 'image-link');
      link.href = item.url;
      image.before(link);
      link.append(image);
      bindImageGallery(link, gallery, item);
    }
  }
  for (const link of body.querySelectorAll('a[href]')) {
    const item = byURL.get(link.getAttribute('href'));
    if (item && !link.hasAttribute('aria-haspopup')) bindImageGallery(link, gallery, item);
  }
  const box = el('div', 'attachment-list');
  const links = [];
  for (const item of note.attachments || []) {
    const url = attachmentURL(note, item);
    const inlineURL = referenced.has(url) ? url : null;
    if (inlineURL && !foldImages) continue;
    if (!url) {
      links.push({ link: el('span', 'attachment sub', l("{0}，暂时无法打开", { 0: item.filename || l("附件") })) });
      continue;
    }
    const link = el('a', rasterImage(item.type) ? 'image-link' : 'attachment');
    link.href = url;
    if (rasterImage(item.type)) {
      bindImageGallery(link, gallery, byURL.get(url));
      const image = el('img');
      setAttr(image, 'alt', item.filename || l("图片"));
      attachCachedImage(image, item.name || '', url, () => {
        image.remove(); link.className = 'attachment'; setText(link, l("{0}，打开原图", { 0: item.filename || l("图片") }));
        const grid = link.closest('.attachment-grid');
        if (grid) {
          box.append(link);
          if (!grid.childElementCount) grid.remove();
        }
      });
      link.append(image);
    } else {
      link.download = item.filename || 'attachment';
      setText(link, item.filename || l("下载附件"));
      if (Number.isFinite(item.size)) link.append(el('span', 'sub', item.size < 1024 ? `${item.size} B` : `${Math.ceil(item.size / 1024)} KiB`));
    }
    links.push({ link, inlineURL });
  }
  for (const { name, preview } of note.pendingAttachments || []) {
    if (!preview) links.push({ link: el('span', 'attachment', name) });
    else {
      const tile = el('span', 'image-link');
      const image = el('img');
      image.src = preview;
      image.alt = name;
      prepareImage(image, preview);
      image.addEventListener('error', () => {
        const grid = tile.closest('.attachment-grid');
        tile.remove();
        box.append(el('span', 'attachment', name));
        if (grid && !grid.childElementCount) grid.remove();
      }, { once: true });
      tile.append(image);
      links.push({ link: tile });
    }
  }
  function showClippedImages(clipped = new Set()) {
    const visible = links.filter(({ inlineURL }) => !inlineURL || clipped.has(inlineURL)).map(({ link }) => link);
    const images = visible.filter(link => link.classList.contains('image-link'));
    box.replaceChildren(...visible);
    if (images.length > 1) {
      const grid = el('div', `attachment-grid${images.length === 2 ? ' two' : ''}`);
      grid.append(...images);
      box.prepend(grid);
    }
  }
  showClippedImages();
  return { box, showClippedImages };
}

function noteBody(note, onTag, renderedTags, onToggleTask) {
  const content = el('div', 'note-content');
  content.dataset.userContent = '';
  content.append(renderMarkdown(note.content, note, { onTag, renderedTags, onToggleTask }));
  return content;
}

function appendTags(container, tags, renderedTags, onTag) {
  for (const tag of new Set(tags || [])) {
    if (!renderedTags.has(tag)) container.append(onTag ? button(`#${tag}`, 'tag', () => onTag(tag)) : el('span', 'tag', `#${tag}`));
  }
}

function legacyCopy(content) {
  const previousFocus = document.activeElement;
  const field = document.createElement('textarea');
  field.value = content;
  field.readOnly = true;
  field.className = 'clipboard-field';
  const writeOriginal = event => {
    if (!event.clipboardData) return;
    event.clipboardData.setData('text/plain', content);
    event.preventDefault();
  };
  field.addEventListener('copy', writeOriginal);
  document.body.append(field);
  field.select();
  try { return document.execCommand('copy'); }
  finally { field.remove(); previousFocus?.focus({ preventScroll: true }); }
}

export function copyAction(content) {
  return async () => {
    let copied = false;
    try {
      await navigator.clipboard.writeText(content);
      copied = true;
    } catch {
      try { copied = legacyCopy(content); } catch { copied = false; }
    }
    snackbar(copied ? l("已复制") : l("复制失败"));
  };
}

const foldReaders = new WeakMap();
const bodyObserver = new ResizeObserver(entries => {
  for (const { target, borderBoxSize } of entries) {
    if (target.isConnected) foldReaders.get(target)?.(borderBoxSize?.[0]?.blockSize ?? target.offsetHeight);
  }
});

export function observeFoldedBodies(...lists) {
  bodyObserver.disconnect();
  for (const list of lists) {
    if (!list) continue;
    for (const body of list.querySelectorAll('.note-fold-content')) bodyObserver.observe(body);
  }
}

function foldBody(card, body, expandedNotes, showClippedImages) {
  const preview = el('div', 'note-fold-body');
  const caption = el('span');
  const toggle = button('', 'ghost note-fold-toggle', () => {
    const expanded = expandedNotes.has(card.dataset.name);
    const header = document.querySelector('.mobile-header');
    const readableTop = () => Math.max(0, header?.getBoundingClientRect().bottom || 0);
    const above = expanded && card.getBoundingClientRect().top < readableTop();
    if (expanded) expandedNotes.delete(card.dataset.name);
    else expandedNotes.add(card.dataset.name);
    update();
    if (above && card.getBoundingClientRect().top < readableTop()) {
      const top = window.scrollY + card.getBoundingClientRect().top - readableTop();
      window.scrollTo({ top, behavior: 'instant' });
    }
  });
  toggle.append(caption);
  const content = body.querySelector('.note-content');
  const images = [...content.querySelectorAll('img')];
  let long = false, cut = 0, clipped = new Set();
  function update() {
    const expanded = expandedNotes.has(card.dataset.name);
    const collapsed = long && !expanded;
    preview.classList.toggle('note-fold-collapsed', collapsed);
    if (images.length) {
      let limit = cut;
      const hidden = new Set();
      if (collapsed) {
        for (const image of images) {
          const top = image.offsetTop;
          if (top + image.offsetHeight <= limit) continue;
          limit = Math.min(limit, top);
          hidden.add(image.dataset.sourceUrl || image.getAttribute('src'));
        }
      }
      preview.style.setProperty('--fold-cut', `${limit}px`);
      if (hidden.size !== clipped.size || [...hidden].some(url => !clipped.has(url))) {
        clipped = hidden;
        showClippedImages(clipped);
      }
    }
    toggle.hidden = !long;
    toggle.setAttribute('aria-expanded', String(expanded));
    setText(caption, expanded ? l("收起") : l("展开"));
  }
  foldReaders.set(body, height => {
    if (!height || card.skipped) return;
    const lineHeight = parseFloat(getComputedStyle(content).lineHeight) || 24;
    cut = 11 * lineHeight;
    const textHeight = height - images.reduce((total, image) => total + image.offsetHeight, 0);
    long = textHeight > 17 * lineHeight;
    update();
  });
  card.addEventListener('contentvisibilityautostatechange', event => {
    if (!event.skipped && card.isConnected) {
      requestAnimationFrame(() => {
        if (card.isConnected && !card.skipped) foldReaders.get(body)?.(body.offsetHeight);
      });
    }
  });
  preview.addEventListener('focusin', event => {
    if (!preview.classList.contains('note-fold-collapsed') ||
        event.target.getBoundingClientRect().bottom <= preview.getBoundingClientRect().bottom) return;
    expandedNotes.add(card.dataset.name);
    update();
  });
  preview.append(body);
  update();
  return [preview, toggle];
}

export function renderNoteCard(note, { detail, formatTime, formatTimelineTime, href, onTag, actions, expandedNotes, onToggleTask }) {
  const card = el('article', `card${detail ? ' note' : ''}`);
  card.dataset.name = note.name;
  card.dataset.sourceHash = note.source_hash;
  const colophon = el('div', detail ? 'hd' : 'note-colophon');
  const time = el('time', '', (detail ? formatTime : formatTimelineTime)(note.create_time));
  const copy = [l("复制"), copyAction(note.content), ''];
  const commands = [...actions];
  const destructive = commands.findIndex(([, , cls]) => cls === 'dg');
  commands.splice(destructive < 0 ? commands.length : destructive, 0, copy);
  if (Number.isFinite(Date.parse(note.create_time))) time.dateTime = note.create_time;
  if (note.saving) {
    colophon.append(time, el('span', 'sub', l("保存中…")));
    card.dataset.saving = '';
  } else if (detail) colophon.append(time);
  else {
    const link = el('a', 'dlink');
    link.href = href; link.dataset.route = ''; link.append(time); colophon.append(link);
    const wrap = el('div', 'mw'), menu = el('div', 'menu'), more = button('', 'btn s more', () => {});
    more.append(icon('M5 12h.01M12 12h.01M19 12h.01', 'i dots'));
    setAttr(more, 'aria-label', l("更多操作"));
    menu.hidden = true;
    for (const command of commands) {
      const [label, action, cls] = command;
      const control = button(label, `mi ${cls}`, action);
      if (command !== copy) control.dataset.noteMutation = '';
      menu.append(control);
    }
    wrap.append(more, menu); colophon.append(wrap);
    bindMenu(more, menu);
  }
  const tags = el('div', 'note-tags');
  const renderedTags = new Set();
  const body = noteBody(note, onTag, renderedTags, onToggleTask);
  appendTags(tags, note.tags, renderedTags, onTag);
  const attachments = renderAttachments(note, body, !!expandedNotes);
  if (detail) card.append(colophon);
  if (expandedNotes) {
    const content = el('div', 'note-fold-content');
    content.append(body);
    card.append(...foldBody(card, content, expandedNotes, attachments.showClippedImages));
  } else card.append(body);
  card.append(attachments.box, tags);
  if (!detail) card.append(colophon);
  if (detail) {
    const bar = el('div', 'note-actions');
    for (const command of commands) {
      const [label, action, cls] = command;
      const control = button(label, `ghost ${cls}`, action);
      if (command !== copy) control.dataset.noteMutation = '';
      bar.append(control);
    }
    card.append(bar);
  }
  return card;
}

export function renderReadingCard(note, { className = 'discovery-note', formatTime, formatDate, openNote, onTag, bottomTags = false, showOpenButton = true }) {
  const card = el('article', className);
  card.dataset.name = note.name;
  const renderedTags = new Set();
  const body = noteBody(note, onTag, renderedTags);
  const tags = el('div', bottomTags ? 'note-tags' : 'discovery-meta');
  appendTags(tags, note.tags, renderedTags, onTag);
  const time = el('time', '', (bottomTags ? formatDate : formatTime)(note.create_time));
  time.dateTime = note.create_time;
  card.append(body, renderAttachments(note, body).box);
  if (bottomTags) {
    const colophon = el('footer', 'reading-colophon');
    colophon.append(tags, time);
    const piece = el('div', 'reading-piece');
    piece.append(...card.childNodes, colophon);
    card.append(piece);
  } else {
    const header = el('div', 'hd');
    if (showOpenButton) {
      const open = button('', 'btn s', () => openNote(note));
      setAttr(open, 'aria-label', l("打开笔记")); setAttr(open, 'title', l("打开笔记"));
      open.append(icon('M9 6h9v9M18 6L7 17'));
      tags.append(open);
    }
    header.append(time, tags); card.prepend(header);
  }
  return card;
}
