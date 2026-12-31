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

import { Instance } from './Instance';
import type { IInstance } from '../domain';

describe('<Instance />', () => {
  it('identifies a draining instance in its label and styling', () => {
    const instance = { id: 'task-1', healthState: 'Draining' } as IInstance;
    render(<Instance instance={instance} active={false} highlight={null} onInstanceClicked={() => {}} />);

    expect(screen.getByTitle('task-1 (Draining)')).toHaveClass('health-status-Draining');
  });
});
