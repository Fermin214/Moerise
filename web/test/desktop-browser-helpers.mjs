import { readFile } from 'node:fs/promises';

export function installDesktopProbe() {
  window.desktopMessages = [];
  window.chrome ??= {};
  window.chrome.webview = { postMessage: raw => window.desktopMessages.push(JSON.parse(raw)), addEventListener() {} };
  const attach = Element.prototype.attachShadow;
  Element.prototype.attachShadow = function (options) {
    const shadow = attach.call(this, options);
    if (this.localName === 'moerise-window') {
      window.desktopShadow = shadow;
      Element.prototype.attachShadow = attach;
    }
    return shadow;
  };
}

export async function injectDesktopChrome(page, remote) {
  const source = await readFile(new URL('../../cmd/moerise-desktop/ui/chrome.js', import.meta.url), 'utf8');
  await page.evaluate(installDesktopProbe);
  await page.evaluate(`${source}(${remote}, false)`);
}
