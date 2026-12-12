import type { IArtifact, IExecution, IExecutionStage } from '../../../domain';

/** `consumed` is a requirement that is met; `required` is one the stage declares but nothing satisfied. */
export type ArtifactRole = 'input' | 'consumed' | 'required' | 'produced' | 'deployed';

export interface IArtifactEntry {
  key: string;
  role: ArtifactRole;
  name: string;
  type: string;
  version?: string;
  reference?: string;
  /** everything else the artifact carries; shown only when the entry is expanded */
  detail: any;
}

export interface IArtifactGroup {
  id: string;
  title: string;
  /** the stage type, or a description of the group */
  subtitle?: string;
  stageId?: string;
  entries: IArtifactEntry[];
  /** what the stage needs in order to run, and how much of that nothing resolved */
  needs?: number;
  unresolved?: number;
}

const toEntry = (artifact: IArtifact, role: ArtifactRole, key: string): IArtifactEntry => ({
  key,
  role,
  name: artifact.name || artifact.reference || artifact.id || '(unnamed)',
  type: artifact.type || 'unknown',
  version: artifact.version,
  reference: artifact.reference,
  detail: artifact,
});

/** Ids of expected artifacts a stage refers to: keys such as requiredArtifactIds, manifestArtifactId, inputArtifacts. */
export function referencedArtifactIds(context: any): string[] {
  const ids = new Set<string>();
  const visit = (value: any, key: string, depth: number) => {
    if (depth > 4 || value === null || value === undefined) {
      return;
    }
    if (typeof value === 'string' && /artifactid$/i.test(key)) {
      ids.add(value);
    } else if (Array.isArray(value)) {
      value.forEach((v) => {
        if (typeof v === 'string' && /artifactids$/i.test(key)) {
          ids.add(v);
        } else {
          visit(v, key, depth + 1);
        }
      });
    } else if (typeof value === 'object') {
      Object.keys(value).forEach((k) => {
        if (k === 'id' && /artifact/i.test(key) && typeof value[k] === 'string') {
          ids.add(value[k]);
        }
        visit(value[k], k, depth + 1);
      });
    }
  };
  visit(context || {}, '', 0);
  return Array.from(ids);
}

/** Images a stage deployed or baked, which are not always artifacts. Best effort over well-known context keys. */
export function deployedImages(stage: IExecutionStage): IArtifactEntry[] {
  const context: any = stage.context || {};
  const images: IArtifactEntry[] = [];
  const add = (name: string, type: string, detail: any) => {
    if (name && !images.some((i) => i.name === name)) {
      images.push({ key: `${stage.id}-img-${images.length}`, role: 'deployed', name, type, detail });
    }
  };
  (context.deploymentDetails || []).forEach((d: any) => add(d.imageName || d.imageId || d.ami, 'image', d));
  (context.clusters || []).forEach((c: any) => {
    add(c.imageId || c.imageName || c.ami, 'image', c);
    (c.containers || []).forEach((k: any) => {
      const image = k.imageDescription;
      add(image?.repository ? `${image.repository}:${image.tag || 'latest'}` : null, 'docker/image', k);
    });
  });
  (context.deployedImages || []).forEach((i: string) => add(i, 'docker/image', { image: i }));
  return images;
}

/** What the pipeline was given, what each stage used, what each stage made and what was deployed. */
export function buildArtifactGroups(execution: IExecution): IArtifactGroup[] {
  const trigger: any = execution.trigger || {};
  const stages = execution.stages || [];
  const bound = new Map<string, IArtifact>();
  const declared = new Map<string, any>();
  [
    ...(trigger.resolvedExpectedArtifacts || []),
    ...stages.flatMap((s) => s.outputs?.resolvedExpectedArtifacts || []),
  ].forEach((e: any) => {
    declared.set(e.id, e);
    if (e.boundArtifact) {
      bound.set(e.id, e.boundArtifact);
    }
  });

  const groups: IArtifactGroup[] = [];
  const seen = new Set<string>();
  const inputs: IArtifactEntry[] = [
    ...(trigger.artifacts || []),
    ...(trigger.resolvedExpectedArtifacts || []).map((e: any) => e.boundArtifact).filter(Boolean),
  ]
    .filter((a: IArtifact) => {
      const identity = `${a.type}|${a.name}|${a.version}|${a.reference}`;
      return seen.has(identity) ? false : (seen.add(identity), true);
    })
    .map((a: IArtifact, i: number) => toEntry(a, 'input', `trigger-${i}`));
  if (inputs.length) {
    groups.push({
      id: 'trigger',
      title: 'Pipeline inputs',
      subtitle: `from the ${trigger.type || ''} trigger`.trim(),
      entries: inputs,
    });
  }

  stages.forEach((stage) => {
    const needed = referencedArtifactIds(stage.context);
    const consumed = needed.map((id) =>
      bound.has(id)
        ? toEntry(bound.get(id), 'consumed', `${stage.id}-in-${id}`)
        : toEntry(
            { ...(declared.get(id)?.matchArtifact || {}), id } as IArtifact,
            'required',
            `${stage.id}-need-${id}`,
          ),
    );
    const unresolved = consumed.filter((e) => e.role === 'required').length;
    const produced = (stage.outputs?.artifacts || []).map((a: IArtifact, i: number) =>
      toEntry(a, 'produced', `${stage.id}-out-${i}`),
    );
    const entries = [...consumed, ...produced, ...deployedImages(stage)];
    if (entries.length) {
      groups.push({
        id: stage.id,
        title: stage.name,
        subtitle: stage.type,
        stageId: stage.id,
        entries,
        needs: needed.length,
        unresolved,
      });
    }
  });
  return groups;
}

export interface IParameterEntry {
  name: string;
  /** characters of the serialized value */
  size: number;
  preview: string;
  value: string;
}

const PREVIEW_CHARS = 80;

export function describeParameters(parameters: { [name: string]: any }): IParameterEntry[] {
  return Object.keys(parameters || {})
    .sort()
    .map((name) => {
      const raw = parameters[name];
      const value = typeof raw === 'string' ? raw : JSON.stringify(raw, null, 2);
      const flat = (value || '').replace(/\s+/g, ' ');
      return {
        name,
        size: (value || '').length,
        value: value || '',
        preview: flat.length > PREVIEW_CHARS ? `${flat.slice(0, PREVIEW_CHARS - 1)}…` : flat,
      };
    });
}

export function formatSize(chars: number): string {
  return chars < 1024 ? `${chars} B` : `${(chars / 1024).toFixed(1)} KB`;
}
