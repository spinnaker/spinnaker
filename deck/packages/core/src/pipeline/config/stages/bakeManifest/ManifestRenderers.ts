export enum ManifestRenderers {
  HELM2 = 'HELM2',
  HELM3 = 'HELM3',
  HELMFILE = 'HELMFILE',
  KUSTOMIZE = 'KUSTOMIZE',
  KUSTOMIZE4 = 'KUSTOMIZE4',
  KUSTOMIZE5 = 'KUSTOMIZE5',
}

export const HELM_RENDERERS: readonly ManifestRenderers[] = [ManifestRenderers.HELM2, ManifestRenderers.HELM3];
export const HELMFILE_RENDERER: Readonly<ManifestRenderers> = ManifestRenderers.HELMFILE;
export const KUSTOMIZE_RENDERERS: readonly ManifestRenderers[] = [
<<<<<<< HEAD
  ManifestRenderers.KUSTOMIZE,
  ManifestRenderers.KUSTOMIZE4,
=======
  ManifestRenderers.KUSTOMIZE4,
  ManifestRenderers.KUSTOMIZE5,
>>>>>>> 1de1d8f (fix(orca,deck): support the KUSTOMIZE5 template renderer (#8597))
];
