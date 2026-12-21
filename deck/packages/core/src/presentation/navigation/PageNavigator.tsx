import { throttle } from 'lodash';
import React from 'react';

import type { IRouterInjectedProps } from '../../navigation/routerContext';
import { withRouter } from '../../navigation/routerContext';
import { ScrollToService } from '../../utils/scrollTo/scrollTo.service';

import './pageNavigation.less';

export interface INavigationPage {
  key: string;
  label: string;
  visible?: boolean;
  badge?: string;
}

export interface IPageNavigatorProps {
  scrollableContainer: string;
  deepLinkParam?: string;
  hideNavigation?: boolean;
}

export interface IPageNavigatorState {
  currentPageKey: string;
  pages: INavigationPage[];
}

class PageNavigatorComponent extends React.Component<IPageNavigatorProps & IRouterInjectedProps, IPageNavigatorState> {
  private element: HTMLDivElement;
  private container: HTMLElement | null = null;
  private navigator: HTMLElement | null = null;
  private scrollListener = throttle(() => this.handleScroll(), 20);

  constructor(props: IPageNavigatorProps & IRouterInjectedProps) {
    super(props);
    this.state = {
      currentPageKey: null,
      pages: [],
    };
  }

  public componentDidMount(): void {
    const { children, deepLinkParam, hideNavigation, scrollableContainer } = this.props;
    this.container = this.element.closest<HTMLElement>(scrollableContainer);
    if (this.container && !hideNavigation) {
      this.container.addEventListener('scroll', this.scrollListener);
    }
    this.navigator = this.element.querySelector<HTMLElement>('.page-navigation');
    if (deepLinkParam && this.props.stateParams[deepLinkParam]) {
      this.setCurrentSection(this.props.stateParams[deepLinkParam]);
    }

    const pages = React.Children.map(children, (child: any) => {
      if (child.props.pageKey && child.props.label) {
        return {
          key: child.props.pageKey,
          label: child.props.label,
          visible: child.props.visible !== false,
          badge: child.props.badge,
        };
      }
      return null;
    });
    this.setState({
      pages,
      currentPageKey: pages.length > 0 ? pages[0].key : null,
    });
  }

  public componentWillUnmount(): void {
    this.container?.removeEventListener('scroll', this.scrollListener);
    this.scrollListener.cancel();
  }

  private setCurrentSection(key: string): void {
    this.setState({ currentPageKey: key });
    this.syncLocation(key);
    if (!this.container) {
      return;
    }
    const containerTop = this.container.getBoundingClientRect().top + window.scrollY;
    ScrollToService.scrollTo(`[data-page-id="${key}"]`, this.props.scrollableContainer, containerTop);
    this.container.querySelectorAll('.highlighted').forEach((section) => section.classList.remove('highlighted'));
    this.container.querySelector(`[data-page-id="${key}"]`)?.classList.add('highlighted');
  }

  private handleScroll(): void {
    if (!this.container || !this.navigator) {
      return;
    }
    const navigatorRect = this.element.getBoundingClientRect();
    const scrollableContainerTop = this.container.getBoundingClientRect().top;

    const currentPage = this.state.pages.find((p) => {
      const content = this.container.querySelector(`[data-page-content="${p.key}"]`);
      return content ? content.getBoundingClientRect().bottom > scrollableContainerTop : false;
    });
    if (currentPage) {
      this.setState({ currentPageKey: currentPage.key });
      this.syncLocation(currentPage.key);
      this.navigator.querySelectorAll('li').forEach((link) => link.classList.remove('current'));
      this.navigator.querySelector(`[data-page-navigation-link="${currentPage.key}"]`)?.classList.add('current');
    }

    const { style } = this.navigator;
    if (navigatorRect.top < scrollableContainerTop) {
      const width = this.getNavigationWidth();
      style.width = `${width}px`;
      style.position = 'fixed';
      style.top = `${scrollableContainerTop}px`;
    } else {
      style.position = 'relative';
      style.top = '0px';
      style.width = '100%';
    }
  }

  private getNavigationWidth(): number {
    if (!this.navigator) {
      return 0;
    }
    const parent = this.navigator.parentElement;
    if (parent) {
      const parentWidth = parent.getBoundingClientRect().width;
      if (parentWidth > 0) {
        const parentStyle = window.getComputedStyle(parent);
        const borderLeft =
          parentStyle.borderLeftStyle && parentStyle.borderLeftStyle !== 'none'
            ? parseFloat(parentStyle.borderLeftWidth || '0')
            : 0;
        const borderRight =
          parentStyle.borderRightStyle && parentStyle.borderRightStyle !== 'none'
            ? parseFloat(parentStyle.borderRightWidth || '0')
            : 0;
        const horizontalChrome =
          parseFloat(parentStyle.paddingLeft || '0') +
          parseFloat(parentStyle.paddingRight || '0') +
          borderLeft +
          borderRight;
        return Math.max(0, parentWidth - horizontalChrome);
      }
    }
    return this.navigator.getBoundingClientRect().width;
  }

  private syncLocation(key: string): void {
    const { deepLinkParam } = this.props;
    if (deepLinkParam) {
      this.props.stateService.go('.', { [deepLinkParam]: key }, { notify: false, location: 'replace' });
    }
  }

  private refCallback = (element: HTMLDivElement): void => {
    if (element) {
      this.element = element;
    }
  };

  private updatePagesConfig(page: INavigationPage): void {
    const pages = [...this.state.pages];
    const pageConfig = pages.find((p) => p.key === page.key);
    if (pageConfig) {
      pageConfig.badge = page.badge;
      pageConfig.label = page.label;
      pageConfig.visible = page.visible;
      this.setState({ pages });
    }
  }

  public render(): JSX.Element {
    const { children, hideNavigation } = this.props;
    const { currentPageKey, pages } = this.state;
    const updatedChildren = React.Children.map(children, (child: any) =>
      React.cloneElement(child, { updatePagesConfig: (p: INavigationPage) => this.updatePagesConfig(p) }),
    );
    return (
      <div className="page-navigator">
        <div className="row flex-1" ref={this.refCallback}>
          {!hideNavigation && (
            <div className="col-md-3 hidden-sm hidden-xs">
              <ul className="page-navigation">
                {pages.map((page: INavigationPage, index: number) => {
                  return (
                    page.visible && (
                      <li
                        key={index}
                        data-page-navigation-link={page.key}
                        className={currentPageKey === page.key ? 'current' : ''}
                      >
                        <button
                          aria-current={currentPageKey === page.key ? 'location' : undefined}
                          type="button"
                          onClick={() => this.setCurrentSection(page.key)}
                        >
                          {page.label}
                          {page.badge && <span> {'(' + page.badge + ')'}</span>}
                        </button>
                      </li>
                    )
                  );
                })}
              </ul>
            </div>
          )}
          <div className={'col-md-' + (hideNavigation ? '12' : '9') + ' col-sm-12'}>
            <div className="sections">{updatedChildren}</div>
          </div>
        </div>
      </div>
    );
  }
}

export const PageNavigator = withRouter(PageNavigatorComponent);
PageNavigator.displayName = 'PageNavigator';
