import { atom } from 'recoil';

// Horizontal application navigation is always expanded; keep the atom exported
// for backwards compatibility while ignoring any legacy collapsed state in local storage.
export const verticalNavExpandedAtom = atom({
  key: 'verticalNavExpanded',
  default: true,
});
