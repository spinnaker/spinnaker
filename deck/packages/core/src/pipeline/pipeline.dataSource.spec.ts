import type { Application } from '../application/application.model';
import { ApplicationModelBuilder } from '../application/applicationModel.builder';
import { ApplicationDataSourceRegistry } from '../application/service/ApplicationDataSourceRegistry';
import { PipelineConfigService } from './config/services/PipelineConfigService';
import { SETTINGS } from '../config/settings';
import { registerPipelineDataSources } from './pipeline.dataSource';

describe('Pipeline Data Source', function () {
  const promiseService = {
    all: (promises: PromiseLike<any>[]) => Promise.all(promises),
    resolve: <T>(value: T | PromiseLike<T>) => Promise.resolve(value),
  };
  let application: Application, executionService: any;

  beforeEach(() => {
    ApplicationDataSourceRegistry.clearDataSources();
    executionService = {
      getExecutions: () => Promise.resolve([]),
      getRunningExecutions: () => Promise.resolve([]),
      getLocks: () => Promise.resolve([]),
      transformExecutions: () => undefined,
      addExecutionsToApplication: (_application: Application, executions: any[]) => executions,
      mergeRunningExecutionsIntoExecutions: () => undefined,
      removeCompletedExecutionsFromRunningData: () => undefined,
    };
    registerPipelineDataSources(promiseService, executionService, {
      addExecutionsToServerGroups: () => undefined,
    });
  });

  afterEach(() => ApplicationDataSourceRegistry.clearDataSources());

  const waitForRefresh = (dataSource: any) =>
    new Promise<void>((resolve) => dataSource.onNextRefresh(resolve, resolve));

  async function refreshDataSource(dataSource: any) {
    const refreshComplete = waitForRefresh(dataSource);
    dataSource.refresh();
    await refreshComplete;
  }

  async function configureApplication() {
    ApplicationDataSourceRegistry.registerDataSource({ key: 'serverGroups', defaultData: [] });
    application = ApplicationModelBuilder.createApplicationForTests(
      'app',
      ...ApplicationDataSourceRegistry.getDataSources(),
    );
    const refreshes = application.dataSources.map(waitForRefresh);
    application.refresh();
    await Promise.all(refreshes);
  }

  describe('loading executions', function () {
    beforeEach(function () {
      vi.spyOn(executionService, 'getRunningExecutions').mockReturnValue(Promise.resolve([]));
      vi.spyOn(PipelineConfigService, 'getPipelinesForApplication').mockReturnValue(Promise.resolve([]));
      vi.spyOn(PipelineConfigService, 'getStrategiesForApplication').mockReturnValue(Promise.resolve([]));
    });

    it('loads executions and sets appropriate flags', async function () {
      vi.spyOn(executionService, 'getExecutions').mockReturnValue(
        Promise.resolve([{ status: 'SUCCEEDED', stages: [] }]),
      );
      await configureApplication();
      const refreshComplete = waitForRefresh(application.getDataSource('executions'));
      application.getDataSource('executions').activate();
      await refreshComplete;
      expect(application.getDataSource('executions').loaded).toBe(true);
      expect(application.getDataSource('executions').loading).toBe(false);
      expect(application.getDataSource('executions').loadFailure).toBe(false);
    });

    it('sets appropriate flags when execution load fails', async function () {
      vi.spyOn(executionService, 'getExecutions').mockReturnValue(Promise.reject(null));
      await configureApplication();
      const refreshComplete = waitForRefresh(application.getDataSource('executions'));
      application.getDataSource('executions').activate();
      await refreshComplete;
      expect(application.getDataSource('executions').loaded).toBe(false);
      expect(application.getDataSource('executions').loading).toBe(false);
      expect(application.getDataSource('executions').loadFailure).toBe(true);
    });
  });

  describe('reload executions', function () {
    beforeEach(function () {
      vi.spyOn(executionService, 'getRunningExecutions').mockReturnValue(Promise.resolve([]));
      vi.spyOn(PipelineConfigService, 'getPipelinesForApplication').mockReturnValue(Promise.resolve([]));
      vi.spyOn(PipelineConfigService, 'getStrategiesForApplication').mockReturnValue(Promise.resolve([]));
    });

    it('reloads executions and sets appropriate flags', async function () {
      vi.spyOn(executionService, 'getExecutions').mockReturnValue(Promise.resolve([]));
      await configureApplication();
      let refreshComplete = waitForRefresh(application.getDataSource('executions'));
      application.getDataSource('executions').activate();
      await refreshComplete;
      expect(application.getDataSource('executions').loaded).toBe(true);
      expect(application.getDataSource('executions').loading).toBe(false);
      expect(application.getDataSource('executions').loadFailure).toBe(false);

      refreshComplete = waitForRefresh(application.getDataSource('executions'));
      application.getDataSource('executions').refresh();
      expect(application.getDataSource('executions').loading).toBe(true);

      await refreshComplete;
      expect(application.getDataSource('executions').loaded).toBe(true);
      expect(application.getDataSource('executions').loading).toBe(false);
      expect(application.getDataSource('executions').loadFailure).toBe(false);
    });

    it('sets appropriate flags when executions reload fails; subscriber is responsible for error checking', async function () {
      vi.spyOn(executionService, 'getExecutions').mockReturnValue(Promise.reject(null));
      let errorsHandled = 0;
      let successesHandled = 0;
      await configureApplication();
      const initialRefresh = waitForRefresh(application.getDataSource('executions'));
      application.getDataSource('executions').activate();
      await initialRefresh;

      application.getDataSource('executions').onRefresh(
        () => successesHandled++,
        () => errorsHandled++,
      );

      await refreshDataSource(application.getDataSource('executions'));

      expect(application.getDataSource('executions').loading).toBe(false);
      expect(application.getDataSource('executions').loadFailure).toBe(true);

      await refreshDataSource(application.getDataSource('executions'));

      expect(successesHandled).toBe(0);
      expect(errorsHandled).toBe(2);
    });
  });

  describe('loading pipeline configs', function () {
    beforeEach(function () {
      vi.spyOn(executionService, 'getRunningExecutions').mockReturnValue(Promise.resolve([]));
      vi.spyOn(executionService, 'getExecutions').mockReturnValue(Promise.resolve([]));
    });

    it('loads configs and sets appropriate flags', async function () {
      vi.spyOn(PipelineConfigService, 'getPipelinesForApplication').mockReturnValue(Promise.resolve([]));
      vi.spyOn(PipelineConfigService, 'getStrategiesForApplication').mockReturnValue(Promise.resolve([]));
      await configureApplication();
      application.getDataSource('pipelineConfigs').activate();

      const refreshComplete = waitForRefresh(application.getDataSource('pipelineConfigs'));
      application.getDataSource('pipelineConfigs').refresh();
      expect(application.getDataSource('pipelineConfigs').loading).toBe(true);
      await refreshComplete;
      expect(application.getDataSource('pipelineConfigs').loaded).toBe(true);
      expect(application.getDataSource('pipelineConfigs').loading).toBe(false);
      expect(application.getDataSource('pipelineConfigs').loadFailure).toBe(false);
    });

    it('sets appropriate flags when pipeline config reload fails; subscriber is responsible for error checking', async function () {
      vi.spyOn(PipelineConfigService, 'getPipelinesForApplication').mockReturnValue(Promise.resolve([]));
      vi.spyOn(PipelineConfigService, 'getStrategiesForApplication').mockReturnValue(Promise.reject([]));
      let errorsHandled = 0;
      let successesHandled = 0;
      await configureApplication();
      application.getDataSource('pipelineConfigs').activate();

      application.getDataSource('pipelineConfigs').onRefresh(
        () => successesHandled++,
        () => errorsHandled++,
      );
      await refreshDataSource(application.getDataSource('pipelineConfigs'));

      expect(application.getDataSource('pipelineConfigs').loading).toBe(false);
      expect(application.getDataSource('pipelineConfigs').loadFailure).toBe(true);

      await refreshDataSource(application.getDataSource('pipelineConfigs'));

      expect(errorsHandled).toBe(2);
      expect(successesHandled).toBe(0);
    });

    describe('feature.strategies', function () {
      let originalStrategies: boolean;

      beforeEach(function () {
        originalStrategies = SETTINGS.feature.strategies;
        vi.spyOn(PipelineConfigService, 'getPipelinesForApplication').mockReturnValue(Promise.resolve([]));
      });

      afterEach(function () {
        SETTINGS.feature.strategies = originalStrategies;
      });

      async function loadPipelineConfigs() {
        await configureApplication();
        const refreshComplete = waitForRefresh(application.getDataSource('pipelineConfigs'));
        application.getDataSource('pipelineConfigs').activate();
        await refreshComplete;
      }

      it('fetches strategy configs when the setting is undefined', async function () {
        delete SETTINGS.feature.strategies;
        const strategies = [{ id: 'strategy-1' }];
        vi.spyOn(PipelineConfigService, 'getStrategiesForApplication').mockReturnValue(
          Promise.resolve(strategies as any),
        );
        await loadPipelineConfigs();
        expect(PipelineConfigService.getStrategiesForApplication).toHaveBeenCalledWith('app');
        expect((application as any).strategyConfigs.data).toEqual(strategies);
      });

      it('fetches strategy configs when the setting is true', async function () {
        SETTINGS.feature.strategies = true;
        vi.spyOn(PipelineConfigService, 'getStrategiesForApplication').mockReturnValue(Promise.resolve([]));
        await loadPipelineConfigs();
        expect(PipelineConfigService.getStrategiesForApplication).toHaveBeenCalledWith('app');
      });

      it('skips the strategy fetch and uses an empty list when the setting is false', async function () {
        SETTINGS.feature.strategies = false;
        vi.spyOn(PipelineConfigService, 'getStrategiesForApplication').mockReturnValue(Promise.resolve([]));
        await loadPipelineConfigs();
        expect(PipelineConfigService.getStrategiesForApplication).not.toHaveBeenCalled();
        expect((application as any).strategyConfigs.data).toEqual([]);
        expect(application.getDataSource('pipelineConfigs').loaded).toBe(true);
      });
    });
  });
});
