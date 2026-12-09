import { registerDefaultFixtures } from '../../support/defaultFixtures';
import { buildScenario, fullExecutionFor, pageFor } from '../../support/summaryScenario';

/**
 * Shows the pipelines view fed by the execution summary API (feature.pipelineSummaries), against a generated busy
 * application, and takes screenshots for review (cypress/screenshots). The flag is switched on at runtime because it is
 * off in the functional build, so other specs keep exercising the full-execution path.
 */
describe('core: Execution summaries', () => {
  let scenario;
  let summaryRequests;
  let fullListRequests;
  let explorer = false;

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
    // the detail of one execution, loaded on demand (for example by the JSON tab)
    cy.intercept({ method: 'GET', pathname: /^\/pipelines\/01SUMMARY[^/]+$/ }, (req) => {
      const id = new URL(req.url).pathname.split('/').pop();
      const full = fullExecutionFor(scenario, id);
      req.reply(full ? { body: full } : { statusCode: 404, body: {} });
    }).as('execution');
    // anything that still asks for full executions of the list is a regression for this flag
    cy.intercept({ method: 'GET', pathname: '/applications/payments/pipelines' }, (req) => {
      fullListRequests.push(req.url);
      req.reply([]);
    });

    cy.visit('#/');
    cy.window().then((win) => {
      win.spinnakerSettings.feature.pipelineSummaries = true;
      win.spinnakerSettings.feature.pipelineExplorer = explorer;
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

  describe('explorer view (feature.pipelineExplorer)', () => {
    before(() => {
      explorer = true;
    });
    after(() => {
      explorer = false;
    });

    it('lists executions by day with status counts and shows stages of the selected one', () => {
      cy.visit('#/applications/payments/executions');
      cy.wait('@summary');
      cy.get('.explorer-row', { timeout: 20000 }).should('have.length.greaterThan', 10);
      cy.get('.explorer-day-header').should('have.length.greaterThan', 0);
      cy.get('[data-chip="RUNNING"] b').should('not.have.text', '0');
      cy.get('.explorer-row').first().click();
      cy.get('.explorer-details .explorer-timeline-row').should('have.length.greaterThan', 1);
      cy.get('.explorer-stat').should('have.length', 4);
      cy.then(() => expect(fullListRequests, 'full list requests').to.have.length(0));
      cy.screenshot('explorer-list-and-details', { capture: 'viewport' });
    });

    it('filters by status on the server and shows the failure reason of a failed execution', () => {
      cy.visit('#/applications/payments/executions');
      cy.wait('@summary');
      cy.get('[data-chip="TERMINAL"]').click();
      cy.get('.explorer-row', { timeout: 20000 }).should('exist');
      cy.then(() =>
        expect(summaryRequests.some((q) => q.statuses === 'TERMINAL' || /TERMINAL/.test(q.statuses))).to.equal(true),
      );
      cy.get('.explorer-row').first().click();
      cy.get('.explorer-failure').should('exist');
      // selecting a row must not reset the filter
      cy.get('[data-chip="TERMINAL"]').should('have.class', 'active');
      cy.get('.explorer-row').should('have.length', 12);
      cy.screenshot('explorer-failed-execution', { capture: 'viewport' });
    });

    it('filters loaded executions from the keyboard and shows the JSON tab on demand', () => {
      cy.visit('#/applications/payments/executions');
      cy.wait('@summary');
      cy.get('.explorer-row', { timeout: 20000 }).should('exist');
      cy.get('body').type('/');
      cy.focused().should('have.class', 'explorer-search').type('Deploy to Production');
      cy.get('.explorer-row-title').each(($el) => expect($el.text()).to.contain('Deploy to Production'));
      cy.get('.explorer-row').first().click();
      cy.contains('.explorer-tabs button', 'JSON').click();
      cy.wait('@execution');
      cy.get('.explorer-json').should('contain.text', '"stages"');
      cy.contains('Could not load').should('not.exist');
      cy.screenshot('explorer-json-tab', { capture: 'viewport' });
    });

    it('loads artifacts grouped by stage and inputs only on demand', () => {
      cy.visit('#/applications/payments/executions');
      cy.wait('@summary');
      cy.get('.explorer-search').type('pipeline:Rollback trigger:manual');
      cy.get('.explorer-row', { timeout: 20000 }).first().click();
      // the tabs advertise counts from the summary; nothing has been fetched yet
      cy.contains('.explorer-tabs button', 'Inputs (2)').should('exist');
      cy.contains('.explorer-tabs button', /Artifacts \(\d+\)/).click();
      cy.wait('@execution');
      cy.get('[data-artifact-group="trigger"]').should('contain.text', 'registry.example.com/payments/api');
      cy.get('[data-artifact-role="consumed"]').should('exist');
      cy.get('[data-artifact-role="consumed"] .explorer-artifact-row').first().click();
      cy.get('.explorer-artifact-detail').should('contain.text', '"reference"');
      cy.screenshot('explorer-artifacts-tab', { capture: 'viewport' });

      cy.contains('.explorer-tabs button', 'Inputs').click();
      cy.get('[data-input-name="releaseNotes"]').should('exist');
      cy.get('.explorer-input-value').should('not.exist');
      cy.get('[data-input-name="releaseNotes"] .explorer-input-row').click();
      cy.get('.explorer-input-value').should('contain.text', 'Release notes');
      cy.get('.explorer-details').should('be.visible');
      cy.screenshot('explorer-inputs-tab', { capture: 'viewport' });
    });

    it('shows what a stage needs to run and flags requirements nothing resolved', () => {
      cy.visit('#/applications/payments/executions');
      cy.wait('@summary');
      cy.get('[data-chip="TERMINAL"]').click();
      cy.get('.explorer-row', { timeout: 20000 }).first().click();
      cy.contains('.explorer-tabs button', /Artifacts/).click();
      cy.wait('@execution');
      // the summary already says which stages are blocked, before the tab loaded anything
      cy.contains('.explorer-tabs button', 'Overview').click();
      cy.get('.explorer-timeline').contains('1 of 2 artifacts not resolved').should('exist');
      cy.contains('.explorer-tabs button', /Artifacts/).click();
      cy.get('[data-artifact-role="required"]').first().should('contain.text', 'deploy/config.yml');
      cy.contains('not resolved').should('exist');
      cy.contains('required not resolved').should('exist');
      cy.screenshot('explorer-stage-requirements', { capture: 'viewport' });
    });

    it('shows the stage dependency graph with a selectable stage', () => {
      cy.visit('#/applications/payments/executions');
      cy.wait('@summary');
      cy.get('.explorer-search').type('pipeline:"Deploy to Production" status:succeeded');
      cy.get('.explorer-row', { timeout: 20000 }).should('exist');
      cy.get('.explorer-row-title').each(($el) => expect($el.text()).to.contain('Deploy to Production'));
      cy.get('.explorer-row').first().click();
      cy.contains('.explorer-tabs button', 'Graph').click();
      cy.get('.explorer-node').should('have.length.greaterThan', 3);
      cy.get('.explorer-edge').should('have.length.greaterThan', 3);
      cy.get('.explorer-node').eq(1).click();
      cy.get('.explorer-stage-panel').should('exist');
      cy.screenshot('explorer-dependency-graph', { capture: 'viewport' });
    });
  });
});
