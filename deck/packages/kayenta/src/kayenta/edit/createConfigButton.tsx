import { UISref } from '@uirouter/react';
import * as React from 'react';
import { connect } from 'react-redux';

import { UUIDGenerator } from '@spinnaker/core';

import { CanarySettings } from '../canary.settings';
import type { ICanaryState } from '../reducers/index';

interface ICreateConfigButtonStateProps {
  disabled: boolean;
}

/*
 * Button for creating a new canary config.
 */
function CreateConfigButton({ disabled }: ICreateConfigButtonStateProps) {
  return (
    <UISref to=".configDetail" params={{ id: UUIDGenerator.generateUuid(), new: true }}>
      <button type="button" className="btn btn-sm btn-primary" disabled={disabled}>
        <i className="fa fa-plus-circle" />
        <span>Add configuration</span>
      </button>
    </UISref>
  );
}

function mapStateToProps(state: ICanaryState): ICreateConfigButtonStateProps {
  return {
    disabled: (state.selectedConfig.config && state.selectedConfig.config.isNew) || CanarySettings.disableConfigEdit,
  };
}

export default connect(mapStateToProps)(CreateConfigButton);
