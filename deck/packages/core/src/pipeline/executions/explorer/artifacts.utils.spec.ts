import { buildArtifactGroups, describeParameters, formatSize, referencedArtifactIds } from './artifacts.utils';

describe('artifacts.utils', () => {
  const image = {
    id: 'a1',
    type: 'docker/image',
    name: 'gcr.io/acme/web',
    version: 'v7',
    reference: 'gcr.io/acme/web:v7',
  };

  it('finds referenced artifact ids in well-known context keys', () => {
    const ids = referencedArtifactIds({
      manifestArtifactId: 'm1',
      requiredArtifactIds: ['r1', 'r2'],
      inputArtifacts: [{ id: 'i1' }],
      other: 'ignored',
    });
    expect(ids.sort()).toEqual(['i1', 'm1', 'r1', 'r2']);
  });

  it('groups trigger inputs, consumed and produced artifacts by stage', () => {
    const groups = buildArtifactGroups({
      trigger: {
        type: 'manual',
        artifacts: [image],
        resolvedExpectedArtifacts: [{ id: 'e1', boundArtifact: image }],
      },
      stages: [
        {
          id: 's1',
          name: 'Bake',
          type: 'bake',
          context: {},
          outputs: { artifacts: [{ ...image, id: 'a2', name: 'baked' }] },
        },
        { id: 's2', name: 'Deploy', type: 'deployManifest', context: { requiredArtifactIds: ['e1'] }, outputs: {} },
        { id: 's3', name: 'Wait', type: 'wait', context: {}, outputs: {} },
      ],
    } as any);
    expect(groups.map((g) => g.id)).toEqual(['trigger', 's1', 's2']);
    expect(groups[1].entries[0].role).toBe('produced');
    expect(groups[2].entries[0]).toMatchObject({ role: 'consumed', name: 'gcr.io/acme/web', version: 'v7' });
  });

  it('lists deployed images from cluster containers', () => {
    const groups = buildArtifactGroups({
      trigger: {},
      stages: [
        {
          id: 's1',
          name: 'Deploy',
          type: 'deploy',
          context: { clusters: [{ containers: [{ imageDescription: { repository: 'acme/web', tag: '1.2' } }] }] },
          outputs: {},
        },
      ],
    } as any);
    expect(groups[0].entries[0]).toMatchObject({ role: 'deployed', name: 'acme/web:1.2' });
  });

  it('describes parameters with size and a bounded preview', () => {
    const [big, small] = describeParameters({ small: 'x', big: 'y'.repeat(5000) }).sort((a, b) => b.size - a.size);
    expect(big.preview.length).toBeLessThanOrEqual(80);
    expect(big.value.length).toBe(5000);
    expect(small.preview).toBe('x');
    expect(formatSize(big.size)).toBe('4.9 KB');
    expect(formatSize(12)).toBe('12 B');
  });

  it('reports required artifacts that nothing resolved', () => {
    const stage = buildArtifactGroups({
      trigger: {
        resolvedExpectedArtifacts: [
          { id: 'e1', boundArtifact: image },
          { id: 'e2', matchArtifact: { type: 'github/file', name: 'deploy/config.yml' } },
        ],
      },
      stages: [
        {
          id: 's1',
          name: 'Deploy',
          type: 'deployManifest',
          context: { requiredArtifactIds: ['e1', 'e2'] },
          outputs: {},
        },
      ],
    } as any).find((g) => g.id === 's1');
    expect(stage).toMatchObject({ needs: 2, unresolved: 1 });
    expect(stage.entries.map((e) => e.role)).toEqual(['consumed', 'required']);
    expect(stage.entries[1].name).toBe('deploy/config.yml');
  });
});
