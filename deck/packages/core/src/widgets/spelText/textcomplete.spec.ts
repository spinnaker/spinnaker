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

import type { ITextcompleteStrategy } from './textcomplete';
import { applySuggestion, findSearchQuery, renderSuggestion } from './textcomplete';

describe('textcomplete', () => {
  const search = () => undefined;
  const wrapper: ITextcompleteStrategy = {
    id: 'wrapper',
    match: /\$(\w*)$/,
    index: 1,
    search,
    replace: () => ['${ ', ' }'],
  };
  const helper: ITextcompleteStrategy = {
    id: 'helper',
    match: /#([\w.]*)$/,
    index: 1,
    search,
    replace: (name: string) => `#${name}(`,
  };

  describe('findSearchQuery', () => {
    it('uses the first strategy that matches the text before the caret', () => {
      expect(findSearchQuery([wrapper, helper], 'value #to')).toEqual(
        expect.objectContaining({ strategy: helper, term: 'to' }),
      );
      expect(findSearchQuery([wrapper, helper], 'a $b #c $')).toEqual(
        expect.objectContaining({ strategy: wrapper, term: '' }),
      );
    });

    it('returns null when no strategy matches', () => {
      expect(findSearchQuery([wrapper, helper], 'plain text')).toBeNull();
    });
  });

  describe('applySuggestion', () => {
    it('replaces the matched text before the caret and keeps the text after it', () => {
      expect(applySuggestion(helper, 'toJson', 'x #to y', 5)).toEqual({ value: 'x #toJson( y', caret: 10 });
    });

    it('inserts the second part of an array replacement after the caret', () => {
      expect(applySuggestion(wrapper, '${...}', 'id: $', 5)).toEqual({ value: 'id: ${  }', caret: 7 });
    });
  });

  describe('renderSuggestion', () => {
    it('escapes values rendered without a template', () => {
      expect(renderSuggestion(wrapper, '<img src=x onerror=alert(1)>', '')).toBe('&lt;img src=x onerror=alert(1)&gt;');
    });
  });
});
