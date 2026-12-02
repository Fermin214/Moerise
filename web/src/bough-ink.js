function mulberry32(seed) {
  let a = seed >>> 0;
  return function () {
    a |= 0;
    a = (a + 0x6D2B79F5) | 0;
    let t = Math.imul(a ^ (a >>> 15), 1 | a);
    t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
    return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
  };
}

function hash1(n) {
  const s = Math.sin(n * 127.1 + 311.7) * 43758.5453123;
  return s - Math.floor(s);
}

function noise1D(x) {
  const i = Math.floor(x);
  const f = x - i;
  const u = f * f * (3 - 2 * f);
  return hash1(i) * (1 - u) + hash1(i + 1) * u;
}

function fbm1D(x) {
  return noise1D(x) * 0.62 + noise1D(x * 2.13 + 7.3) * 0.28 + noise1D(x * 4.31 + 19.1) * 0.10;
}

function clamp(v, lo, hi) {
  return v < lo ? lo : v > hi ? hi : v;
}

function lerp(a, b, t) {
  return a + (b - a) * t;
}

function rgba(rgb, a) {
  return `rgba(${rgb[0]}, ${rgb[1]}, ${rgb[2]}, ${a.toFixed(3)})`;
}

export const THEMES = {
  light: {
    bg: '#F6F3EA',
    vignette: 'rgba(198, 185, 160, 0.24)',
    paperSpeck: 'rgba(128, 116, 96, 0.065)',
    paperFiber: 'rgba(116, 105, 86, 0.048)',
    inkWash: [116, 122, 116],
    inkMid: [66, 72, 68],
    inkDeep: [32, 36, 34],
    inkTwig: [74, 80, 76],
    mossDot: [44, 52, 48],
    budWash: [152, 166, 161],
    budMid: [122, 138, 132],
    budRim: [88, 102, 97],
    calyx: [46, 52, 49],
    redBudWash: [232, 148, 124],
    redBudMid: [212, 104, 78],
    redBudRim: [176, 68, 46],
    petalInner: [242, 206, 184],
    petalMid: [216, 98, 70],
    petalRim: [182, 64, 42],
    stamen: '#6E2B1E',
    anther: '#E7C48B',
    label: 'rgba(46, 50, 48, 0.84)',
    labelActive: '#B6402A',
    echoLine: 'rgba(182, 64, 42, 0.48)',
    ring: '#B6402A',
  },
  dark: {
    bg: '#161715',
    vignette: 'rgba(4, 5, 4, 0.45)',
    paperSpeck: 'rgba(232, 224, 208, 0.028)',
    paperFiber: 'rgba(210, 204, 192, 0.024)',
    inkWash: [98, 114, 108],
    inkMid: [148, 166, 159],
    inkDeep: [204, 218, 211],
    inkTwig: [130, 145, 139],
    mossDot: [198, 212, 204],
    budWash: [236, 202, 178],
    budMid: [214, 164, 136],
    budRim: [168, 118, 92],
    calyx: [104, 114, 108],
    redBudWash: [248, 224, 202],
    redBudMid: [230, 178, 144],
    redBudRim: [192, 128, 96],
    petalInner: [255, 248, 234],
    petalMid: [238, 226, 204],
    petalRim: [206, 186, 152],
    stamen: '#B36F4F',
    anther: '#E7B983',
    label: 'rgba(222, 218, 208, 0.86)',
    labelActive: '#EFE3CE',
    echoLine: 'rgba(232, 208, 174, 0.52)',
    ring: '#EFE3CE',
  },
};

const assetCache = {
  theme: null,
  paperPattern: null,
  paperToothPattern: null,
  washDabs: [],
  inkDabs: [],
  deepDabs: [],
  blossoms: [],
  redBuds: [],
  buds: []
};

