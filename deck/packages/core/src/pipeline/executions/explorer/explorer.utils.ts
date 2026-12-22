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

/** Time of day, in the viewer's locale, for rows that sit under a date header. */
export function formatClock(time: number, locale?: string): string {
  return time ? new Intl.DateTimeFormat(locale, { hour: 'numeric', minute: '2-digit' }).format(new Date(time)) : '';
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

/**
 * Free words match any field; `key:value` terms match one field: pipeline, user, account, status, trigger, stage, id.
 * Every term must match. A value may be quoted to contain spaces.
 */
export function parseQuery(text: string): Array<{ key: string; value: string }> {
  const terms: Array<{ key: string; value: string }> = [];
  const re = /(?:(\w+):)?(?:"([^"]*)"|(\S+))/g;
  let m: RegExpExecArray;
  while ((m = re.exec(text || ''))) {
    const key = (m[1] || '').toLowerCase();
    const value = (m[2] !== undefined ? m[2] : m[3]).toLowerCase();
    if (value) {
      terms.push(KEYS.includes(key) ? { key, value } : { key: '', value: key ? `${key}:${value}` : value });
    }
  }
  return terms;
}

const KEYS = ['pipeline', 'user', 'account', 'status', 'trigger', 'stage', 'id'];

function fieldValues(execution: IExecution, key: string): string[] {
  switch (key) {
    case 'pipeline':
      return [execution.name];
    case 'user':
      return [execution.user, execution.trigger?.user];
    case 'account':
      return execution.deploymentTargets || [];
    case 'status':
      return [execution.status, statusLabel(execution.status)];
    case 'trigger':
      return [execution.trigger?.type, triggerDescription(execution)];
    case 'stage':
      return (execution.stages || []).map((s) => s.name);
    case 'id':
      return [execution.id];
    default:
      return KEYS.flatMap((k) => fieldValues(execution, k));
  }
}

export function matchesText(execution: IExecution, text: string): boolean {
  return parseQuery(text).every(({ key, value }) =>
    fieldValues(execution, key).some((v) => !!v && v.toLowerCase().includes(value)),
  );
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

export function statusGlyph(status: string): string {
  switch (status) {
    case 'SUCCEEDED':
      return '✓';
    case 'TERMINAL':
    case 'STOPPED':
      return '✕';
    case 'FAILED_CONTINUE':
      return '⚠';
    case 'RUNNING':
      return '▶';
    case 'PAUSED':
      return '❙❙';
    case 'SUSPENDED':
      return '…';
    case 'CANCELED':
      return '⊘';
    case 'SKIPPED':
      return '↷';
    default:
      return '○';
  }
}

export interface IGraphNode {
  stage: IExecutionStage;
  column: number;
  row: number;
  x: number;
  y: number;
  /** synthetic child stages (before/after stages) folded into this node */
  syntheticCount: number;
}

export interface IStageGraph {
  nodes: IGraphNode[];
  edges: Array<{ from: IGraphNode; to: IGraphNode }>;
  width: number;
  height: number;
}

export const GRAPH_NODE = { width: 190, height: 46, gapX: 56, gapY: 14, pad: 12 };

/** Layers stages by their longest path from a stage with no requisites; synthetic stages fold into their parent. */
export function buildStageGraph(execution: IExecution): IStageGraph {
  const all = execution.stages || [];
  const top = all.filter((s) => !s.parentStageId && s.refId !== undefined);
  const ref = (r: string | number) => String(r);
  const byRef = new Map(top.map((s) => [ref(s.refId), s]));
  const depth = new Map<string, number>();
  const visit = (stage: IExecutionStage, seen: Set<string>): number => {
    if (depth.has(ref(stage.refId))) {
      return depth.get(ref(stage.refId));
    }
    if (seen.has(ref(stage.refId))) {
      return 0;
    }
    seen.add(ref(stage.refId));
    const parents = (stage.requisiteStageRefIds || []).map(ref).filter((r) => byRef.has(r));
    const d = parents.length ? Math.max(...parents.map((r) => visit(byRef.get(r), seen))) + 1 : 0;
    depth.set(ref(stage.refId), d);
    return d;
  };
  top.forEach((s) => visit(s, new Set()));
  const rowsInColumn: { [col: number]: number } = {};
  const nodes: IGraphNode[] = top.map((stage) => {
    const column = depth.get(ref(stage.refId)) || 0;
    const row = rowsInColumn[column] || 0;
    rowsInColumn[column] = row + 1;
    return {
      stage,
      column,
      row,
      x: GRAPH_NODE.pad + column * (GRAPH_NODE.width + GRAPH_NODE.gapX),
      y: GRAPH_NODE.pad + row * (GRAPH_NODE.height + GRAPH_NODE.gapY),
      syntheticCount: all.filter((s) => s.parentStageId === stage.id).length,
    };
  });
  const byNodeRef = new Map(nodes.map((n) => [ref(n.stage.refId), n]));
  const edges = nodes.flatMap((to) =>
    (to.stage.requisiteStageRefIds || [])
      .map(ref)
      .filter((r) => byNodeRef.has(r))
      .map((r) => ({ from: byNodeRef.get(r), to })),
  );
  const columns = nodes.length ? Math.max(...nodes.map((n) => n.column)) + 1 : 0;
  const rows = nodes.length ? Math.max(...Object.values(rowsInColumn)) : 0;
  return {
    nodes,
    edges,
    width: GRAPH_NODE.pad * 2 + columns * GRAPH_NODE.width + Math.max(columns - 1, 0) * GRAPH_NODE.gapX,
    height: GRAPH_NODE.pad * 2 + rows * GRAPH_NODE.height + Math.max(rows - 1, 0) * GRAPH_NODE.gapY,
  };
}
