import { THEMES, buildAssets, drawBrushInkBranch } from './bough-ink.js';

const clamp = (value, low, high) => Math.min(high, Math.max(low, value));
const growthAt = (value, start, end) => clamp((value - start) / Math.max(.001, end - start), 0, 1);

export function fitBounds(bounds, width, height) {
  const squeeze = width < 600 && height > width ? .72 : 1;
  if (!bounds) return { x: 0, y: 0, scale: 1, squeeze };
  const side = clamp(width * .055, 20, 82), vertical = clamp(height * .075, 42, 85);
  return {
    x: (bounds.min_x + bounds.max_x) / 2,
    y: (bounds.min_y + bounds.max_y) / 2,
    scale: Math.max(.01, Math.min((width - side * 2) / ((bounds.max_x - bounds.min_x) * squeeze),
      (height - vertical * 2) / (bounds.max_y - bounds.min_y))),
    squeeze,
  };
}

export function transformMapView(view, factor, before, after = before, fitScale = 1) {
  const scale = clamp(view.scale * factor, fitScale * .55, fitScale * 8);
  return {
    ...view,
    x: view.x + (before.x / view.scale - after.x / scale) / view.squeeze,
    y: view.y + before.y / view.scale - after.y / scale,
    scale,
  };
}

export function lodBucket(scale, fitScale) {
  const relative = scale / fitScale;
  return relative >= 1.65 ? 2 : relative >= 1.25 ? 1 : 0;
}

function yearAlpha(year, latest, focusYear, seed) {
  if (focusYear !== 'all') return year === focusYear ? 1 : .18;
  const tones = [1, .86, .76, .68, .62];
  const variation = .88 + ((seed % 103) / 102) * .14;
  return clamp(tones[clamp(latest - year, 0, 4)] * variation, .56, 1);
}

export function pointAppearance(point, latest, focusYear, activeGroup, bucket) {
  const focused = point.year === focusYear;
  if (!focused && point.lod > bucket) return null;
  const blossom = point.kind === 'blossom' && (focusYear === 'all' || focused);
  let alpha = yearAlpha(point.year, latest, focusYear, point.sprite);
  if (blossom && focusYear === 'all') alpha = Math.max(.90, alpha);
  if (activeGroup && point.group_id !== activeGroup) alpha *= .16;
  return { alpha, kind: blossom ? 'blossom' : point.kind === 'bud' ? 'bud' : 'red_bud' };
}

export function visiblePoints(data, view, focusYear, activeGroup, growth = 1) {
  const bucket = lodBucket(view.scale, view.fitScale);
  const latest = data.years.at(-1);
  return data.points.filter(point => growth >= point.birth &&
    (pointAppearance(point, latest, focusYear, activeGroup, bucket)?.alpha ?? 0) >= .25);
}

function drawPaper(context, pattern, color, width, height) {
  context.fillStyle = pattern;
  context.fillRect(0, 0, width, height);
  const edge = 16;
  for (const [x, y, dx, dy] of [[0, 0, edge, 0], [width, 0, -edge, 0], [0, 0, 0, edge], [0, height, 0, -edge]]) {
    const fade = context.createLinearGradient(x, y, x + dx, y + dy);
    fade.addColorStop(1 / edge, color);
    fade.addColorStop(1, `${color}00`);
    context.fillStyle = fade;
    context.fillRect(Math.min(x, x + dx), Math.min(y, y + dy), Math.abs(dx) || width, Math.abs(dy) || height);
  }
}

function flowerSize(point, kind) {
  return (kind === 'red_bud' ? Math.min(point.size, 10.6) : point.size) * 2.30;
}

function flowerDiameter(point, kind, growth) {
  const bloom = growth === 1 ? 1 : 1 - (1 - growthAt(growth, point.birth, point.birth + .055)) ** 3;
  return flowerSize(point, kind) * bloom;
}

export function flowerRadius(point, kind, growth, selected) {
  return flowerDiameter(point, kind, growth) * (kind === 'blossom' ? .38 : .30) * (selected ? 1.25 : 1);
}

export function flowerCenter(point, kind, growth) {
  const offset = kind === 'blossom' ? 0 : flowerDiameter(point, kind, growth) * .08;
  return { x: point.x + Math.cos(point.out_angle) * offset, y: point.y + Math.sin(point.out_angle) * offset };
}

export const echoBend = dx => Math.min(65, Math.abs(dx) * .22);

