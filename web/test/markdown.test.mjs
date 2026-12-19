import assert from 'node:assert/strict';
import { after, before, test } from 'node:test';
import { performance } from 'node:perf_hooks';
import { readFileSync } from 'node:fs';
import { createMarkdownPreview, markdownPreviewScanner, matchWritingTags, renderMarkdown, safeLink, walkSummaryBody, writingTagContext } from '../src/markdown.js';

test('writing tags share Markdown boundaries and exclude the active token from deduplication', () => {
  const source = '#项目 #重复\n写作，#项尾：跟进 `#隐藏`';
  const from = source.indexOf('#项尾'), caret = from + '#项'.length;
  const active = writingTagContext(source, caret);
  assert.deepEqual(active, { from, to: from + '#项尾'.length, prefix: '项', used: new Set(['项目', '重复']) });
  assert.deepEqual(matchWritingTags(['子项目', '项目', '项尾', '专项'], active), ['项尾', '子项目', '专项']);
  assert.deepEqual(writingTagContext('#项', 2)?.used, new Set());
  assert.equal(writingTagContext('#', 1)?.prefix, '');
  for (const text of ['正文#项', '𠀀#项']) {
    assert.equal(writingTagContext(text, text.length)?.prefix, '项', text);
  }
  for (const text of ['abc#项', 'C#项', '123#项', '#a#项', '\\#项', 'https://example.org/#项', '[#项](https://example.org)',
    '`#项`', '前 `跨行\n#项 内联代码`', '```txt\n#项\n```', '> ```txt\n> #项\n> ```', '    #项', '# 标题 #项']) {
    assert.equal(writingTagContext(text, text.indexOf('#项') + '#项'.length), null, text);
  }
});

class Node {
  constructor(tag, text = '') { this.tag = tag; this.children = []; this.text = text; }
  addEventListener() {}
  setAttribute(name, value) { this[name] = value; }
  append(...nodes) { this.children.push(...nodes); }
  set textContent(text) { this.children = []; this.text = text; }
  get textContent() { return this.text + this.children.map(node => node.textContent).join(''); }
}

test('reading and preview share quotes, tasks, dividers, links and highlights', () => {
  const text = '  > 第一段\n  >\n   > 第二段\n\n- [ ] ==重读==\n  3. 第一条\n  7. 第二条\n\t\t- 第三层\n- [X] 摘录\n---\nhttps://example.org/(note)). www.example.org。\n文末#阅读\n`==字面==` \\==转义== == 空白==';
  const result = renderMarkdown(text, { tags: ['阅读'] });
  assert.deepEqual(elements(elements(result, 'blockquote')[0], 'p').map(node => node.textContent), ['第一段', '第二段']);
  assert.deepEqual(elements(result, 'li').filter(node => node.className === 'task-item').map(node => node['data-checked']), ['false', 'true']);
  const ordered = elements(result, 'ol')[0];
  assert.equal(ordered.start, 3);
  assert.equal(ordered.children[1].value, 7);
  assert.equal(elements(ordered.children[1], 'ul').length, 1);
  assert.deepEqual(elements(result, 'a').map(node => node.href), ['https://example.org/(note)', 'https://www.example.org/']);
  assert.deepEqual(elements(result, 'mark').map(node => node.textContent), ['重读']);
  assert.equal(elements(result, 'hr').length, 1);
  assert.equal(elements(result, 'span').at(-1).textContent, '#阅读');
  const tokens = [...createMarkdownPreview(text)()];
  assert.deepEqual(tokens.filter(token => token.checked !== undefined).map(token => token.checked), [false, true]);
  for (const kind of ['blockquote', 'hr', 'mark', 'a', 'tag']) assert.ok(tokens.some(token => token.kind === kind), kind);
});

