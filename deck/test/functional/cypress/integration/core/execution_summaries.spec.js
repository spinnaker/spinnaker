import { registerDefaultFixtures } from '../../support/defaultFixtures';
import { buildScenario, pageFor } from '../../support/summaryScenario';

/**
 * Shows the pipelines view fed by the execution summary API (feature.pipelineSummaries), against a generated busy
 * application, and takes screenshots for review (cypress/screenshots). The flag is switched on at runtime because it is
 * off in the functional build, so other specs keep exercising the full-execution path.
 */
describe('core: Execution summaries', () => {
  let scenario;
  let summaryRequests;
  let fullListRequests;

  beforeEach(() => {
    cy.viewport(1600, 1000);
    registerDefaultFixtures();
    scenario = buildScenario({ now: Date.now() });
    summaryRequests = [];
    fullListRequests = [];

    cy.intercept('/applications/payments?*', { fixture: 'core/execution_summaries/application.payments.json' });
    cy.intercept('/applications/payments/pipelineConfigs', scenario.pipelineConfigs);
    cy.intercept('/applications/payments/strategyConfigs', []);
    cy.intercept('/applications/payments/pipelines/summary*', (req) => {
      const query = Object.fromEntries(new URL(req.url).searchParams.entries());
      summaryRequests.push(query);
      req.reply(pageFor(scenario, query));
    }).as('summary');
    // anything that still asks for full executions of the list is a regression for this flag
    cy.intercept({ method: 'GET', pathname: '/applications/payments/pipelines' }, (req) => {
      fullListRequests.push(req.url);
      req.reply([]);
    });

    cy.visit('#/');
    cy.window().then((win) => {
      win.spinnakerSettings.feature.pipelineSummaries = true;
    });
  });

  it('renders a busy application from summaries only', () => {
    cy.visit('#/applications/payments/executions');
    cy.wait('@summary');
    cy.get('.execution-group', { timeout: 20000 }).should('have.length.greaterThan', 3);
    cy.contains('.execution-group', 'Deploy to Production').should('exist');
    cy.then(() => {
      expect(summaryRequests.length, 'summary requests').to.be.greaterThan(0);
      expect(fullListRequests, 'full list requests').to.have.length(0);
    });
    cy.screenshot('executions-list-from-summaries', { capture: 'viewport' });
  });

  it('polls running executions as summaries filtered to active statuses', () => {
    cy.visit('#/applications/payments/executions');
    cy.wait('@summary');
    cy.get('.execution-group', { timeout: 20000 }).should('exist');
    cy.then(() => {
      const running = summaryRequests.find((q) => q.statuses && q.statuses.includes('RUNNING'));
      expect(running, 'a running-executions summary request').to.exist;
      expect(running.pageSize).to.equal('100');
    });
    cy.screenshot('running-executions', { capture: 'viewport' });
  });

  it('sends the status filter to the server and shows failed executions', () => {
    cy.visit('#/applications/payments/executions');
    cy.wait('@summary');
    cy.contains('label', 'Terminal').click();
    cy.get('.execution-group', { timeout: 20000 }).should('exist');
    cy.then(() => {
      const filtered = summaryRequests.find((q) => q.statuses === 'TERMINAL');
      expect(filtered, 'a summary request filtered to TERMINAL').to.exist;
    });
    cy.contains('.execution', 'TERMINAL', { matchCase: false }).should('exist');
    cy.screenshot('failed-executions-filtered-server-side', { capture: 'viewport' });
  });
});
