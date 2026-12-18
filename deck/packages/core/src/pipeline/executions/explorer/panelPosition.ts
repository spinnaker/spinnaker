import React from 'react';

const PANEL_WIDTH = 320;
const PANEL_HEIGHT = 380;

/**
 * Where to put a dropdown panel next to its button: fixed, and kept inside the window, because the buttons sit in a
 * toolbar or rail and a panel anchored to one side would otherwise run off the page. 'side' opens to the right of the
 * button (for the filter rail); 'below' opens under it.
 */
export function usePanelPosition(
  open: boolean,
  placement: 'below' | 'side' = 'below',
): [React.RefObject<HTMLDivElement>, React.CSSProperties] {
  const ref = React.useRef<HTMLDivElement>(null);
  const [style, setStyle] = React.useState<React.CSSProperties>({});
  // measured after every render while open: the toolbar reflows when a filter changes its button's label
  React.useLayoutEffect(() => {
    if (open && ref.current) {
      const rect = ref.current.getBoundingClientRect();
      const side = placement === 'side';
      const top = side ? Math.max(8, Math.min(rect.top, window.innerHeight - PANEL_HEIGHT - 8)) : rect.bottom + 2;
      const wanted = side ? rect.right + 8 : rect.left;
      const left = Math.max(8, Math.min(wanted, window.innerWidth - PANEL_WIDTH - 24));
      if (style.top !== top || style.left !== left) {
        setStyle({ position: 'fixed', top, left });
      }
    }
  });
  return [ref, style];
}

/** Closes an open panel on a click outside its anchor, or on Escape. */
export function useDismiss(ref: React.RefObject<HTMLElement>, open: boolean, close: () => void) {
  React.useEffect(() => {
    if (!open) {
      return undefined;
    }
    const onDown = (e: MouseEvent) => {
      if (ref.current && !ref.current.contains(e.target as Node)) {
        close();
      }
    };
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') {
        close();
        // back to the button that opened it, so keyboard users are not dropped at the top of the page
        ref.current?.querySelector<HTMLElement>('button.explorer-select')?.focus();
      }
    };
    document.addEventListener('mousedown', onDown);
    document.addEventListener('keydown', onKey);
    return () => {
      document.removeEventListener('mousedown', onDown);
      document.removeEventListener('keydown', onKey);
    };
  }, [open]);
}
