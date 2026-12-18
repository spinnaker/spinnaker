import React from 'react';

import { tagKey } from './explorer.state';
import { useDismiss, usePanelPosition } from './panelPosition';

export interface ITagFilterProps {
  available: { names: string[]; values: { [name: string]: string[] } };
  selected: string[];
  /** the application's default filter tags, as filter keys */
  applicationDefault: string[];
  /** true while the user has not chosen anything and the application default applies */
  usingDefault: boolean;
  /** undefined: follow the application default; otherwise the user's own choice (empty: no tag filter) */
  onChange: (keys: string[] | undefined) => void;
}

const label = (key: string) => key.split(':').map(decodeURIComponent).join(':');

/** Narrows the page to the pipelines carrying the selected tags; the application can preselect some. */
export function TagFilter({ available, selected, applicationDefault, usingDefault, onChange }: ITagFilterProps) {
  const [open, setOpen] = React.useState(false);
  const [anchor, panelStyle] = usePanelPosition(open, 'side');
  useDismiss(anchor, open, () => setOpen(false));
  React.useEffect(() => {
    if (open) {
      anchor.current
        ?.querySelector<HTMLElement>(
          '.explorer-picker-panel input:not(:disabled), .explorer-picker-panel button:not(:disabled)',
        )
        ?.focus();
    }
  }, [open]);
  if (!available.names.length && !applicationDefault.length) {
    return null;
  }
  const toggle = (key: string) =>
    onChange(selected.includes(key) ? selected.filter((k) => k !== key) : [...selected, key]);
  const summary = selected.length
    ? `Tag: ${selected.map(label).join(', ')}${usingDefault ? ' (application default)' : ''}`
    : 'All tags';
  return (
    <div ref={anchor} className="explorer-picker explorer-tags" data-tag-filter={selected.join(',')}>
      <button
        className="explorer-select"
        aria-expanded={open}
        aria-haspopup="true"
        onClick={() => setOpen(!open)}
        title={summary}
      >
        {summary} ▾
      </button>
      {open && (
        <div className="explorer-picker-panel" style={panelStyle}>
          <div className="explorer-picker-actions">
            <button className="link" disabled={!selected.length} onClick={() => onChange([])}>
              Clear
            </button>
            {applicationDefault.length > 0 && (
              <button className="link" disabled={usingDefault} onClick={() => onChange(undefined)}>
                Application default
              </button>
            )}
          </div>
          <div className="explorer-picker-list">
            {available.names.map((name) => (
              <details
                key={name}
                className="explorer-tag-group"
                open={
                  available.names.length <= 2 || available.values[name].some((v) => selected.includes(tagKey(name, v)))
                }
              >
                <summary>{name}</summary>
                {available.values[name].map((value) => (
                  <label key={value} className="explorer-picker-item">
                    <input
                      type="checkbox"
                      checked={selected.includes(tagKey(name, value))}
                      onChange={() => toggle(tagKey(name, value))}
                    />
                    {value}
                  </label>
                ))}
              </details>
            ))}
          </div>
        </div>
      )}
    </div>
  );
}
