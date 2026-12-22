/**
 * Response of GET /applications/{app}/pipelines/summary (Orca ExecutionSummary). Intentionally carries no stage
 * context, outputs or tasks, and no trigger parameter values or artifacts, only counts and bounded hints.
 */
export interface IStageHints {
  accounts?: string[];
  accountCount?: number;
  labelLines?: string[];
  failureMessage?: string;
  failureMessageTruncated?: boolean;
  childExecutionId?: string;
  artifactCount?: number;
  manifestCount?: number;
  /** expected artifacts the stage refers to in order to run, and how many of them nothing resolved */
  requiredArtifactCount?: number;
  unresolvedArtifactCount?: number;
  serverGroups?: string[];
  serverGroupCount?: number;
  waitSeconds?: number;
}

export interface IStageSummary {
  id: string;
  refId: string;
  name: string;
  type: string;
  status: string;
  startTime?: number;
  endTime?: number;
  requisiteStageRefIds?: string[];
  parentStageId?: string;
  syntheticStageOwner?: string;
  group?: string;
  comments?: string;
  alias?: string;
  cloudProvider?: string;
  hints?: IStageHints;
}

export interface IParentSummary {
  executionId?: string;
  application?: string;
  stageId?: string;
  relation: 'stage' | 'trigger';
  denied?: boolean;
}

export interface ITriggerSummary {
  type: string;
  user?: string;
  dryRun?: boolean;
  buildInfo?: { name?: string; number?: number; url?: string };
  parameterCount?: number;
  artifactCount?: number;
  expectedArtifactCount?: number;
}

export interface IExecutionSummary {
  id: string;
  application: string;
  name: string;
  pipelineConfigId?: string;
  status: string;
  buildTime?: number;
  startTime?: number;
  endTime?: number;
  failedStageIds?: string[];
  parent?: IParentSummary;
  rootExecutionId?: string;
  canceledBy?: string;
  cancellationReason?: string;
  limitConcurrent?: boolean;
  keepWaitingPipelines?: boolean;
  user?: string;
  trigger?: ITriggerSummary;
  stages: IStageSummary[];
}

export interface IExecutionSummaryPage {
  items: IExecutionSummary[];
  serverTime?: number;
  nextCursor?: string;
}
