export type ExplorerScope = 'tracked' | 'attention' | 'all';
export type ExplorerView = 'timeline' | 'pipeline';

/** What the explorer remembers between visits. Kept small and versioned; unknown versions are ignored. */
export interface IExplorerPrefs {
  version: 1;
  /** pipeline config ids (not names, so a rename keeps the pipeline tracked) */
  tracked: string[];
  scope?: ExplorerScope;
  view?: ExplorerView;
  /**
   * tag filter keys (see tagKey). Absent: follow the application's default filter tags; an empty list means
   * the user turned the tag filter off.
   */
  tags?: string[];
  /** explicit expand/collapse choices per pipeline config id; absent means "use the default" */
  expanded: { [pipelineId: string]: boolean };
}

export interface IStorage {
  getItem(key: string): string | null;
  setItem(key: string, value: string): void;
}

/** Up to this many pipelines the plain recency list is the default; above it, grouping by pipeline is. */
export const SMALL_APP_PIPELINES = 15;
/** Up to this many pipelines, the first groups start expanded. */
export const MEDIUM_APP_PIPELINES = 60;
export const EXPANDED_BY_DEFAULT = 10;

export const emptyPrefs = (): IExplorerPrefs => ({ version: 1, tracked: [], expanded: {} });

export interface IExplorerDefaults {
  scope: ExplorerScope;
  view: ExplorerView;
  /** how many of the first groups start expanded */
  expandFirst: number;
}

/** Sane defaults by size: small apps see everything by recency; large apps see what they follow, or what needs them. */
export function defaultsFor(pipelineCount: number, trackedCount: number): IExplorerDefaults {
  if (pipelineCount <= SMALL_APP_PIPELINES) {
    return { scope: trackedCount ? 'tracked' : 'all', view: 'timeline', expandFirst: 0 };
  }
  return {
    scope: trackedCount ? 'tracked' : 'attention',
    view: 'pipeline',
    expandFirst: pipelineCount <= MEDIUM_APP_PIPELINES ? EXPANDED_BY_DEFAULT : 0,
  };
}

/** The saved choice wins over the default. */
export function resolvePrefs(prefs: IExplorerPrefs, pipelineCount: number) {
  const defaults = defaultsFor(pipelineCount, prefs.tracked.length);
  return {
    scope: prefs.scope === 'tracked' && !prefs.tracked.length ? defaults.scope : prefs.scope || defaults.scope,
    view: prefs.view || defaults.view,
    expandFirst: defaults.expandFirst,
  };
}

export function isExpanded(prefs: IExplorerPrefs, pipelineId: string, index: number, expandFirst: number): boolean {
  return pipelineId in prefs.expanded ? prefs.expanded[pipelineId] : index < expandFirst;
}

const SCOPES = ['tracked', 'attention', 'all'];
const VIEWS = ['timeline', 'pipeline'];

/** Reads settings from untrusted text (storage or a pasted export); anything unexpected is dropped. */
export function parsePrefs(text: string): IExplorerPrefs | null {
  try {
    const raw = JSON.parse(text);
    if (!raw || raw.version !== 1) {
      return null;
    }
    const prefs = emptyPrefs();
    prefs.tracked = Array.isArray(raw.tracked)
      ? Array.from(new Set<string>(raw.tracked.filter((id: any) => typeof id === 'string'))).slice(0, 500)
      : [];
    prefs.scope = SCOPES.includes(raw.scope) ? raw.scope : undefined;
    prefs.view = VIEWS.includes(raw.view) ? raw.view : undefined;
    if (Array.isArray(raw.tags)) {
      prefs.tags = Array.from(new Set<string>(raw.tags.filter((k: any) => typeof k === 'string'))).slice(0, 50);
    }
    Object.keys(raw.expanded || {})
      .slice(0, 1000)
      .forEach((id) => typeof raw.expanded[id] === 'boolean' && (prefs.expanded[id] = raw.expanded[id]));
    return prefs;
  } catch (e) {
    return null;
  }
}

const storageKey = (application: string) => `spinnaker.executionExplorer.${application}`;

const browserStorage = (): IStorage | null => {
  try {
    return window.localStorage;
  } catch (e) {
    return null;
  }
};

export function loadPrefs(application: string, storage: IStorage = browserStorage()): IExplorerPrefs {
  try {
    const text = storage?.getItem(storageKey(application));
    return (text && parsePrefs(text)) || emptyPrefs();
  } catch (e) {
    return emptyPrefs();
  }
}

export function savePrefs(application: string, prefs: IExplorerPrefs, storage: IStorage = browserStorage()): void {
  try {
    storage?.setItem(storageKey(application), JSON.stringify(prefs));
  } catch (e) {
    // storage may be full or disabled; the explorer still works, it just forgets
  }
}

/** Drops ids of pipelines that no longer exist, so deleted pipelines do not pile up. */
export function prunePrefs(prefs: IExplorerPrefs, existingIds: string[]): IExplorerPrefs {
  const exists = new Set(existingIds);
  const expanded: IExplorerPrefs['expanded'] = {};
  Object.keys(prefs.expanded)
    .filter((id) => exists.has(id))
    .forEach((id) => (expanded[id] = prefs.expanded[id]));
  return { ...prefs, tracked: prefs.tracked.filter((id) => exists.has(id)), expanded };
}

/** The key a tag has in the filter model (the same encoding the legacy tag filters use). */
export const tagKey = (name: string, value: string) => `${encodeURIComponent(name)}:${encodeURIComponent(value)}`;

/** Tags the application asks to be filtered by by default (application attribute defaultFilteredTags). */
export function defaultTagKeys(defaults: Array<{ tagName: string; tagValue: string }> | undefined): string[] {
  return (Array.isArray(defaults) ? defaults : [])
    .filter((d) => d && d.tagName && d.tagValue)
    .map((d) => tagKey(d.tagName, d.tagValue));
}

/** Layering: the user's own choice, then the application default, then no tag filter. */
export const effectiveTags = (prefs: IExplorerPrefs, applicationDefault: string[]): string[] =>
  prefs.tags !== undefined ? prefs.tags : applicationDefault;

/**
 * The same rule the pipeline filters use: different tag names are ANDed, several values of one name are ORed.
 * No tags selected matches every pipeline.
 */
export function matchesTags(pipelineTags: Array<{ name: string; value: string }> | undefined, keys: string[]): boolean {
  if (!keys.length) {
    return true;
  }
  const wanted: { [name: string]: string[] } = {};
  keys.forEach((key) => {
    const [name, value] = key.split(':').map(decodeURIComponent);
    (wanted[name] = wanted[name] || []).push(value);
  });
  return Object.keys(wanted).every((name) =>
    (pipelineTags || []).some((tag) => tag.name === name && wanted[name].includes(tag.value)),
  );
}

/** Tag names and the values they take across the given pipelines, for the tag picker. */
export function availableTags(pipelines: Array<{ tags?: Array<{ name: string; value: string }> }>) {
  const values: { [name: string]: string[] } = {};
  pipelines.forEach((p) =>
    (p.tags || []).forEach(({ name, value }) => {
      values[name] = values[name] || [];
      if (!values[name].includes(value)) {
        values[name].push(value);
      }
    }),
  );
  const names = Object.keys(values).sort();
  names.forEach((n) => values[n].sort());
  return { names, values };
}
