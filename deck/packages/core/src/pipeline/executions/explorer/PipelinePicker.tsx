import React from 'react';

import type { IPipelineRef } from './explorer.groups';
import { usePanelPosition } from './panelPosition';

const MAX_LISTED = 100;

export interface IPipelinePickerProps {
  pipelines: IPipelineRef[];
  selected: string[];
  onChange: (names: string[]) => void;
}

/** A searchable multi-select for pipelines; a select box does not scale to hundreds of them. */
export function PipelinePicker({ pipelines, selected, onChange }: IPipelinePickerProps) {
  const [open, setOpen] = React.useState(false);
  const [anchor, panelStyle] = usePanelPosition(open);
  const [query, setQuery] = React.useState('');
  const matches = pipelines.filter((p) => p.name.toLowerCase().includes(query.trim().toLowerCase()));
  const toggle = (name: string) =>
    onChange(selected.includes(name) ? selected.filter((n) => n !== name) : [...selected, name]);
  return (
    <div ref={anchor} className="explorer-picker">
      <button className="explorer-select" aria-expanded={open} onClick={() => setOpen(!open)}>
        {selected.length ? `${selected.length} pipeline${selected.length > 1 ? 's' : ''}` : 'All pipelines'} ▾
      </button>
      {open && (
        <div className="explorer-picker-panel" style={panelStyle}>
          <input
            autoFocus
            className="explorer-search"
            placeholder={`Find among ${pipelines.length} pipelines`}
            value={query}
            onChange={(e) => setQuery(e.target.value)}
          />
          <div className="explorer-picker-actions">
            <button className="link" disabled={!selected.length} onClick={() => onChange([])}>
              Clear
            </button>
            <button className="link" disabled={!matches.length} onClick={() => onChange(matches.map((p) => p.name))}>
              Select {matches.length} shown
            </button>
            <button className="link" onClick={() => setOpen(false)}>
              Done
            </button>
          </div>
          <div className="explorer-picker-list">
            {matches.slice(0, MAX_LISTED).map((p) => (
              <label key={p.id} className="explorer-picker-item">
                <input type="checkbox" checked={selected.includes(p.name)} onChange={() => toggle(p.name)} />
                {p.name}
              </label>
            ))}
            {matches.length > MAX_LISTED && (
              <div className="explorer-subtle explorer-hint">
                {matches.length - MAX_LISTED} more: type to narrow the list
              </div>
            )}
          </div>
        </div>
      )}
    </div>
  );
}
