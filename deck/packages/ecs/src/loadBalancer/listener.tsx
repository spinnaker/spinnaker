import React from 'react';

import type { IEcsListener, IListenerAction, IListenerRuleCondition } from '../domain/IEcsLoadBalancer';

export interface IEcsListenerProps {
  listener: IEcsListener;
}

function actionDetails(action: IListenerAction): string {
  if (action.targetGroupName || action.targetGroupArn) {
    return action.targetGroupName || action.targetGroupArn;
  }
  if (action.forwardConfig?.targetGroups?.length) {
    return action.forwardConfig.targetGroups
      .map(({ targetGroupArn, weight }) => {
        const name = targetGroupArn.split('/')[1] || targetGroupArn;
        return weight == null ? name : `${name} (weight ${weight})`;
      })
      .join(', ');
  }
  if (action.redirectConfig) {
    const { protocol, host, port, path, query, statusCode } = action.redirectConfig;
    return [statusCode, protocol, host, port, path, query].filter(Boolean).join(' ');
  }
  if (action.fixedResponseConfig) {
    const { statusCode, contentType, messageBody } = action.fixedResponseConfig;
    return [statusCode, contentType, messageBody].filter(Boolean).join(' ');
  }
  return (
    action.authenticateOidcConfig?.clientId ||
    action.authenticateCognitoConfig?.userPoolDomain ||
    action.authenticateCognitoActionConfig?.userPoolDomain ||
    ''
  );
}

function renderActions(actions: IListenerAction[] = []): React.ReactElement {
  return (
    <ul style={{ margin: 0 }}>
      {actions.map((action, i) => (
        <li key={i}>
          {action.type === 'forward' ? (
            <>
              &rarr;<i className="fa fa-fw fa-crosshairs icon" aria-hidden="true"></i>
              {actionDetails(action)}
            </>
          ) : (
            <>
              {action.type}: {actionDetails(action)}
            </>
          )}
        </li>
      ))}
    </ul>
  );
}

function conditionDetails(condition: IListenerRuleCondition): string {
  if (condition.queryStringConfig?.values?.length) {
    return condition.queryStringConfig.values.map(({ key, value }) => (key ? `${key}=${value}` : value)).join(', ');
  }
  const config =
    condition.hostHeaderConfig ||
    condition.httpHeaderConfig ||
    condition.httpRequestMethodConfig ||
    condition.pathPatternConfig ||
    condition.sourceIpConfig;
  const values = config?.values?.length ? config.values : condition.values || [];
  return [config?.httpHeaderName, ...values, ...(config?.regexValues || [])].filter(Boolean).join(', ');
}

export class EcsListener extends React.Component<IEcsListenerProps> {
  public render(): React.ReactElement<EcsListener> {
    const { port, protocol, defaultActions, rules = [] } = this.props.listener;
    return (
      <div>
        <h4>
          {protocol}:{port}
        </h4>
        <div style={{ paddingLeft: 10 }}>
          <i>default actions</i>
          {renderActions(defaultActions)}
          {rules
            .filter((rule) => !rule.isDefault && rule.priority !== 'default')
            .sort((a, b) => Number(a.priority) - Number(b.priority))
            .map((rule, i) => (
              <div key={i} style={{ marginTop: 12 }}>
                <i>priority {rule.priority}</i>
                <ul style={{ margin: '0 0 4px' }}>
                  {(rule.conditions || []).map((condition, j) => (
                    <li key={j}>
                      {condition.field}: {conditionDetails(condition)}
                    </li>
                  ))}
                </ul>
                {renderActions(rule.actions)}
              </div>
            ))}
        </div>
      </div>
    );
  }
}