function traceOrganicBlob(g, cx, cy, rx, ry, lobes, jitter, rand) {
  const pts = [];
  for (let i = 0; i < lobes; i++) {
    const a = (i / lobes) * Math.PI * 2;
    const rScale = 1 + (rand() - 0.5) * jitter;
    pts.push({
      x: cx + Math.cos(a) * rx * rScale,
      y: cy + Math.sin(a) * ry * rScale
    });
  }
  g.beginPath();
  const firstMidX = (pts[pts.length - 1].x + pts[0].x) * 0.5;
  const firstMidY = (pts[pts.length - 1].y + pts[0].y) * 0.5;
  g.moveTo(firstMidX, firstMidY);
  for (let i = 0; i < pts.length; i++) {
    const curr = pts[i];
    const next = pts[(i + 1) % pts.length];
    g.quadraticCurveTo(curr.x, curr.y, (curr.x + next.x) * 0.5, (curr.y + next.y) * 0.5);
  }
  g.closePath();
}

function createInkDabSprite(rgb, baseAlpha, edgeDarken, seed) {
  const size = 64;
  const c = document.createElement('canvas');
  c.width = size;
  c.height = size;
  const g = c.getContext('2d');
  const r = mulberry32(seed);
  const cx = size * 0.5;
  const cy = size * 0.5;

  for (let layer = 0; layer < 5; layer++) {
    const ox = cx + (r() - 0.5) * 7;
    const oy = cy + (r() - 0.5) * 6;
    const rx = (15 + r() * 8) * (1 - layer * 0.06);
    const ry = (11 + r() * 7) * (1 - layer * 0.06);
    traceOrganicBlob(g, ox, oy, rx, ry, 14, 0.34, r);
    g.fillStyle = rgba(rgb, baseAlpha * (0.26 + layer * 0.06));
    g.fill();

    if (edgeDarken && layer < 2) {
      g.strokeStyle = rgba(rgb, baseAlpha * 0.28);
      g.lineWidth = 1.1;
      g.stroke();
    }
  }

  g.globalCompositeOperation = 'destination-out';
  for (let k = 0; k < 28; k++) {
    const px = cx + (r() - 0.5) * 32;
    const py = cy + (r() - 0.5) * 24;
    const pr = 0.6 + r() * 1.9;
    g.fillStyle = `rgba(0,0,0,${(0.18 + r() * 0.36).toFixed(2)})`;
    g.beginPath();
    g.arc(px, py, pr, 0, Math.PI * 2);
    g.fill();
  }
  g.globalCompositeOperation = 'source-over';
  return c;
}

function drawWatercolorPetal(g, rx, ry, innerRgb, midRgb, rimRgb, rand, isLight) {
  g.save();
  for (let layer = 0; layer < 3; layer++) {
    const ox = (rand() - 0.5) * 1.4;
    const oy = (rand() - 0.5) * 1.4;
    const s = 1 - layer * 0.05;
    traceOrganicBlob(g, ox, oy, rx * s, ry * s, 12, 0.14, rand);
    const grad = g.createRadialGradient(-rx * 0.25, 0, rx * 0.08, 0, 0, rx * 1.05);
    grad.addColorStop(0, rgba(innerRgb, isLight ? 0.58 : 0.68));
    grad.addColorStop(0.45, rgba(midRgb, isLight ? 0.52 : 0.60));
    grad.addColorStop(0.88, rgba(midRgb, isLight ? 0.48 : 0.54));
    grad.addColorStop(1, rgba(rimRgb, isLight ? 0.62 : 0.64));
    g.fillStyle = grad;
    g.fill();
  }
  traceOrganicBlob(g, 0, 0, rx * 0.98, ry * 0.98, 12, 0.11, rand);
  g.strokeStyle = rgba(rimRgb, isLight ? 0.28 : 0.30);
  g.lineWidth = 0.9;
  g.stroke();
  g.restore();
}

