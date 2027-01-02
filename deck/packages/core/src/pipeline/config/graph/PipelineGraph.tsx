import classNames from 'classnames';
import DOMPurify from 'dompurify';
import { clone, flatten, forOwn, groupBy, max, maxBy, sortBy, sum, sumBy, uniq } from 'lodash';
import { Debounce, Throttle } from 'lodash-decorators';
import React from 'react';
import type { Subscription } from 'rxjs';

import { PipelineGraphLink } from './PipelineGraphLink';
import { PipelineGraphNode } from './PipelineGraphNode';
import { SETTINGS } from '../../../config/settings';
import type { IExecution, IPipeline } from '../../../domain';
import type { IExecutionViewState, IPipelineGraphLink, IPipelineGraphNode } from './pipelineGraph.service';
import { PipelineGraphService } from './pipelineGraph.service';
import { UUIDGenerator } from '../../../utils/uuid.service';
import type { IPipelineValidationResults } from '../validation/PipelineConfigValidator';
import { PipelineConfigValidator } from '../validation/PipelineConfigValidator';
import { Spinner } from '../../../widgets/spinners/Spinner';

import './pipelineGraph.less';

type Axis = 'width' | 'height';

function paddingAndBorder(style: CSSStyleDeclaration, axis: Axis): number {
  const sides = axis === 'width' ? ['Left', 'Right'] : ['Top', 'Bottom'];
  return sides.reduce(
    (total, side) =>
      total +
      (parseFloat(style.getPropertyValue(`padding-${side.toLowerCase()}`)) || 0) +
      (parseFloat(style.getPropertyValue(`border-${side.toLowerCase()}-width`)) || 0),
    0,
  );
}

// Content-box size, measured the way jQuery's .width()/.height() did.
function contentSize(element: HTMLElement, axis: Axis): number {
  const style = window.getComputedStyle(element);
  const size = parseFloat(style.getPropertyValue(axis)) || 0;
  return style.boxSizing === 'border-box' ? Math.max(0, size - paddingAndBorder(style, axis)) : size;
}

function setContentWidth(element: HTMLElement, width: number): void {
  const style = window.getComputedStyle(element);
  const extra = style.boxSizing === 'border-box' ? paddingAndBorder(style, 'width') : 0;
  element.style.width = `${width + extra}px`;
}

export interface IPipelineGraphProps {
  execution?: IExecution;
  onNodeClick: (node: IPipelineGraphNode, subIndex?: number) => void;
  pipeline?: IPipeline;
  shouldValidate?: boolean;
  viewState: IExecutionViewState;
}

export interface IPipelineGraphState {
  allNodes: IPipelineGraphNode[];
  graphHeight: number;
  graphWidth: string;
  labelOffsetX: number;
  labelOffsetY: number;
  maxLabelWidth: number;
  nodeRadius: number;
  phaseCount: number;
  rowHeights: number[];
  showGraph: boolean;
  loading: boolean;
}

export class PipelineGraph extends React.Component<IPipelineGraphProps, IPipelineGraphState> {
  private defaultNodeRadius = 8;
  private defaultState: IPipelineGraphState = {
    allNodes: [],
    graphHeight: 0,
    graphWidth: '',
    labelOffsetX: this.defaultNodeRadius + 3,
    labelOffsetY: this.defaultNodeRadius + 10,
    maxLabelWidth: 0,
    nodeRadius: this.defaultNodeRadius,
    phaseCount: 0,
    rowHeights: [],
    showGraph: true,
    loading: false,
  };
  private element: HTMLDivElement | null = null;
  private graphResizeObserver: ResizeObserver;
  private graphStatusHash: string;
  private graphStructure: string;
  private graphVerticalPadding = 11;
  private labelHeights = new Map<string, number>();
  private lastElementWidth = 0;
  private layoutRetryFrame: number | null = null;
  private layoutRetryCount = 0;
  private maxCachedLabelHeights = 5000;
  private maxLayoutRetries = 10;
  private minExecutionGraphHeight = 40;
  private minLabelWidth = 100;
  private pipelineValidations: IPipelineValidationResults = { pipeline: [], stages: [] };
  private rowPadding = 20;
  private validationSubscription: Subscription;
  private windowResize = this.handleWindowResize.bind(this);
  private expandPipelineStageThreshold = SETTINGS.feature.renderPipelineStageThreshold;

