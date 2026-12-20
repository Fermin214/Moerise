import { cp, mkdir, readFile, readdir, rm, writeFile } from 'node:fs/promises';
import { createHash } from 'node:crypto';
import { basename } from 'node:path';
import { brotliCompress, constants, gzip } from 'node:zlib';
import { promisify } from 'node:util';
import { fileURLToPath } from 'node:url';
import { build } from 'esbuild';

const source = fileURLToPath(new URL('./src/', import.meta.url));
const output = fileURLToPath(new URL('./dist/', import.meta.url));
await rm(output, { recursive: true, force: true });
await mkdir(output, { recursive: true });
const vendors = ['cm-vendor.js', 'md-vendor.js', 'qr-vendor.js'];
await cp(source, output, { recursive: true, filter: path => ![...vendors, 'QR-CODE-LICENSE'].includes(basename(path)) });
let html = await readFile(`${output}/index.html`, 'utf8');
const pkg = JSON.parse(await readFile(new URL('./package.json', import.meta.url), 'utf8'));
html = html.replace('</head>', `  <meta name="moerise-version" content="${pkg.version}">\n</head>`);
const modules = new Map();
for (const name of (await readdir(source)).filter(name => name.endsWith('.js') && ![...vendors, 'sw.js'].includes(name)).sort()) {
  modules.set(name, await readFile(`${source}/${name}`, 'utf8'));
}
let shimmedStyles = false;
const editor = await build({
  entryPoints: [`${source}/cm-vendor.js`],
  bundle: true, format: 'esm', minify: true, write: false, metafile: true,
  plugins: [{
    name: 'static-editor-styles',
    setup({ onLoad }) {
      onLoad({ filter: /[\\/]style-mod[\\/]src[\\/]style-mod\.js$/ }, async ({ path }) => {
        const source = await readFile(path, 'utf8');
        const mount = /static mount\(root, modules, options\) \{[\s\S]*?\n  \}/;
        if (!mount.test(source)) throw new Error('Unrecognized style-mod mount implementation');
        shimmedStyles = true;
        return { contents: source.replace(mount, 'static mount() {}') };
      });
    },
  }],
});
if (!shimmedStyles) throw new Error('CodeMirror must use static styles');
const markdown = await build({ entryPoints: [`${source}/md-vendor.js`], bundle: true, format: 'esm', minify: true, write: false, metafile: true });
for (const [name, bundle] of [['cm-editor.js', editor], ['md-vendor.js', markdown]]) {
  const packages = new Set(Object.keys(bundle.metafile.inputs).flatMap(path => {
    const match = /^(.*node_modules\/(?:@[^/]+\/)?[^/]+)\//.exec(path);
    return match ? [match[1]] : [];
  }));
  const licenses = await Promise.all([...packages].sort().map(async path => {
    const files = (await readdir(path)).filter(name => /^licen[cs]e(?:[.-]|$)/i.test(name)).sort();
    if (!files.length) throw new Error(`Missing license: ${path}`);
    return Promise.all(files.map(file => readFile(`${path}/${file}`, 'utf8')));
  }));
  modules.set(name, bundle.outputFiles[0].text + licenses.flat().map(text => `\n/*! ${text.trim()} */\n`).join(''));
}
const qr = await build({ entryPoints: [`${source}/qr-vendor.js`], bundle: true, format: 'esm', minify: true, write: false });
const qrLicense = await readFile(`${source}/QR-CODE-LICENSE`, 'utf8');
modules.set('qr-code.js', `${qr.outputFiles[0].text}
/*! ${qrLicense.trim()} */
`);
const styles = await readFile(`${source}/styles.css`, 'utf8');
const layerOrder = styles.match(/^@layer [^;{]+;$/m)?.[0] || '';
const imports = /^@import url\('\/([a-z-]+\.css)'\)(?: layer\(([a-z-]+)\))?;$/gm;
const combined = [layerOrder];
for (const match of styles.matchAll(imports)) {
  const body = await readFile(`${source}/${match[1]}`, 'utf8');
  combined.push(match[2] ? `@layer ${match[2]} {\n${body}\n}` : body);
}
combined.push(styles.replace(imports, '').replace(layerOrder, ''));
const contents = new Map([
  ['index.html', html], ['styles.css', combined.join('\n') + '\n'],
  ...modules, ['favicon.svg', await readFile(`${source}/favicon.svg`, 'utf8')],
]);
const stableFiles = new Set(['index.html', 'manifest.webmanifest', 'icon-192.png', 'icon-512.png', 'sw.js']);
for (const name of stableFiles) {
  if (!contents.has(name)) contents.set(name, await readFile(`${source}/${name}`));
}
const hash = createHash('sha256');
hash.update(await readFile(fileURLToPath(import.meta.url)));
for (const [name, body] of contents) hash.update(name + '\0').update(body).update('\0');
const version = hash.digest('hex').slice(0, 20);
const versioned = name => name.replace(/(\.[a-z]+)$/, `.${version}$1`);
const preload = new Set();
function dependencies(name) {
  for (const match of modules.get(name).matchAll(/\b(?:from\s+|import\s+)['"]\.\/([a-z][a-z0-9-]*\.js)['"]/g)) {
    if (preload.has(match[1])) continue;
    preload.add(match[1]); dependencies(match[1]);
  }
}
const scripts = [...html.matchAll(/<script\b[^>]*\bsrc="\/([^"/]+\.js)"/g)]
  .map(([, name]) => name).filter(name => modules.has(name));
for (const name of scripts) dependencies(name);
html = html.replace(/\b(href|src)="\/([^"/]+)"/g, (match, attribute, name) =>
  contents.has(name) && !stableFiles.has(name) ? `${attribute}="/${versioned(name)}"` : match);
html = html.replace('</head>', [...preload].map(name =>
  `  <link rel="modulepreload" href="/${versioned(name)}">`).join('\n') + '\n</head>');
contents.set('index.html', html);
const core = new Set(['styles.css', ...scripts, ...preload]);
const assetPaths = names => JSON.stringify([...names].map(name => `/${versioned(name)}`));
contents.set('sw.js', contents.get('sw.js').toString()
  .replace('__SHELL_VERSION__', JSON.stringify(version))
  .replace('__SHELL_CORE__', assetPaths(core)));
const compressBrotli = promisify(brotliCompress), compressGzip = promisify(gzip);
await Promise.all([...contents].map(async ([name, content]) => {
  if (name.endsWith('.js')) {
    content = content.replace(/(['"])\.\/([a-z][a-z0-9-]*\.js)\1/g,
      (_, quote, dependency) => `${quote}./${versioned(dependency)}${quote}`);
  }
  const body = Buffer.from(content);
  const [br, gz] = await Promise.all([
    compressBrotli(body, { params: { [constants.BROTLI_PARAM_QUALITY]: 11 } }),
    compressGzip(body, { level: 9 }),
  ]);
  const names = stableFiles.has(name) ? [name] : [name, versioned(name)];
  await Promise.all(names.flatMap(file => [
    writeFile(`${output}/${file}`, body), writeFile(`${output}/${file}.br`, br), writeFile(`${output}/${file}.gz`, gz),
  ]));
}));
await writeFile(`${output}/.keep`, '');
console.log('Web built: web/dist');
