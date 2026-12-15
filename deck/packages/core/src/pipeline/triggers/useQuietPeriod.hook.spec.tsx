import { render } from '@testing-library/react';
import React from 'react';

import { mockHttpClient } from '../../api/mock/mockHttpSupport';
import { SETTINGS } from '../../config/settings';
import { useQuietPeriod } from './useQuietPeriod.hook';

const StatusProbe = () => <span className="status">{useQuietPeriod().currentStatus}</span>;

const nextTick = () => new Promise((resolve) => setTimeout(resolve, 0));

describe('useQuietPeriod', () => {
  let originalFeature: typeof SETTINGS.feature;

  beforeEach(() => {
    originalFeature = SETTINGS.feature;
    SETTINGS.feature = { ...SETTINGS.feature };
  });

  afterEach(() => {
    SETTINGS.feature = originalFeature;
  });

  it('does not request /capabilities/quietPeriod and reports NO_QUIET_PERIOD when the feature is disabled', async () => {
    SETTINGS.feature.quietPeriod = false;
    const http = mockHttpClient();

    const { container, unmount } = render(<StatusProbe />);
    await nextTick();

    expect(container.querySelector('.status').textContent).toBe('NO_QUIET_PERIOD');
    http.verifyNoOutstandingRequests();
    http.verifyNoUnexpectedRequests();
    unmount();
  });

  it('requests /capabilities/quietPeriod when the feature is enabled', async () => {
    SETTINGS.feature.quietPeriod = true;
    const http = mockHttpClient();
    http.expectGET('/capabilities/quietPeriod').respond(200, { enabled: false });

    const { container, unmount } = render(<StatusProbe />);
    await http.flush();
    await nextTick();

    expect(container.querySelector('.status').textContent).toBe('NO_QUIET_PERIOD');
    http.verifyNoOutstandingExpectation();
    unmount();
  });
});
