# Governance

MarkFlow is currently maintained by `@luceat-lux-vestra`.

## Decision making

- Routine changes are decided through pull request review.
- Significant architecture changes require an issue and an ADR unless they are already execution details under an accepted ADR/Task boundary.
- The following are always architecture-significant: authoritative Markdown ownership; primary native editor/integration shell; source-fidelity or persistence semantics; projection/reveal/stale-work model; renderer-engine or renderer-runtime boundary; JCEF lifecycle where retained as renderer infrastructure; local resource/navigation/raw-HTML trust policy; settings/state migration identity; supported IDE compatibility; and release/publication policy.
- A host↔web source-edit protocol, custom revision/ACK/recovery scheme, browser editor lifecycle, or source-native browser realm is **not** a standing governance requirement. Reintroducing one after ADR 0001 requires a new independent architecture proof.
- Accepted decisions and rationale must be repository-visible. Historical bootstrap plans/current implementation are evidence only.

## Current architecture authority

Authority order is:

1. #78 product/source-fidelity contract;
2. accepted ADRs, currently ADR 0001 and ADR 0002;
3. reconciled #79–#84 responsibility Tracks;
4. completed target implementation/convergence Tasks #143–#156 as acceptance evidence under those contracts;
5. current implementation/tests/historical docs as evidence only.

#139/#141 architecture reset and migration reconciliation, #153 production native-editor cutover, #154 browser-editor/protocol/trust purge, #155 dependency/toolchain/JCEF/settings convergence, and #156 final compatibility/lifecycle/performance/release convergence are completed. #84 and the parent Leap Epic #52 are closed. These issues remain repository-visible acceptance/provenance records, not active migration work.

## Maintainer responsibilities

The maintainer is responsible for:

- enforcing the exact-final-HEAD merge gate;
- protecting repository/release credentials and branch rules;
- maintaining CI/static-analysis integrity rather than merely green status;
- triaging security reports;
- keeping architecture, migration ownership, compatibility, testing and release documentation synchronized with implementation;
- preventing already-merged Leap code from receiving sunk-cost protection;
- ensuring every temporary migration mechanism has a real deletion owner/criterion;
- separating implementation completion from publication authorization.

## Merge governance

The intended merge contract for `main` is pull-request-only, squash-only, linear history, no force-push/deletion, valid required checks, resolved review conversations, and no routine bypass. The live ruleset requires one GitHub Actions context, `Merge Gate`, with `strict_required_status_checks_policy: false`; base advancement alone does not require native strict freshness. Exact current-composition and semantic-interaction proof under [agent recovery](docs/engineering/agent-recovery.md) remains mandatory. The canonical `.github/merge-gate-policy.json` and actual `.github/workflows/build.yml` own the required `Merge Gate` graph. Trusted Head validation evidence, PR Metadata Safety and Dependency submission PR validation must succeed. Build, Test, Inspect code, Verify plugin and Dependency Review must succeed in ordinary validation; only the existing explicitly verified #467 replacement-evidence path permits their scoped skip with exact prior evidence identity and current-head hardening proof. Native Runtime Evidence and Starter Driver E2E must succeed when their trusted routes require them and be skipped when non-applicable under the existing gate. Do not interpret a skipped product check or historical evidence as current product runtime proof. Live repository/ruleset readback remains authoritative for observed enforcement.

A review PASS belongs to one exact PR HEAD SHA. If HEAD changes, review again. Material `UNKNOWN`, `UNVERIFIED`, or insufficient evidence blocks the dependent decision; retain the actual evidence status. Merge only the reviewed `expected_head_sha`, then verify resulting `main` SHA/tree/signature and post-main checks before closing the linked Task.

