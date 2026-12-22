import React from 'react';

const NAV = '[data-nav]';

export interface IRovingNav {
  ref: React.RefObject<HTMLDivElement>;
  onFocus: (e: React.FocusEvent) => void;
  onKeyDown: (e: React.KeyboardEvent) => void;
}

export const navItems = (root: HTMLElement): HTMLElement[] => Array.from(root.querySelectorAll<HTMLElement>(NAV));

/**
 * One tab stop for a long list, arrow keys inside it ("roving tabindex"). Items carry `data-nav`; the tab stop is the
 * last item that had focus, else the item marked `data-nav-default` (the selected row), else the first. Tabindexes are
 * set on the DOM after every render so that items that appear or disappear (a group expanding, a filter changing)
 * never leave the list without a tab stop.
 *
 * Handled here: Up, Down, Home, End, and Enter or Space (which click the item). `onItemKey` gets every other key
 * pressed on an item itself (not on a control inside it) and can call preventDefault to take it.
 */
export function useRovingNav(onItemKey?: (e: React.KeyboardEvent, item: HTMLElement, items: HTMLElement[]) => void) {
  const ref = React.useRef<HTMLDivElement>(null);
  const active = React.useRef<string>();
  React.useLayoutEffect(() => {
    if (!ref.current) {
      return;
    }
    const items = navItems(ref.current);
    const stop =
      items.find((i) => i.dataset.nav === active.current) || items.find((i) => 'navDefault' in i.dataset) || items[0];
    items.forEach((i) => i.setAttribute('tabindex', i === stop ? '0' : '-1'));
  });
  const onFocus = (e: React.FocusEvent) => {
    const target = e.target as HTMLElement;
    if (target.dataset.nav) {
      active.current = target.dataset.nav;
      navItems(ref.current).forEach((i) => i.setAttribute('tabindex', i === target ? '0' : '-1'));
    }
  };
  const onKeyDown = (e: React.KeyboardEvent) => {
    const item = e.target as HTMLElement;
    if (!item.dataset?.nav || e.altKey || e.ctrlKey || e.metaKey) {
      return;
    }
    const items = navItems(ref.current);
    const at = items.indexOf(item);
    const go = (i: number) => {
      e.preventDefault();
      items[Math.max(0, Math.min(items.length - 1, i))]?.focus();
    };
    switch (e.key) {
      case 'ArrowDown':
        return go(at + 1);
      case 'ArrowUp':
        return go(at - 1);
      case 'Home':
        return go(0);
      case 'End':
        return go(items.length - 1);
      case 'Enter':
      case ' ':
        // a button is activated by the browser; everything else is a row or header that acts on click
        if (item.tagName !== 'BUTTON') {
          e.preventDefault();
          item.click();
        }
        return;
      default:
        onItemKey?.(e, item, items);
    }
  };
  return { ref, onFocus, onKeyDown } as IRovingNav;
}
