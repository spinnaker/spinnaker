import React from 'react';

const PANEL_WIDTH = 320;

/**
 * Where to put a dropdown panel under its button: fixed, and kept inside the window, because the buttons sit in a
 * toolbar that wraps and a panel anchored to one side would otherwise run off the page.
 */
export function usePanelPosition(open: boolean): [React.RefObject<HTMLDivElement>, React.CSSProperties] {
  const ref = React.useRef<HTMLDivElement>(null);
  const [style, setStyle] = React.useState<React.CSSProperties>({});
  // measured after every render while open: the toolbar reflows when a filter changes its button's label
  React.useLayoutEffect(() => {
    if (open && ref.current) {
      const rect = ref.current.getBoundingClientRect();
      const top = rect.bottom + 2;
      const left = Math.max(8, Math.min(rect.left, window.innerWidth - PANEL_WIDTH - 24));
      if (style.top !== top || style.left !== left) {
        setStyle({ position: 'fixed', top, left });
      }
    }
  });
  return [ref, style];
}
