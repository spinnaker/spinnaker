import React from 'react';
import { Modal } from 'react-bootstrap';

import {
  buildTemplateConfig,
  initializeTemplateConfiguration,
  mergeTemplatePlan,
  validateTemplateVariable,
} from './PipelineTemplateConfigurationAdapters';
import type { ITemplateConfigurationState, ITemplateInheritance } from './PipelineTemplateConfigurationAdapters';
import type { IPipelineTemplateConfig, IPipelineTemplatePlanError } from './PipelineTemplateReader';
import { PipelineTemplateReader } from './PipelineTemplateReader';
import { TemplatePlanErrors } from './TemplatePlanErrors';
import { Variable } from './Variable';
import type { Application } from '../../../application';
import type { IPipeline, IPipelineTemplateConfigV2 } from '../../../domain';
import type { IVariable } from './inputs/variableInput.service';
import { ModalClose } from '../../../modal';
import type { IModalComponentProps } from '../../../presentation';
import './templateVariableRegistrations';
import { PipelineTemplateV2Service } from './v2/pipelineTemplateV2.service';
import { Spinner } from '../../../widgets';

import '../../../modal/wizard/modalWizard.less';

export interface IConfigurePipelineTemplateModalResult {
  plan: IPipeline;
  config: IPipeline;
}

export interface IConfigurePipelineTemplateModalProps
  extends IModalComponentProps<IConfigurePipelineTemplateModalResult> {
  application: Application;
  executionId?: string;
  isNew: boolean;
  pipelineId: string;
  pipelineTemplateConfig: IPipelineTemplateConfig | IPipelineTemplateConfigV2;
}

const INHERITANCE_STEP = 'template-inheritance';

type VariableGroup = ITemplateConfigurationState['variableMetadataGroups'][number];

interface IConfigurePipelineTemplateModalState {
  configuration?: ITemplateConfigurationState;
  currentStep?: string;
  loading: boolean;
  loadingError: boolean;
  planErrors?: IPipelineTemplatePlanError[];
  submissionError: boolean;
  submitting: boolean;
}

export class ConfigurePipelineTemplateModal extends React.Component<
  IConfigurePipelineTemplateModalProps,
  IConfigurePipelineTemplateModalState
