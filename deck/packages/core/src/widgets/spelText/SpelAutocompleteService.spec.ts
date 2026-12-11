import { SpelAutocompleteService } from './SpelAutocompleteService';
import type { IExecution, IPipeline, IStage } from '../../domain';
import type { ExecutionService } from '../../pipeline';
import { nativePromiseService } from '../../utils/nativePromiseService';

describe('SpelAutocompleteService', () => {
  describe('addPipelineInfo', () => {
    it('should not include "cfServiceKey" when "createServiceKey" stage not present', () => {
      const pipeline: IPipeline & IExecution = {
        application: 'app',
        id: 'id',
        index: 1,
        keepWaitingPipelines: false,
        limitConcurrent: false,
        name: 'pipeline',
        stages: [],
        strategy: false,
        triggers: [],
        parameterConfig: [],
      } as IPipeline & IExecution;
      const spelAutocompleteService = new SpelAutocompleteService(nativePromiseService, {} as ExecutionService);

      const results = spelAutocompleteService.buildTextCompleteConfig(pipeline);

      const helperFunctionsConfig = results.find((r) => r.id === 'helper functions');
      const callbackSpy = vi.fn();
      helperFunctionsConfig.search('cfS', callbackSpy);
      expect(callbackSpy).toHaveBeenCalledWith([]);
    });

    it('should include "cfServiceKey" when "createServiceKey" stage is present', () => {
      const pipeline: IPipeline & IExecution = {
        application: 'app',
        id: 'id',
        index: 1,
        keepWaitingPipelines: false,
        limitConcurrent: false,
        name: 'pipeline',
        stages: [
          {
            name: 'Create Service Key',
            refId: 'ref-id',
            requisiteStageRefIds: [],
            type: 'createServiceKey',
          } as IStage,
        ],
        strategy: false,
        triggers: [],
        parameterConfig: [],
      } as IPipeline & IExecution;
      const spelAutocompleteService = new SpelAutocompleteService(nativePromiseService, {} as ExecutionService);

      const results = spelAutocompleteService.buildTextCompleteConfig(pipeline);

      const helperFunctionsConfig = results.find((r) => r.id === 'helper functions');
      const callbackSpy = vi.fn();
      helperFunctionsConfig.search('cfS', callbackSpy);
      expect(callbackSpy).toHaveBeenCalledWith(['cfServiceKey']);
    });
  });

  it('should include helper functions that match search parameter', () => {
    const pipeline: IPipeline & IExecution = {
      application: 'app',
      id: 'id',
      index: 1,
      keepWaitingPipelines: false,
      limitConcurrent: false,
      name: 'pipeline',
      stages: [
        {
          name: 'Create Service Key',
          refId: 'ref-id',
          requisiteStageRefIds: [],
          type: 'createServiceKey',
        } as IStage,
      ],
      strategy: false,
      triggers: [],
      parameterConfig: [],
    } as IPipeline & IExecution;
    const spelAutocompleteService = new SpelAutocompleteService(nativePromiseService, {} as ExecutionService);

    const results = spelAutocompleteService.buildTextCompleteConfig(pipeline);

    const helperFunctionsConfig = results.find((r) => r.id === 'helper functions');
    const callbackSpy = vi.fn();
    helperFunctionsConfig.search('to', callbackSpy);
    expect(callbackSpy).toHaveBeenCalledWith(['toBoolean', 'toFloat', 'toInt', 'toJson', 'toBase64']);
  });

  it('escapes stage names and execution values in suggestion markup', () => {
    const payload = '<img src=x onerror=alert(1)>';
    const pipeline = ({
      application: 'app',
      id: 'id',
      name: 'pipeline',
      stages: [{ name: payload, refId: '1', requisiteStageRefIds: [], type: 'wait' } as IStage],
      triggers: [],
      parameterConfig: [],
      trigger: { type: 'manual', user: payload },
    } as unknown) as IPipeline & IExecution;
    const results = new SpelAutocompleteService(nativePromiseService, {} as ExecutionService).buildTextCompleteConfig(
      pipeline,
    );
    const params = results.find((r) => r.id === 'params');
    const trigger = results.find((r) => r.id === 'trigger config: manual');
    const stageParam = vi.fn();
    const triggerValue = vi.fn();
    params.search('img', stageParam);
    trigger.search('user', triggerValue);

    const stageMarkup = params.template(stageParam.mock.calls[0][0][0]);
    const valueMarkup = trigger.template(triggerValue.mock.calls[0][0][0]);

    expect(stageMarkup).toBe('<span class="marker stage"></span> &lt;img src=x onerror=alert(1)&gt;');
    expect(valueMarkup).not.toContain('<img');
    expect(valueMarkup).toContain('title="&lt;img src=x onerror=alert(1)&gt;"');
  });
});
