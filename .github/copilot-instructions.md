# MarkFlow Copilot Instructions

Follow repository root `AGENTS.md`, `docs/architecture/README.md`, accepted ADR 0001/0002, and the focused issue.

Key constraints:

- IntelliJ `Document` is the sole mutable live Markdown authority; a native IntelliJ `Editor` edits that same `Document` directly.
- MarkFlow presentation is derived and source-neutral. Projection/inlays/folds/render artifacts never become a second editable source model.
- Do not introduce or preserve host↔web edit mutation, custom source revisions, attachment/ACK/recovery, browser flush durability, JS editor state, or JCEF editor readiness as target architecture.
- Reject stale parse/projection/render work using exact current source/config identity. Do not solve correctness with debounce, retries, sleeps, boolean guards, pooling, or prewarm.
- Unsupported/ambiguous/renderer-failed content must remain editable exact source.
- The Mermaid and KaTeX versions pinned in `webview/package.json` are the retained production renderer engines behind one derived-renderer service. Mermaid 13 keeps `layout: dagre` explicit and uses the approved Mermaid 13 default theme styling (the upstream `look` option was removed). Native presentation consumes that service; do not recreate deleted editor adapters or introduce duplicate engines.
- TypeScript/Vite/Node are retained only for the isolated renderer build; JCEF is an optional renderer backend. None may gate source editing.
- Local images/resources and external navigation are host-owned capabilities. Treat Markdown, raw HTML, links/resources and renderer inputs as untrusted.
- Already-merged Leap code gets no preservation credit. Use #141 responsibility classifications and explicit TEMPORARY deletion criteria.
- CI green is necessary but insufficient. Identify the current candidate and review scope. Re-review changed relevant content; unaffected advisory findings may be retained only with verified current applicability and composition. A prior-HEAD PASS is not a fresh current-HEAD final review. Required native/product evidence and current final-review coverage remain binding under the [repository review-evidence rules](../AGENTS.md#repository-governance). Review-only tools do not acquire maintainer execution or merge authority.
- Release/publication is a separate explicit gate.

Historical `plans/*`, old browser-editor tests, and current file/package structure are evidence only, not architecture authority.
