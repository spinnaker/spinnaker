import { cloneDeep, sortBy } from 'lodash';

import { REST } from '../../../api/ApiService';
import { AuthenticationService } from '../../../authentication/AuthenticationService';
import { ViewStateCache } from '../../../cache/viewStateCache';
import type { IPipeline } from '../../../domain/IPipeline';
import type { IStage } from '../../../domain/IStage';

import { PipelineTemplateV2Service } from '../templates/v2/pipelineTemplateV2.service';

function allPromises<T>(promises: Array<PromiseLike<T>>): Promise<T[]> {
  return Promise.all(promises);
}

function resolvePromise<T>(value: T): Promise<T> {
  return Promise.resolve(value);
}

export interface ITriggerPipelineResponse {
  eventId: string;
  ref: string;
}
export class PipelineConfigService {
  private static configViewStateCache = ViewStateCache.createCache('pipelineConfig', { version: 2 });

  private static buildViewStateCacheKey(applicationName: string, pipelineName: string): string {
    return `${applicationName}:${pipelineName}`;
  }

  public static getAllPipelineConfigs(): Promise<IPipeline[]> {
    return REST('/pipelineConfigs').get();
  }

  public static getPipelinesForApplication(applicationName: string): Promise<IPipeline[]> {
    return REST('/applications')
      .path(applicationName, 'pipelineConfigs')
      .get()
      .then((pipelines: IPipeline[]) => {
        pipelines.forEach((p) => (p.stages = p.stages || []));
        return this.sortPipelines(pipelines);
      });
  }

  public static getPipelineForApplication(applicationName: string, pipelineName: string): Promise<IPipeline> {
    return REST('/applications').path(applicationName, 'pipelineConfigs', pipelineName).get();
  }

  public static getStrategiesForApplication(applicationName: string): Promise<IPipeline[]> {
    return REST('/applications')
      .path(applicationName, 'strategyConfigs')
      .get()
      .then((pipelines: IPipeline[]) => {
        pipelines.forEach((p) => (p.stages = p.stages || []));
        return this.sortPipelines(pipelines);
      });
  }

  public static getHistory(id: string, isStrategy: boolean, count = 20): Promise<IPipeline[]> {
    const endpoint = isStrategy ? 'strategyConfigs' : 'pipelineConfigs';
    return REST(endpoint).path(id, 'history').query({ limit: count }).get();
  }

  public static deletePipeline(applicationName: string, pipeline: IPipeline, pipelineName: string): Promise<void> {
    const endpoint = pipeline.strategy ? 'strategies' : 'pipelines';
    return REST(endpoint).path(applicationName, pipelineName.trim()).delete();
  }

  public static savePipeline(toSave: IPipeline): Promise<void> {
    let pipeline = cloneDeep(toSave);
    delete pipeline.isNew;
    pipeline.name = pipeline.name.trim();
    if (Array.isArray(pipeline.stages)) {
      pipeline.stages.forEach(function (stage) {
        delete stage.isNew;
        if (!stage.name) {
          delete stage.name;
        }
      });
    }
    if (PipelineTemplateV2Service.isV2PipelineConfig(pipeline)) {
      pipeline = PipelineTemplateV2Service.filterInheritedConfig(pipeline) as IPipeline;
    }

    const endpoint = pipeline.strategy ? 'strategies' : 'pipelines';
    return REST(endpoint).query({ staleCheck: true }).post(pipeline);
  }

  public static reorderPipelines(
    application: string,
    idsToIndices: { [key: string]: number },
    isStrategy = false,
  ): Promise<void> {
    const type = isStrategy ? 'strategies' : 'pipelines';
    return REST('/actions').path(type, 'reorder').post({
      application,
      idsToIndices,
    });
  }

  public static renamePipeline(
    applicationName: string,
    pipeline: IPipeline,
    currentName: string,
    newName: string,
  ): Promise<void> {
    this.configViewStateCache.remove(this.buildViewStateCacheKey(applicationName, currentName));
    pipeline.name = newName.trim();
    const endpoint = pipeline.strategy ? 'strategies' : 'pipelines';
    return REST(endpoint).path(pipeline.id).put(pipeline);
  }

  public static triggerPipeline(applicationName: string, pipelineName: string, body: any = {}): Promise<string> {
    body.user = AuthenticationService.getAuthenticatedUser().name;
    return REST('/pipelines/v2')
      .path(applicationName, pipelineName)
      .post(body)
      .then((result: ITriggerPipelineResponse) => {
        return result.ref.split('/').pop();
      });
  }

