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

import React from 'react';
import type { MenuItemProps } from 'react-bootstrap';
import { Dropdown, MenuItem } from 'react-bootstrap';

export interface IActionsDropdownProps {
  id: string;
  title: React.ReactNode;
  buttonClassName?: string;
  className?: string;
  pullRight?: boolean;
  children: React.ReactNode;
}

export function ActionsDropdown({
  id,
  title,
  buttonClassName = 'btn btn-sm btn-primary',
  className = 'dropdown',
  pullRight,
  children,
}: IActionsDropdownProps) {
  return (
    <Dropdown className={className} id={id} pullRight={pullRight}>
      <Dropdown.Toggle className={`${buttonClassName} dropdown-toggle`}>{title}</Dropdown.Toggle>
      <Dropdown.Menu>{children}</Dropdown.Menu>
    </Dropdown>
  );
}

export type IActionsDropdownItemProps = MenuItemProps;

// Forwards the onSelect and onKeyDown props Dropdown.Menu injects, which close the menu and move focus.
export function ActionsDropdownItem({ onClick, disabled, ...menuItemProps }: IActionsDropdownItemProps) {
  return <MenuItem {...menuItemProps} disabled={disabled} onClick={disabled ? undefined : onClick} />;
}
