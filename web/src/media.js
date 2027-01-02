const dimensions = new Map();
const maxDimensions = 256;
let generation = 0;
let eagerRemaining = 0;
let sizeListener = null;
let imageCache = null;

export function bindImageCache(cache) {
  imageCache = cache;
}

export function getImageCache() {
  return imageCache;
}

function rememberSize(key, width, height) {
  if (!key || !Number.isFinite(width) || !Number.isFinite(height) || width <= 0 || height <= 0) return false;
  const previous = dimensions.get(key);
  const changed = !previous || previous.width !== width || previous.height !== height;
  dimensions.delete(key);
  dimensions.set(key, { width, height });
  if (dimensions.size > maxDimensions) dimensions.delete(dimensions.keys().next().value);
  return changed;
}

export function onImageSize(listener) {
  sizeListener = listener;
}

export function hydrateImageSizes(saved) {
  if (!saved || typeof saved !== 'object') return;
  for (const [key, entry] of Object.entries(saved)) {
    if (dimensions.has(key) || !Array.isArray(entry) || entry.length !== 2) continue;
    rememberSize(key, Number(entry[0]), Number(entry[1]));
  }
}

export function exportImageSizes() {
  const saved = {};
  for (const [key, { width, height }] of dimensions) saved[key] = [width, height];
  return saved;
}

export function withEagerImages(limit, action) {
  const previous = eagerRemaining;
  eagerRemaining = Math.max(0, limit);
  try { return action(); }
  finally { eagerRemaining = previous; }
}

export function carryImageSize(from, to) {
  const size = dimensions.get(from);
  if (size) rememberSize(to, size.width, size.height);
  dimensions.delete(from);
}

function applyCachedDimensions(image, width, height) {
  if (!(width > 0) || !(height > 0)) return;
  image.width = width;
  image.height = height;
  image.style.setProperty('--image-width', `${width}px`);
  image.style.setProperty('--image-ratio', width / height);
}

export function prepareImage(image, key, attachmentName = '', { pendingSrc = false } = {}) {
  if (eagerRemaining > 0) {
    eagerRemaining--;
    image.fetchPriority = 'high';
  } else {
    image.loading = 'lazy';
  }
  image.decoding = 'async';
  const sizeKey = attachmentName || key;
  const cached = dimensions.get(sizeKey) || (key !== sizeKey ? dimensions.get(key) : null) ||
    (attachmentName ? (() => { const s = imageCache?.peekSize(attachmentName); return s ? { width: s[0], height: s[1] } : null; })() : null);
  let loadingTimer = null;
  if (cached) {
    applyCachedDimensions(image, cached.width, cached.height);
    if (!image.complete || pendingSrc) {
      // Delay subtle loading background so disk/memory cached images painting in <120ms never flash grey.
      loadingTimer = setTimeout(() => {
        loadingTimer = null;
        if (image.isConnected && (!image.complete || !image.getAttribute('src'))) image.dataset.imageLoading = '1';
      }, 120);
    }
  }
  const clearLoading = () => {
    if (loadingTimer !== null) { clearTimeout(loadingTimer); loadingTimer = null; }
    delete image.dataset.imageLoading;
  };
  const expected = generation;
  image.addEventListener('load', () => {
    clearLoading();
    if (expected !== generation || !image.naturalWidth || !image.naturalHeight) return;
    if (attachmentName) imageCache?.rememberSize(attachmentName, image.naturalWidth, image.naturalHeight);
    if (rememberSize(sizeKey, image.naturalWidth, image.naturalHeight)) sizeListener?.();
  }, { once: true });
  image.addEventListener('error', () => {
    clearLoading();
  }, { once: true });
}

export function attachCachedImage(image, attachmentName, remoteURL, onError, sizeKey = remoteURL) {
  if (image.dataset) image.dataset.sourceUrl = remoteURL;
  else image.setAttribute?.('data-source-url', remoteURL);
  if (!imageCache?.active || !attachmentName) {
    image.src = remoteURL;
    prepareImage(image, sizeKey, attachmentName);
    if (onError) image.addEventListener('error', onError, { once: true });
    return;
  }
  const handleError = () => {
    imageCache?.evict(attachmentName);
    onError?.();
  };
  const peeked = imageCache.peekURL(attachmentName);
  if (peeked) {
    image.src = peeked;
    prepareImage(image, sizeKey, attachmentName);
    image.addEventListener('error', handleError, { once: true });
    return;
  }
  prepareImage(image, sizeKey, attachmentName, { pendingSrc: true });
  const expected = generation;
  imageCache.load(attachmentName, remoteURL).then(result => {
    if (!result || expected !== generation || !image.isConnected) return;
    if (result.width > 0 && result.height > 0) applyCachedDimensions(image, result.width, result.height);
    image.addEventListener('error', handleError, { once: true });
    image.src = result.src;
  }).catch(() => {
    if (expected !== generation || !image.isConnected) return;
    onError?.();
  });
}

export function clearMedia() { generation++; dimensions.clear(); }
