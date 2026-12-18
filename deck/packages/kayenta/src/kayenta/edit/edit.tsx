import { UIView } from '@uirouter/react';
import * as React from 'react';

import ConfigList from './configList';
import Footer from './footer';

/*
 * Component for editing canary configurations for an application.
 */
export default function CanaryConfigEdit() {
  const noWrap = { wrap: false };
  return (
    <div className="vertical flex-1 canary-config-page">
      <div className="canary-config-layout flex-1">
        <aside className="canary-config-sidebar">
          <ConfigList />
        </aside>
        <main className="canary-config-main vertical flex-1">
          <UIView {...noWrap} name="detail" />
        </main>
      </div>
      <Footer>
        <UIView {...noWrap} name="footer" />
      </Footer>
    </div>
  );
}
