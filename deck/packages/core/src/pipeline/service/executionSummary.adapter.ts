import type { IExecution, IExecutionStage, IExecutionTrigger } from '../../domain';
import type { IExecutionSummary, IStageSummary, ITriggerSummary } from '../../domain/IExecutionSummary';

/**
 * Converts an execution summary into the IExecution shape the pipelines views already render, so the views do not
 * need to know which endpoint the data came from.
 *
 * The result is *unhydrated*: stage context, outputs and tasks are empty and trigger parameters and artifacts are not
 * present. A small context is synthesised from the summary hints only for keys the existing list code reads (group,
 * comments, alias, cloud provider, failure text, wait time and server groups). ExecutionService.hydrate() replaces all
 * of it with the real data on demand.
 */
export function summaryToExecution(summary: IExecutionSummary): IExecution {
  const execution = ({
    id: summary.id,
    application: summary.application,
    name: summary.name,
    pipelineConfigId: summary.pipelineConfigId,
    status: summary.status,
    buildTime: summary.buildTime,
    startTime: summary.startTime,
    endTime: summary.endTime,
    canceledBy: summary.canceledBy,
    cancellationReason: summary.cancellationReason,
    limitConcurrent: summary.limitConcurrent,
    keepWaitingPipelines: summary.keepWaitingPipelines,
    user: summary.user,
    authentication: { user: summary.user },
    trigger: summaryToTrigger(summary),
    stages: (summary.stages || []).map(summaryToStage),
    deploymentTargets: deploymentTargets(summary),
    failedStageIds: summary.failedStageIds || [],
    rootExecutionId: summary.rootExecutionId,
    parent: summary.parent,
    context: {},
    hydrated: false,
    fromSummary: true,
  } as unknown) as IExecution;
  return execution;
}

function deploymentTargets(summary: IExecutionSummary): string[] {
  const accounts = new Set<string>();
  (summary.stages || []).forEach((stage) => (stage.hints?.accounts || []).forEach((a) => accounts.add(a)));
  return Array.from(accounts)
    .filter((a) => !!a && !a.includes('${'))
    .sort();
}

function summaryToTrigger(summary: IExecutionSummary): IExecutionTrigger {
  const trigger: ITriggerSummary = summary.trigger || { type: 'unknown' };
  const result: any = {
    type: trigger.type,
    user: trigger.user || summary.user,
    dryRun: trigger.dryRun,
    parameters: {},
    artifacts: [],
    resolvedExpectedArtifacts: [],
    parameterCount: trigger.parameterCount || 0,
    artifactCount: trigger.artifactCount || 0,
    expectedArtifactCount: trigger.expectedArtifactCount || 0,
  };
  if (trigger.buildInfo) {
    result.buildInfo = { ...trigger.buildInfo };
  }
  if (summary.parent && !summary.parent.denied) {
    result.parentPipelineId = summary.parent.executionId;
    result.parentPipelineApplication = summary.parent.application;
    result.parentPipelineStageId = summary.parent.stageId;
  }
  return result as IExecutionTrigger;
}

function summaryToStage(stage: IStageSummary): IExecutionStage {
  const hints = stage.hints || {};
  const context: { [key: string]: any } = {};
  if (stage.group) {
    context.group = stage.group;
  }
  if (stage.comments) {
    context.comments = stage.comments;
  }
  if (stage.alias) {
    context.alias = stage.alias;
  }
  if (stage.cloudProvider) {
    context.cloudProvider = stage.cloudProvider;
  }
  if (hints.failureMessage) {
    context.exception = { details: { errors: [hints.failureMessage] } };
  }
  if (hints.waitSeconds !== undefined && hints.waitSeconds !== null) {
    context.waitTime = hints.waitSeconds;
  }
  if (hints.serverGroups && hints.serverGroups.length) {
    context['deploy.server.groups'] = serverGroupsByRegion(hints.serverGroups);
  }
  return ({
    id: stage.id,
    refId: stage.refId,
    name: stage.name,
    type: stage.type,
    status: stage.status,
    startTime: stage.startTime,
    endTime: stage.endTime,
    requisiteStageRefIds: stage.requisiteStageRefIds || [],
    parentStageId: stage.parentStageId,
    syntheticStageOwner: stage.syntheticStageOwner,
    context,
    outputs: {},
    tasks: [],
    hints,
  } as unknown) as IExecutionStage;
}

/** "region/name" entries back into the {region: [name]} shape stages carry in context['deploy.server.groups']. */
function serverGroupsByRegion(entries: string[]): { [region: string]: string[] } {
  const byRegion: { [region: string]: string[] } = {};
  entries.forEach((entry) => {
    const slash = entry.indexOf('/');
    const region = slash < 0 ? 'unknown' : entry.substring(0, slash);
    const name = slash < 0 ? entry : entry.substring(slash + 1);
    (byRegion[region] = byRegion[region] || []).push(name);
  });
  return byRegion;
}
