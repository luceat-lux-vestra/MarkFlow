# Dependabot dependency fast-lane policy

Tracked by R2A #114.

## Current policy

The production pilot is intentionally narrow:

> **Dependabot identity + trusted-base proof of a pure ordinary dependency bump**

Dependabot identity alone is insufficient. The decision is produced by
`.github/scripts/dependency-pr-fast-lane.py` loaded from the exact PR base
revision. Unsupported, malformed, mixed, or ambiguous changes fail closed to
the normal full CI path.

## Eligible dependency updates

### npm

A PR may use the fast lane when all changed files are confined to
`webview/package.json` / `webview/package-lock.json` and the manifest change
is limited to versions of existing dependencies.

This covers direct, development, and transitive lock-resolution updates.

Dependency add/remove, package scripts/metadata changes, lockfile schema/root
identity changes, added or removed paths, or mixed files fall back to full CI.

### Gradle

A PR may use the fast lane when the only changed file is
`gradle/libs.versions.toml`, catalog structure is unchanged, and every changed
version key belongs exclusively to `[libraries]`.

Any `[plugins]` version change remains full CI. This includes Kotlin,
IntelliJ Platform, Kover, Qodana, changelog, and other Gradle plugins.

Gradle wrapper, `build.gradle.kts`, `settings.gradle.kts`, workflow/policy,
product source/test/config, or unknown changes remain full CI.

## Fast-lane pre-merge evidence

A positive trusted fast-lane decision does **not** mean functional equivalence.

The required evidence is deliberately bounded:

- **Build** remains mandatory and executes `buildPlugin`, preserving
  dependency resolution, compilation, renderer build, and plugin packaging.
- **Test** runs ecosystem-specific low-cost validation:
  - npm: `./gradlew testWebviewDependencyContract`; build/dev dependencies are covered by the mandatory renderer/plugin build, while runtime renderer dependencies are exercised by the role-based renderer dependency contract
  - Gradle libraries: `./gradlew testClasses integrationTestClasses`
- **Dependency Review** remains mandatory with its existing severity gate.
- **Merge Gate** remains the single stable required context.

The following expensive full-product evidence becomes non-applicable only for a
trusted positive fast-lane decision:

- ordinary full JVM/runtime test execution and Kover artifact;
- Chromium Mermaid acceptance;
- Plugin Verifier;
- Native Runtime Evidence;
- Starter Driver E2E / visual evidence.

The normal product path applies to other PRs. Full Qodana is independent of PR fast-lane classification and runs on the existing weekly/manual/release paths.

## Cheap deterministic contract

The npm fast lane is intentionally classified by change shape rather than by a
dependency-name allowlist. Its cheap validation is role-based:

- build/dev dependencies are exercised by the mandatory TypeScript/Vite renderer
  build and plugin packaging;
- runtime renderer dependencies are exercised by
  `testWebviewDependencyContract`, backed by
  `renderer-dependency-contract.test.mjs`;
- transitive lock-resolution updates must still pass installation plus the same
  build and renderer contract.

The renderer contract keeps the reviewed Mermaid detector/corpus invariants and
executes the installed KaTeX engine through the same `renderToString` API and
fail-soft/trust/display-mode semantics used by the production browser backend.
This preserves the historical #454 Mermaid audit requirement while preventing a
runtime renderer dependency from receiving only a successful bundle build as
FAST evidence.

Adding or removing a dependency still falls back to full CI. A future runtime
renderer introduced through such a full-validation change must extend the
renderer contract before subsequent ordinary version bumps rely on the npm fast
lane; the classifier itself does not gain a per-dependency whitelist.

## Trust model

The workflow must:

1. compute the bounded Git change range from the event merge-base to PR HEAD with `--no-renames`. A move contributes a removal and an addition. A copy from an unchanged source contributes only the destination. Reject unsupported records.
2. load classifiers from the trusted event base SHA;
3. share that immutable range and its record count with all scope decisions; use GitHub's PR author for the dependency fast lane;
4. read merge-base/head dependency metadata from the same Git objects; for each required file (both npm manifest and lockfile, or the Gradle catalog), require the target-base bytes to match the merge-base bytes and the synthetic merge bytes to match the PR-head bytes, otherwise use full CI;
5. validate output shape; classifier self-tests run in workflow checks on changes;
6. fail closed to full CI on any unavailable/malformed input.

A PR that edits the workflow, classifier, build scripts, or other policy
surfaces cannot classify itself into the fast lane.

## Risk policy

This is an explicit velocity/correctness tradeoff. Routine dependency updates
need to demonstrate buildability, compilation, packaging, cheap deterministic
contracts, and dependency-security admission before merge. Expensive
full-product functional equivalence is not a blocking requirement for this
narrow class.

A functional regression that survives these checks is handled by fix or revert
after merge. Repeated or high-impact regressions are grounds to tighten or
disable the policy.

## Rollback

Rollback is intentionally simple: stop consuming
`dependency_fast_lane=true` and the existing full validation path resumes.
