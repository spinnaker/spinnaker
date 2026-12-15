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

import { fireEvent, render, screen, waitFor } from '@testing-library/react';
import React from 'react';

import { ActionsDropdown, ActionsDropdownItem } from './ActionsDropdown';
import { ManagedMenuItem } from '../managed/externals/ManagedMenuItem';

describe('ActionsDropdown', () => {
  it('opens without Bootstrap JavaScript and closes after an item is chosen', () => {
    const onClick = vi.fn();
    const { container } = render(
      <ActionsDropdown id="test-actions" title="Actions">
        <ActionsDropdownItem onClick={onClick}>Do it</ActionsDropdownItem>
      </ActionsDropdown>,
    );
    const toggle = screen.getByRole('button', { name: /Actions/ });
    const dropdown = container.querySelector('#test-actions').parentElement;

    expect((window as any).jQuery).toBeUndefined();
    expect(dropdown).not.toHaveClass('open');

    fireEvent.click(toggle);
    expect(dropdown).toHaveClass('open');
    expect(toggle).toHaveAttribute('aria-expanded', 'true');

    fireEvent.click(screen.getByText('Do it'));
    expect(onClick).toHaveBeenCalledTimes(1);
    expect(dropdown).not.toHaveClass('open');
  });

  it('closes after a managed item is chosen', async () => {
    const onClick = vi.fn();
    const { container } = render(
      <ActionsDropdown id="test-actions" title="Actions">
        <ManagedMenuItem resource={{ isManaged: false } as any} application={{} as any} onClick={onClick}>
          Edit
        </ManagedMenuItem>
      </ActionsDropdown>,
    );
    const dropdown = container.querySelector('#test-actions').parentElement;

    fireEvent.click(screen.getByRole('button', { name: /Actions/ }));
    fireEvent.click(screen.getByText('Edit'));

    expect(dropdown).not.toHaveClass('open');
    await waitFor(() => expect(onClick).toHaveBeenCalledTimes(1));
  });

  it('moves focus between items with the arrow keys', () => {
    render(
      <ActionsDropdown id="test-actions" title="Actions">
        <ActionsDropdownItem>First</ActionsDropdownItem>
        <ActionsDropdownItem>Second</ActionsDropdownItem>
      </ActionsDropdown>,
    );
    fireEvent.click(screen.getByRole('button', { name: /Actions/ }));
    const first = screen.getByRole('menuitem', { name: 'First' });
    first.focus();

    fireEvent.keyDown(first, { key: 'ArrowDown', keyCode: 40 });

    expect(screen.getByRole('menuitem', { name: 'Second' })).toHaveFocus();
  });

  it('does not run disabled items', () => {
    const onClick = vi.fn();
    render(
      <ActionsDropdown id="test-actions" title="Actions">
        <ActionsDropdownItem disabled={true} onClick={onClick} title="Not allowed">
          Blocked
        </ActionsDropdownItem>
      </ActionsDropdown>,
    );

    fireEvent.click(screen.getByRole('button', { name: /Actions/ }));
    fireEvent.click(screen.getByText('Blocked'));

    expect(onClick).not.toHaveBeenCalled();
    expect(screen.getByText('Blocked').closest('li')).toHaveClass('disabled');
  });
});
