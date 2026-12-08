import {
  buildTimeline,
  countByChip,
  formatAgo,
  formatDuration,
  groupByDay,
  matchesText,
  statusTone,
  triggerDescription,
} from './explorer.utils';
import type { IExecution } from '../../../domain';

const exec = (overrides: any = {}): IExecution =>
  ({
    id: 'e1',
    name: 'Deploy',
    status: 'SUCCEEDED',
    stages: [],
    trigger: {},
    deploymentTargets: [],
    ...overrides,
  } as any);

describe('explorer utils', () => {
  it('formats durations compactly', () => {
    expect(formatDuration(200)).toBe('0.2s');
    expect(formatDuration(52000)).toBe('52s');
    expect(formatDuration(111000)).toBe('1m 51s');
    expect(formatDuration(3 * 3600 * 1000 + 5 * 60 * 1000)).toBe('3h 5m');
    expect(formatDuration(null)).toBe('-');
  });

  it('formats relative times', () => {
    expect(formatAgo(1000, 4000)).toBe('just now');
    expect(formatAgo(0, 1000)).toBe('');
    expect(formatAgo(1000, 1000 + 5 * 60 * 1000)).toBe('5m ago');
    expect(formatAgo(1000, 1000 + 4 * 24 * 3600 * 1000)).toBe('4d ago');
  });

  it('counts executions per status chip, folding paused into running and stopped into terminal', () => {
    const counts = countByChip([
      exec({ status: 'RUNNING' }),
      exec({ status: 'PAUSED' }),
      exec({ status: 'STOPPED' }),
      exec({ status: 'TERMINAL' }),
      exec({ status: 'SUSPENDED' }),
    ]);
    expect(counts).toMatchObject({ RUNNING: 2, TERMINAL: 2, WAITING: 1, SUCCEEDED: 0 });
  });

  it('groups newest first by calendar day', () => {
    const day = 24 * 3600 * 1000;
    const base = new Date(2026, 5, 10, 12).getTime();
    const groups = groupByDay([
      exec({ id: 'old', buildTime: base - 2 * day }),
      exec({ id: 'a', buildTime: base }),
      exec({ id: 'b', buildTime: base - 1000 }),
    ]);
    expect(groups.map((g) => g.executions.map((e) => e.id))).toEqual([['a', 'b'], ['old']]);
  });

  it('matches every word against name, user, accounts and stage names', () => {
    const e = exec({
      name: 'Deploy Prod',
      user: 'sam@example.com',
      deploymentTargets: ['prod-us'],
      stages: [{ name: 'Bake' }],
    });
    expect(matchesText(e, 'deploy sam')).toBe(true);
    expect(matchesText(e, 'prod-us bake')).toBe(true);
    expect(matchesText(e, 'missing')).toBe(false);
    expect(matchesText(e, '  ')).toBe(true);
  });

  it('maps statuses to tones', () => {
    expect(statusTone('TERMINAL')).toBe('failure');
    expect(statusTone('SUSPENDED')).toBe('waiting');
    expect(statusTone('NOT_STARTED')).toBe('neutral');
  });

  it('describes triggers without needing trigger detail', () => {
    expect(triggerDescription(exec({ trigger: { type: 'jenkins', buildInfo: { number: 7 } } }))).toBe(
      'jenkins build #7',
    );
    expect(
      triggerDescription(exec({ trigger: { type: 'pipeline' }, parent: { relation: 'stage', denied: true } })),
    ).toBe('started by another pipeline');
    expect(triggerDescription(exec({ trigger: { type: 'manual', user: 'sam' } }))).toBe('manual by sam');
  });

  it('places stage bars on a shared axis and leaves unstarted stages without a bar', () => {
    const timeline = buildTimeline(
      exec({
        startTime: 1000,
        endTime: 5000,
        stages: [
          { id: 'a', type: 'wait', startTime: 1000, endTime: 2000 },
          { id: 'b', type: 'deploy', startTime: 3000, endTime: 5000 },
          { id: 'c', type: 'deploy' },
        ],
      }),
      10000,
    );
    expect(timeline.spanMs).toBe(4000);
    expect(timeline.bars[0]).toMatchObject({ left: 0, width: 25, durationMs: 1000 });
    expect(timeline.bars[1]).toMatchObject({ left: 50, width: 50 });
    expect(timeline.bars[2].durationMs).toBeNull();
  });
});
