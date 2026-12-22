import React from 'react';

import type { IExecution, IExecutionStage } from '../../../domain';
import { buildStageGraph, formatDuration, GRAPH_NODE, statusGlyph, statusLabel, statusTone } from './explorer.utils';

export interface IStageGraphProps {
  execution: IExecution;
  now: number;
  selectedStageId: string;
  onSelectStage: (stage: IExecutionStage) => void;
}

/** The dependency graph of an execution: stages in layers, edges for requisiteStageRefIds. */
export function StageGraph({ execution, now, selectedStageId, onSelectStage }: IStageGraphProps) {
  const graph = React.useMemo(() => buildStageGraph(execution), [execution]);
  const { width: w, height: h } = GRAPH_NODE;
  return (
    <div className="explorer-graph">
      <svg width={graph.width} height={graph.height} role="group" aria-label="Stage dependency graph">
        {graph.edges.map(({ from, to }) => {
          const x1 = from.x + w;
          const y1 = from.y + h / 2;
          const x2 = to.x;
          const y2 = to.y + h / 2;
          const mid = (x1 + x2) / 2;
          const tone = statusTone(from.stage.status);
          return (
            <path
              key={`${from.stage.id}-${to.stage.id}`}
              className={`explorer-edge tone-${tone}`}
              d={`M${x1},${y1} C${mid},${y1} ${mid},${y2} ${x2},${y2}`}
              fill="none"
            />
          );
        })}
        {graph.nodes.map((node) => {
          const stage = node.stage;
          const tone = statusTone(stage.status);
          const duration = stage.startTime ? (stage.endTime || Math.max(now, stage.startTime)) - stage.startTime : null;
          return (
            <g
              key={stage.id}
              className={`explorer-node tone-${tone}${stage.id === selectedStageId ? ' selected' : ''}`}
              data-stage-id={stage.id}
              data-stage-status={stage.status}
              transform={`translate(${node.x},${node.y})`}
              role="button"
              tabIndex={0}
              aria-label={`${stage.name}, ${statusLabel(stage.status)}`}
              aria-pressed={stage.id === selectedStageId}
              onClick={() => onSelectStage(stage)}
              onKeyDown={(e) => {
                if (e.key === 'Enter' || e.key === ' ') {
                  e.preventDefault();
                  onSelectStage(stage);
                }
              }}
            >
              <rect width={w} height={h} rx={6} />
              <circle cx={20} cy={h / 2} r={11} className="explorer-node-icon" />
              <text x={20} y={h / 2 + 4} textAnchor="middle" className="explorer-node-glyph">
                {statusGlyph(stage.status)}
              </text>
              <text x={38} y={h / 2 - 3} className="explorer-node-name">
                {stage.name.length > 22 ? `${stage.name.slice(0, 21)}…` : stage.name}
              </text>
              <text x={38} y={h / 2 + 12} className="explorer-node-sub">
                {[
                  statusLabel(stage.status),
                  stage.type,
                  duration !== null ? formatDuration(duration) : null,
                  node.syntheticCount ? `+${node.syntheticCount}` : null,
                ]
                  .filter((v) => v)
                  .join(' · ')}
              </text>
            </g>
          );
        })}
      </svg>
    </div>
  );
}
