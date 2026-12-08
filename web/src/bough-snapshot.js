const resource = /^memos\/[A-Za-z0-9_-]+$/;
const digest = /^[a-f0-9]{64}$/;
const finite = (object, keys) => object && keys.every(key => Number.isFinite(object[key]));
const unit = value => Number.isFinite(value) && value >= 0 && value <= 1;

export function validMap(data) {
  if (!data || data.algorithm !== 'bough-v1' || !['ready', 'empty', 'disabled'].includes(data.status) ||
      !Number.isSafeInteger(data.projection_revision) || data.projection_revision < 0 ||
      !['years', 'branches', 'moss', 'labels', 'points', 'links'].every(key => Array.isArray(data[key]))) return false;
  const { status, years, branches, moss, labels, points, links, bounds } = data;
  if (status === 'disabled') {
    return data.disabled_reason === 'stargazing' && data.layout_version === '' && data.layout_frame === '' &&
      !bounds && ![years, branches, moss, labels, points, links].some(items => items.length);
  }
  if (!digest.test(data.layout_version) || !digest.test(data.layout_frame) ||
      !['tags', 'seasons'].includes(data.grouping) || data.disabled_reason !== undefined) return false;
  if (status === 'empty') return !bounds && ![years, branches, moss, labels, points, links].some(items => items.length);
  if (!points.length || !branches.length || !labels.length || !years.length ||
      !finite(bounds, ['min_x', 'max_x', 'min_y', 'max_y']) || bounds.min_x >= bounds.max_x || bounds.min_y >= bounds.max_y ||
      years.some((year, index) => !Number.isInteger(year) || (index > 0 && year <= years[index - 1]))) return false;
  const groups = new Set(labels.map(label => label?.id));
  if (groups.size !== labels.length || labels.some(label => !finite(label, ['x', 'y']) ||
      typeof label.id !== 'string' || typeof label.label !== 'string' || !Number.isInteger(label.count) || label.count < 1 || !unit(label.birth))) return false;
  if (branches.some(branch => !finite(branch, ['w0', 'w1', 'seed']) || ![0, 1, 2, 3].includes(branch.depth) ||
      typeof branch.id !== 'string' || !(groups.has(branch.group_id) || branch.group_id === 'trunk') || !years.includes(branch.year) ||
      branch.w0 <= 0 || branch.w1 <= 0 || !unit(branch.birth_start) || !unit(branch.birth_end) || branch.birth_end <= branch.birth_start ||
      !Array.isArray(branch.points) || branch.points.length < 2 ||
      branch.points.some(point => !finite(point, ['x', 'y', 'angle']) || !unit(point.t)))) return false;
  if (moss.some(item => !finite(item, ['x', 'y', 'rx', 'ry', 'rot']) || item.rx <= 0 || item.ry <= 0 || !unit(item.birth))) return false;
  const names = new Map();
  for (const point of points) {
    if (!finite(point, ['x', 'y', 'out_angle', 'rotation', 'size']) || !resource.test(point.name) || names.has(point.name) ||
        !['bud', 'red_bud', 'blossom'].includes(point.kind) || ![0, 1, 2].includes(point.lod) || point.size <= 0 ||
        !groups.has(point.group_id) || !years.includes(point.year) || !Number.isInteger(point.sprite) || point.sprite < 0 ||
        !Number.isInteger(point.month) || point.month < 1 || point.month > 12 || !unit(point.birth) ||
        !Number.isInteger(point.word_count) || point.word_count < 0 || typeof point.source_hash !== 'string' || !point.source_hash ||
        !Array.isArray(point.tags) || point.tags.some(tag => typeof tag !== 'string') ||
        (point.excerpt !== undefined && typeof point.excerpt !== 'string') ||
        (point.create_time !== undefined && typeof point.create_time !== 'string')) return false;
    names.set(point.name, point.group_id);
  }
  const degrees = new Map(), edges = new Set();
  for (const link of links) {
    if (!link || !names.has(link.source) || !names.has(link.target) || names.get(link.source) === names.get(link.target) ||
        !(link.weight >= .60 && link.weight <= 1)) return false;
    const pair = [link.source, link.target].sort().join('|');
    if (edges.has(pair)) return false;
    edges.add(pair);
    for (const name of [link.source, link.target]) {
      const degree = (degrees.get(name) || 0) + 1;
      if (degree > 2) return false;
      degrees.set(name, degree);
    }
  }
  return true;
}
