/**
 * Builds a deterministic, anonymized "busy application" for the summary API: pipeline configs plus several hundred
 * execution summaries (running, waiting on manual judgment, failed, canceled, succeeded, and parent/child pairs).
 *
 * The shapes follow Orca's ExecutionSummary (see packages/core/src/domain/IExecutionSummary.ts) and the sizes and stage
 * mix are modelled on summaries sampled from a real instance. Nothing here is real data: names, accounts and users are
 * made up. Everything is derived from `now` and `seed`, so a run is reproducible.
 */

const APPLICATION = 'payments';

const ACCOUNTS = ['prod-us', 'prod-eu', 'staging', 'dev'];
const USERS = ['alex@example.com', 'sam@example.com', 'robin@example.com', 'ci-bot@example.com'];

// A small seeded PRNG (mulberry32) so fixtures are stable between runs.
const prng = (seed) => () => {
  seed = (seed + 0x6d2b79f5) | 0;
  let t = Math.imul(seed ^ (seed >>> 15), 1 | seed);
  t = (t + Math.imul(t ^ (t >>> 7), 61 | t)) ^ t;
  return ((t ^ (t >>> 14)) >>> 0) / 4294967296;
};

const CONFIGS = [
  {
    id: 'cfg-build',
    name: 'Build and Test',
    trigger: 'jenkins',
    stages: ['jenkins:Unit tests', 'jenkins:Integration tests', 'bake:Bake image'],
  },
  {
    id: 'cfg-staging',
    name: 'Deploy to Staging',
    trigger: 'webhook',
    stages: ['deploy:Deploy staging', 'wait:Soak', 'runJob:Smoke test'],
  },
  {
    id: 'cfg-prod',
    name: 'Deploy to Production',
    trigger: 'pipeline',
    stages: ['manualJudgment:Approve release', 'deploy:Deploy us', 'deploy:Deploy eu', 'wait:Bake time'],
  },
  {
    id: 'cfg-canary',
    name: 'Canary Analysis',
    trigger: 'cron',
    stages: ['deploy:Deploy canary', 'wait:Observe', 'checkPreconditions:Check metrics'],
  },
  {
    id: 'cfg-rollback',
    name: 'Rollback',
    trigger: 'manual',
    stages: ['manualJudgment:Confirm rollback', 'deploy:Restore previous'],
  },
  {
    id: 'cfg-promote',
    name: 'Promote Release',
    trigger: 'cron',
    stages: ['pipeline:Run staging', 'pipeline:Run production'],
  },
];

const IDLE_MESSAGES = [
  'Timeout waiting for server group to reach healthy state',
  'Quota exceeded for resource pods in namespace payments',
  'Deployment failed: ImagePullBackOff for payments-api:1.42',
  'Precondition check failed: error rate above threshold',
  'No eligible ready server groups found to scale down',
];

// pipelines with four or more stages fan out after the first stage and join before the fourth, like many real ones
const requisites = (i, count) => {
  if (i === 0) {
    return [];
  }
  if (count >= 4 && (i === 1 || i === 2)) {
    return ['1'];
  }
  if (count >= 4 && i === 3) {
    return ['2', '3'];
  }
  return [String(i)];
};

const SERVICES = [
  'billing',
  'ledger',
  'checkout',
  'search',
  'inventory',
  'shipping',
  'identity',
  'catalog',
  'notify',
  'audit',
];
const KINDS = [
  { suffix: 'build', trigger: 'jenkins', stages: ['jenkins:Build', 'deploy:Deploy to dev'] },
  { suffix: 'deploy-staging', trigger: 'webhook', stages: ['bake:Bake', 'deploy:Deploy staging', 'wait:Soak'] },
  { suffix: 'deploy-prod', trigger: 'manual', stages: ['manualJudgment:Approve', 'deploy:Deploy prod'] },
  {
    suffix: 'canary',
    trigger: 'cron',
    stages: ['deploy:Deploy canary', 'wait:Observe', 'checkPreconditions:Check metrics'],
  },
];

const TEAMS = {
  billing: 'payments',
  ledger: 'payments',
  checkout: 'payments',
  search: 'commerce',
  catalog: 'commerce',
  inventory: 'commerce',
  shipping: 'logistics',
  notify: 'logistics',
  identity: 'platform',
  audit: 'platform',
};

