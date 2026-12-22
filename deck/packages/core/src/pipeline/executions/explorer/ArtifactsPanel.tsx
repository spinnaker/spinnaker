import React from 'react';

import type { IArtifactEntry, IArtifactGroup } from './artifacts.utils';

const ROLE_LABEL: { [role: string]: string } = {
  input: 'input',
  consumed: 'uses',
  required: 'needs',
  produced: 'produces',
  deployed: 'deployed',
};

function Entry({ entry }: { entry: IArtifactEntry }) {
  const [open, setOpen] = React.useState(false);
  return (
    <div className="explorer-artifact" data-artifact-role={entry.role}>
      <div className="explorer-artifact-row" onClick={() => setOpen(!open)}>
        <span className={`explorer-role role-${entry.role}`}>{ROLE_LABEL[entry.role]}</span>
        <span className="explorer-artifact-name">{entry.name}</span>
        {entry.version && <span className="explorer-chip">{entry.version}</span>}
        <span className="explorer-subtle">{entry.type}</span>
        {entry.role === 'required' && <span className="explorer-unresolved">not resolved</span>}
        <span className="explorer-spacer" />
        <span className="explorer-subtle">{open ? 'hide' : 'details'}</span>
      </div>
      {open && <pre className="explorer-json explorer-artifact-detail">{JSON.stringify(entry.detail, null, 2)}</pre>}
    </div>
  );
}

export function ArtifactsPanel({ groups, loading }: { groups: IArtifactGroup[]; loading: boolean }) {
  if (loading) {
    return <div className="explorer-subtle explorer-hint">Loading artifacts…</div>;
  }
  if (!groups.length) {
    return <div className="explorer-subtle explorer-hint">This execution has no artifacts or deployed images.</div>;
  }
  return (
    <div className="explorer-artifacts">
      {groups.map((group) => (
        <div key={group.id} className="explorer-artifact-group" data-artifact-group={group.id}>
          <div className="explorer-artifact-group-title">
            {group.title} <span className="explorer-subtle">{group.subtitle}</span>
            {group.needs > 0 && (
              <span className={`explorer-chip${group.unresolved ? ' explorer-chip-failure' : ''}`}>
                {group.unresolved
                  ? `${group.unresolved} of ${group.needs} required not resolved`
                  : `${group.needs} required, all resolved`}
              </span>
            )}
          </div>
          {group.entries.map((entry) => (
            <Entry key={entry.key} entry={entry} />
          ))}
        </div>
      ))}
    </div>
  );
}
