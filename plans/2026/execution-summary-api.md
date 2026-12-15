# Execution summary API + on-demand expansion

**Status**: Proposed - for discussion. Nothing implemented. The new APIs are alpha, additive, and behind flags (off by default).

**Scope of this plan: layers 1 and 2 (summary and execution details), phases 0-6.** Layers 3 (on-demand detail store) and 4 (operation log), phases 7 and 8, are designed in a separate draft plan, [execution-detail-and-operation-log.md](execution-detail-and-operation-log.md) (PR #8590), and are not part of this PR's delivery. They appear below only as context and as links, and nothing in phases 0-6 depends on them.

This plan is the first step of a broader redo of the execution UI **and** of where execution data is stored. The target is four layers (section 1.1): a limited summary, a per-execution details page, on-demand detail for triggers/artifacts/large data, and a persisted per-execution/stage operation log for troubleshooting.

| Phase | Layer | Description | Status |
|---|---|---|---|
| 0 | - | Baseline measurement | Not started |
| 1 | 1 | Cheap wins on existing endpoints | Not started |
| 1b | 1, 2 | Prototype: the new APIs and Deck path on the projection fallback, no storage changes (section 7) | Proposed |
| 2 | 1 | Orca data model (summary column, repository API) | Not started |
| 3 | 1, 2 | New Orca/Gate API (summary, stage detail + batch, trigger + ancestry, failures) | Not started |
| 4 | 1, 2 | Deck consumption behind flag (list + execution details page) | Not started |
| 5 | 1-2 (3-4 later) | MCP tools | Not started |
| 6 | 1, 2 | Pipelines UI redesign (long-term target: section 8 option E) | Open - see section 8 |
| 7 | 3 | (Separate plan, PR #8590) Detail store | Discussion |
| 8 | 4 | (Separate plan, PR #8590) Operation log | Design, not scheduled |

Update the status table and the relevant phase section as each phase lands.

## 1. Context / problem

Findings below come from reading the code. Payload sizes are not quoted here; the only measurements so far are preliminary figures from one small instance (Phase 0), and the large-install case is still to be measured.

- Deck's 5s poll of in-flight executions uses `expand=true`: up to 30 executions with full stage context/outputs/tasks, overwriting the lighter list items. The 30s history poll uses `expand=false`; `GET /executions` (pipeline/tag filter) omits `expand`, so Gate defaults it to true.
- N+1: `mergeRunningExecutionsIntoExecutions` calls `GET /pipelines/{id}` per active execution missing from the running payload.
- Orca `expand=false` (`TaskController.groovy` `unexpandPipelineExecutions`) strips context/outputs/tasks after the full load and Jackson deserialization of every stage body. It saves wire bytes only.
- A stage body is an opaque JSON blob per stage (`pipeline_stages.body`, optionally in a compressed table), reported up to 1MB+.
- Gate re-serializes untyped `Map<String,Object>`; `GET /pipelines/{id}` has no `expand`; no stage-level GET exists.
- Parent/child: a child's trigger is persisted as a reference (`PipelineRefTrigger`: `parentExecutionId`, `parentPipelineStageId`) inside the execution body, and when pipeline refs are enabled `ExecutionMapper.convertPipelineRefTrigger` fetches the full parent execution, including its stages, for every child it loads. There is no indexed parent or child lookup; relationships are only visible by opening executions one at a time.
- MCP: `get_latest_executions` hardcodes `expand=true`; `get_pipeline_execution` always returns the full execution.
- Deck CPU: JSON-stringify change detection per execution per refresh, in-place mutation, per-card/per-marker timers, per-group guessed-height virtualization, search limited to loaded executions.

Goals: (a) in-flight and list views read a small summary whose size does not depend on what the pipeline carries; (b) stage detail, trigger parameters, artifacts, artifact evaluations and manifests load on demand; (c) Orca does less DB/CPU work, not just less network; (d) MCP/LLM clients get bounded payloads; (e) a failed execution can be diagnosed (by a person, a script or an agent) in a small, fixed number of bounded calls, without hydrating the whole execution or walking parents by hand.

The model is the four layers in section 1.1: **summary -> execution details -> on-demand data (triggers, artifacts, large payloads) -> operation log**. The summary says *where* to look (which stage failed, whether its message was truncated, how many parameters there are). Detail endpoints return *bounded, structured* evidence for exactly that place. Raw, unbounded material (cloud operation history, events, logs) lives in the paged operation log (section 3.8) and large payloads in the detail store (section 4.2); neither is inlined into a stage or a summary.

The artifact-store entity storage stays operator-enabled and is not assumed to become the default. Nothing here depends on it (section 4.1); the detail endpoints must work with it on or off.

Non-goals: changing existing endpoints' default behavior; removing the legacy Deck path in this effort; the Tasks (orchestrations) page, which is a separate initiative (see section 10). Extending the entity store to `kato.tasks[].history` is **not part of this plan's phases**; it is a separate, parked workstream (section 4.1) that this plan does not depend on.

### 1.1 Target architecture: four layers

Each layer is loaded only when a user or client asks for it, has its own bounded API, and links to the next layer instead of embedding it.

| Layer | What the user sees | API | Where the data lives |
|---|---|---|---|
| 1 Summary | A list of executions: state, stage strip, the most recent failure message | 3.1 | Execution row + stage `summary` column (section 4) |
| 2 Execution details | A per-execution page: stages, per-stage context/outputs/tasks, failures with evidence | 3.2, 3.5, 3.7, 3.9 | Stage bodies as today, read per stage |
| 3 On-demand detail | Triggers, parameters, artifacts, manifests and other large data. The execution carries *metadata* (name, type, size, preview, handle); the detail loads on demand | 3.3, 3.4, 3.6 | Owned by the service that produced it, referenced by handle (section 4.2, for discussion) |
| 4 Operation log | A scoped, persisted troubleshooting log per execution/stage/operation: cloud operation history, Kubernetes events, cloud response messages, the decisions Spinnaker made | 3.8 | An append-only log (section 3.8) |

Rules that hold across layers:
- **Bounded by construction.** Each layer's payload does not depend on what the pipeline carries. A layer points at the next one (`failedStageIds` -> failures -> operation ids; parameter -> handle) rather than embedding it.
- **The execution stores metadata, not detail.** Over time a stage keeps ids, handles, sizes, previews, counts and the last status line; trigger payloads, large artifacts and operation history live in their own layers and load on demand.
- **No new shared-storage coupling.** Each layer's data is owned by one service and reached through that service's API; no layer requires several services to share one database or bucket (section 4.2).
- **Executions form a family.** Pipelines start other pipelines; every layer is addressable per execution, and the execution graph (section 3.9) lets a view move up and down the family.
- **Same authorization everywhere** (Fiat application-read), with per-item checks where an item can belong to another application (ancestry, operations).
- **One model for every consumer.** Deck, the REST API and MCP consume the same layers, so raw troubleshooting data enters a person's screen or an LLM's context only when asked for.
- **UI alignment.** The redesigned pipelines UI (section 8, option E) is layers 1 and 2: a list, and an execution details page whose tabs map to the other layers (Stages, Failures, Parameters/Artifacts, Manifests, Operation log, JSON).
- **Sequencing.** Layers 1 and 2 need no new storage beyond the summary column and come first. Layers 3 and 4 need decisions that are not ours alone (storage, retention, ownership) and are phases 7 and 8.

## 2. Data flow: today vs proposed

```
TODAY
 Deck --5s--> Gate --> Orca --> SQL: SELECT execution body + ALL stage bodies (context/outputs/tasks)
      <-full-  <-Map-  <-Jackson full-object  (expand=true)
 Deck --30s-> same, then Orca drops context/outputs/tasks AFTER load (expand=false)
 Click card -> GET /pipelines/{id}  (entire execution, every stage)

PROPOSED
 Deck --5s/30s(since=)--> Gate --> Orca --> SQL: execution row + stage `summary` column only
      <-typed DTO,small-  <-typed-  <-ExecutionSummary
 Click stage  -> GET /pipelines/{id}/stages/{stageId}?fields=context,outputs,tasks
 Triage        -> GET /pipelines/{id}/failures?include=trigger,ancestry  (bounded evidence for failed stages)
 Deep dive     -> GET /pipelines/{id}/stages/{stageId}/operations/{opId}/log  (paged operation log; section 3.8, Phase 8, not in the first cut)
 Open parameters/artifacts popup -> GET /pipelines/{id}/trigger?fields=parameters,artifacts,evaluations
 Open artifacts tab -> GET /pipelines/{id}/artifacts   (contents via existing artifact fetch)
 Open manifests    -> GET /pipelines/{id}/stages/{stageId}/manifests (live status via existing /manifests/...)
```

## 3. API reference (alpha)

All endpoints use the same Fiat application-read authorization as their sibling endpoint. Gate flag `gate.execution-summary.enabled` and Orca flag `orca.execution-summary.enabled` (404 when off, which Deck uses to fall back).

### 3.1 List summaries

`GET /applications/{app}/pipelines/summary` (Gate) -> `GET /v2/applications/{app}/pipelines/summary` (Orca)

| Param | Type | Default | Notes |
|---|---|---|---|
| limit | int | existing `gate.execution.fetch.limit` | per pipeline config, as today |
| statuses | csv | all | e.g. `RUNNING,SUSPENDED,PAUSED,NOT_STARTED` |
| pipelineConfigIds | csv | all | |
| ids | csv | - | fetch specific executions (replaces the N+1) |
| rootOnly | bool | false | only executions that were not started by another execution (children are reached through the graph, section 3.9) |
| rootExecutionId | id | - | every execution of this application in one family (children in other applications are reached through the graph, section 3.9) |
| since | epoch ms | - | delta: executions updated after this OR still active |
| cursor | opaque | - | keyset on (buildTime,id) for paging |
| pageSize | int | 50 | max 200 |

Response `ExecutionSummaryPage`:

```json
{
  "items": [{
    "id": "01J...", "application": "myapp", "name": "deploy-prod",
    "pipelineConfigId": "a1b2...", "status": "RUNNING",
    "buildTime": 1760000000000, "startTime": 1760000001000, "endTime": null,
    "revision": 1760000042000,
    "failedStageIds": [],
    "parent": null, "rootExecutionId": "01J...",
    "canceledBy": null, "cancellationReason": null,
    "limitConcurrent": true, "keepWaitingPipelines": false, "fromTemplate": false,
    "user": "jane@example.com",
    "trigger": {
      "type": "jenkins", "user": "jane@example.com", "dryRun": false,
      "buildInfo": {"name": "build-job", "number": 412, "url": "https://ci/job/412"},
      "parameterCount": 1, "artifactCount": 1, "expectedArtifactCount": 0,
      "link": null
    },
    "stages": [{
      "id": "s1", "refId": "1", "name": "Bake", "type": "bake",
      "status": "SUCCEEDED", "startTime": 1760000001000, "endTime": 1760000100000,
      "requisiteStageRefIds": [], "parentStageId": null,
      "syntheticStageOwner": null, "initializationStage": false,
      "group": null, "comments": null, "alias": null, "cloudProvider": "aws",
      "hints": {
        "accounts": ["prod"], "accountCount": 1,
        "labelLines": ["Bake ami-0abc"],
        "failureMessage": null,
        "failureMessageTruncated": false, "childExecutionId": null,
        "artifactCount": 1, "manifestCount": 0,
        "requiredArtifactCount": 2, "unresolvedArtifactCount": 0
      }
    }]
  }],
  "nextCursor": null,
  "serverTime": 1760000050000
}
```

Rules:
- No stage `context`/`outputs`/`tasks`.
- **No trigger parameter values, artifacts, expected-artifact definitions or artifact evaluations (`resolvedExpectedArtifacts`, `boundArtifacts`) in the summary at all.** Only counts. Pipelines are seen with thousands of parameters, or with a handful of parameters holding entire manifests, and with large artifact payloads; a cap that truncates still ships a variable amount of data and still makes the UI render it. The data is loaded on demand from section 3.6 instead.
- `trigger.buildInfo` is limited to `name`, `number` and `url` (each length-capped); the rest of CI build info (SCM lists, test results) is detail.
- `hints` is a fixed, typed set of built-in fields: no free-form map and no plugin-supplied keys in the first cut. Each field has its own limit, enforced once and centrally when the hints are written, so no builder can exceed it: `failureMessage` is the first line of the failure, at most 256 characters (ellipsis if cut); `labelLines` at most 3 lines of 120 characters; `accounts` at most 10 entries plus `accountCount`; `serverGroups` at most 10 `region/name` entries plus `serverGroupCount` (added during implementation, see section 9); `waitSeconds` on wait stages; everything else is an id or a count. Values are built only from known `context`/`outputs` fields, never copied wholesale. The limits are starting points to be tuned from Phase 0 fixtures.
- The trigger carries no `parentExecution`; the top-level `parent` (below) replaces it and is id, application, stage and relation only. Walking up the chain is done by the graph (section 3.9) or `ancestry` on the trigger endpoint (section 3.6), not by the summary.
- `failedStageIds` lists every stage in `TERMINAL`, `STOPPED` (when it caused the failure) or `FAILED_CONTINUE`, in execution order, so a client knows which stages to drill into without scanning the list. It is a list of ids only.
- `failureMessage` is a *pointer*, not evidence: it is one clamped line (above), and `failureMessageTruncated` tells a client when the real message needs a detail call (section 3.7). There is no size field. Classification that needs the full exception, `kato.tasks` or `preconditions` content must use section 3.7.
- `parent` is `{executionId, application, stageId, relation}` (`relation` is `stage` for a Pipeline stage and `trigger` for a pipeline-completion trigger) or null; `rootExecutionId` is the top of the family. Both are recorded once at creation (section 3.9). A pipeline stage's `hints.childExecutionId` names the child it started.
- The size of an item therefore depends on stage count, not on pipeline content.
- ETag `W/"<maxRevision>-<count>"` supported; `If-None-Match` -> 304.

Delta semantics: the client sends the previous `serverTime` minus ~5s overlap; a periodic full refresh (~5 min) reconciles deletions.

### 3.2 Stage detail

`GET /pipelines/{id}/stages/{stageId}?fields=context,outputs,tasks` (default: all three). 404 if the stage does not belong to the execution; 403 per application permission. Replaces whole-execution hydration.

Batch form: `GET /pipelines/{id}/stages?status=TERMINAL,FAILED_CONTINUE&fields=context,outputs,tasks&maxBytes=...` returns the detail of every stage matching the filter (`status`, optional `stageIds`, `type`) in one call. `status=failed` is shorthand for the same set as `failedStageIds` (`TERMINAL`, `STOPPED` when it caused the failure, `FAILED_CONTINUE`). Each stage entry carries `truncated` and `size` when `maxBytes` (default operational cap) cuts it, so a caller knows to fetch that stage individually. The filter runs on the stage `summary` column (section 4), so only matching stage bodies are read.

Both forms take `resolveReferences=true|false` (default `false`). With the entity store on, the default returns `ref://` entries as stored; `true` resolves them server-side through the artifact fetch path (so its authorization and URL restrictions apply) and is intended for non-Deck clients (MCP, scripts) that cannot resolve references themselves. Resolution is bounded by the same `maxBytes`.

### 3.3 Artifacts

- `GET /pipelines/{id}/artifacts` and `GET /pipelines/{id}/stages/{stageId}/artifacts` -> `[{ "stageId", "kind": "trigger|resolvedExpected|stageOutput", "name", "type", "reference", "sizeBytes?" }]` (list only).
- Contents: no new endpoint; the UI calls the existing artifact fetch path (own authz/URL restrictions) when the user expands one artifact.
- **Roles and grouping (issue #6868).** Each entry also carries `role`: `input` (given to the pipeline by the trigger), `consumed` (a stage's bound expected artifact, the thing it will deploy or use), `produced` (a stage output) or `deployed` (an image or manifest a stage rolled out, from deployment details). The response is grouped by `stageId`, with the trigger as its own group, so a view answers "what goes into this pipeline, what does each stage use, what does each make, what ended up deployed". `deployed` closes the gap in #6868 where the deployed artifact name is not shown for manual runs or linked pipelines, because it no longer depends on the artifact having come from the trigger.
- **Descriptions by type.** Each entry has the same metadata (`name`, `type`, `version`, `reference`, `sizeBytes?`) plus a short `description` produced per artifact type (for example a docker image's registry and tag, a git repo's branch and commit, a Kubernetes manifest's kind and name). The detail behind an entry (the manifest body, the full metadata map, a rendered diff) is fetched on demand through the existing artifact path or the owning service's read API (section 4.2), never inline.
- **Summary hint.** Rows carry only counts (`trigger.artifactCount`, `hints.artifactCount`) so tabs can say "Artifacts (3)" without a fetch; a one or two entry `labelLines` hint (for example the deployed image tag) is a possible later addition, with the same limits as other hints.
- **What a stage needs to run.** Each stage group also lists the expected artifacts the stage requires (from `requiredArtifactIds`, `manifestArtifactId`, `inputArtifacts`), as `consumed` when something resolved them and `required` (with the expected artifact's match, for example a file path) when nothing did. The summary carries `hints.requiredArtifactCount` and `hints.unresolvedArtifactCount`, computed from known context keys and the execution's resolved expected artifacts, so a row, the graph or the timeline can flag a stage that is blocked on an artifact without loading the execution. Stage types that declare requirements under other keys have zero counts until a builder is added for them.
- Pipeline inputs are treated like any other large data: `trigger.parameterCount` in the summary, name, size and preview from section 3.6, the value only on expand.

### 3.4 Manifests

- `GET /pipelines/{id}/stages/{stageId}/manifests` -> `[{ "account", "location", "name", "kind", "manifestUri?" }]`. Live status stays on the existing `/manifests/{account}/{location}/{name}`; Deck fetches only for the visible/expanded stage and does not re-fetch on every app refresh.

### 3.5 Changes to existing endpoints (compatible)

- Gate+Orca `GET /pipelines/{id}`: optional `expand` (default `true`).
- Deck sends `expand=false` on `GET /executions` with `pipelineConfigIds`.
- MCP: see section 6.

### 3.6 Trigger detail (parameters, artifacts, evaluations)

`GET /pipelines/{id}/trigger?fields=parameters,artifacts,expectedArtifacts,evaluations` (default: none; the caller asks for what the open popup needs).

- `parameters`: always metadata, never values, by one rule for every parameter regardless of size (the same shape of idea as the entity store: name, type, size, a handle, content on request). Pageable (`offset`/`limit`, default 100) and sortable by name or size, so a trigger with thousands of parameters does not arrive at once and the large ones are easy to find.

  | Field | Meaning |
  |---|---|
  | `name` | parameter name |
  | `valueSize` | size of the value in bytes |
  | `preview` | the first N characters (default 128, configurable), flattened to one line |
  | `previewComplete` | true when the value fits in the preview, so the preview is the whole value and no fetch is needed |
  | `valueType` | source JSON type: string, number, boolean, object, array, null (non-strings are serialized to text) |
  | `shape` (optional) | cheap prefix checks only (starts with `{` or `[`, contains `${`); no parsing |

  The full value is fetched by `GET /pipelines/{id}/trigger/parameters/{name}` only when the user opens a parameter whose `previewComplete` is false. This covers both thousands of small parameters and the few parameters whose values are entire manifests. There is no size threshold that changes behavior; the only limit is an operational safety limit on response size, not a UX rule. Candidate extra metadata, not in the first cut: a `sha256` to recognize identical values across executions without loading them.
- `parameters.names=asset_type,target_environment` (or `parameters.prefix=`) restricts the listing to the named parameters, so a caller that needs a few known values as metadata gets exactly those in one call. Values whose `previewComplete` is true come back whole, which is the common case for short identifiers; only a longer value needs the per-parameter fetch. Names that do not exist are returned in `missing`, not as an error.
- `ancestry=true&depth=N` (default depth 5, max 10) returns the chain of parent executions (the same upward walk, per-hop authorization and bounds as the execution graph in section 3.9; the graph is for structure and status, ancestry for trigger metadata): `[{ "executionId", "application", "pipelineName", "trigger": { ...the same `fields`/`parameters.names` selection... } }]`, nearest parent first. This replaces the client walking `parentExecution.trigger` one call at a time for values that are not forwarded to child pipelines. Each hop is authorized against *its own application* (parents can live in another application); a hop the caller cannot read is returned as `{ "executionId", "denied": true }` and the walk stops there. A cycle or a missing parent ends the chain with `truncated: "cycle" | "missing" | "depth"`.
- `artifacts` and `expectedArtifacts`: references only, same shape as section 3.3 (name, type, reference or `ref://` URI, `sizeBytes?`). Contents use the existing artifact fetch.
- `evaluations`: for each expected artifact, whether and what it matched or resolved to (`resolvedExpectedArtifacts`/`boundArtifacts`), as references, not contents.
- Same Fiat application-read authorization as `GET /pipelines/{id}`; an execution without these fields returns empty lists, not 404.

Deck shows these in a popup (or similar) opened from the row's "Parameters/Artifacts" affordance, which today renders them inline on the card. The row itself shows only the counts from the summary.

### 3.7 Failure detail

`GET /pipelines/{id}/failures` returns bounded, structured evidence for every failed stage in one call. It is the endpoint a human triage view, a script or an LLM uses first. Query parameters:

| Param | Default | Notes |
|---|---|---|
| `status` | `failed` | stage statuses to include (`TERMINAL`, `STOPPED`, `FAILED_CONTINUE`); `FAILED_CONTINUE` is included by default because it hides real failures |
| `include` | - | csv of `trigger`, `ancestry`: embed section 3.6 data so classification needs no further call |
| `parameters.names` | - | passed to the trigger section (and to each ancestry hop) |
| `depth` | 5 | ancestry depth |
| `follow` | - | `children`: when a failed stage is a Pipeline stage, follow it into the failed child execution and return the deepest failure as `rootCause: {executionId, stageId, ...}` (bounded by `depth` and the response budget). The parent's own message is usually just "child pipeline failed" |
| `maxBytes` | operational default | hard cap on the whole response |

```json
{
  "executionId": "01J...", "status": "TERMINAL",
  "failures": [{
    "stageId": "s4", "refId": "4", "name": "Deploy", "type": "deployManifest",
    "status": "TERMINAL", "failedAt": 1760000100000, "cloudProvider": "kubernetes",
    "account": "prod",
    "exception": { "message": "...", "source": "context.exception", "size": 9120, "truncated": false },
    "operations": [{
      "taskId": "01K...", "status": "TERMINAL",
      "exception": { "message": "...", "size": 640, "truncated": false },
      "lastEntries": ["...", "..."], "entryCount": 212, "log": "/pipelines/01J.../stages/s4/operations/01K.../log"
    }],
    "preconditions": [{ "type": "expression", "failureMessage": "...", "context": { } }],
    "details": "/pipelines/01J.../stages/s4?fields=context,outputs,tasks"
  }],
  "trigger": { },
  "ancestry": [ ],
  "truncated": false
}
```

Rules:
- Bounded by construction: a per-stage budget and a response budget (`maxBytes`). Anything cut carries `size` and `truncated: true`, and `details` points at the exact stage call (or the operation log call, section 3.8) that returns the rest. Content is chosen by priority (exception, then operation exceptions, then precondition failures, then the tail of the operation log) so the budget goes to what classifies a failure first.
- `operations[].lastEntries` is the tail of the operation's log (a small fixed count, `WARN`/`ERROR` first), never the whole log. `entryCount` says how much exists and `log` is the paged call (section 3.8, layer 4). Until the operation log exists (Phase 8), it is filled from the tail of `kato.tasks[].history` and `log` is omitted.
- The extraction is a read-time **`FailureDetailContributor`** in orca-core (section 4); the first cut ships built-in extractors only and a plugin registration SPI follows when a plugin needs it. Defaults know `context.exception`, `kato.tasks[]` (`exception`, `status`, `history`) and `preconditions` (exact field shapes to be confirmed against `FailedStageExecution` and the precondition tasks in Phase 2). Without a contributor for a stage type the fallback is the generic `exception` plus the `details` link.
- Because it reads the stage body only for the failed stages, the cost scales with failures, not stage count. With the entity store on, the contributor sees resolved values for the fields it extracts (it resolves references itself, bounded by the same budget), so a failure is not reduced to an opaque `ref://`.
- Same Fiat application-read authorization as `GET /pipelines/{id}`.

### 3.8 Operation log (layer 4) - separate plan

The persisted, scoped troubleshooting log per execution/stage/operation is designed in [execution-detail-and-operation-log.md](execution-detail-and-operation-log.md) (Phase 8, not scheduled). This plan depends on it only through the optional `log`/`entryCount`/`lastEntries` fields of the failures endpoint (section 3.7), which degrade to the `kato.tasks[].history` tail until it exists.

### 3.9 Execution graph (parent/child pipelines)

Pipelines routinely start other pipelines. A Pipeline stage starts a child (the stage's context holds the child `executionId`; the child's trigger holds `parentExecutionId` and `parentPipelineStageId`), and a pipeline-completion trigger starts an execution that has a parent but no stage (`parentPipelineStageId` is null). Debugging needs the family in both directions: **up** ("what started this, with which inputs?") and **down** ("what did this start, and which child actually failed?"), without opening each execution.

**Data model.** The execution row gets indexed, nullable `parent_execution_id`, `parent_stage_id` and `root_execution_id`, written once when the execution is created (root = the parent's root, or itself). Old rows have NULL and fall back to parsing the trigger; no mandatory backfill. A Pipeline stage's summary hint `childExecutionId` is written when the child starts, so going down from a stage is a lookup and going down from an execution is an indexed query on `parent_execution_id`. Reads never hydrate the parent execution: this removes the `convertPipelineRefTrigger` parent fetch from list and summary paths.

**Endpoint.** `GET /pipelines/{id}/graph?direction=up|down|both&depth=3&maxNodes=100`

```json
{
  "focus": "01J...", "rootExecutionId": "01A...",
  "nodes": [{
    "executionId": "01J...", "application": "myapp", "pipelineName": "deploy-prod",
    "pipelineConfigId": "a1b2...", "status": "TERMINAL",
    "startTime": 1760000001000, "endTime": 1760000100000,
    "parentExecutionId": "01A...", "parentStageId": "s2", "relation": "stage",
    "failedStageIds": ["s4"], "childCount": 3, "failedChildCount": 1
  }],
  "truncated": null
}
```

Rules:
- Bounded: `depth` and `maxNodes` (per level, with the number of nodes cut). `truncated` is `depth`, `maxNodes`, `cycle` or `missing`; a deleted parent is a `missing` node, not an error. The traversal guards against cycles even though they should not occur.
- Down uses `parent_execution_id` in batches per level (index-scoped, never scan-then-filter); `childCount`/`failedChildCount` come from an indexed aggregate.
- **Each node is authorized against its own application** (children and parents can live in other applications). A node the caller cannot read is returned as `{ "executionId", "denied": true }` and not traversed.
- Status is each execution's own; the family's rollup is `failedChildCount`/`childCount` per node plus `failures?follow=children` (section 3.7) for the root cause.

**In the UI** (section 8, option E): the details page shows the upward chain as a breadcrumb ("started by A > B") and a Related tab with the downward tree and rollup badges; in the list, children nest under their parent (collapsed) and `rootOnly` hides them from the top level; a Pipeline stage shows the child's status inline and expands into the child's stages lazily; a failed family offers "go to root cause". Deep links address any node.

## 4. Backend design

**Orca persistence.** Add a nullable `summary` JSON column to the stage tables (plus compressed-table variants where applicable) via Liquibase, following the existing MySQL/Postgres/MariaDB changelog patterns; written in the same statement as `body`. A NULL `summary` (old rows) falls back to parse-and-project; no mandatory backfill. Add an indexed, DB-assigned `updated_at`/revision on the execution row for `since` and ETag (reuse an existing column if one fits - check first). Cost to measure: write amplification and index cost.

**Repository API** (`ExecutionRepository`): `retrieveSummariesForApplication(app, criteria)` and `retrieveStage(executionId, stageId)` as default methods (full-load + project fallback) so `InMemoryExecutionRepository`, `DualExecutionRepository` and plugin repositories keep working. Models `ExecutionSummary`/`StageSummary` in orca-core. The SQL query must be index-scoped (application/status/config_id) and never scan-then-filter (see CODE_STYLE.md). Redis: HMGET only the needed fields. One shared contract test for SQL and Redis.

**Hints.** Orca writes a fixed, typed set of `hints` when a stage is persisted, using built-in builders per stage type: deployment-target accounts (today Deck's `accountExtractor` reads `context.clusters`/`credentials`), label lines (jenkins/travis/bake read context/outputs today), the clamped failure message, `childExecutionId` for Pipeline stages, artifact/manifest counts. Limits are enforced centrally (section 3.1). Stage types without a builder, including plugin stages, get no hints and Deck lazily hydrates the stage. A plugin registration SPI (`StageSummaryContributor`) is deliberately deferred: it adds a contract, tests and drift risk for a need that is not yet shown, and can be added later without changing the response shape.

**Failure SPI.** A second contributor, `FailureDetailContributor`, extracts the bounded failure evidence for section 3.7 from a stage body at *read* time (it is only invoked for failed stages, so it adds no write cost). It is separate from the hints builders on purpose: hints are tiny and computed on every write; failure evidence is larger, computed rarely, and may need to resolve entity-store references. Both are internal to orca-core in the first cut; a plugin registration SPI is added for either when a plugin needs it.

**Family columns.** `parent_execution_id`, `parent_stage_id`, `root_execution_id` on the execution table via Liquibase (indexed; section 3.9), set at creation; the Redis repository needs an equivalent index or reports the graph as unavailable. Cost to measure: the write is once per execution, and the index is on a column that is NULL for most rows.

**Gate.** Typed DTOs instead of `Map`, same Fiat annotations, ETag pass-through.

**Alternatives considered for the SQL projection:** (A) load the full body, drop fields in Java (no DB/CPU saving); (B) `readTree` + drop (cheaper, still a full read); (C) SQL JSON functions (dialect-specific, unusable with compressed bodies); (D/E) summary column (chosen). Only (D/E) avoids reading the body at all.

### 4.1 Interaction with the artifact-store entity storage

The existing entity storage in `kork-artifacts` (`artifactstore/entities`, README there) replaces manifests and artifacts in stage context with `remote/map/base64` / `remote/base64` references (`ref://...`) at serialization time, and Deck resolves some of them on demand (`core/src/manifest/storedManifest.ts`, used by `ManifestYaml`, and the `deployManifest` forms and status panels in the `kubernetes` and `cloudrun` packages). It is operator-enabled and already shrinks stored execution size.

How this plan relates to it:

- **Orthogonal, no dependency.** The summary is bounded by construction (section 3.1 rules), so it must not rely on the entity store being enabled. The entity store reduces what Orca persists and loads; the summary column is what stops Orca reading the body for list requests. They solve different problems and compose.
- **Not assumed default on.** Whether the entity store becomes the default is deliberately left open, and not only because of payload size. Both of its backends require every participating service to share one store: the S3 backend a bucket, the SQL backend the same physical database (`SqlArtifactStoreConfiguration` states that every participating service must point at the same one). Sharing a database across services is a pattern worth reconsidering long term (section 4.2), and a default-on entity store would make it a requirement for every install, including those with no object storage. In addition, once the summary API removes the heavy payloads from the polling path, the entity store may matter less, and that should be judged from Phase 0 numbers (entity store on vs off, below) rather than assumed. Where it is on, detail endpoints return references unless asked to resolve them (`resolveReferences`, section 3.2) and the failure contributor resolves what it needs (section 3.7). The summary stays bounded without it. Every endpoint above must be tested with it on and off.
- **Offloading `kato.tasks[].history` is a separate workstream (parked, needs investigation)**, not a phase of this plan and not scheduled by it. It is a promising candidate but its share is not established: in the preliminary data (one small instance) `history` was about 79 KB of a 118 KB `deployManifest` `kato.tasks` entry, the largest remaining single item but about 14% of that instance's 567 KB payload, and the large-install share is unmeasured (Phase 0 fixtures will show it). The notes below are findings to carry into that workstream, not commitments. It is written by `MonitorKatoTask` (the `history` key in the `kato.tasks` entry) and, from what was checked while writing this plan, is not read by Orca logic. Deck's only reader is the fallback in `orchestratedItem.transformer.ts` (`getOrchestrationExceptionMessage`), which uses `exception.message` when present and otherwise the *last history step's* `status`. Constraints the PR has to respect:
  - **Keep the failure summary inline.** `exception` stays inline, and the last history line is kept inline (for example `lastStatus`, or the last N lines), so Deck's fallback and section 3.7 keep working without resolving anything.
  - **Offload only once the operation is terminal.** `MonitorKatoTask` rewrites the `kato.tasks` entry (including `history`) on every poll while running. The store is content-addressed, so offloading a running task's growing history would write a new blob per poll. A terminal task's history is final, so it is stored once.
  - **Handler shape.** `ManifestMapStorageHandler` matches a map by manifest keys; `history` is a list under a task map (`id`, `status`, `history`, `resultObjects`, `outputs`), and `ExpandToMapHandler` expands `remote/map/base64` maps. The PR needs either a property/map handler keyed on a `kato.tasks[]` entry that stores `history` as a `remote/map/base64` wrapper (`{"entries": [...]}`) or a new type; confirm which against `EntityHelper` and the deserializer hooks.
  - **Consumers.** Verify Orca expression functions that read `kato.tasks` (for example `JarDiffsTask`, the CloudFoundry service-key function, `MonitorPipelineTask`, `DeployedServerGroupsExpressionFunctionProvider`) only use `resultObjects`/`exception`, not `history`; with `aggressiveExpansion=false` any access through SpEL expands lazily anyway. Check plugins and Deck execution-details components that render task history.
  - **Retention.** References are only as durable as the artifact store's lifecycle for the application. Document that an expired reference must degrade to "history unavailable", not an error.
  - **Rollout.** Behind its own property (default off), with a size-regression test for a terminal `deployManifest` task.
  If layer 4 (the operation log, section 3.8) is built it supersedes this workstream: history moves to the append-only log and the stage keeps only status, exception and the last status line.
- **Stage detail returns references.** On installs with the entity store on, section 3.2 returns references inside `context`/`outputs`. Deck needs one shared helper that resolves references when a detail view is opened (generalizing `resolveStoredManifests`), so the raw JSON and execution-details views stop showing opaque `ref://` entries. This is an explicit Deck work item (section 5). References must be fetched through the existing artifact fetch path so its authorization applies.
- **Failure evidence ordering.** The failure contributor runs at read time, after offload, so it must resolve references for the fields it extracts (bounded by the response budget). A contract test covers a failed `deployManifest` stage with the entity store on and off returning the same failure evidence.
- **Hint ordering.** The hints builder runs on the in-memory stage before the serializer hooks replace values with references. A hint that read manifest fields after offload would only see the reference's small `metadata` (kind, name, namespace). A contract test covers a stage with the entity store on and off producing the same hints.
- **Verify before relying on it.** Confirm in `ArtifactDeserializer` and the Orca wiring that serving a stage does not re-expand references (the demo instance returns references from `GET /applications/{app}/pipelines?expand=true`, but that is one observation).

### 4.2 On-demand detail (layer 3) - separate plan

Metadata-in-the-execution, detail-by-handle storage (principle, no new shared-storage coupling, service-owned data, options A-D) is designed in [execution-detail-and-operation-log.md](execution-detail-and-operation-log.md) (Phase 7, discussion). Nothing in phases 0-6 depends on it; section 3.6 only needs the parameter metadata (sizes, `preview`, `previewComplete`), which phase 1b/2 can compute without a new store.

## 5. Deck consumption

Behind `SETTINGS.feature.executionSummary`, falling back to the legacy path on 404.

- One summary datasource replaces `executions` + `runningExecutions`: 30s base poll with `since`, 5s only while running executions exist and the tab is visible, nothing in hidden tabs.
- Id-keyed immutable store with revision-based change detection (removes stringify diffing).
- `ExecutionsTransformer` prefers `stage.hints`.
- Per-stage hydration stored separately from list items so polls cannot wipe it.
- Lazy artifacts/manifests; a single shared ticker for durations; remove the N+1.
- Trigger parameters, artifacts and evaluations move out of the card into an on-demand popup (section 3.6): list names and sizes first, fetch a large value only when it is expanded, page long parameter lists.
- One shared "resolve references on view" helper for stage detail, generalizing `resolveStoredManifests` (section 4.1), so raw JSON and execution-details views resolve entity-store references instead of showing `ref://` entries.
- A dedicated, deep-linkable **execution details page** (layer 2) replaces the per-card inline expansion: it loads the execution summary first, then each tab on open (Stages -> stage detail, Failures, Parameters/Artifacts and Manifests from layer 3, Operation log from layer 4, JSON). Cards in the list stay summary-only.
- Parent/child (section 3.9): a breadcrumb for the upward chain, a Related tab for the downward tree, nested rows in the list, and child status inline on Pipeline stages, all from the graph endpoint and `parent`/`childExecutionId` in the summary, never by loading each execution.
- A failure panel (inline expansion or detail pane) loads `GET /pipelines/{id}/failures` when a failed row is opened, instead of hydrating stages one by one; `failedStageIds` and `failureMessageTruncated` from the summary decide whether the one-line `hints.failureMessage` is enough.
- A paged, polled list datasource and a lazy JSON viewer will be extracted as shared Deck primitives only if that turns out to be natural while building this; the Tasks page (section 10) is a separate initiative and is not a reason to design for it up front.

## 6. MCP

- `get_latest_executions`: summary by default, optional `includeStages`.
- `get_pipeline_execution`: `view=summary|full`, `stageId`.
- New `get_stage_details` (`fields`, size cap with truncation notice, `resolveReferences`), including the batch form (`status=failed`).
- `get_failed_stages` (exists today) is backed by `GET /pipelines/{id}/failures` rather than hydrating the full execution, and takes `include=trigger,ancestry` and `parameters.names` so a classifier gets the failure evidence and the metadata it needs (for example `asset_type`, `target_environment`, which are not forwarded to child pipelines) in one call.
- `get_execution_graph` (section 3.9): the parent/child family of an execution (up, down or both) with status, so an agent finds the root cause without walking executions by hand; `get_failed_stages` can pass `follow=children`.
- Layer 4 (later): `get_operation_log` (paged, section 3.8) so an agent can read as much of one operation's log as it needs without it entering context by default. The MCP tools mirror the layers: summary (1), execution/stage/failure detail (2), trigger and artifact handles (3), operation log (4).
- Manual-judgment tools: summary list, then detail only for pending MJ stages.

## 7. Phases

- **0 Baseline:** fixtures (50 executions x ~20 stages; 10 in-flight with 1MB+ bodies; k8s manifest-heavy); Orca/Gate/Deck metrics; acceptance table (e.g. 5s poll < 50KB for 30 running executions). Additions:
  - **Large-scale fixture:** 50+ pipelines, 50-stage executions, manifest-heavy stages, triggers with thousands of parameters, triggers with a few parameters whose values are entire manifests, parameters in mixed formats (JSON, YAML, raw strings, escaped or double-encoded JSON, values containing SpEL), large artifact lists with embedded manifests, and artifact evaluations (`resolvedExpectedArtifacts`/`boundArtifacts`). Measure the 5s running poll and the 30s list, per `expand` value and summary vs legacy, on the wire (gzip) and decoded, plus Orca time/DB rows and Deck main-thread time (parse, `stringVal`, transform, render).
  - **Entity store on vs off:** run every fixture with `artifact-store` enabled and disabled to quantify its effect on stored size, Orca load/parse time and response size, and to confirm references are not re-expanded when stages are served (section 4.1). Also measure the entity store's *incremental* benefit once the summary path is in place (summary on, entity store on vs off): this is the number that decides whether making it the default is worth pursuing.
  - **Preliminary data (one small instance, 2026-11-09, `demo` app, entity store on):** 13 executions / 96 stages, `limit=30&expand=true` = 567 KB decoded vs 48 KB with `expand=false` for 12 executions (about 10x, gzip about 8x on both); stage `context` 62%, `tasks` 21.5%, `outputs` 6.6%, with 166 `remote/map/base64` references already in the payload. The largest remaining item was Clouddriver `kato.tasks` (118 KB for `deployManifest`, about 79 KB of it `history`). Latency differed by only 10-15 ms at this size, so the cost here is client CPU and bytes, not Orca time; this does not yet reproduce the slowness seen on large installs, which is what the large-scale fixture is for.
- **1 Cheap wins:** Deck running poll -> `expand=false` with a non-clobbering merge; `expand=false` on `/executions`; remove the N+1; stop hydrating the full parent execution when loading a child for list reads (`ExecutionMapper.convertPipelineRefTrigger`); `expand` on `GET /pipelines/{id}`; verify compression Orca->Gate->client; MCP `expand` default false; Redis stage-field skipping; benchmark `optimizeExecutionRetrieval`.
- **1b Prototype on the projection fallback (no storage changes):** build the new API surface and the Deck path before any persistence work, so the experience can be used and iterated on early. Orca implements the `ExecutionRepository` default methods (section 4: full load, then project) and computes summaries, hints, `failures`, trigger detail and the graph inline from the existing data; the graph parses the trigger instead of using the family columns. Gate and Deck use the same typed DTOs, flags and 404 fallback as the final design, with the Deck path disabled by default (`feature.executionSummary`). Because the response contract does not change, Phase 2 later swaps the fallback for the summary column and family columns without touching Gate or Deck.
  - **What it gives:** the new list, details page, failure panel and MCP tools usable on real installs; the response shapes, hint limits and failure budgets tuned from real data; a measured baseline for Phase 0 (fallback vs legacy).
  - **What it does not give:** Orca still loads the full bodies from the database and now also computes the projection, so Orca DB and CPU cost per request are no better than today and may be somewhat higher, and `parentExecution` hydration stays until the cheap win in phase 1 lands. The win is the user's: the payload the browser and agents receive, and the Deck work, shrink drastically. That is worth shipping on its own, as long as it is not described as an Orca performance fix and Orca's added cost is measured (Phase 0).
  - **Guardrails:** alpha endpoints, off by default, marked prototype in the response docs; cache nothing that outlives the request so there is nothing to migrate; add a request-level cap (page size and `maxBytes`) so a prototype call cannot load more than the legacy call would; the contract tests written here become the Phase 2 contract suite (summary == projection of full).
- **Separate workstream (not a phase here): `kato.tasks[].history` offload** (section 4.1). Parked pending investigation; Phase 0 should record the `history` share of stage size on the large fixtures so the decision is based on numbers. If it proceeds it makes stage detail cheaper but nothing in phases 1-5 depends on it.
- **2-5** (phase 2 Orca model, phase 3 API, phase 4 Deck, phase 5 MCP): Orca model + API (summary, stage detail incl. batch/`status=failed`, trigger detail incl. `parameters.names` and `ancestry`, `failures`, execution graph and the `parent_execution_id`/`root_execution_id` columns), **4** Deck, **5** MCP, as above. The failures endpoint and ancestry can ship before the summary list if the triage use case is the first consumer: they only need `retrieveStage` and the stage `summary` status, not the list query.
- **7 On-demand detail (layer 3)** and **8 Operation log (layer 4)**: designed in [execution-detail-and-operation-log.md](execution-detail-and-operation-log.md); not part of this plan's delivery.
- **Tests:** SQL (MySQL/Postgres testcontainers) + Redis contract suite (summary == projection of full, `since`, cursor stability, NULL-summary fallback, compressed tables, hint limits enforced centrally (first-line clamp, ellipsis, entry counts) with no hint exceeding its limit, hints identical with the entity store on and off, summary size independent of trigger parameter/artifact volume, trigger detail paging, preview/previewComplete behavior and on-demand value fetch; failure fixtures: a long `context.exception` (truncation flags set, full text via `failures`), failures only in `kato.tasks` and only in `preconditions`, a `FAILED_CONTINUE` stage, `failedStageIds` ordering, `failures` response never exceeding `maxBytes`; ancestry: nested parents across applications, a hop the caller cannot read, a cycle, depth cap; graph: a parent with fan-out hitting `maxNodes`, a deleted parent, `stage` versus `trigger` relation, `rootOnly` and `rootExecutionId` filters, a three-level family with a failure in the grandchild and `follow=children` returning it as `rootCause`, NULL family columns on old rows; `parameters.names` with missing names; entity store on/off equivalence for stage detail with `resolveReferences`); Gate authz (403, 304, headers); Deck merge/Profiler tests; payload-size regression tests with large fixtures; end-to-end flag on/off comparison against Phase 0.
- **Risks:** plugin and unknown stage types have no hints (lazy hydration; the plugin SPI is deferred until needed); write amplification; online DDL on big stage tables; clock skew for `since` (DB-assigned time + overlap); authz regressions on new endpoints (ancestry crosses applications, so each hop is its own check); Deck/Gate/Orca version skew (flag + 404 fallback); failure contributors that drift from the real failure shapes of plugin stages (generic `exception` + `details` fallback); an expired entity-store reference or a cleaned-up Clouddriver task must read as "unavailable", not an error; offloading `history` while a task is still running would write a blob per poll (offload only terminal tasks).

## 8. Pipelines UI - for broad discussion (no decision)

Current pain: variable-height cards; the stage marker bar conveys little without hover/click; detail is embedded in the card; no real pagination; search only sees loaded executions; grouping/filtering is hard to follow; failures and "what needs me" are hard to spot.

The wireframes below are ASCII, drawn from a screenshot of the current UI (the `demo` application). They are wireframes of proposals, not screenshots of built UI.

**Current layout**

```
+ SPINNAKER  Search Projects Applications Pipeline Templates         user v  [Search] +
+--------+---------------------+--------------------------------------------------------+
| demo   | Filters       [<<]  | [+][-] Group by [Pipeline v] Show [2] executions per    |
|PIPELINES| [Search by field]? |   pipeline  [x] stage durations   [Create][Configure][Start Manual Exec]
|CANARY.. | PIPELINES          | v [K8S-NAMESPACE-PROD] Deployment    Trigger:enabled  Configure  Start Manual
|CLUSTERS | [ ] Deployment     |   +----------------------------------------------------------------+
|LOAD BAL | [ ] Run curl..     |   | MANUAL START   |00:01|00:07|00:07|00:06|05:26|05:03|..|00:07|  |
|FIREWALLS| [ ] Simple         |   | jason@..       |=====================================|  Dur 05:42 |
|KUBERNETES [ ] canary show    |   | 3 days ago     Status: SUCCEEDED              [retry][trash]|
|FUNCTIONS| [ ] Bake Manifest  |   | > View All Parameters/Artifacts (1/1)                          |
|TASKS    | [ ] Test[example]  |   | > Execution Details                                            |
|CONFIG   | [Reorder Pipelines]|   +----------------------------------------------------------------+
|         | STATUS             |   | MANUAL START   |00:00|00:07|00:07|00:06|[red 00:00]|05:00|- - - -| TERMINAL
|         | [ ] Running        | > Run curl on demo   (collapsed group; one header row each)
|         | [ ] Awaiting Judg. | > Simple   > canary show   v Bake Manifest Example ...
|         | [ ] Terminal ...   |
+--------+---------------------+--------------------------------------------------------+
```

What this makes concrete (each card repeats it every row): a long stage bar where each segment shows only a duration (no stage name until hover), a second "Status: X / Duration: Y" line, a left trigger block ("MANUAL START / user / age"), two disclosure links per card, and per-card retry/delete icons. A failed stage is identifiable only by a red segment. Collapsed groups hide everything, including a pipeline that is currently failing. Filters (status and pipeline checkboxes) are a long left rail separate from the content.

**A. "Needs attention" lane + list (same chrome, keeps left rail and group headers)**

```
+--------------------------------------------------------------------------+
| demo    Group by [Pipeline v]  Show [2] per pipeline  [x] stage durations |
+--------------------------------------------------------------------------+
| NEEDS ATTENTION (3)                                                      |
| ! Deployment #412   Awaiting judgment @ "Approve"   2h   [Judge] [Open]  |
| > Bake Manifest #9  Running 4m  [Bake ok][Deploy ....][Verify .]          |
| x Deployment #411   Failed @ "Deploy": quota exceeded    [Retry] [Open]  |
+--------------------------------------------------------------------------+
| v [K8S-NAMESPACE-PROD] Deployment        2 recent: 1 ok, 1 failed        |
|   #412 o paused  jason  manual  3d   [#####o....]                         |
|   #411 x failed  jason  manual  3d   [##x.......]  "quota exceeded"       |
```

Collapsed group headers also show a health summary ("2 recent: 1 ok, 1 failed") so failure is visible without expanding. Data source: summary `status`, stage statuses, and `hints.failureMessage`.

**B. Dense table (inline expand) - same data as the cards, one line each**

```
| Status | Pipeline    | Account/NS        | Trigger       | Started | Dur  | Stages (named on hover)   |
| RUN    | Bake Manif. | -                 | manual jason  | 2m ago  | 2m   | [ok][ok][>.][..]          |
| JUDGE  | Deployment  | K8S-NAMESPACE-PROD| manual jason  | 3d ago  | 3d   | [ok][ok][J][..]           |
| FAIL   | Deployment  | K8S-NAMESPACE-PROD| manual jason  | 3d ago  | 0:15 | [ok][ok][ok][x][-] quota  |
|  v Deployment #411  Failed at "Deploy": quota exceeded     [Open stage] [Restart stage] [Params/Artifacts(1)] |
```

Params/artifacts and execution details move into the inline expansion and load on expand (stage detail, artifact list).

**C. Master/detail split with deep link**

```
+-- executions ----------------+-- deploy-prod #412 ---------------------+
| > deploy-prod #412  judge    |  Bake ──> Deploy ──> [Judge] ──> Verify |
|   deploy-stg  #98  running   |  Stage: Judge (selected)                 |
|   build-img   #77  failed    |  Instructions ... [Continue] [Stop]      |
|   ... (virtualized, paged)   |  Artifacts(2)  Manifests(3)  JSON        |
+------------------------------+------------------------------------------+
```

**D. Stage timeline (gantt)**

```
Bake    |#########|
Deploy            |##########......|   (parallel stages stack vertically)
Judge                             |~~~~~~~~ waiting 2h
Verify                                              |..|
        0m        5m        10m       15m
```

Foundation work regardless of look: windowed list, cursor paging, server-side status/pipeline filters (already parameters of section 3.1), failure summary on the row from `hints.failureMessage`. Free-text server-side search is deliberately not part of this list: see the open question below.

**E. Long-term target: list + execution details page, in the style of #8188 (direction)**

Option E is the UI for layers 1 and 2 (section 1.1): the list is layer 1, the details page is layer 2, and its tabs are the entry points to layers 3 and 4.

The long-term view is the pipeline counterpart of the Tasks rework proposed in [#8188](https://github.com/spinnaker/spinnaker/issues/8188): a list on the left, the selected execution on the right, and detail that is fetched only when opened. It is C plus the behaviors that proposal establishes, applied to executions:

- 25-50 executions per page with an explicit "load more" (cursor paging, section 3.1), not infinite scroll and not "load everything for 14 days".
- Refetch only what can change: active executions on the short poll (`statuses` + `since`), the first page on the longer poll, older pages never reloaded.
- Server-side status and pipeline filters; search only covers loaded summaries and says so.
- A failed refresh keeps the list.
- The detail pane has tabs that each load on open: Stages (summary, then stage detail on select), **Failures** (`/failures`, section 3.7), Parameters/Artifacts (section 3.6), Manifests, Operations/Logs (section 3.8), and JSON (lazy viewer, the raw execution fetched only when this tab opens).
- Pipelines started by other pipelines are shown as a family: the details page has an upward breadcrumb and a downward tree with rollup badges, the list nests children under their parent and can show roots only, and a failed family links to its root cause (section 3.9).
- Deep links select an execution (and optionally a stage or tab) instead of filtering the list, matching the `/tasks/:taskId` change in #8188.
- Feature-flagged next to `feature.executionSummary`; the current page stays until the new one is default and stable.

This is the same shape as #8188 on purpose, so the two can share the paged/polled datasource, the lazy JSON viewer and the select-not-filter routing if that proves natural (section 10). It is a direction: A+B stay as the incremental steps that need no new layout.

Proposed next step: prototype A+B+C against the summary API with the flag on, collect feedback, then choose; E is the likely end state and should be kept in mind when choosing C. Coordinate with other UI initiatives that should be bundled.

### 8.1 Applications with hundreds of pipelines: grouping, tracking and configuration

A flat, day-grouped list works for an application with a handful of pipelines and fails for one with hundreds: a few chatty pipelines hide the rest. The concept PR therefore adds two views over the same loaded summaries, and a small persisted preference.

**Views and scopes**

- **Timeline**: one list, grouped by time bucket (Running now, Last hour, Earlier today, Yesterday, Earlier this week, Older). Right for small applications.
- **By pipeline**: one collapsible row per pipeline (latest status, a strip of its most recent outcomes, running/failed counts, time of last run); expanding shows its runs, bucketed the same way, five at a time.
- **Scope**: *Tracked* (only pipelines the user ticked), *Needs attention* (a run is active or the latest run is TERMINAL) and *All*.
- **Tracking**: a checkbox in the pipeline row and in the details pane ("Track this pipeline"). Tracked scope is a server-side filter: it sets the existing pipeline filter, which Deck already translates to `pipelineConfigIds` (section 3.1), so only tracked pipelines are loaded. A searchable multi-select picker covers ad-hoc filtering over hundreds of names.

**Defaults adapt to size** (the user never has to configure anything to get a sane page):

| Pipelines | View | Scope | Groups expanded |
|---|---|---|---|
| up to 15 | Timeline | All (Tracked if any are tracked) | n/a |
| 16 to 60 | By pipeline | Needs attention (Tracked if any) | first 10 |
| over 60 | By pipeline | Needs attention (Tracked if any) | none |

Ticking a box never changes the scope the user is looking at; the scope is pinned the first time they act.

**Persisted preferences (client only, this phase)**

- Stored per application in browser storage under `spinnaker.executionExplorer.<application>` as versioned JSON: `{ version, tracked: [pipelineConfigId], scope?, view?, expanded?: { [pipelineConfigId]: boolean } }`.
- Pipeline config ids are stored, not names, so a rename keeps the tracking; ids of deleted pipelines are pruned when the pipeline list loads.
- Time buckets, status chips and the search text are not persisted; they are cheap to set and surprising to find already set.
- An unknown `version` or unparsable value is ignored (defaults apply). "Copy settings" and "Import" move the JSON between browsers or people until a server-side home exists.
- Limits to state plainly: per browser profile only, not shared, lost when storage is cleared.

**Tag filter and the application default filter tag.** Deck already has the pieces: pipelines carry `tags` (`{name, value}`), the application attribute `defaultFilteredTags` (`[{tagName, tagValue}]`, edited under Config) names the tags to filter by, and the filter model's `tags` become a server-side set of pipeline config ids. The explorer makes this a first-class, visible layer instead of an invisible preselected filter:

- A **Tag** control next to the scope toggle lists every tag name and value found on the application's pipelines (multi-select, same rule as today's pipeline filters: different names are ANDed, values of one name are ORed). When the application default is in effect the label says so ("Tag: team:commerce (application default)"), with "No tag filter" and "Application default" to leave and come back.
- The tag narrows the *universe* the page is about, not just one list: groups, the pipeline picker, status counts, Needs attention and Tracked are all computed over the tagged pipelines only. Executions of other pipelines that the running-executions poll merges in are dropped, so a tag shows its pipelines **and their executions**, and tagged pipelines without a loaded run are listed (so the user can see what exists).
- Layering is *user choice* (`tags` in the stored preferences: absent means follow the application, `[]` means off) > *application default* (`defaultFilteredTags`) > no tag filter. The size defaults are judged on the tagged pipeline count, so a tag that cuts 600 pipelines to 30 gets the small-application defaults.
- Server note: the server unions the pipeline names and tag filters it is given. With a tag active the explorer therefore sends only the tags and applies Tracked on what loaded; making the server intersect the two (or taking both in the rollup endpoint below) is a follow-up.
- Not done: a `tags` parameter in a shared link is replaced on load by the user's choice or the application default (the existing page merges the default into the filter model before the explorer starts, so the two cannot be told apart), so a link cannot yet carry its own tag filter; and there is no editing of the application default beyond the existing Config page.

**Layering for the other settings (deliberately deferred, designed now so it fits later)**: the effective value of each setting is *user local choice* > *application default* > *built-in scale default* (the table above). Only the tag filter has an application default today (above). The application default for view, scope and a shared list of tracked ("pinned") pipelines would live next to `defaultFilteredTags` in the application attributes. It is not built here; the local layer and the built-in defaults are written so a middle layer can be inserted without changing the stored format.

**Known limits of the client-only step.** Counts, groups and "Needs attention" are computed over the executions that are loaded (the loader is capped at 5 pages of 100), so a pipeline whose recent runs were pushed out of the window by chattier pipelines can look quiet. The proper fix is a rollup (next).

**Step 2, not built: a pipeline rollup endpoint.** `GET /applications/{app}/pipelines/summary/rollup` (Orca, via Gate) returning one small row per pipeline config: `{ pipelineConfigId, name, latest: {id, status, startTime, endTime}, recentStatuses: [last ~10], counts: { RUNNING, TERMINAL, SUCCEEDED, ... for the last 24h and 7d } }`. It is metadata only, computed from Orca's own execution store (no new storage and nothing shared across services), indexable on `(application, pipeline_config_id, start_time)`. With it, the By pipeline view and Needs attention become exact for any number of pipelines, and the execution list per pipeline is loaded only when a group is expanded. Open: whether to count over a time window in SQL or maintain a per-config latest-run row.

## 9. Open questions

- Which databases do deployments use (MySQL/Postgres/Redis)?
- Is SQL compression enabled in key environments (affects any SQL JSON approach)?
- When does a plugin need to supply hints (the deferred `StageSummaryContributor` SPI)? Until then plugin stage types use lazy hydration.
- `hints.serverGroups` was added during the Orca implementation (PR #8592) and is a candidate to move out of the default summary. It was needed because Deck's server-group badges (`cluster.service.addExecutionsToServerGroups`) read `deploy.server.groups` from running executions; without it the running poll would still fetch each execution's context. It is bounded (10 entries of at most 120 characters, so about 1.2 KB per stage worst case; typically one or two entries on deploy stages only), but it enlarges what is meant to be a minimal summary. Alternatives: opt in per call (`include=serverGroups`, used by the running poll and cluster views), a lower cap plus count, or load on demand. `waitSeconds` was added for the same reason (the wait countdown). Keep as is for now; measure the size on the fixtures and decide.
- Should the summary carry failure text at all? Alternative: no free text by default. The summary carries only status, `failedStageIds` and perhaps an enumerated `failureKind`; the message is fetched on drill-down, or requested per call with `include=failureMessage` by views that need it (for example the Needs-attention lane). Trade-off: the smallest, simplest summary versus a failed row that says only "failed at Deploy" until it is opened; #8188 lists a failure reason hidden behind a hover as a current pain. Decide from the first prototype of options A and B.
- Failure detail (section 3.7): what per-stage and per-response byte budgets work for real classification (start with ~8 KB per stage and ~64 KB total and tune from fixtures)? Should `FAILED_CONTINUE` stay in the default `status=failed` set?
- Ancestry (section 3.6): is a depth of 5 enough, and should a parent in another application the caller cannot read stop the walk (proposed) or be skipped?
- Entity store retention: what is the lifecycle of offloaded references relative to execution retention, and does anything delete a reference while its execution is still viewable?
- `kato.tasks[].history` offload (section 4.1): does any plugin or Deck component other than the failure-message fallback read `history`? Offload only terminal operations (proposed) or also long-running ones?
- Execution graph (section 3.9): are `depth` 3 and `maxNodes` 100 right for real fan-out? Should `rootOnly` be the default in the redesigned list? How should a parent in an application the caller cannot read appear (proposed: `denied`, not traversed)? Is a backfill of `root_execution_id` worth it or is lazy fallback enough?
- Prototype first (phase 1b)? Ship the new API and Deck path on the projection fallback before the summary column, accepting that Orca still loads full bodies, to get usable UX and tune shapes early. What is the exit criterion for replacing the fallback with Phase 2?
- Delta polling in the first cut, or ETag only?
- Staging environment for the Phase 0 baseline, or synthetic fixtures?
- Is server-side search needed at all? Search today only covers loaded executions, which is mostly a symptom of loading heavy payloads. With summaries small enough to load far more of them (cursor paging plus server-side status/pipeline filters), client-side search over loaded summaries may cover most needs. Decide from Phase 0 numbers and Phase 4 usage rather than building it up front. If it is needed later: parameterized, index-scoped queries only, no load-then-filter, and no free-text search over `context`/`outputs`.
- Parameter viewer (Deck). Parameters can be in almost any text format, so the API returns raw text and the viewer does best-effort detection on the client, as a view option only:
  - Detect JSON, then YAML (with a Kubernetes manifest check on `apiVersion`/`kind`), else plain text; the result only selects the syntax mode.
  - A Raw toggle is always available and is the default when detection is uncertain. Output is rendered as text, never HTML, since parameters come from users and webhooks.
  - Detection and unwrapping run only on a value the user opened (no size gate), off the main thread. Very large values should load progressively or offer download/copy; the exact approach is a Phase 4 design detail to settle with real data.
  - Nice-to-have: unwrap escaped or double-encoded payloads (for example JSON escaped for embedding in pipeline context, `"{\"a\":1}"`) in layers to a small depth, show the chain ("JSON string -> JSON"), and fall back to the last layer that parsed, or raw. Values containing SpEL (`${...}`) usually do not parse; show them raw and never evaluate or strip SpEL client-side.
  - It should reuse the lazy JSON/YAML viewer built for stage detail (Ace is already shipped in Deck) with modes for JSON, YAML and plain text. How often detection helps rather than misleads is unknown; the Phase 0 mixed-format fixture is meant to answer it.

## 10. Related work

- **Tasks (orchestrations) page**: [spinnaker/spinnaker#8188](https://github.com/spinnaker/spinnaker/issues/8188) proposes a paged, polled, lazily-loaded rework of the application Tasks page (25 per page, active tasks polled faster than the first page, status filter on the server, JSON tab loaded when opened). It has the same overfetch problem as pipelines and lists a lighter list payload as optional later work. It is **a separate initiative** with its own plan and PRs and is not planned or in progress yet. This plan does not cover orchestrations. When the Tasks work is planned, it should reference this document, and the two can share a paged/polled list datasource and a lazy JSON viewer if that proves natural; neither depends on the other. Section 8 option E is the pipeline-focused counterpart of that proposal.
- **Clouddriver task repository** (`plans/2026/clouddriver-task-repository.md`): the operation history the stage carries today as `kato.tasks[].history` originates in Clouddriver's task store. Its retention and read-path work (cleanup, cheaper polls) constrains the operation log in section 3.8.
- **Artifact-store entity storage** (`kork-artifacts`): see section 4.1.
