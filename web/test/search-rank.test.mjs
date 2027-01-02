import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { rankDirectNotes } from '../src/search-rank.js';

const fixture = JSON.parse(
  readFileSync(new URL('../../mobile/core/markdown/src/test/resources/search-ranking.json', import.meta.url), 'utf8'),
);

for (const tc of fixture.cases) {
  test(`shared direct search ranking: ${tc.name}`, () => {
    const got = rankDirectNotes(tc.query, tc.notes).map(note => note.name);
    assert.deepEqual(got, tc.expected);
  });
}
