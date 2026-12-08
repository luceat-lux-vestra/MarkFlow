# Targeted E2E development loop (#515)

Manual diagnostic runs are **not** canonical required PR checks and **not**
reviewed 89-case release acceptance. Keep the ordinary work branch private to
development until the final candidate is stable, because an open PR triggers the
normal broad Build workflow again on every push.

## Exact branch HEAD

Use the same explicit immutable commit and dispatch ref. Do not paste an older
SHA after the branch has moved.

```bash
REPO=luceat-lux-vestra/MarkFlow
BRANCH=ci/515-branch-targeted-e2e  # replace with the current work branch
SHA="$(gh api "repos/$REPO/git/ref/heads/$BRANCH" --jq '.object.sha')"
```

Both existing workflow names are registered on default branch; their
`workflow_dispatch` can be run with `--ref "$BRANCH"`. The dispatched
workflow version and tested checkout are both restricted to this branch HEAD
for targeted mode.

## One differential case — minimal real-IDE capture

```bash
gh workflow run full-differential-acceptance.yml -R "$REPO" \
  --ref "$BRANCH" -f target_sha="$SHA" -f mode=targeted \
  -f case_ids=mermaid-info
```

Multiple expanded case IDs can be comma-separated, for example
`mermaid-flowchart-large--block-01,mermaid-flowchart-large--block-02`.
The validator rejects duplicate, unknown, unsupported, degraded or
Preview-noncomparable case IDs. A targeted run uses the existing
`differentialContract=capture` and `differentialCaseIds` Gradle properties,
checks that **all selected cases actually ran**, retains the exact plugin ZIP
SHA-256, and records `TARGETED_DIFFERENTIAL_CAPTURED_UNVERIFIED`. All other
corpus cases intentionally remain `NOT_EXECUTED`.

## One Starter E2E suite, shard, or visual job

```bash
gh workflow run starter-driver-e2e-dispatch.yml -R "$REPO" \
  --ref "$BRANCH" -f mode=targeted -f target_sha="$SHA" \
  -f target_shard=derived-content \
  -f target_suite=com.algorist.markflow.e2e.MarkFlowStarterDifferentialManifestTest \
  -f differential_case_ids=mermaid-info
```

Omit `target_suite` to run every suite in an explicitly selected shard;
omit `differential_case_ids` to use the ordinary bounded manifest cohort.
The only valid case-specific combination is
`target_shard=derived-content` + the exact
`MarkFlowStarterDifferentialManifestTest` suite. Other allowed shards are
`canonical`, `core-editing`, `ordinary-markdown`, `lifecycle` and
`visual`. The visual option runs visual acceptance alone.
The independent no-JCEF `MarkFlowStarterHeadingRobotTest` now belongs to
`core-editing` (its retained evidence is under `core-editing/heading-robot`);
select that shard for the OS-click proof. The `derived-content` shard retains
both JCEF-enabled suites and the bounded Manifest phase ledger
(`manifest-progress.tsv`). Full mode runs each canonical proof once.
The `ordinary-markdown` shard runs `MarkFlowStarterSharedOrdinaryMarkdownTest`:
one no-JCEF IDE session with four distinct fixture projects (hard line break,
list indent, table and task list). The existing individual test classes remain
explicitly allowlisted for isolated `target_suite` diagnostics; they are not
added to the full CI matrix. The shared result must record all four claims,
exact source/package identity, one launch request, three project switches and
successful session return; no partial cohort can satisfy the required shard.
The shared process has an explicit 12-minute limit (the existing bounded
Manifest budget), within the unchanged 24-minute Gradle and 40-minute shard
limits. Individual isolated diagnostics retain the 10-minute Starter default.
The diagnostics gate independently requires one actual Starter IDE process
start and matching normal exit from JUnit stdout, plus the same PID between
IDEA's startup and shutdown markers in the fresh cohort log directory
(including numbered rotations). A launch-request counter alone is not proof.
For a local run, select the shared class or one individual diagnostic class
with `--tests` rather than running both.

