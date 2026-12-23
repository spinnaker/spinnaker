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

import { ApiTokenService } from './ApiTokenService';
import type { ICreateApiTokenModalProps } from './CreateApiTokenModal';
import { CreateApiTokenModal, parseAllowedPipelines } from './CreateApiTokenModal';

const scopeSelect = (component: ReactWrapper) => component.find('select#token-scope');
const selectScope = (component: ReactWrapper, value: string) =>
  scopeSelect(component).simulate('change', { target: { value } });
const scopeValues = (component: ReactWrapper) =>
  scopeSelect(component)
    .find('option')
    .map((o) => o.prop('value'));

describe('parseAllowedPipelines', () => {
  it('trims, drops blank lines, and de-duplicates', () => {
    expect(parseAllowedPipelines(' sandboxBundleDeploy \n\n  \nsandboxBundleDeploy\nOther Pipeline')).toEqual([
      'sandboxBundleDeploy',
      'Other Pipeline',
    ]);
  });

  it('returns an empty list for blank input', () => {
    expect(parseAllowedPipelines('  \n ')).toEqual([]);
  });
});

describe('<CreateApiTokenModal/>', () => {
  let component: ReactWrapper;

  beforeEach(() => {
    component = mount(
      <CreateApiTokenModal context="user" maxLifetimeDays={90} onClose={() => {}} onCreated={() => {}} />,
    );
    component.find('input#token-name').simulate('change', { target: { value: 'sandbox-token' } });
  });

  afterEach(() => component.unmount());

  const submitButton = () => component.find('button[type="submit"]');

  it('defaults to matching user permissions and omits allowedPipelines', () => {
    const createSpy = spyOn(ApiTokenService, 'createToken').and.returnValue(new Promise(() => {}));

    component.find('form').simulate('submit');

    expect(createSpy).toHaveBeenCalledTimes(1);
    expect(createSpy.calls.mostRecent().args[0].allowedPipelines).toBeUndefined();
  });

  it('disables submit when restricted with no pipelines', () => {
    selectScope(component, 'pipelines');

    expect(submitButton().prop('disabled')).toBe(true);
  });

  it('disables submit when a pipeline name contains a slash', () => {
    selectScope(component, 'pipelines');
    component
      .find('textarea#token-allowed-pipelines')
      .simulate('change', { target: { value: 'app/sandboxBundleDeploy' } });

    expect(submitButton().prop('disabled')).toBe(true);
  });

  it('sends the parsed pipeline list when restricted', () => {
    const createSpy = spyOn(ApiTokenService, 'createToken').and.returnValue(new Promise(() => {}));

    selectScope(component, 'pipelines');
    component
      .find('textarea#token-allowed-pipelines')
      .simulate('change', { target: { value: 'sandboxBundleDeploy\n sandboxBundleDeploy \n' } });
    expect(submitButton().prop('disabled')).toBe(false);

    component.find('form').simulate('submit');

    expect(createSpy).toHaveBeenCalledTimes(1);
    expect(createSpy.calls.mostRecent().args[0].allowedPipelines).toEqual(['sandboxBundleDeploy']);
  });
});

describe('<CreateApiTokenModal/> with scopes', () => {
  let component: ReactWrapper;
  const scopes = [
    { name: 'app-reader', description: 'Read applications' },
    { name: 'canary-runner', description: '' },
  ];

  beforeEach(() => {
    component = mount(
      <CreateApiTokenModal
        context="user"
        maxLifetimeDays={90}
        scopes={scopes}
        onClose={() => {}}
        onCreated={() => {}}
      />,
    );
    component.find('input#token-name').simulate('change', { target: { value: 'reader' } });
  });

  afterEach(() => component.unmount());

  it('lists each configured scope with its description', () => {
    expect(scopeValues(component)).toEqual(['unrestricted', 'pipelines', 'scope:app-reader', 'scope:canary-runner']);
    expect(scopeSelect(component).text()).toContain('app-reader — Read applications');
  });

  it('sends the selected scope and no allowedPipelines', () => {
    const createSpy = spyOn(ApiTokenService, 'createToken').and.returnValue(new Promise(() => {}));

    selectScope(component, 'scope:app-reader');
    expect(component.find('button[type="submit"]').prop('disabled')).toBe(false);
    component.find('form').simulate('submit');

    const request = createSpy.calls.mostRecent().args[0];
    expect(request.scope).toBe('app-reader');
    expect(request.allowedPipelines).toBeUndefined();
  });

  it('drops the scope when switching to pipeline restriction', () => {
    const createSpy = spyOn(ApiTokenService, 'createToken').and.returnValue(new Promise(() => {}));

    selectScope(component, 'scope:app-reader');
    selectScope(component, 'pipelines');
    component.find('textarea#token-allowed-pipelines').simulate('change', { target: { value: 'deployToStaging' } });
    component.find('form').simulate('submit');

    const request = createSpy.calls.mostRecent().args[0];
    expect(request.scope).toBeUndefined();
    expect(request.allowedPipelines).toEqual(['deployToStaging']);
  });

  it('sends no scope when matching user permissions', () => {
    const createSpy = spyOn(ApiTokenService, 'createToken').and.returnValue(new Promise(() => {}));

    component.find('form').simulate('submit');

    expect(createSpy.calls.mostRecent().args[0].scope).toBeUndefined();
  });
});

