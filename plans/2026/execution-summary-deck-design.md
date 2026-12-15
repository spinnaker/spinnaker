# Deck consumption of the execution summary API: design note

Status: draft for discussion. Companion to [execution-summary-api.md](execution-summary-api.md) (phase 1b/4) and the Orca/Gate PR #8592.

Findings below come from a read-only survey of `deck/packages` and have not been exercised in a running Deck; items marked *unverified* need confirming while prototyping.

## Goal

Feed the application's Executions view from `GET /applications/{app}/pipelines/summary` instead of full executions, behind `SETTINGS.feature.pipelineSummaries`, with no change for anyone who leaves the flag off. Everything the summary does not carry is loaded on demand.

## Today

- `pipeline.dataSource.js` registers `executions` (lazy), `runningExecutions` (hidden) and `pipelineConfigs`. `ExecutionService.getFilteredExecutions` calls `GET /applications/{app}/pipelines` with `expand`, or `GET /executions` when filtering by config ids.
- `executions` is refreshed by the application scheduler; `Executions.tsx` adds a 5s refresh for `runningExecutions`. Rows merge by a `stringVal` diff (`transformExecutions`, `addExecutionsToApplication`, `mergeRunningExecutionsIntoExecutions`). `ExecutionsTransformer` builds `stageSummaries`, `deploymentTargets` and `buildInfo`.
- **Lazy hydration already exists**: `ExecutionService.hydrate()` and the `hydrated` flag fetch `GET /pipelines/{id}` and copy `context`, `outputs` and `tasks` into the stages. It runs on stage click (`Execution.tsx`) and hover (`ExecutionBarLabel.tsx`). This is the main reason the change can be small.

## Recommended seam: adapt summaries into the existing `IExecution` shape

Not a separate data source: the survey found about 15 components that read `application.executions.data` shapes, and forking them is the larger, riskier change.

1. **Loader.** With the flag on, `getFilteredExecutions` (or `loadExecutions`) calls the summary endpoint and converts each item to an `IExecution`; a 404 falls back to the legacy call and remembers that for the session.
2. **Adapter** (one new module, unit-tested against recorded summaries):
   - stages: `context`/`outputs`/`tasks` empty, `hints` mapped into the fields the label code reads (`comments`, `group`, `alias`, `cloudProvider` come straight from the summary);
   - trigger: `parameters`/`artifacts` empty, counts kept for display; `authentication.user` from `user`;
   - `hydrated = false`, `deploymentTargets` from `hints.accounts` (override, so the per-provider `accountExtractor`s are skipped);
   - `failureMessage` from `hints.failureMessage` (the `orchestratedItem` transformer would otherwise read `context.exception`).
3. **Hydrate more.** Extend `hydrate()` to also copy `trigger`, `authentication`, `context` and full `stages`, and call it before rerun and before the parameters/artifacts panel opens.
4. **Running executions move to summaries too (see the next section).** The config-id endpoint, project dashboards and the SpEL autocomplete keep using full executions.
5. **Skip context-based transformers** for unhydrated rows (deploy, bake, canary, kayenta, `waitForParentTasks`), and run them again after hydration.

## Running executions: the heavy path

`getRunningExecutions` calls `GET /applications/{app}/pipelines` with `expand=true` and `limit=maxRunningExecutionsToRetrieve` (default 30, applied per pipeline config by Orca), and `Executions.tsx` refreshes it **every 5 seconds** while the view is open. That is the large, repeated payload. Swapping only the main list leaves it untouched, so it would not fix the responsiveness problem. In addition, `mergeRunningExecutionsIntoExecutions` issues one `GET /pipelines/{id}` per active row that is missing from the running data (N+1).

