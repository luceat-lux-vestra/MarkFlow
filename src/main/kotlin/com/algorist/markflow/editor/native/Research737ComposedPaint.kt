package com.algorist.markflow.editor.native

import com.google.gson.GsonBuilder
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.impl.view.IterationState
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.util.ui.accessibility.ScreenReader
import java.awt.Color
import java.awt.Font
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Robot
import java.awt.Toolkit
import java.awt.image.BufferedImage
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

/**
 * Research-only installed-editor discriminator on the pinned SDK.
 * Actual installed-editor layout decision and displayed pixels, with an independent
 * scheme-font raster and a fixture-local foreground control. Research only: the
 * pinned IterationState is inspected read-only; no production dependency or cache mutation.
 */
internal object Research737ComposedPaint {
    private const val TOKEN = "WavyGlyph"
    private val rows =
        listOf(
            Row("plain", "Plain WavyGlyph end", "PLAIN", emptySet()),
            Row("italic", "Italic *WavyGlyph* end", "ITALIC", setOf(NativeProjectionKind.EMPHASIS)),
            Row("bold", "Bold **WavyGlyph** end", "BOLD", setOf(NativeProjectionKind.STRONG)),
            Row(
                "triple",
                "Combined ***WavyGlyph*** end",
                "BOTH",
                setOf(NativeProjectionKind.EMPHASIS, NativeProjectionKind.STRONG),
            ),
            Row(
                "strong-outer",
                "Outer **outer *WavyGlyph* outer** end",
                "BOTH",
                setOf(NativeProjectionKind.EMPHASIS, NativeProjectionKind.STRONG),
            ),
            Row(
                "emphasis-outer",
                "Outer *outer **WavyGlyph** outer* end",
                "BOTH",
                setOf(NativeProjectionKind.EMPHASIS, NativeProjectionKind.STRONG),
            ),
            Row(
                "link",
                "Link [***WavyGlyph***](https://example.invalid/737) end",
                "BOTH",
                setOf(NativeProjectionKind.EMPHASIS, NativeProjectionKind.STRONG, NativeProjectionKind.LINK),
            ),
        )
    private val source = (rows.map { it.text } + "Tail caret here.").joinToString("\n\n", postfix = "\n")
    private val semanticKinds = setOf(NativeProjectionKind.EMPHASIS, NativeProjectionKind.STRONG, NativeProjectionKind.LINK)
    private val forcedStyles = linkedMapOf("BOLD" to Font.BOLD, "ITALIC" to Font.ITALIC, "BOTH" to (Font.BOLD or Font.ITALIC))

