import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';
import { english } from '../src/en.js';
import { detectLanguage, setLanguage, t, l, resolveText, monthLabel } from '../src/i18n.js';
import { errorText } from '../src/errors.js';

const webSrcDir = fileURLToPath(new URL('../src', import.meta.url));

test('locale negotiation, source fallback and deferred messages preserve parameter content', () => {
  assert.equal(detectLanguage(['fr-FR', 'zh-TW', 'en-US']), 'zh-CN');
  assert.equal(detectLanguage(['en-GB', 'zh-CN']), 'en');
  assert.equal(detectLanguage(['de-DE']), 'en');
  const late = l('笔记 {0}', { 0: '<img>{1} #中文' });
  setLanguage('en');
  assert.equal(resolveText(late), 'Note <img>{1} #中文');
  assert.equal(t('missing {value}', { value: '{other}' }), 'missing {other}');
  assert.equal(t('{0} 天前', { 0: 1 }), '1 day ago');
  assert.equal(t('{0} 天前', { 0: 2 }), '2 days ago');
  assert.equal(resolveText(monthLabel(2026, 11)), 'November 2026');
  assert.match(errorText({ code: 'ACCOUNT_NOT_BOUND', message: 'Private upstream detail' }), /^This account/);
  assert.equal(errorText({ code: 'UNKNOWN', message: 'Private upstream detail' }), 'The request could not be completed. Please try again later.');
  setLanguage('zh-CN');
  assert.equal(resolveText(late), '笔记 <img>{1} #中文');
  assert.equal(resolveText(monthLabel(2026, 11, true)), '2026年11月');
});

test('every Chinese UI message in web/src has an English translation', () => {
  const skipped = new Set(['en.js', 'cm-vendor.js', 'qr-vendor.js']);
  const files = fs.readdirSync(webSrcDir).filter(name => /\.(js|html)$/.test(name) && !skipped.has(name));
  const patterns = [
    /(?<![.\w$])[tl]\(\s*'([^'\\]*(?:\\.[^'\\]*)*)'/g,
    /(?<![.\w$])[tl]\(\s*"([^"\\]*(?:\\.[^"\\]*)*)"/g,
    /data-i18n(?:-[a-z-]+)?="([^"]+)"/g,
  ];
  const unescape = raw => raw.replace(/\\n/g, '\n').replace(/\\([\\"'])/g, '$1');
  const missing = [];
  for (const name of files) {
    const source = fs.readFileSync(path.join(webSrcDir, name), 'utf8');
    const checks = name === 'errors.js'
      ? [...patterns, /:\s*'([^'\\]*(?:\\.[^'\\]*)*)'/g, /:\s*"([^"\\]*(?:\\.[^"\\]*)*)"/g]
      : patterns;
    for (const re of checks) {
      for (const match of source.matchAll(re)) {
        const key = unescape(match[1]);
        if (/[\u4e00-\u9fff]/.test(key) && !Object.hasOwn(english, key)) {
          missing.push(`${name}: ${key}`);
        }
      }
    }
  }
  assert.deepEqual(missing, []);
});