  constructor(props: IPipelineGraphProps) {
    super(props);
    const { execution } = props;
    this.state = this.defaultState;
    this.handleExpandSectionClick = this.handleExpandSectionClick.bind(this);

    // HACK: This is needed to update the node states in the graph based on the stage states.
    //       Once the execution itself changes based on stage status, this can be removed.
    if (execution) {
      this.graphStatusHash = execution.graphStatusHash;
    }
  }

  private highlight = (node: IPipelineGraphNode, highlight: boolean): void => {
    if (node.isActive) {
      return;
    }
    node.isHighlighted = highlight;
    node.parentLinks.forEach((link: IPipelineGraphLink) => (link.isHighlighted = highlight));
    node.childLinks.forEach((link: IPipelineGraphLink) => (link.isHighlighted = highlight));
    this.applyAllNodes(this.state);
  };

  @Throttle(300)
  private handleWindowResize(): void {
    this.updateGraph(this.props);
  }

  private scheduleLayoutRetry(): void {
    if (this.layoutRetryFrame !== null || this.layoutRetryCount >= this.maxLayoutRetries) {
      return;
    }

    this.layoutRetryCount++;
    this.layoutRetryFrame = window.requestAnimationFrame(() => {
      this.layoutRetryFrame = null;
      this.updateGraph(this.props);
    });
  }

  private handleElementResize = (entries?: ResizeObserverEntry[]): void => {
    if (!this.element) {
      return;
    }
    const width = entries?.[0]?.contentRect?.width || contentSize(this.element, 'width');
    if (!width) {
      this.scheduleLayoutRetry();
      return;
    }
    if (width === this.lastElementWidth) {
      return;
    }
    this.lastElementWidth = width;
    this.layoutRetryCount = 0;
    this.updateGraph(this.props);
  };

  private handleWheel = (e: React.WheelEvent<HTMLDivElement>) => {
    // track and save the graph scroll position for executions so it doesn't get reset to
    // zero every second due to repaint.
    if (this.props.execution) {
      PipelineGraphService.xScrollOffset[this.props.execution.id] = (e.target as HTMLElement).parentElement.scrollLeft;
    }
  };

  /**
   * Used to draw inverse bezier curve between stages
   */
  private curvedLink(d: any) {
    const sourceX = d.source.x + this.state.nodeRadius;
    const targetX = d.target.x - this.state.nodeRadius;
    const curve = (sourceX + targetX) / 2;
    return `M${sourceX},${d.source.y}C${curve},${d.source.y} ${curve},${d.target.y} ${targetX},${d.target.y}`;
  }

  private getLastPhase(node: IPipelineGraphNode): number {
    if (!node.children.length) {
      return node.phase;
    }
    const checkedNodeIds = new Set<string | number>();
    const result: number[] = [];
    this.collect(node.children, result, checkedNodeIds);
    return max(result);
  }

  private collect(nodes: IPipelineGraphNode[], result: number[], checkedNodeIds: Set<string | number>) {
    nodes.forEach((node) => {
      if (checkedNodeIds.has(node.id)) {
        return;
      } else {
        checkedNodeIds.add(node.id);
      }

      if (node.children.length) {
        this.collect(node.children, result, checkedNodeIds);
      } else {
        result.push(node.phase);
      }
    });
  }

  private createNodes(props: IPipelineGraphProps): IPipelineGraphNode[] {
    const { execution, pipeline, viewState } = props;
    return pipeline
      ? PipelineGraphService.generateConfigGraph(pipeline, viewState, this.pipelineValidations)
      : PipelineGraphService.generateExecutionGraph(execution, viewState);
  }

