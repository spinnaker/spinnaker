/* eslint-disable @spinnaker/import-sort */
import 'bootstrap/dist/css/bootstrap.css';
import '@fortawesome/fontawesome-free/css/solid.css';
import '@fortawesome/fontawesome-free/css/regular.css';
import '@fortawesome/fontawesome-free/css/fontawesome.css';
import 'react-select/dist/react-select.css';
import 'react-virtualized/styles.css';
import 'react-virtualized-select/styles.css';
import '@spinnaker/styleguide/public/styleguide.min.css';
import '@fontsource/ibm-plex-sans/300.css';
import '@fontsource/ibm-plex-sans/400.css';
import '@fontsource/ibm-plex-sans/500.css';
import '@fontsource/ibm-plex-sans/600.css';
import '@fontsource/ibm-plex-sans/700.css';
import '@fontsource/ibm-plex-mono/400.css';
import '@fontsource/ibm-plex-mono/500.css';
import '@fontsource/ibm-plex-mono/600.css';
import '../fonts/icons.css';

import { UIRouterContext, UIRouterReact } from '@uirouter/react';
import * as React from 'react';
import { render, unmountComponentAtNode } from 'react-dom';

import type { DeckRuntime } from './DeckRuntime';
import { createDeckRuntime } from './DeckRuntime';
import { DeckRuntimeContext } from './DeckRuntimeContext';
import { SpinnakerContainer } from './SpinnakerContainer';
import { initGoogleAnalytics } from '../analytics/react.ga';
import { initializeAuthentication } from '../authentication/authentication.module';
import { VersionChecker } from '../config/VersionChecker';
import '../navigation/coreRoutes';
import { getDirectRouter, setDirectRouter } from '../navigation/directRouter';
import { configureRouter, startRouter } from '../navigation/router';
import { initializePlugins } from '../plugins/plugin.module';
import { domPurifyOpenLinksInNewWindow } from '../presentation/domPurifyOpenLinksInNewWindow';
import { ReactModal } from '../presentation/ReactModal';
import { initializeTheme } from '../presentation/theme';
import {
  disposeRuntimeMetadata,
  initializeDynamicRuntimeMetadata,
  initializeRuntimeMetadata,
  resetDynamicRuntimeMetadataForTests,
} from './runtimeInitializers';
import { initialize as initializeState } from '../state';

import '../presentation/details.less';
import '../presentation/flex-layout.less';
import '../presentation/main.less';
import '../presentation/navPopover.less';
import '../presentation/theme/theme.less';
import '../search/global/globalSearch.less';
import '../search/infrastructure/infrastructure.less';

initializeTheme();
domPurifyOpenLinksInNewWindow();
initGoogleAnalytics();

let bootstrapRoot: HTMLElement | null = null;
let bootstrapAttempt: Promise<void> | null = null;
let activeRuntime: DeckRuntime | null = null;
let activeRouter: UIRouterReact | null = null;
let renderedRoot: HTMLElement | null = null;
let cacheInitializationAttempt: Promise<void> | null = null;

export function createDeckRoot(router: UIRouterReact, runtime: DeckRuntime): React.ReactElement {
  return (
    <DeckRuntimeContext.Provider value={runtime}>
      <UIRouterContext.Provider value={router}>
        <SpinnakerContainer authenticating={false} routingState={runtime.routingState} />
      </UIRouterContext.Provider>
    </DeckRuntimeContext.Provider>
  );
}

function cleanupRuntime(): void {
  ReactModal.dismissAll('runtime-disposed');
  ReactModal.setDefaultRuntimeServices(null);
  const runtime = activeRuntime;
  const router = activeRouter;
  const root = renderedRoot;
  activeRuntime = null;
  activeRouter = null;
  renderedRoot = null;
  cacheInitializationAttempt = null;

  if (router && getDirectRouter() === router) {
    setDirectRouter(null);
  }
  try {
    if (root) {
      unmountComponentAtNode(root);
    }
  } catch (error) {
    console.error('Failed to unmount Deck runtime', error);
  } finally {
    try {
      router?.dispose();
    } catch (error) {
      console.error('Failed to dispose Deck router', error);
    } finally {
      try {
        disposeRuntimeMetadata(runtime);
      } catch (error) {
        console.error('Failed to dispose Deck runtime metadata', error);
      } finally {
        try {
          runtime?.dispose();
        } catch (error) {
          console.error('Failed to dispose Deck runtime', error);
        }
      }
    }
  }
}

function initializeInfrastructureCaches(runtime: DeckRuntime): void {
  if (cacheInitializationAttempt) {
    return;
  }

  cacheInitializationAttempt = Promise.resolve()
    .then(() => runtime.services.cacheInitializer.initialize())
    .then(() => undefined)
    .catch((error) => console.error('Failed to initialize infrastructure caches', error));
}

async function runBootstrap(root: HTMLElement): Promise<void> {
  const authenticated = await initializeAuthentication();
  if (!authenticated) {
    cleanupRuntime();
    return;
  }

  await initializePlugins();
  const router = new UIRouterReact();
  const runtime = createDeckRuntime(router);
  activeRuntime = runtime;
  activeRouter = router;
  initializeRuntimeMetadata(runtime);
  void initializeDynamicRuntimeMetadata();
  configureRouter(router, runtime.services, runtime.routingState);
  initializeState();
  initializeInfrastructureCaches(runtime);
  await Promise.resolve();

  renderedRoot = root;
  ReactModal.setDefaultRuntimeServices(runtime.services);
  render(createDeckRoot(router, runtime), root);
  document.querySelector('.loading-placeholder')?.remove();
  startRouter(router);
}

export function bootstrapDeck(root: HTMLElement | null): Promise<void> {
  if (!root) {
    return Promise.reject(new Error('Cannot bootstrap Deck: #spinnaker-root was not found'));
  }
  if (bootstrapAttempt) {
    return bootstrapRoot === root
      ? bootstrapAttempt
      : Promise.reject(new Error('Cannot bootstrap Deck: a different root already owns the runtime'));
  }

  bootstrapRoot = root;
  bootstrapAttempt = runBootstrap(root).catch((error) => {
    try {
      cleanupRuntime();
    } catch (cleanupError) {
      console.error('Failed to clean up Deck runtime', cleanupError);
    } finally {
      bootstrapRoot = null;
      bootstrapAttempt = null;
    }
    throw error;
  });
  return bootstrapAttempt;
}

export function resetBootstrapDeckForTests(): void {
  try {
    cleanupRuntime();
  } catch (error) {
    console.error('Failed to clean up Deck runtime', error);
  } finally {
    bootstrapRoot = null;
    bootstrapAttempt = null;
    cacheInitializationAttempt = null;
    resetDynamicRuntimeMetadataForTests();
    VersionChecker.resetForTests();
  }
}
