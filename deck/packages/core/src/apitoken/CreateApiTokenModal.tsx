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

import React, { useEffect, useState } from 'react';
import type { Option } from 'react-select';
import Select from 'react-select';

import type { IApiToken, IApiTokenScope, IApiTokenServiceAccount, ICreateApiTokenRequest } from './ApiTokenService';
import { ApiTokenService } from './ApiTokenService';
import { Modal } from '../presentation/modal';

export type TokenContext = 'user' | 'serviceAccount';

/** Option for a token without scopes. Gate doesn't allow ':' in scope names, so this can't clash with one. */
export const NO_SCOPE_LIMIT = ':no-scope-limit';

interface IScopeOption extends Option<string> {
  value: string;
  /** Shown on its own once selected; the menu also shows the description. */
  name: string;
}

const MAX_TOKEN_NAME_LENGTH = 64;

export interface ICreateApiTokenModalProps {
  context: TokenContext;
  /**
   * Max lifetime in days for this token type (from GET /auth/user). Caps the date picker.
   * Always pass the server value — never hard-code a fallback.
   */
  maxLifetimeDays: number;
  /** Pre-loaded service accounts; avoids a redundant fetch from the modal. */
  serviceAccounts?: IApiTokenServiceAccount[];
  /** Names already owned by the current principal — for client-side duplicate detection. */
  existingTokenNames?: Set<string>;
  /**
   * Limit on personal tokens (server minting policy). When set, the token must use one or more of these
   * scopes. The limit on service account tokens comes from the selected account.
   */
  permittedScopes?: string[];
  /** Scopes configured in Gate. */
  scopes?: IApiTokenScope[];
  onClose: () => void;
  onCreated: (token: IApiToken & { token: string }) => void;
}

