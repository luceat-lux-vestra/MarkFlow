# Hardening audit operational contract

The `Hardening audit` workflow has two trust modes. The `audit` job performs
static, producer, workflow-security, and fixture checks without an
administration credential on hardening-sensitive pull requests, schedules, and
manual runs. Its `Hardening audit` context is advisory and is not a required
`main` context. Product-only pull requests intentionally do not emit it.

That credential-less job is the default scheduled drift detector. A successful
run proves only repository-owned policy/workflow invariants that the job can
check without privileged GitHub administration access. It must never be cited
as proof that live rulesets, repository administration settings, or the live
label catalog were read successfully.

Authoritative live administration readback is a separate trust boundary. The
normal hardening exit/merge process performs that readback from an authenticated
admin-capable session and records the exact `main` SHA with the evidence. The
audit script retains its fail-closed report checks so the same comparisons can
also be invoked explicitly with a scoped administration credential.

The workflow's `live-readback` job is an optional automation path, not a
repository prerequisite. It is disabled by default. It runs only when the
repository variable `HARDENING_LIVE_READBACK_ENABLED` is explicitly set to
`true`, the event is a schedule or default-branch `workflow_dispatch`, and the
scoped `HARDENING_AUDIT_TOKEN` secret is separately provisioned. MarkFlow does
not require either the variable or the secret for scoped PR, scheduled, or
manual hardening audits.

When authoritative live readback is performed, it checks the live
`main protection` ruleset, the `publication tags` ruleset, repository Actions
event policies, labels referenced by automation, repository merge settings, and
public-repository security settings against `.github/merge-gate-policy.json`.
The security readback covers Dependency Graph/SBOM availability, Dependabot
alerts and security updates, Secret Scanning, Push Protection, Private
Vulnerability Reporting, Actions default workflow permissions, and CodeQL
authority/default-setup state.

Ruleset identity is fail-closed: the live ruleset list must contain exactly
one entry for each canonical name. Zero matches, duplicate names, or a matched
entry without an id stop the readback. The main ruleset must have
`target=branch` and exactly `include=["~DEFAULT_BRANCH"]`. The publication
tag ruleset must have `target=tag`, exactly `include=["refs/tags/v*"]`, and
both deletion and update protection. Both rulesets require `exclude=[]` and
no bypass actors.

Repository Actions event-policy identity is also fail-closed. MarkFlow has no
current workflow that requires a path-scoped `pull_request_target` exception,
so the canonical active policy set is empty. Historical policy `5152`, which
existed only for the retired `.github/workflows/failure-triage.yml`, is
explicitly recorded as required absent. Any remaining or newly introduced live
event policy therefore requires a reviewed policy change rather than being
silently accepted.

The main ruleset requires one GitHub Actions context: `Merge Gate`. The canonical `.github/merge-gate-policy.json` and actual `.github/workflows/build.yml` own the required `Merge Gate` graph. Trusted Head validation evidence, PR Metadata Safety and Dependency submission PR validation must succeed. Build, Test, Inspect code, Verify plugin and Dependency Review must succeed in ordinary validation; only the existing explicitly verified #467 replacement-evidence path permits their scoped skip with exact prior evidence identity and current-head hardening proof. Native Runtime Evidence and Starter Driver E2E must succeed when their trusted routes require them and be skipped when non-applicable under the existing gate. Do not interpret a skipped product check or historical evidence as current product runtime proof. The aggregate uses `always()` and fails closed on missing, cancelled, failed or incorrectly skipped required evidence. Native strict base freshness is disabled in the current canonical policy; this does not waive current-composition proof. Privileged live readback remains separate from credential-less CI.


## Pull-request scope

The full audit is intentionally triggered only by repository-hardening inputs:
GitHub workflows/scripts/policy, Gradle and Node toolchain/dependency inputs,
shared run configurations, governance, and maintained architecture/release
contracts. Ordinary Kotlin/editor/product-source changes do not launch this
separate audit; their authoritative merge protection remains the required
`Merge Gate` graph.

The weekly schedule and `workflow_dispatch` remain unfiltered full audits.

## Staged-context re-evaluation — 2026-09-07

The original staging reason has been re-evaluated against current evidence,
not historical assumptions:

- ordinary same-repository PR evidence exists on PR #158 exact HEAD
  `7ca8cf38ed9bdc19eeb59215c4de5962aa312d70`; Hardening audit run
  `34082389808` completed successfully on that HEAD;
- merged-main evidence exists on exact `main`
  `9f882f92f7e875ea9c1b14207a6eb020568ec750`; push run `34092433264`
  completed successfully;
- an authenticated external hardening readback on that same historical
  `main` confirmed the then-current `main protection` and
  `release tag immutability` rulesets plus repository merge settings. That
  point-in-time evidence predates the later SemVer publication-tag migration
  and is not the current tag-ruleset contract;
- the repository currently has no forks, so there is no unprivileged fork-PR
  execution proving this additional context cannot wedge a first external
  contribution.

Under the proof-obligation gate, missing fork evidence is not promoted to a
claim of safety. `Hardening audit` therefore remains staged even though its
same-repository PR/main reliability and the external live-readback procedure
are proven. The explicit re-evaluation trigger is the first unprivileged fork
PR: the context must be emitted for that PR's exact HEAD, complete without
privileged repository state or secrets, and pass. Promotion then requires a
fresh ordinary-PR/main reliability read, authoritative live administration
readback, and one reviewed atomic change to both `.github/merge-gate-policy.json`
and the live `main protection` required contexts. No long-lived Actions admin
credential is required merely to reach parity.