function drawFlower(context, assets, point, kind, growth, alpha, selected = false) {
  const blossom = kind === 'blossom';
  const sprites = blossom ? assets.blossoms : kind === 'red_bud' ? assets.redBuds : selected ? assets.brightBuds : assets.buds;
  const diameter = flowerDiameter(point, kind, growth);
  const center = blossom ? 0 : diameter * .08;
  const radius = diameter * (selected ? .625 : .5);
  context.save();
  context.globalAlpha = alpha;
  context.translate(point.x, point.y);
  context.rotate(blossom ? point.rotation : point.out_angle);
  context.drawImage(sprites[point.sprite % sprites.length], center - radius, -radius, radius * 2, radius * 2);
  context.restore();
}

function inkTree(context, data, assets, palette, focusYear, activeGroup, bucket, growth) {
  const latest = data.years.at(-1);
  const branches = data.branches.map(branch => {
    const tone = branch.skeleton ? 1 : yearAlpha(branch.year, latest, focusYear, branch.seed);
    const alpha = activeGroup && ![activeGroup, 'trunk'].includes(branch.group_id) ? tone * .22 : tone;
    return { branch, alpha };
  }).sort((first, second) => first.alpha - second.alpha || first.branch.depth - second.branch.depth);
  for (const { branch, alpha } of branches) {
    drawBrushInkBranch(context, branch, growthAt(growth, branch.birth_start, branch.birth_end), palette, assets, alpha);
  }
  for (const moss of data.moss) {
    if (growth < moss.birth) continue;
    context.save();
    context.translate(moss.x, moss.y);
    context.rotate(moss.rot);
    context.fillStyle = `rgba(${palette.mossDot.join(',')},0.62)`;
    context.beginPath();
    context.ellipse(0, 0, moss.rx, moss.ry, 0, 0, 2 * Math.PI);
    context.fill();
    context.restore();
  }
  for (const pass of [false, true]) {
    for (const point of data.points) {
      if (growth < point.birth) continue;
      const ink = pointAppearance(point, latest, focusYear, activeGroup, bucket);
      if (!ink || (ink.kind === 'blossom') !== pass) continue;
      drawFlower(context, assets, point, ink.kind, growth, ink.alpha);
    }
  }
}

