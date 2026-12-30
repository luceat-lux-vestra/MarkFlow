# MarkFlow Engineering Instructions

## Mission

MarkFlow is an IntelliJ-platform WYSIWYG-first Markdown editor. The product goal is reliable, source-safe, responsive Markdown editing inside supported IntelliJ IDEs; preserving the current implementation is never a goal by itself.

The accepted Leap architecture is **IntelliJ-native authoritative editing with in-place source-neutral Markdown projection and isolated derived renderers**. The superseded browser editor/session/protocol stack has been purged; historical browser-editor code and plans are evidence only and must not be reintroduced as target architecture.

## Required reading

The common policy authority is EG-AI-001. For owner-authorized agent work governed by that policy, the approved maintainer runtime resolves this stable identifier through its owner-provisioned, access-controlled policy configuration. Verify the authenticated authoritative revision by immutable commit identity and exact applicable same-revision shared contract content, load them in the actual runtime, and retain that verified revision for the work unit. Re-resolve the current authority for a new authorized work unit. If the mapping, provenance, required policy content or runtime loading cannot be verified, stop governed work and obtain the approved configuration from the owner; do not infer a source or duplicate policy text. Private locators, credentials and runtime profiles stay outside the public repository.

This stable reference is not a copy of the shared policy. Public contributors prepare contributions under [CONTRIBUTING.md](CONTRIBUTING.md) and the local project contracts; review-only tools assess those target rules. Neither is the owner-authorized execution runtime or gains authority over its checkpoints, managed branch mutations, final merge or release decisions. No private access is required or granted to contribute or review; governed maintainer actions require the approved shared-policy load.

Read the local MarkFlow authorities in this order:

1. `README.md` for current shipped/runtime behavior and project status;
2. `docs/architecture/README.md` for architecture authority and accepted target invariants;
3. ADR 0001 and ADR 0002 for native source authority and Mermaid/KaTeX continuity;
4. GitHub issues #52 and #141 as historical Leap execution/inventory records when a migration decision needs provenance;
5. the focused current issue/Task and relevant tests/evidence;
6. [repository governance](GOVERNANCE.md), [product fidelity](docs/product/leap-capability-fidelity-contract.md), [development process](docs/engineering/development-process.md), [testing strategy](docs/engineering/testing-strategy.md), [dependency and toolchain lifecycle](docs/engineering/dependency-toolchain-lifecycle.md), [dependency policy](.github/dependency-update-policy.json), and [release process](docs/release/process.md) as applicable.

The historical `plans/*` documents and superseded implementation-specific tests are context/evidence only. They never override #78, accepted ADRs, reconciled Tracks, or the focused target Task.

## Repository governance

Repository/delivery hardening is separate from runtime Leap work. The repository permits squash merges only. CI green is necessary but never sufficient.

Trusted CodeQL `init` / `analyze` pin changes are pre-merge exercised inside the existing Merge-Gate-required read-only trusted-workflow validation lane using the representative Actions language, `build-mode: none`, local SARIF, and `upload: never`. That PR runtime output is untrusted compatibility evidence only and can never replace protected-main scheduled/manual CodeQL or release evidence; routine full PR CodeQL remains disabled.

Use GitHub native required checks and mergeability. Public contributor and review-only evidence must identify the reviewed candidate and relevant scope. Re-review changed relevant content. An earlier advisory finding may be cited only after comparing the prior and current diff and relevant file/content identities, confirming the covered content and its relevant evidence inputs (including dependencies and configuration) are unchanged and the current composition does not invalidate affected interactions, and recording both HEADs, the unchanged scope and the rationale. If applicability cannot be established, re-review it. A PASS describes only the candidate and scope actually reviewed, not fresh coverage of a later HEAD. Required native checks and applicable MarkFlow product evidence must establish the current candidate. A maintainer's required final review must establish current candidate coverage; prior-HEAD results are not fresh current-HEAD proof. Only owner-authorized maintainers applying the shared policy qualify final-review admission; exceptional coverage requires an explicit owner decision and applicable substitute evidence. Do not force history rewrites, whole-suite reruns, indiscriminate repeats or composition certificates merely because an unaffected base changed. Squash with the current guarded head and verify the result; never bypass live rules. Material unknowns affecting correctness or security block the dependent decision.

Optimize PR feedback and aggregate runner work with native cache/concurrency, simpler checks and real bottleneck reduction. Ordinary PRs run the fast route (plugin + renderer build, headless unit and webview source tests without Kover, workflow checks, and dependency/security checks); full qualification (Kover coverage, Plugin Verifier, Native Runtime Evidence, and Starter Driver E2E) runs on protected `main` pushes, manual dispatch, and PRs labeled `run-full-e2e`, while missing scope classification fails closed to full qualification. Keep required product/host proof where applicable; full Qodana runs through the existing scheduled/manual/release workflow. Keep independently applicable native IntelliJ Document authority, source fidelity, supported IDE compatibility, Plugin Verifier and actual product/runtime evidence distinct; one passing check does not establish another. Verify actual release-source/artifact identity. Keep credentials, private prompts, personal/confidential data and sensitive evidence out of public artifacts and checkpoints. Do not replay earlier PR CI or poll for prior results.

