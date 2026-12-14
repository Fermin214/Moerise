import assert from 'node:assert/strict';
import { test } from 'node:test';
import { clearMedia, exportImageSizes, hydrateImageSizes, onImageSize, prepareImage, withEagerImages } from '../src/media.js';

function fakeImage() {
  const listeners = new Map();
  const styles = new Map();
  return {
    loading: '',
    decoding: '',
    fetchPriority: '',
    width: 0,
    height: 0,
    naturalWidth: 0,
    naturalHeight: 0,
    complete: false,
    dataset: {},
    style: {
      setProperty: (k, v) => styles.set(k, v),
      getPropertyValue: k => styles.get(k) || '',
    },
    addEventListener(type, fn) {
      listeners.set(type, fn);
    },
    emit(type) {
      listeners.get(type)?.();
    },
  };
}

test('image sizes hydrate before cold-start render, reserve dimensions, and prioritize first two images', () => {
  clearMedia();
  let notifications = 0;
  onImageSize(() => { notifications++; });
  hydrateImageSizes({
    'h1:/img/1': [1200, 800],
    'bad:/img/x': [-10, 0],
  });

  const first = fakeImage();
  const second = fakeImage();
  const third = fakeImage();
  withEagerImages(2, () => {
    prepareImage(first, 'h1:/img/1');
    prepareImage(second, 'h1:/img/2');
    prepareImage(third, 'h1:/img/3');
  });

  assert.equal(first.fetchPriority, 'high');
  assert.equal(first.loading, '');
  assert.equal(first.width, 1200);
  assert.equal(first.height, 800);
  assert.equal(first.style.getPropertyValue('--image-width'), '1200px');
  assert.equal(first.style.getPropertyValue('--image-ratio'), 1.5);
  assert.equal(first.dataset.imageLoading, '1');

  assert.equal(second.fetchPriority, 'high');
  assert.equal(second.loading, '');
  assert.equal(second.dataset.imageLoading, undefined);

  assert.equal(third.fetchPriority, '');
  assert.equal(third.loading, 'lazy');

  first.naturalWidth = 1200;
  first.naturalHeight = 800;
  first.emit('load');
  assert.equal(first.dataset.imageLoading, undefined);
  assert.equal(notifications, 0);

  second.naturalWidth = 640;
  second.naturalHeight = 480;
  second.emit('load');
  assert.equal(notifications, 1);
  assert.deepEqual(exportImageSizes(), {
    'h1:/img/1': [1200, 800],
    'h1:/img/2': [640, 480],
  });

  clearMedia();
  onImageSize(null);
  assert.deepEqual(exportImageSizes(), {});
});