const previousDocument = globalThis.document;
before(() => {
  globalThis.document = {
    createElement: tag => new Node(tag),
    createTextNode: text => new Node('#text', text),
    createDocumentFragment: () => new Node('#fragment'),
  };
});
after(() => {
  if (previousDocument === undefined) delete globalThis.document;
  else globalThis.document = previousDocument;
});

function elements(node, tag) {
  return [...(node.tag === tag ? [node] : []), ...node.children.flatMap(child => elements(child, tag))];
}

test('ordered lists keep their source numbers across paragraphs and explicit jumps', () => {
  const result = renderMarkdown('1. 第一项\n说明一\n2. 第二项\n说明二\n3. 第三项\n7. 跳号\n8. 下一项');
  assert.deepEqual(result.children.map(node => node.tag), ['ol', 'p', 'ol', 'p', 'ol']);
  const lists = elements(result, 'ol');
  assert.deepEqual(lists.map(list => list.start), [1, 2, 3]);
  assert.deepEqual(lists[2].children.map(item => item.value), [undefined, 7, undefined]);
});

test('nested list siblings keep their source indentation and stop at three levels', () => {
  const root = renderMarkdown('- 父\n    - 子一\n    - 子二\n      3. 孙一\n        4. 孙二\n        7. 孙三\n    - 子三').children[0];
  const children = elements(root.children[0], 'ul')[0].children;
  assert.deepEqual(children.map(node => node.children[0].textContent), ['子一', '子二', '子三']);
  const ordered = elements(children[1], 'ol');
  assert.equal(ordered.length, 1);
  assert.equal(ordered[0].start, 3);
  assert.deepEqual(ordered[0].children.map(node => node.value), [undefined, undefined, 7]);
});

test('bare links stop at Chinese punctuation and leave Markdown targets alone', () => {
  const input = '参见 https://example.org/notes。明天重读\n[label\ntext](https://example.test/a?q=https://other.test)\n参见 www.example.org/a;b?q=1,2。';
  assert.deepEqual(elements(renderMarkdown(input), 'a').map(node => node.href),
    ['https://example.org/notes', 'https://www.example.org/a;b?q=1,2']);
  assert.deepEqual([...createMarkdownPreview(input)()].filter(token => token.kind === 'a')
    .map(({ from, to }) => input.slice(from, to)), ['https://example.org/notes', 'www.example.org/a;b?q=1,2']);
});

test('reading matches the whole tag name before checking Core tags', () => {
  const content = '正文 #开发-新功能| 和 #开发，以及 #开发-新功能。';
  const preview = [...createMarkdownPreview(content)()].filter(token => token.kind === 'tag');
  assert.deepEqual(preview.map(({ from, to }) => content.slice(from, to)), ['#开发', '#开发-新功能']);
  assert.deepEqual(elements(renderMarkdown(content, { tags: ['开发'] }), 'span').map(node => node.textContent), ['#开发']);
  assert.deepEqual(elements(renderMarkdown(content, { tags: ['开发', '开发-新功能'] }), 'span')
    .map(node => node.textContent), ['#开发', '#开发-新功能']);
});

test('preview rejects invalid tag symbols and keeps Unicode tag names', () => {
  const text = '#abc$def #日记/🎨计划-2';
  const tags = [...createMarkdownPreview(text)()].filter(token => token.kind === 'tag');
  assert.deepEqual(tags.map(({ from, to }) => text.slice(from, to)), ['#日记/🎨计划-2']);
});

