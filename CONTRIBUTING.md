# Contributing to MarkFlow

MarkFlow is maintained under a proof-obligation review discipline. Public visibility does not reduce the merge standard.

## Before changing code

- Search existing issues and pull requests first.
- Read `AGENTS.md`, the local [EG-AI-001 execution policy](docs/engineering/agent-execution-policy.md), [agent recovery](docs/engineering/agent-recovery.md), `docs/architecture/README.md`, and the focused subsystem/Task documentation.
- Treat the #78 product contract and accepted ADR 0001/0002 as architectural/product authority. Completed #79–#84 Tracks, #141, and #143–#156 are acceptance/migration provenance; they do not represent an active Leap backlog.
- Production editing is native IntelliJ `Document`/`Editor` authority with source-neutral derived presentation. The deleted browser editor, host↔web sync, source revisions, browser pool, editor loopback realm and editor JCEF lifecycle must not be restored as compatibility machinery.
- Mermaid/KaTeX are retained product renderer capabilities. Do not delete/rewrite them merely because their current editor adapter is superseded.
- Significant changes to source authority, native editor shell, projection semantics, renderer engine/runtime boundary, trust/resource/navigation policy, settings migration, compatibility, or release behavior require an explicit issue and architecture decision when not already covered by an accepted Task/ADR.
- Report suspected vulnerabilities privately as described in `SECURITY.md`.

## Development workflow

1. Start from a focused issue with explicit exit criteria and architecture dependency.
2. Branch from fresh current `main`.
3. Keep one coherent independently reviewable purpose per pull request.
4. For a new architecture migration, classify affected responsibilities explicitly (`RETAIN`, `EXTRACT`, `REPLACE`, `DELETE`, `TEMPORARY`, `UNRESOLVED`) rather than inheriting the closed Leap backlog.
5. Give every temporary mechanism an owner and deletion criterion.
6. Add tests/evidence appropriate to success, failure, recovery, regression, compatibility, lifecycle, edge, ownership and adversarial risk.
7. Open a pull request using the repository template.
8. Inspect the work-branch commit log since merge-base and the complete diff. **Before final CI/review**, consolidate/remove experiment, checkpoint, fixup, and superseded commits; record why no history rewrite is needed if already clean. GitHub Squash Merge is not branch-history cleanup.
9. If branch history is rewritten, use a safe leased ref update; re-run relevant checks on the rewritten exact HEAD. Resolve review conversations and required checks for that HEAD.
10. Re-review the exact final PR HEAD against fresh `main`, merge-base and live ruleset. Any SHA change invalidates the prior review PASS.
11. Squash-merge only the reviewed `expected_head_sha`.
12. Verify resulting `main` SHA/tree/signature and post-main checks before closing the Task.

### GitHub Actions lifecycle

Research, experiment, migration, and other temporary workflows should stay off protected default branch where practical. If an exceptional ephemeral workflow must land under `.github/workflows`, filenames beginning with `research-`, `temporary-`, `tmp-`, or `experiment-` must declare non-empty `# lifecycle-owner:` and `# lifecycle-retire:` header metadata. The owner identifies the responsible issue/campaign; the retirement declaration states the explicit deletion or consolidation condition.

Historical Actions runs/artifacts are not automatically evidence. Preserve them when a concrete issue, PR, R2A campaign, security/release decision, benchmark, or migration record consumes them as immutable proof. Orphaned temporary/research/one-off history with no such consumer may be deleted after exact workflow-ID/path/run-count validation; never delete evidence-bearing history solely for sidebar cosmetics. Old run history is not a reason to keep or recreate obsolete workflow source.

Any HEAD change invalidates the prior review PASS and prior exact-HEAD proof as approval of the new HEAD. The existing #467 replacement-evidence protocol is limited to explicitly verified product evidence and current-head hardening proof; it does not replace review of the new HEAD.

Recommended branch names:

```text
feat/123-short-description
fix/123-short-description
refactor/123-short-description
test/123-short-description
docs/123-short-description
chore/123-short-description
spike/123-short-description
task/123-short-description
```

Use Conventional Commit-style PR titles, for example:

```text
feat(editor): add native projection controller
refactor(renderer): extract Mermaid and KaTeX service
fix(trust): reject renderer resource traversal
docs(leap): reconcile migration ownership
```

The pull request title becomes the squash commit subject on `main`.

## Local validation

Run the checks relevant to the change. For a normal code change, the expected baseline is:

```shell
./gradlew check
./gradlew buildPlugin
./gradlew verifyPlugin
./gradlew testWebviewSource
```

The web validation remains required because #155 proved a retained renderer-only TypeScript/Vite/Node consumer after browser-editor purge. Gradle resolves the newest LTS from the `.nvmrc` channel selector `lts/*`, then provisions and verifies the exact official Node distribution. Exact offline reproduction uses the previously resolved version under [the dependency lifecycle](docs/engineering/dependency-toolchain-lifecycle.md); a globally installed `node`/`npm` is not a build prerequisite. Do not interpret retained web tooling as editor authority.

The committed IntelliJ run configurations intentionally keep local build and real-IDE acceptance separate:

- `Build Plugin` → `buildPlugin`: assemble/package the plugin (including retained renderer assets) without running the normal `check` lifecycle or Starter/Driver E2E.
- `Run Plugin` → `runIde`: launch the sandbox IDE with the developed plugin.
- `Run Tests` → `check`: run the normal Gradle verification/unit-test lifecycle.
- `Run E2E` → `integrationTest`: explicitly run the Starter/Driver real-IDE acceptance suite.
- `Run Verifications` → `verifyPlugin`: run Plugin Verifier compatibility checks.

`integrationTest` is a separately registered `testIdeUi` task and is intentionally not wired into `build`, `buildPlugin`, or `check`. E2E execution must be explicit. The shared local build configuration intentionally uses `buildPlugin`; use `Run Tests` for `check` rather than the broader Gradle `build` lifecycle.

Do not claim a check was run if it was not. Native editor/projection changes require real IntelliJ runtime scenarios where helper tests cannot prove behavior. Retained JCEF renderer changes require real renderer-runtime evidence where applicable.

## Review standard

CI green is necessary but not sufficient. Material `UNKNOWN`, `UNVERIFIED`, or insufficient evidence blocks the dependent decision; preserve the actual evidence status.

Review the exact final HEAD for functional correctness, source fidelity/native IntelliJ semantics, architecture/ownership, migration deletion criteria, lifecycle/stale-work/resource bounds, renderer continuity, error handling/diagnostics, trust boundaries, compatibility, performance evidence, complexity/dead code, failure/recovery/edge/adversarial coverage, scope, and documentation consistency.

Deleted browser-editor, source-sync, recovery, and editor-trust mechanisms are not compatibility surfaces. Reintroducing them requires a new independently accepted architecture proof.

## Release boundary

Merging implementation does not authorize publication. Marketplace/release publication is a separate irreversible gate governed by `docs/release/process.md`; completed Track #61 remains the provenance/design record for that process.
