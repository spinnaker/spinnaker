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

import type { ReactWrapper } from 'enzyme';
import { mount } from 'enzyme';
import React from 'react';
import Select from 'react-select';

import { ApiTokenService } from './ApiTokenService';
import type { ICreateApiTokenModalProps } from './CreateApiTokenModal';
import { CreateApiTokenModal, NO_SCOPE_LIMIT } from './CreateApiTokenModal';

describe('<CreateApiTokenModal/>', () => {
  let component: ReactWrapper;
  const scopes = [
    { name: 'app-reader', description: 'Read applications' },
    { name: 'canary-runner', description: '' },
  ];

  const mountModal = (props: Partial<ICreateApiTokenModalProps> = {}) => {
    component = mount(
      <CreateApiTokenModal
        context="user"
        maxLifetimeDays={90}
        scopes={scopes}
        onClose={() => {}}
        onCreated={() => {}}
        {...props}
      />,
    );
    component.find('input#token-name').simulate('change', { target: { value: 'my-token' } });
  };

  afterEach(() => component.unmount());

  const scopeProps = (): any => component.find(Select).props();
  const offered = () => scopeProps().options.map((o: any) => o.value);
  const selected = () => scopeProps().value.map((o: any) => o.value);
  /** Adds an option after the current selection, as react-select does. */
  const pick = (value: string) => {
    const { onChange, options, value: current } = scopeProps();
    onChange([...current, options.find((o: any) => o.value === value)]);
    component.update();
  };
  const clearScopes = () => {
    scopeProps().onChange([]);
    component.update();
  };
  const submitDisabled = () => component.find('button[type="submit"]').prop('disabled');
  const submit = () => {
    const createSpy = spyOn(ApiTokenService, 'createToken').and.returnValue(new Promise(() => {}));
    component.find('form').simulate('submit');
    return createSpy.calls.mostRecent().args[0];
  };

  it('defaults to matching user permissions and sends no scopes', () => {
    mountModal();

    expect(selected()).toEqual([NO_SCOPE_LIMIT]);
    expect(submitDisabled()).toBe(false);
    expect('scopes' in submit()).toBe(false);
  });

  it('still works when no scopes are configured', () => {
    mountModal({ scopes: undefined });

    expect(offered()).toEqual([NO_SCOPE_LIMIT]);
    expect(submitDisabled()).toBe(false);
  });

  it('labels the scope input and lists descriptions in the menu but not on selected scopes', () => {
    mountModal();

    expect(component.find('input#token-scope').length).toBe(1);
    expect(offered()).toEqual([NO_SCOPE_LIMIT, 'app-reader', 'canary-runner']);
    expect(scopeProps().options.map((o: any) => o.label)).toContain('app-reader — Read applications');

    pick('app-reader');
    expect(component.find('.Select-value-label').text().trim()).toBe('app-reader');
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
    expect(selected()).toEqual([NO_SCOPE_LIMIT]);
  });

  it('requires a choice after clearing, and never treats empty as unlimited', () => {
    mountModal();

    clearScopes();

    expect(selected()).toEqual([]);
    expect(submitDisabled()).toBe(true);
    expect(submit().scopes).toEqual([]);
  });

  it('preselects the only permitted scope', () => {
    mountModal({ permittedScopes: ['app-reader'] });

    expect(offered()).toEqual(['app-reader']);
    expect(submitDisabled()).toBe(false);
    expect(submit().scopes).toEqual(['app-reader']);
  });

  it('requires a choice when several scopes are permitted', () => {
    mountModal({ permittedScopes: ['app-reader', 'canary-runner'] });

    expect(offered()).toEqual(['app-reader', 'canary-runner']);
    expect(selected()).toEqual([]);
    expect(submitDisabled()).toBe(true);

    pick('canary-runner');
    expect(submitDisabled()).toBe(false);
  });

  it('blocks submit when no permitted scope is available', () => {
    mountModal({ permittedScopes: ['app-reader'], scopes: undefined });

    expect(scopeProps().disabled).toBe(true);
    expect(submitDisabled()).toBe(true);
  });

  it('applies the limits of the selected service account', () => {
    mountModal({
      context: 'serviceAccount',
      serviceAccounts: [{ name: 'svc-open' }, { name: 'svc-ci', apiTokenAllowedScopes: ['app-reader'] }],
    });
    const selectAccount = (value: string) =>
      component.find('select#token-sa').simulate('change', { target: { value } });

    expect(scopeProps().disabled).toBe(true);
    expect(submitDisabled()).toBe(true);

    selectAccount('svc-open');
    expect(scopeProps().disabled).toBe(false);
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
