import React from 'react';

import { ExecutionRow } from './ExecutionList';
import type { IExecution } from '../../../domain';
import type { IPipelineGroup } from './explorer.groups';
import { formatAgo, groupByDay, statusGlyph, statusLabel, statusTone } from './explorer.utils';

/** runs shown per group before "show all", so one chatty pipeline does not push the others away */
const RUNS_SHOWN = 5;

export interface IPipelineGroupListProps {
  groups: IPipelineGroup[];
  expanded: (group: IPipelineGroup, index: number) => boolean;
  selectedId: string;
  now: number;
  onToggleExpanded: (group: IPipelineGroup, expanded: boolean) => void;
  onToggleTracked: (group: IPipelineGroup) => void;
  onSelect: (execution: IExecution) => void;
}

export function PipelineGroupList({
  groups,
  expanded,
  selectedId,
  now,
  onToggleExpanded,
  onToggleTracked,
  onSelect,
}: IPipelineGroupListProps) {
  const [showAll, setShowAll] = React.useState<{ [id: string]: boolean }>({});
  if (!groups.length) {
    return <div className="explorer-empty">No pipelines match.</div>;
  }
  return (
    <div className="explorer-list" aria-label="Pipelines">
      {groups.map((group, index) => {
        const open = expanded(group, index);
        const shown = showAll[group.id] ? group.executions : group.executions.slice(0, RUNS_SHOWN);
        return (
          <div
            key={group.id}
            className="explorer-pipeline"
            data-pipeline-id={group.id}
            data-attention={group.attention}
          >
            <div className="explorer-pipeline-header" onClick={() => onToggleExpanded(group, !open)}>
              <span className="explorer-caret">{open ? '▾' : '▸'}</span>
              <span
                className={`explorer-status-icon tone-${group.latest ? statusTone(group.latest.status) : 'neutral'}`}
                title={group.latest ? statusLabel(group.latest.status) : 'No runs loaded'}
              >
                {group.latest ? statusGlyph(group.latest.status) : '○'}
              </span>
              <span className="explorer-pipeline-name" title={group.name}>
                {group.name}
              </span>
              <span className="explorer-strip" aria-hidden="true">
                {group.recent.map((status, i) => (
                  <span
                    key={i}
                    className={`explorer-strip-dot tone-${statusTone(status)}`}
                    title={statusLabel(status)}
                  />
                ))}
              </span>
              <span className="explorer-pipeline-meta">
                {group.active > 0 && <span className="explorer-subtle">{group.active} running</span>}
                {group.failed > 0 && <span className="explorer-unresolved">{group.failed} failed</span>}
                <span className="explorer-subtle">
                  {group.latest ? formatAgo(group.lastRun, now) : 'no runs loaded'}
                </span>
              </span>
              <input
                type="checkbox"
                className="explorer-track"
                checked={group.tracked}
                title={
                  group.tracked
                    ? 'Tracked (click to stop tracking)'
                    : 'Track this pipeline: show it under Show → Tracked'
                }
                aria-label={`Track ${group.name}`}
                onClick={(e) => e.stopPropagation()}
                onChange={() => onToggleTracked(group)}
              />
            </div>
            {open && (
              <div className="explorer-pipeline-runs">
                {groupByDay(shown).map((bucket) => (
                  <div key={bucket.key}>
                    <div className="explorer-day-header">
                      <span>{bucket.label}</span>
                      <span className="explorer-count">{bucket.executions.length}</span>
                    </div>
                    {bucket.executions.map((execution) => (
                      <ExecutionRow
                        key={execution.id}
                        compact
                        execution={execution}
                        selected={execution.id === selectedId}
                        now={now}
                        onSelect={onSelect}
                      />
                    ))}
                  </div>
                ))}
                {group.executions.length > RUNS_SHOWN && !showAll[group.id] && (
                  <button
                    className="link explorer-show-all"
                    onClick={() => setShowAll({ ...showAll, [group.id]: true })}
                  >
                    Show all {group.executions.length} loaded runs
                  </button>
                )}
              </div>
            )}
          </div>
        );
      })}
    </div>
  );
}
