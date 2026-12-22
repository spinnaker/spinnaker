import React from 'react';

import { describeParameters, formatSize } from './artifacts.utils';
import type { IExecution } from '../../../domain';

/** Pipeline inputs are listed by name, size and a short preview; the value is shown only when expanded. */
export function InputsPanel({
  execution,
  loaded,
  loading,
}: {
  execution: IExecution;
  loaded: boolean;
  loading: boolean;
}) {
  const [open, setOpen] = React.useState<{ [name: string]: boolean }>({});
  const trigger: any = execution.trigger || {};
  const parameters = describeParameters(trigger.parameters);
  const declared = trigger.parameterCount || 0;

  if (loading) {
    return <div className="explorer-subtle explorer-hint">Loading inputs…</div>;
  }
  if (!loaded && declared === 0) {
    return <div className="explorer-subtle explorer-hint">This execution was started without parameters.</div>;
  }
  return (
    <div className="explorer-inputs">
      {parameters.length === 0 && <div className="explorer-subtle explorer-hint">No parameters.</div>}
      {parameters.map((p) => (
        <div key={p.name} className="explorer-input" data-input-name={p.name}>
          <div className="explorer-input-row" onClick={() => setOpen({ ...open, [p.name]: !open[p.name] })}>
            <span className="explorer-mono explorer-input-name">{p.name}</span>
            <span className="explorer-subtle explorer-input-preview">{p.preview}</span>
            <span className="explorer-spacer" />
            <span className="explorer-subtle">{formatSize(p.size)}</span>
            <span className="explorer-subtle">{open[p.name] ? 'hide' : 'show'}</span>
          </div>
          {open[p.name] && <pre className="explorer-json explorer-input-value">{p.value}</pre>}
        </div>
      ))}
    </div>
  );
}
