import cx from 'classnames';
import { isNumber } from 'lodash';
import React, { useEffect, useMemo, useRef, useState } from 'react';
import ReactDOM from 'react-dom';
import { CSSTransition } from 'react-transition-group';

import { ModalBody } from './ModalBody';
import { ModalContext } from './ModalContext';
import { ModalFooter } from './ModalFooter';
import { ModalHeader, ModalTitle } from './ModalHeader';
import { TabBoundary } from '../TabBoundary';
import { useEventListener, useLatestCallback } from '../hooks';

import './Modal.less';

// Track open modals in z-order so only the top-most modal handles Escape and Tab trapping
const openModalStack: symbol[] = [];
const stackListeners = new Set<() => void>();

function notifyStackListeners(): void {
  stackListeners.forEach((listener) => listener());
}

function registerOpenModal(token: symbol): () => void {
  openModalStack.push(token);
  notifyStackListeners();
  return () => {
    const idx = openModalStack.lastIndexOf(token);
    if (idx !== -1) {
      openModalStack.splice(idx, 1);
      notifyStackListeners();
    }
  };
}

function isTopMostModal(token: symbol): boolean {
  return openModalStack.length > 0 && openModalStack[openModalStack.length - 1] === token;
}

// Ref-counted aria-hidden management for background siblings when one or more modals are open
const hiddenSiblingCounts = new Map<Element, { count: number; prevAriaHidden: string | null }>();

function hideBackgroundSiblings(portalRoot: Element | null): () => void {
  const unhidSelf = Boolean(portalRoot && hiddenSiblingCounts.has(portalRoot));
  if (unhidSelf && portalRoot) {
    portalRoot.removeAttribute('aria-hidden');
  }
  const hidden: Element[] = [];
  Array.from(document.body.children).forEach((child) => {
    if (child === portalRoot || child.tagName === 'SCRIPT' || child.tagName === 'STYLE') {
      return;
    }
    if (child.querySelector?.('.sp-modal, .sp-modal-backdrop')) {
      return;
    }
    const existing = hiddenSiblingCounts.get(child);
    if (existing) {
      existing.count += 1;
    } else {
      hiddenSiblingCounts.set(child, { count: 1, prevAriaHidden: child.getAttribute('aria-hidden') });
      child.setAttribute('aria-hidden', 'true');
    }
    hidden.push(child);
  });

  return () => {
    if (unhidSelf && portalRoot && hiddenSiblingCounts.has(portalRoot)) {
      portalRoot.setAttribute('aria-hidden', 'true');
    }
    hidden.forEach((child) => {
      const entry = hiddenSiblingCounts.get(child);
      if (!entry) {
        return;
      }
      entry.count -= 1;
      if (entry.count <= 0) {
        hiddenSiblingCounts.delete(child);
        if (entry.prevAriaHidden === null) {
          child.removeAttribute('aria-hidden');
        } else {
          child.setAttribute('aria-hidden', entry.prevAriaHidden);
        }
      }
    });
  };
}

export type ModalSize = 'sm' | 'md' | 'lg' | 'xl' | 'fullscreen';

const SIZE_MAX_WIDTHS: Record<ModalSize, string> = {
  sm: '480px',
  md: '640px',
  lg: '900px',
  xl: '1140px',
  fullscreen: 'calc(100vw - 64px)',
};

const BS_SIZE_TO_MODAL_SIZE: Record<string, ModalSize> = {
  sm: 'sm',
  small: 'sm',
  md: 'md',
  medium: 'md',
  lg: 'lg',
  large: 'lg',
};

function resolveSizeFromDialogClass(dialogClassName?: string): ModalSize | undefined {
  if (!dialogClassName) {
    return undefined;
  }
  const tokens = dialogClassName.split(/\s+/);
  if (tokens.includes('modal-fullscreen')) {
    return 'fullscreen';
  }
  if (tokens.includes('modal-xl')) {
    return 'xl';
  }
  if (tokens.includes('modal-lg') || tokens.includes('wizard-modal')) {
    return 'lg';
  }
  if (tokens.includes('modal-sm')) {
    return 'sm';
  }
  if (tokens.includes('modal-md')) {
    return 'md';
  }
  return undefined;
}

export interface IModalProps {
  isOpen?: boolean;
  show?: boolean;
  size?: ModalSize;
  bsSize?: 'sm' | 'small' | 'md' | 'medium' | 'lg' | 'large';
  maxWidth?: number | string;
  className?: string;
  dialogClassName?: string;
  backdrop?: boolean | 'static';
  keyboard?: boolean;
  animation?: boolean;
  closeOnBackdropClick?: boolean;
  closeOnEscape?: boolean;
  onRequestClose?: () => any;
  onHide?: () => any;
  onAfterClose?: () => any;
  onExited?: () => any;
  'aria-labelledby'?: string;
  'aria-label'?: string;
  children?: React.ReactNode;
}

