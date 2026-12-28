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
  let extraPipelines = 0;
  let defaultFilteredTags;

  // a fresh page load; the flags are runtime settings, so they are switched on again each time
  const openApp = (query = '') => {
    cy.visit(`/${query}#/`);
    cy.window().then((win) => {
      win.spinnakerSettings.feature.pipelineSummaries = true;
      win.spinnakerSettings.feature.pipelineExplorer = explorer;
    });
  };

  beforeEach(() => {
    cy.viewport(1600, 1000);
    registerDefaultFixtures();
    scenario = buildScenario({ now: Date.now(), extraPipelines, total: extraPipelines ? 150 : 300 });
    summaryRequests = [];
    fullListRequests = [];

    cy.fixture('core/execution_summaries/application.payments.json').then((application) => {
      application.attributes.defaultFilteredTags = defaultFilteredTags;
      cy.intercept('/applications/payments?*', application);
    });
    cy.intercept('/applications/payments/pipelineConfigs', scenario.pipelineConfigs);
    cy.intercept('/applications/payments/strategyConfigs', []);
    cy.intercept('/applications/payments/pipelines/summary*', (req) => {
      const query = Object.fromEntries(new URL(req.url).searchParams.entries());
      summaryRequests.push(query);
      if (query.statuses === 'TERMINAL') req.alias = 'terminalSummary';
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

    openApp();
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
    cy.wait('@terminalSummary');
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

    it('navigates the pipeline tree from the keyboard and exposes status without colour', () => {
      cy.visit('#/applications/payments/executions');
      cy.wait('@summary');
      cy.get('[data-view="pipeline"]', { timeout: 20000 }).click();
      cy.get('[data-scope="all"]').click();
      cy.get('[role="tree"] [role="treeitem"][aria-level="1"]', { timeout: 20000 }).should(
        'have.length.greaterThan',
        1,
      );
      // one tab stop for the whole tree
      cy.get('[role="tree"] [data-nav][tabindex="0"]').should('have.length', 1);
      cy.get('[role="tree"] [data-nav][tabindex="0"]').focus().type('{downarrow}');
      cy.focused().should('have.attr', 'role', 'treeitem');
      cy.focused().type('{rightarrow}');
      cy.focused().should('have.attr', 'aria-expanded', 'true');
      cy.focused().type('{rightarrow}');
      cy.focused().should('have.attr', 'aria-level', '2').and('have.attr', 'data-execution-id');
      cy.focused().type('{enter}');
      cy.get('.explorer-details').should('be.visible');
      cy.screenshot('explorer-keyboard-focus', { capture: 'viewport' });
      // greyscale stands in for the worst case of colour-vision deficiency: status must still read
      cy.window().then((win) => (win.document.documentElement.style.filter = 'grayscale(1)'));
      cy.screenshot('explorer-greyscale-status', { capture: 'viewport' });
      cy.window().then((win) => (win.document.documentElement.style.filter = ''));
      cy.get('.explorer-details').trigger('keydown', { key: 'Escape' });
      cy.focused().should('have.attr', 'aria-level', '2');
      cy.focused().type('{leftarrow}');
      cy.focused().should('have.attr', 'aria-level', '1');
      // status is spelled out, not only coloured
      cy.get('.explorer-status-icon[aria-label]').should('have.length.greaterThan', 0);
      cy.get('.explorer-status-text').should('have.length.greaterThan', 0);
    });

    it('renders in the dark theme with the filter rail', () => {
      cy.visit('#/applications/payments/executions');
      cy.wait('@summary');
      cy.get('.explorer-row', { timeout: 20000 }).first().click();
      cy.window().then((win) => win.document.documentElement.setAttribute('data-theme', 'dark'));
      cy.get('.explorer-rail').should('be.visible');
      cy.screenshot('explorer-dark-theme', { capture: 'viewport' });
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
      cy.window().then((win) => (win.document.documentElement.style.filter = 'grayscale(1)'));
      cy.screenshot('explorer-greyscale-failed', { capture: 'viewport' });
      cy.window().then((win) => (win.document.documentElement.style.filter = ''));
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

  describe('explorer in a large application (150+ pipelines)', () => {
    before(() => {
      explorer = true;
      extraPipelines = 150;
    });
    after(() => {
      explorer = false;
      extraPipelines = 0;
    });

    it('defaults to pipelines needing attention, collapsed, instead of one long list', () => {
      cy.visit('#/applications/payments/executions');
      cy.wait('@summary');
      cy.get('.explorer-pipeline', { timeout: 20000 }).should('have.length.greaterThan', 5);
      cy.get('[data-view="pipeline"]').should('have.class', 'active');
      cy.get('[data-scope="attention"]').should('have.class', 'active');
      cy.get('.explorer-pipeline-runs').should('not.exist');
      cy.screenshot('explorer-large-app-default', { capture: 'viewport' });
    });

    it('tracks a pipeline from its header, keeps it across reloads and loads only tracked pipelines', () => {
      cy.visit('#/applications/payments/executions');
      cy.wait('@summary');
      cy.get('.explorer-pipeline', { timeout: 20000 }).should('exist');
      cy.get('.explorer-pipeline .explorer-track').first().check();
      // ticking a box must not change the scope under the user's feet
      cy.get('[data-scope="attention"]').should('have.class', 'active');
      cy.get('.explorer-pipeline .explorer-track').eq(1).check();
      cy.get('[data-scope="tracked"]').click();
      openApp('?again');
      cy.window().then((win) => (win.location.hash = '#/applications/payments/executions'));
      cy.get('[data-scope="tracked"]', { timeout: 20000 }).should('have.class', 'active');
      cy.get('.explorer-pipeline').should('have.length', 2);
      cy.get('.explorer-pipeline-header').first().click();
      cy.get('.explorer-pipeline-runs').should('exist');
      cy.then(() => {
        const scoped = summaryRequests.filter((q) => q.pipelineConfigIds);
        expect(scoped.length, 'requests scoped to tracked pipelines').to.be.greaterThan(0);
        expect(scoped[scoped.length - 1].pipelineConfigIds.split(',')).to.have.length(2);
      });
      cy.screenshot('explorer-large-app-tracked', { capture: 'viewport' });
    });

    it('tracks from the details pane and finds pipelines in a searchable picker', () => {
      cy.visit('#/applications/payments/executions');
      cy.wait('@summary');
      cy.get('.explorer-pipeline-header', { timeout: 20000 }).first().click();
      cy.get('.explorer-pipeline-runs .explorer-row').first().click();
      cy.contains('label', 'Track this pipeline').find('input').check();
      cy.get('.explorer-pipeline .explorer-track:checked').should('have.length', 1);
      cy.contains('.explorer-select', 'All pipelines').click();
      cy.get('.explorer-picker-panel .explorer-search').type('prod');
      cy.get('.explorer-picker-item').should('have.length.greaterThan', 3);
      cy.screenshot('explorer-large-app-picker', { capture: 'viewport' });
    });

    it('switches to the timeline of everything with time buckets', () => {
      cy.visit('#/applications/payments/executions');
      cy.wait('@summary');
      cy.get('[data-view="timeline"]').click();
      cy.get('[data-scope="all"]').click();
      cy.get('.explorer-row', { timeout: 20000 }).should('exist');
      cy.get('.explorer-day-header').first().should('contain.text', 'Running now');
      cy.screenshot('explorer-large-app-timeline', { capture: 'viewport' });
    });
  });

  describe('explorer with an application default filter tag', () => {
    before(() => {
      explorer = true;
      extraPipelines = 150;
      defaultFilteredTags = [{ tagName: 'team', tagValue: 'commerce' }];
    });
    after(() => {
      explorer = false;
      extraPipelines = 0;
      defaultFilteredTags = undefined;
    });

    // the executions are loaded for exactly the tagged pipelines
    const expectLoadedConfigs = (count) =>
      cy.wrap(null).should(() => {
        const scoped = summaryRequests.filter((q) => q.pipelineConfigIds);
        const ids = scoped.length ? scoped[scoped.length - 1].pipelineConfigIds.split(',') : [];
        expect(ids).to.have.length(count);
      });

    it('shows only pipelines and executions carrying the default tag, and says so', () => {
      cy.visit('#/applications/payments/executions');
      cy.wait('@summary');
      cy.get('[data-tag-filter="team:commerce"]', { timeout: 20000 }).should('contain.text', 'application default');
      cy.get('.explorer-pipeline', { timeout: 20000 }).should('have.length.greaterThan', 3);
      cy.get('.explorer-pipeline-name').each(($el) => expect($el.text()).to.match(/^(search|catalog|inventory)\d*-/));
      // the executions are loaded for the tagged pipelines, not for everything
      expectLoadedConfigs(45);
      cy.get('[data-scope="all"]').click();
      cy.get('.explorer-pipeline').should('have.length', 45);
      cy.get('.explorer-pipeline-header').first().click();
      cy.get('.explorer-pipeline-runs .explorer-row').should('exist');
      cy.screenshot('explorer-default-tag-filter', { capture: 'viewport' });
    });

    it('lets the user turn the default off, pick other tags and remembers the choice', () => {
      cy.visit('#/applications/payments/executions');
      cy.wait('@summary');
      cy.get('[data-tag-filter]', { timeout: 20000 }).find('button').click();
      cy.contains('.explorer-picker-actions button', 'Clear').click();
      cy.get('[data-tag-filter=""]').should('contain.text', 'All tags');
      cy.get('.explorer-pipeline-name').should('contain.text', 'Build and Test');
      cy.get('[data-tag-filter=""] .explorer-picker-panel label').contains('logistics').click();
      cy.get('[data-tag-filter="team:logistics"]').should('exist');
      expectLoadedConfigs(30);
      cy.get('[data-tag-filter] .explorer-picker-panel').then(($panel) => {
        cy.window().then((win) => {
          expect($panel[0].getBoundingClientRect().bottom, 'panel stays inside the window').to.be.at.most(
            win.innerHeight,
          );
        });
      });
      cy.screenshot('explorer-tag-filter-picker', { capture: 'viewport' });
      openApp('?again');
      cy.window().then((win) => (win.location.hash = '#/applications/payments/executions'));
      cy.get('[data-tag-filter="team:logistics"]', { timeout: 20000 }).should('exist');
      cy.get('[data-tag-filter]').find('button').click();
      cy.contains('.explorer-picker-actions button', 'Application default').click();
      cy.get('[data-tag-filter="team:commerce"]').should('contain.text', 'application default');
    });
  });
});
