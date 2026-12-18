import React from 'react';

import type { IExecution } from '../../../domain';
import { groupByBucket } from './explorer.groups';
import {
  executionDuration,
  formatAgo,
  formatClock,
  formatDuration,
  statusGlyph,
  statusLabel,
  statusTone,
  triggerDescription,
} from './explorer.utils';

export interface IExecutionListProps {
  executions: IExecution[];
  selectedId: string;
  now: number;
  onSelect: (execution: IExecution) => void;
}

export interface IExecutionRowProps {
  execution: IExecution;
  selected: boolean;
  now: number;
  /** inside a pipeline group the pipeline name is already known, so lead with the trigger instead */
  compact?: boolean;
  onSelect: (execution: IExecution) => void;
}

export function ExecutionRow({ execution, selected, now, compact, onSelect }: IExecutionRowProps) {
  const accounts = execution.deploymentTargets || [];
  return (
    <div
      role="option"
      aria-selected={selected}
      data-execution-id={execution.id}
      className={`explorer-row${selected ? ' selected' : ''}`}
      onClick={() => onSelect(execution)}
    >
      <span
        className={`explorer-status-icon tone-${statusTone(execution.status)}`}
        title={statusLabel(execution.status)}
      >
        {statusGlyph(execution.status)}
      </span>
      <div className="explorer-row-main">
        <div className="explorer-row-title">{compact ? triggerDescription(execution) : execution.name}</div>
        <div className="explorer-row-sub">
          {!compact && <span className="explorer-mono">{triggerDescription(execution)}</span>}
          {accounts.slice(0, 3).map((a) => (
            <span key={a} className="explorer-chip">
              {a}
            </span>
          ))}
          {accounts.length > 3 && <span className="explorer-subtle">+{accounts.length - 3}</span>}
        </div>
      </div>
      <div className="explorer-row-meta">
        {compact ? (
          <div title={formatAgo(execution.buildTime || execution.startTime, now)}>
            {formatClock(execution.buildTime || execution.startTime)}
          </div>
        ) : (
          <div>{formatAgo(execution.buildTime || execution.startTime, now)}</div>
        )}
        <div className="explorer-subtle">{formatDuration(executionDuration(execution, now))}</div>
      </div>
    </div>
  );
}

export function ExecutionList({ executions, selectedId, now, onSelect }: IExecutionListProps) {
  // buckets depend on the clock, so refresh them once a minute rather than on every tick
  const minute = Math.floor(now / 60000);
  const groups = React.useMemo(() => groupByBucket(executions, minute * 60000), [executions, minute]);
  if (!executions.length) {
    return <div className="explorer-empty">No executions match.</div>;
  }
  return (
    <div className="explorer-list" role="listbox" aria-label="Executions">
      {groups.map((group) => (
        <div key={group.key} className="explorer-day">
          <div className="explorer-day-header">
            <span>{group.label}</span>
            <span className="explorer-count">{group.executions.length}</span>
          </div>
          {group.executions.map((execution) => (
            <ExecutionRow
              key={execution.id}
              execution={execution}
              selected={execution.id === selectedId}
              now={now}
              onSelect={onSelect}
            />
          ))}
        </div>
      ))}
    </div>
  );
}
