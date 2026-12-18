import classNames from 'classnames';
import * as React from 'react';
import { connect } from 'react-redux';
import type { Action } from 'redux';

import { Modal } from '@spinnaker/core';

import * as Creators from '../actions/creators';
import { AsyncRequestState } from '../reducers/asyncRequest';
import type { ICanaryState } from '../reducers/index';

interface IDeleteModalDispatchProps {
  closeDeleteConfigModal: () => void;
  deleteConfig: () => void;
}

interface IDeleteModalStateProps {
  show: boolean;
  selectedConfigName: string;
  deleteConfigState: AsyncRequestState;
  deleteConfigErrorMessage: string;
}

/*
 * Modal to confirm canary config deletion.
 */
function DeleteConfigModal({
  show,
  selectedConfigName,
  deleteConfigState,
  deleteConfigErrorMessage,
  closeDeleteConfigModal,
  deleteConfig,
}: IDeleteModalDispatchProps & IDeleteModalStateProps) {
  return (
    <Modal isOpen={show} size="sm" onRequestClose={closeDeleteConfigModal}>
      <Modal.Header>
        <Modal.Title>Really delete {selectedConfigName}?</Modal.Title>
      </Modal.Header>
      {deleteConfigState === AsyncRequestState.Failed && (
        <Modal.Body>
          <span className={classNames('alert', 'alert-danger')}>{buildErrorMessage(deleteConfigErrorMessage)}</span>
        </Modal.Body>
      )}
      <Modal.Footer>
        <button type="button" className="btn btn-default" onClick={closeDeleteConfigModal}>
          Cancel
        </button>
        <button type="button" className="btn btn-danger" onClick={deleteConfig}>
          Delete
        </button>
      </Modal.Footer>
    </Modal>
  );
}

function buildErrorMessage(deleteConfigErrorMessage: string): string {
  const message = 'The was an error deleting your config';
  return deleteConfigErrorMessage ? message + `: ${deleteConfigErrorMessage}.` : message + '.';
}

function mapDispatchToProps(dispatch: (action: Action & any) => void): IDeleteModalDispatchProps {
  return {
    closeDeleteConfigModal: () => dispatch(Creators.closeDeleteConfigModal()),
    deleteConfig: () => dispatch(Creators.deleteConfig()),
  };
}

function mapStateToProps(state: ICanaryState): IDeleteModalStateProps {
  return {
    show: state.app.deleteConfigModalOpen,
    selectedConfigName: state.selectedConfig.config ? state.selectedConfig.config.name : null,
    deleteConfigState: state.selectedConfig.destroy.state,
    deleteConfigErrorMessage: state.selectedConfig.destroy.error,
  };
}

export default connect(mapStateToProps, mapDispatchToProps)(DeleteConfigModal);
