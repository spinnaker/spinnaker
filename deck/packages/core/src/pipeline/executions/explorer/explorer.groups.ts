import type { IExecution } from '../../../domain';
import { isActive } from './explorer.utils';

const HOUR = 60 * 60 * 1000;
const DAY = 24 * HOUR;

const BUCKETS = [
  { key: 'active', label: 'Running now' },
  { key: 'hour', label: 'Last hour' },
  { key: 'today', label: 'Earlier today' },
  { key: 'yesterday', label: 'Yesterday' },
  { key: 'week', label: 'Earlier this week' },
  { key: 'older', label: 'Older' },
];

export interface ITimeBucket {
  key: string;
  label: string;
  executions: IExecution[];
}

const timeOf = (e: IExecution) => e.buildTime || e.startTime || e.endTime || 0;

const startOfDay = (time: number) => {
  const d = new Date(time);
  d.setHours(0, 0, 0, 0);
  return d.getTime();
};

export function bucketKey(execution: IExecution, now: number): string {
  if (isActive(execution)) {
    return 'active';
  }
  const time = timeOf(execution);
  if (now - time < HOUR) {
    return 'hour';
  }
  const today = startOfDay(now);
  if (time >= today) {
    return 'today';
  }
  if (time >= today - DAY) {
    return 'yesterday';
  }
  return now - time < 7 * DAY ? 'week' : 'older';
}

/** Newest first, in recency buckets (running, last hour, today, yesterday, this week, older); empty buckets are left out. */
export function groupByBucket(executions: IExecution[], now: number): ITimeBucket[] {
  const sorted = [...executions].sort((a, b) => timeOf(b) - timeOf(a));
  const buckets = BUCKETS.map((b) => ({ ...b, executions: [] as IExecution[] }));
  sorted.forEach((e) => buckets.find((b) => b.key === bucketKey(e, now)).executions.push(e));
  return buckets.filter((b) => b.executions.length);
}

export interface IPipelineRef {
  id: string;
  name: string;
  tags?: Array<{ name: string; value: string }>;
}

export interface IPipelineGroup {
  id: string;
  name: string;
  tracked: boolean;
  /** newest first */
  executions: IExecution[];
  latest: IExecution;
  lastRun: number;
  /** statuses of the most recent runs, oldest first, for the outcome strip */
  recent: string[];
  active: number;
  failed: number;
  /** something is running, or the latest run failed */
  attention: boolean;
}

export const RECENT_RUNS = 10;

export function isAttention(executions: IExecution[]): boolean {
  const newest = [...executions].sort((a, b) => timeOf(b) - timeOf(a))[0];
  return executions.some(isActive) || newest?.status === 'TERMINAL';
}

/**
 * One group per pipeline: tracked first, then those needing attention, then by last run, then by name. A tracked
 * pipeline with nothing loaded is kept (when `keepEmptyTracked`) so it does not silently disappear.
 */
export function buildPipelineGroups(
  executions: IExecution[],
  pipelines: IPipelineRef[],
  tracked: Set<string>,
  /** whether pipelines without a loaded run still get a group: tracked ones (true), every given pipeline ('all') or none */
  keepEmpty: boolean | 'all' = true,
): IPipelineGroup[] {
  const byId = new Map<string, IPipelineGroup>();
  const ensure = (id: string, name: string) => {
    if (!byId.has(id)) {
      byId.set(id, {
        id,
        name,
        tracked: tracked.has(id),
        executions: [],
        latest: null,
        lastRun: 0,
        recent: [],
        active: 0,
        failed: 0,
        attention: false,
      });
    }
    return byId.get(id);
  };
  pipelines.filter((p) => keepEmpty === 'all' || (keepEmpty && tracked.has(p.id))).forEach((p) => ensure(p.id, p.name));
  const names = new Map(pipelines.map((p) => [p.id, p.name]));
  executions.forEach((e) => {
    const id = e.pipelineConfigId || e.name;
    ensure(id, names.get(id) || e.name).executions.push(e);
  });
  const groups = Array.from(byId.values());
  groups.forEach((g) => {
    g.executions.sort((a, b) => timeOf(b) - timeOf(a));
    g.latest = g.executions[0] || null;
    g.lastRun = g.latest ? timeOf(g.latest) : 0;
    g.recent = g.executions
      .slice(0, RECENT_RUNS)
      .map((e) => e.status)
      .reverse();
    g.active = g.executions.filter(isActive).length;
    g.failed = g.executions.filter((e) => e.status === 'TERMINAL').length;
    g.attention = isAttention(g.executions);
  });
  return groups.sort(
    (a, b) =>
      Number(b.tracked) - Number(a.tracked) ||
      Number(b.attention) - Number(a.attention) ||
      b.lastRun - a.lastRun ||
      a.name.localeCompare(b.name),
  );
}
