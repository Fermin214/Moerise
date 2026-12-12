import assert from 'node:assert/strict';
import { once } from 'node:events';
import { mkdir, readFile, stat } from 'node:fs/promises';
import { createServer } from 'node:http';
import { extname, join } from 'node:path';
import { parseArgs } from 'node:util';
import { absolute, dist, origin, sitePath, themeKey } from './build.mjs';
import { content, latest, license, repository } from './src/content.mjs';

const { values } = parseArgs({ options: { 'static-only': { type: 'boolean' }, browser: { type: 'boolean' }, shots: { type: 'string' } } });
assert.notEqual(Boolean(values['static-only']), Boolean(values.browser), 'Choose --static-only or --browser');

const pages = Object.values(content);
const alternateUrls = { en: absolute('en/'), 'zh-Hans': absolute(), 'x-default': absolute() };
const documents = ['index.html', 'en/index.html', '404.html', 'llms.txt', 'sitemap.xml', 'robots.txt'];
const assets = ['android-showcase.png', 'bough-growth.gif', 'bough-still.png', 'favicon.svg', 'home-dark.png', 'home-light.png',
  'icon-192.png', 'icon-512.png', 'og-en.png', 'og-zh.png', 'review-dark.png', 'review-light.png', 'styles.css', 'theme.js'];
const fileAt = path => join(dist, path.endsWith('/') ? `${path}index.html` : path);
const read = path => readFile(join(dist, path), 'utf8');

function plain(html) {
  const entities = { amp: '&', lt: '<', gt: '>', quot: '"', '#39': "'" };
  return html.replace(/<[^>]*>/g, '').replace(/&([^;]+);/g, (_, key) => entities[key] ?? `&${key};`);
}

function httpsUrl(value) {
  const url = new URL(value);
  assert.equal(url.protocol, 'https:', value);
  assert.ok(url.hostname, value);
  return url;
}

async function checkTarget(ref, html) {
  if (ref.startsWith('/')) assert.ok(ref.startsWith(sitePath()) && !ref.startsWith('//'), `Missing site base path in ${ref}`);
  const url = ref.startsWith('#') || ref.startsWith('/') ? new URL(ref, absolute()) : httpsUrl(ref);
  if (ref.startsWith('#')) {
    assert.ok(html.includes(`id="${url.hash.slice(1)}"`), ref);
  } else if (url.origin === origin) {
    assert.ok(url.pathname.startsWith(sitePath()), `Missing site base path in ${ref}`);
    const relative = url.pathname.slice(sitePath().length);
    assert.ok((await stat(fileAt(relative || '/'))).isFile(), ref);
  }
}

function checkAlternates(html, tag) {
  const alternates = Object.fromEntries([...html.matchAll(new RegExp(`<${tag} rel="alternate" hreflang="([^"]+)" href="([^"]+)"`, 'g'))]
    .map(([, language, url]) => [language, httpsUrl(url).href]));
  assert.deepEqual(alternates, alternateUrls);
}

