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

- enforcing native merge requirements and necessary local validation;
- protecting repository/release credentials and branch rules;
- maintaining CI/static-analysis integrity rather than merely green status;
- triaging security reports;
- keeping architecture, migration ownership, compatibility, testing and release documentation synchronized with implementation;
- preventing already-merged Leap code from receiving sunk-cost protection;
- ensuring every temporary migration mechanism has a real deletion owner/criterion;
- separating implementation completion from publication authorization.

## Merge governance

The intended merge contract for `main` is pull-request-only, squash-only, linear history, no force-push/deletion, valid required checks, resolved review conversations, and no routine bypass. The live ruleset requires `Merge Gate` with non-strict freshness. Build, Test, Verify plugin, Dependency Review and dependency submission validation remain applicable; Native Runtime Evidence and Starter Driver E2E follow the existing trusted routes. Full Qodana runs on the existing weekly/manual and release paths. Do not claim skipped work passed. Review substantive changes and unresolved defects; satisfy native rules and guard concurrent merges, without mandatory exact-HEAD/current-composition certificates or previous-run replay.

Repository squash merges construct the squash commit title from the PR title and leave the squash commit body blank. PR title/body-only edits do not trigger product CI. A title containing GitHub Actions skip directives can suppress post-main push workflows; no standalone title checker is required. If a default-branch workflow is ever suppressed before a run exists, treat the original missing run as an audit anomaly rather than as PASS. Use an existing exact-SHA recovery path when supported. Dependency submission and Gradle cache seed are current-main publishers: dispatch on protected main to refresh current state; after main advances, this is not historical-SHA recovery. Preserve missing historical evidence as unverified; never represent the refresh as proof for that older SHA.

A base advance alone does not require a branch update under loose checks or establish merge readiness. Assess changes on the current base since validation for interactions with the PR; resolve conflicts and revalidate material interactions. Stop if material interaction risk remains unknown. Do not retarget an existing PR for merge. If the target branch must change, open a new PR for that target and require its own applicable validation before merge; close the superseded PR without merging. At merge preflight, confirm the intended base and that the required validation belongs to this PR and target. The non-strict native ruleset does not independently enforce this maintainer procedure; do not merge a retargeted PR on an old green check. No metadata replay or title/body-edit-triggered product CI is required.

Documentation-only pull requests may skip heavy product validation only when trusted Head validation evidence classifies every changed path against the trusted base-revision allowlist. `Build`, `Test`, and `Verify plugin` still materialize as component jobs and must report `success`; unknown paths, non-documentation changes, unavailable Git change ranges or classifier uncertainty fall back to full validation. Classify actual changed paths without Git rename/copy similarity inference: a move includes both its removed and added paths; a copy changes only the destination if its source is unchanged. `Merge Gate` remains the sole live required context in either path.

Workflow changes receive path-scoped actionlint, zizmor and direct CI tooling tests in Workflow checks. Third-party synthetic fixtures are optional local qualification on scanner changes; retain the local-call normalization negative control. The live GitHub ruleset, security settings, and actual workflow definitions are authoritative. Use native mergeability, required checks, review and readable live branch rules for ordinary PRs. At initial adoption, a settings or trust boundary change, relevant drift, incident recovery or an explicit release or external obligation, verify every affected control. Request targeted administrator evidence only where ordinary access is insufficient. Missing evidence remains unverified. Material drift or missing required evidence blocks the affected operation. Unrelated hidden fields do not block ordinary PRs. Keep fresh main and tag checks before publication. Runtime architecture acceptance never follows from repository CI green alone.

## Dependency update governance

Dependabot is a discovery and maintenance mechanism, not authority to merge a dependency change. Dependency pull requests never auto-merge. They satisfy native required checks and the applicable local validation/review route, without blanket exact-HEAD proof requirements.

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
