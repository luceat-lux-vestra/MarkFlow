# MarkFlow - Seamless WYSIWYG Markdown Editor

[![GitHub Stars](https://img.shields.io/github/stars/luceat-lux-vestra/MarkFlow?style=flat&label=Stars)](https://www.star-history.com/?repos=luceat-lux-vestra%2FMarkFlow&type=date)
[![Build](https://github.com/luceat-lux-vestra/MarkFlow/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/luceat-lux-vestra/MarkFlow/actions/workflows/build.yml)
[![Marketplace Version](https://img.shields.io/jetbrains/plugin/v/com.algorist.markflow)](https://plugins.jetbrains.com/plugin/index?xmlId=com.algorist.markflow)
[![Downloads](https://img.shields.io/jetbrains/plugin/d/com.algorist.markflow)](https://plugins.jetbrains.com/plugin/index?xmlId=com.algorist.markflow)
[![License](https://img.shields.io/github/license/luceat-lux-vestra/MarkFlow)](LICENSE)

MarkFlow is an IntelliJ IDEA plugin for WYSIWYG-first Markdown editing.

The Architecture Leap tracked by #52, #84, and #156 is complete. Current development builds on the native-editor architecture described below; the old browser-editor plans and migration mechanisms are historical evidence only.

## Current runtime

Production editing uses IntelliJ's platform text editor. The IntelliJ `Document` is the sole mutable Markdown authority, and MarkFlow augments that native editor with source-neutral presentation rather than maintaining a second browser editor.

Current behavior includes:

- Native IntelliJ editing for supported Markdown files (`.md`, `.markdown`, `.mdown`, `.mkdn`)
- In-place source-neutral Markdown projection with exact-source reveal/degradation
- Mermaid derived previews through the retained Mermaid engine
- KaTeX rendering for inline and block math through the retained KaTeX engine
- Markdown-aware native paste with safe fallback in parser-proven code blocks
- Host-owned local-image and external-navigation handling
- Source-preserved raw HTML with isolated/sanitized derived presentation
- Renderer-only TypeScript/Vite build integrated into Gradle plugin tasks

JCEF is an optional derived-renderer backend behind `markflow-jcef.xml`. If it is unavailable or disabled, rich renderer output degrades while native source editing, save, undo/redo, settings, and exact-source access remain available.

## Current architecture

ADR 0001 / PR #142 selected **IntelliJ-native authoritative editing + in-place source-neutral Markdown projection + isolated derived renderers**.

The current architecture has these non-negotiable properties:

- IntelliJ `Document` is the sole mutable live Markdown authority;
- a native IntelliJ `Editor` edits that same `Document` directly;
- MarkFlow owns derived presentation only, never a second editable Markdown model;
- browser/JCEF/JavaScript are removed from ordinary editing correctness;
- unsupported/ambiguous/renderer-failed content degrades to exact source;
- optional renderer/JCEF failure cannot make source editing unavailable;
- local resources and external navigation are host-owned capabilities.

ADR 0002 preserves renderer continuity across the native-editor migration. The retained production renderer versions are pinned in `webview/package.json`, reused behind one derived-renderer service and consumed by native inlays. Mermaid 12 keeps MarkFlow's established presentation contract explicit with classic look and Dagre layout rather than inheriting the new upstream defaults.

JCEF/TypeScript/Vite/Node may remain only for actual isolated renderer consumers after editor migration. They do not become editor authority again.

See `docs/architecture/README.md` and `docs/architecture/leap-migration-inventory.md`.

## Options

You can configure these in `Settings > Tools > MarkFlow`.

Current options include:

- **Native Editor:** Markdown body text, code blocks, and tables follow IntelliJ IDEA's active Editor Font and Color Scheme settings; headings scale from the editor font size using the IDE UI label font, KaTeX text color follows the editor foreground, and raw HTML previews use the Swing UI text-area font.
- **Mermaid:** Diagram theme (`IDE_SYNC` follows the active IDE palette; `LIGHT`/`DARK` override Mermaid diagrams and diagram cards only), Diagram size mode, Diagram zoom (%), Error display behavior
- **KaTeX:** Math font size (px), Display density

Legacy persisted `fontFamily` values are retained in `markflow.xml` and preserved when applying settings without exposing an unconsumed body-font control. Separately, removed browser-era settings (`previewOnlyByDefault`, `idleEvictAfterMs`, and user-selectable Mermaid security level) are ignored on load and are not written again; Mermaid rendering is fail-closed at `securityLevel: strict`.

MarkFlow compiles, runs unit tests, and pins its maintained full-product Starter/Driver acceptance to **IntelliJ IDEA 2026.3 / IU-263.7307.200**. The plugin declares minimum build **263** (IDEA 2026.3); 2026.2 and earlier are outside this release's compatibility range. Plugin Verifier independently checks the packaged artifact against the stable 263 host. The reviewed #339 raster goldens originated on 2026.2.3 and remain historical reference pixels; 2026.3 visual acceptance requires its own exact environment identity and real 263 revalidation rather than relabeling those files. The bundled **Web Browser (JCEF)** plugin (`com.intellij.modules.jcef`) is optional renderer infrastructure and never gates Markdown source editing.

<!-- Plugin description -->
( markdown, mermaid, latex-katex, raw-html, wysiwyg )

MarkFlow is a WYSIWYG-first Markdown editor for IntelliJ-based IDEs.

MarkFlow uses the native IntelliJ `Document`/`Editor` as the authoritative Markdown editing surface and adds source-neutral in-place presentation, Markdown-aware paste, host-owned resources/navigation, and source-preserved raw HTML presentation.

Mermaid and KaTeX remain supported through one isolated derived-renderer service. JCEF is optional renderer infrastructure; renderer failure does not gate source editing, save, undo/redo, or exact-source access.
<!-- Plugin description end -->

## Documentation

- [Documentation index](docs/README.md)
- [Architecture](docs/architecture/README.md)
- [Contributing](CONTRIBUTING.md)
- [Security policy](SECURITY.md)
- [Release process](docs/release/process.md)

Historical bootstrap plans are retained under [`plans/`](plans/README.md) for repository archaeology and are not current implementation guidance.

## License

MarkFlow is licensed under the Apache License 2.0. See [LICENSE](LICENSE) for the full license text.

[template]: https://github.com/JetBrains/intellij-platform-plugin-template
