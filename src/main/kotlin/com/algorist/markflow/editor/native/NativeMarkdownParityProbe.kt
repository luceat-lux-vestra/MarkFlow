package com.algorist.markflow.editor.native

import com.google.gson.GsonBuilder
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorFactory
import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.event.EditorMouseEvent
import com.intellij.openapi.editor.markup.EffectType
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.event.EditorMouseEventArea
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VirtualFile
import java.awt.Font
import java.awt.event.MouseEvent
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.atomic.AtomicBoolean

/** Shell-neutral raw-native-Editor evidence for #152 ordinary Markdown/table projection parity. */
internal object NativeMarkdownParityProbe {
    private const val OUTPUT_FILE = "parity.json"
    private val started = AtomicBoolean(false)

    fun runIfRequested(project: Project): Boolean {
        val projectionOutput = System.getProperty(NativeProjectionProbe.OUTPUT_PROPERTY)
            ?.takeIf(String::isNotBlank) ?: return false
        if (!started.compareAndSet(false, true)) return true
        val output = Paths.get(projectionOutput).resolveSibling(OUTPUT_FILE)
        ApplicationManager.getApplication().invokeLater {
            Runner(output, project).run()
        }
        return true
    }

    private class Runner(
        private val output: Path,
        private val project: Project,
    ) {
        private val gson = GsonBuilder().setPrettyPrinting().create()
        private val cases = mutableListOf<CaseResult>()
        private var tempRoot: Path? = null
        private var editor: Editor? = null

        fun run() {
            ApplicationManager.getApplication().assertIsDispatchThread()
            try {
                check(!project.isDefault) { "#152 parity proof requires a real opened project" }
                check(!project.isDisposed) { "#152 parity proof project was already disposed" }
                val fixture = createFixture()
                val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(fixture.editor.document, 0L))
                check(plan.status == ProjectionPlanStatus.READY)
                val tableModel = NativeTableProjectionPlanner.plan(plan).single()

                case("fidelity-corpus-runtime-mapping") {
                    val root = repositoryRoot().resolve("fixtures/markdown-fidelity/cases")
                    check(Files.isDirectory(root)) { "#78 fidelity corpus root unavailable: $root" }
                    var tableModels = 0
                    FIDELITY_FIXTURES.forEachIndexed { index, id ->
                        val source = Files.readString(root.resolve("$id.md"), StandardCharsets.UTF_8)
                        val fixturePlan = NativeMarkdownProjectionPlanner.plan(
                            ProjectionSnapshot(
                                ProjectionSourceIdentity(index.toLong() + 1L, source, 0L)
                            )
                        )
                        check(fixturePlan.status == ProjectionPlanStatus.READY) { "$id degraded unexpectedly" }
                        check(fixturePlan.identity.source == source) { "$id lost exact source identity" }
                        fixturePlan.projections.forEach { projection ->
                            check(projection.sourceRange.isInside(source)) { "$id source range escaped fixture" }
                            projection.syntaxRanges.forEach { check(it.isInside(source)) { "$id syntax range escaped fixture" } }
                            projection.contentRanges.forEach { check(it.isInside(source)) { "$id content range escaped fixture" } }
                        }
                        if (id == "table-lexical-variants") {
                            tableModels = NativeTableProjectionPlanner.plan(fixturePlan).size
                            check(tableModels > 0) { "table fidelity fixture produced no parser-proven model" }
                        }
                        if (id == "links-and-references") {
                            val links = fixturePlan.projections.filter { it.kind == NativeProjectionKind.LINK }
                            check(links.isNotEmpty())
                            check(links.none { link ->
                                source.substring(link.sourceRange.startOffset, link.sourceRange.endOffset).startsWith("![")
                            }) { "image link subtree leaked into ordinary link projection" }
                        }
                    }
                    "fixtures=${FIDELITY_FIXTURES.size} exactIdentity=true rangesInBounds=true tableModels=$tableModels imageBoundary=true"
                }

                case("raw-html-safe-runtime") {
                    val source = Files.readString(
                        repositoryRoot().resolve("fixtures/markdown-fidelity/cases/raw-html-safe.md"),
                        StandardCharsets.UTF_8,
                    )
                    val rawPlan = NativeMarkdownProjectionPlanner.plan(
                        ProjectionSnapshot(ProjectionSourceIdentity(10_001L, source, 0L))
                    )
                    check(rawPlan.status == ProjectionPlanStatus.READY)
                    val projections = NativeRawHtmlProjectionPlanner.plan(rawPlan)
                    check(projections.size == 2) { "safe raw-HTML fixture produced ${projections.size} fragments" }
                    var rasterized = 0
                    projections.forEach { projection ->
                        check(projection.source == source.substring(projection.sourceRange.startOffset, projection.sourceRange.endOffset))
                        when (val sanitized = NativeRawHtmlSanitizer.sanitize(projection.source)) {
                            is NativeRawHtmlSanitizationResult.Safe -> {
                                val image = NativeSwingRawHtmlRenderer.rasterizeSanitized(sanitized.html)
                                check(image.width > 0 && image.height > 0)
                                check(image.width <= NativeSwingRawHtmlRenderer.MAX_WIDTH)
                                check(image.height <= NativeSwingRawHtmlRenderer.MAX_HEIGHT)
                                rasterized += 1
                            }
                            is NativeRawHtmlSanitizationResult.Blocked ->
                                error("safe raw-HTML fixture was blocked: ${sanitized.code}")
                        }
                    }
                    check(rawPlan.identity.source == source)
                    "fragments=${projections.size} safe=${projections.size} rasterized=$rasterized sourceStable=true"
                }

                case("raw-html-hostile-degraded-runtime") {
                    val source = Files.readString(
                        repositoryRoot().resolve("fixtures/markdown-fidelity/cases/raw-html-hostile.md"),
                        StandardCharsets.UTF_8,
                    )
                    val rawPlan = NativeMarkdownProjectionPlanner.plan(
                        ProjectionSnapshot(ProjectionSourceIdentity(10_002L, source, 0L))
                    )
                    check(rawPlan.status == ProjectionPlanStatus.READY)
                    val projections = NativeRawHtmlProjectionPlanner.plan(rawPlan)
                    check(projections.isNotEmpty()) { "hostile raw-HTML fixture produced no parser-owned fragments" }
                    val blocked = projections.count { projection ->
                        NativeRawHtmlSanitizer.sanitize(projection.source) is NativeRawHtmlSanitizationResult.Blocked
                    }
                    check(blocked == projections.size) {
                        "hostile raw-HTML fixture did not fail closed: blocked=$blocked fragments=${projections.size}"
                    }
                    check(rawPlan.identity.source == source)
                    "fragments=${projections.size} blocked=$blocked exactSourceFallback=true sourceStable=true"
                }

                case("ordinary-parser-table-boundary") {
                    val source = fixture.editor.document.text
                    val kinds = plan.projections.map { it.kind }.toSet()
                    val requiredKinds = setOf(
                        NativeProjectionKind.PARAGRAPH,
                        NativeProjectionKind.HEADING,
                        NativeProjectionKind.EMPHASIS,
                        NativeProjectionKind.STRONG,
                        NativeProjectionKind.STRIKETHROUGH,
                        NativeProjectionKind.LINK,
                        NativeProjectionKind.UNORDERED_LIST,
                        NativeProjectionKind.ORDERED_LIST,
                        NativeProjectionKind.LIST_ITEM,
                        NativeProjectionKind.BLOCK_QUOTE,
                        NativeProjectionKind.INLINE_CODE,
                        NativeProjectionKind.CODE_FENCE,
                        NativeProjectionKind.CODE_BLOCK,
                        NativeProjectionKind.THEMATIC_BREAK,
                        NativeProjectionKind.HARD_LINE_BREAK,
                        NativeProjectionKind.TABLE,
                        NativeProjectionKind.TABLE_HEADER,
                        NativeProjectionKind.TABLE_ROW,
                    )
                    check(kinds.containsAll(requiredKinds)) {
                        "missing parity projection kinds: ${requiredKinds - kinds}"
                    }
                    plan.projections.forEach { projection ->
                        check(projection.sourceRange.isInside(source))
                        projection.syntaxRanges.forEach { check(it.isInside(source)) }
                        projection.contentRanges.forEach { check(it.isInside(source)) }
                    }
                    val link = plan.projections.single { it.kind == NativeProjectionKind.LINK }
                    check(link.syntaxRanges.size == 2)
                    check(link.contentRanges.size == 1)
                    check(tableModel.sourceRange.contains(tableModel.sourceRange.startOffset))
                    check(tableModel.sourceRange.contains(tableModel.sourceRange.endOffset - 1))
                    check(!tableModel.sourceRange.contains(tableModel.sourceRange.endOffset)) {
                        "table parser range end must remain outside the active construct"
                    }
                    "allKinds=true parserRanges=true linkSyntax=true halfOpenBoundary=true tableRows=${tableModel.rows.size}"
                }

                val sourceBefore = fixture.editor.document.text
                val stampBefore = fixture.editor.document.modificationStamp

                case("ordinary-native-presentation-source-neutral") {
                    fixture.editor.caretModel.moveToOffset(fixture.afterTableOffset)
                    fixture.editor.selectionModel.removeSelection()
                    val tableFallback = NativeTablePresentationController(
                        fixture.editor,
                        richPresentationEnabled = { false },
                    )
                    val controller = NativePresentationController(
                        editor = fixture.editor,
                        richPresentationEnabled = { true },
                        tablePresentation = tableFallback,
                    )
                    try {
                        val evidence = controller.evidenceSnapshot()
                        check(evidence.planStatus == ProjectionPlanStatus.READY)
                        check(evidence.ownedFolds > 0) { "ordinary fallback installed no owned folds" }
                        check(evidence.ownedHighlighters > 0) { "ordinary fallback installed no highlighters" }
                        val thematicBreak = requireNotNull(controller.currentPlan)
                            .projections
                            .single { projection -> projection.kind == NativeProjectionKind.THEMATIC_BREAK }
                        check(
                            fixture.editor.foldingModel.allFoldRegions.any { fold ->
                                fold.isValid &&
                                    !fold.isExpanded &&
                                    fold.startOffset == thematicBreak.sourceRange.startOffset &&
                                    fold.endOffset >= thematicBreak.sourceRange.endOffset &&
                                    fold.placeholderText.isNotEmpty() &&
                                    fold.placeholderText.all { char -> char == '─' }
                            }
                        ) {
                            "thematic break was not projected as a collapsed rule fold over parser-owned source"
                        }
                        check(
                            evidence.listModels == 2 &&
                                evidence.listRows == 2 &&
                                evidence.listInlays == 2 &&
                                evidence.listFullyConcealed == 2 &&
                                evidence.listMarkers == listOf("-", "1.")
                        ) {
                            "simple lists did not install native list presentation: " +
                                "models=${evidence.listModels} rows=${evidence.listRows} inlays=${evidence.listInlays} " +
                                "concealed=${evidence.listFullyConcealed} markers=${evidence.listMarkers}"
                        }
                        check(
                            evidence.blockQuoteModels == 1 &&
                                evidence.blockQuoteInlays == 1 &&
                                evidence.blockQuoteFolds == 2 &&
                                evidence.blockQuoteFullyConcealed == 1
                        ) {
                            "simple blockquote did not install native quote-block presentation: " +
                                "models=${evidence.blockQuoteModels} inlays=${evidence.blockQuoteInlays} " +
                                "folds=${evidence.blockQuoteFolds} concealed=${evidence.blockQuoteFullyConcealed}"
                        }
                        check(
                            evidence.indentedCodeModels == 1 &&
                                evidence.indentedCodeInlays == 1 &&
                                evidence.indentedCodeFolds > 0 &&
                                evidence.indentedCodeFullyConcealed == 1
                        ) {
                            "indented code did not install native code-block presentation: " +
                                "models=${evidence.indentedCodeModels} inlays=${evidence.indentedCodeInlays} " +
                                "folds=${evidence.indentedCodeFolds} concealed=${evidence.indentedCodeFullyConcealed}"
                        }
                        val indentedRenderer = fixture.editor.inlayModel
                            .getBlockElementsInRange(0, fixture.editor.document.textLength)
                            .mapNotNull { inlay -> inlay.renderer as? NativeIndentedCodeInlayRenderer }
                            .single()
                        check(indentedRenderer.displayCode.trimEnd() == "val indented = 2") {
                            "indented-code native block did not remove only presentation indentation"
                        }

                        val currentPlan = requireNotNull(controller.currentPlan)
                        val strikethrough = currentPlan.projections
                            .single { it.kind == NativeProjectionKind.STRIKETHROUGH }
                        check(strikethrough.syntaxRanges.size == 2)
                        check(strikethrough.syntaxRanges.all { range ->
                            fixture.editor.foldingModel.getFoldRegion(range.startOffset, range.endOffset)?.isExpanded == false
                        }) { "strikethrough delimiters were not concealed in the real IDE" }
                        check(fixture.editor.markupModel.allHighlighters.any { highlighter ->
                            highlighter.isValid &&
                                highlighter.startOffset == strikethrough.sourceRange.startOffset &&
                                highlighter.endOffset == strikethrough.sourceRange.endOffset &&
                                highlighter.getTextAttributes(fixture.editor.colorsScheme)?.effectType == EffectType.STRIKEOUT
                        }) { "strikethrough projection did not install a native strikeout effect" }

                        val emphasis = currentPlan.projections
                            .single { it.kind == NativeProjectionKind.EMPHASIS }
                        val strong = currentPlan.projections
                            .single { it.kind == NativeProjectionKind.STRONG }
                        val inlineCode = currentPlan.projections
                            .single { it.kind == NativeProjectionKind.INLINE_CODE }
                        val link = currentPlan.projections
                            .single { it.kind == NativeProjectionKind.LINK }

                        fun semanticRange(projection: NativeProjection): ProjectionRange =
                            if (projection.kind == NativeProjectionKind.LINK) {
                                projection.contentRanges.single()
                            } else {
                                projection.sourceRange
                            }

                        fun semanticHighlighter(projection: NativeProjection) = semanticRange(projection).let { range ->
                            requireNotNull(
                                fixture.editor.markupModel.allHighlighters.singleOrNull { highlighter ->
                                    highlighter.isValid &&
                                        highlighter.startOffset == range.startOffset &&
                                        highlighter.endOffset == range.endOffset
                                }
                            ) { "missing semantic highlighter for ${projection.kind}" }
                        }

                        fun semanticAttributes(projection: NativeProjection) =
                            requireNotNull(semanticHighlighter(projection).getTextAttributes(fixture.editor.colorsScheme)) {
                                "semantic highlighter for ${projection.kind} has no text attributes"
                            }

                        check(semanticAttributes(emphasis).fontType and Font.ITALIC != 0) {
                            "emphasis projection did not install native italic semantics"
                        }
                        check(semanticAttributes(strong).fontType and Font.BOLD != 0) {
                            "strong projection did not install native bold semantics"
                        }
                        check(semanticAttributes(inlineCode).backgroundColor != null) {
                            "inline-code projection did not install an explicit native code semantic"
                        }
                        check(inlineCode.syntaxRanges.isNotEmpty())
                        inlineCode.syntaxRanges.forEach { range ->
                            check(fixture.editor.foldingModel.getFoldRegion(range.startOffset, range.endOffset)?.isExpanded == false) {
                                "inline-code delimiters were not concealed: $range"
                            }
                        }
                        fixture.editor.caretModel.moveToOffset(inlineCode.sourceRange.endOffset)
                        inlineCode.syntaxRanges.forEach { range ->
                            check(fixture.editor.foldingModel.getFoldRegion(range.startOffset, range.endOffset)?.isExpanded == true) {
                                "inline-code boundary caret did not reveal exact source: $range"
                            }
                        }
                        fixture.editor.caretModel.moveToOffset(fixture.afterTableOffset)

                        val expectedLink = requireNotNull(
                            fixture.editor.colorsScheme.getAttributes(EditorColors.REFERENCE_HYPERLINK_COLOR)
                        ) { "IDE color scheme has no maintained hyperlink attributes" }
                        val linkRange = link.contentRanges.single()
                        val linkHighlighter = semanticHighlighter(link)
                        check(linkHighlighter.startOffset == linkRange.startOffset &&
                            linkHighlighter.endOffset == linkRange.endOffset) {
                            "link semantic highlighter did not target the visible label range"
                        }
                        check(linkHighlighter.textAttributesKey == EditorColors.REFERENCE_HYPERLINK_COLOR) {
                            "link semantic highlighter did not retain the maintained hyperlink key"
                        }
                        check(linkHighlighter.layer == HighlighterLayer.ADDITIONAL_SYNTAX + 1) {
                            "link semantic highlighter lost deterministic precedence over bundled Markdown markup"
                        }
                        check(linkHighlighter.targetArea == HighlighterTargetArea.EXACT_RANGE) {
                            "link semantic highlighter no longer targets the exact visible label"
                        }
                        val actualLink = semanticAttributes(link)
                        check(actualLink.foregroundColor == expectedLink.foregroundColor)
                        check(actualLink.effectColor == expectedLink.effectColor)
                        check(actualLink.effectType == expectedLink.effectType) {
                            "link projection did not use maintained hyperlink semantics"
                        }

                        check(link.syntaxRanges.size == 2)
                        link.syntaxRanges.forEach { range ->
                            check(fixture.editor.foldingModel.getFoldRegion(range.startOffset, range.endOffset) != null) {
                                "link syntax range was not concealed: $range"
                            }
                        }
                        fixture.editor.caretModel.moveToOffset(link.sourceRange.endOffset)
                        link.syntaxRanges.forEach { range ->
                            check(fixture.editor.foldingModel.getFoldRegion(range.startOffset, range.endOffset)?.isExpanded == true) {
                                "link boundary caret did not reveal exact source: $range"
                            }
                        }
                        check(fixture.editor.document.text == sourceBefore)
                        check(fixture.editor.document.modificationStamp == stampBefore)
                        "ownedFolds=${evidence.ownedFolds} ownedHighlighters=${evidence.ownedHighlighters} listBlocks=true quoteBlock=true emphasisItalic=true strongBold=true strikethroughEffect=true inlineCodeSemantic=true inlineCodeReveal=true indentedCodeBlock=true linkHyperlink=true linkConceal=true boundaryReveal=true sourceStable=true"
                    } finally {
                        Disposer.dispose(controller)
                    }
                }

                case("ordinary-accessibility-source-fallback") {
                    fixture.editor.caretModel.moveToOffset(fixture.afterTableOffset)
                    fixture.editor.selectionModel.removeSelection()
                    val tableFallback = NativeTablePresentationController(
                        fixture.editor,
                        richPresentationEnabled = { false },
                    )
                    val controller = NativePresentationController(
                        editor = fixture.editor,
                        richPresentationEnabled = { false },
                        tablePresentation = tableFallback,
                    )
                    try {
                        val evidence = controller.evidenceSnapshot()
                        check(evidence.planStatus == ProjectionPlanStatus.READY)
                        check(evidence.ownedFolds == 0)
                        check(evidence.ownedHighlighters == 0)
                        check(evidence.listModels == 2)
                        check(evidence.listInlays == 0)
                        check(evidence.listFolds == 0)
                        check(evidence.indentedCodeModels == 1)
                        check(evidence.indentedCodeInlays == 0)
                        check(evidence.indentedCodeFolds == 0)
                        check(evidence.sourceFallbacks == 1L)
                        check(fixture.editor.document.text == sourceBefore)
                        check(fixture.editor.document.modificationStamp == stampBefore)
                        "sourceFallback=true folds=0 highlighters=0 sourceStable=true stampStable=true"
                    } finally {
                        Disposer.dispose(controller)
                    }
                }

                fixture.editor.caretModel.moveToOffset(fixture.afterTableOffset)
                val table = NativeTablePresentationController(fixture.editor)
                try {
                    case("table-native-presentation-source-neutral") {
                        table.applyPlan(plan)
                        val evidence = table.evidenceSnapshot()
                        check(evidence.tableModels == 1)
                        check(evidence.ownedInlays == 1)
                        check(evidence.ownedFolds == 2)
                        check(fixture.editor.document.text == sourceBefore)
                        check(fixture.editor.document.modificationStamp == stampBefore)
                        "models=1 inlays=1 folds=2 sourceStable=true stampStable=true"
                    }

                    case("table-caret-selection-and-end-boundary-reveal") {
                        fixture.editor.caretModel.moveToOffset(tableModel.firstContentOffset)
                        table.refreshActivity(plan)
                        check(table.evidenceSnapshot().ownedInlays == 0)
                        check(table.evidenceSnapshot().ownedFolds == 0)

                        fixture.editor.caretModel.moveToOffset(tableModel.sourceRange.endOffset)
                        fixture.editor.selectionModel.removeSelection()
                        table.refreshActivity(plan)
                        check(table.evidenceSnapshot().ownedInlays == 1) {
                            "caret at half-open table end incorrectly kept source revealed"
                        }
                        check(table.evidenceSnapshot().ownedFolds == 2)

                        fixture.editor.selectionModel.setSelection(
                            tableModel.sourceRange.startOffset + 1,
                            tableModel.sourceRange.endOffset,
                        )
                        table.refreshActivity(plan)
                        check(table.evidenceSnapshot().ownedInlays == 0)
                        check(table.evidenceSnapshot().ownedFolds == 0)
                        fixture.editor.selectionModel.removeSelection()
                        fixture.editor.caretModel.moveToOffset(fixture.afterTableOffset)
                        table.refreshActivity(plan)
                        check(fixture.editor.document.text == sourceBefore)
                        check(fixture.editor.document.modificationStamp == stampBefore)
                        "caretReveal=true selectionReveal=true endBoundaryInactive=true sourceStable=true"
                    }

                    case("table-mouse-inlay-reveal") {
                        fixture.editor.caretModel.moveToOffset(fixture.afterTableOffset)
                        fixture.editor.selectionModel.removeSelection()
                        table.refreshActivity(plan)
                        val inlays = fixture.editor.inlayModel
                            .getBlockElementsInRange(0, fixture.editor.document.textLength)
                            .filter { it.renderer is NativeTableInlayRenderer }
                        check(inlays.size == 1) { "expected one native table block inlay, observed ${inlays.size}" }
                        val inlay = inlays.single()
                        inlay.update()
                        val bounds = inlay.bounds ?: error("native table inlay has no runtime bounds")
                        val click = MouseEvent(
                            fixture.editor.contentComponent,
                            MouseEvent.MOUSE_CLICKED,
                            System.currentTimeMillis(),
                            0,
                            bounds.x + bounds.width / 2,
                            bounds.y + bounds.height / 2,
                            1,
                            false,
                            MouseEvent.BUTTON1,
                        )
                        val inlayOffset = inlay.offset.coerceIn(0, fixture.editor.document.textLength)
                        val editorEvent = EditorMouseEvent(
                            fixture.editor,
                            click,
                            EditorMouseEventArea.EDITING_AREA,
                            inlayOffset,
                            fixture.editor.offsetToLogicalPosition(inlayOffset),
                            fixture.editor.offsetToVisualPosition(inlayOffset),
                            false,
                            null,
                            inlay,
                            null,
                        )
                        check(table.handleMouseReveal(editorEvent)) {
                            "registered table mouse handler path did not reveal the runtime inlay"
                        }
                        val evidence = table.evidenceSnapshot()
                        check(click.isConsumed) { "table mouse handler did not consume the handled left click" }
                        check(evidence.mouseReveals == 1L)
                        check(evidence.ownedInlays == 0 && evidence.ownedFolds == 0)
                        check(fixture.editor.caretModel.primaryCaret.offset == tableModel.firstContentOffset)
                        check(fixture.editor.document.text == sourceBefore)
                        check(fixture.editor.document.modificationStamp == stampBefore)
                        "mouseEvent=true runtimeInlay=true listenerHandlerPath=true eventConsumed=true mouseReveal=true caretAtFirstCell=true sourceStable=true"
                    }
                } finally {
                    table.dispose()
                }

                case("footnote-native-presentation-source-neutral") {
                    val source = """Text with a footnote reference.[^manual-note]

[^manual-note]: Footnote definition text.

Tail
"""
                    val footnoteEditor = createIsolatedSourceEditor("footnote-parity.md", source)
                    try {
                        footnoteEditor.contentComponent.setSize(1000, 700)
                        footnoteEditor.contentComponent.doLayout()
                        val tailOffset = source.indexOf("Tail") + 1
                        footnoteEditor.caretModel.moveToOffset(tailOffset)
                        footnoteEditor.selectionModel.removeSelection()
                        val stampBefore = footnoteEditor.document.modificationStamp

                        val parent = NativePresentationController(
                            editor = footnoteEditor,
                            richPresentationEnabled = { true },
                        )
                        val referenceRange: ProjectionRange
                        try {
                            val plan = requireNotNull(parent.currentPlan)
                            val reference = plan.projections.single {
                                it.kind == NativeProjectionKind.FOOTNOTE_REFERENCE
                            }
                            val definition = plan.projections.single {
                                it.kind == NativeProjectionKind.FOOTNOTE_DEFINITION
                            }
                            referenceRange = reference.sourceRange
                            check(source.substring(reference.sourceRange.startOffset, reference.sourceRange.endOffset) ==
                                "[^manual-note]")
                            check(source.substring(definition.sourceRange.startOffset, definition.sourceRange.endOffset) ==
                                "[^manual-note]: Footnote definition text.")

                            var evidence = parent.footnoteEvidenceSnapshot()
                            check(evidence.models == 2)
                            check(evidence.references == 1 && evidence.definitions == 1)
                            check(evidence.ownedInlays == 2)
                            check(evidence.ownedFolds == 2)
                            check(evidence.ownedHighlighters == 1)
                            check(evidence.fullyPresented == 2) {
                                "real IDE did not install both footnote presentations: $evidence"
                            }
                            check(footnoteEditor.document.text == source)
                            check(footnoteEditor.document.modificationStamp == stampBefore)

                            footnoteEditor.caretModel.moveToOffset(referenceRange.startOffset + 2)
                            parent.refreshNow()
                            evidence = parent.footnoteEvidenceSnapshot()
                            check(evidence.fullyPresented == 1) {
                                "reference caret did not reveal exact footnote source: $evidence"
                            }
                            check(footnoteEditor.document.text == source)
                            check(footnoteEditor.document.modificationStamp == stampBefore)

                            footnoteEditor.caretModel.moveToOffset(tailOffset)
                            parent.refreshNow()
                            check(parent.footnoteEvidenceSnapshot().fullyPresented == 2)
                        } finally {
                            Disposer.dispose(parent)
                        }

                        footnoteEditor.caretModel.moveToOffset(tailOffset)
                        val clickPlan = NativeMarkdownProjectionPlanner.plan(
                            ProjectionSnapshot.capture(footnoteEditor.document, 0L)
                        )
                        verifyForeignFootnoteFoldOwnership(footnoteEditor, clickPlan, referenceRange, tailOffset)
                        val clickController = NativeFootnotePresentationController(footnoteEditor)
                        try {
                            clickController.applyPlan(clickPlan, true)
                            val clickInlay = footnoteEditor.inlayModel
                                .getInlineElementsInRange(0, footnoteEditor.document.textLength)
                                .single { inlay ->
                                    (inlay.renderer as? NativeFootnoteMarkerRenderer)?.role ==
                                        FootnoteRole.REFERENCE
                                }
                            clickInlay.update()
                            val bounds = requireNotNull(clickInlay.bounds) {
                                "real-IDE footnote reference inlay has no bounds"
                            }
                            val click = MouseEvent(
                                footnoteEditor.contentComponent,
                                MouseEvent.MOUSE_CLICKED,
                                System.currentTimeMillis(),
                                0,
                                bounds.x + bounds.width / 2,
                                bounds.y + bounds.height / 2,
                                1,
                                false,
                                MouseEvent.BUTTON1,
                            )
                            val offset = clickInlay.offset.coerceIn(0, footnoteEditor.document.textLength)
                            val editorEvent = EditorMouseEvent(
                                footnoteEditor,
                                click,
                                EditorMouseEventArea.EDITING_AREA,
                                offset,
                                footnoteEditor.offsetToLogicalPosition(offset),
                                footnoteEditor.offsetToVisualPosition(offset),
                                false,
                                null,
                                clickInlay,
                                null,
                            )
                            check(clickController.handleMouseReveal(editorEvent))
                            check(click.isConsumed)
                            check(footnoteEditor.caretModel.primaryCaret.offset == referenceRange.startOffset)
                            check(clickController.evidenceSnapshot().mouseReveals == 1L)
                            check(footnoteEditor.document.text == source)
                            check(footnoteEditor.document.modificationStamp == stampBefore)
                        } finally {
                            clickController.dispose()
                        }

                        val file = requireNotNull(
                            FileDocumentManager.getInstance().getFile(footnoteEditor.document)
                        ) {
                            "real-IDE footnote editor lost its authoritative VirtualFile"
                        }
                        FileDocumentManager.getInstance().saveDocument(footnoteEditor.document)
                        check(Files.readString(Path.of(file.path), StandardCharsets.UTF_8) == source) {
                            "saved footnote bytes differ from the authoritative Document"
                        }

                        file.refresh(false, false)
                        val reopenedFile = requireNotNull(
                            LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(file.path))
                        ) {
                            "saved footnote file disappeared from disk before reopen"
                        }
                        val reopenedDocument = requireNotNull(
                            FileDocumentManager.getInstance().getDocument(reopenedFile)
                        ) {
                            "saved footnote file did not reload into a Document"
                        }
                        FileDocumentManager.getInstance().reloadFromDisk(reopenedDocument)
                        val reopenedStampBefore = reopenedDocument.modificationStamp

                        val reopenedEditor = EditorFactory.getInstance().createEditor(
                            reopenedDocument,
                            project,
                            reopenedFile,
                            false,
                        )
                        try {
                            reopenedEditor.caretModel.moveToOffset(tailOffset)
                            val reopened = NativePresentationController(
                                editor = reopenedEditor,
                                richPresentationEnabled = { true },
                            )
                            try {
                                val reopenedEvidence = reopened.footnoteEvidenceSnapshot()
                                check(reopenedEvidence.models == 2)
                                check(reopenedEvidence.fullyPresented == 2) {
                                    "saved/recreated editor did not restore footnote presentation: $reopenedEvidence"
                                }
                                check(reopenedEditor.document.text == source)
                                check(reopenedEditor.document.modificationStamp == reopenedStampBefore)
                            } finally {
                                Disposer.dispose(reopened)
                            }
                        } finally {
                            EditorFactory.getInstance().releaseEditor(reopenedEditor)
                        }

                        "models=2 references=1 definitions=1 inlays=2 folds=2 highlighters=1 " +
                            "caretReveal=true mouseReveal=true eventConsumed=true navigation=false " +
                            "saveReopen=true savedBytes=true sourceStable=true stampStable=true foreignFoldOwnership=true"
                    } finally {
                        EditorFactory.getInstance().releaseEditor(footnoteEditor)
                    }
                }

                case("table-accessibility-source-fallback") {
                    fixture.editor.caretModel.moveToOffset(fixture.afterTableOffset)
                    val accessible = NativeTablePresentationController(
                        fixture.editor,
                        richPresentationEnabled = { false },
                    )
                    try {
                        accessible.applyPlan(plan)
                        val evidence = accessible.evidenceSnapshot()
                        check(evidence.tableModels == 1)
                        check(evidence.ownedInlays == 0 && evidence.ownedFolds == 0)
                        check(evidence.accessibilityFallbacks == 1L)
                        check(fixture.editor.document.text == sourceBefore)
                        check(fixture.editor.document.modificationStamp == stampBefore)
                        "sourceVisible=true inlays=0 folds=0 accessibilityFallback=1 sourceStable=true"
                    } finally {
                        accessible.dispose()
                    }
                }

                case("rapid-edit-caret-regeneration") {
                    val document = fixture.editor.document
                    val original = document.text
                    val controller = NativePresentationController(fixture.editor)
                    try {
                        val startedAt = System.nanoTime()
                        repeat(20) { index ->
                            WriteCommandAction.writeCommandAction(project)
                                .withName("MarkFlow #152 Rapid Projection Proof")
                                .run<RuntimeException> {
                                    document.insertString(document.textLength, "\nrapid-$index *value*\n")
                                }
                            fixture.editor.caretModel.moveToOffset(document.textLength)
                            check(controller.refreshNow() == ProjectionApplyResult.APPLIED)
                            val identity = requireNotNull(controller.currentPlan).identity
                            check(identity.source == document.text)
                            check(identity.modificationStamp == document.modificationStamp)
                        }
                        check(document.text.startsWith(original))
                        val elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L
                        "iterations=20 exactIdentity=true caretMovement=true projectionApplied=true elapsedMs=$elapsedMs"
                    } finally {
                        Disposer.dispose(controller)
                    }
                }

                case("large-representative-document-baseline") {
                    val largeSource = buildString {
                        repeat(750) { index ->
                            append("## Heading ").append(index).append('\n')
                            append("Paragraph with *emphasis*, **strong**, `code`, and [link](https://example.invalid/")
                                .append(index).append(").\n\n")
                            append("- item ").append(index).append("\n\n")
                        }
                        append("| Name | Value |\n| --- | --- |\n| tail | 1 |\n")
                    }
                    val planStartedAt = System.nanoTime()
                    val largePlan = NativeMarkdownProjectionPlanner.plan(
                        ProjectionSnapshot(
                            ProjectionSourceIdentity(1L, largeSource, 0L)
                        )
                    )
                    val planElapsedMs = (System.nanoTime() - planStartedAt) / 1_000_000L
                    check(largePlan.status == ProjectionPlanStatus.READY)
                    check(largePlan.projections.size > 4_000) {
                        "large representative corpus produced unexpectedly few projections: ${largePlan.projections.size}"
                    }
                    largePlan.projections.forEach { projection ->
                        check(projection.sourceRange.isInside(largeSource))
                        projection.syntaxRanges.forEach { check(it.isInside(largeSource)) }
                        projection.contentRanges.forEach { check(it.isInside(largeSource)) }
                    }
                    check(NativeTableProjectionPlanner.plan(largePlan).size == 1)
                    "sourceLength=${largeSource.length} projections=${largePlan.projections.size} rangesInBounds=true table=1 planElapsedMs=$planElapsedMs"
                }

                finish("PASS")
            } catch (failure: Throwable) {
                if (cases.none { it.id == "probe-internal-failure" }) {
                    cases += CaseResult("probe-internal-failure", "INCOMPLETE", failureDetail(failure))
                }
                finish("INCOMPLETE")
            } finally {
                cleanup()
            }
        }

        private fun repositoryRoot(): Path {
            val absoluteOutput = output.toAbsolutePath().normalize()
            return absoluteOutput.parent?.parent?.parent
                ?: error("cannot derive repository root from parity output path: $absoluteOutput")
        }

        private fun createIsolatedSourceEditor(fileName: String, source: String): Editor {
            val root = requireNotNull(tempRoot) { "native parity temp root is unavailable" }
            val path = root.resolve(fileName)
            Files.writeString(path, source, StandardCharsets.UTF_8)
            val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
                ?: error("native parity VirtualFile unavailable for $fileName")
            val document = FileDocumentManager.getInstance().getDocument(file)
                ?: error("native parity Document unavailable for $fileName")
            check(document.text == source)
            return EditorFactory.getInstance().createEditor(document, project, file, false)
        }


        private fun verifyForeignFootnoteFoldOwnership(
            editor: Editor,
            plan: NativeProjectionPlan,
            reference: ProjectionRange,
            tailOffset: Int,
        ) {
            val source = editor.document.text
            val stamp = editor.document.modificationStamp
            val folding = editor.foldingModel
            editor.caretModel.moveToOffset(tailOffset)
            // Enclose the reference without sharing its exact range or leaving an
            // endpoint strictly inside it. The foreign owner remains distinct.
            val start = reference.startOffset - 1
            val end = reference.endOffset + 1
            check(start >= 0 && end < tailOffset)
            var region: FoldRegion? = null
            folding.runBatchFoldingOperationDoNotCollapseCaret {
                region = folding.addFoldRegion(start, end, "Foreign")
                region?.isExpanded = true
            }
            val foreign = checkNotNull(region) { "IDE rejected the enclosing foreign fold fixture" }
            val controller = NativeFootnotePresentationController(editor)
            try {
                check(foreign.isValid && foreign.isExpanded && !foreign.shouldNeverExpand())
                controller.applyPlan(plan, true)
                check(controller.evidenceSnapshot().fullyPresented == 2) {
                    "expanded enclosing foreign fold blocked independent footnote presentation"
                }
                check(foreign.isValid && foreign.isExpanded)
                folding.runBatchFoldingOperationDoNotCollapseCaret {
                    foreign.isExpanded = false
                }
                controller.applyPlan(plan, true)
                check(controller.evidenceSnapshot().fullyPresented == 1) {
                    "collapsed foreign fold did not block its overlapping footnote"
                }
                check(foreign.isValid && !foreign.isExpanded)
                folding.runBatchFoldingOperationDoNotCollapseCaret {
                    foreign.isExpanded = true
                }
                controller.applyPlan(plan, true)
                check(controller.evidenceSnapshot().fullyPresented == 2) {
                    "footnote presentation did not recover after the foreign fold expanded"
                }
                check(foreign.isValid && foreign.isExpanded)
                check(editor.document.text == source && editor.document.modificationStamp == stamp)
                check(editor.caretModel.primaryCaret.offset == tailOffset)
                controller.dispose()
                check(foreign.isValid && foreign.isExpanded) {
                    "disposing footnote presentation altered the foreign fold owner"
                }
                check(editor.document.text == source && editor.document.modificationStamp == stamp)
                check(editor.caretModel.primaryCaret.offset == tailOffset)
            } finally {
                try {
                    controller.dispose()
                } finally {
                    folding.runBatchFoldingOperationDoNotCollapseCaret {
                        if (foreign.isValid) folding.removeFoldRegion(foreign)
                    }
                }
            }
        }

        private fun createFixture(): Fixture {
            val base = project.basePath?.let(Paths::get) ?: error("#152 parity project base unavailable")
            val root = Files.createTempDirectory(base, ".markflow-native-parity-")
            tempRoot = root
            val path = root.resolve("parity.md")
            val source = """# Heading

Paragraph with *emphasis*, **strong**, ~~struck~~, `code`, and [link](https://example.invalid/).\
Hard-break continuation.

> quote

- unordered

1. ordered

```kotlin
val fenced = true
```

    val indented = 2

---

| Name | Value |
| --- | --- |
| alpha | beta |

After table
"""
            Files.writeString(path, source, StandardCharsets.UTF_8)
            val file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path)
                ?: error("#152 parity VirtualFile unavailable")
            val document = FileDocumentManager.getInstance().getDocument(file)
                ?: error("#152 parity Document unavailable")
            check(document.text == source)
            val rawEditor = EditorFactory.getInstance().createEditor(document, project, file, false)
            editor = rawEditor
            check(rawEditor.document === document)
            rawEditor.contentComponent.setSize(1200, 900)
            rawEditor.contentComponent.doLayout()
            return Fixture(
                file = file,
                editor = rawEditor,
                afterTableOffset = source.indexOf("After table") + 2,
            )
        }

        private fun case(id: String, block: () -> String) {
            check(cases.none { it.id == id }) { "duplicate #152 parity case id: $id" }
            val result = try {
                CaseResult(id, "PASS", block())
            } catch (failure: Throwable) {
                CaseResult(id, "FAIL", failureDetail(failure))
            }
            cases += result
            if (result.outcome != "PASS") throw ProbeCaseFailure(id, result.detail)
        }

        private fun finish(verdict: String) {
            output.parent?.let(Files::createDirectories)
            Files.writeString(
                output,
                gson.toJson(
                    Evidence(
                        schemaVersion = 1,
                        ideBuild = ApplicationInfo.getInstance().build.asString(),
                        verdict = verdict,
                        cases = cases,
                    )
                ),
                StandardCharsets.UTF_8,
            )
        }

        private fun cleanup() {
            val current = editor
            if (current != null && !current.isDisposed) {
                runCatching { EditorFactory.getInstance().releaseEditor(current) }
            }
            editor = null
            tempRoot?.let { root -> runCatching { root.toFile().deleteRecursively() } }
            tempRoot = null
        }

        private fun failureDetail(failure: Throwable): String = buildString {
            append(failure.javaClass.name)
            failure.message?.takeIf(String::isNotBlank)?.let { append(": ").append(it.take(400)) }
        }
    }

    private data class Fixture(
        val file: VirtualFile,
        val editor: Editor,
        val afterTableOffset: Int,
    )

    private data class CaseResult(val id: String, val outcome: String, val detail: String)
    private data class Evidence(
        val schemaVersion: Int,
        val ideBuild: String,
        val verdict: String,
        val cases: List<CaseResult>,
    )

    private class ProbeCaseFailure(id: String, detail: String) : RuntimeException("$id: $detail")

    private val FIDELITY_FIXTURES = listOf(
        "mixed-list-markers",
        "headings-and-delimiters",
        "strikethrough",
        "code-forms-and-fences",
        "thematic-break-variants",
        "links-and-references",
        "table-lexical-variants",
        "whitespace-and-blank-lines",
        "line-endings-lf",
        "line-endings-crlf",
        "line-endings-no-trailing-newline",
        "repeated-similar-blocks",
        "paste-boundaries",
    )
}
