import React from 'react';

import type { IExecution } from '../../../domain';
import { buildTimeline, formatDuration, statusGlyph, statusLabel, statusTone } from './explorer.utils';

export interface IStageTimelineProps {
  execution: IExecution;
  now: number;
}

/** A gantt-style view of an execution's stages, drawn from summary data only (no hydration needed). */
export function StageTimeline({ execution, now }: IStageTimelineProps) {
  const { bars, spanMs } = buildTimeline(execution, now);
  const ticks = [0, 0.25, 0.5, 0.75, 1];
  return (
    <div className="explorer-timeline">
      {bars.map(({ stage, left, width, durationMs }) => {
        const failure = stage.hints?.failureMessage;
        return (
          <div key={stage.id} className="explorer-timeline-row" data-stage-status={stage.status}>
            <div className="explorer-timeline-label" title={`${stage.name} (${stage.type})`}>
              <span className={`explorer-glyph tone-${statusTone(stage.status)}`} title={statusLabel(stage.status)}>
                {statusGlyph(stage.status)}
              </span>
              <span className="explorer-timeline-name">{stage.name}</span>
              {stage.hints?.unresolvedArtifactCount > 0 && (
                <span className="explorer-unresolved" title="Required artifacts that nothing resolved">
                  {stage.hints.unresolvedArtifactCount} of {stage.hints.requiredArtifactCount} artifacts not resolved
                </span>
              )}
              {stage.hints?.serverGroups?.length > 0 && (
                <span className="explorer-subtle">{stage.hints.serverGroups[0]}</span>
              )}
            </div>
            <div className="explorer-timeline-track">
              {durationMs !== null && (
                <div
                  className={`explorer-bar tone-${statusTone(stage.status)}`}
                  style={{ left: `${left}%`, width: `${Math.min(width, 100 - left)}%` }}
                />
              )}
            </div>
            <div className="explorer-timeline-duration">{durationMs === null ? '' : formatDuration(durationMs)}</div>
            {failure && (
              <div className="explorer-timeline-failure">
                {failure}
                {stage.hints.failureMessageTruncated ? ' …' : ''}
              </div>
            )}
          </div>
        );
      })}
      <div className="explorer-timeline-row explorer-timeline-axis">
        <div className="explorer-timeline-label" />
        <div className="explorer-timeline-track">
          {ticks.map((t) => (
            <span key={t} className="explorer-tick" style={{ left: `${t * 100}%` }}>
              {formatDuration(spanMs * t)}
            </span>
          ))}
        </div>
        <div className="explorer-timeline-duration" />
      </div>
    </div>
  );
}
