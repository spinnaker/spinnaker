import type { IExecution, IExecutionStage } from '../../../domain';

export interface IStatusChip {
  key: string;
  label: string;
  /** the Orca statuses the chip selects */
  statuses: string[];
  tone: 'neutral' | 'running' | 'success' | 'failure' | 'waiting';
}

export const STATUS_CHIPS: IStatusChip[] = [
  { key: 'NOT_STARTED', label: 'Not started', statuses: ['NOT_STARTED'], tone: 'neutral' },
  { key: 'RUNNING', label: 'Running', statuses: ['RUNNING', 'PAUSED'], tone: 'running' },
  { key: 'WAITING', label: 'Waiting', statuses: ['SUSPENDED'], tone: 'waiting' },
  { key: 'SUCCEEDED', label: 'Succeeded', statuses: ['SUCCEEDED'], tone: 'success' },
  { key: 'TERMINAL', label: 'Terminal', statuses: ['TERMINAL', 'STOPPED'], tone: 'failure' },
  { key: 'CANCELED', label: 'Canceled', statuses: ['CANCELED'], tone: 'neutral' },
];

export type StatusTone = IStatusChip['tone'];

export function statusTone(status: string): StatusTone {
  switch (status) {
    case 'SUCCEEDED':
    case 'SKIPPED':
      return 'success';
    case 'TERMINAL':
    case 'STOPPED':
    case 'FAILED_CONTINUE':
      return 'failure';
    case 'RUNNING':
    case 'PAUSED':
      return 'running';
    case 'SUSPENDED':
      return 'waiting';
    default:
      return 'neutral';
  }
}

export function statusLabel(status: string): string {
  switch (status) {
    case 'SUSPENDED':
      return 'Waiting';
    case 'TERMINAL':
      return 'Terminal';
    case 'NOT_STARTED':
      return 'Not started';
    case 'FAILED_CONTINUE':
      return 'Failed, continued';
    default:
      return status ? status.charAt(0) + status.slice(1).toLowerCase() : '';
  }
}

export function isActive(execution: IExecution): boolean {
  return ['RUNNING', 'SUSPENDED', 'PAUSED', 'NOT_STARTED'].includes(execution.status);
}

/** counts per chip over the executions that are loaded (not every execution the server has) */
export function countByChip(executions: IExecution[]): { [chipKey: string]: number } {
  const counts: { [chipKey: string]: number } = {};
  STATUS_CHIPS.forEach((chip) => {
    counts[chip.key] = executions.filter((e) => chip.statuses.includes(e.status)).length;
  });
  return counts;
}

export function formatDuration(ms: number): string {
  if (ms === null || ms === undefined || isNaN(ms) || ms < 0) {
    return '-';
  }
  const seconds = ms / 1000;
  if (seconds < 10) {
    return `${seconds.toFixed(1)}s`;
  }
  const total = Math.round(seconds);
  if (total < 60) {
    return `${total}s`;
  }
  const h = Math.floor(total / 3600);
  const m = Math.floor((total % 3600) / 60);
  const s = total % 60;
  if (h) {
    return `${h}h ${m}m`;
  }
  return s ? `${m}m ${s}s` : `${m}m`;
}

export function executionDuration(execution: IExecution, now = Date.now()): number {
  if (!execution.startTime) {
    return null;
  }
  return (execution.endTime || Math.max(now, execution.startTime)) - execution.startTime;
}

export function formatAgo(time: number, now = Date.now()): string {
  if (!time) {
    return '';
  }
  const seconds = Math.max(0, Math.round((now - time) / 1000));
  if (seconds < 10) {
    return 'just now';
  }
  if (seconds < 60) {
    return `${seconds}s ago`;
  }
  const minutes = Math.round(seconds / 60);
  if (minutes < 60) {
    return `${minutes}m ago`;
  }
  const hours = Math.round(minutes / 60);
  if (hours < 48) {
    return `${hours}h ago`;
  }
  return `${Math.round(hours / 24)}d ago`;
}

export interface IDayGroup {
  label: string;
  key: string;
  executions: IExecution[];
}

const sortKey = (e: IExecution) => e.buildTime || e.startTime || 0;

/** newest first, grouped by local calendar day */
export function groupByDay(executions: IExecution[], locale?: string): IDayGroup[] {
  const sorted = [...executions].sort((a, b) => sortKey(b) - sortKey(a));
  const groups: IDayGroup[] = [];
  const format = new Intl.DateTimeFormat(locale, { weekday: 'short', month: 'short', day: 'numeric' });
  sorted.forEach((execution) => {
    const date = new Date(sortKey(execution));
    const key = `${date.getFullYear()}-${date.getMonth()}-${date.getDate()}`;
    let group = groups[groups.length - 1];
    if (!group || group.key !== key) {
      group = { key, label: format.format(date), executions: [] };
      groups.push(group);
    }
    group.executions.push(execution);
  });
  return groups;
}

export function matchesText(execution: IExecution, text: string): boolean {
  const needle = (text || '').trim().toLowerCase();
  if (!needle) {
    return true;
  }
  const haystack = [
    execution.id,
    execution.name,
    execution.user,
    execution.trigger?.type,
    execution.trigger?.user,
    execution.status,
    ...(execution.deploymentTargets || []),
    ...(execution.stages || []).map((s) => s.name),
  ]
    .filter((v) => !!v)
    .join(' ')
    .toLowerCase();
  return needle.split(/\s+/).every((word) => haystack.includes(word));
}

/** one line saying what started the execution */
export function triggerDescription(execution: IExecution): string {
  const trigger: any = execution.trigger || {};
  const user = trigger.user || execution.user;
  switch (trigger.type) {
    case 'pipeline':
      return execution.parent?.denied ? 'started by another pipeline' : 'started by a pipeline';
    case 'jenkins':
    case 'travis':
    case 'concourse':
      return trigger.buildInfo?.number ? `${trigger.type} build #${trigger.buildInfo.number}` : `${trigger.type} build`;
    case 'cron':
      return 'cron schedule';
    case 'manual':
      return user ? `manual by ${user}` : 'manual';
    default:
      return user ? `${trigger.type || 'trigger'} by ${user}` : trigger.type || '';
  }
}

export interface ITimelineBar {
  stage: IExecutionStage;
  /** percentages of the execution's span */
  left: number;
  width: number;
  durationMs: number;
}

/** Stage bars on a shared time axis. Stages that have not started have no bar. Synthetic stages are listed too. */
export function buildTimeline(
  execution: IExecution,
  now = Date.now(),
): { bars: ITimelineBar[]; spanMs: number; start: number } {
  const stages = (execution.stages || []).filter(
    (s) => !['initialization', 'pipelineInitialization', 'waitForRequisiteCompletion'].includes(s.type),
  );
  const started = stages.filter((s) => s.startTime);
  const start = started.length ? Math.min(...started.map((s) => s.startTime)) : execution.startTime || now;
  const end = Math.max(
    ...started.map((s) => s.endTime || Math.max(now, s.startTime)),
    execution.endTime || 0,
    start + 1,
  );
  const spanMs = end - start;
  const bars = stages.map((stage) => {
    if (!stage.startTime) {
      return { stage, left: 0, width: 0, durationMs: null as number };
    }
    const stageEnd = stage.endTime || Math.max(now, stage.startTime);
    return {
      stage,
      left: ((stage.startTime - start) / spanMs) * 100,
      width: Math.max(((stageEnd - stage.startTime) / spanMs) * 100, 0.6),
      durationMs: stageEnd - stage.startTime,
    };
  });
  return { bars, spanMs, start };
}