> {
  public state: IConfigurePipelineTemplateModalState = {
    loading: true,
    loadingError: false,
    submissionError: false,
    submitting: false,
  };

  private stepsRef = React.createRef<HTMLDivElement>();
  private mounted = false;
  private submissionInProgress = false;
  private completed = false;

  public componentDidMount(): void {
    this.mounted = true;
    const { executionId, pipelineId, pipelineTemplateConfig } = this.props;
    const isV2 = PipelineTemplateV2Service.isV2PipelineConfig(pipelineTemplateConfig);
    const source = isV2
      ? (pipelineTemplateConfig as IPipelineTemplateConfigV2).template.reference
      : (pipelineTemplateConfig as IPipelineTemplateConfig).config.pipeline.template.source;

    Promise.resolve(PipelineTemplateReader.getPipelineTemplateFromSourceUrl(source, executionId, pipelineId)).then(
      (template) => {
        if (this.mounted) {
          this.setState({
            configuration: initializeTemplateConfiguration(template, pipelineTemplateConfig),
            loading: false,
          });
        }
      },
      () => {
        if (this.mounted) {
          this.setState({ loading: false, loadingError: true });
        }
      },
    );
  }

  public componentWillUnmount(): void {
    this.mounted = false;
  }

  private handleVariableChange = (newVariable: IVariable): void => {
    const variable = {
      ...newVariable,
      errors: validateTemplateVariable(newVariable, this.state.configuration.isV2),
      hideErrors: false,
    };
    this.setState(({ configuration }) => ({
      configuration: {
        ...configuration,
        variables: configuration.variables.map((current) => (current.name === variable.name ? variable : current)),
      },
    }));
  };

  private toggleInheritance = (key: keyof ITemplateInheritance) => (event: React.ChangeEvent<HTMLInputElement>) => {
    const checked = event.target.checked;
    this.setState(({ configuration }) => ({
      configuration: {
        ...configuration,
        inheritance: { ...configuration.inheritance, [key]: checked },
      },
    }));
  };

  private dismissPlanErrors = (event: React.MouseEvent<HTMLAnchorElement>): void => {
    event.preventDefault();
    this.setState({ planErrors: null });
  };

  private submit = (): void => {
    if (this.submissionInProgress || this.completed) {
      return;
    }
    this.submissionInProgress = true;
    this.setState({ submissionError: false, submitting: true });

    const { application, pipelineId, pipelineTemplateConfig } = this.props;
    const configuration = this.state.configuration;
    let config: IPipelineTemplateConfig | IPipelineTemplateConfigV2;
    let planRequest: Promise<IPipeline>;
    try {
      config = buildTemplateConfig(application.name, pipelineId, pipelineTemplateConfig, configuration);
      planRequest = PipelineTemplateReader.getPipelinePlan(config);
    } catch (_error) {
      this.handleSubmissionFailure();
      return;
    }
    Promise.resolve(planRequest).then(
      (plan) => {
        if (!this.mounted || this.completed) {
          return;
        }
        this.completed = true;
        this.props.closeModal({ plan, config: mergeTemplatePlan(config, plan, configuration) });
      },
      (response) => {
        this.handleSubmissionFailure(response?.data?.errors);
      },
    );
  };

  private handleSubmissionFailure(planErrors?: IPipelineTemplatePlanError[]): void {
    this.submissionInProgress = false;
    if (this.mounted) {
      this.setState({
        planErrors: planErrors?.length ? planErrors : null,
        submissionError: !planErrors?.length,
        submitting: false,
      });
    }
  }

<<<<<<< HEAD
  private renderInheritanceOption(
    label: string,
    key: keyof ITemplateInheritance,
  ): React.ReactElement<HTMLLabelElement> {
=======
  private getStepElements(): HTMLElement[] {
    return Array.from(this.stepsRef.current?.querySelectorAll<HTMLElement>('[data-step]') || []);
  }

  /** Scrolls the form to the given step and marks it as the current one in the navigator. */
  private goToStep = (step: string): void => {
    const steps = this.stepsRef.current;
    const target = this.getStepElements().find((element) => element.dataset.step === step);
    if (steps && target) {
      steps.scrollTop += target.getBoundingClientRect().top - steps.getBoundingClientRect().top;
    }
    this.setState({ currentStep: step });
  };

  /** Highlights the step at the top of the scrolled form, and the last step once scrolled to the bottom. */
  private handleStepsScroll = (event: React.UIEvent<HTMLDivElement>): void => {
    const steps = event.currentTarget;
    const elements = this.getStepElements();
    if (!elements.length) {
      return;
    }
    const stepsTop = steps.getBoundingClientRect().top;
    const atBottom = steps.scrollTop > 0 && steps.scrollTop + steps.clientHeight >= steps.scrollHeight - 1;
    const current = atBottom
      ? elements[elements.length - 1]
      : elements.reduce(
          (found, element) => (element.getBoundingClientRect().top - stepsTop <= 1 ? element : found),
          elements[0],
        );
    if (current.dataset.step !== this.state.currentStep) {
      this.setState({ currentStep: current.dataset.step });
    }
  };

  private groupHasErrors(group: VariableGroup): boolean {
    const { variables } = this.state.configuration;
    return group.variableMetadata.some((metadata) => {
      const variable = variables.find((current) => current.name === metadata.name);
      return !!variable && !variable.hideErrors && !!variable.errors?.length;
    });
  }

  private renderNavigation(): React.ReactElement<HTMLUListElement> {
    const { variableMetadataGroups } = this.state.configuration;
    const currentStep = this.state.currentStep || variableMetadataGroups[0].name;
    const steps = [
      ...variableMetadataGroups.map((group) => ({
        key: group.name,
        status: this.groupHasErrors(group) ? 'dirty' : 'done',
      })),
      { key: INHERITANCE_STEP, status: 'done' },
    ];
    return (
      <ul className="steps-indicator wizard-navigation" data-test-id="template-modal-navigation">
        {steps.map((step) => (
          <li key={step.key} className={`${step.status} ${step.key === currentStep ? 'current' : ''}`}>
            <a className="clickable" onClick={() => this.goToStep(step.key)}>
              {step.key === INHERITANCE_STEP ? 'Inheritance' : step.key}
            </a>
          </li>
        ))}
      </ul>
    );
  }

  private renderInheritanceOption(label: string, key: keyof ITemplateInheritance): React.ReactElement<HTMLDivElement> {
>>>>>>> 8d0fda8 (feat(deck): restore the step navigator in the template parameters modal (#8616))
    const { inheritance } = this.state.configuration;
    return (
      <label className="checkbox">
        <input type="checkbox" checked={inheritance[key]} onChange={this.toggleInheritance(key)} /> {label}
      </label>
    );
  }

  public render(): React.ReactElement<ConfigurePipelineTemplateModal> {
    const { dismissModal, isNew, pipelineTemplateConfig } = this.props;
    const { configuration, loading, loadingError, planErrors, submissionError, submitting } = this.state;
    const pipelineName = PipelineTemplateV2Service.isV2PipelineConfig(pipelineTemplateConfig)
      ? pipelineTemplateConfig.name
      : (pipelineTemplateConfig as IPipelineTemplateConfig).config.pipeline.name;
    const variables = configuration?.variables || [];
    const noVariables = !!configuration && variables.length === 0;
    const formIsValid = variables.every((variable) => !variable.errors?.length);

    return (
      <>
        <ModalClose dismiss={dismissModal} />
        <Modal.Header>
          <Modal.Title>Define template parameters: {pipelineName}</Modal.Title>
        </Modal.Header>
        <Modal.Body>
          {loading && (
            <div className="text-center" style={{ height: 300 }}>
              <Spinner size="small" />
            </div>
          )}
          {loadingError && <div className="alert alert-danger">Could not load pipeline template.</div>}
          {submissionError && (
            <div className="alert alert-danger" data-test-id="template-plan-failure">
              Could not generate pipeline from provided template configuration. Please try again.
            </div>
          )}
          {planErrors && (
            <div className="alert alert-danger">
              <p>Could not generate pipeline from provided template configuration.</p>
              <TemplatePlanErrors errors={planErrors} />
              <p>
                <a data-test-id="template-plan-errors-dismiss" onClick={this.dismissPlanErrors}>
                  [dismiss]
                </a>
              </p>
            </div>
          )}
          {configuration && !planErrors && (
            <div className="form-horizontal">
              <div className="row">
                {!noVariables && <div className="col-md-3 hidden-sm hidden-xs">{this.renderNavigation()}</div>}
                <div className={noVariables ? 'col-md-12' : 'col-md-9 col-sm-12'}>
                  <div className="steps" ref={this.stepsRef} onScroll={this.handleStepsScroll}>
                    {configuration.variableMetadataGroups.map((group) => (
                      <section
                        className="pipeline-template-variable-group"
                        data-group={group.name}
                        data-step={group.name}
                        key={group.name}
                      >
                        <div className="wizard-subheading">
                          <h4>{group.name}</h4>
                        </div>
                        <div className="wizard-page-body">
                          {group.variableMetadata.map((metadata) => (
                            <Variable
                              key={metadata.name}
                              variableMetadata={metadata}
                              variable={variables.find((variable) => variable.name === metadata.name)}
                              onChange={this.handleVariableChange}
                            />
                          ))}
                        </div>
                      </section>
                    ))}
                    {noVariables && (
                      <div className="alert alert-info">This template has no variables to configure.</div>
                    )}
                    <div className="alert alert-info pipeline-template-inheritance" data-step={INHERITANCE_STEP}>
                      <strong>Inherit the following configuration from the template</strong>
                      {!configuration.isV2 &&
                        this.renderInheritanceOption('Expected Artifacts', 'inheritTemplateExpectedArtifacts')}
                      {configuration.isV2 &&
                        this.renderInheritanceOption('Notifications', 'inheritTemplateNotifications')}
                      {this.renderInheritanceOption('Parameters', 'inheritTemplateParameters')}
                      {this.renderInheritanceOption('Triggers', 'inheritTemplateTriggers')}
                    </div>
                  </div>
                </div>
              </div>
            </div>
          )}
        </Modal.Body>
        {!loading && !loadingError && (
          <Modal.Footer>
            {!isNew && !noVariables && (
              <button className="btn btn-default" onClick={dismissModal} type="button">
                Cancel
              </button>
            )}
            {noVariables && (
              <button className="btn btn-default" disabled={submitting} onClick={this.submit} type="button">
                Dismiss
              </button>
            )}
            {!noVariables && !planErrors && (
              <button
                className="btn btn-primary"
                disabled={!formIsValid || submitting}
                onClick={this.submit}
                type="button"
              >
                {submitting ? 'Configuring...' : 'Configure'}
              </button>
            )}
          </Modal.Footer>
        )}
      </>
    );
  }
}