  /**
   * Sets phases and adds children/parents to nodes. Each pass resolves the nodes whose parents all have phases, so
   * stages listed before their parents take more passes. Stages that depend on each other are placed after their
   * placed parents instead of looping forever.
   */
  private applyPhasesAndLink(
    props: IPipelineGraphProps,
    nodes: IPipelineGraphNode[],
    newState: IPipelineGraphState,
  ): IPipelineGraphNode[][] {
    nodes = nodes || this.createNodes(props);
    const nodesById = new Map<string | number, IPipelineGraphNode>();
    nodes.forEach((node) => {
      if (!nodesById.has(node.id)) {
        nodesById.set(node.id, node);
      }
    });
    // Nodes placed although a parent is missing or depends on them
    const forced = new Set<IPipelineGraphNode>();
    let allPhasesResolved = false;
    let resolvedCount = 0;
    while (!allPhasesResolved) {
      allPhasesResolved = true;
      nodes.forEach((node) => {
        let phaseResolvable = true;
        let phase = 0;
        if (!node.parentIds.length) {
          node.phase = phase;
        } else {
          node.parentIds.forEach((parentId) => {
            const parent = nodesById.get(parentId);
            if (parent && parent.phase !== undefined) {
              phase = Math.max(phase, parent.phase);
              parent.children.push(node);
              node.parents.push(parent);
            } else {
              phaseResolvable = false;
            }
          });
          if (phaseResolvable) {
            node.phase = phase + 1;
          } else if (!forced.has(node)) {
            allPhasesResolved = false;
          }
        }
      });
      const previousResolvedCount = resolvedCount;
      resolvedCount = nodes.filter((node) => node.phase !== undefined).length;
      if (!allPhasesResolved && resolvedCount === previousResolvedCount) {
        // No further pass can place these, so put each after its placed parents
        const unplaced = nodes.filter((node) => node.phase === undefined);
        if (!unplaced.length) {
          break;
        }
        unplaced.forEach((node) => {
          const placedParents = node.parents.filter((parent) => parent.phase !== undefined);
          node.phase = placedParents.length ? Math.max(...placedParents.map((parent) => parent.phase)) + 1 : 0;
          forced.add(node);
        });
        resolvedCount = nodes.length;
      }
    }
    const highestPhaseNode = maxBy(nodes, 'phase');
    newState.phaseCount = highestPhaseNode ? highestPhaseNode.phase : 0;
    if (newState.phaseCount > 6) {
      newState.nodeRadius = 6;
      newState.labelOffsetX = newState.nodeRadius + 3;
      newState.labelOffsetY = 15;
    }
    const groupedNodes: IPipelineGraphNode[][] = [];
    nodes.forEach((node: IPipelineGraphNode) => {
      node.children = uniq(node.children);
      node.parents = uniq(node.parents);
      node.leaf = node.children.length === 0;
    });
    nodes.forEach((node) => (node.lastPhase = this.getLastPhase(node)));

    // Collision minimization "Algorithm"
    const grouped = groupBy(nodes, 'phase');
    forOwn(grouped, (group: IPipelineGraphNode[], phase: any) => {
      const sortedPhase = sortBy(
        group,
        // farthest, highest parent, e.g. phase 1 always before phase 2, row 1 always before row 2
        (node: IPipelineGraphNode) => {
          if (node.parents.length) {
            const parents = sortBy(
              node.parents,
              (parent: IPipelineGraphNode) => 1 - parent.phase,
              (parent: IPipelineGraphNode) => parent.row,
            );
            const firstParent = parents[0];
            return firstParent.phase * 100 + firstParent.row;
          }
          return 0;
        },
        (node: IPipelineGraphNode) => (node.graphRowOverride ? node.graphRowOverride : 1000),
        // same highest parent, prefer farthest last node
        (node: IPipelineGraphNode) => 1 - node.lastPhase,
        // same highest parent, prefer fewer terminal children if any
        (node: IPipelineGraphNode) => node.children.filter((child) => !child.children.length).length || 100,
        // same highest parent, same number of terminal children, prefer fewer parents
        (node: IPipelineGraphNode) => node.parents.length,
        // same highest parent, same number of terminal children and parents
        (node: IPipelineGraphNode) => 1 - node.children.length,
        // same number of children, so sort by number of grandchildren (more first)
        (node: IPipelineGraphNode) => 1 - sumBy(node.children, (child: IPipelineGraphNode) => child.children.length),
        // great, same number of grandchildren, how about by nearest children, alphabetically by name, why not
        (node: IPipelineGraphNode) =>
          sortBy(node.children, 'phase')
            .map((child: IPipelineGraphNode) => [child.phase - node.phase, child.name].join('-'))
            .join(':'),
        // if `id` is a number (or a string that maps to a number), sort above ids that are strings.
        (node: IPipelineGraphNode) => (Number.isNaN(Number(node.id)) ? Number.MAX_SAFE_INTEGER : Number(node.id)),
        // if `id` is a string.
        ['id'],
      );
      sortedPhase.forEach((node: IPipelineGraphNode, index: number) => {
        node.row = index;
      });
      groupedNodes[phase] = sortedPhase;
    });
    this.fixOverlaps(groupedNodes);
    return groupedNodes;
  }

