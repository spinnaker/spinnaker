import { UISref } from '@uirouter/react';
import type { FormikProps } from 'formik';
import { Form } from 'formik';
import React, { useState } from 'react';

import type { Application, IModalComponentProps, IModalProps } from '@spinnaker/core';
import {
  ManifestWriter,
  Modal,
  ModalBody,
  ModalFooter,
  ModalHeader,
  robotToHuman,
  SpinFormik,
  SubmitButton,
  TaskMonitorWrapper,
  TaskReason,
  UserVerification,
  useTaskMonitor,
  ValidationMessage,
} from '@spinnaker/core';

import type { IDeleteOptions } from './delete.types';
import type { IAnyKubernetesResource } from '../../interfaces';
import DeleteManifestOptionsForm from '../../pipelines/stages/deleteManifest/DeleteManifestOptionsForm';

export interface IKubernetesDeleteModalProps
  extends Pick<IModalProps, 'isOpen'>,
    Pick<IModalComponentProps, 'dismissModal'> {
  application: Application;
  resource: IAnyKubernetesResource;
  manifestController: string | undefined;
}

export interface IKubernetesDeleteValues extends IDeleteOptions {
  reason?: string;
}

export function DeleteModal({
  application,
  resource,
  manifestController,
  isOpen,
  dismissModal,
}: IKubernetesDeleteModalProps) {
  const initialValues: IKubernetesDeleteValues = {
    cascading: true,
  };
  const [verified, setVerified] = useState<boolean>(false);
  const taskMonitor = useTaskMonitor(
    {
      application,
      title: `Deleting ${resource.name}`,
      onTaskComplete: () => application.serverGroups.refresh(true),
    },
    dismissModal,
  );

  const submit = (values: IKubernetesDeleteValues): void => {
    const payload = {
      cloudProvider: 'kubernetes',
      manifestName: resource.name,
      location: resource.namespace,
      account: resource.account,
      reason: values.reason,
      options: {
        gracePeriodSeconds: values.gracePeriodSeconds,
        orphanDependants: !values.cascading,
      },
    };
    return taskMonitor.submit(() => ManifestWriter.deleteManifest(payload, application));
  };

  const onOptionChange = (formik: FormikProps<IKubernetesDeleteValues>, values: IKubernetesDeleteValues): void => {
    formik.setFieldValue('gracePeriodSeconds', values.gracePeriodSeconds);
    formik.setFieldValue('cascading', values.cascading);
  };

  return (
    <Modal isOpen={isOpen} onRequestClose={dismissModal}>
      <TaskMonitorWrapper monitor={taskMonitor} />
      <SpinFormik<IKubernetesDeleteValues>
        initialValues={initialValues}
        onSubmit={submit}
        render={(formik) => (
          <>
            <ModalHeader>
              Delete {robotToHuman(resource.name)} in {resource.namespace}
            </ModalHeader>
            {manifestController && (
              <div className="alert alert-warning" style={{ margin: '12px 20px 0' }}>
                Manifest is controlled by{' '}
                <UISref
                  to="^.serverGroupManager"
                  params={{
                    accountId: resource.account,
                    region: resource.region,
                    serverGroupManager: manifestController,
                    provider: 'kubernetes',
                  }}
                >
                  <a> {robotToHuman(manifestController)} </a>
                </UISref>{' '}
                and may be recreated after deletion.
              </div>
            )}
            <ModalBody>
              <Form className="form-horizontal">
                <DeleteManifestOptionsForm
                  onOptionsChange={(options: IDeleteOptions) => onOptionChange(formik, options)}
                  options={{
                    gracePeriodSeconds: formik.values.gracePeriodSeconds,
                    cascading: formik.values.cascading,
                  }}
                />
                <TaskReason reason={formik.values.reason} onChange={(val) => formik.setFieldValue('reason', val)} />
              </Form>
              {formik.status?.error && (
                <div className="sp-margin-xl-top">
                  <ValidationMessage
                    type="error"
                    message={
                      <span className="flex-container-v">
                        <span className="text-bold">Something went wrong:</span>
                        {formik.status.error.message && <span>{formik.status.error.message}</span>}
                      </span>
                    }
                  />
                </div>
              )}
            </ModalBody>
            <ModalFooter>
              <UserVerification account={resource.account} onValidChange={setVerified} />
              <button className="btn btn-default" type="button" onClick={dismissModal}>
                Cancel
              </button>
              <SubmitButton
                onClick={() => submit(formik.values)}
                isDisabled={!formik.isValid || formik.isSubmitting || !verified}
                isFormSubmit={true}
                submitting={formik.isSubmitting}
                label={`Delete ${resource.name}`}
              />
            </ModalFooter>
          </>
        )}
      />
    </Modal>
  );
}
