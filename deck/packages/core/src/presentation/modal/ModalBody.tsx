import cx from 'classnames';
import React from 'react';

import './ModalBody.less';

export interface IModalBodyProps {
  className?: string;
  style?: React.CSSProperties;
  children?: React.ReactNode;
}

export const ModalBody = ({ className, style, children }: IModalBodyProps) => (
  <div className={cx('ModalBody modal-body', className)} style={style}>
    {children}
  </div>
);