export function buildAssets(themeKey, mainCtx) {
  if (assetCache.theme === themeKey && assetCache.paperPattern) return assetCache;
  const pal = THEMES[themeKey];
  const isLight = themeKey === 'light';
  const rand = mulberry32(isLight ? 4011 : 7033);

  const pCan = document.createElement('canvas');
  const TS = 320;
  pCan.width = TS;
  pCan.height = TS;
  const pCtx = pCan.getContext('2d');
  pCtx.fillStyle = pal.bg;
  pCtx.fillRect(0, 0, TS, TS);

  for (let i = 0; i < 36; i++) {
    const bx = rand() * TS;
    const by = rand() * TS;
    const r = 22 + rand() * 42;
    const col0 = isLight ? 'rgba(182, 168, 142, 0.026)' : 'rgba(255, 248, 232, 0.012)';
    for (let ox = -TS; ox <= TS; ox += TS) {
      for (let oy = -TS; oy <= TS; oy += TS) {
        const x = bx + ox;
        const y = by + oy;
        if (x + r < 0 || x - r > TS || y + r < 0 || y - r > TS) continue;
        const gr = pCtx.createRadialGradient(x, y, 1, x, y, r);
        gr.addColorStop(0, col0);
        gr.addColorStop(1, 'rgba(0,0,0,0)');
        pCtx.fillStyle = gr;
        pCtx.beginPath();
        pCtx.arc(x, y, r, 0, Math.PI * 2);
        pCtx.fill();
      }
    }
  }

  pCtx.fillStyle = pal.paperSpeck;
  for (let i = 0; i < 920; i++) {
    const x = rand() * TS;
    const y = rand() * TS;
    const sz = 0.5 + rand() * 1.15;
    pCtx.fillRect(x, y, sz, sz);
  }

  pCtx.strokeStyle = pal.paperFiber;
  pCtx.lineWidth = 0.65;
  for (let i = 0; i < 100; i++) {
    const bx = rand() * TS;
    const by = rand() * TS;
    const len = 7 + rand() * 22;
    const ang = rand() * Math.PI * 2;
    const dx = Math.cos(ang) * len;
    const dy = Math.sin(ang) * len;
    const mx = dx * 0.5 + (rand() - 0.5) * 4;
    const my = dy * 0.5 + (rand() - 0.5) * 4;
    for (let ox = -TS; ox <= TS; ox += TS) {
      for (let oy = -TS; oy <= TS; oy += TS) {
        const x = bx + ox;
        const y = by + oy;
        if (x + 26 < 0 || x - 26 > TS || y + 26 < 0 || y - 26 > TS) continue;
        pCtx.beginPath();
        pCtx.moveTo(x, y);
        pCtx.quadraticCurveTo(x + mx, y + my, x + dx, y + dy);
        pCtx.stroke();
      }
    }
  }
  assetCache.paperPattern = mainCtx.createPattern(pCan, 'repeat');

  const tCan = document.createElement('canvas');
  tCan.width = 240;
  tCan.height = 240;
  const tCtx = tCan.getContext('2d');
  const tr = mulberry32(8191);
  for (let i = 0; i < 1600; i++) {
    const x = tr() * 240;
    const y = tr() * 240;
    const a = 0.05 + tr() * 0.14;
    tCtx.fillStyle = `rgba(0,0,0,${a.toFixed(3)})`;
    tCtx.fillRect(x, y, 1 + tr() * 1.6, 0.8 + tr() * 1.3);
  }
  tCtx.strokeStyle = 'rgba(0,0,0,0.12)';
  tCtx.lineWidth = 0.7;
  for (let i = 0; i < 80; i++) {
    const x = tr() * 240;
    const y = tr() * 240;
    const len = 5 + tr() * 14;
    const ang = tr() * Math.PI * 2;
    tCtx.beginPath();
    tCtx.moveTo(x, y);
    tCtx.lineTo(x + Math.cos(ang) * len, y + Math.sin(ang) * len);
    tCtx.stroke();
  }
  assetCache.paperToothPattern = mainCtx.createPattern(tCan, 'repeat');

  assetCache.washDabs = [
    createInkDabSprite(pal.inkWash, 0.34, false, 1001),
    createInkDabSprite(pal.inkWash, 0.30, false, 1002),
    createInkDabSprite(pal.inkWash, 0.36, false, 1003)
  ];
  assetCache.inkDabs = [
    createInkDabSprite(pal.inkMid, 0.58, true, 2001),
    createInkDabSprite(pal.inkMid, 0.54, true, 2002),
    createInkDabSprite(pal.inkMid, 0.62, true, 2003),
    createInkDabSprite(pal.inkMid, 0.50, true, 2004)
  ];
  assetCache.deepDabs = [
    createInkDabSprite(pal.inkDeep, 0.72, true, 3001),
    createInkDabSprite(pal.inkDeep, 0.68, true, 3002),
    createInkDabSprite(pal.inkDeep, 0.76, true, 3003)
  ];

  assetCache.blossoms = [];
  for (let v = 0; v < 4; v++) {
    const size = 120;
    const c = document.createElement('canvas');
    c.width = size;
    c.height = size;
    const g = c.getContext('2d');
    const cx = size * 0.5;
    const cy = size * 0.5;
    const R = size * 0.33;
    const vr = mulberry32(9200 + v * 97);

    g.save();
    g.translate(cx, cy);

    if (isLight) g.globalCompositeOperation = 'multiply';

    for (let i = 0; i < 5; i++) {
      const ang = (i * Math.PI * 2) / 5 + (vr() - 0.5) * 0.16;
      const dist = R * (0.46 + (vr() - 0.5) * 0.07);
      const prX = R * (0.48 + (vr() - 0.5) * 0.08);
      const prY = R * (0.43 + (vr() - 0.5) * 0.07);

      g.save();
      g.rotate(ang);
      g.translate(dist, 0);
      drawWatercolorPetal(g, prX, prY, pal.petalInner, pal.petalMid, pal.petalRim, vr, isLight);
      g.restore();
    }

    g.globalCompositeOperation = 'source-over';

    const coreGrad = g.createRadialGradient(0, 0, 0, 0, 0, R * 0.30);
    coreGrad.addColorStop(0, isLight ? 'rgba(110, 43, 30, 0.52)' : 'rgba(179, 111, 79, 0.48)');
    coreGrad.addColorStop(0.55, rgba(pal.petalInner, 0.52));
    coreGrad.addColorStop(1, 'rgba(0,0,0,0)');
    g.fillStyle = coreGrad;
    g.beginPath();
    g.arc(0, 0, R * 0.30, 0, Math.PI * 2);
    g.fill();

    const stamenN = 6 + (v % 3);
    g.strokeStyle = pal.stamen;
    g.lineWidth = 0.95;
    g.globalAlpha = 0.78;
    for (let i = 0; i < stamenN; i++) {
      const a = (i * Math.PI * 2) / stamenN + (vr() - 0.5) * 0.34;
      const len = R * (0.28 + vr() * 0.17);
      const sx = Math.cos(a) * len;
      const sy = Math.sin(a) * len;
      const mx = Math.cos(a + 0.18) * len * 0.55;
      const my = Math.sin(a + 0.18) * len * 0.55;
      g.beginPath();
      g.moveTo(Math.cos(a) * 1.4, Math.sin(a) * 1.4);
      g.quadraticCurveTo(mx, my, sx, sy);
      g.stroke();

      g.fillStyle = i % 2 === 0 ? pal.anther : pal.stamen;
      g.beginPath();
      g.arc(sx, sy, 1.55, 0, Math.PI * 2);
      g.fill();
    }
    g.restore();
    assetCache.blossoms.push(c);
  }

  function makeWatercolorBud(washRgb, midRgb, rimRgb, calyxRgb, style, seedVal) {
    const size = 68;
    const c = document.createElement('canvas');
    c.width = size;
    c.height = size;
    const g = c.getContext('2d');
    const cx = size * 0.5;
    const cy = size * 0.5;
    const r = mulberry32(seedVal);

    function dotBud(ox, oy, rx, ry, rot) {
      g.save();
      g.translate(ox, oy);
      g.rotate(rot);

      traceOrganicBlob(g, -rx * 0.62, 0, rx * 0.52, ry * 0.58, 8, 0.25, r);
      g.fillStyle = rgba(calyxRgb, 0.76);
      g.fill();

      for (let l = 0; l < 2; l++) {
        traceOrganicBlob(g, rx * 0.22 + (r() - 0.5) * 1.5, (r() - 0.5) * 1.4, rx * (1 - l * 0.12), ry * (1 - l * 0.12), 10, 0.20, r);
        const grad = g.createRadialGradient(rx * 0.15, -ry * 0.15, 0.5, rx * 0.2, 0, rx * 1.15);
        grad.addColorStop(0, rgba(washRgb, 0.72));
        grad.addColorStop(0.65, rgba(midRgb, 0.68));
        grad.addColorStop(1, rgba(rimRgb, 0.76));
        g.fillStyle = grad;
        g.fill();
      }
      traceOrganicBlob(g, rx * 0.22, 0, rx * 0.96, ry * 0.96, 10, 0.14, r);
      g.strokeStyle = rgba(rimRgb, 0.26);
      g.lineWidth = 0.8;
      g.stroke();
      g.restore();
    }

    if (style === 'cluster3') {
      dotBud(cx - 2, cy - 8.2, 8.6, 7.0, -0.46);
      dotBud(cx + 3, cy + 7.8, 7.8, 6.4, 0.48);
      dotBud(cx + 6, cy - 0.5, 9.2, 7.6, 0.04);
    } else if (style === 'pair') {
      dotBud(cx - 1, cy - 6.2, 8.6, 7.0, -0.36 + (r() - 0.5) * 0.12);
      dotBud(cx + 2.8, cy + 6.0, 7.8, 6.4, 0.42 + (r() - 0.5) * 0.12);
    } else {
      dotBud(cx + 1, cy, 9.8, 8.2, (r() - 0.5) * 0.14);
    }
    return c;
  }

  assetCache.buds = [
    makeWatercolorBud(pal.budWash, pal.budMid, pal.budRim, pal.calyx, 'single', 101),
    makeWatercolorBud(pal.budWash, pal.budMid, pal.budRim, pal.calyx, 'pair', 202),
    makeWatercolorBud(pal.budWash, pal.budMid, pal.budRim, pal.calyx, 'cluster3', 303),
    makeWatercolorBud(pal.budMid, pal.budRim, pal.calyx, pal.calyx, 'single', 404)
  ];

  assetCache.redBuds = [
    makeWatercolorBud(pal.redBudWash, pal.redBudMid, pal.redBudRim, pal.calyx, 'single', 505),
    makeWatercolorBud(pal.redBudWash, pal.redBudMid, pal.redBudRim, pal.calyx, 'pair', 606)
  ];

  assetCache.theme = themeKey;
  return assetCache;
}

