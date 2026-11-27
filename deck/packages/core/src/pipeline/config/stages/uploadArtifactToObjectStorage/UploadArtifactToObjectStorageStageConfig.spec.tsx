import { render, screen } from '@testing-library/react';
import React from 'react';

import { ApplicationModelBuilder } from '../../../../application';
import { AccountService } from '../../../../account';
import type { IPipeline, IStage } from '../../../../domain';
import { UploadArtifactToObjectStorageStageConfig } from './UploadArtifactToObjectStorageStageConfig';

describe('<UploadArtifactToObjectStorageStageConfig />', () => {
  beforeEach(() => {
    vi.spyOn(AccountService, 'getAllAccountDetailsForProvider').mockReturnValue(
      Promise.resolve([
        {
          name: 'my-aws-account',
          type: 'aws',
          cloudProvider: 'aws',
          regions: [{ name: 'us-east-1' }, { name: 'us-west-2' }],
        },
      ]),
    );
    vi.spyOn(AccountService, 'getRegionsForAccount').mockReturnValue(
      Promise.resolve([{ name: 'us-east-1' }, { name: 'us-west-2' }]),
    );
    vi.spyOn(AccountService, 'getArtifactAccounts').mockReturnValue(Promise.resolve([]));
  });

  const createProps = (stageOverrides: Partial<IStage> = {}) => {
    const stage: IStage = {
      name: 'Upload Artifact',
      type: 'uploadArtifactToObjectStorage',
      refId: '1',
      requisiteStageRefIds: [],
      ...stageOverrides,
    };

    const pipeline: IPipeline = {
      application: 'my-application',
      id: 'pipeline-id',
      limitConcurrent: true,
      keepWaitingPipelines: false,
      name: 'My Pipeline',
      parameterConfig: [],
      stages: [stage],
      triggers: [],
    };

    return {
      application: ApplicationModelBuilder.createApplicationForTests('my-application'),
      pipeline,
      stage,
      stageFieldUpdated: vi.fn(),
      updateStage: vi.fn(),
      updateStageField: vi.fn(),
    };
  };

  it('should render the form', () => {
    const props = createProps();
    const { container } = render(<UploadArtifactToObjectStorageStageConfig {...props} />);
    expect(container.querySelector('.form-horizontal')).toBeInTheDocument();
  });

  it('should default cloudProvider to aws', async () => {
    const props = createProps();
    render(<UploadArtifactToObjectStorageStageConfig {...props} />);
    expect(await screen.findByText('AWS S3')).toBeVisible();
  });

  it('should preserve existing stage values', async () => {
    const props = createProps({
      cloudProvider: 'aws',
      credentials: 'my-aws-account',
      region: 'us-east-1',
      bucket: 'my-bucket',
      objectKeyPrefix: 'releases/latest',
    });
    const { container } = render(<UploadArtifactToObjectStorageStageConfig {...props} />);
    expect(container.querySelector('input[name="bucket"]')).toHaveValue('my-bucket');
    expect(container.querySelector('input[name="objectKeyPrefix"]')).toHaveValue('releases/latest');
    expect(await screen.findByText('my-aws-account')).toBeVisible();
    expect(await screen.findByText('us-east-1')).toBeVisible();
  });

  it('should render expires when configured', async () => {
    const props = createProps({
      cloudProvider: 'aws',
      credentials: 'my-aws-account',
      region: 'us-east-1',
      bucket: 'my-bucket',
      objectKeyPrefix: 'releases/latest',
      expires: 'P1Y',
    });
    const component = mount(<UploadArtifactToObjectStorageStageConfig {...props} />);

    await new Promise((resolve) => setTimeout(resolve));
    component.update();

    const expiresField = component.find('StageConfigField').filterWhere((field) => field.prop('label') === 'Expires');
    expect(expiresField.length).toBe(1);
    expect(expiresField.find('TextInput').prop('value')).toBe('P1Y');

    const expiresInput = expiresField.find('TextInput');
    expiresInput.prop('onChange')({
      target: { value: 'PT6H' },
    } as React.ChangeEvent<HTMLInputElement>);

    await new Promise((resolve) => setTimeout(resolve));
    component.update();

    expect(
      component
        .find('TextInput')
        .filterWhere((input) => input.prop('name') === 'expires')
        .prop('value'),
    ).toBe('PT6H');
  });
});