async function verifyStatic() {
  for (const file of [...documents, ...assets.map(name => `assets/${name}`)]) {
    assert.ok((await stat(join(dist, file))).size > 0, file);
  }
  for (const page of pages) {
    const html = await read(`${page.path}index.html`);
    assert.ok(html.includes(`<html lang="${page.lang}">`));
    assert.ok(html.includes(`<link rel="canonical" href="${absolute(page.path)}">`));
    checkAlternates(html, 'link');
    for (const meta of [
      `name="description"`, `name="twitter:card" content="summary_large_image"`, `property="og:locale" content="${page.locale}"`,
      `property="og:image" content="${absolute(`assets/${page.share}`)}"`, 'property="og:image:width" content="1200"',
      'property="og:image:height" content="630"',
    ]) assert.ok(html.includes(`<meta ${meta}`), `${page.lang}: ${meta}`);
    const { '@context': schema, '@graph': [app, faq] } = JSON.parse(html.match(/<script type="application\/ld\+json">([^]*?)<\/script>/)[1]);
    assert.equal(schema, 'https://schema.org');
    assert.deepEqual(Object.keys(app).sort(), ['@type', 'name', 'url', 'description', 'applicationCategory', 'operatingSystem',
      'license', 'downloadUrl', 'sameAs', 'offers', 'screenshot', 'featureList'].sort());
    assert.deepEqual([app['@type'], app.name, app.url, app.license, app.downloadUrl, app.sameAs, app.offers.price],
      ['SoftwareApplication', 'Moerise', absolute(page.path), license, latest, repository, 0]);
    await checkTarget(app.screenshot, html);
    assert.equal(faq['@type'], 'FAQPage');
    const visibleFaq = [...html.matchAll(/<details><summary>([^]*?)<\/summary><p>([^]*?)<\/p><\/details>/g)]
      .map(([, question, answer]) => ({ '@type': 'Question', name: plain(question), acceptedAnswer: { '@type': 'Answer', text: plain(answer) } }));
    assert.equal(visibleFaq.length, 6);
    assert.deepEqual(faq.mainEntity, visibleFaq);
  }
  for (const file of documents.filter(file => file.endsWith('.html'))) {
    const html = await read(file);
    const references = [...html.matchAll(/ (?:href|src|srcset)="([^"]+)"/g)].map(([, ref]) => ref);
    for (const ref of references) await checkTarget(ref, html);
  }
  const missing = await read('404.html');
  for (const path of ['', 'en/']) assert.ok(missing.includes(`href="${sitePath(path)}"`));
  await assert.rejects(stat(join(dist, 'zh')), { code: 'ENOENT' });
  assert.equal(await read('robots.txt'), `User-agent: *\nAllow: /\nSitemap: ${absolute('sitemap.xml')}\n`);
  const sitemap = await read('sitemap.xml');
  assert.ok(sitemap.includes('xmlns:xhtml="http://www.w3.org/1999/xhtml"'));
  const entries = [...sitemap.matchAll(/<url>\s*<loc>([^<]+)<\/loc>([^]*?)<\/url>/g)];
  assert.deepEqual(entries.map(([, url]) => httpsUrl(url).href), [absolute(), absolute('en/')]);
  for (const [, , entry] of entries) checkAlternates(entry, 'xhtml:link');
  const llms = await read('llms.txt');
  assert.ok(llms.startsWith('# Moerise\n\n> '));
  const links = [...llms.matchAll(/\]\(([^)]+)\)/g)].map(([, url]) => url);
  for (const url of [absolute(), absolute('en/'), repository, latest, license]) assert.ok(links.includes(url), url);
  for (const url of links) {
    httpsUrl(url);
    await checkTarget(url, '');
  }
  for (const name of ['og-en.png', 'og-zh.png']) {
    const image = await readFile(join(dist, 'assets', name));
    assert.equal(image.toString('ascii', 12, 16), 'IHDR');
    assert.deepEqual([image.readUInt32BE(16), image.readUInt32BE(20)], [1200, 630], name);
  }
  console.log('Static site checks passed');
}

async function verifyBrowser() {
  const { chromium } = await import(process.env.MOERISE_PLAYWRIGHT_MODULE || '../web/node_modules/playwright/index.mjs');
  const mime = { '.css': 'text/css', '.gif': 'image/gif', '.html': 'text/html; charset=utf-8', '.js': 'text/javascript',
    '.png': 'image/png', '.svg': 'image/svg+xml', '.txt': 'text/plain; charset=utf-8', '.xml': 'application/xml' };
  const notFound = await read('404.html');
  const server = createServer(async (request, response) => {
    const { pathname } = new URL(request.url, 'http://localhost');
    if (pathname.startsWith(sitePath())) {
      const file = fileAt(pathname.slice(sitePath().length) || '/');
      try {
        const body = await readFile(file);
        response.writeHead(200, { 'Content-Type': mime[extname(file)] }).end(body);
        return;
      } catch (error) {
        if (error.code !== 'ENOENT' && error.code !== 'EISDIR') {
          response.writeHead(500).end(error.code);
          return;
        }
      }
    }
    response.writeHead(404, { 'Content-Type': mime['.html'] }).end(notFound);
  });
  server.listen(0, '127.0.0.1');
  try {
    await once(server, 'listening');
    const host = `http://127.0.0.1:${server.address().port}`;
    const browser = await chromium.launch({ channel: process.env.MOERISE_PLAYWRIGHT_CHANNEL || undefined });
    try {
      await browserScenarios(browser, host);
    } finally {
      await browser.close();
    }
  } finally {
    await new Promise(resolve => server.close(resolve));
  }
  console.log('Browser site checks passed');
}

