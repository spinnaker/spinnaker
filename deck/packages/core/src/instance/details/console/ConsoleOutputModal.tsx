import * as React from 'react';

import type { IInstanceMultiOutputLog } from '../../InstanceReader';
import { InstanceReader } from '../../InstanceReader';
import { SETTINGS } from '../../../config/settings';
import type { IInstance } from '../../../domain';
import type { IModalComponentProps } from '../../../presentation';
import { ModalBody, ModalFooter, ModalHeader, useData } from '../../../presentation';
import { Spinner } from '../../../widgets';

import './ConsoleOutputModal.less';

export interface IConsoleOutputModalProps extends IModalComponentProps {
  instance: IInstance;
  usesMultiOutput: boolean;
}

export const ConsoleOutputModal = ({ dismissModal, instance, usesMultiOutput }: IConsoleOutputModalProps) => {
  const logContainerEnd = React.useRef(null);
  const [autoRefresh, setAutoRefresh] = React.useState(false);

  const getConsoleOutput = () => {
    return InstanceReader.getConsoleOutput(instance.account, instance.region, instance.id, instance.provider);
  };
  const { result: consoleOutputResponse, status, error, refresh: refreshLogs } = useData(getConsoleOutput, null, []);

  const consoleOutput = consoleOutputResponse?.output;
  // Track the selected tab by name so it survives a refresh; fall back to the first container.
  const [selectedLogName, setSelectedLogName] = React.useState<string>();
  const multiOutputLogs = usesMultiOutput ? (consoleOutput as IInstanceMultiOutputLog[]) ?? [] : [];
  const selectedLog = multiOutputLogs.find((log) => log.name === selectedLogName) ?? multiOutputLogs[0];
  // Only show the spinner until the first result arrives; refreshes keep the current content visible.
  const loading = status === 'PENDING' && !consoleOutputResponse;
  const refreshing = status === 'PENDING' && !loading;

  const refreshInterval = SETTINGS.consoleLogRefreshIntervalMs ?? 30000;

  React.useEffect(() => {
    if (!autoRefresh) return undefined;
    const intervalId = setInterval(refreshLogs, refreshInterval);
    return () => clearInterval(intervalId);
  }, [autoRefresh, refreshLogs, refreshInterval]);

  const jumpToEnd = () => {
    logContainerEnd.current.scrollIntoView({ behavior: 'smooth' });
  };

  return (
    <>
      <ModalHeader>Console Output: {instance.id}</ModalHeader>
      <ModalBody>
        <div id="console-output">
          <div className="row">
            <div className="col-md-12">
              {loading && (
                <div className="horizontal center middle spinner-container">
                  <Spinner size="small" />
                </div>
              )}
              {usesMultiOutput && !loading && Boolean(consoleOutput?.length) && (
                <div>
                  {multiOutputLogs.map((log: IInstanceMultiOutputLog) => (
                    <ul key={log.name} className="tabs-basic console-output-tabs">
                      <li
                        className={`console-output-tab ${log?.name === selectedLog?.name ? 'selected' : ''}`}
                        onClick={() => setSelectedLogName(log.name)}
                      >
                        {log.name}
                      </li>
                    </ul>
                  ))}
                  {selectedLog && <pre className="body-small">{selectedLog?.output}</pre>}
                </div>
              )}
              {!usesMultiOutput && !loading && Boolean(consoleOutput?.length) && (
                <div>
                  <pre className="body-small">{consoleOutput}</pre>
                </div>
              )}
              {error && (
                <div>
                  <p>An error occurred trying to load console output. Please try again later.</p>
                  <p>Exception:</p>
                  <pre>{error.data.body}</pre>
                </div>
              )}
            </div>
          </div>
          <div ref={logContainerEnd} />
        </div>
      </ModalBody>
      <ModalFooter
        primaryActions={
          <>
            {consoleOutput && (
              <button className="btn btn-link" onClick={refreshLogs} disabled={refreshing}>
                Refresh
              </button>
            )}
            {consoleOutput && (
              <button
                className={`btn btn-link ${autoRefresh ? 'active' : ''}`}
                onClick={() => setAutoRefresh((prev) => !prev)}
                title={`Auto-refresh every ${refreshInterval / 1000}s`}
              >
                {autoRefresh ? 'Auto-Refresh: On' : 'Auto-Refresh: Off'}
              </button>
            )}
            {consoleOutput && (
              <button className="btn btn-link" onClick={jumpToEnd}>
                Scroll to End
              </button>
            )}
            <button className="btn btn-primary" onClick={dismissModal}>
              Close
            </button>
          </>
        }
      />
    </>
  );
};
