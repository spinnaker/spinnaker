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
import { CreateApiTokenModal, parseAllowedPipelines } from './CreateApiTokenModal';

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
  const restrictRadio = () => component.find('input[name="access-mode"]').at(1);

  it('defaults to full access and omits allowedPipelines', () => {
    const createSpy = spyOn(ApiTokenService, 'createToken').and.returnValue(new Promise(() => {}));

    component.find('form').simulate('submit');

    expect(createSpy).toHaveBeenCalledTimes(1);
    expect(createSpy.calls.mostRecent().args[0].allowedPipelines).toBeUndefined();
  });

  it('disables submit when restricted with no pipelines', () => {
    restrictRadio().simulate('change');

    expect(submitButton().prop('disabled')).toBe(true);
  });

  it('disables submit when a pipeline name contains a slash', () => {
    restrictRadio().simulate('change');
    component
      .find('textarea#token-allowed-pipelines')
      .simulate('change', { target: { value: 'app/sandboxBundleDeploy' } });

    expect(submitButton().prop('disabled')).toBe(true);
  });

  it('sends the parsed pipeline list when restricted', () => {
    const createSpy = spyOn(ApiTokenService, 'createToken').and.returnValue(new Promise(() => {}));

    restrictRadio().simulate('change');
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

  const scopeRadio = (name: string) => component.find(`input[name="access-mode"][value="scope:${name}"]`);

  it('lists each configured scope with its description', () => {
    expect(scopeRadio('app-reader').length).toBe(1);
    expect(scopeRadio('canary-runner').length).toBe(1);
    expect(component.text()).toContain('Read applications');
  });

  it('sends the selected scope and no allowedPipelines', () => {
    const createSpy = spyOn(ApiTokenService, 'createToken').and.returnValue(new Promise(() => {}));

    scopeRadio('app-reader').simulate('change');
    expect(component.find('button[type="submit"]').prop('disabled')).toBe(false);
    component.find('form').simulate('submit');

    const request = createSpy.calls.mostRecent().args[0];
    expect(request.scope).toBe('app-reader');
    expect(request.allowedPipelines).toBeUndefined();
  });

  it('drops the scope when switching to pipeline restriction', () => {
    const createSpy = spyOn(ApiTokenService, 'createToken').and.returnValue(new Promise(() => {}));

    scopeRadio('app-reader').simulate('change');
    component.find('input[name="access-mode"]').at(1).simulate('change');
    component.find('textarea#token-allowed-pipelines').simulate('change', { target: { value: 'deployToStaging' } });
    component.find('form').simulate('submit');

    const request = createSpy.calls.mostRecent().args[0];
    expect(request.scope).toBeUndefined();
    expect(request.allowedPipelines).toEqual(['deployToStaging']);
  });

  it('sends no scope for full access', () => {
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

  it('hides the full-access option, scopes and free-text input', () => {
    expect(component.find('input[name="access-mode"]').length).toBe(0);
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