Repository squash merges construct the squash commit title from the PR title and leave the squash commit body blank. The authoritative `PR Metadata Safety` component therefore treats only the PR title as commit-message authority: it re-runs on metadata edits, validates the checked-out canonical `PR_TITLE/BLANK` policy, and fails closed on recognized GitHub Actions skip markers and `skip-checks: true`. PR bodies remain review/audit text and may quote upstream changelogs without becoming default-branch commit messages. The required PR job does not attempt administrator-level repository-settings readback with its restricted `GITHUB_TOKEN`; actual live-setting drift is a separate privileged hardening-readback responsibility. The canonical repository-settings policy pins `squash_merge_commit_title=PR_TITLE` and `squash_merge_commit_message=BLANK`, and privileged hardening readback reports drift from either setting. Automated/API squash merges must preserve the same title-only semantics. If a default-branch workflow is ever suppressed before a run exists, use the applicable exact-SHA recovery path and treat the original missing run as an audit anomaly rather than as PASS.

**#695 staged migration.** `PR Metadata Authority` is an independent read-only advisory candidate, not a new merge authorization. Keep the stable Build workflow name. An executed Head validation evidence step binds PR, base ref/SHA, HEAD, synthetic merge, repositories, draft, event and attempt to the actual canonical job. Metadata authority checks live identity, ordered merge parents and existing title safety for every supported event. Non-edited source events report current metadata validity only: they do not require trusted-base authority blob equality or establish product proof. For edited events, evidence admission additionally checks trusted base authority blobs, attempt-specific producer jobs and matching native checks. Pending is a distinct observation, not product success: any competing gate blocks pending admission; completed admission also rejects every non-success competing gate. Historical successful competitors do not invalidate the exact completed product observation. Edited-event evidence admission rejects missing, stale or ambiguous proof, legacy producers and authority blobs that differ from the trusted base. No polling, status publication or new write privileges. The integrated `Merge Gate` remains unchanged until independently verified native enforcement and source cutover; remove redundant legacy metadata replay after acceptance, not before. No permanent extra job or compatibility authority is intended.

Documentation-only pull requests may skip heavy product validation only when trusted Head validation evidence classifies every changed path against the trusted base-revision allowlist. `Build`, `Test`, `Inspect code`, and `Verify plugin` still materialize as component jobs and must report `success`; unknown paths, non-documentation changes, rename/copy provenance outside the allowlist, changed-file metadata failures, or classifier uncertainty fall back to full validation. `Merge Gate` remains the sole live required context in either path.

Repository hardening is owned separately from runtime Leap work. Runtime architecture acceptance never follows from repository CI green alone.

## Dependency update governance

Dependabot is a discovery and maintenance mechanism, not authority to merge a dependency change. Dependency pull requests never auto-merge and remain subject to the same exact-final-HEAD proof obligation as maintainer-authored changes.

- Security updates remain independent from routine version-update grouping unless a separately reviewed security-grouping policy explicitly says otherwise.
- Major updates remain individually visible as migration signals; do not blanket-ignore them merely to reduce notification volume.
- Gradle libraries/plugins/toolchain updates remain individually reviewable rather than being hidden in one generic batch.
- In `/webview`, only explicitly listed low-risk development tools may share a minor/patch version-update group. TypeScript, Vite, production dependencies, editor dependencies, and renderer dependencies remain individual update signals.
- GitHub Actions minor/patch version updates may be grouped as one workflow-maintenance unit; major updates remain individual.
- A bump that requires code, configuration, behavior, compatibility, or architecture migration must move to a dedicated owned issue/work item instead of being merged as a routine bot bump.
- Dependency grouping must never weaken Dependabot alert/security-update behavior, the merge gate, or release provenance.

## Release governance

Release/publication is a separate irreversible decision. Merging a pull request, passing CI, creating a draft release, or closing a runtime/hardening issue does not authorize Marketplace publication. Detailed tag, version, artifact, signing and recovery provenance is governed by the maintained release process and the completed Track #61 record.

## Evolution

If additional maintainers are added, this document must define nomination, approval, removal, inactivity, conflict-of-interest, security-response and release-authority rules before granting elevated repository permissions.
