import React from 'react';
import type { MenuItemProps } from 'react-bootstrap';
import { MenuItem } from 'react-bootstrap';

import type { Application } from '../../application';
import type { IManagedResource } from '../../domain';

import { confirmNotManaged } from './toggleResourceManagement';

// Passes through the onSelect and onKeyDown props Dropdown.Menu injects, which close the menu and move focus.
interface IManagedMenuItemProps extends Pick<MenuItemProps, 'onSelect' | 'onKeyDown'> {
  resource: IManagedResource;
  application: Application;
  onClick?: () => void;
  children: React.ReactNode;
}

export const ManagedMenuItem = ({
  resource,
  application,
  onClick,
  children,
  ...menuItemProps
}: IManagedMenuItemProps) => {
  if (!resource) {
    return null;
  }
  const resourceIsPaused =
    resource.isManaged && (!resource.managedResourceSummary || resource.managedResourceSummary.isPaused);
  const appIsPaused = application.isManagementPaused;
  const showInterstitial = resource.isManaged && !resourceIsPaused && !appIsPaused;
  const interstitial: () => PromiseLike<boolean> = () =>
    showInterstitial ? confirmNotManaged(resource, application) : Promise.resolve(true);
  const handleClick: () => void = () =>
    interstitial().then((isNotManaged) => {
      isNotManaged && onClick?.();
    });

  return (
    <MenuItem {...menuItemProps} onClick={handleClick}>
      {children}
    </MenuItem>
  );
};
