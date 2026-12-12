import qrcode from './qr-code.js';

export function pairingQRCode(payload, label) {
  const qr = qrcode(0, 'M');
  qr.addData(payload);
  qr.make();
  const count = qr.getModuleCount(), size = count + 8, ns = 'http://www.w3.org/2000/svg';
  const svg = document.createElementNS(ns, 'svg');
  svg.setAttribute('viewBox', `0 0 ${size} ${size}`);
  svg.setAttribute('role', 'img');
  svg.setAttribute('aria-label', label);
  svg.setAttribute('shape-rendering', 'crispEdges');
  const paper = document.createElementNS(ns, 'path');
  paper.setAttribute('d', `M0 0h${size}v${size}H0z`);
  paper.setAttribute('fill', '#F7F6F2');
  const ink = document.createElementNS(ns, 'path');
  let modules = '';
  for (let row = 0; row < count; row++) {
    for (let col = 0; col < count; col++) {
      if (qr.isDark(row, col)) modules += `M${col + 4} ${row + 4}h1v1h-1z`;
    }
  }
  ink.setAttribute('d', modules);
  ink.setAttribute('fill', '#1F1E1C');
  svg.append(paper, ink);
  return svg;
}