export function drawBrushInkBranch(g, br, progress, pal, assets, alphaMult) {
  if (progress <= 0.001) return;
  const chain = br.points;
  const maxIdx = Math.max(1, Math.floor((chain.length - 1) * progress));

  const pts = [];
  for (let i = 0; i <= maxIdx; i++) {
    const p = chain[i];
    const t = p.t;
    let w = lerp(br.w0, br.w1, Math.pow(t, 0.86));
    const rhythm = 0.88 + fbm1D(br.seed * 0.019 + t * 5.2) * 0.28;
    w *= rhythm;
    if (p.joint) w *= 1.24;
    if (progress < 0.99 && i === maxIdx) w *= 0.22;
    pts.push({ x: p.x, y: p.y, angle: p.angle, t, w: Math.max(0.45, w), isJoint: p.joint });
  }

  if (br.depth <= 1) {
    const dabsWash = assets.washDabs;
    const dabsInk = assets.inkDabs;
    const dabsDeep = assets.deepDabs;
    const stepDistBase = br.depth === 0 ? 3.2 : 2.6;

    for (let i = 0; i < pts.length - 1; i++) {
      const a = pts[i];
      const b = pts[i + 1];
      const segLen = Math.hypot(b.x - a.x, b.y - a.y);
      const steps = Math.max(1, Math.ceil(segLen / Math.max(1.4, Math.min(stepDistBase, a.w * 0.28))));

      for (let s = 0; s < steps; s++) {
        const f = s / steps;
        const x = lerp(a.x, b.x, f);
        const y = lerp(a.y, b.y, f);
        const t = lerp(a.t, b.t, f);
        const w = lerp(a.w, b.w, f);
        const ang = a.angle;

        const wetness = fbm1D(br.seed * 0.031 + t * 4.4);
        const rootFade = br.fade_root ? Math.pow(1 - t, 1.35) : 1.0;
        if (rootFade < 0.04) continue;

        const dabSeed = (br.seed + i * 37 + s * 13) >>> 0;
        const jitterN = (hash1(dabSeed * 0.71) - 0.5) * w * 0.16;
        const nx = -Math.sin(ang);
        const ny = Math.cos(ang);

        if (wetness > 0.32 || br.depth === 0) {
          const washSprite = dabsWash[dabSeed % dabsWash.length];
          const dw = w * (2.35 + wetness * 0.45);
          const dh = w * (1.85 + wetness * 0.35);
          g.save();
          g.globalAlpha = (br.depth === 0 ? 0.36 : 0.28) * (0.65 + wetness * 0.5) * alphaMult * rootFade;
          g.translate(x + nx * jitterN, y + ny * jitterN);
          g.rotate(ang + (hash1(dabSeed * 1.13) - 0.5) * 0.35);
          g.drawImage(washSprite, -dw * 0.5, -dh * 0.5, dw, dh);
          g.restore();
        }

        const inkSprite = dabsInk[dabSeed % dabsInk.length];
        const iw = w * 1.92;
        const ih = w * 1.48;
        g.save();
        g.globalAlpha = (0.38 + wetness * 0.44) * alphaMult * rootFade;
        g.translate(x + nx * jitterN * 0.6, y + ny * jitterN * 0.6);
        g.rotate(ang + (hash1(dabSeed * 2.17) - 0.5) * 0.28);
        g.drawImage(inkSprite, -iw * 0.5, -ih * 0.5, iw, ih);
        g.restore();

        if (!br.fade_root && (wetness > 0.46 || a.isJoint)) {
          const deepSprite = dabsDeep[dabSeed % dabsDeep.length];
          const bias = w * (0.20 + (hash1(dabSeed * 3.1) - 0.5) * 0.14);
          const kw = w * (a.isJoint ? 1.55 : 1.24);
          const kh = w * (a.isJoint ? 1.28 : 0.92);
          g.save();
          g.globalAlpha = (a.isJoint ? 0.58 : 0.34 + (wetness - 0.46) * 0.65) * alphaMult;
          g.translate(x + nx * bias, y + ny * bias);
          g.rotate(ang + (hash1(dabSeed * 1.77) - 0.5) * 0.4);
          g.drawImage(deepSprite, -kw * 0.5, -kh * 0.5, kw, kh);
          g.restore();
        }
      }
    }

    const bristleCount = br.depth === 0 ? 9 : 6;
    for (let bIdx = 0; bIdx < bristleCount; bIdx++) {
      const lane = (bIdx / Math.max(1, bristleCount - 1)) - 0.5;
      const bSeed = br.seed + bIdx * 197;
      const isEdgeBristle = Math.abs(lane) > 0.32;
      const rgb = lane > 0.12 ? pal.inkDeep : pal.inkMid;

      g.save();
      g.lineCap = 'round';
      g.lineJoin = 'round';
      let drawing = false;

      for (let i = 0; i < pts.length; i++) {
        const p = pts[i];
        const rootFade = br.fade_root ? Math.pow(1 - p.t, 1.25) : 1.0;
        const inkFlow = fbm1D(bSeed * 0.041 + p.t * 6.8);
        const threshold = br.fade_root ? 0.28 + p.t * 0.42 : (isEdgeBristle ? 0.36 : 0.44);

        if (inkFlow > threshold && rootFade > 0.08) {
          const nx = -Math.sin(p.angle);
          const ny = Math.cos(p.angle);
          const wobble = (noise1D(bSeed * 0.07 + i * 0.85) - 0.5) * p.w * 0.14;
          const off = lane * p.w * 0.84 + wobble;
          const px = p.x + nx * off;
          const py = p.y + ny * off;

          if (!drawing) {
            g.beginPath();
            g.moveTo(px, py);
            drawing = true;
          } else {
            g.lineTo(px, py);
            g.strokeStyle = rgba(rgb, (0.28 + (inkFlow - threshold) * 0.92) * alphaMult * rootFade);
            g.lineWidth = Math.max(0.55, p.w * (isEdgeBristle ? 0.16 : 0.13));
            g.stroke();
            g.beginPath();
            g.moveTo(px, py);
          }
        } else {
          drawing = false;
        }
      }
      g.restore();
    }
    return;
  }

  const leftPts = [];
  const rightPts = [];
  const washLeft = [];
  const washRight = [];

  for (let i = 0; i < pts.length; i++) {
    const p = pts[i];
    const nx = -Math.sin(p.angle);
    const ny = Math.cos(p.angle);
    const wobble = (noise1D(br.seed * 0.083 + i * 0.92) - 0.5) * Math.min(1.1, p.w * 0.45);
    const cx = p.x + nx * wobble;
    const cy = p.y + ny * wobble;
    const hw = p.w * 0.5 * (0.86 + noise1D(br.seed * 0.047 + i * 1.25) * 0.28);

    leftPts.push(cx + nx * hw, cy + ny * hw);
    rightPts.push(cx - nx * hw, cy - ny * hw);
    if (br.depth === 2) {
      const whw = hw * 1.55 + 0.35;
      washLeft.push(cx + nx * whw, cy + ny * whw);
      washRight.push(cx - nx * whw, cy - ny * whw);
    }
  }

  if (leftPts.length < 4) return;

  g.save();
  const pHead = pts[0];
  const pTail = pts[pts.length - 1];

  if (br.depth === 2 && washLeft.length >= 4) {
    g.beginPath();
    g.moveTo(washLeft[0], washLeft[1]);
    for (let i = 2; i < washLeft.length; i += 2) g.lineTo(washLeft[i], washLeft[i + 1]);
    for (let i = washRight.length - 2; i >= 0; i -= 2) g.lineTo(washRight[i], washRight[i + 1]);
    g.closePath();
    g.fillStyle = rgba(pal.inkWash, 0.20 * alphaMult);
    g.fill();
  }

  g.beginPath();
  g.moveTo(leftPts[0], leftPts[1]);
  for (let i = 2; i < leftPts.length; i += 2) g.lineTo(leftPts[i], leftPts[i + 1]);
  for (let i = rightPts.length - 2; i >= 0; i -= 2) g.lineTo(rightPts[i], rightPts[i + 1]);
  g.closePath();

  const baseA = br.depth === 2 ? 0.80 : 0.66;
  const grad = g.createLinearGradient(pHead.x, pHead.y, pTail.x, pTail.y);
  grad.addColorStop(0, rgba(pal.inkMid, baseA * 1.05 * alphaMult));
  grad.addColorStop(0.55, rgba(pal.inkTwig, baseA * 0.86 * alphaMult));
  grad.addColorStop(1, rgba(pal.inkTwig, baseA * 0.72 * alphaMult));
  g.fillStyle = grad;
  g.fill();

  if (br.depth === 2) {
    for (let i = 1; i < pts.length - 1; i++) {
      if (!pts[i].isJoint) continue;
      const jp = pts[i];
      const dab = assets.inkDabs[(br.seed + i) % assets.inkDabs.length];
      const dsz = jp.w * 2.2;
      g.globalAlpha = 0.28 * alphaMult;
      g.drawImage(dab, jp.x - dsz * 0.5, jp.y - dsz * 0.5, dsz, dsz);
    }
  }
  g.restore();
}