So the running poll is in scope, not a follow-up:
- **Poll summaries**: `statuses=<active>` with the same limit; the response is bounded and small whatever the pipelines carry. Rows stay unhydrated; the existing hydrate-on-interaction covers detail.
- **Replace the N+1** with one `ids=` request (max 100) for the stale active rows.
- **Cluster view badges** (`cluster.service.addExecutionsToServerGroups`) read `stage.context` (server group name, account, region) from `runningExecutions`. Add a bounded Orca hint (for example `hints.targets`: up to 10 `{account, region, serverGroup}`) so badges work from summaries. Until then, with the flag on, the cluster view hydrates the active executions it needs, only while that view is open.
- **Running-stage labels** that read `context` (wait countdown, manual judgment) need small hints (for example the wait end time) or hydrate on hover; pick per stage type from the prototype.
- **Orca-side cost**: Orca still loads full bodies per poll, per open browser. A short-TTL cache of the computed summaries (a few seconds, keyed by application and filters, caching the projection and applying the per-caller redaction on every request) is what protects Orca from 5s polling; it is the optional cache listed as a TODO on #8592 and should be built with this work. Poll cadence can also back off when the tab is hidden or nothing is running.
- **Measure first**: record payload size and parse time for an application with hundreds of active executions before and after (Phase 0 numbers), so the result is shown, not assumed.

## What breaks if we do nothing but swap the data (risk-ranked)

1. `ExecutionsTransformer` and the registered stage transformers assume `context`/`tasks`; `Execution.tsx` reads `stage.context.restartDetails` and throws when `context` is undefined. Hits every row.
2. `ParametersAndArtifacts` calls `.length` on `resolvedExpectedArtifacts` unguarded; `isStrategy` depends on `trigger.isPipeline`.
3. Rerun / "same parameters" (`ExecutionGroup` -> `ManualPipelineExecutionModal`) needs the full trigger.
4. Trigger display (`ExecutionStatus` and the registered trigger components: git, helm, docker, cron) needs fields beyond `buildInfo`.
5. Free-text search (`executionFilter.service`) flattens every trigger value, including parameters; it silently stops matching parameter and artifact values.
6. `mergeRunningExecutionsIntoExecutions` fetches full executions for stale active rows, and stage actions call `updateExecution` with a full execution: shapes would mix in one list.
7. Custom stage labels and `extraLabelLines` (wait, manual judgment, bake, jenkins, travis, canary, kayenta) read `context`/`outputs`.
8. Breadcrumbs need the parent's name; the summary has only parent ids.
9. Cursor paging versus the existing page-replace logic (*unverified*).

## UX decisions this forces

- **Stage labels**: rows show type, name, status, time and a few hint lines; richer labels appear after hydration on hover or click. Decide which stage types need a hint (start with jenkins, bake, deploy accounts, wait).
- **Search**: until the summary carries search text, search matches only name, status, user and trigger type; parameter/artifact search needs either a server-side filter or hydration. Call this out in release notes while the flag is alpha.
- **Parent/child**: `parent.denied` renders as "started by another pipeline" without a link; breadcrumbs link by id and load the name lazily.
- **Failure text**: shown from `hints.failureMessage` with a "more" link when `failureMessageTruncated` (opens hydrated detail). Still open: whether Orca should send it by default.

## Plan

1. Adapter + loader behind the flag for both the list and the running poll (with the `ids=` batch replacing the N+1); list renders; unit tests for the adapter and loader (vitest: `execution.service.spec.ts`, `ExecutionsTransformer.spec.ts`).
2. Null-guards in `Execution.tsx` / `ParametersAndArtifacts` regardless of the flag (cheap hardening, separately mergeable).
3. Extended hydrate + rerun/parameters flows.
4. Search and breadcrumbs.
5. Orca hints for cluster badges and running-stage labels, and the short-TTL summary cache.
6. Paging UI (cursor) once the list works.

Steps 1 and 2 are small. Steps 3 to 5 each touch one area and can ship separately while the flag is off by default.

## Not in scope

The redesigned execution details page, the detail store and the operation log (see the layer 3/4 plan, #8590).
