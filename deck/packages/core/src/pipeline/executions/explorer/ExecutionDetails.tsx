import React from 'react';

import { ArtifactsPanel } from './ArtifactsPanel';
import { InputsPanel } from './InputsPanel';
import { StageGraph } from './StageGraph';
import { StageTimeline } from './StageTimeline';
import type { Application } from '../../../application';
import { buildArtifactGroups } from './artifacts.utils';
import { useDeckRuntimeServices } from '../../../bootstrap/DeckRuntimeContext';
import type { IExecution } from '../../../domain';
import {
  executionDuration,
  formatAgo,
  formatDuration,
  isActive,
  statusGlyph,
  statusLabel,
  statusTone,
  triggerDescription,
} from './explorer.utils';

export interface IExecutionDetailsProps {
  application: Application;
  execution: IExecution;
  now: number;
  /** whether the execution's pipeline is one the user tracks */
  tracked: boolean;
  onToggleTracked: () => void;
  onSelectById: (executionId: string) => void;
  onClose: () => void;
}

type Tab = 'overview' | 'graph' | 'artifacts' | 'inputs' | 'json';
const NEEDS_FULL: Tab[] = ['artifacts', 'inputs', 'json'];

export function ExecutionDetails({
  application,
  execution,
  now,
  tracked,
  onToggleTracked,
  onSelectById,
  onClose,
}: IExecutionDetailsProps) {
  const { executionService } = useDeckRuntimeServices();
  const [tab, setTab] = React.useState<Tab>('overview');
  const [full, setFull] = React.useState<IExecution>(null);
  const [error, setError] = React.useState<string>(null);
  const [stageId, setStageId] = React.useState<string>(null);

  React.useEffect(() => {
    setTab('overview');
    setFull(null);
    setError(null);
    setStageId(null);
  }, [execution.id]);

  React.useEffect(() => {
    if (!NEEDS_FULL.includes(tab) || full) {
      return undefined;
    }
    let cancelled = false;
    executionService
      .getExecution(execution.id)
      .then((e) => !cancelled && setFull(e))
      .catch(() => !cancelled && setError('Could not load the full execution.'));
    return () => {
      cancelled = true;
    };
  }, [tab, execution.id]);

  const source: IExecution = full || execution;
  const artifactGroups = React.useMemo(() => (full ? buildArtifactGroups(full) : []), [full]);
  const trigger: any = execution.trigger || {};
  const artifactCount =
    (trigger.artifactCount || 0) + (execution.stages || []).reduce((n, s) => n + (s.hints?.artifactCount || 0), 0);
  const tabLabel = (t: Tab) =>
    t === 'json'
      ? 'JSON'
      : t === 'graph'
      ? 'Graph'
      : t === 'artifacts'
      ? `Artifacts${artifactCount ? ` (${artifactCount})` : ''}`
      : t === 'inputs'
      ? `Inputs${trigger.parameterCount ? ` (${trigger.parameterCount})` : ''}`
      : 'Overview';

  const stages = (execution.stages || []).filter((s) => s.startTime || s.status !== 'NOT_STARTED');
  const finished = (execution.stages || []).filter((s) => s.endTime).length;
  const failedStages = (execution.stages || []).filter(
    (s) => (execution.failedStageIds || []).includes(s.id) || s.status === 'TERMINAL',
  );
  const children = (execution.stages || []).filter((s) => s.hints?.childExecutionId);
  const permalink = `${window.location.origin}/#/applications/${application.name}/executions/${execution.id}`;
  const act = (op: 'cancel' | 'pause' | 'resume') => {
    const p =
      op === 'cancel'
        ? executionService.cancelExecution(application, execution.id)
        : op === 'pause'
        ? executionService.pauseExecution(application, execution.id)
        : executionService.resumeExecution(application, execution.id);
    p.catch((e: any) => setError(typeof e === 'string' ? e : `Could not ${op} the execution.`));
  };

  return (
    <div className="explorer-details" data-execution-id={execution.id}>
      <div className="explorer-details-header">
        <span className={`explorer-pill tone-${statusTone(execution.status)}`}>{statusLabel(execution.status)}</span>
        <div className="explorer-spacer" />
        <button className="link" onClick={() => navigator.clipboard?.writeText(permalink)}>
          Copy link
        </button>
        {execution.status === 'RUNNING' && (
          <button className="link" onClick={() => act('pause')}>
            Pause
          </button>
        )}
        {execution.status === 'PAUSED' && (
          <button className="link" onClick={() => act('resume')}>
            Resume
          </button>
        )}
        {isActive(execution) && (
          <button className="link danger" onClick={() => act('cancel')}>
            Cancel
          </button>
        )}
        <button className="link" onClick={onClose} aria-label="Close details">
          ✕
        </button>
      </div>
      <h3 className="explorer-details-title">{execution.name}</h3>
      {execution.pipelineConfigId && (
        <label className="explorer-track-label" title="Tracked pipelines can be shown on their own">
          <input type="checkbox" className="explorer-track-detail" checked={tracked} onChange={onToggleTracked} /> Track
          this pipeline
        </label>
      )}
      <div className="explorer-mono explorer-subtle">{execution.id}</div>
      {error && <div className="alert alert-danger">{error}</div>}

      <div className="explorer-tabs">
        {(['overview', 'graph', 'artifacts', 'inputs', 'json'] as Tab[]).map((t) => (
          <button key={t} className={tab === t ? 'active' : ''} onClick={() => setTab(t)}>
            {tabLabel(t)}
          </button>
        ))}
      </div>

      {tab === 'graph' ? (
        <>
          <StageGraph
            execution={execution}
            now={now}
            selectedStageId={stageId}
            onSelectStage={(s) => setStageId(s.id)}
          />
          {(() => {
            const stage = (execution.stages || []).find((s) => s.id === stageId);
            return stage ? (
              <div className="explorer-stage-panel" data-stage-panel={stage.id}>
                <div>
                  <span className={`explorer-glyph tone-${statusTone(stage.status)}`}>{statusGlyph(stage.status)}</span>{' '}
                  <b>{stage.name}</b> <span className="explorer-subtle">{stage.type}</span> ·{' '}
                  {statusLabel(stage.status)}
                </div>
                {stage.hints?.failureMessage && (
                  <div className="explorer-timeline-failure">{stage.hints.failureMessage}</div>
                )}
                {stage.hints?.serverGroups?.length > 0 && (
                  <div>Server groups: {stage.hints.serverGroups.join(', ')}</div>
                )}
                {stage.hints?.requiredArtifactCount > 0 && (
                  <div className={stage.hints.unresolvedArtifactCount ? 'explorer-unresolved' : ''}>
                    Needs {stage.hints.requiredArtifactCount} artifact(s)
                    {stage.hints.unresolvedArtifactCount ? `, ${stage.hints.unresolvedArtifactCount} not resolved` : ''}
                  </div>
                )}
                {stage.hints?.accounts?.length > 0 && <div>Accounts: {stage.hints.accounts.join(', ')}</div>}
                {stage.hints?.labelLines?.map((l: string) => (
                  <div key={l} className="explorer-mono">
                    {l}
                  </div>
                ))}
                {stage.hints?.childExecutionId && (
                  <button className="link" onClick={() => onSelectById(stage.hints.childExecutionId)}>
                    Open child execution
                  </button>
                )}
              </div>
            ) : (
              <div className="explorer-subtle explorer-hint">Select a stage to see what it did.</div>
            );
          })()}
        </>
      ) : tab === 'artifacts' ? (
        <ArtifactsPanel groups={artifactGroups} loading={!full && !error} />
      ) : tab === 'inputs' ? (
        <InputsPanel execution={source} loaded={!!full} loading={!full && !error} />
      ) : tab === 'json' ? (
        <pre className="explorer-json">{full ? JSON.stringify(full, null, 2) : error ? '' : 'Loading…'}</pre>
      ) : (
        <>
          <div className="explorer-stats">
            <div className="explorer-stat">
              <label>Started</label>
              <div>{formatAgo(execution.startTime || execution.buildTime, now) || '-'}</div>
            </div>
            <div className="explorer-stat">
              <label>Duration</label>
              <div>{formatDuration(executionDuration(execution, now))}</div>
            </div>
            <div className="explorer-stat">
              <label>Stages</label>
              <div>
                {finished} of {(execution.stages || []).length}
              </div>
            </div>
            <div className="explorer-stat">
              <label>User</label>
              <div>{execution.user || execution.trigger?.user || '-'}</div>
            </div>
          </div>

          {failedStages.length > 0 && (
            <div className="explorer-failure">
              <strong>{failedStages.length === 1 ? 'Failed stage' : 'Failed stages'}</strong>
              {failedStages.map((s) => (
                <div key={s.id}>
                  <b>{s.name}</b>: {s.hints?.failureMessage || 'no message in the summary'}
                  {s.hints?.failureMessageTruncated && ' …'}
                </div>
              ))}
            </div>
          )}

          <h4>Stages</h4>
          <StageTimeline execution={{ ...execution, stages }} now={now} />

          <h4>Context</h4>
          <dl className="explorer-context">
            <dt>Application</dt>
            <dd>{execution.application}</dd>
            <dt>Trigger</dt>
            <dd>{triggerDescription(execution) || '-'}</dd>
            {execution.deploymentTargets?.length > 0 && (
              <>
                <dt>Accounts</dt>
                <dd>{execution.deploymentTargets.join(', ')}</dd>
              </>
            )}
            {execution.parent && (
              <>
                <dt>Started by</dt>
                <dd>
                  {execution.parent.denied || !execution.parent.executionId ? (
                    'another pipeline you cannot view'
                  ) : (
                    <button className="link" onClick={() => onSelectById(execution.parent.executionId)}>
                      {execution.parent.application}: {execution.parent.executionId}
                    </button>
                  )}
                </dd>
              </>
            )}
            {children.length > 0 && (
              <>
                <dt>Started</dt>
                <dd>
                  {children.map((s) => (
                    <div key={s.id}>
                      <button className="link" onClick={() => onSelectById(s.hints.childExecutionId)}>
                        {s.name}: {s.hints.childExecutionId}
                      </button>
                    </div>
                  ))}
                </dd>
              </>
            )}
          </dl>
        </>
      )}
    </div>
  );
}