  // Returns each downstream stage id once, nearest first. Each stage and edge is visited once, so the cost stays
  // linear when branches fan out and join again (the number of paths through such a graph grows exponentially).
  public static getDownstreamStageIds(
    map: Map<string | number, Array<string | number>>,
    stage: string | number,
  ): Array<string | number> {
    if (!map || !stage) {
      return [];
    }
    const visited = new Set<string | number>([stage]);
    const downstreamStages: Array<string | number> = [];
    for (let i = -1; i < downstreamStages.length; i++) {
      const current = i < 0 ? stage : downstreamStages[i];
      (map.get(current) || []).forEach((child) => {
        if (!visited.has(child)) {
          visited.add(child);
          downstreamStages.push(child);
        }
      });
    }
    return downstreamStages;
  }

  public static getDependencyCandidateStages(pipeline: IPipeline, stage: IStage): IStage[] {
    const grouped = PipelineConfigService.groupStagesByRequisiteStageRefIds(pipeline);

    const downstreamIds = new Set(PipelineConfigService.getDownstreamStageIds(grouped, stage.refId));

    return pipeline.stages.filter((stageToTest: IStage) => {
      return (
        stage !== stageToTest &&
        stageToTest.requisiteStageRefIds &&
        !downstreamIds.has(stageToTest.refId) &&
        stage.requisiteStageRefIds &&
        !stage.requisiteStageRefIds.includes(stageToTest.refId)
      );
    });
  }

  private static groupStagesByRequisiteStageRefIds(pipeline: IPipeline) {
    return pipeline.stages.reduce((acc, obj) => {
      const parent = obj['refId'];
      if (obj['requisiteStageRefIds'] === undefined) {
        obj['requisiteStageRefIds'] = [];
      }
      obj.requisiteStageRefIds.forEach((child) => {
        const values = acc.get(child);
        if (values && values.length) {
          values.push(parent);
        } else {
          acc.set(child, [parent]);
        }
      });
      return acc;
    }, new Map<string | number, Array<string | number>>());
  }

  // Returns each upstream stage once, depth first, with the parents of a stage in pipeline order. Each stage and edge
  // is visited once, so the cost stays linear when branches fan out and join again (the number of paths through such
  // a graph grows exponentially). A stage that is its own ancestor is not returned.
  public static getAllUpstreamDependencies(pipeline: IPipeline, stage: IStage): IStage[] {
    if (!pipeline || !stage || !stage.requisiteStageRefIds || !stage.requisiteStageRefIds.length) {
      return [];
    }
    const stages = pipeline.stages || [];
    const indicesByRefId = new Map<string | number, number[]>();
    stages.forEach((candidate, index) => {
      const indices = indicesByRefId.get(candidate.refId);
      if (indices) {
        indices.push(index);
      } else {
        indicesByRefId.set(candidate.refId, [index]);
      }
    });
    const parentIndices = (child: IStage): number[] => {
      const indices = new Set<number>();
      (child.requisiteStageRefIds || []).forEach((refId) =>
        (indicesByRefId.get(refId) || []).forEach((index) => indices.add(index)),
      );
      return Array.from(indices).sort((a, b) => a - b);
    };

    const visited = new Set<IStage>([stage]);
    const upstreamStages: IStage[] = [];
    // Parents are pushed in reverse, so the first parent is visited first
    const toVisit = parentIndices(stage).reverse();
    while (toVisit.length) {
      const current = stages[toVisit.pop()];
      if (visited.has(current)) {
        continue;
      }
      visited.add(current);
      upstreamStages.push(current);
      const parents = parentIndices(current);
      for (let i = parents.length - 1; i >= 0; i--) {
        if (!visited.has(stages[parents[i]])) {
          toVisit.push(parents[i]);
        }
      }
    }
    return upstreamStages;
  }

  private static sortPipelines(pipelines: IPipeline[]): Promise<IPipeline[]> {
    const sorted = sortBy(pipelines, ['index', 'name']);

    // if there are pipelines with a bad index, fix that
    const toReindex: Array<Promise<void>> = [];
    if (sorted && sorted.length) {
      sorted.forEach((pipeline, index) => {
        if (pipeline.index !== index) {
          pipeline.index = index;
          toReindex.push(this.savePipeline(pipeline));
        }
      });
      if (toReindex.length) {
        return allPromises(toReindex).then(() => sorted);
      }
    }
    return resolvePromise(sorted);
  }
}
