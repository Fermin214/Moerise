import assert from 'node:assert/strict';
import { test } from 'node:test';
import { stageMapFallback, validMap } from '../src/map.js';
import { fitBounds, lodBucket, pointAppearance, transformMapView, visiblePoints } from '../src/bough-scene.js';
import { boughFixture } from './bough-fixture.mjs';

test('Bough draws clean and offline snapshots immediately, and delays a stale online snapshot for 180 ms', t => {
  t.mock.timers.enable({ apis: ['setTimeout'] });
  const cached = boughFixture();
  const frames = [];
  const show = map => frames.push(map);
  assert.equal(stageMapFallback(cached, false, true, show).delayed, false);
  assert.equal(stageMapFallback(cached, true, false, show).delayed, false);
  assert.deepEqual(frames.splice(0), [cached, cached]);

  const fresh = { ...cached, layout_version: 'fresh' };
  const fast = stageMapFallback(cached, true, true, show);
  t.mock.timers.tick(179);
  assert.deepEqual(frames, []);
  fast.finish();
  show(fresh);
  t.mock.timers.tick(1);
  assert.deepEqual(frames.splice(0), [fresh]);

  const slow = stageMapFallback(cached, true, true, show);
  t.mock.timers.tick(180);
  slow.finish();
  assert.deepEqual(frames.splice(0), [cached]);

  const failed = stageMapFallback(cached, true, true, show);
  failed.finish(true);
  t.mock.timers.tick(180);
  assert.deepEqual(frames, [cached]);
});

test('Bough validates ready, empty and disabled snapshots and rejects mismatched geometry', () => {
  for (const status of ['ready', 'empty', 'disabled']) assert.ok(validMap(boughFixture(status)), status);
  const data = boughFixture();
  assert.equal(validMap({ ...data, algorithm: 'umap-balanced-v1' }), false);
  assert.equal(validMap({ ...data, points: [...data.points, data.points[0]] }), false);
  assert.equal(validMap({ ...data, points: [{ ...data.points[0], out_angle: Infinity }] }), false);
  assert.equal(validMap({ ...data, bounds: { ...data.bounds, max_y: -999 } }), false);
  assert.equal(validMap({ ...data, links: [{ ...data.links[0], target: 'memos/missing' }] }), false);
});

test('Bough fits portrait and preserves the world point under a pinch', () => {
  const data = boughFixture(), fit = fitBounds(data.bounds, 390, 844), anchor = { x: 120, y: -80 };
  assert.ok(fit.squeeze < 1);
  assert.ok((data.bounds.max_x - data.bounds.min_x) * fit.scale * fit.squeeze < 390);
  assert.ok((data.bounds.max_y - data.bounds.min_y) * fit.scale < 844);
  const next = transformMapView(fit, 1.7, anchor, { x: 125, y: -90 }, fit.scale);
  assert.ok(Math.abs((next.x - fit.x) * fit.squeeze + 125 / next.scale - anchor.x / fit.scale) < 1e-6);
  assert.ok(Math.abs(next.y - fit.y - 90 / next.scale - anchor.y / fit.scale) < 1e-6);
});

test('LOD, year and group share the same visibility policy', () => {
  const data = boughFixture(), visible = (scale, year = 'all', group = '') =>
    visiblePoints(data, { scale, fitScale: 1 }, year, group).map(point => point.name);
  assert.equal(lodBucket(1.25, 1), 1);
  assert.equal(lodBucket(1.65, 1), 2);
  assert.deepEqual(visible(1), ['memos/n0', 'memos/n3']);
  assert.equal(visible(1.65).length, 4);
  assert.deepEqual(visible(1, 2023), ['memos/n0', 'memos/n2']);
  assert.deepEqual(visible(2, 'all', 'season:autumn'), ['memos/n1', 'memos/n3']);
  assert.deepEqual(pointAppearance(data.points[0], 2026, 2026, '', 2), { alpha: .18, kind: 'red_bud' });
  assert.ok(pointAppearance(data.points[0], 2026, 'all', '', 0).alpha >= .90);
});