  // if any nodes in the same row as a parent node, but not in the immediately preceding phase, inject placeholder nodes
  // so there are no overlapping links
  private fixOverlaps(nodes: IPipelineGraphNode[][]): void {
    nodes.forEach((column) => {
      column.forEach((node) => {
        const nonImmediateChildren = node.children.filter((c) => c.phase - node.phase > 1 && c.row === node.row);
        nonImmediateChildren.forEach((child) => {
          for (let phase = node.phase + 1; phase < child.phase; phase++) {
            if (nodes[phase].length >= node.row) {
              nodes[phase].splice(node.row, 0, this.createPlaceholderNode(node.row, phase));
              nodes[phase].forEach((n: IPipelineGraphNode, index: number) => {
                n.row = index;
              });
            }
          }
        });
      });
    });
  }

  private createPlaceholderNode(row: number, phase: number): IPipelineGraphNode {
    return {
      childLinks: [],
      children: [],
      id: UUIDGenerator.generateUuid(),
      isActive: false,
      isHighlighted: false,
      name: '',
      parentIds: [],
      parentLinks: [],
      parents: [],
      phase,
      placeholder: true,
      row,
    };
  }

  /**
   * Sets the width of the graph and determines the width available for each label
   */
  private applyPhaseWidth(props: IPipelineGraphProps, newState: IPipelineGraphState): void {
    const phaseOffset = 2 * newState.nodeRadius + newState.labelOffsetX;
    const elementWidth = this.element ? contentSize(this.element, 'width') : 0;
    this.lastElementWidth = elementWidth;
    if (!elementWidth) {
      this.scheduleLayoutRetry();
    } else {
      this.layoutRetryCount = 0;
    }
    newState.maxLabelWidth = elementWidth - 2 * newState.nodeRadius;

    if (newState.phaseCount) {
      newState.maxLabelWidth = newState.maxLabelWidth / (newState.phaseCount + 1) - phaseOffset;
    }
    newState.maxLabelWidth = Math.max(this.minLabelWidth, newState.maxLabelWidth);

    if (newState.maxLabelWidth === this.minLabelWidth) {
      newState.graphWidth = (newState.phaseCount + 1) * (newState.maxLabelWidth + phaseOffset) + 5 + 'px';
    } else {
      newState.graphWidth = '100%';
    }

    // get the saved horizontal scroll position for executions
    if (props.execution && this.element) {
      this.element.scrollLeft = PipelineGraphService.xScrollOffset[props.execution.id] || 0;
    }
  }

