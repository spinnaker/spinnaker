// Copyright 2026 DoorDash, Inc.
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

import { fireEvent, render, screen } from '@testing-library/react';
import React from 'react';

import { ApiTokenService, type IApiToken } from './ApiTokenService';
import type { ICreateApiTokenModalProps } from './CreateApiTokenModal';
import { CreateApiTokenModal, NO_SCOPE_LIMIT } from './CreateApiTokenModal';

// Upstream Deck no longer depends on enzyme. Stand in for react-select v1 so the
// modal's scope rules can be driven from the options it passes in.
interface IMockScopeOption {
  value: string;
  name: string;
  label: string;
}

vi.mock('react-select', async () => {
  const React = await import('react');
  return {
    default: ({
      options,
      value,
      onChange,
      disabled,
      inputProps,
    }: {
      options: IMockScopeOption[];
      value?: IMockScopeOption[];
      onChange: (options: IMockScopeOption[]) => void;
      disabled?: boolean;
      inputProps?: { id?: string };
    }) => {
      const selected = value ?? [];
      return React.createElement(
        'div',
        null,
        React.createElement('input', {
          id: inputProps?.id,
          readOnly: true,
          disabled,
          value: selected.map((option) => option.value).join(','),
        }),
        selected.map((option) =>
          React.createElement('span', { key: option.value, className: 'Select-value-label' }, option.name),
        ),
        options.map((option) =>
          React.createElement(
            'button',
            {
              type: 'button',
              key: option.value,
              'data-option': option.value,
              disabled,
              onClick: () => onChange([...selected, option]),
            },
            option.label,
          ),
        ),
        React.createElement('button', { type: 'button', onClick: () => onChange([]) }, 'clear-scopes'),
      );
    },
  };
});

describe('<CreateApiTokenModal/>', () => {
  const scopes = [
    { name: 'app-reader', description: 'Read applications' },
    { name: 'canary-runner', description: '' },
  ];

  const mountModal = (props: Partial<ICreateApiTokenModalProps> = {}) => {
    render(
      <CreateApiTokenModal
        context="user"
        maxLifetimeDays={90}
        scopes={scopes}
        onClose={() => {}}
        onCreated={() => {}}
        {...props}
      />,
    );
    fireEvent.change(screen.getByLabelText('Name'), { target: { value: 'my-token' } });
  };

  afterEach(() => {
    vi.restoreAllMocks();
  });

  const offered = () =>
    screen
      .getAllByRole('button')
      .map((button) => button.getAttribute('data-option'))
      .filter(Boolean);
  const selected = () =>
    screen.queryAllByText(/./, { selector: '.Select-value-label' }).map((node) => node.textContent);
  const pick = (value: string) => {
    const button = document.querySelector(`button[data-option="${value}"]`);
    if (!button) {
      throw new Error(`No scope option ${value}`);
    }
    fireEvent.click(button);
  };
  const clearScopes = () => fireEvent.click(screen.getByRole('button', { name: 'clear-scopes' }));
  const submitButton = () => screen.getByRole('button', { name: 'Create Token' });
  const submit = () => {
    const createSpy = vi
      .spyOn(ApiTokenService, 'createToken')
      .mockReturnValue(new Promise<IApiToken & { token: string }>(() => {}));
    const form = submitButton().closest('form');
    if (!form) {
      throw new Error('Create token form was not rendered');
    }
    fireEvent.submit(form);
    return createSpy.mock.calls[0][0];
  };

  it('defaults to matching user permissions and sends no scopes', () => {
    mountModal();

    expect(selected()).toEqual([expect.stringMatching(/Match my permissions/)]);
    expect(submitButton()).toBeEnabled();
    expect('scopes' in submit()).toBe(false);
  });

  it('still works when no scopes are configured', () => {
    mountModal({ scopes: undefined });

    expect(offered()).toEqual([NO_SCOPE_LIMIT]);
    expect(submitButton()).toBeEnabled();
  });

  it('labels the scope input and lists descriptions in the menu but not on selected scopes', () => {
    mountModal();

    expect(screen.getByLabelText('Scope')).toBeTruthy();
    expect(offered()).toEqual([NO_SCOPE_LIMIT, 'app-reader', 'canary-runner']);
    expect(screen.getByRole('button', { name: 'app-reader — Read applications' })).toBeTruthy();

    pick('app-reader');
    expect(screen.getByText('app-reader', { selector: '.Select-value-label' }).textContent).toBe('app-reader');
  });

  it('sends every selected scope', () => {
    mountModal();

    pick('app-reader');
    pick('canary-runner');

    expect(selected()).toEqual(['app-reader', 'canary-runner']);
    expect(submit().scopes).toEqual(['app-reader', 'canary-runner']);
  });

  it('replaces scopes when matching user permissions is picked, and the reverse', () => {
    mountModal();

    pick('canary-runner');
    expect(selected()).toEqual(['canary-runner']);

    pick(NO_SCOPE_LIMIT);
    expect(selected()).toEqual([expect.stringMatching(/Match my permissions/)]);
  });

  it('requires a choice after clearing, and never treats empty as unlimited', () => {
    mountModal();

    clearScopes();

    expect(selected()).toEqual([]);
    expect(submitButton()).toBeDisabled();
    expect(submit().scopes).toEqual([]);
  });

  it('preselects the only permitted scope', () => {
    mountModal({ permittedScopes: ['app-reader'] });

    expect(offered()).toEqual(['app-reader']);
    expect(submitButton()).toBeEnabled();
    expect(submit().scopes).toEqual(['app-reader']);
  });

  it('requires a choice when several scopes are permitted', () => {
    mountModal({ permittedScopes: ['app-reader', 'canary-runner'] });

    expect(offered()).toEqual(['app-reader', 'canary-runner']);
    expect(selected()).toEqual([]);
    expect(submitButton()).toBeDisabled();

    pick('canary-runner');
    expect(submitButton()).toBeEnabled();
  });

  it('blocks submit when no permitted scope is available', () => {
    mountModal({ permittedScopes: ['app-reader'], scopes: undefined });

    expect(screen.getByLabelText('Scope')).toBeDisabled();
    expect(offered()).toEqual([]);
    expect(submitButton()).toBeDisabled();
  });

  it('applies the limits of the selected service account', () => {
    mountModal({
      context: 'serviceAccount',
      serviceAccounts: [{ name: 'svc-open' }, { name: 'svc-ci', apiTokenAllowedScopes: ['app-reader'] }],
    });
    const selectAccount = (value: string) =>
      fireEvent.change(screen.getByLabelText('Service Account'), { target: { value } });

    expect(offered()).toEqual([]);
    expect(submitButton()).toBeDisabled();

    selectAccount('svc-open');
    expect(offered()).toEqual([NO_SCOPE_LIMIT, 'app-reader', 'canary-runner']);
    pick('app-reader');
    pick('canary-runner');

    selectAccount('svc-ci');
    expect(offered()).toEqual(['app-reader']);
    expect(selected()).toEqual(['app-reader']);

    const request = submit();
    expect(request.principalId).toBe('svc-ci');
    expect(request.scopes).toEqual(['app-reader']);
  });
});