export function CreateApiTokenModal({
  context,
  maxLifetimeDays,
  serviceAccounts: serviceAccountsProp,
  existingTokenNames,
  permittedScopes: permittedScopesProp,
  scopes,
  onClose,
  onCreated,
}: ICreateApiTokenModalProps) {
  const [name, setName] = useState('');
  const [useForever, setUseForever] = useState(true);
  const [customExpiry, setCustomExpiry] = useState('');
  const [selectedSA, setSelectedSA] = useState('');
  const [selectedValues, setSelectedValues] = useState<string[]>([NO_SCOPE_LIMIT]);
  const [serviceAccounts, setServiceAccounts] = useState<IApiTokenServiceAccount[]>(serviceAccountsProp ?? []);
  const [creating, setCreating] = useState(false);
  const [error, setError] = useState<string | null>(null);

  const todayStr = new Date().toISOString().slice(0, 10);
  const maxDate = new Date();
  maxDate.setDate(maxDate.getDate() + maxLifetimeDays);
  const maxDateStr = maxDate.toISOString().slice(0, 10);

  const account = context === 'serviceAccount' ? serviceAccounts.find((sa) => sa.name === selectedSA) : undefined;
  const scopeLimit = context === 'serviceAccount' ? account?.apiTokenAllowedScopes : permittedScopesProp;

  /** Limits depend on the service account, so nothing can be offered until one is selected. */
  const needsAccount = context === 'serviceAccount' && !account;
  const unlimitedLabel = context === 'serviceAccount' ? 'Match service account permissions' : 'Match my permissions';
  const options: IScopeOption[] = needsAccount
    ? []
    : [
        ...(scopeLimit ? [] : [{ value: NO_SCOPE_LIMIT, name: unlimitedLabel, label: unlimitedLabel }]),
        ...(scopes ?? [])
          .filter((s) => !scopeLimit || scopeLimit.includes(s.name))
          .map((s) => ({
            value: s.name,
            name: s.name,
            label: s.description ? `${s.name} — ${s.description}` : s.name,
          })),
      ];
  // A limit can rule out what was selected, e.g. after picking a different service account. Fall back
  // only when there is a single option; otherwise the user has to pick.
  const stillOffered = selectedValues.filter((v) => options.some((o) => o.value === v));
  const selected = stillOffered.length === 0 && options.length === 1 ? [options[0].value] : stillOffered;
  const isUnlimited = selected.includes(NO_SCOPE_LIMIT);

  useEffect(() => {
    if (context === 'serviceAccount' && !serviceAccountsProp) {
      ApiTokenService.listApiTokenServiceAccounts()
        .then(setServiceAccounts)
        .catch(() => setError('Failed to load service accounts'));
    }
  }, [context, serviceAccountsProp]);

  /** Matching the principal's permissions and picking scopes are alternatives, so the latest pick wins. */
  const handleScopesChange = (picked: IScopeOption[] | null) => {
    const values = (picked ?? []).map((o) => o.value);
    const latest = values[values.length - 1];
    setSelectedValues(latest === NO_SCOPE_LIMIT ? [NO_SCOPE_LIMIT] : values.filter((v) => v !== NO_SCOPE_LIMIT));
  };

  const handleToggleForever = (forever: boolean) => {
    setUseForever(forever);
    if (forever) {
      setCustomExpiry('');
    }
  };

  const handleSubmit = async (e: React.FormEvent) => {
    e.preventDefault();
    setError(null);
    setCreating(true);

    try {
      const request: ICreateApiTokenRequest = {
        name,
        principalType: context === 'serviceAccount' ? 'SERVICE_ACCOUNT' : 'USER',
      };

      if (context === 'serviceAccount') {
        if (!selectedSA) {
          setError('Please select a service account');
          setCreating(false);
          return;
        }
        request.principalId = selectedSA;
      }

      // Omitting expiresAt: Gate applies the configured max lifetime.
      if (!useForever && customExpiry) {
        request.expiresAt = new Date(customExpiry).toISOString();
      }

      // Omitting scopes means no limit, so only do that when it was explicitly selected.
      if (!isUnlimited) {
        request.scopes = selected;
      }

      const created = await ApiTokenService.createToken(request);
      onCreated(created);
    } catch (e: any) {
      setError(e?.data?.message ?? 'Failed to create token');
      setCreating(false);
    }
  };

  const nameTrimmed = name.trim();
  const nameAlreadyTaken = !!existingTokenNames && nameTrimmed.length > 0 && existingTokenNames.has(nameTrimmed);
  const nameTooLong = nameTrimmed.length > MAX_TOKEN_NAME_LENGTH;
  const isSubmittable =
    nameTrimmed && !nameAlreadyTaken && !nameTooLong && (useForever || !!customExpiry) && selected.length > 0;

  return (
    <Modal show onHide={onClose}>
      <Modal.Header closeButton>
        <Modal.Title>{context === 'serviceAccount' ? 'Create Service Account Token' : 'Create API Token'}</Modal.Title>
      </Modal.Header>
      <form onSubmit={handleSubmit}>
        <Modal.Body>
          {error && (
            <div className="alert alert-danger" role="alert">
              {error}
            </div>
          )}

          <div className={`form-group${nameAlreadyTaken || nameTooLong ? ' has-error' : ''}`}>
            <label htmlFor="token-name">Name</label>
            <input
              id="token-name"
              className="form-control"
              type="text"
              placeholder="e.g. my-ci-pipeline"
              value={name}
              onChange={(e) => setName(e.target.value.slice(0, MAX_TOKEN_NAME_LENGTH))}
              maxLength={MAX_TOKEN_NAME_LENGTH}
              required
              autoFocus
            />
            {nameAlreadyTaken && (
              <span className="help-block">
                You already have a token named &ldquo;{nameTrimmed}&rdquo;. Choose a different name.
              </span>
            )}
            {!nameAlreadyTaken && (
              <span className="help-block text-muted">
                {nameTrimmed.length}/{MAX_TOKEN_NAME_LENGTH} characters
              </span>
            )}
          </div>

          {context === 'serviceAccount' && (
            <div className="form-group">
              <label htmlFor="token-sa">Service Account</label>
              <select
                id="token-sa"
                className="form-control"
                value={selectedSA}
                onChange={(e) => setSelectedSA(e.target.value)}
                required
              >
                <option value="">— select a service account —</option>
                {serviceAccounts.map((sa) => (
                  <option key={sa.name} value={sa.name}>
                    {sa.name}
                  </option>
                ))}
              </select>
            </div>
          )}

          <div className="form-group">
            <label htmlFor="token-scope">Scope</label>
            <Select
              inputProps={{ id: 'token-scope' }}
              multi
              clearable={false}
              options={options}
              value={options.filter((o) => selected.includes(o.value))}
              valueRenderer={(o: IScopeOption) => <>{o.name}</>}
              onChange={handleScopesChange as any}
              disabled={options.length === 0}
              placeholder="Select one or more scopes"
            />
            <span className="help-block text-muted">
              {needsAccount
                ? 'Select a service account to see its scopes.'
                : options.length === 0
                ? 'No permitted scopes are available. Reload the page or contact a Spinnaker administrator.'
                : selected.length === 0
                ? 'Choose what the token can do.'
                : !isUnlimited
                ? 'The token can only make requests that at least one of these scopes allows, and still needs the matching Spinnaker permissions.'
                : context === 'serviceAccount'
                ? "The token has the service account's Spinnaker permissions, with no further limits."
                : 'The token has your Spinnaker permissions, with no further limits.'}
            </span>
          </div>

          <div className="form-group">
            <label>Expiry</label>
            <div>
              <label style={{ fontWeight: 'normal', marginRight: 16 }}>
                <input
                  type="radio"
                  name="expiry-mode"
                  style={{ marginRight: 6 }}
                  checked={useForever}
                  onChange={() => handleToggleForever(true)}
                />
                {context === 'serviceAccount' ? (
                  <>Never expires</>
                ) : (
                  <>
                    Maximum <small className="text-muted">({maxLifetimeDays} days, set by server policy)</small>
                  </>
                )}
              </label>
              <label style={{ fontWeight: 'normal' }}>
                <input
                  type="radio"
                  name="expiry-mode"
                  style={{ marginRight: 6 }}
                  checked={!useForever}
                  onChange={() => handleToggleForever(false)}
                />
                Custom date <small className="text-muted">(up to {maxLifetimeDays} days)</small>
              </label>
            </div>
            {!useForever && (
              <input
                id="token-expiry"
                className="form-control"
                style={{ marginTop: 8 }}
                type="date"
                min={todayStr}
                max={maxDateStr}
                value={customExpiry}
                onChange={(e) => setCustomExpiry(e.target.value)}
                required
              />
            )}
          </div>
        </Modal.Body>
        <Modal.Footer>
          <button type="button" className="btn btn-default" onClick={onClose} disabled={creating}>
            Cancel
          </button>
          <button type="submit" className="btn btn-primary" disabled={creating || !isSubmittable}>
            {creating ? 'Creating…' : 'Create Token'}
          </button>
        </Modal.Footer>
      </form>
    </Modal>
  );
}
