import React from 'react';

import { ExecutionRow } from './ExecutionList';
import type { IExecution } from '../../../domain';
import type { IPipelineGroup } from './explorer.groups';
import { formatAgo, groupByDay, statusGlyph, statusLabel, statusTone } from './explorer.utils';
import { useRovingNav } from './rovingNav';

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
  // tree keys: Right opens a group (or steps into it), Left closes it (or steps out to it), t tracks it
  const nav = useRovingNav((e, item, items) => {
    const kind = item.dataset.navKind;
    const focus = (el?: HTMLElement) => {
      e.preventDefault();
      el?.focus();
    };
    const at = items.indexOf(item);
    if (e.key === 'ArrowRight' && kind === 'group') {
      if (item.getAttribute('aria-expanded') === 'false') {
        e.preventDefault();
        item.click();
      } else {
        focus(items[at + 1]);
      }
    } else if (e.key === 'ArrowLeft') {
      if (kind === 'group' && item.getAttribute('aria-expanded') === 'true') {
        e.preventDefault();
        item.click();
      } else if (kind !== 'group') {
        focus(
          items
            .slice(0, at)
            .reverse()
            .find((i) => i.dataset.navKind === 'group'),
        );
      }
    } else if ((e.key === 't' || e.key === 'T') && kind === 'group') {
      e.preventDefault();
      onToggleTracked(groups.find((g) => g.id === item.dataset.groupId));
    }
  });
  if (!groups.length) {
    return <div className="explorer-empty">No pipelines match.</div>;
  }
  return (
    <div className="explorer-list" role="tree" aria-label="Pipelines" {...nav}>
      {groups.map((group, index) => {
        const open = expanded(group, index);
        const shown = showAll[group.id] ? group.executions : group.executions.slice(0, RUNS_SHOWN);
        return (
          <div
            key={group.id}
            className="explorer-pipeline"
            role="none"
            data-pipeline-id={group.id}
            data-attention={group.attention}
          >
            <div
              className="explorer-pipeline-header"
              role="treeitem"
              aria-level={1}
              aria-expanded={open}
              aria-keyshortcuts="t"
              aria-label={`${group.name}, ${group.latest ? statusLabel(group.latest.status) : 'no runs loaded'}${
                group.tracked ? ', tracked' : ''
              }`}
              data-nav={`group:${group.id}`}
              data-nav-kind="group"
              data-group-id={group.id}
              onClick={() => onToggleExpanded(group, !open)}
            >
              <span className="explorer-caret">{open ? '▾' : '▸'}</span>
              <span
                role="img"
                aria-label={group.latest ? statusLabel(group.latest.status) : 'No runs loaded'}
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
                    ? 'Tracked (click, or press t on the pipeline, to stop tracking)'
                    : 'Track this pipeline (or press t on it): show it under Show → Tracked'
                }
                aria-label={`Track ${group.name}`}
                tabIndex={-1}
                onClick={(e) => e.stopPropagation()}
                onChange={() => onToggleTracked(group)}
              />
            </div>
            {open && (
              <div className="explorer-pipeline-runs" role="group" aria-label={`${group.name} runs`}>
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
                        inTree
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
                    data-nav={`more:${group.id}`}
                    data-nav-kind="more"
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