The `core-editing` shard runs `MarkFlowStarterSharedCoreSmokeTest` (three original
Smoke proofs: thematic break, production persistence and reference definition,
one IDE across distinct fixture projects) and the independent
`MarkFlowStarterHeadingRobotTest`. Shared Core restores the exact UI theme ID using the original descriptor,
closes the retained Editor and checks the sole project path at each boundary;
clipboard/caret/column-mode cleanup and external reload remain in their proofs.
Each next fixture opens in a new frame in the same IDE process. The SDK invokes
the platform CloseProject action on the exact previous frame (not the currently
focused window); the action owns its required write-intent lock. The existing
bounded project transition waits for disposal and the sole successor project
before its proof. No application-wide project-opening preference is written.
The result requires exact source/package identity, ordered three claims, two
project switches, successful session return, a matching real Starter launcher
PID and native IDEA startup/shutdown. The Heading Robot has its own verified
process and log directory. The original `MarkFlowStarterSmokeTest` is available
only through explicit isolated `target_suite` diagnostics (three independent
launches, or select one original JUnit method locally with `--tests`). Shared
Core uses the same bounded 12-minute process limit as shared Ordinary; the
independent diagnostic and Heading limits are unchanged.

The separately named `Targeted E2E Diagnostic Gate` verifies the chosen
shard/visual result. It must never be treated as the required
`Starter Driver E2E Gate` or the repository's `Merge Gate`.

## Final complete candidate, separately from development

After code and reviewed ledger are frozen at a specific work-branch HEAD,
invoke the existing strict full corpus:

```bash
gh workflow run full-differential-acceptance.yml -R "$REPO" \
  --ref "$BRANCH" -f target_sha="$SHA" -f mode=full \
  -f controlled_reference=false
```

The strict full path still requires all 89 expanded cases, all 89 reviewed
ledger identities and a valid exact-source acceptance artifact. If reviewed
ledger prerequisites have not yet been established, the full run must fail
rather than infer success from controlled capture.

Then open the PR at the *same final candidate HEAD*. The repository's canonical
`Build` PR event must produce all applicable required checks and its
`Merge Gate` before squash merge. A successful manual targeted run does not
satisfy PR-required check contexts. If the candidate HEAD changes, rerun the
affected proof against the new SHA. Post-merge or release-candidate repeat
requirements (#348/#309) remain independent.

## Safety and maintenance

- `target_sha` must equal the SHA selected by `--ref` in targeted mode.
- Input suite/shard/case lists are allowlisted from the exact checked-out
  source; no shell commands or arbitrary Gradle tasks are accepted.
- `--mode full` rejects subset selectors.
- Existing named source-anchor / ownership / source-range diagnostic flags
  remain independent of the new targeted mode.
- The scheduled full differential workflow remains full-corpus only.
- A failure or missing source-bound result cannot be reclassified as accepted.
- Workflow topology edits require hardening/actionlint checks and the normal
  fail-closed exact-HEAD PR CI before merge.

## Reuse a plugin ZIP between targeted runs of one exact HEAD

Manual `mode=targeted` runs now look up completed successful runs of the two
allowlisted workflows in the **same repository and exact immutable source SHA**.
A subsequent targeted run can use an earlier Starter or Differential plugin
package; the first run after **any** HEAD change necessarily builds once.

The helper .github/scripts/targeted-e2e-artifact-reuse.py checks workflow/run
provenance, a non-expired run-bound artifact, source SHA, pinned platform,
producer scenario declaration, safe archive name, actual ZIP format and the
manifest SHA-256. It emits the current consumer's native scenario manifest
while preserving the verified plugin ZIP bytes. The current run reuploads its
validated package for the existing E2E job. Artifact lookup failures, expired
or malformed data, wrong SHA/platform and digest mismatches fall back to one
fresh `buildPlugin` invocation.

This reuse is disabled for canonical PR `workflow_call`, full manual validation,
scheduled full corpus and release-repeat paths. It does not reuse test results:
the selected real-IDE test still executes every time. Repo-scoped `actions: read`
is required only to fetch prior artifacts. No user-supplied artifact URI or
run ID can act as provenance. Check the actual discovery/verification steps and
ZIP hash before claiming a cache hit or runtime performance improvement.