test('live preview shares reading syntax and retains source offsets in CRLF notes', () => {
  const text = [
    '# 标题 #普通', '> 引用 `跨行', '> 代码 #字面`', '- __粗__', '+ *斜*', '1. ~~删~~', '5. `code`',
    '~~~md', '**代码** #字面', '~~~', '```', '~~字面~~', '```',
    '正文 #开发 #想法/记录 [安全](https://example.com) [危险](javascript:bad) ![图片](https://example.com)',
    '转义 \\#不高亮 与 **未闭合',
  ].join('\r\n');
  const tokens = [...createMarkdownPreview(text)()];
  const blocks = tokens.filter(token => token.prefix !== undefined);
  assert.deepEqual(blocks.map(({ kind, from, prefix }) => [kind, text.slice(from, prefix)]), [
    ['h1', '# '], ['blockquote', '> '], ['blockquote', '> '], ['ul', '- '], ['ul', '+ '], ['ol', '1. '],
    ['ol', '5. '], ...Array.from({ length: 6 }, () => ['pre', '']),
  ]);
  assert.deepEqual(blocks.filter(token => token.fenceMarker).map(({ from, to }) => text.slice(from, to)),
    ['~~~md', '~~~', '```', '```']);
  const inline = tokens.filter(token => token.prefix === undefined);
  assert.deepEqual(inline.map(({ kind, from, to }) => [kind, text.slice(from, to)]), [
    ['code', '`跨行\r\n> 代码 #字面`'], ['strong', '__粗__'], ['em', '*斜*'], ['del', '~~删~~'],
    ['code', '`code`'], ['tag', '#开发'], ['tag', '#想法/记录'], ['a', '[安全](https://example.com)'],
  ]);
  for (const { kind, start, end } of inline) {
    if (start !== undefined) assert.ok(end > start, kind);
  }
  const note = { tags: ['普通', '字面', '开发', '想法/记录', '不高亮'] };
  const rendered = renderMarkdown(text, note);
  assert.deepEqual(rendered.children.map(node => node.tag), ['h1', 'blockquote', 'ul', 'ol', 'pre', 'pre', 'p']);
  assert.deepEqual(elements(rendered, 'code').map(node => node.textContent), ['跨行 代码 #字面', 'code', '**代码** #字面', '~~字面~~']);
  assert.deepEqual(elements(rendered, 'a').map(node => node.textContent), ['安全']);
  assert.deepEqual(elements(rendered, 'span').map(node => node.textContent), ['#开发', '#想法/记录']);
  for (const [tag, value] of [['strong', '粗'], ['em', '斜'], ['del', '删']]) {
    assert.deepEqual(elements(rendered, tag).map(node => node.textContent), [value]);
  }
});

test('a 64 KiB preview keeps fence state above the visible range and parses an unclosed long line', () => {
  const prefix = '```js\n' + '```text **not bold** #literal\n'.repeat(900) + '```\n';
  const tail = '\n\n5. **visible** #tag';
  const remaining = 64 * 1024 - Buffer.byteLength(prefix + tail);
  const text = prefix + '[word '.repeat(Math.floor(remaining / 6)) + 'x'.repeat(remaining % 6) + tail;
  const started = performance.now();
  const preview = createMarkdownPreview(text);
  assert.equal(Buffer.byteLength(text), 64 * 1024);
  assert.deepEqual([...preview(13_000, 13_030)].map(token => token.kind), ['pre', 'pre']);
  assert.deepEqual([...preview(prefix.length, text.length - tail.length)], []);
  assert.deepEqual([...preview(text.lastIndexOf('5.'), text.length)].map(token => token.kind), ['ol', 'strong', 'tag']);
  assert.ok(performance.now() - started < 1000);
});

test('visible rows reuse inline results through edits in a long paragraph with cross-line code', () => {
  const scan = markdownPreviewScanner();
  const top = '正文 *斜体* #开发\n'.repeat(28);
  const code = '`代码\n**字面** #保护\n结束`';
  const tail = ' 正文 **段内加粗** 和 `文本` #开发。\n'.repeat(1300);
  const started = performance.now();
  for (let index = 0; index < 20; index++) {
    const text = `${index} ${top}${code}${tail}`;
    const from = text.indexOf('**字面**');
    const preview = scan(text);
    const tokens = [...preview(from, from + 2)];
    assert.deepEqual(tokens.map(token => [token.kind, text.slice(token.from, token.to)]), [['code', code]]);
    assert.equal([...preview(0, top.length)].filter(token => token.kind === 'em').length, 28);
  }
  assert.ok(performance.now() - started < 400);
});

