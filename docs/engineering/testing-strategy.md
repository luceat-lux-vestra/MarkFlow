# Testing Strategy

MarkFlow uses risk-based proof obligations. Helper-level tests are useful, but the changed contract must be exercised at the narrowest level that can actually falsify it. CI green is necessary, never sufficient.

## When CI runs each suite

Ordinary product PRs run packaging, platform and web tests, applicable native probes and policy checks. A trusted, complete change list permits deferring Starter, visual acceptance, Kover and Plugin Verifier to the main push. If classification fails, the ready PR runs full qualification.

Apply `run-full-e2e` to a ready PR to require the full suites through the same **Merge Gate**. Keep the label on subsequent revisions that need full qualification. Check the run for that request before merging. The main push reuses its own package and verifies the merged revision. A failed qualification disqualifies that revision from release. Keep the separate release-candidate and Qodana obligations.

Successful ordinary Starter runs retain the job verdict. On failure, download the one-day diagnostic artifact and extract `evidence.tar.zst` using `tar --zstd -xf evidence.tar.zst` on Linux. A targeted manual dispatch also returns its explicitly requested capture.

## Baseline automated checks

For ordinary code changes, maintain coverage across applicable layers:

- Kotlin/Gradle compilation and unit/platform tests;
- retained renderer/web TypeScript build and source-level tests while consumers remain;
- plugin packaging;
- IntelliJ Plugin Verifier against the declared compatibility target;
- static analysis with a version-compatible trustworthy scanner configuration.

## Contract-focused testing

### Source authority / fidelity

Cover:

- exact no-edit byte/text stability;
- supported lexically-local edits and preservation of unrelated whitespace/delimiters/fences/list markers/line endings/final newline;
- native dirty/save/undo/redo;
- external `Document`/VFS changes;
- malformed/ambiguous/unsupported source fallback rather than guessed reconstruction.

The shared `fixtures/markdown-fidelity/` corpus is fixture-integrity evidence only unless a runtime test actually exercises the target path.

### Native editor and projection

Cover real IntelliJ behavior for:

- one authoritative `Document` shared by native editor splits;
- attach/refresh/reveal/remove/dispose of projection without source mutation or source undo entries;
- caret/selection exact-source reveal around projected constructs;
- stale projection-plan rejection after source/config change;
- IME/composition, keymaps, multicaret and clipboard baseline;
- caret/selection/scroll/FileEditor state;
- repeated create/recreate/dispose and project close;
- JCEF unavailable with source editing still usable.

### Derived renderers

Mermaid/KaTeX renderer evidence must prove the **same production renderer service**, not a duplicate engine:

- Mermaid representative success/error corpus, theme/palette/size/zoom/error settings;
- KaTeX inline/display success/error and density;
- stale render result rejection;
- renderer unavailable/crash/restart/failure while source editing remains usable;
- source byte stability while rendering;
- split-editor independent presentation;
- deterministic artifact/runtime disposal and bounded caches/resources.

If JCEF is retained as a renderer backend, use real production renderer bundle/realm evidence for lifecycle/request/network/trust claims. API availability or a synthetic browser page is insufficient.

### Trust / resources / raw HTML

Use hostile fixtures for:

- raw HTML scripts/events/styles/active content and malformed input;
- local image `..`, encoded traversal, mixed separators, symlink escape, missing/unsupported/oversize media and decoded-size limits;
- navigation scheme allow/deny and explicit user action;
- renderer ambient network/filesystem/navigation denial;
- clipboard/file-import authority, collisions, partial failure/rollback/undo and read-only/non-local contexts when that feature is implemented;
- diagnostics redaction and bounded payloads.

### Post-purge architecture regression

The browser editor and host↔web/session/recovery editing protocol were removed by #154. Tests must not restore mechanism-only browser-editor harnesses merely to preserve historical coverage.

Where a historical test represented a real product invariant, prove that invariant against the native editor, source-neutral presentation, host-owned trust boundary, or retained derived-renderer runtime. Negative residue tests may assert that deleted editor mechanisms stay absent.

### Compatibility

Verify maintained IntelliJ APIs/runtime behavior rather than assuming compilation proves compatibility. Experimental/private APIs require explicit evidence. JCEF compatibility is tested only for responsibilities that actually retain JCEF; ordinary Markdown editing must be proven independently of JCEF availability.

### Performance / resources

Do not make performance claims without measurements. Identify workload, document size, environment, warm/cold state, metric and threshold.

Measure target bottlenecks before adding incremental parsing complexity, retained artifacts, renderer reuse, pooling, prewarm, caches or concurrency. Resource-retention claims require repeated lifecycle and bounded-lifetime evidence, not throughput alone.

The final Leap convergence matrix, quantitative regression tripwires, and release evidence contract are recorded in [leap-convergence-gate.md](./leap-convergence-gate.md).

## Manual/runtime evidence

Record IDE build, OS, scenario, expected behavior and observed result when helper tests cannot prove native editor, projection, inlay, renderer, accessibility or lifecycle semantics. Screenshots/log snippets may supplement but must not expose private document content.

## CI integrity

A job that reports success while its underlying scanner/test reports unacceptable findings is not a valid gate. Tool versions must be compatible, scanner/runtime exceptions investigated, and failure thresholds configured so required checks represent the actual policy.
