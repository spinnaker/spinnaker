import React from 'react';

import type { IExecution } from '../../../domain';
import {
  executionDuration,
  formatAgo,
  formatDuration,
  groupByDay,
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

export function ExecutionList({ executions, selectedId, now, onSelect }: IExecutionListProps) {
  const groups = React.useMemo(() => groupByDay(executions), [executions]);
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
          {group.executions.map((execution) => {
            const accounts = execution.deploymentTargets || [];
            return (
              <div
                key={execution.id}
                role="option"
                aria-selected={execution.id === selectedId}
                data-execution-id={execution.id}
                className={`explorer-row${execution.id === selectedId ? ' selected' : ''}`}
                onClick={() => onSelect(execution)}
              >
                <span
                  className={`explorer-status-icon tone-${statusTone(execution.status)}`}
                  title={statusLabel(execution.status)}
                >
                  {statusGlyph(execution.status)}
                </span>
                <div className="explorer-row-main">
                  <div className="explorer-row-title">{execution.name}</div>
                  <div className="explorer-row-sub">
                    <span className="explorer-mono">{triggerDescription(execution)}</span>
                    {accounts.slice(0, 3).map((a) => (
                      <span key={a} className="explorer-chip">
                        {a}
                      </span>
                    ))}
                    {accounts.length > 3 && <span className="explorer-subtle">+{accounts.length - 3}</span>}
                  </div>
                </div>
                <div className="explorer-row-meta">
                  <div>{formatAgo(execution.buildTime || execution.startTime, now)}</div>
                  <div className="explorer-subtle">{formatDuration(executionDuration(execution, now))}</div>
                </div>
              </div>
            );
          })}
        </div>
      ))}
    </div>
  );
}