  // Label heights depend only on the label and the width, so each label is measured once per width. Every label
  // is added to the placeholder before any is measured, so the browser lays out the page once rather than per label.
  private applyNodeHeights(groupedNodes: IPipelineGraphNode[][], newState: IPipelineGraphState): void {
    const placeholderNode = this.element?.querySelector<HTMLElement>('g.placeholder div');
    if (placeholderNode) {
      setContentWidth(placeholderNode, newState.maxLabelWidth);
    }
    const unmeasured = new Map<string, { html: string; nodes: IPipelineGraphNode[] }>();
    groupedNodes.forEach((nodes: IPipelineGraphNode[]) => {
      nodes.forEach((node) => {
        const extraLines = node.extraLabelLines ? '<div>x</div>'.repeat(node.extraLabelLines) : '';
        const html = `<a href>${DOMPurify.sanitize(node.name)}${extraLines}</a>`;
        const key = `${newState.maxLabelWidth}:${html}`;
        if (this.labelHeights.has(key)) {
          node.height = this.labelHeights.get(key) + this.rowPadding;
        } else if (unmeasured.has(key)) {
          unmeasured.get(key).nodes.push(node);
        } else {
          unmeasured.set(key, { html, nodes: [node] });
        }
      });
    });
    if (unmeasured.size) {
      if (this.labelHeights.size + unmeasured.size > this.maxCachedLabelHeights) {
        this.labelHeights.clear();
      }
      const labels = Array.from(unmeasured.entries());
      if (placeholderNode) {
        // Each label in its own block, which is as tall as the placeholder would be with that label alone
        placeholderNode.innerHTML = labels.map(([, { html }]) => `<div>${html}</div>`).join('');
      }
      const measurers = placeholderNode ? Array.from(placeholderNode.children) : [];
      labels.forEach(([key, { nodes }], index) => {
        const measurer = measurers[index] as HTMLElement;
        const labelHeight = measurer ? contentSize(measurer, 'height') : 0;
        if (measurer) {
          this.labelHeights.set(key, labelHeight);
        }
        nodes.forEach((node) => (node.height = labelHeight + this.rowPadding));
      });
    }
    if (placeholderNode) {
      placeholderNode.textContent = '';
    }
    newState.graphHeight += 3 * this.graphVerticalPadding;
  }

  private setNodePositions(groupedNodes: IPipelineGraphNode[][], newState: IPipelineGraphState): void {
    groupedNodes.forEach((nodes: IPipelineGraphNode[], idx: number) => {
      let nodeOffset = this.graphVerticalPadding;
      nodes.forEach((node, rowNumber) => {
        node.x = (newState.maxLabelWidth + 2 * newState.nodeRadius + newState.labelOffsetX) * idx;
        node.y = nodeOffset;
        nodeOffset += newState.rowHeights[rowNumber];
      });
    });
  }

  private createLinks(newState: IPipelineGraphState): void {
    newState.allNodes.forEach((node) => {
      node.children.forEach((child) => {
        this.linkNodes(child, node);
      });
    });
  }

  private linkNodes(child: IPipelineGraphNode, parent: IPipelineGraphNode): void {
    const link: IPipelineGraphLink = {
      parent,
      child,
      line: this.curvedLink({ source: parent, target: child }),
    };
    parent.childLinks.push(link);
    child.parentLinks.push(link);
  }

  private applyAllNodes(newState: IPipelineGraphState): void {
    const highlightedNodeIndex = newState.allNodes.findIndex((node) => node.isHighlighted);
    const activeNodeIndex = newState.allNodes.findIndex((node) => node.isActive);
    if (activeNodeIndex !== -1) {
      const node = newState.allNodes.splice(highlightedNodeIndex, 1)[0];
      newState.allNodes.push(node);
    }
    if (highlightedNodeIndex !== -1) {
      const node = newState.allNodes.splice(highlightedNodeIndex, 1)[0];
      newState.allNodes.push(node);
    }
    this.setState(newState);
  }

  private establishRowHeights(groupedNodes: IPipelineGraphNode[][], newState: IPipelineGraphState): void {
    const rowHeights: number[] = [];
    groupedNodes.forEach((column: IPipelineGraphNode[]) => {
      column.forEach((node, rowNumber) => {
        if (!rowHeights[rowNumber]) {
          rowHeights[rowNumber] = 0;
        }
        rowHeights[rowNumber] = Math.max(rowHeights[rowNumber], node.height);
      });
    });
    newState.rowHeights = rowHeights;
    newState.graphHeight = Math.max(sum(newState.rowHeights) + this.graphVerticalPadding, this.minExecutionGraphHeight);
  }

