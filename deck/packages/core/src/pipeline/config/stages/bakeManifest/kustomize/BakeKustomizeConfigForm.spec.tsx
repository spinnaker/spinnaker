import { render, screen } from '@testing-library/react';
import React from 'react';

import { BakeKustomizeConfigForm } from './BakeKustomizeConfigForm';
import { AccountService } from '../../../../../account';
import { ApplicationModelBuilder } from '../../../../../application';
import type { IStage } from '../../../../../domain';
import { SpinFormik } from '../../../../../presentation';

describe('<BakeKustomizeConfigForm />', () => {
  const getProps = () => {
    return {
      application: ApplicationModelBuilder.createApplicationForTests('my-application'),
      pipeline: {
        application: 'my-application',
        id: 'pipeline-id',
        limitConcurrent: true,
        keepWaitingPipelines: true,
        name: 'My Pipeline',
        parameterConfig: [],
        stages: [],
        triggers: [],
      },
    } as any;
  };

  const renderForm = (templateRenderer: string) => {
    const stage = ({ templateRenderer } as unknown) as IStage;
    const props = getProps();
    render(
      <SpinFormik
        initialValues={stage}
        onSubmit={() => null}
        validate={() => null}
        render={(formik) => <BakeKustomizeConfigForm {...props} formik={formik} />}
      />,
    );
  };

  beforeEach(() => vi.spyOn(AccountService, 'getArtifactAccounts').mockReturnValue(Promise.resolve([])));

  it('shows a deprecation warning if the template renderer is KUSTOMIZE4', async () => {
    renderForm('KUSTOMIZE4');

    expect(await screen.findByText(/Kustomize 4 is deprecated/)).toBeVisible();
  });

  it('does not show a deprecation warning if the template renderer is KUSTOMIZE5', async () => {
    renderForm('KUSTOMIZE5');

    expect(await screen.findByText('Kustomize Options')).toBeVisible();
    expect(screen.queryByText(/Kustomize 4 is deprecated/)).not.toBeInTheDocument();
  });
});
