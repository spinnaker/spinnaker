import * as React from 'react';
import { connect } from 'react-redux';
import type { Action } from 'redux';

import { Modal } from '@spinnaker/core';

import * as Creators from '../actions/creators';
import { CanarySettings } from '../canary.settings';
import type { ICanaryMetricConfig } from '../domain/ICanaryConfig';
import { DISABLE_EDIT_CONFIG, DisableableSelect } from '../layout/disableable';
import type { ICanaryState } from '../reducers';

interface IChangeMetricGroupModalOwnProps {
  metric: ICanaryMetricConfig;
}

interface IChangeMetricGroupModalStateProps {
  groups: string[];
  toGroup: string;
}

interface IChangeMetricGroupModalDispatchProps {
  select: (event: any) => void;
  clear: () => void;
  confirm: () => void;
}

function ChangeMetricGroupModal({
  groups,
  toGroup,
  confirm,
  clear,
  select,
}: IChangeMetricGroupModalStateProps & IChangeMetricGroupModalDispatchProps) {
  return (
    <Modal isOpen={true} size="sm" onRequestClose={clear}>
      <Modal.Header>
        <Modal.Title>Change Metric Group</Modal.Title>
      </Modal.Header>
      <Modal.Body>
        <DisableableSelect
          value={toGroup || ''}
          onChange={select}
          className="form-control input-sm"
          disabled={CanarySettings.disableConfigEdit}
          disabledStateKeys={[DISABLE_EDIT_CONFIG]}
        >
          <option value={''}>-- select group --</option>
          {groups.map((g) => (
            <option key={g} value={g}>
              {g}
            </option>
          ))}
        </DisableableSelect>
      </Modal.Body>
      <Modal.Footer>
        <button type="button" className="btn btn-default" onClick={clear}>
          Cancel
        </button>
        <button type="button" className="btn btn-primary" disabled={!toGroup} onClick={confirm}>
          OK
        </button>
      </Modal.Footer>
    </Modal>
  );
}

function mapStateToProps(
  state: ICanaryState,
  { metric }: IChangeMetricGroupModalOwnProps,
): IChangeMetricGroupModalStateProps {
  // If a metric belongs to more than one group, allow a move into one of those groups.
  // e.g., a [system, requests] -> [requests] move should be allowed, but
  // don't offer a [system] -> [system] move.
  return {
    groups: state.selectedConfig.group.list.filter((g) => metric.groups.length > 1 || !metric.groups.includes(g)),
    toGroup: state.selectedConfig.changeMetricGroup.toGroup,
  };
}

function mapDispatchToProps(
  dispatch: (action: Action & any) => void,
  { metric }: IChangeMetricGroupModalOwnProps,
): IChangeMetricGroupModalDispatchProps {
  return {
    select: (event: any) => {
      dispatch(Creators.changeMetricGroupSelect({ group: event.target.value || null }));
    },
    clear: () => {
      dispatch(Creators.changeMetricGroupConfirm({ metricId: null }));
    },
    confirm: () => {
      dispatch(Creators.changeMetricGroupConfirm({ metricId: metric.id }));
    },
  };
}

export default connect(mapStateToProps, mapDispatchToProps)(ChangeMetricGroupModal);