  private updateGraph(props: IPipelineGraphProps, expand = false, statesOnly = false): void {
    let newState: IPipelineGraphState;

    const nodes = this.createNodes(props);
    const isConfigurePage = props.pipeline;
    // To minimize the graph on load to save resources
    if (
      this.expandPipelineStageThreshold &&
      nodes.length > this.expandPipelineStageThreshold &&
      !expand &&
      !isConfigurePage
    ) {
      newState = clone(this.defaultState);
      newState.showGraph = false;
    } else if (!statesOnly) {
      this.graphStructure = this.getGraphStructure(props.pipeline);
      newState = clone(this.defaultState);
      const groupedNodes = this.applyPhasesAndLink(props, nodes, newState);
      this.applyPhaseWidth(props, newState);
      this.applyNodeHeights(groupedNodes, newState);
      this.establishRowHeights(groupedNodes, newState);
      this.setNodePositions(groupedNodes, newState);
      newState.allNodes = flatten(groupedNodes);
      this.createLinks(newState);
      newState.showGraph = true;
    } else {
      newState = { allNodes: this.state.allNodes } as IPipelineGraphState;
      const updatedNodes = new Map(nodes.map((node) => [node.id, node]));
      newState.allNodes.forEach((node) => {
        const updated = updatedNodes.get(node.id);
        if (updated) {
          node.name = updated.name ?? node.name;
          node.hasWarnings = updated.hasWarnings;
          node.warnings = updated.warnings;
        }
        this.resetLinks(props, node);
      });
      newState.showGraph = true;
    }
    this.applyAllNodes(newState);
  }

  public handleExpandSectionClick() {
    const newState = clone(this.defaultState);
    newState.loading = true;
    newState.showGraph = false;
    this.setState(newState);
  }

  private resetLinks(props: IPipelineGraphProps, node: IPipelineGraphNode): void {
    const { activeStageId, section, stageIndex } = props.viewState;
    if (props.execution) {
      // executions view
      node.isActive = activeStageId === node.index;
    } else {
      // pipeline config view
      if (node.section === 'triggers') {
        node.isActive = section === node.section;
      } else {
        node.isActive = stageIndex === node.index && section === 'stage';
      }
    }
    node.isHighlighted = false;
    node.parentLinks.forEach((link) => (link.isHighlighted = false));
    node.childLinks.forEach((link) => (link.isHighlighted = false));
  }

  public componentDidMount() {
    window.addEventListener('resize', this.windowResize);
    this.observeElementResize();
    this.validationSubscription = PipelineConfigValidator.subscribe((validations) => {
      this.pipelineValidations = validations;
      // Warnings do not move nodes, so the layout is kept unless the stages changed
      const statesOnly =
        !!this.props.pipeline &&
        this.state.showGraph &&
        this.state.allNodes.length > 0 &&
        this.getGraphStructure(this.props.pipeline) === this.graphStructure;
      this.updateGraph(this.props, false, statesOnly);
    });
    this.updateGraph(this.props);
  }

  private refCallback = (element: HTMLDivElement): void => {
    if (element) {
      this.element = element;
    }
  };

  private observeElementResize(): void {
    if (!window.ResizeObserver || !this.element || this.graphResizeObserver) {
      return;
    }
    this.graphResizeObserver = new ResizeObserver(this.handleElementResize);
    this.graphResizeObserver.observe(this.element);
  }

  // The stage fields the configuration graph draws. Layout measures each node in the DOM, so skip it when these
  // are unchanged.
  private getGraphStructure(pipeline: IPipeline): string {
    return JSON.stringify(
      (pipeline?.stages ?? []).map((stage) => [
        stage.refId,
        stage.name,
        stage.requisiteStageRefIds,
        stage.graphRowOverride,
      ]),
    );
  }

  @Debounce(300)
  private validatePipeline(pipeline: IPipeline): void {
    PipelineConfigValidator.validatePipeline(pipeline).catch(() => {});
  }

  public componentWillReceiveProps(nextProps: IPipelineGraphProps) {
    let updateGraph = false;
    let stateOnly = true;

    if (
      (nextProps.execution && this.graphStatusHash !== nextProps.execution.graphStatusHash) ||
      nextProps.execution !== this.props.execution
    ) {
      this.graphStatusHash = nextProps.execution.graphStatusHash;
      updateGraph = true;
      stateOnly = false;
    }

    if (nextProps.pipeline !== this.props.pipeline) {
      updateGraph = true;
      if (this.getGraphStructure(nextProps.pipeline) !== this.graphStructure) {
        stateOnly = false;
      }
      if (this.props.shouldValidate) {
        this.validatePipeline(nextProps.pipeline);
      }
    }

    if (nextProps.viewState !== this.props.viewState) {
      updateGraph = true;
    }

    if (updateGraph) {
      this.updateGraph(nextProps, this.state.showGraph, stateOnly);
    }
  }

