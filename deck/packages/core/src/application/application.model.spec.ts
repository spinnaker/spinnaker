import { Application } from './application.model';
import { ApplicationModelBuilder } from './applicationModel.builder';
import type { ClusterService } from '../cluster/cluster.service';
import { SETTINGS } from '../config/settings';
import type { IEntityTag, IEntityTags, IInstanceCounts, ILoadBalancer, IServerGroup } from '../domain';
import { registerLoadBalancerDataSource } from '../loadBalancer/loadBalancer.dataSource';
import type { LoadBalancerReader } from '../loadBalancer/loadBalancer.read.service';
import { registerSecurityGroupDataSource } from '../securityGroup/securityGroup.dataSource';
import type { SecurityGroupReader } from '../securityGroup/securityGroupReader.service';
import { registerServerGroupDataSource } from '../serverGroup/serverGroup.dataSource';
import { nativePromiseService } from '../utils/nativePromiseService';
import type { IDataSourceConfig } from './service/applicationDataSource';
import { ApplicationDataSourceRegistry } from './service/ApplicationDataSourceRegistry';

describe('Application Model', function () {
  let application: Application,
    securityGroupReader: SecurityGroupReader,
    loadBalancerReader: LoadBalancerReader,
    clusterService: ClusterService;

  beforeEach(() => {
    ApplicationDataSourceRegistry.clearDataSources();
    securityGroupReader = {
      loadSecurityGroupsByApplicationName: () => Promise.resolve([]),
      loadSecurityGroups: () => Promise.resolve([]),
      getApplicationSecurityGroups: () => Promise.resolve([]),
    } as any;
    loadBalancerReader = { loadLoadBalancers: () => Promise.resolve([]) } as any;
    clusterService = {
      loadServerGroups: () => Promise.resolve([]),
      createServerGroupClusters: () => [],
      addServerGroupsToApplication: (_application: Application, serverGroups: IServerGroup[]) => serverGroups,
      addTasksToServerGroups: () => undefined,
      addExecutionsToServerGroups: () => undefined,
    } as any;
    registerSecurityGroupDataSource(securityGroupReader);
    registerServerGroupDataSource(clusterService);
    registerLoadBalancerDataSource(nativePromiseService, loadBalancerReader);
  });

  afterEach(() => {
    ApplicationDataSourceRegistry.clearDataSources();
  });

  async function flushPromise<T>(promise: PromiseLike<T>): Promise<T> {
    return Promise.resolve(promise);
  }

  async function configureApplication(
    serverGroups: any[],
    loadBalancers: any[],
    securityGroupsByApplicationName: any[],
  ) {
    vi.spyOn(securityGroupReader, 'loadSecurityGroupsByApplicationName').mockReturnValue(
      Promise.resolve(securityGroupsByApplicationName),
    );
    vi.spyOn(loadBalancerReader, 'loadLoadBalancers').mockReturnValue(Promise.resolve(loadBalancers));
    vi.spyOn(clusterService, 'loadServerGroups').mockReturnValue(Promise.resolve(serverGroups));
    vi.spyOn(securityGroupReader, 'loadSecurityGroups').mockReturnValue(Promise.resolve([] as any));
    vi.spyOn(securityGroupReader, 'getApplicationSecurityGroups').mockImplementation(function (
      _app: Application,
      groupsByName: any[],
    ) {
      return Promise.resolve(groupsByName || []);
    });
    application = ApplicationModelBuilder.createApplicationForTests(
      'app',
      ...ApplicationDataSourceRegistry.getDataSources(),
    );
    await flushPromise(application.refresh());
  }

  describe('refresh subscriptions', () => {
    it('notifies callbacks without a lifecycle object until explicitly unsubscribed', () => {
      application = ApplicationModelBuilder.createApplicationForTests('app');
      const onRefresh = vi.fn();
      const onError = vi.fn();
      const unsubscribe = application.onRefresh(onRefresh, onError);
      const refreshError = new Error('refresh failed');

      (application as any).refreshStream.next(null);
      (application as any).refreshFailureStream.next(refreshError);

      expect(onRefresh).toHaveBeenCalledExactlyOnceWith(null);
      expect(onError).toHaveBeenCalledExactlyOnceWith(refreshError);

      unsubscribe();
      (application as any).refreshStream.next(null);
      (application as any).refreshFailureStream.next(refreshError);

      expect(onRefresh).toHaveBeenCalledTimes(1);
      expect(onError).toHaveBeenCalledTimes(1);
    });
  });

  describe('auto refresh', () => {
    const POLL = 30000;
    let tick: () => void;

    beforeEach(() => {
      vi.useFakeTimers();
      vi.setSystemTime(1_000_000);
    });

    afterEach(() => {
      vi.useRealTimers();
    });

    /** Builds an application with one data source that is loaded, and whose auto-refresh is driven by tick(). */
    async function setup(config: Partial<IDataSourceConfig<string[]>>, loadTimeMs = 0) {
      const loader = vi.fn(() =>
        loadTimeMs
          ? new Promise<string[]>((resolve) => setTimeout(() => resolve(['a']), loadTimeMs))
          : Promise.resolve(['a']),
      );
      const scheduler = {
        subscribe: (next: () => void) => {
          tick = next;
          return { unsubscribe: () => undefined };
        },
        unsubscribe: () => undefined,
      };
      application = new Application('app', scheduler, [
        { key: 'source', defaultData: [], loader, onLoad: (_app, data) => Promise.resolve(data), ...config },
      ]);
      application.enableAutoRefresh();
      // let the data source's internal stream start before the first refresh
      await vi.advanceTimersByTimeAsync(0);
      application.refresh();
      await vi.advanceTimersByTimeAsync(loadTimeMs);
      expect(application.getDataSource('source').loaded).toBe(true);
      loader.mockClear();
      return loader;
    }

    async function tickAfter(ms: number) {
      await vi.advanceTimersByTimeAsync(ms);
      tick();
      await vi.advanceTimersByTimeAsync(0);
    }

    [undefined, 0, NaN].forEach((refreshIntervalMs) => {
      it(`refreshes on every tick, however early, when the interval is ${refreshIntervalMs}`, async () => {
        const loader = await setup({ refreshIntervalMs });

        await tickAfter(POLL - 5);
        expect(loader).toHaveBeenCalledTimes(1);
        await tickAfter(1);
        expect(loader).toHaveBeenCalledTimes(2);
      });
    });

    [true, false].forEach((visible) => {
      it(`skips a data source with visible=${visible} until its interval has passed`, async () => {
        const loader = await setup({ visible, refreshIntervalMs: POLL * 2 });

        await tickAfter(POLL);
        expect(loader).not.toHaveBeenCalled();
        await tickAfter(POLL);
        expect(loader).toHaveBeenCalledTimes(1);
        await tickAfter(POLL);
        expect(loader).toHaveBeenCalledTimes(1);
        await tickAfter(POLL);
        expect(loader).toHaveBeenCalledTimes(2);
      });
    });

    it('still refreshes other data sources and completes the cycle when one is skipped', async () => {
      const loader = await setup({ refreshIntervalMs: POLL * 2 });
      const otherRefresh = vi.fn(() => Promise.resolve());
      application.dataSources.push({ visible: true, isAutoRefreshDue: () => true, refresh: otherRefresh } as any);
      const onRefresh = vi.fn();
      application.onRefresh(onRefresh);

      await tickAfter(POLL);
      expect(loader).not.toHaveBeenCalled();
      expect(otherRefresh).toHaveBeenCalledTimes(1);
      expect(onRefresh).toHaveBeenCalledTimes(1);
    });

    it('treats the interval as passed when the tick is slightly early', async () => {
      const loader = await setup({ refreshIntervalMs: POLL * 2 });

      await tickAfter(POLL * 2 - 20);
      expect(loader).toHaveBeenCalledTimes(1);
    });

    it('measures the interval from the start of the previous fetch, not its end', async () => {
      const loadTimeMs = 5000;
      const loader = await setup({ refreshIntervalMs: POLL * 2 }, loadTimeMs);

      await tickAfter(POLL * 2 - loadTimeMs);
      expect(loader).toHaveBeenCalledTimes(1);
    });

    it('never skips a forced or manual refresh', async () => {
      const loader = await setup({ refreshIntervalMs: POLL * 2 });

      application.refresh(true);
      await vi.advanceTimersByTimeAsync(0);
      expect(loader).toHaveBeenCalledTimes(1);

      application.refresh();
      await vi.advanceTimersByTimeAsync(0);
      expect(loader).toHaveBeenCalledTimes(2);

      application.getDataSource('source').refresh();
      await vi.advanceTimersByTimeAsync(0);
      expect(loader).toHaveBeenCalledTimes(3);
    });

    it('retries a failed load on the next tick', async () => {
      const loader = await setup({ refreshIntervalMs: POLL * 2 });
      loader.mockImplementationOnce(() => Promise.reject(new Error('failed')));
      application.refresh(true);
      await vi.advanceTimersByTimeAsync(0);
      expect(application.getDataSource('source').loadFailure).toBe(true);

      await tickAfter(POLL);
      expect(loader).toHaveBeenCalledTimes(2);
    });

    it('still clears a lazy data source that was deactivated before its interval passed', async () => {
      await setup({ refreshIntervalMs: POLL * 2 });
      const dataSource = application.getDataSource('source');
      dataSource.lazy = true;
      dataSource.deactivate();

      await tickAfter(POLL);
      expect(dataSource.loaded).toBe(false);
      expect(dataSource.data).toEqual([]);
    });
  });

  describe('clusters poll schedule', () => {
    afterEach(() => SETTINGS.resetToOriginal());

    function registeredInterval() {
      ApplicationDataSourceRegistry.clearDataSources();
      registerServerGroupDataSource(clusterService);
      return ApplicationDataSourceRegistry.getDataSources().find(({ key }) => key === 'serverGroups').refreshIntervalMs;
    }

    it('sets no interval on server groups by default', () => {
      delete SETTINGS.clustersPollSchedule;
      expect(registeredInterval()).toBeUndefined();
    });

    it('uses clustersPollSchedule as the server group interval', () => {
      SETTINGS.clustersPollSchedule = 120000;
      expect(registeredInterval()).toBe(120000);
    });
  });

  describe('lazy dataSources', function () {
    beforeEach(function () {
      ApplicationDataSourceRegistry.registerDataSource({
        key: 'lazySource',
        lazy: true,
        defaultData: [],
        loader: () => Promise.resolve(['a']),
        onLoad: (_app, data) => Promise.resolve(data),
      });
    });

    describe('activate', function () {
      it('refreshes section if not already active and not already loaded', async function () {
        await configureApplication([], [], []);
        vi.spyOn(application.getDataSource('lazySource'), 'refresh');

        application.getDataSource('lazySource').activate();
        await flushPromise(application.getDataSource('lazySource').ready());
        expect((application.getDataSource('lazySource').refresh as any).mock.calls.length).toBe(1);
        expect(application.getDataSource('lazySource').active).toBe(true);
        expect(application.getDataSource('lazySource').loaded).toBe(true);

        application.getDataSource('lazySource').deactivate();
        expect(application.getDataSource('lazySource').active).toBe(false);
        application.getDataSource('lazySource').activate();
        // not refreshed since still loaded
        expect(application.getDataSource('lazySource').active).toBe(true);
        expect((application.getDataSource('lazySource').refresh as any).mock.calls.length).toBe(1);

        application.getDataSource('lazySource').deactivate();
        application.getDataSource('lazySource').loaded = false;
        application.getDataSource('lazySource').activate();
        await flushPromise(application.getDataSource('lazySource').ready());
        expect((application.getDataSource('lazySource').refresh as any).mock.calls.length).toBe(2);
      });
    });

    describe('refresh behavior', function () {
      it('clears data on inactive lazy dataSources and sets loaded flag to false', async function () {
        await configureApplication([], [], []);

        expect(application.getDataSource('lazySource').active).toBeFalsy();

        application.getDataSource('lazySource').activate();
        await flushPromise(application.getDataSource('lazySource').ready());
        expect(application.getDataSource('lazySource').active).toBe(true);
        expect(application.getDataSource('lazySource').loaded).toBe(true);
        expect(application.getDataSource('lazySource').data.length).toBe(1);

        application.getDataSource('lazySource').deactivate();
        await flushPromise(application.refresh());

        expect(application.getDataSource('lazySource').data).toEqual([]);
        expect(application.getDataSource('lazySource').loaded).toBe(false);
      });

      it('adds entityTags that contain alerts if found on data', async function () {
        const alertTag: IEntityTag = { name: 'spinnaker_ui_alert:alert1', value: { message: 'an alert' } };
        const tags: IEntityTags = {
          id: 'zzzz',
          tags: [alertTag],
          tagsMetadata: null,
          entityRef: null,
          alerts: [alertTag],
          notices: [],
        };
        const nonAlertTags: IEntityTags = {
          id: 'zzzz',
          tags: [{ name: 'spinnaker_ui_notice:notice1', value: { message: 'a notice' } }],
          tagsMetadata: null,
          entityRef: null,
          alerts: [],
          notices: [{ name: 'spinnaker_ui_notice:notice1', value: { message: 'a notice' } }],
        };
        const serverGroups: IServerGroup[] = [
          {
            account: 'test',
            cloudProvider: 'aws',
            cluster: 'myapp',
            instanceCounts: null,
            instances: [],
            name: 'myapp-v001',
            region: 'us-east-1',
            type: 'aws',
            entityTags: tags,
          },
          {
            account: 'test',
            cloudProvider: 'aws',
            cluster: 'myapp',
            instanceCounts: null,
            instances: [],
            name: 'myapp-v001',
            region: 'us-east-1',
            type: 'aws',
            entityTags: nonAlertTags,
          },
          {
            account: 'test',
            cloudProvider: 'aws',
            cluster: 'myapp',
            instanceCounts: null,
            instances: [],
            name: 'myapp-no-alerts-v002',
            region: 'us-east-1',
            type: 'aws',
          },
        ];
        await configureApplication(serverGroups, [], []);
        expect(application.getDataSource('serverGroups').alerts).toEqual([tags]);
      });
    });

    describe('application ready', function () {
      it('ignores lazy dataSources when determining if application is ready', async function () {
        let isReady = false;
        await configureApplication([], [], []);

        application.ready().then(() => (isReady = true));
        await flushPromise(application.ready());
        expect(isReady).toBe(true);
      });
    });
  });

  describe('setting default credentials and regions', function () {
    it('sets default credentials and region from server group when only one account/region found', async function () {
      const serverGroups: IServerGroup[] = [
        {
          name: 'deck-test-v001',
          cluster: 'deck-test',
          account: 'test',
          region: 'us-west-2',
          type: 'aws',
          cloudProvider: 'aws',
          instances: [],
          instanceCounts: {} as IInstanceCounts,
        },
      ];
      const loadBalancers: ILoadBalancer[] = [];
      const securityGroupsByApplicationName: any[] = [];

      await configureApplication(serverGroups, loadBalancers, securityGroupsByApplicationName);
      expect(application.defaultCredentials.aws).toBe('test');
      expect(application.defaultRegions.aws).toBe('us-west-2');
    });

    it('sets default credentials and region from load balancer when only one account/region found', async function () {
      const serverGroups: IServerGroup[] = [];
      const loadBalancers: ILoadBalancer[] = [
        { name: 'deck-frontend', cloudProvider: 'gce', vpcId: 'vpc0', region: 'us-central-1', account: 'prod' },
      ];
      const securityGroupsByApplicationName: any[] = [];

      await configureApplication(serverGroups, loadBalancers, securityGroupsByApplicationName);
      expect(application.defaultCredentials.gce).toBe('prod');
      expect(application.defaultRegions.gce).toBe('us-central-1');
    });

    it('sets default credentials and region from firewall', async function () {
      const serverGroups: any[] = [];
      const loadBalancers: ILoadBalancer[] = [];
      const securityGroupsByApplicationName: any[] = [
        { name: 'deck-test', provider: 'cf', accountName: 'test', region: 'us-south-7' },
      ];

      await configureApplication(serverGroups, loadBalancers, securityGroupsByApplicationName);
      expect(application.defaultCredentials.cf).toBe('test');
      expect(application.defaultRegions.cf).toBe('us-south-7');
    });

    it('does not set defaults when multiple values found for the same provider', async function () {
      const serverGroups: IServerGroup[] = [];
      const loadBalancers: ILoadBalancer[] = [
        { name: 'deck-frontend', cloudProvider: 'aws', vpcId: 'vpcId', region: 'us-west-1', account: 'prod' },
      ];
      const securityGroupsByApplicationName: any[] = [
        { name: 'deck-test', provider: 'aws', accountName: 'test', region: 'us-east-1' },
      ];

      await configureApplication(serverGroups, loadBalancers, securityGroupsByApplicationName);
      expect(application.defaultCredentials.aws).toBeUndefined();
      expect(application.defaultRegions.aws).toBeUndefined();
    });

    it('sets default region or default credentials if possible', async function () {
      const serverGroups: IServerGroup[] = [];
      const loadBalancers: ILoadBalancer[] = [
        { name: 'deck-frontend', cloudProvider: 'aws', vpcId: 'vpcId', region: 'us-east-1', account: 'prod' },
      ];
      const securityGroupsByApplicationName: any[] = [
        { name: 'deck-test', provider: 'aws', accountName: 'test', region: 'us-east-1' },
      ];

      await configureApplication(serverGroups, loadBalancers, securityGroupsByApplicationName);
      expect(application.defaultCredentials.aws).toBeUndefined();
      expect(application.defaultRegions.aws).toBe('us-east-1');
    });

    it('sets default credentials, even if region cannot be set', async function () {
      const serverGroups: IServerGroup[] = [];
      const loadBalancers: ILoadBalancer[] = [
        { name: 'deck-frontend', cloudProvider: 'aws', vpcId: 'vpc0', region: 'us-east-1', account: 'test' },
      ];
      const securityGroupsByApplicationName: any[] = [
        { name: 'deck-test', provider: 'aws', accountName: 'test', region: 'us-west-1' },
      ];

      await configureApplication(serverGroups, loadBalancers, securityGroupsByApplicationName);
      expect(application.defaultCredentials.aws).toBe('test');
      expect(application.defaultRegions.aws).toBeUndefined();
    });

    it('should set defaults for multiple providers', async function () {
      const serverGroups: any[] = [
        {
          name: 'deck-test-v001',
          account: 'test',
          region: 'us-west-2',
          provider: 'aws',
          instances: [],
          instanceCounts: { up: 0, down: 0, starting: 0, unknown: 0, outOfService: 0 },
        },
        {
          name: 'deck-gce-v001',
          account: 'gce-test',
          region: 'us-central-1',
          provider: 'gce',
          instances: [],
          instanceCounts: { up: 0, down: 0, starting: 0, unknown: 0, outOfService: 0 },
        },
      ];
      const loadBalancers: ILoadBalancer[] = [
        {
          name: 'deck-frontend',
          account: 'gce-test',
          cloudProvider: 'gce',
          region: 'us-central-1',
          serverGroups: [],
        },
      ];
      const securityGroupsByApplicationName: any[] = [
        { name: 'deck-test', provider: 'aws', accountName: 'test', region: 'us-west-2' },
      ];

      await configureApplication(serverGroups, loadBalancers, securityGroupsByApplicationName);
      expect(application.defaultCredentials.aws).toBe('test');
      expect(application.defaultRegions.aws).toBe('us-west-2');
      expect(application.defaultCredentials.gce).toBe('gce-test');
      expect(application.defaultRegions.gce).toBe('us-central-1');
    });
  });
});
