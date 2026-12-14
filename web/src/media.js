const dimensions = new Map();
const maxDimensions = 256;
let generation = 0;
let eagerRemaining = 0;
let sizeListener = null;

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

export function prepareImage(image, key) {
  if (eagerRemaining > 0) {
    eagerRemaining--;
    image.fetchPriority = 'high';
  } else {
    image.loading = 'lazy';
  }
  image.decoding = 'async';
  const cached = dimensions.get(key);
  if (cached) {
    image.width = cached.width;
    image.height = cached.height;
    image.style.setProperty('--image-width', `${cached.width}px`);
    image.style.setProperty('--image-ratio', cached.width / cached.height);
    if (!image.complete) image.dataset.imageLoading = '1';
  }
  const expected = generation;
  image.addEventListener('load', () => {
    delete image.dataset.imageLoading;
    if (expected !== generation || !image.naturalWidth || !image.naturalHeight) return;
    if (rememberSize(key, image.naturalWidth, image.naturalHeight)) sizeListener?.();
  }, { once: true });
  image.addEventListener('error', () => {
    delete image.dataset.imageLoading;
  }, { once: true });
}

export function clearMedia() { generation++; dimensions.clear(); }
