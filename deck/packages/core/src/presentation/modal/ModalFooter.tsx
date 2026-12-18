import cx from 'classnames';
import React from 'react';

import './ModalFooter.less';

export interface IModalFooterProps {
  className?: string;
  style?: React.CSSProperties;
  primaryActions?: React.ReactNode;
  secondaryActions?: React.ReactNode;
  children?: React.ReactNode;
}

export const ModalFooter = ({ className, style, primaryActions, secondaryActions, children }: IModalFooterProps) => (
  <div className={cx('ModalFooter modal-footer', className)} style={style}>
    {secondaryActions && <div className="sp-modal-footer-left">{secondaryActions}</div>}
    {primaryActions && <div className="sp-modal-footer-right">{primaryActions}</div>}
    {children && <div className="sp-modal-footer-actions">{children}</div>}
  </div>
);
