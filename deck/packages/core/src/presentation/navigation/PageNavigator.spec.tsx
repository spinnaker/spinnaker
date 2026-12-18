import { UIRouterContext, UIRouterReact } from '@uirouter/react';
import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import React from 'react';

import { PageNavigator } from './PageNavigator';
import { PageSection } from './PageSection';

describe('PageNavigator', () => {
  let router: UIRouterReact;

  beforeEach(() => {
    router = new UIRouterReact();
  });

  afterEach(() => {
    router.dispose();
  });

  function renderNavigator() {
    return render(
      <UIRouterContext.Provider value={router}>
        <div className="container" style={{ height: 60, overflowY: 'scroll' }}>
          <PageNavigator scrollableContainer=".container">
            <PageSection pageKey="one" label="One">
              <div style={{ height: 100 }} />
            </PageSection>
            <PageSection pageKey="two" label="Two">
              <div style={{ height: 100 }} />
            </PageSection>
          </PageNavigator>
        </div>
      </UIRouterContext.Provider>,
    );
  }

  it('scrolls to the selected section in direct React usage', async () => {
    const { container } = renderNavigator();
    const scrollable = container.querySelector<HTMLElement>('.container');
    scrollable.scrollTo = vi.fn();

    const navigationControl = await screen.findByRole('button', { name: 'Two' });
    expect(screen.getByRole('button', { name: 'One' })).toHaveAttribute('aria-current', 'location');
    expect(navigationControl).not.toHaveAttribute('aria-current');
    navigationControl.focus();
    expect(navigationControl).toHaveFocus();
    await userEvent.keyboard('{Enter}');

    expect(container.querySelector('[data-page-id="two"]')).toHaveClass('highlighted');
    expect(screen.getByRole('button', { name: 'One' })).not.toHaveAttribute('aria-current');
    expect(navigationControl).toHaveAttribute('aria-current', 'location');
    await waitFor(() =>
      expect(scrollable.scrollTo).toHaveBeenCalledWith(expect.objectContaining({ behavior: 'smooth' })),
    );
  });

  it('loads navigation styles for direct React usage', async () => {
    const { container } = renderNavigator();
    const navigation = await screen.findByRole('list');
    const heading = container.querySelector('h4.sticky-header');
    const mutedColor = window.getComputedStyle(document.documentElement).getPropertyValue('--deck-text-muted').trim();

    expect(window.getComputedStyle(navigation).listStyleType).toBe('none');
    expect(window.getComputedStyle(navigation).textTransform).toBe('none');
    expect(window.getComputedStyle(heading).paddingTop).toBe('10px');
    expect(window.getComputedStyle(screen.getByRole('button', { name: 'Two' })).color).toBe(
      mutedColor || 'rgb(71, 85, 105)',
    );
  });

  it('keeps the left navigation pinned to its column width when scrolling down and back up', async () => {
    const { container } = renderNavigator();
    const scrollable = container.querySelector<HTMLElement>('.container');
    const navigatorRow = container.querySelector<HTMLElement>('.page-navigator > .row');
    const navigation = await screen.findByRole('list');
    const navColumn = navigation.parentElement;

    vi.spyOn(scrollable, 'getBoundingClientRect').mockReturnValue({
      top: 100,
      bottom: 600,
      left: 0,
      right: 1200,
      width: 1200,
      height: 500,
      x: 0,
      y: 100,
      toJSON: () => ({}),
    });

    navColumn.style.paddingLeft = '0px';
    navColumn.style.paddingRight = '5px';
    vi.spyOn(navColumn, 'getBoundingClientRect').mockReturnValue({
      top: 100,
      bottom: 400,
      left: 0,
      right: 240,
      width: 240,
      height: 300,
      x: 0,
      y: 100,
      toJSON: () => ({}),
    });

    // Simulate viewport-wide expansion if position: fixed is applied while width is 100%
    vi.spyOn(navigation, 'getBoundingClientRect').mockImplementation(() => {
      const width = navigation.style.position === 'fixed' && navigation.style.width === '100%' ? 1440 : 235;
      return {
        top: 100,
        bottom: 300,
        left: 0,
        right: width,
        width,
        height: 200,
        x: 0,
        y: 100,
        toJSON: () => ({}),
      };
    });

    let rowTop = 120;
    vi.spyOn(navigatorRow, 'getBoundingClientRect').mockImplementation(() => ({
      top: rowTop,
      bottom: rowTop + 800,
      left: 0,
      right: 1200,
      width: 1200,
      height: 800,
      x: 0,
      y: rowTop,
      toJSON: () => ({}),
    }));

    // Scroll near top first (sets width: 100%, position: relative)
    fireEvent.scroll(scrollable);
    expect(navigation.style.position).toBe('relative');
    expect(navigation.style.width).toBe('100%');

    // Wait past throttle window, then scroll down past container top
    await new Promise((resolve) => setTimeout(resolve, 30));
    rowTop = 20;
    fireEvent.scroll(scrollable);

    expect(navigation.style.position).toBe('fixed');
    expect(navigation.style.width).toBe('235px');
    expect(navigation.style.top).toBe('100px');
  });
});
