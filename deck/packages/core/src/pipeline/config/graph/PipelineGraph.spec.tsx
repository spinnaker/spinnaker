import type { Mock } from 'vitest';
import { act, render, screen } from '@testing-library/react';
import React from 'react';

import type { IPipeline, IStage } from '../../../domain';
import { PipelineGraph } from './PipelineGraph';
import { PipelineConfigValidator } from '../validation/PipelineConfigValidator';

describe('PipelineGraph', () => {
  let container: HTMLDivElement;
  let originalResizeObserver: typeof ResizeObserver;
  let originalRequestAnimationFrame: typeof requestAnimationFrame;
  let requestAnimationFrameSpy: Mock;
  let resizeCallback: ResizeObserverCallback;

  const pipeline: IPipeline = {
    application: 'app',
    id: 'pipeline-id',
    name: 'Pipeline',
    stages: [{ refId: '1', name: 'Bake', type: 'bake', requisiteStageRefIds: [] } as any],
    triggers: [],
    parameterConfig: [],
    notifications: [],
    limitConcurrent: true,
    keepWaitingPipelines: false,
  };

  beforeEach(() => {
    container = document.createElement('div');
    container.style.width = '0px';
    document.body.appendChild(container);
    originalResizeObserver = window.ResizeObserver;
    originalRequestAnimationFrame = window.requestAnimationFrame;
    requestAnimationFrameSpy = vi.spyOn(window, 'requestAnimationFrame').mockReturnValue(1);
    (window as any).ResizeObserver = class {
      public observe = vi.fn();
      public disconnect = vi.fn();

      constructor(callback: ResizeObserverCallback) {
        resizeCallback = callback;
      }
    };
  });

  afterEach(() => {
    window.ResizeObserver = originalResizeObserver;
    window.requestAnimationFrame = originalRequestAnimationFrame;
    container.remove();
    resizeCallback = undefined;
  });

  it('recalculates graph layout when the element receives width after mounting', () => {
    const { unmount } = render(
      <PipelineGraph pipeline={pipeline} viewState={{ section: 'triggers' } as any} onNodeClick={vi.fn()} />,
      { container },
    );
    const graphContainer = container.querySelector('div.pipeline-graph');
    const graph = container.querySelector('svg.pipeline-graph') as SVGElement;

    expect(resizeCallback).toBeDefined();
    expect(graph).toBeVisible();
    expect(graph.style.width).not.toBe('100%');
    expect(screen.getByText('Bake')).toBeVisible();

    container.style.width = '600px';
    act(() => {
      resizeCallback([{ target: graphContainer, contentRect: { width: 600 } } as any], {} as any);
    });

    expect(graph.style.width).toBe('100%');
    expect(screen.getByText('Bake')).toBeVisible();

    unmount();
  });

  it('retries layout when mounted before the element has width', () => {
    const { unmount } = render(
      <PipelineGraph pipeline={pipeline} viewState={{ section: 'triggers' } as any} onNodeClick={vi.fn()} />,
      { container },
    );
    const graph = container.querySelector('svg.pipeline-graph') as SVGElement;

    expect(graph.style.width).not.toBe('100%');
    expect(requestAnimationFrameSpy).toHaveBeenCalled();

    container.style.width = '600px';
    act(() => requestAnimationFrameSpy.mock.lastCall[0](0));

    expect(graph.style.width).toBe('100%');
    expect(screen.getByText('Bake')).toBeVisible();

    unmount();
  });

  it('skips the layout when only stage fields the graph does not draw change', () => {
    container.style.width = '600px';
    const viewState = { section: 'triggers' } as any;
    const onNodeClick = vi.fn();
    const { rerender, unmount } = render(
      <PipelineGraph pipeline={pipeline} viewState={viewState} onNodeClick={onNodeClick} />,
      { container },
    );
    // Layout measures each node's label
    const measureLabel = vi.spyOn(container.querySelector('g.placeholder div'), 'innerHTML', 'set');

    rerender(
      <PipelineGraph
        pipeline={{ ...pipeline, stages: [{ ...pipeline.stages[0], timeout: 300 }] }}
        viewState={viewState}
        onNodeClick={onNodeClick}
      />,
    );

    expect(measureLabel).not.toHaveBeenCalled();

    unmount();
  });

  it('lays out the graph again when a stage is renamed or its dependencies change', () => {
    container.style.width = '600px';
    const viewState = { section: 'triggers' } as any;
    const onNodeClick = vi.fn();
    const { rerender, unmount } = render(
      <PipelineGraph pipeline={pipeline} viewState={viewState} onNodeClick={onNodeClick} />,
      { container },
    );
    const update = (next: IPipeline) =>
      rerender(<PipelineGraph pipeline={next} viewState={viewState} onNodeClick={onNodeClick} />);
    const position = (name: string) =>
      screen.getByText(name).closest('svg.pipeline-graph > g').getAttribute('transform');

    update({ ...pipeline, stages: [{ ...pipeline.stages[0], name: 'Package' }] });

    expect(screen.getByText('Package')).toBeVisible();

    const twoStages = {
      ...pipeline,
      stages: [
        { ...pipeline.stages[0], name: 'Package' },
        { refId: '2', name: 'Deploy', type: 'wait', requisiteStageRefIds: [] } as any,
      ],
    };
    update(twoStages);
    const parallel = position('Deploy');
    update({
      ...twoStages,
      stages: [twoStages.stages[0], { ...twoStages.stages[1], requisiteStageRefIds: ['1'] }],
    });

    expect(position('Deploy')).not.toBe(parallel);

    unmount();
  });

  it('measures each label once for a given width', () => {
    container.style.width = '600px';
    const viewState = { section: 'triggers' } as any;
    const onNodeClick = vi.fn();
    const { rerender, unmount } = render(
      <PipelineGraph pipeline={pipeline} viewState={viewState} onNodeClick={onNodeClick} />,
      { container },
    );
    const measureLabels = vi.spyOn(container.querySelector('g.placeholder div'), 'innerHTML', 'set');
    const update = (next: IPipeline) =>
      rerender(<PipelineGraph pipeline={next} viewState={viewState} onNodeClick={onNodeClick} />);

    // Only the new name is measured; the configuration node's label is unchanged
    update({ ...pipeline, stages: [{ ...pipeline.stages[0], name: 'Package' }] });
    expect(measureLabels).toHaveBeenCalledTimes(1);
    expect(measureLabels.mock.calls[0][0]).toBe('<div><a href>Package</a></div>');

    // Back to a name already measured at this width
    update(pipeline);
    expect(measureLabels).toHaveBeenCalledTimes(1);

    unmount();
  });

  it('adds every label to the page before measuring any, so the page is laid out once', () => {
    container.style.width = '600px';
    const stages = Array.from(
      { length: 20 },
      (_, i) => ({ refId: String(i + 1), name: `Stage ${i + 1}`, type: 'wait', requisiteStageRefIds: [] } as any),
    );
    const labelsInPageAtEachMeasure: number[] = [];
    const getComputedStyle = window.getComputedStyle.bind(window);
    vi.spyOn(window, 'getComputedStyle').mockImplementation((element: Element, pseudo?: string) => {
      const placeholder = element.parentElement;
      if (placeholder?.matches('g.placeholder div.label-body')) {
        labelsInPageAtEachMeasure.push(placeholder.children.length);
      }
      return getComputedStyle(element, pseudo);
    });

    const { unmount } = render(
      <PipelineGraph
        pipeline={{ ...pipeline, stages }}
        viewState={{ section: 'triggers' } as any}
        onNodeClick={vi.fn()}
      />,
      { container },
    );

    // One label for each stage and the configuration node, all in the page for every measurement
    expect(labelsInPageAtEachMeasure.length).toBe(21);
    expect(labelsInPageAtEachMeasure.every((count) => count === 21)).toBe(true);
    // Nothing is left behind after measuring
    expect(container.querySelector('g.placeholder div').childNodes.length).toBe(0);

    unmount();
  });

  it('keeps the layout when validation only changes warnings', () => {
    container.style.width = '600px';
    const stage = pipeline.stages[0];
    const { unmount } = render(
      <PipelineGraph pipeline={pipeline} viewState={{ section: 'triggers' } as any} onNodeClick={vi.fn()} />,
      { container },
    );
    const node = () => screen.getByText('Bake').closest('svg.pipeline-graph > g');
    const measureLabels = vi.spyOn(container.querySelector('g.placeholder div'), 'innerHTML', 'set');
    const measureAnything = vi.spyOn(window, 'getComputedStyle');

    act(() => {
      (PipelineConfigValidator as any).validationStream.next({
        pipeline: [],
        stages: [{ stage, messages: ['Needs a cluster'] }],
      });
    });

    expect(measureLabels).not.toHaveBeenCalled();
    expect(measureAnything).not.toHaveBeenCalled();
    expect(node()).toHaveClass('warning');

    act(() => {
      (PipelineConfigValidator as any).validationStream.next({ pipeline: [], stages: [] });
    });

    expect(node()).not.toHaveClass('warning');

    unmount();
  });

  it('draws stages that depend on each other or on a missing stage', () => {
    container.style.width = '600px';
    const stages = [
      { refId: '1', name: 'First', type: 'wait', requisiteStageRefIds: ['2'] },
      { refId: '2', name: 'Second', type: 'wait', requisiteStageRefIds: ['1'] },
      { refId: '3', name: 'Orphan', type: 'wait', requisiteStageRefIds: ['deleted'] },
      { refId: '4', name: 'After orphan', type: 'wait', requisiteStageRefIds: ['3'] },
    ] as any[];

    const { unmount } = render(
      <PipelineGraph
        pipeline={{ ...pipeline, stages }}
        viewState={{ section: 'triggers' } as any}
        onNodeClick={vi.fn()}
      />,
      { container },
    );

    ['First', 'Second', 'Orphan', 'After orphan'].forEach((name) => expect(screen.getByText(name)).toBeVisible());

    unmount();
  });

  // The graph's column for a stage, from its node's horizontal position
  function column(name: string): number {
    const transform = screen.getByText(name).closest('svg.pipeline-graph > g').getAttribute('transform');
    return Number(/translate\(([-\d.]+),/.exec(transform)[1]);
  }

  function renderStages(stages: any[]) {
    return render(
      <PipelineGraph
        pipeline={{ ...pipeline, stages }}
        viewState={{ section: 'triggers' } as any}
        onNodeClick={vi.fn()}
      />,
      { container },
    );
  }

  it('draws a stage that depends on itself after its other parent', () => {
    container.style.width = '1200px';
    const { unmount } = renderStages([
      { refId: 'r', name: 'Root', type: 'wait', requisiteStageRefIds: [] },
      { refId: 'a', name: 'Self loop', type: 'wait', requisiteStageRefIds: ['r', 'a'] },
    ]);

    expect(column('Self loop')).toBeGreaterThan(column('Root'));

    unmount();
  });

  it('draws a cycle behind a normal stage after that stage', () => {
    container.style.width = '1200px';
    const { unmount } = renderStages([
      { refId: 'r', name: 'Root', type: 'wait', requisiteStageRefIds: [] },
      { refId: 'b', name: 'Cycle B', type: 'wait', requisiteStageRefIds: ['a'] },
      { refId: 'a', name: 'Cycle A', type: 'wait', requisiteStageRefIds: ['r', 'b'] },
    ]);

    expect(column('Cycle A')).toBeGreaterThan(column('Root'));
    expect(column('Cycle B')).toBeGreaterThan(column('Cycle A'));

    unmount();
  });

  it('draws each stage after its parent when the first stage depends on a missing stage', () => {
    container.style.width = '1200px';
    // Listed child first
    const { unmount } = renderStages([
      { refId: 'w', name: 'Fourth', type: 'wait', requisiteStageRefIds: ['z'] },
      { refId: 'z', name: 'Third', type: 'wait', requisiteStageRefIds: ['y'] },
      { refId: 'y', name: 'Second', type: 'wait', requisiteStageRefIds: ['x'] },
      { refId: 'x', name: 'First', type: 'wait', requisiteStageRefIds: ['deleted'] },
    ]);

    expect(column('Second')).toBeGreaterThan(column('First'));
    expect(column('Third')).toBeGreaterThan(column('Second'));
    expect(column('Fourth')).toBeGreaterThan(column('Third'));

    unmount();
  });

  it('lays out large pipelines whose branches fork and join, listed in reverse order', () => {
    container.style.width = '1200px';
    // Each level forks into two stages that join again
    const stages: IStage[] = [{ refId: 'join-0', name: 'join-0', type: 'wait', requisiteStageRefIds: [] } as any];
    for (let level = 1; level <= 100; level++) {
      const previous = `join-${level - 1}`;
      stages.push({
        refId: `left-${level}`,
        name: `left-${level}`,
        type: 'wait',
        requisiteStageRefIds: [previous],
      } as any);
      stages.push({
        refId: `right-${level}`,
        name: `right-${level}`,
        type: 'wait',
        requisiteStageRefIds: [previous],
      } as any);
      stages.push({
        refId: `join-${level}`,
        name: `join-${level}`,
        type: 'wait',
        requisiteStageRefIds: [`left-${level}`, `right-${level}`],
      } as any);
    }
    stages.reverse();
    const started = performance.now();

    const { unmount } = render(
      <PipelineGraph
        pipeline={{ ...pipeline, stages }}
        viewState={{ section: 'triggers' } as any}
        onNodeClick={vi.fn()}
      />,
      { container },
    );

    expect(performance.now() - started).toBeLessThan(5000);
    expect(screen.getByText('join-100')).toBeVisible();

    unmount();
  });
});