const shared = JSON.parse(readFileSync(new URL('../../mobile/core/markdown/src/test/resources/note-presentation.json', import.meta.url)));
for (const sample of shared) test(`shared reading contract: ${sample.name}`, () => {
  const renderedTags = new Set();
  const result = renderMarkdown('甲'.repeat(sample.repeatPrefix || 0) + sample.content, sample, { renderedTags, onTag: () => {} });
  assert.deepEqual([...renderedTags], sample.inline);
  assert.deepEqual([...new Set(sample.tags)].filter(tag => !renderedTags.has(tag)), sample.footer);
  assert.deepEqual(elements(result, 'button').map(node => node.textContent), sample.inline.map(tag => `#${tag}`));
  if (sample.blocks) assert.deepEqual(result.children.map(node => [node.tag, node.textContent]), sample.blocks);
  if (sample.repeatPrefix) assert.deepEqual(elements(result, 'code').map(node => node.textContent), ['代码 #日记 结束']);
});

const summaries = JSON.parse(readFileSync(new URL('../../mobile/core/markdown/src/test/resources/walk-summary.json', import.meta.url)));
for (const sample of summaries) test(`shared walk summary: ${sample.name}`, () => {
  assert.equal(walkSummaryBody(sample.content, sample.tags), sample.summary);
});

test('walk summary scans a 48 KB line of unclosed delimiters within the local budget', () => {
  const body = `${'**word '.repeat(6900)}end`;
  const started = performance.now();
  assert.equal(walkSummaryBody(`${body}\n#日记`, ['日记']), body);
  assert.ok(performance.now() - started < 1000);
});

const note = {
  name: 'memos/parent',
  attachments: [
    { name: 'attachments/a', type: 'application/pdf', content_url: '/api/app/v1/notes/parent/attachments/a/content' },
    { name: 'attachments/pic', type: 'image/png', content_url: '/api/app/v1/notes/parent/attachments/pic/content' },
    { name: 'attachments/svg', type: 'image/svg+xml', content_url: '/api/app/v1/notes/parent/attachments/svg/content' },
    { name: 'attachments/other', type: 'image/png', content_url: '/api/app/v1/notes/another/attachments/other/content' },
    { name: 'attachments/external', type: 'image/png', content_url: 'https://untrusted.test/image.png' },
  ],
};

test('preserves supported Markdown blocks, inline delimiters and literal untrusted content', () => {
  const result = renderMarkdown([
    '# Heading **bold**', '', '> quote *em*', '', '- __strong__', '- ~~deleted~~', '',
    '1. ordered', '2. ``code``', '', '```js', '<script>raw()</script>', '```', '',
    '**outer ~~inner~~** [site](https://example.test/a?q=1) [mail](mailto:a@example.test)',
    '[local](/notes/abc) [anchor](#section) ![remote](https://example.test/image.png)',
    '<script>untrusted()</script> [bad](javascript:alert(1))',
  ].join('\r\n'));
  assert.equal(elements(result, 'h1')[0].textContent, 'Heading bold');
  assert.equal(elements(result, 'blockquote')[0].textContent, 'quote em');
  assert.equal(elements(result, 'ul')[0].textContent, 'strongdeleted');
  assert.equal(elements(result, 'ol')[0].textContent, 'orderedcode');
  assert.equal(elements(result, 'pre')[0].textContent, '<script>raw()</script>');
  assert.deepEqual(elements(result, 'strong').map(node => node.textContent), ['bold', 'strong', 'outer inner']);
  assert.deepEqual(elements(result, 'del').map(node => node.textContent), ['deleted', 'inner']);
  assert.equal(elements(result, 'em')[0].textContent, 'em');
  assert.deepEqual(elements(result, 'code').map(node => node.textContent), ['code', '<script>raw()</script>']);
  const links = elements(result, 'a');
  assert.deepEqual(links.map(node => node.href), ['https://example.test/a?q=1', 'mailto:a@example.test', '/notes/abc', '#section']);
  assert.equal(links[0].target, '_blank');
  assert.ok(links.every(link => link.rel === 'noopener noreferrer'));
  assert.equal(elements(result, 'img').length, 0);
  assert.equal(elements(result, 'script').length, 0);
  assert.match(result.textContent, /!\[remote\]\(https:\/\/example\.test\/image\.png\)/);
  assert.match(result.textContent, /\[bad\]\(javascript:alert\(1\)\)/);
});

