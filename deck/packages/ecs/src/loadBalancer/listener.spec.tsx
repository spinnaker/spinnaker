// Copyright 2026 spinnaker.io
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

import { render, screen } from '@testing-library/react';
import React from 'react';

import { EcsListener } from './listener';

describe('EcsListener', () => {
  it('keeps target group names readable with optional weights, including zero', () => {
    const targetGroups = [
      { targetGroupArn: 'arn:aws:elasticloadbalancing:region:account:targetgroup/blue/123', weight: 0 },
      { targetGroupArn: 'arn:aws:elasticloadbalancing:region:account:targetgroup/green/456' },
    ];
    const defaultActions = [{ type: 'forward' as const, forwardConfig: { targetGroups } }];
    const { container } = render(<EcsListener listener={{ port: 80, protocol: 'HTTP', defaultActions }} />);
    expect(container.textContent).toContain('blue (weight 0), green');
    expect(container.textContent).not.toContain('undefined');
  });

  it('shows non-default rules and keeps the default action separate', () => {
    const { container } = render(
      <EcsListener
        listener={{
          port: 80,
          protocol: 'HTTP',
          defaultActions: [{ type: 'forward', targetGroupName: 'default-target' }],
          rules: [
            { priority: 'default', isDefault: true, actions: [{ type: 'forward', targetGroupName: 'default-target' }] },
            {
              priority: '10',
              conditions: [{ field: 'path-pattern', values: ['/api/*'] }],
              actions: [{ type: 'forward', targetGroupName: 'api-target' }],
            },
            { priority: '2', actions: [{ type: 'redirect' }] },
          ],
        }}
      />,
    );
    expect(screen.getAllByText(/^priority /).map((node) => node.textContent)).toEqual(['priority 2', 'priority 10']);
    expect(container.textContent).toContain('/api/*');
    expect(container.textContent).toContain('api-target');
    expect(container.textContent.match(/default-target/g)).toHaveLength(1);
  });

  it('renders listeners without rules', () => {
    const { container } = render(
      <EcsListener listener={{ port: 80, protocol: 'HTTP', defaultActions: [{ type: 'redirect' }] }} />,
    );
    expect(container.textContent).toContain('redirect');
  });

  it('shows host and header conditions alongside authentication and response actions', () => {
    const { container } = render(
      <EcsListener
        listener={{
          port: 443,
          protocol: 'HTTPS',
          defaultActions: [{ type: 'authenticate-cognito', authenticateCognitoConfig: { userPoolDomain: 'login' } }],
          rules: [
            {
              priority: '1',
              conditions: [
                { field: 'host-header', hostHeaderConfig: { values: ['api.example.org'] } },
                { field: 'http-header', httpHeaderConfig: { httpHeaderName: 'X-Version', values: ['v2'] } },
                { field: 'query-string', queryStringConfig: { values: [{ key: 'tier', value: 'public' }] } },
              ],
              actions: [{ type: 'fixed-response', fixedResponseConfig: { statusCode: '503' } }],
            },
          ],
        }}
      />,
    );
    expect(container.textContent).toContain('authenticate-cognito: login');
    expect(container.textContent).toContain('api.example.org');
    expect(container.textContent).toContain('X-Version, v2');
    expect(container.textContent).toContain('tier=public');
    expect(container.textContent).toContain('fixed-response: 503');
  });
});
