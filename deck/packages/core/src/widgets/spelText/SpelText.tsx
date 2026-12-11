import classNames from 'classnames';
import React from 'react';

import { SpelAutocompleteService } from './SpelAutocompleteService';
import { DeckRuntimeContext } from '../../bootstrap/DeckRuntimeContext';
import type { IPipeline } from '../../domain';
import type { ITextcompleteStrategy } from './textcomplete';
import { applySuggestion, findSearchQuery, renderSuggestion } from './textcomplete';
import { nativePromiseService } from '../../utils/nativePromiseService';

import './spel.less';

export interface ISpelTextProps {
  placeholder?: string;
  value?: string;
  onChange: (value: string) => void;
  pipeline: IPipeline;
  docLink: boolean;
}

interface ISuggestions {
  strategy: ITextcompleteStrategy;
  term: string;
  values: any[];
  active: number;
}

const MAX_SUGGESTIONS = 1000;
// Keys that move within or close the list rather than change the text.
const NON_SEARCH_KEYS = ['Tab', 'Enter', 'Shift', 'Control', 'Alt', 'Escape', 'ArrowUp', 'ArrowDown'];

let nextListId = 0;

export function SpelText({ placeholder = '', value, onChange, pipeline, docLink }: ISpelTextProps) {
  const runtime = React.useContext(DeckRuntimeContext);
  const [strategies, setStrategies] = React.useState<ITextcompleteStrategy[]>([]);
  const [suggestions, setSuggestions] = React.useState<ISuggestions | null>(null);
  const [listId] = React.useState(() => `spel-suggestions-${nextListId++}`);
  const inputRef = React.useRef<HTMLInputElement>(null);
  const listRef = React.useRef<HTMLUListElement>(null);
  const lastTerm = React.useRef<string | null>(null);
  const searchId = React.useRef(0);
  const pendingCaret = React.useRef<number | null>(null);

  React.useEffect(() => {
    if (!runtime) {
      throw new Error('SpelText requires Deck runtime services');
    }
    let mounted = true;
    new SpelAutocompleteService(nativePromiseService, runtime.services.executionService)
      .addPipelineInfo(pipeline)
      .then((config) => mounted && setStrategies(config as ITextcompleteStrategy[]));
    return () => {
      mounted = false;
      searchId.current++;
    };
  }, []);

  React.useLayoutEffect(() => {
    if (pendingCaret.current !== null) {
      inputRef.current.setSelectionRange(pendingCaret.current, pendingCaret.current);
      pendingCaret.current = null;
    }
  });

  React.useLayoutEffect(() => {
    const list = listRef.current;
    const item = list?.children[suggestions.active] as HTMLElement | undefined;
    if (!item) {
      return;
    }
    if (item.offsetTop < list.scrollTop) {
      list.scrollTop = item.offsetTop;
    } else if (item.offsetTop + item.offsetHeight > list.scrollTop + list.clientHeight) {
      list.scrollTop = item.offsetTop + item.offsetHeight - list.clientHeight;
    }
  }, [suggestions]);

  const close = () => {
    searchId.current++;
    setSuggestions(null);
  };

  const search = () => {
    const input = inputRef.current;
    const query = findSearchQuery(strategies, input.value.substring(0, input.selectionEnd));
    if (!query) {
      lastTerm.current = null;
      close();
      return;
    }
    const { strategy, term, match } = query;
    if (term === lastTerm.current && term !== '') {
      return;
    }
    lastTerm.current = term;
    const id = ++searchId.current;
    strategy.search(
      term,
      (results) => {
        if (id === searchId.current) {
          const values = Array.from(new Set(results)).slice(0, MAX_SUGGESTIONS);
          setSuggestions(values.length ? { strategy, term, values, active: 0 } : null);
        }
      },
      match,
    );
  };

  const select = (choice: any) => {
    const input = inputRef.current;
    const result = applySuggestion(suggestions.strategy, choice, input.value, input.selectionEnd);
    lastTerm.current = null;
    close();
    pendingCaret.current = result.caret;
    onChange(result.value);
  };

  const onKeyDown = (event: React.KeyboardEvent<HTMLInputElement>) => {
    if (!suggestions) {
      return;
    }
    const { key, ctrlKey, altKey, metaKey, shiftKey } = event;
    const last = suggestions.values.length - 1;
    let { active } = suggestions;
    if (key === 'ArrowUp' || (ctrlKey && key === 'p')) {
      active = active === 0 ? last : active - 1;
    } else if (key === 'ArrowDown' || (ctrlKey && key === 'n')) {
      active = active === last ? 0 : active + 1;
    } else if ((key === 'Enter' || key === 'Tab') && !(ctrlKey || altKey || metaKey || shiftKey)) {
      event.preventDefault();
      select(suggestions.values[active]);
      return;
    } else if (key === 'Escape') {
      event.preventDefault();
      close();
      return;
    } else {
      return;
    }
    event.preventDefault();
    setSuggestions({ ...suggestions, active });
  };

  const onKeyUp = ({ key, ctrlKey }: React.KeyboardEvent<HTMLInputElement>) => {
    if (!NON_SEARCH_KEYS.includes(key) && !(ctrlKey && (key === 'n' || key === 'p'))) {
      search();
    }
  };

  return (
    <div className="spel-text">
      <input
        type="text"
        placeholder={placeholder}
        className={classNames('form-control', { 'no-doc-link': !docLink })}
        value={value || ''}
        onChange={(event) => onChange(event.target.value)}
        onKeyDown={onKeyDown}
        onKeyUp={onKeyUp}
        onBlur={close}
        ref={inputRef}
        autoComplete="off"
        aria-autocomplete="list"
        aria-controls={suggestions ? listId : undefined}
        aria-activedescendant={suggestions ? `${listId}-${suggestions.active}` : undefined}
      />
      {suggestions && (
        <ul
          ref={listRef}
          id={listId}
          role="listbox"
          className="dropdown-menu textcomplete-dropdown spel-dropdown"
          data-strategy={suggestions.strategy.id}
          onMouseDown={(event) => event.preventDefault()}
        >
          {suggestions.values.map((choice, index) => (
            <li
              key={index}
              id={`${listId}-${index}`}
              role="option"
              aria-selected={index === suggestions.active}
              className={classNames('textcomplete-item', { active: index === suggestions.active })}
              onMouseDown={() => select(choice)}
              onMouseEnter={() => setSuggestions({ ...suggestions, active: index })}
            >
              <a
                dangerouslySetInnerHTML={{ __html: renderSuggestion(suggestions.strategy, choice, suggestions.term) }}
              />
            </li>
          ))}
        </ul>
      )}
    </div>
  );
}
