# Execution detail store and operation log (layers 3 and 4)

**Status**: Draft - for discussion. Nothing implemented. Split out of [execution-summary-api.md](execution-summary-api.md) (PR #8392) so that plan can stay focused on layers 1 and 2 (summary and execution details). Section numbers below keep their numbers from that plan (3.8, 4.2), so references there still resolve.

Read the parent plan's section 1.1 first: the four layers, and the rules that hold across them (bounded payloads, the execution stores metadata not detail, no new shared-storage coupling, executions form a family). This document designs the two layers that need decisions that are not ours alone (storage, retention, ownership).

| Phase | Layer | Description | Status |
|---|---|---|---|
| 7 | 3 | Detail store: metadata in the execution, detail on demand via handles (section 4.2) | Discussion |
| 8 | 4 | Operation log: persisted troubleshooting log per execution/stage/operation (section 3.8) | Design, not scheduled |

Phase 7 is informed by the parent plan's Phase 0 numbers (entity store on vs off with the summary path in place). Phase 8 supersedes the parked `kato.tasks[].history` offload described in the parent plan's section 4.1 if built.

## 3. API

### 3.8 Operation log (layer 4, design - not yet scheduled)

A persisted, scoped log of what happened during each operation of each stage, written as the execution runs and read on demand. It holds the *troubleshooting* detail that today is either lost, squeezed into stage `context` (`kato.tasks[].history`), or only visible by opening Clouddriver: for a Kubernetes deploy, the apply result and resource events; for AWS, the response message or error code; for any stage, the decisions Spinnaker made (precondition and expression evaluations, retries, skips, why a branch ran). The goal is much more granular feedback for consumers of the UI, API and MCP that does not pollute the execution or an LLM's context.

Entry model (alpha, to validate):

```json
{ "executionId": "01J...", "stageId": "s4", "operationId": "01K...", "seq": 118,
  "ts": 1760000100000, "source": "clouddriver", "kind": "event",
  "level": "WARN", "phase": "rollout",
  "message": "Deployment/nginx: 1 of 3 replicas updated",
  "data": { }, "dataRef": null }
```

- `kind`: `state` (task/operation status change), `decision` (Spinnaker chose X because Y), `request`/`response` (a cloud call, bounded), `event` (provider event, for example Kubernetes), `log` (free text). `data` is small and bounded; anything larger is stored in the layer 3 store and referenced by `dataRef`.
- `seq` is per operation and monotonic, so readers page and tail by cursor and writers append idempotently.

API (list first, then paged detail):
- `GET /pipelines/{id}/stages/{stageId}/operations` -> `[{ "operationId", "source", "kind", "status", "startTime", "endTime", "entryCount", "failure?" }]`. Metadata only.
- `GET /pipelines/{id}/stages/{stageId}/operations/{operationId}/log?cursor=&limit=&level=&kind=&phase=&order=asc|desc` -> a page of entries with `nextCursor`; `order=desc` or `sinceCursor` tails a running operation.
- `GET /pipelines/{id}/log?level=WARN,ERROR&limit=` -> the same entries across the whole execution, for "what went wrong anywhere".
- The failures endpoint (section 3.7) embeds the tail of the relevant operations' logs, so classification usually needs no second call.

Write path:
- Orca appends entries as tasks run. For Clouddriver operations, `MonitorKatoTask` already polls the task; it appends only the *new* history entries (by position) to the log rather than rewriting the whole history into the stage context on every poll. Provider-specific enrichment (Kubernetes events, cloud responses) is added by Clouddriver in the task history or pushed through the same append API; the choice is a Phase 8 design item.
- Decisions are recorded by Orca itself (preconditions, conditional stages, retries), through a small `OperationLogger` available to tasks.
- Entries are capped (per entry, per operation, per execution) with an explicit `truncated` marker; the cap is a safety limit, not a UX rule.

Storage and lifecycle (to decide):
- Candidate: an Orca-owned append-only table (in Orca's own database; no database shared across services) keyed `(execution_id, stage_id, operation_id, seq)` with `data` as a small JSON column and `dataRef` into the layer 3 store. Indexed for the two read patterns (per operation by `seq`, per execution by level). A Redis-only install needs an equivalent or a documented "not available".
- Lifetime follows the execution: deleted when the execution is deleted or ages out, by the same cleanup job. A missing or expired log reads as "unavailable", never as an error.
- **Secrets and PII**: operation output can contain credentials, tokens and personal data. Entries pass through a redaction step before persistence (reuse existing secret-masking where it exists), and `data`/`dataRef` honor the same authorization as the stage.
- **Authorization**: each operation is checked against the stage's application, not only the caller's token.
- **Cost**: write volume is one small insert per new entry (an append, not a rewrite), batched per poll. Reads never touch the stage body.

Relationship to other work:
- It **supersedes** the parked `kato.tasks[].history` offload (section 4.1): once history lives in the log, the stage keeps only status, the exception and the last status line, and the per-poll rewrite problem disappears because the log is append-only. During migration Orca can keep writing `history` to the stage behind a flag until Deck and plugins stop reading it.
- It depends on Clouddriver's task retention and read path (see `plans/2026/clouddriver-task-repository.md`): a log persisted in Orca decouples execution troubleshooting from Clouddriver task cleanup; reading live from Clouddriver cannot serve old executions.
- Other sources (Rosco bake logs, Igor/CI console output) are later providers of the same entry model, not a different mechanism.

## 4. Backend design

### 4.2 On-demand detail (layer 3) - for discussion

**Principle: store metadata, not detail.** The execution and its API responses carry *metadata about* triggers, parameters, artifacts and manifests: name, type, kind, size, a short preview, and a handle. The detail is fetched on demand through the handle. The entity store's `ref://` references approximate this, but a reference alone has no size, type or preview, so the metadata has to be recorded next to it; section 3.6 (sizes, `preview`, `previewComplete`) depends on that.

**Constraint: no new shared-storage coupling.** The entity store's backends both require every participating service to share one store: the S3 backend a bucket, the SQL backend one physical database (`SqlArtifactStoreConfiguration`: every participating service must point at the same one). Services sharing a database is an architectural pattern to reconsider long term, in favour of each service owning its data and exposing it through an API. This plan therefore does not require the entity store, and layers 3 and 4 are designed so they do not add a shared database or bucket.

**Stance: service-owned data, reached by handle.**
- Orca owns what Orca produced: trigger, parameters, expected-artifact definitions and evaluations, and the operation log (section 3.8). These can move out of the execution body into Orca-owned tables in Orca's own database, keyed by execution, with the metadata staying inline.
- Clouddriver owns manifests and operation data it produced, Rosco its bake logs, Igor CI build info. Each exposes a read API; a handle names the owner (for example `ref://<owner>/<id>`) and Gate/Orca proxy the read, applying Fiat.
- Shared blob storage (the S3 or SQL artifact store) stays an **optional** backend for operators who have and want it. It is not a requirement of any layer.

| Option | Idea | For | Against |
|---|---|---|---|
| A. Extend the entity store | More fields offloaded to `ref://` | Exists; S3/SQL backends | Shared bucket or shared database across services; no metadata without a fetch |
| B. Central detail service | One new service with metadata index and blobs | One place for authz, retention, metrics | A new service and write-path dependency; still centralizes data |
| C. Service-owned, proxied handles | Handle points at the owner (Clouddriver, Rosco, Igor); Gate/Orca proxy | No copy, no shared storage | Retention and availability differ per owner; N backends to authorize and page |
| D. Orca-owned detail tables | Orca keeps its own trigger/parameter/operation-log detail in its own database | No cross-service dependency; metadata is an in-database lookup | Larger Orca database; Redis-only installs need an equivalent |

Leaning (a discussion position, not a decision): **D for what Orca produces, C for what other services produce, A as an optional backend.**

Questions to settle: handle format and whether `ref://` is reused; retention of owner data relative to execution retention (an expired handle must read as "unavailable"); authorization for a handle that belongs to another application; whether a trigger is moved out of the execution body or only indexed; migration of existing executions (lazy, on read) and the flag/404 fallback; what a Redis-only install gets.

## 9. Open questions

- Operation log (section 3.8): persist as an Orca-owned append-only table in Orca's own database (proposed), or elsewhere? What does a Redis-only install get? Which producers write first (Orca decisions and `MonitorKatoTask`, then Clouddriver events, then Rosco/Igor)? What redaction is required before persistence, and what are the per-entry/operation/execution caps?
- On-demand detail (section 4.2): is the service-owned stance (Orca-owned tables for what Orca produces, owner-proxied handles for the rest, S3/SQL artifact store optional) acceptable, and what does a Redis-only install get? Is the trigger moved out of the execution body or only indexed? What is the long-term position on services sharing a database?

## 10. Related work

- Parent plan: [execution-summary-api.md](execution-summary-api.md) (layers 1 and 2; section 1.1 defines all four layers, section 3.9 the execution graph, section 4.1 the entity store and the parked `kato.tasks[].history` offload).
- **Clouddriver task repository** (`plans/2026/clouddriver-task-repository.md`): the operation history the stage carries today as `kato.tasks[].history` originates in Clouddriver's task store; its retention and read-path work constrains the operation log in section 3.8.
- **Artifact-store entity storage** (`kork-artifacts`): optional backend in section 4.2.
