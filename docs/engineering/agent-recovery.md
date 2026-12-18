# Crash-Recoverable Agent Work

This document defines repository-operation recovery after an agent session, connection, harness, or process interruption in `luceat-lux-vestra/MarkFlow`.

It implements the durable state protocol of [EG-AI-001](agent-execution-policy.md) without replacing MarkFlow product, review, CI, security, release or native merge obligations. It governs repository operations, not product/runtime crash recovery. The closed #326 pilot remains historical provenance, not a parallel execution authority.

## Authority

For execution recovery, distinguish normative authority from descriptive facts.
User authorization, applicable repository policy and enforceable obligations
bound permitted actions; live GitHub state establishes what actually happened.
Neither can substitute for the other. For descriptive recovery, prefer current
GitHub execution state over the owning Issue checkpoint, portfolio/project
metadata, and session/conversation memory, in that order. Reconcile apparent
conflicts before dependent mutation.

GitHub is authoritative for Issues, refs, commit SHAs, pull requests, checks/workflows, reviews/threads, merge state, and default branches. Portfolio rows and checkpoints are coordination hints, not substitutes for fresh target-repository reads.

## Durable checkpoint

For recoverable work, maintain one mutable owning-Issue comment marked:

```text
<!-- agent-resume-checkpoint:v1 -->
```

Use the following semantic fields for each work item. Markdown or structured
YAML is acceptable if the same information is explicit and unambiguous;
when a repository has a machine consumer, use its documented encoding. This
YAML is illustrative, not a second mandatory serialization format:

```yaml
schema: agent-resume/v1
repository: luceat-lux-vestra/MarkFlow
work_item: <issue-number>
work_unit: <stable-logical-id>
phase: <current lifecycle phase or documented repository-specific extension>
status: <current work state and per-obligation evidence judgments>
completed: <concise verified outcomes or links>
blockers: <specific outstanding obligations and owners, or none>
branch: <branch-or-null>
pr: <pr-number-or-null>
expected:
  branch_head: <sha-or-null>
  pr_head: <sha-or-null>
  base: <actual target branch or null>
  base_head: <observed base SHA or null>
last_verified:
  at: <timestamp>
  authority: github
next_safe_work_unit: <scope, evidence obligations and stop condition>
last_mutation:
  kind: <operation-or-none>
  outcome: verified | unknown | none
stop_condition: <governance-policy stop condition>
```

The semantic minimum is owner/work item, current unit/phase, relevant refs and
exact provenance, verified outcomes, present evidence status/blockers, last
mutation and authoritative read-back when relevant, next safe unit and STOP
condition. Use `PASS`, `FAIL`, `PENDING`, `UNVERIFIED`, `BLOCKED`, `NOT STARTED`
per obligation; `N/A` requires explicit scoped justification and is not PASS.
Use EG-AI-001's distinct adoption lifecycle for rollout reporting. A local
work item without GitHub uses the same semantic minimum in its durable local
authority, with nonapplicable GitHub fields omitted or null.

Do not commit the mutable checkpoint into a production branch. The checkpoint may summarize the **current** CI or portfolio judgment needed to resume safely, but it is never an authoritative mirror of those systems. Fresh-read GitHub and the applicable authority before any decision that depends on it.

Checkpoint updates must not move the production PR HEAD. Deliberately stale checkpoints are test-only.

Do not intentionally leave checkpoints stale during normal work. Staleness is a recovery condition caused by interruption, lost response, concurrent movement, or failed checkpoint write.

### Rolling-checkpoint comment discipline

For each persistent owning work item, maintain **one canonical mutable rolling-checkpoint comment** when durable recovery is required, across all its work units. The marker `<!-- agent-resume-checkpoint:v1 -->` identifies that canonical comment.

The rolling checkpoint is a **latest-state snapshot, not an append-only log**.
Each edit replaces obsolete or superseded state. Keep completed work only as
concise results needed to understand the current situation; keep the current
state, blockers, next safe work unit, and stop condition. Do not retain old
`Step N`, prior CI snapshots, superseded HEAD states, or turn-by-turn progress
merely for chronology. Use Git commits, PR history, Issue events, review records,
and other independently durable evidence for history.

Before writing any checkpoint or progress status to an Issue:

1. fresh-read the Issue comments;
2. locate the canonical marker or reconcile an existing unmarked checkpoint for the same owning work item into the single canonical record;
3. if exactly one canonical checkpoint exists, **edit that comment in place**;
4. if none exists, create exactly one marked checkpoint only when the work unit actually needs a durable resume record;
5. if multiple checkpoint comments already exist, **do not create another**. Reconcile the existing duplicates first and select one canonical mutable checkpoint.

