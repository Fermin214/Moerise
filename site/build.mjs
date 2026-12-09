import { cp, mkdir, rm, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { content, documents, install, latest, license, products, repository, skill } from './src/content.mjs';

export const origin = new URL(process.env.SITE_ORIGIN ?? 'https://fermin214.github.io').origin;
export const basePath = (process.env.SITE_BASE_PATH ?? '/Moerise').replace(/\/$/, '');
export const sitePath = (path = '') => `${basePath}/${path}`;
export const absolute = (path = '') => `${origin}${sitePath(path)}`;
export const dist = fileURLToPath(new URL('./dist/', import.meta.url));

const assets = ['android-showcase.png', 'bough-growth.gif', 'home-light.png', 'home-dark.png', 'review-light.png', 'review-dark.png'];
const icons = ['favicon.svg', 'icon-192.png', 'icon-512.png'];
const localAssets = ['styles.css', 'theme.js', 'bough-still.png', 'og-en.png', 'og-zh.png'];
const pages = Object.values(content);
const asset = name => sitePath(`assets/${name}`);
const alternates = [...pages.map(page => [page.lang, absolute(page.path)]), ['x-default', absolute()]];
const docs = { ...documents, license };
export const themeKey = 'moerise-site-color-scheme';

function escape(text) {
  return text.replace(/[&<>"']/g, char => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[char]);
}

function link(url, text) {
  return `<a href="${escape(url)}">${escape(text)}</a>`;
}

function inlineCode(text) {
  return escape(text).replace(/(?:docker compose up -d moerise|Ctrl\+Alt\+M|http:\/\/localhost:3000|MOERISE_[A-Z_]+|\.(?:env\.example|env)\b|config\.json|state\.sqlite3|attachments\/|\/api\/ext\/v1|(?:notes|reviews):[a-z]+)/g, value => `<code>${value}</code>`);
}

function head(title, metadata = '') {
  return `<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <meta name="color-scheme" content="light dark">
  <script>try { const scheme = localStorage.getItem('${themeKey}'); if (scheme === 'light' || scheme === 'dark') document.querySelector('meta[name="color-scheme"]').content = scheme; } catch {}</script>
  <title>${escape(title)}</title>
  <link rel="icon" href="${asset('favicon.svg')}" type="image/svg+xml">
  <link rel="apple-touch-icon" href="${asset('icon-192.png')}">
  <link rel="stylesheet" href="${asset('styles.css')}">
  ${metadata}
</head>`;
}

function metadata(page) {
  const { title, description, path, share, locale } = page;
  const url = absolute(path);
  const image = absolute(`assets/${share}`);
  const properties = {
    'og:type': 'website', 'og:site_name': 'Moerise', 'og:title': title, 'og:description': description,
    'og:url': url, 'og:locale': locale, 'og:image': image, 'og:image:width': '1200', 'og:image:height': '630',
  };
  const names = { description, 'twitter:card': 'summary_large_image', 'twitter:title': title, 'twitter:description': description, 'twitter:image': image };
  const schema = {
    '@context': 'https://schema.org',
    '@graph': [
      {
        '@type': 'SoftwareApplication', name: 'Moerise', url, description, applicationCategory: 'ProductivityApplication',
        operatingSystem: 'Web, Windows, Android, Linux', license, downloadUrl: latest, sameAs: repository,
        offers: { '@type': 'Offer', price: 0, priceCurrency: 'USD' }, screenshot: absolute('assets/home-light.png'),
        featureList: [...page.showcase, ...page.capabilities].map(([name]) => name),
      },
      {
        '@type': 'FAQPage', mainEntity: page.faq.map(([question, answer, doc]) => ({
          '@type': 'Question', name: question,
          acceptedAnswer: { '@type': 'Answer', text: doc ? `${answer} ${page.docs[doc]}` : answer },
        })),
      },
    ],
  };
  return [
    `<link rel="canonical" href="${escape(url)}">`,
    ...alternates.map(([lang, href]) => `<link rel="alternate" hreflang="${lang}" href="${escape(href)}">`),
    ...Object.entries(names).map(([name, value]) => `<meta name="${name}" content="${escape(value)}">`),
    ...Object.entries(properties).map(([property, value]) => `<meta property="${property}" content="${escape(value)}">`),
    `<script type="application/ld+json">${JSON.stringify(schema).replaceAll('<', '\\u003c')}</script>`,
    `<script defer src="${asset('theme.js')}"></script>`,
  ].join('\n  ');
}

function brand(page) {
  return `<a class="brand action" href="${sitePath(page.path)}"><img src="${asset('icon-192.png')}" width="192" height="192" alt="">Moerise</a>`;
}

function header(page) {
  const other = page === content.en ? content.zh : content.en;
  return `<header class="site-header">
  <a class="skip-link action" href="#main">${page.skip}</a>
  <nav class="shell topbar" aria-label="${page.navigation}">
    ${brand(page)}
    <div class="utilities">
      <a class="action" href="${repository}">GitHub</a>
      <a class="action" href="${sitePath(other.path)}" lang="${other.lang}" hreflang="${other.lang}">${other === content.zh ? '简体中文' : 'English'}</a>
      <button class="action theme-toggle" type="button" data-theme-toggle data-light="${page.theme[0]}" data-dark="${page.theme[1]}" hidden>
        <span class="theme-sun" aria-hidden="true"></span><span class="theme-moon" aria-hidden="true"></span>
      </button>
    </div>
    <div class="section-links">
      ${Object.entries(page.nav).map(([id, text]) => `<a class="action" href="#${id}">${text}</a>`).join('\n      ')}
    </div>
  </nav>
</header>`;
}

function picture(name, alt, width, height) {
  return `<picture data-theme-picture>
    <source data-theme-source="dark" media="(prefers-color-scheme: dark)" srcset="${asset(`${name}-dark.png`)}">
    <img src="${asset(`${name}-light.png`)}" width="${width}" height="${height}" ${name === 'home' ? 'fetchpriority="high"' : 'loading="lazy"'} alt="${escape(alt)}">
  </picture>`;
}

function showcase(page) {
  const media = [
    `<figure class="bough">
      <picture>
        <source data-motion-source media="(prefers-reduced-motion: reduce)" srcset="${asset('bough-still.png')}">
        <img src="${asset('bough-growth.gif')}" width="1080" height="680" loading="lazy" alt="${page.showcase[0][2]}">
      </picture>
      <figcaption><button class="action" type="button" data-motion-toggle data-play="${page.motion[0]}" data-pause="${page.motion[1]}" hidden></button></figcaption>
    </figure>`,
    picture('review', page.showcase[1][2], 1200, 780),
    `<img src="${asset('android-showcase.png')}" width="1920" height="1008" loading="lazy" alt="${escape(page.showcase[2][2])}">`,
  ];
  return page.showcase.map(([title, description], index) => `<article class="showcase">
    <div class="showcase-copy"><h3>${escape(title)}</h3><p>${inlineCode(description)}</p></div>
    ${media[index]}
  </article>`).join('\n');
}

function compare(page) {
  return `<div class="table-scroll" tabindex="0" role="region" aria-labelledby="compare-title">
    <table>
      <thead><tr>${[page.compareTopic, ...products].map(name => `<th scope="col">${name}</th>`).join('')}</tr></thead>
      <tbody>
        ${page.comparison.map(([topic, ...cells]) => `<tr><th scope="row">${topic}</th>${cells.map(cell => `<td>${escape(cell)}</td>`).join('')}</tr>`).join('\n        ')}
      </tbody>
    </table>
  </div>`;
}

function home(page) {
  const capUrls = [[documents.api, skill], [documents.bots], [documents.operations]];
  return `<!doctype html>
<html lang="${page.lang}">
${head(page.title, metadata(page))}
<body>
${header(page)}
<main class="shell">
  <section class="hero">
    <div class="hero-copy">
      <h1 id="main" tabindex="-1">${Array.isArray(page.heading) ? page.heading.map(part => `<span>${part}</span>`).join('') : page.heading}</h1>
      <p class="lead">${page.lead}</p>
      <div class="hero-actions">
        <a class="action primary" href="${latest}">${page.download}</a>
        <div class="hero-secondary">
          <a class="action" href="#quick-start">${page.nav['quick-start']}</a>
          <a class="action" href="${repository}">GitHub</a>
        </div>
      </div>
      <p class="platforms">Web · Windows · Android · SQLite · MCP</p>
    </div>
    ${picture('home', page.homeAlt, 1800, 1170)}
    <script>{ const scheme = document.querySelector('meta[name="color-scheme"]').content; if (scheme !== 'light dark') document.querySelector('.hero [data-theme-source]').media = scheme === 'dark' ? 'all' : 'not all'; }</script>
  </section>
  <section class="section" id="features">
    <h2>${page.nav.features}</h2>
    ${showcase(page)}
  </section>
  <section class="section">
    <h2>${page.ecosystem}</h2>
    <div class="columns">
      ${page.capabilities.map(([title, text], index) => `<div><h3>${title}</h3><p>${inlineCode(text)}</p><p class="related-links">${page.capabilityLinks[index].map((label, item) => link(capUrls[index][item], label)).join('')}</p></div>`).join('\n      ')}
    </div>
  </section>
  <section class="section" id="compare">
    <h2 id="compare-title">${page.compare}</h2>
    ${compare(page)}
  </section>
  <section class="section" id="quick-start">
    <h2>${page.nav['quick-start']}</h2>
    <div class="columns">
      ${page.setup.map(([title, text, labels], index) => `<div><h3>${title}</h3><p>${inlineCode(text)}</p><p class="related-links">${labels.map((label, item) => link(install[index][item], label)).join('')}</p></div>`).join('\n      ')}
    </div>
  </section>
  <section class="section faq" id="faq" aria-labelledby="faq-title">
    <h2 id="faq-title">${page.nav.faq}</h2>
    ${page.faq.map(([question, answer, doc]) => `<details><summary>${escape(question)}</summary><p>${inlineCode(answer)}${doc ? ` ${link(docs[doc], page.docs[doc])}` : ''}</p></details>`).join('\n    ')}
  </section>
</main>
<footer class="site-footer">
  <div class="shell">
    <a class="wordmark" href="${sitePath(page.path)}">Moerise</a>
    <ul>${Object.entries(page.docs).map(([key, title]) => `<li>${link(docs[key], title)}</li>`).join('')}<li>${link(sitePath('llms.txt'), 'llms.txt')}</li></ul>
  </div>
</footer>
</body>
</html>
`;
}

function notFound() {
  return `<!doctype html>
<html lang="en">
${head('Page not found · 页面未找到 | Moerise')}
<body>
<header class="site-header"><div class="shell topbar">${brand(content.en)}</div></header>
<main class="shell not-found">
  <p class="platforms">404</p>
  <h1>Page not found <span lang="zh-Hans">页面未找到</span></h1>
  <div class="hero-actions">
    ${link(sitePath(), 'English homepage')}
    <a href="${sitePath('zh/')}" lang="zh-Hans">简体中文首页</a>
  </div>
</main>
</body>
</html>
`;
}

function sitemap() {
  return `<?xml version="1.0" encoding="UTF-8"?>
<urlset xmlns="http://www.sitemaps.org/schemas/sitemap/0.9" xmlns:xhtml="http://www.w3.org/1999/xhtml">
${pages.map(page => `  <url>
    <loc>${escape(absolute(page.path))}</loc>
${alternates.map(([lang, href]) => `    <xhtml:link rel="alternate" hreflang="${lang}" href="${escape(href)}"/>`).join('\n')}
  </url>`).join('\n')}
</urlset>
`;
}

function llms() {
  const en = content.en;
  const lines = [
    '# Moerise', '', `> ${en.description}`, '', en.lead, '',
    '## Core features and data',
    ...[...en.showcase, ...en.capabilities].map(([name, text]) => `- **${name}** — ${text}`), '',
    '## Install and deploy',
    ...en.setup.map(([name, text, labels], index) => `- **${name}** — ${text.replace('http://localhost:3000', 'the local web interface')} ${labels.map((label, item) => `[${label}](${install[index][item]})`).join(' · ')}`), '',
    '## Comparison',
    ...en.comparison.flatMap(([topic, ...cells]) => [`\n### ${topic}`, ...cells.map((cell, index) => `- **${products[index]}** — ${cell}`)]), '',
    '## Official links',
    `- [English homepage](${absolute()})`, `- [简体中文首页](${absolute('zh/')})`,
    `- [Source repository](${repository})`, `- [Latest release](${latest})`,
    ...Object.entries(en.docs).map(([key, title]) => `- [${title}](${docs[key]})`),
    `- [Official Moerise Skill](${skill})`, '',
  ];
  return lines.join('\n');
}

if (import.meta.main) {
  await rm(dist, { recursive: true, force: true });
  await mkdir(join(dist, 'assets'), { recursive: true });
  await mkdir(join(dist, 'zh'));
  for (const [directory, names] of [['../docs/assets/', assets], ['../web/src/', icons], ['./src/', localAssets]]) {
    for (const name of names) await cp(new URL(`${directory}${name}`, import.meta.url), join(dist, 'assets', name));
  }
  for (const page of pages) await writeFile(join(dist, page.path, 'index.html'), home(page));
  await writeFile(join(dist, '404.html'), notFound());
  await writeFile(join(dist, 'sitemap.xml'), sitemap());
  await writeFile(join(dist, 'llms.txt'), llms());
  console.log('Built site/dist');
}