export function createBoughScene(canvas) {
  const context = canvas.getContext('2d', { alpha: false });
  const inkLayer = document.createElement('canvas');
  const ink = inkLayer.getContext('2d');
  let cacheKey = '', painted;
  let pixelRatio = 1, width = 0, height = 0;
  const position = (point, view) => ({
    x: width / 2 + (point.x - view.x) * view.scale * view.squeeze,
    y: height / 2 + (point.y - view.y) * view.scale,
  });

  function draw(data, view, focusYear, activeGroup, growth, selected, hovered, readerName, visible) {
    painted = undefined;
    width = canvas.clientWidth;
    height = canvas.clientHeight;
    if (!width || !height) return;
    pixelRatio = Math.min(2, window.devicePixelRatio || 1);
    const w = Math.round(width * pixelRatio), h = Math.round(height * pixelRatio);
    if (canvas.width !== w || canvas.height !== h) {
      canvas.width = w;
      canvas.height = h;
    }
    const theme = getComputedStyle(canvas).colorScheme === 'dark' ? 'dark' : 'light';
    const palette = THEMES[theme], assets = buildAssets(theme, context);
    context.setTransform(pixelRatio, 0, 0, pixelRatio, 0, 0);
    drawPaper(context, assets.paperPattern, palette.bg, width, height);
    if (!data?.bounds || !view) return;
    const bucket = lodBucket(view.scale, view.fitScale);
    painted = { data, view, focusYear, activeGroup, growth, selected, visible, bucket };
    const { min_x: left, min_y: top, max_x: right, max_y: bottom } = data.bounds;
    const worldWidth = right - left, worldHeight = bottom - top;
    const key = [data.layout_version, theme, focusYear, activeGroup, bucket, width, height, pixelRatio, growth].join('|');
    if (cacheKey !== key) {
      const resolution = Math.min(pixelRatio * view.fitScale * [1.35, 1.8, 2.4][bucket],
        Math.sqrt(5_000_000 / (worldWidth * worldHeight)));
      inkLayer.width = Math.max(1, Math.floor(worldWidth * resolution));
      inkLayer.height = Math.max(1, Math.floor(worldHeight * resolution));
      const sx = inkLayer.width / worldWidth, sy = inkLayer.height / worldHeight;
      ink.setTransform(sx, 0, 0, sy, -left * sx, -top * sy);
      inkTree(ink, data, assets, palette, focusYear, activeGroup, bucket, growth);
      ink.setTransform(1, 0, 0, 1, 0, 0);
      ink.globalCompositeOperation = 'destination-out';
      ink.fillStyle = assets.paperToothPattern;
      ink.fillRect(0, 0, inkLayer.width, inkLayer.height);
      ink.globalCompositeOperation = 'source-over';
      cacheKey = key;
    }
    const origin = position({ x: left, y: top }, view);
    const chosen = visible.find(point => point.name === selected);
    const highlighted = visible.find(point => point.name === hovered);
    const kind = point => pointAppearance(point, data.years.at(-1), focusYear, activeGroup, bucket).kind;
    const inWorld = paint => {
      context.save();
      context.translate(width / 2, height / 2);
      context.scale(view.scale * view.squeeze, view.scale);
      context.translate(-view.x, -view.y);
      paint();
      context.restore();
    };
    if (chosen || highlighted) inWorld(() => {
      for (const point of new Set([chosen, highlighted])) {
        if (!point) continue;
        const appearance = kind(point), size = flowerSize(point, appearance);
        const { x, y } = flowerCenter(point, appearance, growth);
        const radius = Math.max(9 / view.scale, size * .52);
        const opacity = point === chosen ? 1 : .5;
        const wash = context.createRadialGradient(x, y, 0, x, y, radius);
        wash.addColorStop(0, `rgba(${palette.bloomWash},${palette.bloomWashAlpha * opacity})`);
        wash.addColorStop(.55, `rgba(${palette.bloomWash},${.08 * opacity})`);
        wash.addColorStop(1, `rgba(${palette.bloomWash},0)`);
        context.fillStyle = wash;
        context.fillRect(x - radius, y - radius, radius * 2, radius * 2);
      }
    });
    if (theme === 'light') context.globalCompositeOperation = 'multiply';
    context.drawImage(inkLayer, origin.x, origin.y, worldWidth * view.scale * view.squeeze, worldHeight * view.scale);
    context.globalCompositeOperation = 'source-over';
    if (chosen && chosen.name === readerName) {
      const start = position(chosen, view);
      for (const link of data.links) {
        const target = link.source === selected ? link.target : link.target === selected ? link.source : '';
        const point = target && visible.find(item => item.name === target);
        if (!point) continue;
        const end = position(point, view);
        context.strokeStyle = palette.echoLine;
        context.lineWidth = .7 + link.weight * .4;
        context.beginPath();
        context.moveTo(start.x, start.y);
        context.quadraticCurveTo((start.x + end.x) / 2, (start.y + end.y) / 2 - echoBend(start.x - end.x), end.x, end.y);
        context.stroke();
      }
    }
    if (chosen) inWorld(() => drawFlower(context, assets, chosen, kind(chosen), growth, 1, true));
  }

  function pick(x, y) {
    if (!painted) return;
    const { view, visible, growth } = painted;
    let best, distance = Infinity;
    for (const point of visible) {
      if (growth < 1 && growth <= point.birth) continue;
      const projected = position(point, view);
      const delta = Math.hypot(projected.x - x, projected.y - y);
      if (delta < distance && delta <= Math.max(9, Math.min(22, point.size * view.scale * .8))) {
        best = point;
        distance = delta;
      }
    }
    return best;
  }

  function hitsFlower(x, y) {
    if (!painted) return false;
    const { data, view, focusYear, activeGroup, growth, selected, bucket } = painted;
    const latest = data.years.at(-1);
    const worldX = view.x + (x - width / 2) / (view.scale * view.squeeze);
    const worldY = view.y + (y - height / 2) / view.scale;
    return data.points.some(point => {
      if (growth < point.birth) return false;
      const appearance = pointAppearance(point, latest, focusYear, activeGroup, bucket);
      if (!appearance) return false;
      const center = flowerCenter(point, appearance.kind, growth);
      const isSelected = point.name === selected && appearance.alpha >= .25;
      const radius = flowerRadius(point, appearance.kind, growth, isSelected);
      return radius > 0 && Math.hypot(worldX - center.x, worldY - center.y) <= radius;
    });
  }

  return { draw, position, pick, hitsFlower, destroy() { inkLayer.width = inkLayer.height = 0; } };
}