The following are checkpoint state and **must not create a new top-level Issue comment**: session/turn handoff, plan/status snapshot, phase change, candidate HEAD, CI progress/result summary, next safe work unit, merge-readiness state, housekeeping status, or any `Durable checkpoint` / `Rolling Checkpoint` equivalent. Update the canonical rolling checkpoint instead, replacing stale content rather than appending another historical section.

A new top-level comment is allowed only when it is **not checkpoint state** and has independent durable value, such as a user/human decision, review discussion, immutable external evidence that must retain its own permalink, or a repository-specific record explicitly required by policy. Never delete or rewrite user-authored comments, human decisions, review discussion, or immutable evidence merely to enforce the rolling-checkpoint rule.

Checkpoint scope follows work ownership: keep volatile execution state on the owning Issue. Parent/portfolio/tracker Issues may link or summarize the owning work item, but must not receive duplicate long-form checkpoint snapshots for the same state.

This rule is session-independent. A new chat, agent process, reconnect, resume, or model invocation does **not** justify a new checkpoint comment. Reuse the existing canonical comment ID across sessions and work units until the owning work item is done.

Use one designated writer. Where supported, use a lock/lease or version-checked atomic update and confirm the prior revision. On concurrent or uncertain writes, reread authority, reconcile and STOP; never use last-writer-wins or create a duplicate marker to bypass a conflict.

## Resume protocol

Before mutation:

```text
read AGENTS.md and repository-local policy
-> discover open production PRs
-> identify owning Issue/checkpoint
-> fresh-read target branch/PR/HEAD/base
-> read checks/reviews when decision-relevant
-> compare checkpoint/portfolio hints with GitHub
-> classify
-> derive exactly one safe next work unit and its stop condition
```

Classify as `MATCH`, `CHECKPOINT_STALE_BUT_RECONCILABLE`, `EXTERNAL_STATE_MISSING_RETRYABLE`, `CONFLICT`, or `UNKNOWN`.

Material `UNKNOWN`, `UNVERIFIED` or insufficient evidence blocks the dependent
governance or repository mutation; it is not a proven test `FAIL`. Record the
actual evidence status. STOP allows bounded diagnostic reads and truthful
checkpoint persistence/read-back, not another CI observation or dependent
mutation. Distinguish a successful intentional negative control from an
unexpected failure.

## Mutation protocol

A selected work unit may contain multiple material external mutations. Every
such mutation still follows:

```text
fresh precondition read
-> bounded mutation
-> authoritative read-back
-> classify postcondition
-> advance checkpoint only after verified durable postcondition
-> continue only while still inside the selected work-unit scope
```

A verified internal mutation does **not** by itself force an authorization
STOP. Continue through the coherent work unit until its declared stop
condition, or until a pending/conflicting/materially unknown/failed boundary
requires fail-closed termination of dependent actions. Bounded reconciliation
of an uncertain non-CI mutation may inspect its authoritative postcondition;
if unresolved, stop without blind replay. Checkpoint persistence and read-back
are part of stopping safely, not permission to advance the work item.

For implementation/remediation units, apply EG-AI-001's comprehensive
audit and replacement-first design. Replace or remove superseded
implementations, configuration and rules together; do not retain them merely
for compatibility. A changed desired-state contract must be authorized and
verified, not inferred from the old implementation.

If a response/session is lost, never replay a mutation only because the
checkpoint is behind. Re-read authority first.

A stale portfolio field never authorizes work. Independent repository owners reconcile their own work and evidence; no permission to change another owner follows from this policy.

## Current PR state and concurrent work

Use live GitHub mergeability, required checks and local product gates. Guard
branch mutations and merges against concurrent changes. A base advance alone
is not a reason to update a branch or rerun checks under loose rules.
Known material interactions, conflicts and stronger live requirements need
appropriate validation. No separate composition certificate, historical check
replay or mandatory merge-judgment dossier. Prior results describe what
actually ran, not new executions. Retain actual release-source/artifact identity.

## Completion and privacy

A work **item or rollout campaign** is complete only after its required default-branch/post-merge verification and governance/portfolio housekeeping are complete. Report source adoption, runtime instruction loading, mechanical enforcement and acceptance separately; transferred residual work does not become PASS or remove a campaign acceptance obligation. A work unit may intentionally include multiple verified lifecycle substeps when they form one predeclared coherent phase; it stops at that unit's declared boundary or earlier on a pending/conflicting/materially unknown/failed state. Completing one target does not authorize starting implementation in the next target unless that broader scope was explicitly selected.

Never store credentials, tokens, hidden reasoning, raw private prompts/transcripts, personal secrets, or unrelated sensitive provenance in checkpoints.
