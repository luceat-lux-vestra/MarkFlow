# Release and Publication Process

Release/publication is a separate irreversible gate from implementation merge.

This document defines the repository-level release boundary and authorization discipline. Track #61 completed the publication-path design and implementation for immutable tags, version/artifact identity, signing, provenance, and recovery. This document is the maintained operational contract after that Track's closure; closure of #61 does not authorize any particular release or weaken the per-release evidence and maintainer-authorization requirements below.

The operational recovery procedure for an ambiguous or partial Marketplace publication is maintained in [`recovery.md`](./recovery.md).

## Principles

- A merged PR is not release authorization.
- Agent completion or CI success is not publication authorization. A release must be created explicitly by an authorized maintainer.
- Marketplace/signing credentials must only be exercised after an explicit release decision and only through the `jetbrains-marketplace` GitHub Environment.
- Release evidence must refer to the exact commit/artifact being published.
- A pending publication identity is a fail-closed lock, not evidence that Marketplace publication failed.
- An existing release version/tag must never be rewritten or reused for different source during recovery.

## Release candidate checklist

Before publication, record and verify:

1. exact `main` commit SHA selected for release;
2. changelog/release notes accurately describing user-visible changes and known limitations;
3. clean build/test/static-analysis results for that commit;
   - prefer reusing a **scheduled or manually dispatched CodeQL** run from protected `main` for the **exact current candidate SHA**, with all three successful matrix jobs and retained, downloadable SARIF reports verified at release time (no arbitrary age limit) (zero High/Critical findings). If no such evidence exists, run **CodeQL → Run workflow** manually with `candidate_sha` equal to current `main` and retain the run URL and three artifacts. PR CodeQL status alone is not reusable release evidence; a different/stale SHA requires another qualifying scan. This preflight does not create a GitHub Release;
4. plugin packaging and IntelliJ Plugin Verifier results for the supported compatibility envelope, including any maintained forward-compatibility probes;
5. Starter/Driver acceptance on the authoritative stable IntelliJ IDEA 2026.3 / IU-263.7307.200 full-product runtime: one exact candidate ZIP packaged once, one recorded SHA-256, all required parallel shards, and the canonical whole-product journey consuming that same artifact;
6. deterministic #339 visual acceptance on stable IDEA 2026.3 must pass against the reviewed historical raster reference under the independently reviewed 2026.3 environment identity and the exact recorded visual-environment identity, using the same exact packaged plugin artifact; baseline changes are never auto-accepted by CI;
7. for a final #309/release candidate, dispatch the dedicated `Release Candidate Starter E2E` workflow on protected `main` with `target_sha` equal to that exact main HEAD. Its reused Starter authority must pass, then the automatic `Release Candidate Canonical Repeat` workflow must pass on a fresh runner/IDE process against the exact packaged plugin artifact. Ordinary standalone `Starter Driver E2E` runs are post-main/product diagnostics only and do not create release-candidate repeats. The follow-up is bound to the dedicated parent's `workflow_run.id` and `workflow_run.head_sha`, accepts only trusted first-attempt full main acceptance, records the parent run/SHA/plugin digest in retained evidence, and fails closed if the follow-up itself is rerun. This repeat is evidence, not a retry path. Real no-JCEF native-editing and retained-JCEF renderer evidence remain required within their maintained scope;
8. the quantitative projection/render/bundle regression tripwires in `docs/engineering/leap-convergence-gate.md` passing on the exact release candidate;
9. manual smoke scenarios only for behavior that cannot be deterministically automated, with the unautomated boundary recorded rather than substituting manual observation for available CI evidence;
10. security-sensitive changes and dependency updates reviewed;
11. generated release artifact identity/checksum retained where practical;
12. rollback/withdrawal plan understood.

The release-blocking full-product Starter/Driver runtime is stable IntelliJ IDEA 2026.3 / IU-263.7307.200. The `Verify plugin` CI job independently checks its own Gradle-built compatibility-test ZIP on the stable 263 SDK, also the new minimum supported build. This compatibility result does not establish the identity of the separate signature-verified publication ZIP; any explicitly scoped additional compatibility probes remain informational unless a release decision requires them. Earlier releases retain their original compatibility metadata; IDEA 2026.2 and earlier cannot install a new 263-floor release. An unreleased EAP full-product run is not a prerequisite for Marketplace publication. A workflow rerun never converts a deterministic red Starter shard or canonical journey into acceptable evidence.

