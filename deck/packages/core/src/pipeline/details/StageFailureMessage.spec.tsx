import { screen } from '@testing-library/react';
import React from 'react';

import { getStageFailureRoute, StageFailureMessageComponent } from './StageFailureMessage';
import { renderWithRouter } from '../../utils/testUtils';

describe('StageFailureMessage', () => {
  it('builds failed-stage navigation from the injected state service', () => {
    const stateService = { current: { name: 'home.applications.application.pipelines.execution' } } as any;

    expect(getStageFailureRoute(stateService, 42, 7)).toEqual({
      params: { executionId: 42, stageId: 7 },
      state: 'home.applications.application.pipelines.execution',
    });
  });

  it('omits an absent parent execution id from failed-stage navigation', () => {
    const stateService = { current: { name: 'home.applications.application.pipelines.execution' } } as any;

    expect(getStageFailureRoute(stateService, undefined, 7)).toEqual({
      params: { stageId: 7 },
      state: 'home.applications.application.pipelines.execution',
    });
  });
});

describe('StageFailureMessageComponent', () => {
  it('renders a single failure message with the wrap-friendly class', () => {
    renderWithRouter(<StageFailureMessageComponent {...({ stage: { isFailed: true }, message: 'boom' } as any)} />);

    expect(screen.getByText('boom').closest('.Markdown')).toHaveClass('break-word-wrap');
  });

  it('shows the text of an HTML error page without rendering its markup', () => {
    const message =
      '<html><head><title>Proxy response</title></head><body>\n\n' +
      '    <h1>Bad gateway</h1>\n    <p>Retry &amp; check &lt;upstream&gt;.</p>\n</body></html>';
    const { container } = renderWithRouter(
      <StageFailureMessageComponent {...({ stage: { isFailed: true }, message } as any)} />,
    );

    const error = container.querySelector('.break-word-wrap');
    expect(error).toHaveTextContent('Bad gateway Retry & check <upstream>.');
    expect(error).not.toHaveTextContent('Proxy response');
    expect(error.querySelector('h1')).toBeNull();
  });

  it.each(['<html><body>%s</body></html>', '%s'])('separates compact HTML blocks in %s', (template) => {
    const message = template.replace(
      '%s',
      '<section><h1>Time<span>out</span></h1><p>Retry<br>later.</p></section>' +
        '<section><table><thead><tr><th>Failure reason</th></tr></thead><tbody><tr><td>Over quota</td></tr></tbody></table></section>' +
        '<section><dl><dt>Quota</dt><dd>10 jobs</dd></dl></section><section>End</section>',
    );
    const { container } = renderWithRouter(
      <StageFailureMessageComponent {...({ stage: { isFailed: true }, message } as any)} />,
    );

    expect(container.querySelector('.break-word-wrap')).toHaveTextContent(
      'Timeout Retry later. Failure reason Over quota Quota 10 jobs End',
    );
  });

  it('strips inline HTML from exception messages while keeping Markdown and literal code', () => {
    const messages = ['**Provider** returned <b>503</b>. See [logs](/logs).', 'Expected `<status>`'];
    const { container } = renderWithRouter(
      <StageFailureMessageComponent {...({ stage: { isFailed: true }, messages } as any)} />,
    );

    expect(container.querySelector('b')).toBeNull();
    expect(screen.getByText('Provider', { selector: 'strong' })).toBeInTheDocument();
    expect(screen.getByRole('link', { name: 'logs' })).toHaveAttribute('href', '/logs');
    expect(screen.getByText('<status>', { selector: 'code' })).toBeInTheDocument();
    expect(container.querySelector('.break-word-wrap')).toHaveTextContent('Provider returned 503.');
  });

  it('renders multiple exception messages with the wrap-friendly class', () => {
    const { container } = renderWithRouter(
      <StageFailureMessageComponent {...({ stage: { isFailed: true }, messages: ['first', 'second'] } as any)} />,
    );

    const markdowns = container.querySelectorAll('.Markdown');
    expect(markdowns).toHaveLength(2);
    expect(screen.getByText('first').closest('.Markdown')).toHaveClass('break-word-wrap');
    expect(screen.getByText('second').closest('.Markdown')).toHaveClass('break-word-wrap');
    markdowns.forEach((node) => expect(node).toHaveClass('break-word-wrap'));
  });
});
