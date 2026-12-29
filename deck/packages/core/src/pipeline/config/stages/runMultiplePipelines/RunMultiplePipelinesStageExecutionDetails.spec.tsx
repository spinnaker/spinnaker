import { UIRouterContext, UIRouterReact } from '@uirouter/react';
import { render, screen } from '@testing-library/react';
import React from 'react';

import { RunMultiplePipelinesStageExecutionDetails } from './RunMultiplePipelinesStageExecutionDetails';

describe('RunMultiplePipelinesStageExecutionDetails', () => {
  const renderDetails = (stage: any, runningExecutions: any[] = []) => {
    const router = new UIRouterReact();
    router.stateRegistry.register({
      name: 'home.applications.application.pipelines.executionDetails.execution',
      url: '/:application/:executionId',
    });
    const application = { name: 'app', getDataSource: () => ({ data: runningExecutions }) };
    const props: any = { application, current: 'pipelineConfig', name: 'pipelineConfig', stage };
    return render(
      <UIRouterContext.Provider value={router}>
        <RunMultiplePipelinesStageExecutionDetails {...props} />
      </UIRouterContext.Provider>,
    );
  };

  const executionIdToIdentifier = { 'child-1': 'from-context' };

  describe('running executions', () => {
    const runningExecution = (parentTrigger?: any) => ({
      application: 'app',
      id: 'child-1',
      name: 'child',
      runningTimeInMs: 1000,
      startTime: 1,
      status: 'RUNNING',
      trigger: {
        correlationId: 'stage-id_child',
        parentExecution: parentTrigger && { trigger: parentTrigger },
      },
    });
    const stage = () => ({ id: 'stage-id', context: { executionIdToIdentifier }, outputs: {} });

    it('prefers the identifier of the parent trigger', () => {
      renderDetails(stage(), [runningExecution({ executionIdentifier: 'from-trigger' })]);

      expect(screen.getByText('from-trigger')).toBeInTheDocument();
      expect(screen.getByTestId('cancel-btn')).toBeInTheDocument();
    });

    it('falls back to the identifier in the stage context', () => {
      renderDetails(stage(), [runningExecution({})]);

      expect(screen.getByText('from-context')).toBeInTheDocument();
    });

    it('renders executions without a parent execution', () => {
      renderDetails(stage(), [runningExecution()]);

      expect(screen.getByText('from-context')).toBeInTheDocument();
    });
  });

  describe('completed executions', () => {
    const execution = {
      artifactCreated: { account: 'account', location: 'namespace', manifestName: 'Deployment app' },
      endTime: 2,
      executionIdentifier: 'from-output',
      id: 'child-1',
      startTime: 1,
      status: 'SUCCEEDED',
    };

    it('prefers the identifier in the stage context', () => {
      renderDetails({ id: 'stage-id', context: { executionIdToIdentifier }, outputs: { executionsList: [execution] } });

      expect(screen.getByText('from-context')).toBeInTheDocument();
      expect(screen.getByTestId('rollback-btn')).toBeInTheDocument();
    });

    it('falls back to the identifier of the output', () => {
      renderDetails({ id: 'stage-id', context: {}, outputs: { executionsList: [execution] } });

      expect(screen.getByText('from-output')).toBeInTheDocument();
    });
  });
});