**Important authorization limitation:** GitHub tag rules currently protect `v*` tags against update/deletion but do **not** require a successful preflight before initial tag or public Release creation. Even a successful CodeQL dispatch does not enforce public-release creation; repository maintainers must review the exact-SHA results before publishing. The existing Marketplace job runs **after** a public Release event. The maintainer has explicitly prioritized CI optimization and accepted the interim risk: routine PR CodeQL is now disabled, with weekly protected-main CodeQL and explicit exact-SHA manual scans retained. Qodana, tests, dependency review and Merge Gate remain PR requirements. Newly merged changes may remain without CodeQL analysis until the weekly run or a manual release-candidate scan; public GitHub Release creation still lacks a non-bypassable approval boundary. Issue #404 remains open until that separate public-publication boundary is proven.

**Marketplace post-publication defense (issue #404 Stage B):** For **new Marketplace publications only**, after the existing release-identity recovery check, the `released` workflow requires exact release tag SHA **equals current reviewed main SHA** and a successful trusted `schedule` or `workflow_dispatch` CodeQL run for that exact SHA, regardless of when the run completed. Both eligible run types use the same three-language fail-closed SARIF verdict and evidence format; scheduled scanning still publishes standard default-branch Code Scanning alerts. The three exact-SHA SARIF artifacts must be present, unexpired, downloadable and pass the same High/Critical verdict again; CodeQL artifacts currently have 90-day retention, so older evidence can only be reused while its original artifacts are actually accessible (otherwise run CodeQL again); incomplete, canceled, retagged, wrong-source, stale or mismatched evidence fails closed *before signing or Marketplace publication*. Already-published identity replay remains a read-only no-op under the existing recovery checks, without requiring a new current-main CodeQL scan. This prevents an improperly checked public GitHub Release from automatically shipping to Marketplace, **but the GitHub Release itself is already public** at this point. It cannot serve as the final proof required to remove PR-time CodeQL. Manual UI/API release creation and direct tag creation remain bypassable until an authorized release-creation boundary is configured and tested.

Automatic Marketplace publication is triggered only by a stable GitHub Release (`released`). Publication tags use stable `vMAJOR.MINOR.PATCH` identity and the JetBrains plugin version is the same SemVer with the leading `v` removed. The production release job is bound to the `jetbrains-marketplace` GitHub Environment; environment protection/ref policy and the four publication/signing secret names are live administrative prerequisites rather than repository-source claims.

The release workflow accepts only stable `vMAJOR.MINOR.PATCH` tags with major version 1 or greater as immutable release identity. It resolves the tag to a commit, requires that commit to be reachable from reviewed `main`, derives the effective plugin version by removing exactly the leading `v`, builds with that exact version, and verifies the archive's `META-INF/plugin.xml` version and SHA-256 before any Marketplace credential is used.

For a new publication, the workflow first builds the exact candidate, then explicitly signs it and verifies that signature. The signature-verified `*-signed.zip` is the repository publication identity: its digest is recorded by the preflight, it is covered by GitHub build-provenance attestation, and the same signed archive is used for Marketplace publication and the GitHub Release asset. `publishPlugin` is invoked with `signPlugin` excluded so no post-attestation re-signing can change the publication subject.

The workflow records a pending release-identity asset only after signed-artifact validation and attestation. A rerun with a pending identity stops for manual recovery instead of guessing whether Marketplace publication completed. A completed identity may be replayed only when the tag, source commit, signed artifact name, and signed artifact digest all match; an existing tag/version is never rewritten or repointed automatically. The preflight helper and its fixtures are non-publishing and do not require Marketplace credentials.

## Publication authorization

Publication requires an explicit maintainer decision after reviewing the release candidate evidence. Do not infer authorization from issue/PR closure.

Recovery of an already-started release also requires explicit maintainer authorization before any Marketplace retry, release-asset mutation, published-marker upload, or Marketplace withdrawal. See [`recovery.md`](./recovery.md).

## Post-publication verification

After publishing:

- verify the expected version is present at the intended Marketplace distribution path/state;
- verify the GitHub Release signed artifact and recorded release identity agree;
- verify the signed artifact's GitHub attestation (for example with `gh attestation verify <artifact> -R luceat-lux-vestra/MarkFlow`);
- verify release metadata and notes;
- perform a clean-install smoke test when practical;
- record any incident or unexpected incompatibility as a new issue rather than silently patching release history.

If workflow execution fails after the pending identity is uploaded, do not infer publication failure from workflow failure or from delayed public visibility. Follow [`recovery.md`](./recovery.md) and classify the Marketplace state as `Exists`, `Absent`, or `Unknown`; `Unknown` fails closed.

## Hotfixes

Hotfix urgency does not waive the exact-final-HEAD merge gate or release gate. Scope may be minimized, but correctness, compatibility, security, and artifact verification remain required.