async function browserScenarios(browser, host) {
  if (values.shots) await mkdir(values.shots, { recursive: true });
  const desktop = { viewport: { width: 1440, height: 900 } };
  const mobile = { viewport: { width: 390, height: 844 }, isMobile: true, hasTouch: true };
  const homepage = page => `${host}${sitePath(page.path)}`;
  const heroImage = '.hero img';
  const boughImage = '.bough img';
  const deep404 = `${host}${sitePath('nonexistent/deep')}`;

  async function scenario(name, options, test) {
    const context = await browser.newContext(options);
    const issues = [];
    context.on('page', page => {
      page.on('pageerror', error => issues.push(error.message));
      page.on('console', message => {
        if (message.type() === 'error' && !(name === '404' && message.text().includes('404'))) issues.push(message.text());
      });
    });
    context.on('request', request => {
      if (new URL(request.url()).origin !== host) issues.push(`Unexpected network request: ${request.url()}`);
    });
    context.on('requestfailed', request => {
      if (request.failure()?.errorText !== 'net::ERR_ABORTED') issues.push(`${request.url()}: ${request.failure()?.errorText}`);
    });
    context.on('response', response => {
      if (response.status() >= 400 && !(response.url() === deep404 && response.status() === 404)) issues.push(`${response.status()}: ${response.url()}`);
    });
    try {
      await test(await context.newPage(), context);
      assert.deepEqual(issues, [], name);
      console.log(`✓ ${name}`);
    } finally {
      await context.close();
    }
  }

  async function shot(page, name) {
    if (!values.shots) return;
    await page.evaluate(() => document.fonts.ready);
    await page.screenshot({ path: join(values.shots, `${name}.png`), animations: 'disabled' });
  }

  async function imageIs(page, selector, name) {
    await page.waitForFunction(([selector, name]) => {
      const image = document.querySelector(selector);
      return image.currentSrc.endsWith(`/${name}`) && image.complete && image.naturalWidth > 0;
    }, [selector, name]);
  }

  async function noOverflow(page) {
    assert.ok(await page.evaluate(() => document.documentElement.scrollWidth <= window.innerWidth), `${page.url()} overflows`);
  }

  async function firstFold(page, language) {
    await noOverflow(page);
    for (const [locator, minimum] of [[page.locator('h1'), 1], [page.getByRole('link', { name: language.download }), 44],
      [page.locator('.hero a[href="#quick-start"]'), 44], [page.locator(heroImage), 80]]) {
      const box = await locator.boundingBox();
      const header = await page.locator('.site-header').boundingBox();
      assert.ok(box.y >= header.height && Math.min(box.height, page.viewportSize().height - box.y) >= minimum,
        `${await locator.evaluate(node => node.textContent || node.getAttribute('alt'))} below the first fold`);
    }
  }

  async function anchor(page, control, id) {
    await control.click();
    await page.waitForFunction(id => {
      const target = document.getElementById(id).getBoundingClientRect();
      return location.hash === `#${id}` && Math.abs(target.top - parseFloat(getComputedStyle(document.documentElement).scrollPaddingTop)) <= 2;
    }, id);
  }

  async function quickStart(page) {
    await anchor(page, page.locator('.hero a[href="#quick-start"]'), 'quick-start');
    assert.deepEqual(await page.locator('#quick-start h3').allTextContents(), ['Windows', 'Docker', 'Android']);
  }

  for (const [lang, language] of Object.entries(content)) {
    for (const [format, options] of [['desktop', desktop], ['mobile', mobile]]) {
      const scheme = format === 'desktop' && lang === 'zh' ? 'dark' : 'light';
      await scenario(`${format} ${lang} ${scheme}`, { ...options, colorScheme: scheme }, async page => {
        const mainImages = [];
        page.on('request', request => {
          if (/\/home-(?:light|dark)\.png$/.test(request.url())) mainImages.push(request.url().split('/').pop());
        });
        await page.goto(homepage(language));
        await imageIs(page, heroImage, `home-${scheme}.png`);
        assert.deepEqual(mainImages, [`home-${scheme}.png`]);
        await firstFold(page, language);
        if (format === 'desktop') await page.getByRole('link', { name: language.download }).hover();
        await shot(page, `${format}-${lang}-${scheme}`);
        await quickStart(page);
        if (format === 'mobile' && lang === 'en') await shot(page, 'mobile-en-quick-start');
        if (format === 'desktop' && lang === 'en') {
          const linksBox = await page.locator('.section-links').boundingBox();
          const utilBox = await page.locator('.utilities').boundingBox();
          const gap = utilBox.x - (linksBox.x + linksBox.width);
          assert.ok(gap >= 0 && gap <= 40, `Expected section links near utilities, got gap ${gap}`);
          await shot(page, 'desktop-en-quick-start');
          await page.locator('#scope').scrollIntoViewIfNeeded();
          await shot(page, 'desktop-en-scope');
          await anchor(page, page.locator('.section-links a[href="#features"]'), 'features');
          await imageIs(page, boughImage, 'bough-growth.gif');
          await page.locator('[data-motion-toggle]').click();
          await imageIs(page, boughImage, 'bough-still.png');
          await page.locator('.bough').scrollIntoViewIfNeeded();
          await shot(page, 'desktop-en-bough-paused');
          const android = page.locator('img[src$="/android-showcase.png"]');
          await android.scrollIntoViewIfNeeded();
          await imageIs(page, 'img[src$="/android-showcase.png"]', 'android-showcase.png');
          await shot(page, 'desktop-en-android');
        }
        if (format === 'desktop' && lang === 'zh') {
          await page.locator('#scope').scrollIntoViewIfNeeded();
          await shot(page, 'desktop-zh-scope-dark');
          const review = 'picture img[src$="/review-light.png"]';
          await page.locator(review).scrollIntoViewIfNeeded();
          await imageIs(page, review, 'review-dark.png');
          await shot(page, 'desktop-zh-review-dark');
        }
      });
    }
  }

  await scenario('mobile 125% text, language, theme, scope and FAQ', { ...mobile, colorScheme: 'light' }, async page => {
    const enlarge = () => page.addStyleTag({ content: ':root { font-size: 125%; }' });
    await page.goto(homepage(content.en));
    await enlarge();
    await noOverflow(page);
    await shot(page, 'large-en-light');
    const language = page.getByRole('link', { name: '简体中文' });
    const theme = page.locator('[data-theme-toggle]');
    const languageBox = await language.boundingBox();
    const themeBox = await theme.boundingBox();
    assert.ok(themeBox.height >= 44 && themeBox.width >= 44 && themeBox.x >= languageBox.x + languageBox.width);
    await language.click();
    await page.waitForURL(homepage(content.zh));
    await enlarge();
    await theme.click();
    await imageIs(page, heroImage, 'home-dark.png');
    await noOverflow(page);
    await shot(page, 'large-zh-dark');
    await page.locator('#scope').scrollIntoViewIfNeeded();
    await noOverflow(page);
    await shot(page, 'large-zh-scope');
    await anchor(page, page.locator('.section-links a[href="#faq"]'), 'faq');
    const questions = page.locator('#faq summary');
    await questions.nth(0).press('Enter');
    await questions.nth(1).click();
    assert.equal(await page.locator('#faq details[open]').count(), 2);
    await page.waitForFunction(() => [...document.querySelectorAll('#faq details[open]')].every(details =>
      details.getBoundingClientRect().bottom >= details.querySelector('p').getBoundingClientRect().bottom));
    await noOverflow(page);
    await shot(page, 'large-zh-faq-expanded');
  });

  await scenario('theme override, reload, system preference and cross-tab sync', { ...desktop, colorScheme: 'dark' }, async (page, context) => {
    const url = homepage(content.en);
    const theme = page.locator('[data-theme-toggle]');
    const checkTheme = async (page, meta, image, color) => {
      await imageIs(page, heroImage, `home-${image}.png`);
      assert.equal(await page.locator('meta[name="color-scheme"]').getAttribute('content'), meta);
      assert.equal(await page.locator('body').evaluate(node => getComputedStyle(node).backgroundColor), color);
    };
    await page.goto(url);
    await checkTheme(page, 'light dark', 'dark', 'rgb(22, 22, 20)');
    const second = await context.newPage();
    await second.goto(url);
    await theme.click();
    await checkTheme(page, 'light', 'light', 'rgb(247, 246, 242)');
    await checkTheme(second, 'light', 'light', 'rgb(247, 246, 242)');
    await page.reload();
    await checkTheme(page, 'light', 'light', 'rgb(247, 246, 242)');
    await page.emulateMedia({ colorScheme: 'light' });
    assert.equal(await page.evaluate(key => localStorage.getItem(key), themeKey), 'light');
    await page.emulateMedia({ colorScheme: 'dark' });
    await theme.click();
    await checkTheme(page, 'light dark', 'dark', 'rgb(22, 22, 20)');
    assert.equal(await page.evaluate(key => localStorage.getItem(key), themeKey), null);
  });

  await scenario('reduced motion and manual play/pause', { ...desktop, reducedMotion: 'reduce' }, async page => {
    await page.goto(homepage(content.en));
    await page.locator(boughImage).scrollIntoViewIfNeeded();
    await imageIs(page, boughImage, 'bough-still.png');
    await page.getByRole('button', { name: 'Play animation' }).click();
    await imageIs(page, boughImage, 'bough-growth.gif');
    await page.getByRole('button', { name: 'Pause animation' }).click();
    await imageIs(page, boughImage, 'bough-still.png');
  });

  await scenario('404', { ...mobile, colorScheme: 'dark' }, async page => {
    for (const [label, language] of [['English homepage', content.en], ['简体中文首页', content.zh]]) {
      const response = await page.goto(deep404);
      assert.equal(response.status(), 404);
      assert.ok(await page.getByRole('heading', { name: /Page not found/ }).isVisible());
      if (language === content.en) {
        await noOverflow(page);
        await shot(page, 'mobile-404-dark');
      }
      await page.getByRole('link', { name: label }).click();
      await page.waitForURL(homepage(language));
    }
  });
}

if (values['static-only']) await verifyStatic();
else await verifyBrowser();