Specialized runtime evidence workflows are not global required contexts.
Native-editor/JCEF probes are path/task-specific evidence producers whose
availability depends on the affected subsystem and migration phase. They remain
review obligations when applicable, not checks that every repository-only PR
must emit.

## Issue metadata automation disposition

The 2026-09-20 Hardening Reassessment supersedes the earlier assumption that
Issue Forms alone cover the repository's normal issue-creation paths. API/agent
creation is now routine and bypasses Issue Form default labels.

The repository still rejects generic natural-language classification. The issue
reconciler owns only explicit title protocol already used by maintained work:

- `fix|bug` -> `type:bug`;
- `feat|feature` -> `type:feature`;
- `security` -> `type:security`;
- `docs` -> `type:docs`;
- `research|rfc|adr|audit|design|spike|architecture` -> `type:research`;
- `task|build|ci|test|refactor|chore|perf|release|track|epic|hardening|governance` -> `type:task`.

An explicit protocol prefix may repair a conflicting managed type label.
Titles outside that protocol are diagnostic-only: existing maintainer metadata
is preserved and no body/NLP inference is attempted. Area labels remain outside
the issue classifier because arbitrary issue text is not authoritative path
evidence.

The write boundary is isolated in `.github/workflows/issue-labeler.yml` with
job-local `issues:write`. It executes the classifier from the trusted default
branch, disables checkout credential persistence, and never executes issue
title/body as code. Manual backlog reconciliation is explicitly opt-in
(`backfill=false` by default) and review-first (`dry_run=true` by default);
a mutating backfill is rejected unless the dispatch itself targets the default
branch. Static negative-contract tests run inside the credential-less
`Hardening audit` job so those operator-safety guards cannot silently regress.

### Hardening Reassessment — 2026-09-20

Current external guidance and repository operation were re-read rather than
treating the prior hardening completion as permanent evidence.

New controls are deliberately classified before promotion:

- `Dependency Review` remains an **authoritative merge-gate component**.
  PR #234 proved the ordinary-PR producer, and PR #248 historically promoted
  it as a direct required context. The later single-gate consolidation keeps
  the same dependency-diff admission semantics but makes `Merge Gate` the
  sole live required status context. The component still runs on relevant PR
  head changes and its result is consumed directly by the aggregate; metadata-
  only edits retain the component identity without rerunning an unchanged
  dependency diff.
- CodeQL for JavaScript/TypeScript and GitHub Actions is advisory security
  analysis. A Java/Kotlin leg was exercised during this reassessment with both
  `build-mode:none` and `autobuild`; the current CodeQL v4.38.1 / CLI 2.27.0
  run reported the maintained Kotlin toolchain as too new and could not produce
  a database. That surface is therefore an explicit temporary capability
  exception, not a false green. Required Qodana `Inspect code`, Build/Test and
  Plugin Verifier remain the Kotlin/JVM authority. Revisit when CodeQL explicitly
  supports the maintained Kotlin version.
- the existing `Hardening audit` is advisory and path-scoped on pull requests;
  schedule/manual execution retains complete repository drift coverage. This
  reassessment does not weaken or bypass that proof obligation.

Live repository/security-feature state remains an authoritative exit-audit
input. Missing live evidence is not inferred from green repository workflows.

For the current public repository, `.github/workflows/codeql.yml` is the single
CodeQL authority (advanced setup) for `actions` and `javascript-typescript`.
Default setup must therefore remain `not-configured`; enabling it in parallel is
a drift finding rather than additional coverage. Secret Scanning, Push
Protection, Dependency Graph, Dependabot alerts/security updates, and Private
Vulnerability Reporting are declared as enabled public-repository controls and
must be proven by an administration-authorized readback.

## Credential contract

No long-lived administration credential is required by the default workflow.
For an explicit automated or local live readback, use a repository-scoped,
read-only administration credential (or equivalent GitHub App installation
credential) with only the permissions needed for the readback:

- repository `Administration: read` for rulesets, repository/security settings, Actions workflow defaults, Private Vulnerability Reporting, and CodeQL default-setup state;
- repository `Dependabot alerts: read` for Dependabot alert availability/readback;
- repository `Issues: read` for the label catalog;
- the automatically available repository metadata read access.

It must not have contents write, tag/release mutation, publication, package,
or workflow-write permission. The workflow never prints the value. When the
audit script is run with a credential, it supplies the named credential
explicitly to each `gh` API invocation; an ambient `GH_TOKEN`, `GITHUB_TOKEN`,
or local gh login cannot be used as a fallback for authoritative readback.

If optional workflow live readback is explicitly enabled without its scoped
credential, that job fails rather than claiming an authoritative pass. If the
optional path is not enabled, it is skipped and the credential-less audit
remains the scheduled/manual evidence for its narrower scope. Missing
credential and ruleset-drift fixtures are exercised by
`.github/scripts/hardening-audit-test.sh` without changing repository secrets
or live rulesets.

An authoritative live pass means that a designated admin-capable readback
successfully read the live state and every expected comparison passed. Static
workflow analysis and fixture validation are supporting evidence; they are not
substitutes for live GitHub administration evidence. `Hardening audit` is not a ruleset-promotion candidate while
its pull-request trigger is intentionally path-scoped. Any future architecture
change that makes it always-present would require a new reviewed decision before it could be incorporated into
the single `Merge Gate` graph.