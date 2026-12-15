import { buildPipelineGroups, bucketKey, groupByBucket } from './explorer.groups';
import {
  availableTags,
  defaultsFor,
  defaultTagKeys,
  effectiveTags,
  matchesTags,
  tagKey,
  emptyPrefs,
  isExpanded,
  loadPrefs,
  parsePrefs,
  prunePrefs,
  resolvePrefs,
  savePrefs,
} from './explorer.state';

const NOW = new Date(2026, 11, 9, 15, 0, 0).getTime();
const minutes = (n: number) => n * 60 * 1000;
const hours = (n: number) => minutes(60 * n);
const run = (id: string, config: string, status: string, ago: number): any => ({
  id,
  name: `pipeline ${config}`,
  pipelineConfigId: config,
  status,
  buildTime: NOW - ago,
});

describe('time buckets', () => {
  it('puts running executions first regardless of age and the rest by recency', () => {
    const executions = [
      run('old', 'a', 'SUCCEEDED', hours(24 * 30)),
      run('running', 'a', 'RUNNING', hours(30)),
      run('recent', 'a', 'SUCCEEDED', minutes(20)),
      run('today', 'a', 'SUCCEEDED', hours(2)),
      run('yesterday', 'a', 'SUCCEEDED', hours(20)),
      run('week', 'a', 'SUCCEEDED', hours(24 * 4)),
    ];
    const buckets = groupByBucket(executions, NOW);
    expect(buckets.map((b) => b.key)).toEqual(['active', 'hour', 'today', 'yesterday', 'week', 'older']);
    expect(buckets.map((b) => b.executions[0].id)).toEqual(['running', 'recent', 'today', 'yesterday', 'week', 'old']);
  });

  it('leaves out empty buckets', () => {
    expect(groupByBucket([run('a', 'a', 'SUCCEEDED', minutes(5))], NOW).map((b) => b.key)).toEqual(['hour']);
    expect(bucketKey(run('a', 'a', 'SUCCEEDED', hours(24 * 8)), NOW)).toBe('older');
  });
});

describe('pipeline groups', () => {
  const pipelines = [
    { id: 'a', name: 'Alpha' },
    { id: 'b', name: 'Beta' },
    { id: 'c', name: 'Gamma' },
  ];

  it('orders tracked, then needing attention, then recent, then by name', () => {
    const groups = buildPipelineGroups(
      [run('1', 'a', 'SUCCEEDED', hours(1)), run('2', 'b', 'TERMINAL', hours(5)), run('3', 'c', 'SUCCEEDED', hours(2))],
      pipelines,
      new Set(['c']),
    );
    expect(groups.map((g) => g.id)).toEqual(['c', 'b', 'a']);
    expect(groups[1].attention).toBe(true);
    expect(groups[2].attention).toBe(false);
  });

  it('keeps a tracked pipeline that has no loaded runs, but not an untracked one', () => {
    const groups = buildPipelineGroups([run('1', 'a', 'SUCCEEDED', hours(1))], pipelines, new Set(['b']));
    expect(groups.map((g) => g.id)).toEqual(['b', 'a']);
    expect(groups[0].executions).toEqual([]);
    expect(buildPipelineGroups([], pipelines, new Set(['b']), false)).toEqual([]);
    expect(buildPipelineGroups([], pipelines, new Set(['b']), 'all').map((g) => g.id)).toEqual(['b', 'a', 'c']);
  });

  it('summarizes recent outcomes oldest first, with counts', () => {
    const [group] = buildPipelineGroups(
      [run('1', 'a', 'SUCCEEDED', hours(3)), run('2', 'a', 'TERMINAL', hours(2)), run('3', 'a', 'RUNNING', minutes(5))],
      pipelines,
      new Set(),
    );
    expect(group.recent).toEqual(['SUCCEEDED', 'TERMINAL', 'RUNNING']);
    expect(group).toMatchObject({ active: 1, failed: 1, attention: true });
    expect(group.latest.id).toBe('3');
  });

  it('names a group for a deleted pipeline from its executions', () => {
    const [group] = buildPipelineGroups([run('1', 'gone', 'SUCCEEDED', hours(1))], pipelines, new Set());
    expect(group).toMatchObject({ id: 'gone', name: 'pipeline gone' });
  });
});

