import { PipelineConfigService } from './PipelineConfigService';
import { mockHttpClient } from '../../../api/mock/mockHttpSupport';
import type { IPipeline } from '../../../domain/IPipeline';
import type { IStage } from '../../../domain/IStage';

describe('PipelineConfigService', () => {
  const buildStage = (base: any): IStage => {
    const stageDefaults: IStage = {
      name: 'a',
      type: 'wait',
      refId: null,
      isNew: false,
      requisiteStageRefIds: [],
    };
    Object.assign(stageDefaults, base);

    return stageDefaults;
  };

  const buildPipeline = (base: any): IPipeline => {
    const defaults: IPipeline = {
      id: null,
      index: 1,
      name: 'some pipeline',
      application: 'app',
      lastModifiedBy: null,
      limitConcurrent: true,
      keepWaitingPipelines: false,
      strategy: false,
      triggers: [],
      stages: [],
      parameterConfig: null,
    };

    if (base.stages && base.stages.length) {
      base.stages = base.stages.map((s: any) => buildStage(s));
    }

    Object.assign(defaults, base);

    return defaults;
  };

  describe('savePipeline', () => {
    it('clears isNew flags, stage name if not present', async () => {
      const http = mockHttpClient();
      const pipeline: IPipeline = buildPipeline({
        stages: [
          { name: 'explicit name', type: 'bake', isNew: true },
          { name: null, type: 'bake', isNew: true },
          { name: '', type: 'bake', isNew: true },
        ],
      });

      const postSpy = vi.spyOn(http, 'post').mockReturnValue(undefined);

      await PipelineConfigService.savePipeline(pipeline);
      expect(postSpy).toHaveBeenCalled();

      const payload = postSpy.mock.calls[0][0].data;
      expect(payload).toBeDefined();

      expect(payload.stages[0].name).toBe('explicit name');
      expect(payload.stages[0].isNew).toBeFalsy();

      expect(payload.stages[1].name).toBeUndefined();
      expect(payload.stages[1].isNew).toBeFalsy();

      expect(payload.stages[2].name).toBeUndefined();
      expect(payload.stages[2].isNew).toBeFalsy();
    });
  });

  describe('deletePipeline', () => {
    it('escapes special characters in pipeline name', async () => {
      const http = mockHttpClient();
      const pipeline: IPipeline = buildPipeline({});

      http.expectDELETE('/pipelines/foo/bar%5Bbaz%5D').respond(200, '');

      const deletion = PipelineConfigService.deletePipeline('foo', pipeline, 'bar[baz]');
      await http.flush();
      await deletion;
    });
  });

  describe('getPipelines', () => {
    it('should return pipelines sorted by index', async () => {
      const http = mockHttpClient();
      let result: IPipeline[] = null;
      const fromServer: IPipeline[] = [
        buildPipeline({ id: 'a', name: 'second', application: 'app', index: 1, stages: [], triggers: [] }),
        buildPipeline({ id: 'b', name: 'last', application: 'app', index: 3, stages: [], triggers: [] }),
        buildPipeline({ id: 'c', name: 'first', application: 'app', index: 0, stages: [] }),
        buildPipeline({ id: 'd', name: 'third', application: 'app', index: 2, stages: [] }),
      ];
      http.expectGET('/applications/app/pipelineConfigs').respond(200, fromServer);

      const pipelinesPromise = PipelineConfigService.getPipelinesForApplication('app');
      await http.flush();
      result = await pipelinesPromise;

      expect(result.map((r) => r.name)).toEqual(['first', 'second', 'third', 'last']);
    });

    it('should fix sort order of pipelines on initialization: 0..n, index collisions sorted alphabetically', async () => {
      const http = mockHttpClient();
      const fromServer: IPipeline[] = [
        buildPipeline({ name: 'second', index: 1, stages: [] }),
        buildPipeline({ name: 'last', index: 5, stages: [] }),
        buildPipeline({ name: 'first', index: -3, stages: [] }),
        buildPipeline({ name: 'duplicateIndex', index: 5, stages: [] }),
      ];

      const posted: any[] = [];
      http.expectGET('/applications/app/pipelineConfigs').respond(200, fromServer);
      vi.spyOn(http, 'post').mockImplementation((request: any) => {
        posted.push(request.data);
        return Promise.resolve(undefined);
      });

      const pipelinesPromise = PipelineConfigService.getPipelinesForApplication('app');
      await http.flush();
      await pipelinesPromise;

      expect(posted.length).toEqual(3);
      expect(posted[0]).toEqual(expect.objectContaining({ name: 'first', index: 0 }));
      expect(posted[1]).toEqual(expect.objectContaining({ name: 'duplicateIndex', index: 2 }));
      expect(posted[2]).toEqual(expect.objectContaining({ name: 'last', index: 3 }));
    });
  });

  describe('getPipeline', () => {
    it('makes correct get pipeline request', async () => {
      const http = mockHttpClient();
      const pipeline: IPipeline = buildPipeline({});

      let result: IPipeline = null;
      http.expectGET('/applications/foo/pipelineConfigs/bar%20name').respond(200, pipeline);

      const pipelinePromise = PipelineConfigService.getPipelineForApplication('foo', 'bar name');
      await http.flush();
      result = await pipelinePromise;
      expect(result).toEqual(pipeline);
    });
  });

  describe('getAllPipelineConfigs', () => {
    it('loads all pipeline configs visible to the current user', async () => {
      const http = mockHttpClient();
      const fromServer = [
        buildPipeline({
          id: 'payments-deploy',
          application: 'payments',
          tags: [{ name: 'project', value: 'commerce' }],
        }),
      ];
      http.expectGET('/pipelineConfigs').respond(200, fromServer);

      const request = PipelineConfigService.getAllPipelineConfigs();
      await http.flush();

      expect(await request).toEqual(fromServer);
    });
  });

  describe('stage dependencies', () => {
    let a: IStage, b: IStage, c: IStage, d: IStage;
    let pipeline: IPipeline;

    const connect = (child: IStage, parent: IStage) => {
      child.requisiteStageRefIds.push(parent.refId);
    };

    const expectCandidates = (test: IStage, expected: IStage[]) => {
      expect(PipelineConfigService.getDependencyCandidateStages(pipeline, test)).toEqual(expected);
    };

    const expectDependencies = (test: IStage, expected: IStage[]) => {
      expect(PipelineConfigService.getAllUpstreamDependencies(pipeline, test)).toEqual(expected);
    };

    beforeEach(() => {
      a = buildStage({ refId: 1 });
      b = buildStage({ refId: 2 });
      c = buildStage({ refId: 3 });
      d = buildStage({ refId: 4 });

      pipeline = buildPipeline({});
      pipeline.stages = [a, b, c, d];
    });

    describe('getAvailableUpstreamStages', () => {
      it('handles null inputs', () => {
        expect(() => {
          PipelineConfigService.getAllUpstreamDependencies(null, null);
        }).not.toThrow();
      });

      it('filters out provided stage', () => {
        expectCandidates(a, [b, c, d]);
        expectCandidates(b, [a, c, d]);
        expectCandidates(c, [a, b, d]);
        expectCandidates(d, [a, b, c]);
      });

      it('filters out direct dependent', () => {
        connect(b, a);
        expectCandidates(a, [c, d]);
      });

      it('filters out multiple direct dependents', () => {
        connect(b, a);
        connect(c, a);
        expectCandidates(a, [d]);
      });

      it('filters out existing upstream stages and indirect dependents', () => {
        connect(b, a);
        connect(c, b);
        expectCandidates(a, [d]);
        expectCandidates(b, [d]);
        expectCandidates(c, [a, d]);
        expectCandidates(d, [a, b, c]);
      });

      it('can depend on descendant stages of siblings', () => {
        connect(b, a);
        connect(c, b);
        connect(d, a);
        expectCandidates(a, []);
        expectCandidates(d, [b, c]);
      });
    });

    describe('getAllUpstreamDependencies', () => {
      it('returns an empty list when no dependencies exist', () => {
        expectDependencies(a, []);
        expectDependencies(b, []);
        expectDependencies(c, []);
        expectDependencies(d, []);
      });

      it('returns a single direct dependency', () => {
        connect(b, a);
        connect(c, a);

        expectDependencies(a, []);
        expectDependencies(b, [a]);
        expectDependencies(c, [a]);
        expectDependencies(d, []);
      });

      it('returns multiple direct dependencies', () => {
        connect(c, a);
        connect(c, b);

        expectDependencies(a, []);
        expectDependencies(b, []);
        expectDependencies(c, [a, b]);
        expectDependencies(d, []);
      });

      it('returns ancestor upstream dependencies', () => {
        connect(b, a);
        connect(c, b);
        connect(d, c);

        expectDependencies(a, []);
        expectDependencies(b, [a]);
        expectDependencies(c, [b, a]);
        expectDependencies(d, [c, b, a]);
      });

      it('returns ancestors: multiple direct dependencies', () => {
        connect(b, a);
        connect(c, a);
        connect(d, b);
        connect(d, c);

        expectDependencies(a, []);
        expectDependencies(b, [a]);
        expectDependencies(c, [a]);
        expectDependencies(d, [b, a, c]);
      });

      it('returns ancestors: multiple ancestor dependencies', () => {
        connect(c, a);
        connect(c, b);
        connect(d, c);

        expectDependencies(a, []);
        expectDependencies(b, []);
        expectDependencies(c, [a, b]);
        expectDependencies(d, [c, a, b]);
      });
    });

    describe('large graphs', () => {
      // The recursive implementations these methods used to have, kept as the reference for order and contents
      function referenceUpstream(p: IPipeline, s: IStage): IStage[] {
        let upstream: IStage[] = [];
        if (s.requisiteStageRefIds && s.requisiteStageRefIds.length) {
          p.stages.forEach((candidate) => {
            if (s.requisiteStageRefIds.includes(candidate.refId)) {
              upstream.push(candidate);
              upstream = upstream.concat(referenceUpstream(p, candidate));
            }
          });
        }
        return Array.from(new Set(upstream));
      }

      function referenceDownstream(
        map: Map<string | number, Array<string | number>>,
        id: string | number,
      ): Array<string | number> {
        let downstream: Array<string | number> = [];
        const children = map.get(id) || [];
        downstream = downstream.concat(children);
        children.forEach((child) => (downstream = downstream.concat(referenceDownstream(map, child))));
        return Array.from(new Set(downstream));
      }

      function childrenByRefId(p: IPipeline): Map<string | number, Array<string | number>> {
        const map = new Map<string | number, Array<string | number>>();
        p.stages.forEach((s) =>
          s.requisiteStageRefIds.forEach((parent) => map.set(parent, [...(map.get(parent) || []), s.refId])),
        );
        return map;
      }

      // Deterministic, so a failure can be reproduced
      function random(seed: number): () => number {
        let state = seed;
        return () => {
          state = (state * 1103515245 + 12345) % 2147483648;
          return state / 2147483648;
        };
      }

      function randomDag(seed: number, size: number): IPipeline {
        const next = random(seed);
        // String and number refIds, as both appear in saved pipelines
        const refIds = Array.from({ length: size }, (_, i) => (i % 2 ? String(i + 1) : i + 1));
        const stages = refIds.map((refId, i) => {
          const parents = refIds.slice(0, i).filter(() => next() < 0.35);
          // Repeated requisite ids appear in hand-edited pipelines
          if (parents.length && next() < 0.2) {
            parents.push(parents[0]);
          }
          return buildStage({ refId, requisiteStageRefIds: parents });
        });
        // Stages are not always listed in dependency order
        for (let i = stages.length - 1; i > 0; i--) {
          const j = Math.floor(next() * (i + 1));
          [stages[i], stages[j]] = [stages[j], stages[i]];
        }
        return Object.assign(buildPipeline({}), { stages });
      }

      // Each level forks into two stages that join again, as blue/green pipelines do, so the number of paths from
      // the last stage to the first is 2^levels
      function diamondChain(levels: number): IPipeline {
        const stages: IStage[] = [buildStage({ refId: 'join-0' })];
        for (let level = 1; level <= levels; level++) {
          const previous = `join-${level - 1}`;
          stages.push(buildStage({ refId: `left-${level}`, requisiteStageRefIds: [previous] }));
          stages.push(buildStage({ refId: `right-${level}`, requisiteStageRefIds: [previous] }));
          stages.push(
            buildStage({ refId: `join-${level}`, requisiteStageRefIds: [`left-${level}`, `right-${level}`] }),
          );
        }
        return Object.assign(buildPipeline({}), { stages });
      }

      it('returns the same upstream stages, in the same order, as the recursive implementation', () => {
        for (let seed = 1; seed <= 200; seed++) {
          const p = randomDag(seed, 14);
          p.stages.forEach((s) => {
            expect(PipelineConfigService.getAllUpstreamDependencies(p, s)).toEqual(referenceUpstream(p, s));
          });
        }
      });

      it('returns the same downstream stage ids as the recursive implementation', () => {
        for (let seed = 1; seed <= 200; seed++) {
          const p = randomDag(seed, 14);
          const map = childrenByRefId(p);
          p.stages.forEach((s) => {
            const downstream = PipelineConfigService.getDownstreamStageIds(map, s.refId);
            expect(new Set(downstream)).toEqual(new Set(referenceDownstream(map, s.refId)));
            expect(downstream.length).toBe(new Set(downstream).size);
          });
        }
      });

      it('visits each stage once when branches fork and join many times', () => {
        const p = diamondChain(200);
        const first = p.stages[0];
        const last = p.stages[p.stages.length - 1];
        const started = performance.now();

        const upstream = PipelineConfigService.getAllUpstreamDependencies(p, last);
        const downstream = PipelineConfigService.getDownstreamStageIds(childrenByRefId(p), first.refId);
        const candidates = PipelineConfigService.getDependencyCandidateStages(p, p.stages[1]);
        p.stages.forEach((s) => PipelineConfigService.getAllUpstreamDependencies(p, s));

        // 2^200 paths: the recursive implementations never finish
        expect(performance.now() - started).toBeLessThan(2000);
        expect(upstream.length).toBe(p.stages.length - 1);
        expect(upstream.slice(0, 3).map((s) => s.refId)).toEqual(['left-200', 'join-199', 'left-199']);
        expect(downstream.length).toBe(p.stages.length - 1);
        expect(candidates.map((s) => s.refId)).toEqual(['right-1']);
      });

      it('stops at stages that depend on each other', () => {
        a.requisiteStageRefIds = [4];
        connect(b, a);
        connect(c, b);
        connect(d, c);

        expect(PipelineConfigService.getAllUpstreamDependencies(pipeline, d)).toEqual([c, b, a]);
        expect(PipelineConfigService.getAllUpstreamDependencies(pipeline, a)).toEqual([d, c, b]);
        expect(PipelineConfigService.getDownstreamStageIds(childrenByRefId(pipeline), 1)).toEqual([2, 3, 4]);
        expect(PipelineConfigService.getDependencyCandidateStages(pipeline, b)).toEqual([]);
      });
    });
  });
});
