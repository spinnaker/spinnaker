import * as React from 'react';

import './titledSection.less';

export interface ISectionProps {
  title: string;
  children?: any;
}

export default function TitledSection({ title, children }: ISectionProps) {
  return (
    <section className="titled-section">
      <div className="titled-section-header">
        <h2 className="titled-section-title">{title}</h2>
      </div>
      <div className="titled-section-contents contents vertical">{children}</div>
    </section>
  );
}
