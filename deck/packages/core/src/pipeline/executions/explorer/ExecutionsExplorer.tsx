import React from 'react';

import { ExecutionDetails } from './ExecutionDetails';
import { ExecutionList } from './ExecutionList';
import type { Application } from '../../../application';
import type { IExecution } from '../../../domain';
import { countByChip, formatAgo, matchesText, STATUS_CHIPS } from './explorer.utils';
import type { ISortFilter } from '../../../filterModel';
import { ExecutionState } from '../../../state';

import './explorer.less';

export interface IExecutionsExplorerProps {
  app: Application;
  sortFilter: ISortFilter;
  selectedId: string;
  /** reloads executions after a server-side filter changed */
  onFilterChange: () => void;
  onSelect: (executionId: string) => void;
}

/** keeps the filters in the URL, otherwise selecting an execution (a state transition) resets them */
function changed(onFilterChange: () => void) {
  ExecutionState.filterModel.asFilterModel.applyParamsToUrl();
  onFilterChange();
}

export function ExecutionsExplorer({
  app,
  sortFilter,
  selectedId,
  onFilterChange,
  onSelect,
}: IExecutionsExplorerProps) {
  const [executions, setExecutions] = React.useState<IExecution[]>(app.executions.data || []);
  const [updatedAt, setUpdatedAt] = React.useState(Date.now());
  const [now, setNow] = React.useState(Date.now());
  const [text, setText] = React.useState('');
  const searchRef = React.useRef<HTMLInputElement>(null);

  React.useEffect(() => {
    const sub = app.executions.onRefresh(() => {
      setExecutions([...(app.executions.data || [])]);
      setUpdatedAt(Date.now());
    });
    const tick = setInterval(() => setNow(Date.now()), 1000);
    const key = (e: KeyboardEvent) => {
      if (e.key === '/' && document.activeElement?.tagName !== 'INPUT') {
        e.preventDefault();
        searchRef.current?.focus();
      }
    };
    window.addEventListener('keydown', key);
    return () => {
      sub();
      clearInterval(tick);
      window.removeEventListener('keydown', key);
    };
  }, [app]);

  const selectedChips = STATUS_CHIPS.filter((c) => c.statuses.some((s) => sortFilter.status?.[s]));
  const counts = countByChip(executions);
  const chipStatuses = selectedChips.flatMap((c) => c.statuses);
  // the server filters the paged list, but running executions are merged in separately, so filter here as well
  const visible = executions.filter(
    (e) => (!chipStatuses.length || chipStatuses.includes(e.status)) && matchesText(e, text),
  );
  const selected = executions.find((e) => e.id === selectedId);

  const toggleChip = (statuses: string[], on: boolean) => {
    sortFilter.status = {};
    if (on) {
      statuses.forEach((s) => (sortFilter.status[s] = true));
    }
    changed(onFilterChange);
  };
  const selectedKey = selectedChips.length === 1 ? selectedChips[0].key : null;
  const pipelines = (app.pipelineConfigs.data || []).map((p: any) => p.name);
  const currentPipeline = Object.keys(sortFilter.pipeline || {}).find((k) => sortFilter.pipeline[k]) || '';

  return (
    <div className="explorer">
      <div className="explorer-topbar">
        <h3>Executions</h3>
        <div className="explorer-chips">
          <button className={`explorer-chip-btn${!selectedKey ? ' active' : ''}`} onClick={() => toggleChip([], false)}>
            All <b>{executions.length}</b>
          </button>
          {STATUS_CHIPS.map((chip) => (
            <button
              key={chip.key}
              data-chip={chip.key}
              className={`explorer-chip-btn tone-${chip.tone}${selectedKey === chip.key ? ' active' : ''}`}
              onClick={() => toggleChip(chip.statuses, selectedKey !== chip.key)}
            >
              {chip.label} <b>{counts[chip.key]}</b>
            </button>
          ))}
        </div>
        <select
          className="explorer-select"
          value={currentPipeline}
          aria-label="Pipeline"
          onChange={(e) => {
            sortFilter.pipeline = e.target.value ? { [e.target.value]: true } : {};
            changed(onFilterChange);
          }}
        >
          <option value="">All pipelines</option>
          {pipelines.map((p: string) => (
            <option key={p} value={p}>
              {p}
            </option>
          ))}
        </select>
        <span className="explorer-live" title="Executions refresh automatically">
          <span className="explorer-dot tone-running" /> Live · updated {formatAgo(updatedAt, now) || 'just now'}
        </span>
        <input
          ref={searchRef}
          className="explorer-search"
          placeholder="Search: text, pipeline:  user:  account:  status:  stage:  ( / )"
          value={text}
          onChange={(e) => setText(e.target.value)}
        />
      </div>
      <div className="explorer-body">
        <div className="explorer-left">
          <div className="explorer-left-header">
            NEWEST FIRST · {visible.length} of {executions.length} LOADED
          </div>
          <ExecutionList executions={visible} selectedId={selectedId} now={now} onSelect={(e) => onSelect(e.id)} />
          <button
            className="explorer-more"
            onClick={() => {
              sortFilter.count = (sortFilter.count || 25) * 2;
              changed(onFilterChange);
            }}
          >
            Load more
          </button>
        </div>
        <div className="explorer-right">
          {selected ? (
            <ExecutionDetails
              application={app}
              execution={selected}
              now={now}
              onSelectById={onSelect}
              onClose={() => onSelect(null)}
            />
          ) : (
            <div className="explorer-empty">Select an execution to see its stages and context.</div>
          )}
        </div>
      </div>
    </div>
  );
}
