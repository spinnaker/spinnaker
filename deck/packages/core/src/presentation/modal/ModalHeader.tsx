import cx from 'classnames';
import React from 'react';

import { ModalContext } from './ModalContext';

import './ModalHeader.less';

const { useContext } = React;

export interface IModalHeaderProps {
  children?: React.ReactNode;
  className?: string;
  style?: React.CSSProperties;
  showCloseButton?: boolean;
  closeButton?: boolean;
  onClose?: () => void;
}

export interface IModalTitleProps {
  id?: string;
  children?: React.ReactNode;
  className?: string;
  style?: React.CSSProperties;
}

export const ModalTitle = ({ id, className, style, children }: IModalTitleProps) => (
  <h4 id={id} className={cx('modal-title sp-modal-heading', className)} style={style}>
    {children}
  </h4>
);

function hasHeadingChild(children: React.ReactNode): boolean {
  return React.Children.toArray(children).some(
    (child) =>
      React.isValidElement(child) &&
      (child.type === 'h1' ||
        child.type === 'h2' ||
        child.type === 'h3' ||
        child.type === 'h4' ||
        child.type === 'h5' ||
        child.type === 'h6' ||
        child.type === ModalTitle ||
        (typeof child.props?.className === 'string' && child.props.className.includes('modal-title'))),
  );
}

export const ModalHeader = ({
  className,
  style,
  children,
  showCloseButton,
  closeButton,
  onClose,
}: IModalHeaderProps) => {
  const modalContext = useContext(ModalContext);
  const handleClose = onClose ?? modalContext?.onRequestClose;
  const shouldShowClose = showCloseButton ?? closeButton ?? true;
  const renderAsHeading = !hasHeadingChild(children);

  return (
    <div className="ModalHeader modal-header" style={style}>
      {renderAsHeading ? (
        <h4 className={cx('modal-title sp-modal-title', className)}>{children}</h4>
      ) : (
        <div className={cx('sp-modal-title', className)}>{children}</div>
      )}
      {shouldShowClose && handleClose && (
        <button
          type="button"
          className="sp-modal-close"
          aria-label="Dismiss modal"
          onClick={(event) => {
            event.stopPropagation();
            handleClose();
          }}
        >
          <svg width="16" height="16" viewBox="0 0 16 16" fill="none" aria-hidden="true">
            <path d="M4 4l8 8M12 4l-8 8" stroke="currentColor" strokeWidth="1.75" strokeLinecap="round" />
          </svg>
        </button>
      )}
    </div>
  );
};