/** `count` more pipeline definitions, named like a large organisation's (service-kind), for the "hundreds of pipelines" case */
const generatedConfigs = (count) =>
  Array.from({ length: count }, (_, i) => {
    const service = `${SERVICES[i % SERVICES.length]}${Math.floor(i / (SERVICES.length * KINDS.length)) || ''}`;
    const kind = KINDS[Math.floor(i / SERVICES.length) % KINDS.length];
    const tags = [
      { name: 'team', value: TEAMS[SERVICES[i % SERVICES.length]] },
      { name: 'tier', value: kind.suffix === 'deploy-prod' ? 'prod' : 'nonprod' },
    ];
    return { id: `cfg-gen-${i}`, name: `${service}-${kind.suffix}`, trigger: kind.trigger, stages: kind.stages, tags };
  });

const ulid = (n) => `01SUMMARY${String(n).padStart(8, '0')}`;

export function buildScenario({ now = Date.now(), seed = 42, total = 300, extraPipelines = 0 } = {}) {
  const rnd = prng(seed);
  const generated = generatedConfigs(extraPipelines);
  const allConfigs = [...CONFIGS, ...generated];
  const pick = (list) => list[Math.floor(rnd() * list.length)];
  const minutes = (n) => n * 60 * 1000;

  const pipelineConfigs = allConfigs.map((c, index) => ({
    application: APPLICATION,
    id: c.id,
    index,
    keepWaitingPipelines: false,
    lastModifiedBy: 'anonymous',
    limitConcurrent: false,
    name: c.name,
    tags: c.tags || [{ name: 'team', value: 'payments' }],
    stages: c.stages.map((s, i) => ({
      name: s.split(':')[1],
      refId: String(i + 1),
      requisiteStageRefIds: requisites(i, c.stages.length),
      type: s.split(':')[0],
    })),
    triggers: [],
    updateTs: String(now - minutes(60 * 24 * 30)),
  }));

  const items = [];
  const addExecution = (n, config, fate, ageMinutes) => {
    const id = ulid(n);
    const start = now - minutes(ageMinutes);
    const account = pick(ACCOUNTS);
    const specs = config.stages.map((s) => s.split(':'));
    const failAt = fate === 'failed' ? Math.floor(rnd() * specs.length) : -1;
    const runAt = ['running', 'waiting'].includes(fate)
      ? Math.min(specs.length - 1, Math.floor(rnd() * specs.length))
      : -1;
    let cursor = start;
    let previousDuration = 0;
    const stages = specs.map(([type, name], i) => {
      const duration = minutes(1 + Math.floor(rnd() * 8));
      const parallel = specs.length >= 4 && i === 2;
      const stage = {
        id: `${id}-s${i + 1}`,
        refId: String(i + 1),
        name,
        type,
        status: 'SUCCEEDED',
        startTime: parallel ? cursor - previousDuration : cursor,
        endTime: parallel ? cursor - previousDuration + duration : cursor + duration,
        requisiteStageRefIds: requisites(i, specs.length),
        parentStageId: null,
        syntheticStageOwner: null,
        group: null,
        comments: null,
        alias: null,
        cloudProvider: type === 'deploy' || type === 'runJob' ? 'kubernetes' : null,
        hints: {
          accounts: [],
          accountCount: 0,
          labelLines: [],
          failureMessage: null,
          failureMessageTruncated: false,
          childExecutionId: null,
          artifactCount: 0,
          manifestCount: 0,
        },
      };
      if (type === 'deploy' || type === 'runJob') {
        stage.hints.accounts = [account];
        stage.hints.accountCount = 1;
        stage.hints.manifestCount = 1 + Math.floor(rnd() * 3);
        stage.hints.artifactCount = 1;
        stage.hints.requiredArtifactCount = 2;
        stage.hints.unresolvedArtifactCount = ['failed', 'canceled'].includes(fate) ? 1 : 0;
        stage.hints.serverGroups = [`us-east-1/${config.id.replace('cfg-', '')}-v${100 + Math.floor(rnd() * 50)}`];
        stage.hints.serverGroupCount = 1;
      }
      if (type === 'jenkins') {
        stage.hints.labelLines = [`${name.toLowerCase().replace(/ /g, '-')} #${1000 + Math.floor(rnd() * 500)}`];
      }
      if (type === 'wait') {
        stage.hints.waitSeconds = pick([60, 300, 900, 1800]);
      }
      if (i === failAt) {
        stage.status = 'TERMINAL';
        stage.hints.failureMessage = pick(IDLE_MESSAGES);
      } else if (failAt >= 0 && i > failAt) {
        stage.status = 'NOT_STARTED';
        stage.startTime = null;
        stage.endTime = null;
      } else if (runAt >= 0 && i === runAt) {
        stage.status = type === 'manualJudgment' || fate === 'waiting' ? 'RUNNING' : 'RUNNING';
        stage.endTime = null;
        if (type === 'manualJudgment') {
          stage.hints.labelLines = ['Approve to continue the release'];
        }
      } else if (runAt >= 0 && i > runAt) {
        stage.status = 'NOT_STARTED';
        stage.startTime = null;
        stage.endTime = null;
      }
      if (type === 'pipeline') {
        stage.hints.childExecutionId = `${id}-child-${i + 1}`;
      }
      previousDuration = duration;
      cursor = Math.max(cursor, stage.endTime || cursor);
      return stage;
    });

    const status =
      fate === 'failed'
        ? 'TERMINAL'
        : fate === 'canceled'
        ? 'CANCELED'
        : fate === 'running' || fate === 'waiting'
        ? 'RUNNING'
        : 'SUCCEEDED';
    if (fate === 'canceled') {
      stages.forEach((s, i) => {
        if (i >= 1) {
          s.status = i === 1 ? 'CANCELED' : 'NOT_STARTED';
          s.endTime = i === 1 ? start + minutes(3) : null;
          if (i > 1) {
            s.startTime = null;
          }
        }
      });
    }
    const user = pick(USERS);
    items.push({
      id,
      application: APPLICATION,
      name: config.name,
      pipelineConfigId: config.id,
      status,
      buildTime: start - 200,
      startTime: start,
      endTime: status === 'RUNNING' ? null : cursor,
      failedStageIds: stages.filter((s) => s.status === 'TERMINAL').map((s) => s.id),
      parent: null,
      rootExecutionId: id,
      canceledBy: fate === 'canceled' ? user : null,
      cancellationReason: fate === 'canceled' ? 'Superseded by a newer release' : null,
      limitConcurrent: false,
      keepWaitingPipelines: false,
      user,
      trigger: {
        type: config.trigger,
        user,
        dryRun: false,
        buildInfo:
          config.trigger === 'jenkins'
            ? { name: 'payments-ci', number: 2000 + n, url: 'https://ci.example.com/job/payments-ci/' + (2000 + n) }
            : null,
        parameterCount: config.trigger === 'manual' ? 2 : 0,
        artifactCount: 1,
        expectedArtifactCount: 1,
      },
      stages,
    });
    return id;
  };

  // The mix is chosen to look like a busy application: a lot running or waiting, a visible failure tail.
  const mix = [
    ['running', 0.12],
    ['waiting', 0.1],
    ['failed', 0.12],
    ['canceled', 0.04],
    ['succeeded', 0.62],
  ];
  for (let n = 1; n <= total; n++) {
    let roll = rnd();
    let fate = 'succeeded';
    for (const [name, weight] of mix) {
      if (roll < weight) {
        fate = name;
        break;
      }
      roll -= weight;
    }
    const config = CONFIGS[n % CONFIGS.length];
    const age = ['running', 'waiting'].includes(fate) ? Math.floor(rnd() * 90) : Math.floor(rnd() * 60 * 24 * 10);
    addExecution(n, config, fate, age);
  }

  // the long tail: many pipelines, most of them quiet, a few busy and a few failing
  for (let m = 1; m <= generated.length * 2 && generated.length; m++) {
    const config = generated[Math.floor(rnd() ** 2 * generated.length)];
    const roll = rnd();
    const fate = roll < 0.06 ? 'running' : roll < 0.2 ? 'failed' : 'succeeded';
    const age = fate === 'running' ? Math.floor(rnd() * 40) : Math.floor(rnd() * 60 * 24 * 6);
    addExecution(total + m, config, fate, age);
  }

  // Wire parent/child: each execution of "Promote Release" starts real children for its pipeline stages.
  const promotes = items.filter((e) => e.pipelineConfigId === 'cfg-promote');
  promotes.forEach((parentExec) => {
    parentExec.stages
      .filter((s) => s.type === 'pipeline')
      .forEach((stage, i) => {
        const childId = stage.hints.childExecutionId;
        const childConfig = i === 0 ? CONFIGS[1] : CONFIGS[2];
        const childStatus = stage.status === 'NOT_STARTED' ? null : stage.status;
        if (!childStatus) {
          stage.hints.childExecutionId = null;
          return;
        }
        const idx = items.length + 1;
        const before = items.length;
        addExecution(
          idx,
          childConfig,
          childStatus === 'TERMINAL' ? 'failed' : childStatus === 'RUNNING' ? 'running' : 'succeeded',
          5,
        );
        const child = items[before];
        child.id = childId;
        child.stages.forEach((s) => (s.id = s.id.replace(ulid(idx), childId)));
        child.trigger.type = 'pipeline';
        child.parent = {
          executionId: parentExec.id,
          application: APPLICATION,
          stageId: stage.id,
          relation: 'stage',
          denied: false,
        };
        child.rootExecutionId = parentExec.id;
      });
  });

  items.sort((a, b) => b.buildTime - a.buildTime || (a.id < b.id ? 1 : -1));
  return { application: APPLICATION, pipelineConfigs, items, serverTime: now };
}

