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

import { REST } from '../api/ApiService';

export interface IApiToken {
  id: string;
  name: string;
  principalType: 'USER' | 'SERVICE_ACCOUNT';
  principalId: string;
  createdByUserId: string;
  /** Absent for non-expiring service account tokens. */
  expiresAt?: string | null;
  lastUsedAt?: string;
  createdAt?: number;
  lastModified?: number;
  /** Pipeline names this token may trigger. Absent for tokens with the principal's full access. */
  allowedPipelines?: string[];
  /** Name of the operator-defined scope this token is limited to. Absent for unscoped tokens. */
  scope?: string;
  /** Only present immediately after creation. Never stored or returned again. */
  token?: string;
}

export interface ICreateApiTokenRequest {
  name: string;
  principalType: 'USER' | 'SERVICE_ACCOUNT';
  principalId?: string;
  expiresAt?: string;
  /** Omit for full access; when set, the token may only trigger these pipelines and read execution status. */
  allowedPipelines?: string[];
  /** Name of a configured scope. Cannot be combined with allowedPipelines. */
  scope?: string;
}

/** An operator-defined request allowlist from Gate's api-tokens.scopes. */
export interface IApiTokenScope {
  name: string;
  description: string;
}

export interface IApiTokenServiceAccount {
  name: string;
  memberOf?: string[];
  /** When either limit is set, tokens for this account must be limited to one of these. */
  apiTokenAllowedPipelines?: string[];
  apiTokenAllowedScopes?: string[];
}

export const ApiTokenService = {
  listTokens(): Promise<IApiToken[]> {
    return REST('/auth/apiTokens').get();
  },

  createToken(request: ICreateApiTokenRequest): Promise<IApiToken & { token: string }> {
    return REST('/auth/apiTokens').post(request);
  },

  revokeToken(id: string): Promise<void> {
    return REST('/auth/apiTokens').path(id).delete();
  },

  listScopes(): Promise<IApiTokenScope[]> {
    return REST('/auth/apiTokens/scopes').get();
  },

  listApiTokenServiceAccounts(): Promise<IApiTokenServiceAccount[]> {
    return REST('/auth/apiTokens/serviceAccounts').get();
  },

  /** Admin-only: returns all USER tokens across all principals. */
  listAllUserTokens(): Promise<IApiToken[]> {
    return REST('/auth/apiTokens/admin/users').get();
  },
};
