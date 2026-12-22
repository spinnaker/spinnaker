import React from 'react';

import { ExecutionDetails } from './ExecutionDetails';
import { ExecutionList } from './ExecutionList';
import { PipelineGroupList } from './PipelineGroupList';
import { PipelinePicker } from './PipelinePicker';
import { TagFilter } from './TagFilter';
import type { Application } from '../../../application';
import type { IExecution } from '../../../domain';
import type { IPipelineRef } from './explorer.groups';
import { buildPipelineGroups } from './explorer.groups';
import type { ExplorerScope, ExplorerView, IExplorerPrefs } from './explorer.state';
import {
  availableTags,
  defaultTagKeys,
  effectiveTags,
  isExpanded,
  loadPrefs,
  matchesTags,
  parsePrefs,
  prunePrefs,
  resolvePrefs,
  savePrefs,
} from './explorer.state';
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

function pipelineRefs(app: Application): IPipelineRef[] {
  return ((app.pipelineConfigs.data || []) as any[]).map((p) => ({ id: p.id, name: p.name, tags: p.tags }));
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
  const [prefs, setPrefs] = React.useState<IExplorerPrefs>(() => loadPrefs(app.name));
  const [configs, setConfigs] = React.useState<IPipelineRef[]>(() => pipelineRefs(app));
  const urlHadPipelines = React.useRef(Object.keys(sortFilter.pipeline || {}).length > 0);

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

  const update = (patch: Partial<IExplorerPrefs>) => {
    const next = { ...prefs, ...patch };
    setPrefs(next);
    savePrefs(app.name, next);
    return next;
  };

  // once the pipeline list is known: forget pipelines that were deleted, then apply the remembered or default scope
  React.useEffect(() => {
    let cancelled = false;
    app.pipelineConfigs.activate();
    app.pipelineConfigs.ready().then(() => {
      if (cancelled) {
        return;
      }
      const refs = pipelineRefs(app);
      setConfigs(refs);
      const pruned = prunePrefs(
        prefs,
        refs.map((r) => r.id),
      );
      setPrefs(pruned);
      savePrefs(app.name, pruned);
      const tagKeys = effectiveTags(pruned, defaultTagKeys(app.attributes?.defaultFilteredTags));
      applyTags(tagKeys);
      // a pipeline filter that came in through the link wins over the remembered scope
      if (!urlHadPipelines.current && resolvePrefs(pruned, refs.length).scope === 'tracked') {
        applyScope('tracked', pruned.tracked, refs, tagKeys);
      }
    });
    return () => {
      cancelled = true;
    };
  }, [app]);

  const applicationTags = defaultTagKeys(app.attributes?.defaultFilteredTags);
  const activeTags = effectiveTags(prefs, applicationTags);
  // the pipelines the page is about: everything below (groups, picker, counts, attention) is limited to them
  const universe = activeTags.length ? configs.filter((c) => matchesTags(c.tags, activeTags)) : configs;
  const universeIds = new Set(universe.map((c) => c.id));

  /** Tags are a server-side filter (the pipeline config ids behind them are loaded), so keep the model in step. */
  function applyTags(keys: string[]) {
    const current = Object.keys(sortFilter.tags || {}).filter((k) => sortFilter.tags[k]);
    if (keys.length !== current.length || keys.some((k) => !sortFilter.tags?.[k])) {
      sortFilter.tags = Object.fromEntries(keys.map((k) => [k, true]));
      changed(onFilterChange);
    }
  }
  const setTags = (keys: string[] | undefined) => {
    const next = { ...prefs, tags: keys };
    if (keys === undefined) {
      delete next.tags;
    }
    setPrefs(next);
    savePrefs(app.name, next);
    const effective = effectiveTags(next, applicationTags);
    applyTags(effective);
    applyScope(scope, next.tracked, configs, effective);
  };

  const resolved = resolvePrefs(prefs, universe.length);
  const scope: ExplorerScope = urlHadPipelines.current && !prefs.scope ? 'all' : resolved.scope;
  const view: ExplorerView = resolved.view;
  const tracked = new Set(prefs.tracked);

  /** Tracked scope is a server-side pipeline filter (so only those pipelines are loaded); other scopes clear it. */
  function applyScope(
    next: ExplorerScope,
    trackedIds: string[],
    refs: IPipelineRef[] = configs,
    tagKeys: string[] = activeTags,
  ) {
    // with a tag filter the tags already select the pipelines to load (a tag filter and a pipeline filter are
    // unioned by the server), so Tracked is applied to what loaded
    const names =
      next === 'tracked' && !tagKeys.length ? refs.filter((r) => trackedIds.includes(r.id)).map((r) => r.name) : [];
    const current = Object.keys(sortFilter.pipeline || {});
    if (names.length !== current.length || names.some((n) => !sortFilter.pipeline?.[n])) {
      sortFilter.pipeline = Object.fromEntries(names.map((n) => [n, true]));
      changed(onFilterChange);
    }
  }
  const setScope = (next: ExplorerScope) => {
    update({ scope: next });
    applyScope(next, prefs.tracked);
  };
  const toggleTracked = (id: string) => {
    const next = prefs.tracked.includes(id) ? prefs.tracked.filter((t) => t !== id) : [...prefs.tracked, id];
    // pin the scope in use: the default would otherwise jump to Tracked the moment the first pipeline is ticked
    update({ tracked: next, scope });
    if (scope === 'tracked') {
      applyScope('tracked', next);
    }
  };

  const selectedChips = STATUS_CHIPS.filter((c) => c.statuses.some((s) => sortFilter.status?.[s]));
  const chipStatuses = selectedChips.flatMap((c) => c.statuses);
  // the server filters the paged list, but running executions are merged in separately, so filter here as well
  const inUniverse = activeTags.length
    ? executions.filter((e) => universeIds.has(e.pipelineConfigId || e.name))
    : executions;
  const counts = countByChip(inUniverse);
  const visible = inUniverse.filter(
    (e) => (!chipStatuses.length || chipStatuses.includes(e.status)) && matchesText(e, text),
  );
  const selected = executions.find((e) => e.id === selectedId);
  // "needs attention" is judged on everything loaded, then narrowed by the chips and the search
  const attentionIds = new Set(
    buildPipelineGroups(inUniverse, universe, tracked, false)
      .filter((g) => g.attention)
      .map((g) => g.id),
  );
  const scoped = visible.filter((e) => {
    const id = e.pipelineConfigId || e.name;
    return scope === 'tracked' ? tracked.has(id) : scope === 'attention' ? attentionIds.has(id) : true;
  });
  // the quiet pipelines are part of the picture when a tag narrowed the page to a manageable set
  const quiet = !text && !chipStatuses.length;
  const keepEmpty = scope === 'tracked' ? quiet : scope === 'all' && activeTags.length > 0 && quiet ? 'all' : false;
  const groups = buildPipelineGroups(scoped, universe, tracked, keepEmpty);

  const toggleChip = (statuses: string[], on: boolean) => {
    sortFilter.status = {};
    if (on) {
      statuses.forEach((s) => (sortFilter.status[s] = true));
    }
    changed(onFilterChange);
  };
  const selectedKey = selectedChips.length === 1 ? selectedChips[0].key : null;

  return (
    <div className="explorer">
      <div className="explorer-topbar">
        <h3>Executions</h3>
        <span className="explorer-live" title="Executions refresh automatically">
          <span className="explorer-dot tone-running" /> Live · updated {formatAgo(updatedAt, now) || 'just now'}
        </span>
      </div>
      <div className="explorer-main">
        <aside className="explorer-rail" aria-label="Execution filters">
          <input
            ref={searchRef}
            className="explorer-search"
            placeholder="Search…  pipeline: user: status: ( / )"
            title="Search: text, pipeline:  user:  account:  status:  stage:"
            value={text}
            onChange={(e) => setText(e.target.value)}
          />
          <div className="explorer-rail-section">
            <div className="explorer-rail-title">Status</div>
            <div className="explorer-chips">
              <button
                aria-pressed={!selectedKey}
                className={`explorer-chip-btn${!selectedKey ? ' active' : ''}`}
                onClick={() => toggleChip([], false)}
              >
                All <b>{executions.length}</b>
              </button>
              {STATUS_CHIPS.map((chip) => (
                <button
                  key={chip.key}
                  data-chip={chip.key}
                  aria-pressed={selectedKey === chip.key}
                  className={`explorer-chip-btn tone-${chip.tone}${selectedKey === chip.key ? ' active' : ''}`}
                  onClick={() => toggleChip(chip.statuses, selectedKey !== chip.key)}
                >
                  {chip.label} <b>{counts[chip.key]}</b>
                </button>
              ))}
            </div>
          </div>
          <div className="explorer-rail-section">
            <div className="explorer-rail-title">Show</div>
            <div className="explorer-segment" role="group" aria-label="Scope">
              {([
                ['tracked', `Tracked ${prefs.tracked.length}`, 'Only the pipelines you track'],
                ['attention', 'Attention', 'Pipelines that are running or whose latest run failed'],
                ['all', 'All', 'Every pipeline'],
              ] as Array<[ExplorerScope, string, string]>).map(([key, label, title]) => (
                <button
                  key={key}
                  data-scope={key}
                  aria-pressed={scope === key}
                  title={title}
                  className={scope === key ? 'active' : ''}
                  onClick={() => setScope(key)}
                >
                  {label}
                </button>
              ))}
            </div>
          </div>
          <div className="explorer-rail-section">
            <div className="explorer-rail-title">View</div>
            <div className="explorer-segment" role="group" aria-label="View">
              {([
                ['pipeline', 'By pipeline'],
                ['timeline', 'Timeline'],
              ] as Array<[ExplorerView, string]>).map(([key, label]) => (
                <button
                  key={key}
                  data-view={key}
                  aria-pressed={view === key}
                  className={view === key ? 'active' : ''}
                  onClick={() => update({ view: key })}
                >
                  {label}
                </button>
              ))}
            </div>
          </div>
          <div className="explorer-rail-section">
            <div className="explorer-rail-title">Narrow to</div>
            <TagFilter
              available={availableTags(configs)}
              selected={activeTags}
              applicationDefault={applicationTags}
              usingDefault={prefs.tags === undefined && activeTags.length > 0}
              onChange={setTags}
            />
            <PipelinePicker
              pipelines={universe}
              selected={Object.keys(sortFilter.pipeline || {}).filter((k) => sortFilter.pipeline[k])}
              onChange={(names) => {
                sortFilter.pipeline = Object.fromEntries(names.map((n) => [n, true]));
                update({ scope: 'all' });
                changed(onFilterChange);
              }}
            />
          </div>
          <span className="explorer-settings">
            <button
              className="link"
              title="Copy your tracked pipelines and view settings, to use in another browser"
              onClick={() => navigator.clipboard?.writeText(JSON.stringify(prefs))}
            >
              Copy settings
            </button>
            <button
              className="link"
              onClick={() => {
                const imported = parsePrefs(window.prompt('Paste settings copied from another browser') || '');
                if (imported) {
                  const next = update(imported);
                  applyScope(resolvePrefs(next, configs.length).scope, next.tracked);
                }
              }}
            >
              Import
            </button>
          </span>
        </aside>
        <div className="explorer-body">
          <div className="explorer-left">
            <div className="explorer-left-header">
              {view === 'pipeline'
                ? `${groups.length} PIPELINES · ${scoped.length} RUNS LOADED`
                : `NEWEST FIRST · ${scoped.length} of ${executions.length} LOADED`}
            </div>
            {view === 'pipeline' ? (
              <PipelineGroupList
                groups={groups}
                selectedId={selectedId}
                now={now}
                expanded={(g, index) => isExpanded(prefs, g.id, index, resolved.expandFirst)}
                onToggleExpanded={(g, open) => update({ expanded: { ...prefs.expanded, [g.id]: open } })}
                onToggleTracked={(g) => toggleTracked(g.id)}
                onSelect={(e) => onSelect(e.id)}
              />
            ) : (
              <ExecutionList executions={scoped} selectedId={selectedId} now={now} onSelect={(e) => onSelect(e.id)} />
            )}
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
          <div
            className="explorer-right"
            onKeyDown={(e) => {
              // Escape closes the details and hands focus back to the row they belong to
              if (e.key === 'Escape' && selected && !(e.target as HTMLElement).closest('input, textarea, select')) {
                const row = document.querySelector<HTMLElement>(`.explorer-left [data-execution-id="${selected.id}"]`);
                onSelect(null);
                row?.focus();
              }
            }}
          >
            {selected ? (
              <ExecutionDetails
                application={app}
                execution={selected}
                tracked={tracked.has(selected.pipelineConfigId)}
                onToggleTracked={() => toggleTracked(selected.pipelineConfigId)}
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
    </div>
  );
}
