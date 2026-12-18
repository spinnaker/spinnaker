import { UISref } from '@uirouter/react';
import { sortBy } from 'lodash';
import * as React from 'react';
import { connect } from 'react-redux';

import CreateConfigButton from './createConfigButton';
import type { ICanaryConfigSummary } from '../domain/ICanaryConfigSummary';
import FormattedDate from '../layout/formattedDate';
import { OwnedBy } from './ownedBy';
import type { ICanaryState } from '../reducers';

import './configList.less';

interface IConfigListStateProps {
  configs: ICanaryConfigSummary[];
  selectedConfigId: string;
  application: string;
}

/*
 * Shows a list of available configurations the user can select for editing.
 */
function ConfigList({ configs, selectedConfigId, application }: IConfigListStateProps) {
  const [filterText, setFilterText] = React.useState('');
  const normalizedFilter = filterText.trim().toLowerCase();
  const visibleConfigs = normalizedFilter
    ? configs.filter(
        (config) =>
          config.name.toLowerCase().includes(normalizedFilter) ||
          (config.applications || []).some((app) => app.toLowerCase().includes(normalizedFilter)),
      )
    : configs;

  return (
    <section className="config-list">
      <div className="config-list-header">
        <div className="config-list-title-row">
          <span className="config-list-title">Configurations</span>
          <span className="config-list-count">{visibleConfigs.length}</span>
        </div>
        <input
          type="search"
          className="form-control input-sm config-list-search"
          placeholder="Filter configurations..."
          value={filterText}
          onChange={(event) => setFilterText(event.target.value)}
          aria-label="Filter canary configurations"
        />
      </div>
      <ul className="config-list-items list-unstyled">
        {visibleConfigs.map((config) => (
          <li key={config.id} className={config.id === selectedConfigId ? 'selected' : ''}>
            <UISref to=".configDetail" params={{ id: config.id, new: false, copy: false }}>
              <a>
                <div className="config-list-item-name">{config.name}</div>
                <div className="config-list-item-meta">
                  <span>
                    Edited <FormattedDate dateIso={config.updatedTimestampIso} />
                  </span>
                  <OwnedBy owningApplications={config.applications} currentApplication={application} />
                </div>
              </a>
            </UISref>
          </li>
        ))}
        {visibleConfigs.length === 0 && <li className="config-list-empty">No matching configurations</li>}
      </ul>
      <div className="config-list-footer">
        <CreateConfigButton />
      </div>
    </section>
  );
}

function mapStateToProps(state: ICanaryState): IConfigListStateProps {
  const selectedConfigId = state.selectedConfig.config ? state.selectedConfig.config.id : null;
  const application = state.data.application.name;
  return {
    selectedConfigId,
    configs: sortBy(state.data.configSummaries, 'name'),
    application,
  };
}

export default connect(mapStateToProps)(ConfigList);
