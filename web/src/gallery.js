import { button, el } from './dom.js';
import { l, setAttr } from './i18n.js';
import { createModal } from './modal.js';
import { getImageCache } from './media.js';

let activeGallery;

export function closeGallery() { activeGallery?.close(); }

export function showGallery(parent, images, initialIndex, onClose) {
  closeGallery();
  let turnSeq = 0;
  const modal = createModal({ parent, className: 'leave-dialog image-gallery',
    label: images[initialIndex].name || l("附件"), onClose() {
      turnSeq++;
      activeGallery = null;
      onClose?.();
    } });
  const image = el('img');
  const failure = el('p', 'gallery-error sub', l("图片暂时无法加载"));
  failure.setAttribute('role', 'status');
  image.addEventListener('error', () => {
    const current = images[index];
    if (current?.attachmentName && image.src.startsWith('blob:')) {
      getImageCache()?.evict(current.attachmentName);
    }
    image.hidden = true; failure.hidden = false;
  });
  const bar = el('div', 'bar');
  const actions = el('div', 'gallery-actions');
  const save = el('a', 'ghost', l("保存原图"));
  const navigation = el('div', 'gallery-navigation');
  const count = el('span', 'gallery-count');
  count.setAttribute('aria-live', 'polite');
  let index = initialIndex;
  function turn(delta) {
    index = (index + delta + images.length) % images.length;
    const seq = ++turnSeq;
    const item = images[index], name = item.name || l("附件");
    failure.hidden = true;
    const cache = getImageCache();
    const peeked = item.attachmentName ? cache?.peekURL(item.attachmentName) : null;
    if (peeked) {
      image.src = peeked;
      image.hidden = false;
      save.href = peeked;
    } else if (cache?.active && item.attachmentName) {
      image.removeAttribute('src');
      image.hidden = false;
      save.href = item.url;
      cache.load(item.attachmentName, item.url).then(res => {
        if (seq !== turnSeq || !res) return;
        image.src = res.src;
        save.href = res.src;
      }).catch(() => {
        if (seq !== turnSeq) return;
        image.hidden = true; failure.hidden = false;
      });
    } else {
      image.src = item.url;
      image.hidden = false;
      save.href = item.url;
    }
    save.download = item.name || 'image';
    setAttr(image, 'alt', name);
    setAttr(modal.dialog, 'aria-label', name);
    count.textContent = `${index + 1} / ${images.length}`;
  }
  navigation.append(count);
  if (images.length > 1) {
    const previous = button('‹', 'ghost', () => turn(-1));
    const next = button('›', 'ghost', () => turn(1));
    setAttr(previous, 'aria-label', l("上一张图片"));
    setAttr(next, 'aria-label', l("下一张图片"));
    navigation.prepend(previous);
    navigation.append(next);
  }
  modal.dialog.addEventListener('keydown', event => {
    if (event.key === 'Escape') {
      event.preventDefault();
      event.stopPropagation();
      modal.close();
    } else if (images.length > 1 && (event.key === 'ArrowLeft' || event.key === 'ArrowRight')) {
      event.preventDefault();
      turn(event.key === 'ArrowLeft' ? -1 : 1);
    }
  });
  const close = button(l("关闭"), 'ghost', () => modal.close());
  close.autofocus = true;
  modal.dialog.addEventListener('click', event => {
    if (event.target !== modal.dialog) return;
    const { left, right, top, bottom } = modal.dialog.getBoundingClientRect();
    if (event.clientX < left || event.clientX > right || event.clientY < top || event.clientY > bottom) modal.close();
  });
  actions.append(save, close);
  bar.append(navigation, actions);
  modal.dialog.append(image, failure, bar);
  turn(0);
  modal.show();
  activeGallery = modal;
  return modal;
}
