import { button, el } from './dom.js';
import { l, setAttr } from './i18n.js';
import { showGallery } from './gallery.js';
import { attachmentURL, rasterImage } from './routes.js';

export function createComposerAttachments(box, model, changed, workspace) {
  const urls = new Map();
  let gallery, rendered = [], disabled;
  function reset() {
    gallery?.close();
    for (const url of urls.values()) URL.revokeObjectURL(url);
    urls.clear();
    rendered = [];
    box.replaceChildren();
  }
  function update(locked = false, note, removed) {
    const entries = (note?.attachments || []).map(item => ({
      id: item.name, name: item.filename,
      url: rasterImage(item.type) ? attachmentURL(note, item) : '', removed: removed.has(item.name),
      toggle: () => { if (!removed.delete(item.name)) removed.add(item.name); },
    }));
    for (const [file, url] of urls) if (!model.attachments.includes(file)) {
      URL.revokeObjectURL(url);
      urls.delete(file);
    }
    for (const [index, file] of model.attachments.entries()) {
      if (rasterImage(file.type) && !urls.has(file)) urls.set(file, URL.createObjectURL(file));
      entries.push({ id: file, name: file.name, url: urls.get(file) || '', removed: false,
        toggle: () => model.attachments.splice(index, 1) });
    }
    const sameEntries = entries.length === rendered.length && entries.every((item, index) => {
      const prior = rendered[index];
      return item.id === prior.id && item.url === prior.url && item.removed === prior.removed &&
        item.name === prior.name;
    });
    if (sameEntries) {
      if (locked !== disabled) {
        for (const action of box.querySelectorAll('[data-attachment-action]')) action.disabled = locked;
        disabled = locked;
      }
      return;
    }
    gallery?.close();
    rendered = entries;
    disabled = locked;
    const strip = el('div', 'composer-image-strip');
    const images = entries.filter(item => item.url);
    const scrollLeft = box.firstElementChild?.scrollLeft || 0;
    box.replaceChildren();
    if (images.length) box.append(strip);
    for (const item of entries) {
      const restore = item.removed;
      const name = item.name || l("附件");
      const glyph = restore ? '↶' : '×';
      const action = button(item.url ? '' : glyph, item.url ? 'composer-image-action' : 'dlink', () => {
        item.toggle();
        changed();
        if (typeof item.id === 'string') {
          [...box.querySelectorAll('button[data-attachment]')].find(control => control.dataset.attachment === item.id)?.focus();
        }
      });
      if (item.url) action.append(el('span', '', glyph));
      action.dataset.attachmentAction = '';
      if (typeof item.id === 'string') action.dataset.attachment = item.id;
      action.disabled = locked;
      setAttr(action, 'aria-label', restore ? l("恢复附件 {0}", { 0: name }) : l("移除附件 {0}", { 0: name }));
      if (item.url) {
        const tile = el('div', 'composer-image-tile');
        const preview = button('', 'composer-image-preview', () => {
          gallery = showGallery(workspace, images, images.indexOf(item), () => { gallery = null; });
        });
        const image = el('img');
        image.loading = 'lazy';
        image.decoding = 'async';
        image.src = item.url;
        image.alt = '';
        preview.setAttribute('aria-haspopup', 'dialog');
        setAttr(preview, 'aria-label', name);
        setAttr(preview, 'title', name);
        preview.append(image);
        tile.toggleAttribute('data-removed', restore);
        tile.append(preview, action);
        strip.append(tile);
      } else {
        const filename = el('span', '', name);
        if (restore) filename.classList.add('attachment-removed');
        const row = el('span', 'attachment');
        row.append(filename, action);
        box.append(row);
      }
    }
    strip.scrollLeft = scrollLeft;
  }
  return { update, reset };
}