  public componentDidUpdate(_prevProps: IPipelineGraphProps, prevState: IPipelineGraphState) {
    // Pipeline graph was just set to a loading state (Currently Showing Loading)
    // We will process and show the graph now
    if (prevState.loading !== this.state.loading && this.state.loading == true) {
      const showGraph = true;
      // This setTimeout is necessary because this.updateGraph is getting called immediately
      // after the component update and overrides the rendering engine's update operation, resulting in
      // the loading spinner not showing up. Adding the timeout will place the updateGraph function
      // at the back of the event queue and will be ran AFTER the rendering is finished.
      setTimeout(() => {
        this.updateGraph(this.props, showGraph);
      });
    }
  }

  public componentWillUnmount() {
    this.validationSubscription.unsubscribe();
    if (this.layoutRetryFrame !== null) {
      window.cancelAnimationFrame(this.layoutRetryFrame);
    }
    this.graphResizeObserver?.disconnect();
    window.removeEventListener('resize', this.windowResize);
  }

  public render() {
    const { execution } = this.props;
    const {
      allNodes,
      graphHeight,
      graphWidth,
      labelOffsetX,
      labelOffsetY,
      maxLabelWidth,
      nodeRadius,
      showGraph,
      loading,
    } = this.state;

    return (
      <div className="pipeline-graph" ref={this.refCallback} onWheel={this.handleWheel}>
        {showGraph && (
          <svg
            className="pipeline-graph"
            style={{
              height: graphHeight,
              width: graphWidth,
              padding: this.graphVerticalPadding + 'px ' + nodeRadius * 2 + 'px ' + '0 ' + nodeRadius * 2 + 'px',
            }}
          >
            <g className="placeholder">
              <foreignObject width={maxLabelWidth > 0 ? maxLabelWidth : 1} height="200">
                <div className="label-body node active" />
              </foreignObject>
            </g>
            {allNodes.map(
              (node) =>
                !node.placeholder && (
                  <g
                    key={node.id}
                    className={classNames({
                      'has-status': !!node.status,
                      active: node.isActive,
                      highlighted: node.isHighlighted,
                      warning: node.hasWarnings,
                    })}
                    transform={`translate(${node.x},${node.y})`}
                  >
                    {node.childLinks.map((link) => (
                      <PipelineGraphLink
                        key={`${link.child.id}_${link.parent.name}`}
                        link={link}
                        x={node.x}
                        y={node.y}
                      />
                    ))}
                    <PipelineGraphNode
                      isExecution={!!execution}
                      labelOffsetX={labelOffsetX}
                      labelOffsetY={labelOffsetY}
                      maxLabelWidth={maxLabelWidth}
                      nodeClicked={this.props.onNodeClick}
                      highlight={this.highlight}
                      nodeRadius={nodeRadius}
                      node={node}
                    />
                  </g>
                ),
            )}
          </svg>
        )}
        {this.expandPipelineStageThreshold &&
          !showGraph &&
          (() => (
            <>
              {loading ? (
                <div className="pipeline-loading">
                  <Spinner size="medium" />
                </div>
              ) : (
                <p>
                  {'Pipeline graph not rendered to save resoures. Pipelines with more than ' +
                    this.expandPipelineStageThreshold +
                    ' stages are not rendered initially. '}
                  <a className="clickable" onClick={this.handleExpandSectionClick}>
                    {'Expand'}
                  </a>
                </p>
              )}
              {/* The SVG and Placholder elements need to be in the DOM even
              when minimized because applyNodeHeights needs the width values */}
              <svg
                className="pipeline-graph"
                style={{
                  height: '0',
                  width: graphWidth,
                }}
              >
                <g className="placeholder">
                  <foreignObject width={maxLabelWidth > 0 ? maxLabelWidth : 1} height="200">
                    <div className="label-body node active" />
                  </foreignObject>
                </g>
              </svg>
            </>
          ))()}
      </div>
    );
  }
}
