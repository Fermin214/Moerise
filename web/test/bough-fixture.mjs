const groups = ['season:spring', 'season:autumn'];
const years = [2023, 2026];
const seeded = (x, y, t, angle) => ({ x, y, t, angle });

export function boughFixture(status = 'ready') {
  const data = { status, algorithm: 'bough-v1', projection_revision: 3,
    layout_version: status === 'disabled' ? '' : 'a'.repeat(64), layout_frame: status === 'disabled' ? '' : 'b'.repeat(64),
    points: [], branches: [], moss: [], labels: [], years: [], links: [] };
  if (status === 'disabled') return { ...data, disabled_reason: 'stargazing' };
  data.grouping = 'seasons';
  if (status === 'empty') return data;
  const makePoint = (index, x, y, groupIndex, lod, excerpt) => ({
    name: `memos/n${index}`, source_hash: `hash-${index}`, x, y, group_id: groups[groupIndex],
    year: years[groupIndex], month: groupIndex === 0 ? 4 : 10, lod, kind: index < 2 ? 'blossom' : 'bud',
    rotation: .2, out_angle: -1.1, size: index < 2 ? 18 : 9, birth: .7, sprite: index, word_count: 20,
    tags: [`#tag${index}`], excerpt, create_time: `${years[groupIndex]}-04-15T10:00:00Z`,
  });
  return { ...data, years, bounds: { min_x: -260, max_x: 240, min_y: -420, max_y: 40 },
    points: [
      makePoint(0, -150, -250, 0, 0, '<img src=x onerror=window.boughInjected=1>'),
      makePoint(1, 140, -210, 1, 2, '跨年回响的正文'),
      makePoint(2, -210, -150, 0, 2, '近景梅蕾'),
      makePoint(3, 220, -320, 1, 0, '另一年'),
    ],
    branches: [
      { id: 'trunk', group_id: 'trunk', year: 2023, depth: 0, w0: 26, w1: 6, skeleton: true, birth_start: 0,
        birth_end: .22, seed: 44, points: [seeded(25, 4, 0, -1.7), seeded(-15, -78, .31, -1.3),
          { ...seeded(20, -150, .6, -1.4), joint: true }, seeded(10, -220, 1, -1.55)] },
      ...groups.map((id, index) => ({
        id, group_id: id, year: years[index], depth: 2, w0: 9, w1: .6, birth_start: .28, birth_end: .55, seed: index + 8,
        points: [seeded(14, -145, 0, -1.6), seeded(index ? 134 : -125, -185, .51, -1.2),
          seeded(index ? 220 : -220, index ? -320 : -275, 1, -1.7)],
      })),
    ],
    moss: [{ x: 12, y: -145, rx: 2.4, ry: 1, rot: .1, year: 2023, birth: .18 }],
    labels: [{ id: groups[0], label: '春', count: 2, x: -125, y: -310, birth: .4 },
      { id: groups[1], label: '秋', count: 2, x: 115, y: -345, birth: .4 }],
    links: [{ source: 'memos/n0', target: 'memos/n1', weight: .85 }] };
}
