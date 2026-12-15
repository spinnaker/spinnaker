export enum ManifestRenderers {
  HELM3 = 'HELM3',
  HELM4 = 'HELM4',
  HELMFILE = 'HELMFILE',
  KUSTOMIZE4 = 'KUSTOMIZE4',
  KUSTOMIZE5 = 'KUSTOMIZE5',
}

export const HELM_RENDERERS: readonly ManifestRenderers[] = [ManifestRenderers.HELM3, ManifestRenderers.HELM4];
export const HELMFILE_RENDERER: Readonly<ManifestRenderers> = ManifestRenderers.HELMFILE;
export const KUSTOMIZE_RENDERERS: readonly ManifestRenderers[] = [
  ManifestRenderers.KUSTOMIZE4,
  ManifestRenderers.KUSTOMIZE5,
];
