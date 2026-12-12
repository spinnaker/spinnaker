import { summaryToExecution } from './executionSummary.adapter';
import type { IExecutionSummary } from '../../domain/IExecutionSummary';

const summary = (overrides: Partial<IExecutionSummary> = {}): IExecutionSummary => ({
  id: '01EXEC',
  application: 'myapp',
  name: 'deploy',
  pipelineConfigId: 'cfg-1',
  status: 'RUNNING',
  buildTime: 1000,
  startTime: 2000,
  user: 'someone@example.com',
  trigger: { type: 'jenkins', user: 'ci', parameterCount: 2, artifactCount: 1, buildInfo: { name: 'job', number: 7 } },
  stages: [
    {
      id: 's1',
      refId: '1',
      name: 'Deploy',
      type: 'deploy',
      status: 'TERMINAL',
      group: 'Prod',
      hints: {
        accounts: ['prod', 'stage'],
        failureMessage: 'Quota exceeded',
        serverGroups: ['us-east-1/app-v001', 'us-east-1/app-v002', 'eu-west-1/app-v001'],
      },
    },
    { id: 's2', refId: '2', name: 'Pause', type: 'wait', status: 'RUNNING', hints: { waitSeconds: 90 } },
  ],
  ...overrides,
});

describe('summaryToExecution', () => {
  it('is unhydrated and marked as coming from a summary', () => {
    const execution = summaryToExecution(summary());
    expect(execution.hydrated).toBe(false);
    expect(execution.fromSummary).toBe(true);
    expect(execution.authentication.user).toBe('someone@example.com');
  });

  it('has no stage context beyond what the list reads', () => {
    const [deploy] = summaryToExecution(summary()).stages;
    expect(deploy.tasks).toEqual([]);
    expect(deploy.outputs).toEqual({});
    expect(deploy.context.group).toBe('Prod');
    expect(Object.keys(deploy.context).sort()).toEqual(['deploy.server.groups', 'exception', 'group']);
  });

  it('maps hints to the keys the list code already reads', () => {
    const [deploy, wait] = summaryToExecution(summary()).stages;
    expect(deploy.context.exception.details.errors).toEqual(['Quota exceeded']);
    expect(deploy.context['deploy.server.groups']).toEqual({
      'us-east-1': ['app-v001', 'app-v002'],
      'eu-west-1': ['app-v001'],
    });
    expect(wait.context.waitTime).toBe(90);
  });

  it('takes deployment targets from account hints, sorted and without SpEL expressions', () => {
    const execution = summaryToExecution(
      summary({
        stages: [
          {
            id: 'a',
            refId: '1',
            name: 'a',
            type: 'deploy',
            status: 'SUCCEEDED',
            hints: { accounts: ['prod', '${x}'] },
          },
          { id: 'b', refId: '2', name: 'b', type: 'deploy', status: 'SUCCEEDED', hints: { accounts: ['dev', 'prod'] } },
        ],
      }),
    );
    expect(execution.deploymentTargets).toEqual(['dev', 'prod']);
  });

  it('keeps trigger counts but no parameter values or artifacts', () => {
    const trigger: any = summaryToExecution(summary()).trigger;
    expect(trigger.parameters).toEqual({});
    expect(trigger.artifacts).toEqual([]);
    expect(trigger.parameterCount).toBe(2);
    expect(trigger.buildInfo.number).toBe(7);
  });

  it('links a readable parent and leaves a denied one unlinked', () => {
    const readable: any = summaryToExecution(
      summary({ parent: { relation: 'stage', executionId: 'P', application: 'other', stageId: 'ps' } }),
    ).trigger;
    expect(readable.parentPipelineId).toBe('P');
    expect(readable.parentPipelineApplication).toBe('other');

    const denied: any = summaryToExecution(summary({ parent: { relation: 'stage', denied: true } })).trigger;
    expect(denied.parentPipelineId).toBeUndefined();
  });
});