describe('<CreateApiTokenModal/> with permittedPipelines', () => {
  let component: ReactWrapper;

  beforeEach(() => {
    component = mount(
      <CreateApiTokenModal
        context="user"
        maxLifetimeDays={90}
        permittedPipelines={['sandboxBundleDeploy', 'SandboxBundleCleanup']}
        scopes={[{ name: 'app-reader', description: 'Read applications' }]}
        onClose={() => {}}
        onCreated={() => {}}
      />,
    );
    component.find('input#token-name').simulate('change', { target: { value: 'sandbox-token' } });
  });

  afterEach(() => component.unmount());

  const submitButton = () => component.find('button[type="submit"]');
  const checkbox = (pipeline: string) => component.find(`input[name="permitted-pipeline"][value="${pipeline}"]`);

  it('offers only pipelines, without unrestricted, scopes or free-text input', () => {
    expect(scopeValues(component)).toEqual(['pipelines']);
    expect(component.find('textarea#token-allowed-pipelines').length).toBe(0);
    expect(component.find('input[name="permitted-pipeline"]').length).toBe(2);
  });

  it('disables submit until a pipeline is selected', () => {
    expect(submitButton().prop('disabled')).toBe(true);

    checkbox('SandboxBundleCleanup').simulate('change');

    expect(submitButton().prop('disabled')).toBe(false);
  });

  it('sends only the checked pipelines, in permitted order', () => {
    const createSpy = spyOn(ApiTokenService, 'createToken').and.returnValue(new Promise(() => {}));

    checkbox('SandboxBundleCleanup').simulate('change');
    checkbox('sandboxBundleDeploy').simulate('change');
    component.find('form').simulate('submit');

    expect(createSpy.calls.mostRecent().args[0].allowedPipelines).toEqual([
      'sandboxBundleDeploy',
      'SandboxBundleCleanup',
    ]);
  });
});

describe('<CreateApiTokenModal/> with minting limits', () => {
  let component: ReactWrapper;
  const scopes = [
    { name: 'app-reader', description: 'Read applications' },
    { name: 'canary-runner', description: '' },
  ];

  const mountModal = (props: Partial<ICreateApiTokenModalProps>) => {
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
    component.find('input#token-name').simulate('change', { target: { value: 'limited' } });
  };

  afterEach(() => component.unmount());

  const submitDisabled = () => component.find('button[type="submit"]').prop('disabled');
  const submit = () => {
    const createSpy = spyOn(ApiTokenService, 'createToken').and.returnValue(new Promise(() => {}));
    component.find('form').simulate('submit');
    return createSpy.calls.mostRecent().args[0];
  };

  it('preselects the only permitted scope', () => {
    mountModal({ permittedPipelines: [], permittedScopes: ['app-reader'] });

    expect(scopeValues(component)).toEqual(['scope:app-reader']);
    expect(submitDisabled()).toBe(false);
    expect(submit().scope).toBe('app-reader');
  });

  it('requires a choice when several are permitted', () => {
    mountModal({ permittedPipelines: ['deployToStaging'], permittedScopes: ['app-reader'] });

    expect(scopeValues(component)).toEqual(['', 'pipelines', 'scope:app-reader']);
    expect(submitDisabled()).toBe(true);
    selectScope(component, 'scope:app-reader');
    expect(submitDisabled()).toBe(false);

    const request = submit();
    expect(request.scope).toBe('app-reader');
    expect(request.allowedPipelines).toBeUndefined();
  });

  it('blocks submit when no permitted scope is available', () => {
    mountModal({ permittedPipelines: [], permittedScopes: ['app-reader'], scopes: undefined });

    expect(submitDisabled()).toBe(true);
  });

  it('applies the limits of the selected service account', () => {
    mountModal({
      context: 'serviceAccount',
      serviceAccounts: [
        { name: 'svc-open' },
        { name: 'svc-ci', apiTokenAllowedPipelines: [], apiTokenAllowedScopes: ['app-reader'] },
      ],
    });
    const selectAccount = (value: string) =>
      component.find('select#token-sa').simulate('change', { target: { value } });

    expect(scopeSelect(component).prop('disabled')).toBe(true);
    expect(scopeValues(component)).toEqual(['']);
    expect(submitDisabled()).toBe(true);

    selectAccount('svc-open');
    expect(scopeSelect(component).prop('disabled')).toBe(false);
    expect(scopeValues(component)).toEqual(['unrestricted', 'pipelines', 'scope:app-reader', 'scope:canary-runner']);

    selectAccount('svc-ci');
    expect(scopeValues(component)).toEqual(['scope:app-reader']);

    const request = submit();
    expect(request.principalId).toBe('svc-ci');
    expect(request.scope).toBe('app-reader');
  });
});
