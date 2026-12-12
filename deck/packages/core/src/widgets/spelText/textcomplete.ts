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

import { escape } from 'lodash';

// The strategy format of jquery-textcomplete, which SpelAutocompleteService produces.
export interface ITextcompleteStrategy {
  id?: string;
  match: RegExp;
  index: number;
  search: (term: string, callback: (results: any[]) => void, match: RegExpMatchArray) => void;
  template?: (value: any, term: string) => string;
  replace: (value: any) => string | [string, string];
}

/** Finds the first strategy whose pattern matches the text before the caret. */
export function findSearchQuery(strategies: ITextcompleteStrategy[], text: string) {
  for (const strategy of strategies) {
    const match = text.match(strategy.match);
    if (match) {
      return { strategy, term: match[strategy.index], match };
    }
  }
  return null;
}

export function renderSuggestion(strategy: ITextcompleteStrategy, value: any, term: string): string {
  return strategy.template ? strategy.template(value, term) : escape(String(value));
}

/** Replaces the matched text before the caret with the chosen suggestion; returns the new value and caret. */
export function applySuggestion(strategy: ITextcompleteStrategy, value: any, text: string, caret: number) {
  const replacement = strategy.replace(value);
  const [before, after] = Array.isArray(replacement) ? replacement : [replacement, ''];
  const pre = text.substring(0, caret).replace(strategy.match, before);
  return { value: pre + after + text.substring(caret), caret: pre.length };
}