describe('explorer preferences', () => {
  it('defaults by size and prefers the saved choice', () => {
    expect(defaultsFor(6, 0)).toMatchObject({ scope: 'all', view: 'timeline' });
    expect(defaultsFor(40, 0)).toMatchObject({ scope: 'attention', view: 'pipeline', expandFirst: 10 });
    expect(defaultsFor(300, 0)).toMatchObject({ scope: 'attention', view: 'pipeline', expandFirst: 0 });
    expect(defaultsFor(300, 3).scope).toBe('tracked');
    const prefs = { ...emptyPrefs(), view: 'timeline' as const, scope: 'all' as const };
    expect(resolvePrefs(prefs, 300)).toMatchObject({ scope: 'all', view: 'timeline' });
  });

  it('falls back when tracked scope was saved but nothing is tracked', () => {
    expect(resolvePrefs({ ...emptyPrefs(), scope: 'tracked' }, 300).scope).toBe('attention');
  });

  it('uses explicit expand choices over the default', () => {
    const prefs = { ...emptyPrefs(), expanded: { a: false, z: true } };
    expect(isExpanded(prefs, 'a', 0, 10)).toBe(false);
    expect(isExpanded(prefs, 'z', 50, 10)).toBe(true);
    expect(isExpanded(prefs, 'q', 3, 10)).toBe(true);
    expect(isExpanded(prefs, 'q', 30, 10)).toBe(false);
  });

  it('round-trips through storage and ignores anything it does not recognise', () => {
    const data: { [k: string]: string } = {};
    const storage = { getItem: (k: string) => data[k] ?? null, setItem: (k: string, v: string) => (data[k] = v) };
    savePrefs('payments', { ...emptyPrefs(), tracked: ['a', 'b'], scope: 'tracked', view: 'pipeline' }, storage);
    expect(loadPrefs('payments', storage)).toMatchObject({ tracked: ['a', 'b'], scope: 'tracked', view: 'pipeline' });
    expect(loadPrefs('other', storage)).toEqual(emptyPrefs());
    data['spinnaker.executionExplorer.bad'] = '{"version":2,"tracked":["a"]}';
    expect(loadPrefs('bad', storage)).toEqual(emptyPrefs());
    expect(parsePrefs('not json')).toBeNull();
    expect(parsePrefs('{"version":1,"tracked":[1,"x","x"],"scope":"nope","expanded":{"a":"yes","b":true}}')).toEqual({
      version: 1,
      tracked: ['x'],
      scope: undefined,
      view: undefined,
      expanded: { b: true },
    });
  });

  it('prunes pipelines that no longer exist', () => {
    const pruned = prunePrefs({ ...emptyPrefs(), tracked: ['a', 'gone'], expanded: { gone: true, a: false } }, ['a']);
    expect(pruned.tracked).toEqual(['a']);
    expect(pruned.expanded).toEqual({ a: false });
  });
});

describe('tag filter', () => {
  const tags = [
    { name: 'team', value: 'payments' },
    { name: 'tier', value: 'prod' },
  ];

  it('layers the user choice over the application default over nothing', () => {
    const app = defaultTagKeys([
      { tagName: 'team', tagValue: 'pay ments' },
      { tagName: '', tagValue: 'x' },
    ]);
    expect(app).toEqual([tagKey('team', 'pay ments')]);
    expect(effectiveTags(emptyPrefs(), app)).toEqual(app);
    expect(effectiveTags({ ...emptyPrefs(), tags: [] }, app)).toEqual([]);
    expect(effectiveTags({ ...emptyPrefs(), tags: ['a:b'] }, app)).toEqual(['a:b']);
    expect(effectiveTags(emptyPrefs(), defaultTagKeys(undefined))).toEqual([]);
  });

  it('ands tag names and ors values of one name, like the pipeline filters', () => {
    expect(matchesTags(undefined, [])).toBe(true);
    expect(matchesTags(tags, [tagKey('team', 'payments')])).toBe(true);
    expect(matchesTags(tags, [tagKey('team', 'payments'), tagKey('team', 'search')])).toBe(true);
    expect(matchesTags(tags, [tagKey('team', 'payments'), tagKey('tier', 'dev')])).toBe(false);
    expect(matchesTags(undefined, [tagKey('team', 'payments')])).toBe(false);
  });

  it('keeps the user choice in storage, and lists the tags available', () => {
    const parsed = parsePrefs('{"version":1,"tracked":[],"tags":["team:payments",3,"team:payments"]}');
    expect(parsed.tags).toEqual(['team:payments']);
    expect(parsePrefs('{"version":1,"tracked":[]}').tags).toBeUndefined();
    expect(availableTags([{ tags }, { tags: [{ name: 'team', value: 'search' }] }, {}])).toEqual({
      names: ['team', 'tier'],
      values: { team: ['payments', 'search'], tier: ['prod'] },
    });
  });
});