## Accepted architecture contracts

Every target change must respect or explicitly revise these contracts:

- IntelliJ `Document` is the **sole mutable live Markdown authority**.
- A native IntelliJ `Editor` edits that same `Document` directly.
- MarkFlow owns derived presentation only; projection, inlays, folds, images, Mermaid/KaTeX artifacts, and raw-HTML previews never become source authority.
- No second editable Markdown representation or correctness-critical browser mutation/ACK/recovery path exists in the target.
- Dirty/save/undo/redo and normal edit durability use intentional IntelliJ semantics, not browser flush, debounce, retry, or timer luck.
- No-edit presentation attach/refresh/reveal/dispose is source-byte-stable.
- Supported rich/native actions modify only the smallest justified lexical source region; ambiguous reconstruction degrades to exact source instead of guessing.
- Stale parse/projection/render work is inert unless it matches the current source/config identity.
- Unsupported, malformed, ambiguous, blocked, or renderer-failed content remains editable exact source.
- Optional renderer/JCEF failure never makes Markdown source editing unavailable.
- Local resources and external navigation are host-owned capabilities.
- Per-editor presentation and renderer-runtime lifecycles have explicit deterministic owners and bounded resources.

## Renderer continuity

Mermaid and KaTeX are supported product capabilities, not collateral browser-editor code.

The renderer migration completed by extracting one editor-independent service, attaching native presentation to that same service, cutting production editing over to the native editor, and deleting Crepe/CodeMirror-specific editor adapters.

The resulting invariants are:

- The Mermaid and KaTeX versions pinned in `webview/package.json` are the retained production renderer engines unless a separate accepted renderer decision replaces them; Mermaid 13 keeps `layout: dagre` explicit and adopts the approved Mermaid 13 default theme styling (the upstream `look` option was removed);
- there is one production renderer engine per capability and no browser-editor adapter/session authority;
- TypeScript/Vite/Node are renderer-only build/runtime dependencies;
- JCEF is an optional isolated renderer backend and never gates typing, save, undo/redo, settings, or exact-source fallback;
- do not reimplement Mermaid or TeX layout merely because editing is native/Kotlin, and do not recreate deleted Crepe/CodeMirror integration for convenience.

## Migration rules

Already-merged Leap code receives no preservation credit. The deleted CodeMirror/source-native editor, Crepe/Milkdown editor, host↔web edit protocol, custom revisions, attachment/ACK/recovery, browser leases/pools, loopback editor realm, editor request/CSP/navigation controls, JS editor state, and browser-only settings are historical migration mechanisms, not available target building blocks.

Classify by responsibility, not directory. A module can contain reusable renderer semantics and obsolete editor coupling at the same time.

Every `TEMPORARY` mechanism needs a named target owner and deletion criterion. Once replacement evidence and production ownership exist, mandatory purge is part of the migration; indefinite rollback architecture is not allowed.

Do not revive custom source revisions, epochs, ACKs, browser flush, whole-content reconstruction, retry loops, or bridge versioning unless a new proof shows an independent requirement that native `Document`/task identity cannot represent.

## Native IntelliJ discipline

- Use maintained IntelliJ Platform APIs; experimental/private APIs need an explicit compatibility decision and evidence.
- For any version-sensitive IntelliJ API/runtime/DOM claim, the authority is the repository's exact pinned `platformVersion` and the matching JetBrains release build/tag/source commit. Current upstream/main may be consulted only as comparative context and must never substitute for pinned-version evidence. Record the pinned release, build number, and source identity before changing implementation or test contracts based on platform behavior.
- The exact primary SDK and maintained full-product runtime authority is IDEA 2026.3 / IU-263.7307.200, `JetBrains/intellij-community` tag `idea/263.7307.200` at `c91871ae2864649d952825cff72569e3db0e7ac6`. Build 263 is also the supported compatibility floor; Plugin Verifier independently checks the stable primary artifact. Historical 2026.2.3 raster goldens may be used as reference pixels only after a real 263 run records its own environment identity; never relabel 262 evidence as 263 or weaken a check to make migration green.
- Make EDT/write-action/command requirements explicit.
- Preserve IntelliJ dirty/save/undo/redo behavior intentionally.
- Treat IME/composition, keymaps, multicaret, clipboard, accessibility, caret/selection/scroll, split editors, external document changes, project close, editor recreate/dispose, and JCEF-unavailable operation as ordinary scenarios.
- One per-editor presentation controller owns its listeners, inlays/folds, tasks and artifacts and disposes deterministically.
- Avoid detached background work and process-global mutable state.
- Derived work must carry enough source/config identity to reject stale results deterministically without becoming a second source revision protocol.