    fun run(
        project: Project,
        destination: Path,
        expectJcef: Boolean,
    ) {
        check(!onEdt { ScreenReader.isActive() })
        val countsBefore = owners()
        val base = requireNotNull(project.basePath)
        val temp = Files.createTempDirectory(Path.of(base), ".markflow-research-737-")
        val path = temp.resolve("composed-style.md")
        Files.createDirectories(destination)
        Files.writeString(path, source, StandardCharsets.UTF_8)
        val file = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
        val manager = project.getService(FileEditorManager::class.java)
        val report =
            linkedMapOf<String, Any>(
                "schema" to "markflow-research-737/owned-reveal-v1",
                "ideBuild" to ApplicationInfo.getInstance().build.asString(),
                "expectJcef" to expectJcef,
                "sourceSha256" to digest(source.toByteArray(StandardCharsets.UTF_8)),
                "sourceLength" to source.length,
                "ownersBefore" to listOf(countsBefore.first, countsBefore.second),
            )
        try {
            val editorList =
                onEdt {
                    manager.openFile(file, false)
                    manager.getEditors(file).toList()
                }
            val owner = editorList.filterIsInstance<MarkFlowOwnedNativeFileEditor>().single()
            val bundled = editorList.filterIsInstance<TextEditor>().filter { it !== owner }
            val doc = onEdt { requireNotNull(FileDocumentManager.getInstance().getDocument(file)) }
            val editor = owner.editor
            check(bundled.isNotEmpty())
            val tail = source.indexOf("Tail caret here.") + 2
            onEdt {
                manager.setSelectedEditor(file, MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID)
                editor.caretModel.moveToOffset(tail)
                editor.selectionModel.removeSelection()
                editor.scrollingModel.scrollVertically(0)
                editor.scrollingModel.scrollHorizontally(0)
                editor.contentComponent.requestFocusInWindow()
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            var ready = onEdt { selectedAndVisible(manager, file, owner) }
            while (!ready && System.nanoTime() < deadline) {
                Thread.sleep(75)
                ready = onEdt { selectedAndVisible(manager, file, owner) }
            }
            check(ready) { "research editor not selected, laid out and visible" }

            check(!ApplicationManager.getApplication().isDispatchThread) { "screen capture requires background runner" }
            val stamp = onEdt { doc.modificationStamp }
            val scheme = onEdt { editor.colorsScheme }
            val viewport = onEdt { Rectangle(editor.scrollingModel.visibleArea) }
            val ownedCount = owners()

            fun assertState(
                expectedCaret: Int = tail,
                requireViewport: Boolean = true,
            ) {
                check(editor.document === doc && doc.text == source && doc.modificationStamp == stamp)
                check(editor.caretModel.offset == expectedCaret && !editor.selectionModel.hasSelection())
                check(editor.colorsScheme === scheme)
                if (requireViewport) check(editor.scrollingModel.visibleArea == viewport)
                check(manager.getSelectedEditor(file) === owner && selectedAndVisible(manager, file, owner))
                check(owners() == ownedCount)
                check(
                    bundled.all {
                        it.editor.document === doc && it.editor !== editor &&
                            !NativeMarkFlowProductionLifecycle.hasControllerForDiagnostics(it.editor)
                    },
                )
            }
            onEdt {
                check(
                    requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(editor)).currentPlan?.status ==
                        ProjectionPlanStatus.READY,
                )
                assertState()
                check(ownedCount.first == countsBefore.first + 1 && ownedCount.second == countsBefore.second + 1)
            }
            report["sourceStampBefore"] = stamp
            report["ownersOpened"] = listOf(ownedCount.first, ownedCount.second)
            report["sourceIdentity"] = true
            report["ownerIsolation"] = true
            report["viewport"] = listOf(viewport.x, viewport.y, viewport.width, viewport.height)
            report["scheme"] = scheme.name
            val robot = Robot()
            report["stage"] = "independent-scheme-font-raster"
            persist(destination, report)
            report["schemeFontControls"] = onEdt { schemeFontControls(editor, destination) }
            val observed = mutableListOf<Map<String, Any>>()
            report["observations"] = observed
            persist(destination, report)
            rows.forEachIndexed { index, row ->
                val start = onEdt { doc.getLineStartOffset(index * 2) + row.text.indexOf(TOKEN) }
                val end = start + TOKEN.length
                val coverage =
                    onEdt {
                        assertState()
                        check(source.substring(start, end) == TOKEN)
                        val plan = requireNotNull(requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(editor)).currentPlan)
                        check(plan.identity.source == source && plan.status == ProjectionPlanStatus.READY)
                        val covering =
                            plan.projections.filter { projection ->
                                projection.kind in semanticKinds &&
                                    start >= projection.sourceRange.startOffset && end <= projection.sourceRange.endOffset
                            }
                        check(covering.map { it.kind }.toSet() == row.semantic) { "missing parser-proven semantic coverage for ${row.id}" }
                        check((start until end).none(editor.foldingModel::isOffsetCollapsed))
                        covering.map { it.kind.name }.distinct().sorted()
                    }
                val record =
                    observe(editor, robot, destination, report, row.id, start, end, row.expected, coverage) {
                        assertState()
                    }
                observed += record
                report.remove("currentRow")
                persist(destination, report)
            }

            val activeReveals = mutableListOf<Map<String, Any>>()
            report["activeReveals"] = activeReveals
            val activityTraces = mutableListOf<Map<String, Any>>()
            report["activityTraces"] = activityTraces
            val cycleForeignWitnesses = mutableMapOf<String, List<FoldWitness>>()
            for (cycle in 1..2) {
                for (id in listOf("triple", "link")) {
                    val row = rows.single { it.id == id }
                    val start = source.indexOf(row.text) + row.text.indexOf(TOKEN)
                    val end = start + TOKEN.length
                    val activeId = "$id-active-$cycle"
                    val trace = linkedMapOf<String, Any>("id" to activeId, "requestedCaret" to start + 2)
                    activityTraces += trace
                    report["stage"] = "$activeId-before-move"
                    persist(destination, report)
                    lateinit var witness: OwnershipWitness
                    val delimiterOffsets =
                        onEdt {
                            assertState()
                            val current =
                                requireNotNull(requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(editor)).currentPlan)
                            val projected =
                                current.projections.filter {
                                    it.kind in row.semantic && start >= it.sourceRange.startOffset && end <= it.sourceRange.endOffset
                                }
                            val offsets =
                                projected
                                    .flatMap { it.syntaxRanges }
                                    .flatMap { (it.startOffset until it.endOffset).toList() }
                                    .distinct()
                            check(offsets.isNotEmpty())
                            trace["offsets"] = offsets.sorted()
                            witness = ownershipWitness(editor, offsets, id)
                            val firstForeign = cycleForeignWitnesses.getOrPut(id) { witness.foreign }
                            trace["crossCycleForeignUnchanged"] = sameForeignState(firstForeign, witness.foreign)
                            trace["before"] = foldSnapshot(editor, offsets, start, end)
                            val before = visibilityAttribution(editor, offsets, witness, active = false)
                            trace["beforeAttribution"] = before
                            check(trace["crossCycleForeignUnchanged"] == true && before["pass"] == true) {
                                "inactive owned or foreign folding changed: $id"
                            }
                            editor.caretModel.moveToOffset(start + 2)
                            trace["immediate"] = foldSnapshot(editor, offsets, start, end)
                            trace["immediateAttribution"] = visibilityAttribution(editor, offsets, witness, active = true)
                            offsets
                        }
                    report["stage"] = "$activeId-after-move"
                    persist(destination, report)
                    // One next EDT boundary for attribution only. Do not repeat the caret move,
                    // force a layout refresh, alter folds, or accept a late success as immediate.
                    onEdt {
                        trace["settled"] = foldSnapshot(editor, delimiterOffsets, start, end)
                        trace["settledAttribution"] = visibilityAttribution(editor, delimiterOffsets, witness, active = true)
                    }
                    persist(destination, report)
                    val immediate = trace["immediate"] as Map<*, *>
                    val immediateAttribution = trace["immediateAttribution"] as Map<*, *>
                    val settledAttribution = trace["settledAttribution"] as Map<*, *>
                    check(immediate["caret"] == start + 2) { "active caret did not reach requested syntax: $id" }
                    check(immediateAttribution["pass"] == true) { "owned or foreign reveal not attributed immediately: $id" }
                    check(settledAttribution["pass"] == true) { "owned or foreign reveal not attributed at next EDT boundary: $id" }
                    onEdt { assertState(start + 2, requireViewport = false) }
                    report["stage"] = activeId
                    persist(destination, report)
                    val activeArea = onEdt { paintArea(editor, start, end) }
                    val active = capture(editor, robot, destination, activeId, activeArea)
                    activeReveals +=
                        linkedMapOf(
                            "id" to activeId,
                            "sha256" to active.screen,
                            "offscreen" to active.offscreen,
                            "bounds" to bounds(activeArea),
                            "screenBounds" to bounds(active.screenBounds),
                            "effective" to onEdt { effective(editor, start, end) },
                            "expectedSyntaxOffsets" to delimiterOffsets.sorted(),
                            "visibleDelimiterOffsets" to
                                onEdt { delimiterOffsets.filterNot(editor.foldingModel::isOffsetCollapsed).sorted() },
                            "foreignConcealedOffsets" to immediateAttribution["expectedCollapsedOffsets"]!!,
                        )
                    persist(destination, report)
                    report["stage"] = "$activeId-restore"
                    onEdt {
                        editor.caretModel.moveToOffset(tail)
                        trace["restored"] = foldSnapshot(editor, delimiterOffsets, start, end)
                        val restoredAttribution = visibilityAttribution(editor, delimiterOffsets, witness, active = false)
                        trace["restoredAttribution"] = restoredAttribution
                        check(restoredAttribution["pass"] == true) { "owned or foreign folds not restored: $id" }
                        assertState()
                    }
                    persist(destination, report)
                    val restored =
                        observe(
                            editor,
                            robot,
                            destination,
                            report,
                            "$id-restored-$cycle",
                            start,
                            end,
                            row.expected,
                            row.semantic.map { it.name }.sorted(),
                        ) {
                            assertState()
                        }
                    val first = observed.single { it["id"] == id }
                    check(first["natural"] == restored["natural"]) { "restored inactive screen paint changed after caret reveal: $id" }
                    check(first["actual"] == restored["actual"] && first["controls"] == restored["controls"])
                    check(first["naturalEffective"] == restored["naturalEffective"])
                    if (id == "link") check(first["linkAuthority"] == restored["linkAuthority"])
                    observed += restored
                    report.remove("currentRow")
                    persist(destination, report)
                }
            }
            onEdt { assertState() }
            report["sourceStampAfter"] = onEdt { doc.modificationStamp }
            report["exactCaretRevealRestore"] = true
            report["stage"] = "complete"
            report["terminal"] = "OBSERVED"
            persist(destination, report)
        } finally {
            onEdt { manager.closeFile(file) }
            val countsAfter = owners()
            check(countsAfter == countsBefore) { "research fixture owner counts not restored" }
            check(temp.toFile().deleteRecursively()) { "research fixture directory cleanup failed" }
            report["ownersAfter"] = listOf(countsAfter.first, countsAfter.second)
            report["cleanup"] = true
            persist(destination, report)
        }
    }

    /**
     * Synthetic fixture attribution only: read the exact product's own private inline owner
     * handle map by its pinned field names. Never modify the map, folds or platform caches.
     * If the field shape changes, fail closed rather than infer ownership from range equality.
     */
    private fun ownedInlineFolds(editor: Editor): List<FoldRegion> {
        check(ApplicationManager.getApplication().isDispatchThread)

        fun privateField(
            target: Any,
            name: String,
        ): Any =
            target.javaClass.getDeclaredField(name).let {
                check(it.trySetAccessible()) { "cannot inspect exact MarkFlow field: $name" }
                requireNotNull(it.get(target))
            }
        val presentation = requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(editor))
        val ordinary = privateField(presentation, "ordinaryPresentation")
        val inline = privateField(ordinary, "inline")
        val owner = privateField(inline, "owner")
        val handles = privateField(owner, "folds") as Map<*, *>
        check(handles.values.all { it is FoldRegion })
        return handles.values.filterIsInstance<FoldRegion>()
    }

    private data class FoldWitness(
        val region: FoldRegion,
        val start: Int = region.startOffset,
        val end: Int = region.endOffset,
        val expanded: Boolean = region.isExpanded,
        val valid: Boolean = region.isValid,
    ) {
        fun contains(offset: Int) = offset in start until end

        fun sameHandle(other: FoldWitness) = region === other.region && start == other.start && end == other.end && valid && other.valid
    }

    private data class OwnershipWitness(
        val owned: List<FoldWitness>,
        val foreign: List<FoldWitness>,
    )

    private fun currentWitness(
        editor: Editor,
        offsets: List<Int>,
    ): OwnershipWitness {
        val owned = ownedInlineFolds(editor)
        val intersecting =
            editor.foldingModel.allFoldRegions.filter { region ->
                offsets.any { it in region.startOffset until region.endOffset }
            }
        return OwnershipWitness(
            owned.filter { region -> offsets.any { it in region.startOffset until region.endOffset } }.map(::FoldWitness),
            intersecting.filter { region -> owned.none { it === region } }.map(::FoldWitness),
        )
    }

    private fun sameForeignState(
        first: List<FoldWitness>,
        second: List<FoldWitness>,
    ): Boolean = first.size == second.size && first.all { a -> second.any { b -> a.sameHandle(b) && a.expanded == b.expanded } }

    private fun ownershipWitness(
        editor: Editor,
        offsets: List<Int>,
        id: String,
    ): OwnershipWitness {
        val witness = currentWitness(editor, offsets)
        check(witness.owned.isNotEmpty() && witness.owned.all { it.valid && !it.expanded })
        check(offsets.all { offset -> witness.owned.any { it.contains(offset) } })
        // Actual diagnostic run attributed the residual to exactly one independently owned
        // platform fold on the synthetic URL, not to the outer MarkFlow link syntax fold.
        // Permit only that known bounded fixture range or no foreign fold at all.
        val url = "https://example.invalid/737"
        val urlStart = source.indexOf(url)
        check(
            witness.foreign.isEmpty() ||
                (
                    id == "link" && witness.foreign.size == 1 &&
                        witness.foreign.single().let {
                            it.valid && !it.expanded && it.start == urlStart && it.end == urlStart + url.length
                        }
                ),
        ) { "unexpected foreign fold scope in synthetic fixture: $id" }
        return witness
    }

    private fun visibilityAttribution(
        editor: Editor,
        offsets: List<Int>,
        original: OwnershipWitness,
        active: Boolean,
    ): Map<String, Any> {
        check(ApplicationManager.getApplication().isDispatchThread)
        val model = editor.foldingModel
        val current = currentWitness(editor, offsets)
        val foreignUnchanged = sameForeignState(original.foreign, current.foreign)
        val ownedSame =
            original.owned.size == current.owned.size &&
                original.owned.all { a -> current.owned.any { b -> a.sameHandle(b) } }
        val ownedState = current.owned.all { it.valid && it.expanded == active }
        val permitted = if (active) original.foreign else original.owned + original.foreign
        val expectedCollapsed =
            offsets
                .filter { offset ->
                    if (active) original.foreign.any { !it.expanded && it.contains(offset) } else true
                }.sorted()
        val actualCollapsed = offsets.filter(model::isOffsetCollapsed).sorted()
        val everyResidualAttributed =
            actualCollapsed.all { offset ->
                val region = model.getCollapsedRegionAtOffset(offset) ?: return@all false
                permitted.any { it.region === region && it.contains(offset) && region.isValid && !region.isExpanded }
            }
        return linkedMapOf(
            "active" to active,
            "foreignIdentityRangeStateUnchanged" to foreignUnchanged,
            "ownedIdentityRangeUnchanged" to ownedSame,
            "ownedExpansionStateExact" to ownedState,
            "expectedCollapsedOffsets" to expectedCollapsed,
            "actualCollapsedOffsets" to actualCollapsed,
            "everyResidualAttributedByIdentity" to everyResidualAttributed,
            "pass" to (foreignUnchanged && ownedSame && ownedState && actualCollapsed == expectedCollapsed && everyResidualAttributed),
        )
    }

    private fun foldSnapshot(
        editor: Editor,
        offsets: List<Int>,
        start: Int,
        end: Int,
    ): Map<String, Any> {
        check(ApplicationManager.getApplication().isDispatchThread)
        val owned = ownedInlineFolds(editor)
        val model = editor.foldingModel

        fun foldRecord(region: FoldRegion): Map<String, Any> =
            linkedMapOf(
                "start" to region.startOffset,
                "end" to region.endOffset,
                "valid" to region.isValid,
                "expanded" to region.isExpanded,
                "inlineOwned" to owned.any { it === region },
                "identity" to System.identityHashCode(region),
                "type" to region.javaClass.name,
            )

        val intersecting =
            model.allFoldRegions.filter { region ->
                offsets.any { it >= region.startOffset && it < region.endOffset }
            }
        val collapsed = offsets.filter(model::isOffsetCollapsed).sorted()
        return linkedMapOf(
            "caret" to editor.caretModel.offset,
            "selection" to editor.selectionModel.hasSelection(),
            "sourceStamp" to editor.document.modificationStamp,
            "sourceIdentity" to (editor.document.text == source),
            "viewport" to bounds(editor.scrollingModel.visibleArea),
            "inlineOwnedCount" to owned.size,
            "folds" to intersecting.map(::foldRecord),
            "ownedIntersecting" to
                owned
                    .filter { region ->
                        offsets.any { it >= region.startOffset && it < region.endOffset }
                    }.map(::foldRecord),
            "collapsedOffsets" to collapsed,
            "collapsedRegionByOffset" to
                collapsed.map { offset ->
                    linkedMapOf(
                        "offset" to offset,
                        "region" to (model.getCollapsedRegionAtOffset(offset)?.let(::foldRecord) ?: "NONE"),
                    )
                },
            "composedOverlays" to
                editor.markupModel.allHighlighters
                    .filter {
                        it.isValid && it.layer == HighlighterLayer.ADDITIONAL_SYNTAX + 2 &&
                            it.startOffset <= start && it.endOffset >= end &&
                            it.getTextAttributes(editor.colorsScheme)?.fontType == (Font.BOLD or Font.ITALIC)
                    }.map { listOf(it.startOffset, it.endOffset) },
        )
    }

    private fun selectedAndVisible(
        manager: FileEditorManager,
        file: com.intellij.openapi.vfs.VirtualFile,
        owner: MarkFlowOwnedNativeFileEditor,
    ): Boolean {
        val editor = owner.editor
        return manager.getSelectedEditor(file) === owner && editor.contentComponent.isShowing &&
            editor.contentComponent.width > 0 && editor.scrollingModel.visibleArea.width > 0 &&
            editor.scrollingModel.visibleArea.height > 0 && !editor.isDisposed
    }

    private data class PairPaint(
        val screen: String,
        val offscreen: String,
        val screenBounds: Rectangle,
    )

    private fun bounds(area: Rectangle) = listOf(area.x, area.y, area.width, area.height)

    // Read only, pinned research oracle: same constructor flags as LineChunk.layout.
    private fun effective(
        editor: Editor,
        start: Int,
        end: Int,
    ): Map<String, Any> {
        val doc = editor.document
        val line = doc.getLineNumber(start)
        val iterator =
            IterationState(editor as EditorEx, doc.getLineStartOffset(line), doc.getLineEndOffset(line), null, false, true, false, false)
        val segments = mutableListOf<Map<String, Any>>()
        var covered = start
        while (!iterator.atEnd()) {
            val a = maxOf(start, iterator.startOffset)
            val b = minOf(end, iterator.endOffset)
            if (a < b) {
                check(a == covered) { "font iteration gap" }
                val attrs = iterator.mergedAttributes
                val font =
                    when (attrs.fontType) {
                        Font.PLAIN -> "PLAIN"
                        Font.BOLD -> "BOLD"
                        Font.ITALIC -> "ITALIC"
                        Font.BOLD or Font.ITALIC -> "BOTH"
                        else -> "UNKNOWN"
                    }
                segments +=
                    linkedMapOf(
                        "start" to a - start,
                        "end" to b - start,
                        "font" to font,
                        "foreground" to requireNotNull(attrs.foregroundColor).rgb,
                        "effectType" to (attrs.effectType?.name ?: "NONE"),
                        "effectColor" to (attrs.effectColor?.rgb ?: "NONE"),
                    )
                covered = b
            }
            if (iterator.endOffset >= end) break
            val before = iterator.endOffset
            iterator.advance()
            check(iterator.atEnd() || iterator.endOffset > before) { "font iteration stalled" }
        }
        check(covered == end && segments.isNotEmpty()) { "incomplete actual font iteration" }
        val style = segments.map { it["font"] }.distinct().singleOrNull() ?: "MIXED"
        return linkedMapOf("font" to style, "segments" to segments)
    }

    private fun linkAuthority(
        editor: Editor,
        start: Int,
        end: Int,
        layout: Map<String, Any>,
    ): Map<String, Any> {
        val plan = requireNotNull(requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(editor)).currentPlan)
        val link =
            plan.projections.single {
                it.kind == NativeProjectionKind.LINK && start >= it.sourceRange.startOffset && end <= it.sourceRange.endOffset
            }
        val range = link.contentRanges.single()
        val highlighter =
            editor.markupModel.allHighlighters.single {
                it.isValid && it.textAttributesKey == EditorColors.REFERENCE_HYPERLINK_COLOR &&
                    it.startOffset == range.startOffset && it.endOffset == range.endOffset
            }
        check(highlighter.layer == HighlighterLayer.ADDITIONAL_SYNTAX + 1)
        check(highlighter.targetArea == HighlighterTargetArea.EXACT_RANGE)
        val expected = requireNotNull(editor.colorsScheme.getAttributes(EditorColors.REFERENCE_HYPERLINK_COLOR))
        val actual = requireNotNull(highlighter.getTextAttributes(editor.colorsScheme))
        check(
            actual.foregroundColor == expected.foregroundColor && actual.effectColor == expected.effectColor &&
                actual.effectType == expected.effectType,
        )
        val foreground = requireNotNull(expected.foregroundColor).rgb
        val effectType = expected.effectType?.name ?: "NONE"
        val effectColor = expected.effectColor?.rgb ?: "NONE"
        val segments = (layout["segments"] as List<*>).map { it as Map<*, *> }
        check(segments.all { it["foreground"] == foreground })
        if (expected.effectColor != null) {
            check(segments.all { it["effectType"] == effectType && it["effectColor"] == effectColor })
        }
        return linkedMapOf(
            "referenceHyperlinkKey" to true,
            "layer" to highlighter.layer,
            "exactRange" to true,
            "range" to listOf(range.startOffset, range.endOffset),
            "foreground" to foreground,
            "effectType" to effectType,
            "effectColor" to effectColor,
        )
    }

    private fun schemeFontControls(
        editor: Editor,
        destination: Path,
    ): Map<String, Any> {
        val controls = linkedMapOf<String, Any>()
        for ((style, type) in listOf(
            "PLAIN" to EditorFontType.PLAIN,
            "BOLD" to EditorFontType.BOLD,
            "ITALIC" to EditorFontType.ITALIC,
            "BOTH" to EditorFontType.BOLD_ITALIC,
        )) {
            val font = editor.colorsScheme.getFont(type)
            val image = BufferedImage(320, 80, BufferedImage.TYPE_INT_RGB)
            val g = image.createGraphics()
            try {
                g.color = Color.WHITE
                g.fillRect(0, 0, image.width, image.height)
                g.color = Color.BLACK
                g.font = font
                g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                g.drawString(TOKEN, 10, 45)
            } finally {
                g.dispose()
            }
            val pixels = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
            check(pixels.any { it != pixels[0] }) { "empty independent scheme font raster: $style" }
            val sha = writeImage(destination, "awt-$style", image)
            controls[style] =
                linkedMapOf(
                    "fontName" to font.fontName,
                    "family" to font.family,
                    "javaStyle" to font.style,
                    "size" to font.size2D,
                    "canDisplay" to (font.canDisplayUpTo(TOKEN) == -1),
                    "sha256" to sha,
                )
        }
        return controls
    }

    private fun observe(
        editor: Editor,
        robot: Robot,
        destination: Path,
        report: MutableMap<String, Any>,
        id: String,
        start: Int,
        end: Int,
        expected: String,
        semantic: List<String>,
        invariant: () -> Unit,
    ): Map<String, Any> {
        val area =
            onEdt {
                invariant()
                paintArea(editor, start, end)
            }
        val record =
            linkedMapOf<String, Any>(
                "id" to id,
                "expected" to expected,
                "semantic" to semantic,
                "bounds" to bounds(area),
                "classifier" to "EXACT_DISPLAYED_NATIVE_PAINT_AND_LAYOUT",
            )
        report["currentRow"] = record

        fun phase(name: String) {
            report["stage"] = "$id-$name"
            persist(destination, report)
        }

        fun image(name: String): PairPaint {
            phase(name)
            val result = capture(editor, robot, destination, "$id-$name", area)
            val actualBounds = bounds(result.screenBounds)
            val priorBounds = record["screenBounds"]
            if (priorBounds ==
                null
            ) {
                record["screenBounds"] = actualBounds
            } else {
                check(priorBounds == actualBounds) { "displayed crop moved: $id" }
            }
            onEdt { invariant() }
            return result
        }
        val naturalEffective = onEdt { effective(editor, start, end) }
        record["naturalEffective"] = naturalEffective
        if ("LINK" in semantic) {
            record["linkAuthority"] = onEdt { linkAuthority(editor, start, end, naturalEffective) }
        }
        val natural = image("natural")
        record["natural"] = natural.screen
        record["naturalOffscreen"] = natural.offscreen

        // On the known plain row, prove that the selected onscreen crop responds to a
        // fixture-local actual markup attribute even before font-style classification.
        if (id == "plain") {
            val original = (naturalEffective["segments"] as List<*>).map { (it as Map<*, *>)["foreground"] }.toSet()
            val color = if (Color.MAGENTA.rgb in original) Color.CYAN else Color.MAGENTA
            val h =
                onEdt {
                    editor.markupModel.addRangeHighlighter(
                        start,
                        end,
                        HighlighterLayer.ADDITIONAL_SYNTAX + 3,
                        TextAttributes().apply { foregroundColor = color },
                        HighlighterTargetArea.EXACT_RANGE,
                    )
                }
            try {
                val forced =
                    onEdt {
                        check(h.isValid && h.getTextAttributes(editor.colorsScheme)?.foregroundColor == color)
                        effective(editor, start, end)
                    }
                record["colorEffective"] = forced
                check(
                    (forced["segments"] as List<*>).all { (it as Map<*, *>)["foreground"] == color.rgb },
                ) { "foreground control not effective" }
                val rgb = image("color-control")
                record["colorControl"] = linkedMapOf("screen" to rgb.screen, "offscreen" to rgb.offscreen, "rgb" to color.rgb)
                phase("color-checked")
                check(rgb.screen != natural.screen) { "actual displayed foreground control did not change" }
            } finally {
                onEdt { if (h.isValid) editor.markupModel.removeHighlighter(h) }
            }
            val restoredColor = image("color-restored")
            record["colorRestored"] = linkedMapOf("screen" to restoredColor.screen, "offscreen" to restoredColor.offscreen)
            phase("color-restored-checked")
            check(restoredColor.screen == natural.screen) { "foreground control restoration changed native displayed glyphs" }
        }
        val controls = linkedMapOf<String, String>()
        val controlsOffscreen = linkedMapOf<String, String>()
        val controlsEffective = linkedMapOf<String, Any>()
        val controlsHighlighter = linkedMapOf<String, Int>()
        record["controlsHighlighter"] = controlsHighlighter
        record["controls"] = controls
        record["controlsOffscreen"] = controlsOffscreen
        record["controlsEffective"] = controlsEffective
        for ((label, font) in forcedStyles) {
            phase("$label-install")
            val h =
                onEdt {
                    editor.markupModel.addRangeHighlighter(
                        start,
                        end,
                        HighlighterLayer.ADDITIONAL_SYNTAX + 3,
                        TextAttributes().apply { fontType = font },
                        HighlighterTargetArea.EXACT_RANGE,
                    )
                }
            try {
                val forced =
                    onEdt {
                        check(h.isValid)
                        val actualFont = h.getTextAttributes(editor.colorsScheme)?.fontType
                        check(actualFont == font) { "forced highlighter attribute missing" }
                        controlsHighlighter[label] = actualFont
                        effective(editor, start, end)
                    }
                controlsEffective[label] = forced
                phase("$label-effective")
                check(forced["font"] == label) { "forced effective layout style mismatch for $id/$label" }
                val paint = image(label)
                controls[label] = paint.screen
                controlsOffscreen[label] = paint.offscreen
                phase("$label-captured")
            } finally {
                onEdt { if (h.isValid) editor.markupModel.removeHighlighter(h) }
            }
        }
        val stable = image("restored")
        record["restored"] = stable.screen
        record["restoredOffscreen"] = stable.offscreen
        record["restoredEffective"] = onEdt { effective(editor, start, end) }
        phase("classification")
        check(natural.screen == stable.screen) { "unmodified displayed glyph paint not stable after probes: $id" }
        check(naturalEffective == record["restoredEffective"]) { "effective layout not restored: $id" }
        check(controls.values.toSet().size == controls.size) { "actual displayed font calibration is visually ambiguous: $id" }
        val matches = controls.filterValues { it == natural.screen }.keys
        val actual = matches.singleOrNull() ?: if (id == "plain" && matches.isEmpty()) "PLAIN" else "UNCLASSIFIED"
        record["actual"] = actual
        phase("classified")
        check(actual == naturalEffective["font"]) { "displayed glyph classification disagrees with actual layout: $id" }
        return record
    }

    private fun capture(
        editor: Editor,
        robot: Robot,
        destination: Path,
        name: String,
        area: Rectangle,
    ): PairPaint {
        check(!ApplicationManager.getApplication().isDispatchThread)

        fun screen(): Pair<Rectangle, BufferedImage> {
            val screenArea =
                onEdt {
                    val component = editor.contentComponent
                    check(component.isShowing && editor.scrollingModel.visibleArea.contains(area))
                    val pos = component.locationOnScreen
                    component.paintImmediately(area)
                    Rectangle(pos.x + area.x, pos.y + area.y, area.width, area.height)
                }
            Toolkit.getDefaultToolkit().sync()
            val image = robot.createScreenCapture(screenArea).also { check(it.width == area.width && it.height == area.height) }
            return screenArea to image
        }
        val (firstBounds, first) = screen()
        val (secondBounds, second) = screen()
        check(firstBounds == secondBounds) { "displayed crop moved during stable capture: $name" }
        val pixels = first.getRGB(0, 0, area.width, area.height, null, 0, area.width)
        check(pixels.any { it != pixels[0] }) { "empty displayed native content: $name" }
        check(pixels.contentEquals(second.getRGB(0, 0, area.width, area.height, null, 0, area.width))) {
            "displayed screen capture unstable: $name"
        }
        val screenSha = writeImage(destination, name, first)
        val offscreen = onEdt { paint(editor, destination, "$name-offscreen", area) }
        return PairPaint(screenSha, offscreen, firstBounds)
    }

    private fun paintArea(
        editor: Editor,
        start: Int,
        end: Int,
    ): Rectangle {
        val line = editor.offsetToVisualPosition(start).line
        check(editor.offsetToVisualPosition(end).line == line) { "token wraps" }
        val y = editor.visualLineToY(line)
        val view = editor.scrollingModel.visibleArea
        val area = Rectangle(view.x, y, view.width.coerceAtMost(1200), editor.lineHeight)
        check(area.width in 1..1200 && area.height in 1..96)
        check(view.contains(area)) { "glyph row outside visible viewport" }
        check(editor.offsetToXY(end).x < area.x + area.width)
        check(editor.offsetToXY(start).x >= area.x)
        return area
    }

    private fun paint(
        editor: Editor,
        destination: Path,
        name: String,
        area: Rectangle,
    ): String {
        val component = editor.contentComponent
        check(area.x >= 0 && area.y >= 0 && area.x + area.width <= component.width && area.y + area.height <= component.height)
        val image = BufferedImage(area.width, area.height, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            graphics.translate(-area.x, -area.y)
            graphics.clip = area
            component.paint(graphics)
        } finally {
            graphics.dispose()
        }
        val pixels = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
        check(pixels.any { it != pixels[0] }) { "empty native content paint: $name" }
        return writeImage(destination, name, image)
    }

    private fun writeImage(
        destination: Path,
        name: String,
        image: BufferedImage,
    ): String {
        val path = destination.resolve("$name.png")
        check(ImageIO.write(image, "png", path.toFile()))
        return digest(Files.readAllBytes(path))
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun owners() =
        onEdt {
            MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics to
                MarkFlowOwnedNativeFileEditor.livePresentationOwnerCountForDiagnostics
        }

    private fun persist(
        destination: Path,
        values: Map<String, Any>,
    ) {
        Files.writeString(destination.resolve("observation.json"), GsonBuilder().setPrettyPrinting().create().toJson(values))
    }

    private fun <T> onEdt(block: () -> T): T {
        if (ApplicationManager.getApplication().isDispatchThread) return block()
        var result: Result<T>? = null
        ApplicationManager.getApplication().invokeAndWait { result = runCatching(block) }
        return requireNotNull(result).getOrThrow()
    }

    private data class Row(
        val id: String,
        val text: String,
        val expected: String,
        val semantic: Set<NativeProjectionKind>,
    )
}
