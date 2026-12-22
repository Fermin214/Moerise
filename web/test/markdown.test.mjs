import assert from 'node:assert/strict';
import { after, before, test } from 'node:test';
import { performance } from 'node:perf_hooks';
import { readFileSync } from 'node:fs';
import { GFM, parser } from '@lezer/markdown';
import { flipTaskAtOffset, markdownTags, matchWritingTags, renderMarkdown, safeLink, walkSummaryBody } from '../src/markdown.js';
import { continueWriting, initialEditorSelection, normalizeWritingPrefix, toggleQuoteLines, writingTagContext } from '../src/writing-markdown.js';

const markdown = parser.configure(GFM);
const tagContext = (text, caret) => writingTagContext(text, caret, markdown.parse(text));

test('writing tags share Markdown boundaries and exclude the active token from deduplication', () => {
  const source = '#项目 #重复\n写作，#项尾：跟进 `#隐藏`';
  const from = source.indexOf('#项尾'), caret = from + '#项'.length;
  const active = tagContext(source, caret);
  assert.deepEqual(active, { from, to: from + '#项尾'.length, prefix: '项', used: new Set(['项目', '重复']) });
  assert.deepEqual(matchWritingTags(['子项目', '项目', '项尾', '专项'], active), ['项尾', '子项目', '专项']);
  assert.deepEqual(tagContext('#项', 2)?.used, new Set());
  assert.equal(tagContext('#', 1)?.prefix, '');
  for (const text of ['正文#项', '𠀀#项']) {
    assert.equal(tagContext(text, text.length)?.prefix, '项', text);
  }
  for (const text of ['abc#项', 'C#项', '123#项', '#a#项', '\\#项', 'https://example.org/#项', '[#项](https://example.org)',
    '`#项`', '前 `跨行\n#项 内联代码`', '```txt\n#项\n```', '> ```txt\n> #项\n> ```', '    #项', '# 标题 #项']) {
    assert.equal(tagContext(text, text.indexOf('#项') + '#项'.length), null, text);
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

test('CommonMark nests lists and keeps separate quote paragraphs', () => {
  const result = renderMarkdown('  > 第一段\n  >\n   > 第二段\n\n- 父\n\n  3. 子一\n  7. 子二\n     - 孙\n\n---');
  assert.deepEqual(elements(elements(result, 'blockquote')[0], 'p').map(node => node.textContent), ['第一段', '第二段']);
  const ordered = elements(result, 'ol')[0];
  assert.equal(ordered.start, 3);
  assert.deepEqual(ordered.children.map(node => node.textContent), ['子一', '子二孙']);
  assert.equal(elements(ordered.children[1], 'ul').length, 1);
  assert.equal(elements(result, 'hr').length, 1);
});

test('task offsets address the original checkbox after tags, CRLF, nesting and literal code', () => {
  const source = '#收藏\r\n\r\n𠀀 #阅读\r\n\r\n- [ ] 文中 [ ]\r\n  - [X] 子项\r\n\r\n> - [ ] 引用\r\n\r\n```\r\n- [ ] 字面\r\n```';
  const result = renderMarkdown(source, { tags: ['收藏', '阅读'] }, { onToggleTask() {} });
  const tasks = elements(result, 'button');
  assert.deepEqual(tasks.map(box => [box['aria-checked'], box.disabled]), [['false', false], ['true', false], ['false', false]]);
  const offsets = tasks.map(box => Number(box['data-task-offset']));
  assert.deepEqual(offsets, ['[ ] 文', '[X] 子', '[ ] 引'].map(mark => source.indexOf(mark) + 1));
  const flipped = offsets.reduce(flipTaskAtOffset, source);
  assert.equal(flipped, source.replace('[ ] 文', '[x] 文').replace('[X] 子', '[ ] 子').replace('[ ] 引', '[x] 引'));
  assert.equal(flipTaskAtOffset(source, 0), null);
  assert.ok(elements(renderMarkdown(source, { tags: ['收藏'] }), 'button').every(box => box.disabled));
});

test('links stop at Chinese punctuation and highlights respect Markdown escapes and code', () => {
  const input = '参见 https://example.org/notes。明天重读\n[label\ntext](https://example.test/a?q=https://other.test)\n参见 www.example.org/a;b?q=1,2。\n==重读==，`==字面==`，\\==转义==，== 空白==';
  const result = renderMarkdown(input);
  assert.deepEqual(elements(result, 'a').map(node => node.href),
    ['https://example.org/notes', 'https://example.test/a?q=https://other.test', 'http://www.example.org/a;b?q=1,2']);
  assert.match(result.textContent, /notes。明天重读/);
  assert.deepEqual(elements(result, 'mark').map(node => node.textContent), ['重读']);
});

test('tags follow Markdown protection and preserve parent paths and Unicode names', () => {
  const text = '#abc$def #日记/🎨计划-2\n# 标题 #标题\nC# issue#123 #a#b [#链接](https://example.org) `#代码` 正文#开发';
  assert.deepEqual(markdownTags(text), ['日记', '日记/🎨计划-2', '开发']);
  const content = '正文 #开发-新功能| 和 #开发，以及 #开发-新功能。';
  assert.deepEqual(elements(renderMarkdown(content, { tags: ['开发'] }), 'span').map(node => node.textContent), ['#开发']);
});

test('initial caret skips trailing tag-only lines but leaves inline tags in place', () => {
  for (const [text, caret] of [['正文\n\n#阅读 #想法\n', 2], ['正文 #阅读', 6], ['#阅读', 3], ['正文\n\n    #代码', 11]]) {
    assert.equal(initialEditorSelection(text, markdown.parse(text)), caret, text);
  }
});

test('writing continues and exits prefixes, normalizes input, and toggles multiline quotes', () => {
  for (const [line, insert] of [['> 文', '\n> '], ['  - [x] 文', '\n  - [ ] '], ['* 文', '\n* '], ['9. 文', '\n10. '], ['- [ ] ', ''], ['原文', null]]) {
    assert.equal(continueWriting(line), insert);
  }
  assert.equal(normalizeWritingPrefix('》'), '> ');
  assert.equal(normalizeWritingPrefix('- []'), '- [ ] ');
  assert.equal(normalizeWritingPrefix('- 【】'), '- [ ] ');
  assert.deepEqual(toggleQuoteLines('', 0, 0), { from: 0, to: 0, insert: '> ', anchor: 2, head: 2 });
  assert.deepEqual(toggleQuoteLines('第一段\n\n第二段', 0, 8), {
    from: 0, to: 8, insert: '> 第一段\n>\n> 第二段', anchor: 2, head: 13,
  });
  assert.deepEqual(toggleQuoteLines('甲\n\n乙', 5, 0), { from: 0, to: 4, insert: '> 甲\n>\n> 乙', anchor: 10, head: 2 });
  assert.deepEqual(toggleQuoteLines('> 甲\n>\n> 乙', 10, 2), { from: 0, to: 9, insert: '甲\n\n乙', anchor: 5, head: 0 });
  assert.equal(toggleQuoteLines('    代码', 6, 6).insert, '>     代码');
  assert.deepEqual(toggleQuoteLines('> 第一段\n>\n> 第二段', 2, 13), {
    from: 0, to: 13, insert: '第一段\n\n第二段', anchor: 0, head: 8,
  });
  const mixed = '> 原有引用\n\n普通正文';
  const nested = toggleQuoteLines(mixed, 0, mixed.length);
  assert.equal(nested.insert, '> > 原有引用\n>\n> 普通正文');
  assert.equal(toggleQuoteLines(nested.insert, nested.anchor, nested.head).insert, mixed);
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
  assert.match(result.textContent, /#阅读/);
  assert.match(result.textContent, /https:\/\/example.test\/#阅读/);
  assert.match(result.textContent, /#工作\/计划\/后续 #未知/);
  assert.ok(elements(result, 'pre').some(node => node.textContent === '#阅读'));
  assert.match(result.textContent, /\[#阅读\]\[reference\]/);
  assert.match(result.textContent, /data-tag="#阅读"/);
  assert.equal(elements(result, 'a')[0].textContent, '#阅读');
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
    ['[label\ntext](https://example.test)', 'label\ntext', 'a'],
    ['[bad](https://example.test/a b)', '[bad](https://example.test/a b)', 'a'],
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

test('64 KiB unclosed inline inputs remain literal', { timeout: 5_000 }, () => {
  const inputs = [
    '['.repeat(65_536),
    '!['.repeat(32_768),
    '['.repeat(32_768) + '](' + 'x'.repeat(32_766),
    'prefix ' + '`'.repeat(65_529),
  ];
  for (const input of inputs) {
    assert.equal(Buffer.byteLength(input), 65_536);
    assert.equal(renderMarkdown(input).textContent, input);
  }
});