test('shows recognized inline tags while preserving Markdown headings and literal markers', () => {
  const result = renderMarkdown([
    '正文 #阅读 和 #工作/计划。',
    '',
    '#阅读 #阅读',
    '',
    '# 阅读',
    '',
    '## 标题',
    '',
    '`#阅读` \\#阅读 [#阅读](https://example.test/#阅读) https://example.test/#阅读',
    '',
    '```text',
    '#阅读',
    '```',
    '',
    '    #阅读',
    '',
    '[#阅读][reference] <span data-tag="#阅读">字面值</span>',
    '',
    '#工作/计划/后续 #未知',
  ].join('\n'), { tags: ['阅读', '工作/计划', '阅读'] });
  assert.equal(elements(result, 'p')[0].textContent, '正文 #阅读 和 #工作/计划。');
  assert.equal(elements(result, 'h1')[0].textContent, '阅读');
  assert.equal(elements(result, 'h2')[0].textContent, '标题');
  assert.equal(elements(result, 'pre')[0].textContent, '#阅读');
  assert.match(result.textContent, /\\#阅读/);
  assert.match(result.textContent, /https:\/\/example.test\/#阅读/);
  assert.match(result.textContent, /#工作\/计划\/后续 #未知/);
  assert.match(result.textContent, /    #阅读/);
  assert.match(result.textContent, /\[#阅读\]\[reference\]/);
  assert.match(result.textContent, /data-tag="#阅读"/);
  assert.equal(elements(result, 'a')[0].textContent, '#阅读');
  assert.equal(elements(result, 'p').length, 5);
});

test('resolves native links and raster images through the parent attachment map in every block', () => {
  const result = renderMarkdown([
    '# [资料](/file/attachments/a/report.pdf)',
    '> ![图片](/file/attachments/pic/%E5%9B%BE%E7%89%87.png)',
    '- **[nested](/file/attachments/a/report.pdf?download=1)**',
    '',
    '[image link](/file/attachments/pic/image.png)',
    '[protected](/api/app/v1/notes/parent/attachments/a/content)',
    '![protected image](/api/app/v1/notes/parent/attachments/pic/content)',
    '`[code](/file/attachments/a/report.pdf)`',
  ].join('\n'), note);
  assert.deepEqual(elements(result, 'a').map(node => node.href), [
    note.attachments[0].content_url, note.attachments[0].content_url,
    note.attachments[1].content_url, note.attachments[0].content_url,
  ]);
  const images = elements(result, 'img');
  assert.deepEqual(images.map(node => node.src), [note.attachments[1].content_url, note.attachments[1].content_url]);
  assert.deepEqual(images.map(node => node.alt), ['图片', 'protected image']);
  assert.ok(images.every(image => image.loading === 'lazy'));
  assert.equal(elements(result, 'code')[0].textContent, '[code](/file/attachments/a/report.pdf)');
});

test('unmapped or invalid local attachments stay literal and cannot create links or image requests', () => {
  const text = [
    '[missing](/file/attachments/missing/report.pdf)',
    '![other](/file/attachments/other/private.png)',
    '[external](/file/attachments/external/image.png)',
    '![svg](/file/attachments/svg/image.svg)',
    '![pdf](/file/attachments/a/report.pdf)',
    '[foreign](/api/app/v1/notes/another/attachments/a/content)',
    '[unknown](/api/app/v1/notes/parent/attachments/missing/content)',
    '[malformed](/file/attachments/a/extra/file.pdf)',
    '[traversal](/file/attachments/missing/../../settings)',
    '[encoded traversal](/file/attachments/missing/%2e%2e/%2e%2e/settings)',
    '[encoded missing](/file%2Fattachments%2Fmissing/file.pdf)',
    '![remote](https://example.test/image.png)',
    '[unsafe](javascript:alert(1))',
  ].join(' ');
  const result = renderMarkdown(text, note);
  assert.equal(result.textContent, text);
  assert.equal(elements(result, 'a').length, 0);
  assert.equal(elements(result, 'img').length, 0);
  for (const parent of [undefined, { name: 'memos/parent' }, { ...note, name: 'memos/foreign' }]) {
    const raw = '[资料](/file/attachments/a/report.pdf) ![图片](/file/attachments/pic/image.png)';
    const withoutMap = renderMarkdown(raw, parent);
    assert.equal(withoutMap.textContent, raw);
    assert.equal(elements(withoutMap, 'a').length + elements(withoutMap, 'img').length, 0);
  }
  const unnamed = renderMarkdown('[missing](/file/attachments/a/report.pdf)', {
    attachments: [{ name: 'attachments/a', content_url: '/api/app/v1/notes/undefined/attachments/a/content' }],
  });
  assert.equal(elements(unnamed, 'a').length, 0);
  for (const value of ['javascript:alert(1)', 'data:text/html,x', '//evil.test', '/\\evil.test', 'java\nscript:x', 'java%73cript:x']) {
    assert.equal(safeLink(value), null, value);
  }
});

test('inline delimiters retain unmatched backticks as literal text', () => {
  const cases = [
    ['[[label](https://example.test)', '[label', 'a'],
    ['***bold**', '*bold', 'strong'],
    ['**em*', '*em', 'em'],
    ['``code`', '``code`', null],
    ['`code``', '`code``', null],
    ['*** ___ ~~~ []() ` `', '*** ___ ~~~ []()  ', 'code'],
    ['[label\ntext](https://example.test)', '[label\ntext](https://example.test)', null],
    ['[bad](https://example.test/a b)', '[bad](https://example.test/a b)', null],
  ];
  for (const [input, output, tag] of cases) {
    const result = renderMarkdown(input);
    assert.equal(result.textContent, output, input);
    if (tag) assert.equal(elements(result, tag).length, 1, input);
    else assert.equal(elements(result, 'a').length + elements(result, 'code').length, 0, input);
  }
});

test('64 KiB of ASCII with a tag renders within a linear scan budget', { timeout: 5_000 }, () => {
  const suffix = ' custom+scheme://example.test/#日记 #日记';
  const input = 'A'.repeat(65_536 - Buffer.byteLength(suffix)) + suffix;
  const start = performance.now();
  const result = renderMarkdown(input, { tags: ['日记'] }, { onTag: () => {} });
  assert.ok(performance.now() - start < 1_000);
  assert.equal(result.textContent, input);
  assert.deepEqual(elements(result, 'button').map(node => node.textContent), ['#日记']);
});

test('64 KiB unclosed inline inputs render within a linear scan budget', { timeout: 5_000 }, () => {
  renderMarkdown('[warmup](https://example.test)');
  const inputs = [
    '['.repeat(65_536),
    '!['.repeat(32_768),
    '['.repeat(32_768) + '](' + 'x'.repeat(32_766),
    'prefix ' + '`'.repeat(65_529),
  ];
  for (const input of inputs) {
    assert.equal(Buffer.byteLength(input), 65_536);
    const start = performance.now();
    const result = renderMarkdown(input);
    const elapsed = performance.now() - start;
    assert.equal(result.textContent, input);
    assert.ok(elapsed < 1_000, `64 KiB rendering took ${elapsed.toFixed(1)} ms`);
  }
});