## Renderer / TypeScript discipline

When working on retained renderer infrastructure:

- keep editor-independent renderer contracts free of `Document` mutation authority and browser-editor session identity;
- use bounded source/config input and inert artifact or typed/redacted failure output;
- keep Mermaid/KaTeX engine semantics, palette/theme, size/zoom/error/density behavior, and failure corpus explicit;
- treat raw HTML as source-preserved data and sanitize/isolate only the derived preview;
- give JCEF/browser handlers, requests, listeners, timers, caches and processes explicit bounded owners when they actually remain;
- do not expose arbitrary filesystem/network/navigation authority;
- do not log full document or renderer source by default.

Do not create a browser editor adapter merely because renderer code is already TypeScript.

## Security

Treat Markdown, raw HTML, links, local-resource references, Mermaid input/configuration, image bytes, renderer input/output, and any retained renderer-runtime message boundary as untrusted.

Review changed trust boundaries for:

- raw HTML/script/event/style/active-content containment;
- local path normalization, traversal, symlink escape, media and size bounds;
- explicit external-navigation schemes and user action;
- renderer network/filesystem/navigation isolation;
- Mermaid security configuration;
- renderer/JCEF origin/request/CSP policy only when a retained renderer actually uses JCEF;
- clipboard/file import authority and rollback semantics;
- diagnostics redaction and bounded payloads.

Source-native editor CSP/request/loopback machinery is historical migration code, not target trust authority.

## Testing and evidence

Test the changed target contract at the narrowest level that can falsify it. Depending on risk, cover:

- source byte stability and lexical locality;
- native dirty/save/undo/redo/external-change behavior;
- projection attach/reveal/rebuild/dispose without source mutation;
- stale projection/render rejection;
- IME/keymap/multicaret/paste/caret/selection/scroll and split-editor behavior;
- Mermaid/KaTeX success/error/settings parity through the single renderer service;
- local resource/navigation and raw-HTML hostile cases;
- renderer unavailable/crash/restart with source editing still available;
- repeated editor/project/renderer lifecycle and bounded resources;
- large documents and rapid edits;
- supported IntelliJ versions and Plugin Verifier.

Do not restore deleted browser-editor mechanisms merely to reuse historical tests. If historical code is consulted, preserve only the product invariant and rewrite evidence against the native editor or retained renderer responsibility.

## Failure handling before remediation

A failing renderer/runtime test, screenshot/runtime observation, Qodana result,
Plugin Verifier result, hardening check, or CI signal is an observation, not a
patch target. Establish the root cause far enough to justify the owning layer
before changing implementation, tests/oracles, runtime evidence procedures,
static-analysis or verifier configuration, workflow policy, or the execution
environment.

UNKNOWN, UNVERIFIED, and INSUFFICIENT EVIDENCE remain fail-closed where the
unresolved point is material to the proposed remediation or merge judgment.
Do not weaken a valid test, evidence requirement, Qodana/Plugin Verifier
configuration, trust boundary, or repository policy merely to obtain green.

A deterministic/reproducible failure should be fixed rather than hidden by
reruns. A suspected transient, runner, IDE/platform, toolchain, or environment
failure may be rerun only when the available evidence makes that hypothesis
credible.

Revalidate materially affected behavior and satisfy current native checks without repeating unrelated validation.

## Review and merge

Review substantive changes and unresolved defects for:

- functional correctness and regressions;
- source authority/fidelity and native IntelliJ semantics;
- target architecture and ownership boundaries;
- migration classification and deletion criteria;
- lifecycle, concurrency, stale-work and resource bounds;
- renderer continuity and accidental duplicate engines;
- error handling, diagnostics and provenance;
- security/trust boundaries;
- API/platform compatibility;
- performance claims and evidence;
- duplication, complexity, dead code, hacks and accidental compatibility shims;
- failure/recovery/edge/adversarial cases;
- tests/evidence and documentation consistency.

Review depth follows the actual change and risk; respect current native merge requirements.

## Work discipline

- Keep each PR to one coherent independently reviewable purpose. Independent owners reconcile their own refs and evidence; do not mutate another owner's work or infer independence merely from disjoint paths. There is no repository-wide one-active-PR procedure; independent scope, ownership, live enforcement and product evidence remain binding.
- Preserve unrelated user changes.
- The #141/#143–#156 migration graph is closed. Do not revive or bundle its completed cutover/purge phases into new work; keep each new change focused on its current contract and evidence.
- Do not claim benchmark, compatibility, security, leak, lifecycle or runtime evidence that was not actually demonstrated.
- When a lower-level target choice remains `UNRESOLVED`, stop at the dedicated proof/ADR Task instead of silently preserving current mechanism.