const ModalBase = ({
  isOpen: isOpenProp,
  show,
  size,
  bsSize,
  maxWidth,
  className,
  dialogClassName,
  backdrop = true,
  keyboard = true,
  animation = true,
  closeOnBackdropClick,
  closeOnEscape,
  onRequestClose,
  onHide,
  onAfterClose,
  onExited,
  'aria-labelledby': ariaLabelledBy,
  'aria-label': ariaLabel,
  children,
}: IModalProps) => {
  const isOpen = isOpenProp ?? show ?? false;
  const handleCloseRequest = onRequestClose ?? onHide;
  const handleAfterClose = onAfterClose ?? onExited;
  const allowBackdropClose = closeOnBackdropClick ?? (backdrop !== 'static' && backdrop !== false);
  const allowEscapeClose = closeOnEscape ?? keyboard !== false;

  const memoizedRequestClose = useLatestCallback(() => {
    handleCloseRequest?.();
  });

  const modalTokenRef = useRef<symbol>(Symbol('modal'));
  const [isTopMost, setIsTopMost] = useState<boolean>(false);

  useEffect(() => {
    if (!isOpen) {
      setIsTopMost(false);
      return undefined;
    }
    const syncTopMost = () => setIsTopMost(isTopMostModal(modalTokenRef.current));
    stackListeners.add(syncTopMost);
    const unregister = registerOpenModal(modalTokenRef.current);
    return () => {
      stackListeners.delete(syncTopMost);
      unregister();
    };
  }, [isOpen]);

  const keydownCallback = (event: KeyboardEvent) => {
    if (event.defaultPrevented || !isTopMostModal(modalTokenRef.current)) {
      return;
    }
    if ((event.key === 'Escape' || event.keyCode === 27) && allowEscapeClose) {
      event.preventDefault();
      memoizedRequestClose();
    }
  };
  useEventListener(document, 'keydown', isOpen ? keydownCallback : null);

  const portalRef = useRef<HTMLDivElement>(null);

  useEffect(() => {
    if (!isOpen) {
      return undefined;
    }
    return hideBackgroundSiblings(portalRef.current);
  }, [isOpen]);

  const wasOpenRef = useRef(isOpen);
  useEffect(() => {
    if (animation === false && wasOpenRef.current && !isOpen) {
      handleAfterClose?.();
    }
    wasOpenRef.current = isOpen;
  }, [animation, isOpen, handleAfterClose]);

  const modalContext = useMemo(() => ({ onRequestClose: memoizedRequestClose }), [memoizedRequestClose]);

  const resolvedSize =
    size ??
    (bsSize ? BS_SIZE_TO_MODAL_SIZE[bsSize] : undefined) ??
    resolveSizeFromDialogClass(dialogClassName) ??
    (maxWidth ? undefined : 'md');
  const resolvedMaxWidth =
    (isNumber(maxWidth) ? `${maxWidth}px` : maxWidth) ?? (resolvedSize ? SIZE_MAX_WIDTHS[resolvedSize] : '640px');
  const isFullscreen = resolvedSize === 'fullscreen';

  const handleOverlayMouseDown = (event: React.MouseEvent<HTMLDivElement>) => {
    if (event.target === event.currentTarget && allowBackdropClose) {
      memoizedRequestClose();
    }
  };

  const handleOverlayClick = (event: React.MouseEvent<HTMLDivElement>) => {
    // Prevent synthetic React click events inside portaled modals from bubbling to React ancestor
    // triggers (e.g. a button wrapping <Modal>) while allowing the native click event to reach
    // document listeners such as react-bootstrap Dropdown's RootCloseWrapper.
    const nativeEvent = event.nativeEvent;
    const originalStopPropagation = nativeEvent.stopPropagation;
    nativeEvent.stopPropagation = () => {};
    try {
      event.stopPropagation();
    } finally {
      nativeEvent.stopPropagation = originalStopPropagation;
    }
  };

  const dialog = (
    <div
      className={cx('Modal sp-modal modal', className)}
      onMouseDown={handleOverlayMouseDown}
      onClick={handleOverlayClick}
    >
      <div
        className={cx('modal-dialog sp-dialog-sizer', resolvedSize && `sp-modal-${resolvedSize}`, dialogClassName)}
        role="document"
        style={{ maxWidth: resolvedMaxWidth }}
      >
        <div
          className={cx('modal-content sp-dialog-content', isFullscreen && 'sp-dialog-fullscreen')}
          role="dialog"
          aria-modal="true"
          aria-labelledby={ariaLabelledBy}
          aria-label={ariaLabel}
        >
          {children}
        </div>
      </div>
    </div>
  );

  if (animation === false) {
    if (!isOpen) {
      return null;
    }
    return (
      <ModalContext.Provider value={modalContext}>
        {ReactDOM.createPortal(
          <div ref={portalRef}>
            <TabBoundary active={isOpen && isTopMost}>
              {backdrop !== false && <div className="sp-modal-backdrop" />}
              {dialog}
            </TabBoundary>
          </div>,
          document.body,
        )}
      </ModalContext.Provider>
    );
  }

  return (
    <ModalContext.Provider value={modalContext}>
      {ReactDOM.createPortal(
        <div ref={portalRef}>
          <TabBoundary active={isOpen && isTopMost}>
            {backdrop !== false && (
              <CSSTransition in={isOpen} timeout={200} mountOnEnter={true} unmountOnExit={true}>
                <div className="sp-modal-backdrop" />
              </CSSTransition>
            )}
            <CSSTransition
              in={isOpen}
              timeout={200}
              mountOnEnter={true}
              unmountOnExit={true}
              onExited={handleAfterClose}
            >
              {dialog}
            </CSSTransition>
          </TabBoundary>
        </div>,
        document.body,
      )}
    </ModalContext.Provider>
  );
};

export const Modal = Object.assign(ModalBase, {
  Header: ModalHeader,
  Title: ModalTitle,
  Body: ModalBody,
  Footer: ModalFooter,
});