const DEPLOY_CONFIG = {
  id: 'artifact-config',
  type: 'github/file',
  name: 'deploy/config.yml',
  version: 'a1b2c3d',
  reference: 'https://api.github.com/repos/example/payments/contents/deploy/config.yml',
};

const DOCKER_IMAGE = {
  id: 'artifact-image',
  type: 'docker/image',
  name: 'registry.example.com/payments/api',
  version: 'v2.41.0',
  reference: 'registry.example.com/payments/api:v2.41.0',
  metadata: { registry: 'registry.example.com' },
};

/** The full execution Orca would return for GET /pipelines/{id}: the summary plus the detail a summary leaves out. */
export function fullExecutionFor(scenario, id) {
  const item = scenario.items.find((i) => i.id === id);
  if (!item) {
    return null;
  }
  return {
    ...item,
    type: 'PIPELINE',
    canceled: item.status === 'CANCELED',
    initialConfig: {},
    notifications: [],
    origin: 'api',
    authentication: { user: item.user, allowedAccounts: [] },
    trigger: {
      ...item.trigger,
      parameters:
        item.trigger.parameterCount > 0
          ? { environment: 'production', releaseNotes: 'Release notes for this deploy. '.repeat(120) }
          : {},
      artifacts: [DOCKER_IMAGE],
      resolvedExpectedArtifacts: [
        { id: 'expected-image', matchArtifact: { type: 'docker/image' }, boundArtifact: DOCKER_IMAGE },
        // the deploy config is found for runs that got far enough to need it
        {
          id: 'expected-config',
          matchArtifact: { type: 'github/file', name: 'deploy/config.yml' },
          boundArtifact: ['TERMINAL', 'CANCELED', 'NOT_STARTED'].includes(item.status) ? null : DEPLOY_CONFIG,
        },
      ],
    },
    stages: item.stages.map((s) => ({
      ...s,
      context: {
        group: s.group,
        comments: s.comments,
        ...(s.hints.artifactCount ? { requiredArtifactIds: ['expected-image', 'expected-config'] } : {}),
      },
      outputs: {},
      tasks: [],
    })),
  };
}

/** A summary page for the request's query, mimicking what Orca does (statuses, ids, pipelineConfigIds, cursor paging). */
export function pageFor(scenario, query = {}) {
  const csv = (v) => (v ? String(v).split(',').filter(Boolean) : null);
  const statuses = csv(query.statuses);
  const ids = csv(query.ids);
  const configIds = csv(query.pipelineConfigIds);
  const limit = Number(query.limit) || 5;
  const pageSize = Math.min(Number(query.pageSize) || 25, 100);

  const perConfig = {};
  let items = scenario.items.filter((e) => {
    if (ids) {
      return ids.includes(e.id);
    }
    if (statuses && !statuses.includes(e.status)) {
      return false;
    }
    if (configIds && !configIds.includes(e.pipelineConfigId)) {
      return false;
    }
    perConfig[e.pipelineConfigId] = (perConfig[e.pipelineConfigId] || 0) + 1;
    return perConfig[e.pipelineConfigId] <= limit;
  });
  const start = query.cursor ? Number(query.cursor) : 0;
  const slice = items.slice(start, start + pageSize);
  const next = start + pageSize < items.length ? String(start + pageSize) : null;
  return { items: slice, serverTime: scenario.serverTime, nextCursor: next };
}
