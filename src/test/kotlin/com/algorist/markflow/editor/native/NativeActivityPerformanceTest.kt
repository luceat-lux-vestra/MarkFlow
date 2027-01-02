package com.algorist.markflow.editor.native

import com.algorist.markflow.renderer.DerivedRendererPresentationArtifact
import com.algorist.markflow.renderer.DerivedRendererRuntime
import com.algorist.markflow.renderer.DerivedRendererRuntimeRequest
import com.algorist.markflow.renderer.DerivedRendererRuntimeResult
import com.algorist.markflow.settings.state.MarkFlowRuntimeSettings
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.CaretState
import com.intellij.openapi.editor.ex.FoldingListener
import com.intellij.openapi.editor.ex.FoldingModelEx
import com.intellij.openapi.editor.ex.MarkupModelEx
import com.intellij.openapi.editor.ex.RangeHighlighterEx
import com.intellij.openapi.editor.impl.event.MarkupModelListener
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.accessibility.ScreenReader
import java.awt.Font
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.util.Base64
import javax.imageio.ImageIO

private const val TAIL_ANCHOR = "Tail anchor"

class NativeActivityPerformanceTest : BasePlatformTestCase() {

    fun testProjectionSourceIdentityFastPathAndStaleRejection() {
        val source = "# Title\n\nAlpha beta gamma\n"
        myFixture.configureByText("identity-fast-path.md", source)
        val doc = myFixture.editor.document

        val captured = ProjectionSnapshot.capture(doc, configGeneration = 7L).identity
        assertSame("Document.immutableCharSequence must stay reference-stable while unchanged", doc.immutableCharSequence, doc.immutableCharSequence)
        assertTrue("matching document & config must hit O(1) fast path", captured.matchesDocument(doc, 7L))
        assertFalse("config generation mismatch must fail closed", captured.matchesDocument(doc, 8L))

        val syntheticExact = ProjectionSourceIdentity(doc.modificationStamp, source, 7L)
        assertTrue("synthetic identity with identical content must verify true", syntheticExact.matchesDocument(doc, 7L))

        val sameLengthDifferentText = source.replace("Alpha", "Omega")
        assertEquals(source.length, sameLengthDifferentText.length)
        val syntheticSpoof = ProjectionSourceIdentity(doc.modificationStamp, sameLengthDifferentText, 7L)
        assertFalse(
            "same modificationStamp and length with different bytes must be rejected",
            syntheticSpoof.matchesDocument(doc, 7L),
        )

        val guard = NativeDocumentNeutralityGuard(doc)
        guard.verifyUnchanged("no-op read")

        WriteCommandAction.runWriteCommandAction(project) {
            doc.insertString(doc.textLength, "!")
        }
        assertFalse("edited document must reject previous identity", captured.matchesDocument(doc, 7L))

        val guardError = runCatching { guard.verifyUnchanged("mutated write") }.exceptionOrNull()
        assertTrue("neutrality guard must reject mutated document", guardError is IllegalStateException)
    }

    fun testSortedRangeIndexTouchingAndCaretActivitySnapshotMatchLinearScan() {
        val ranges = listOf(
            ProjectionRange(2, 6),
            ProjectionRange(6, 12),
            ProjectionRange(15, 25),
            ProjectionRange(18, 22),
            ProjectionRange(30, 35),
        )
        val index = SortedRangeIndex(ranges) { it }
        for (offset in 0..40) {
            val expected = ranges.filter { it.touches(offset) }.toSet()
            val actual = index.touching(offset).toSet()
            assertEquals("touching mismatch at offset=$offset", expected, actual)
        }

        val source = "x".repeat(45)
        myFixture.configureByText("caret-snapshot-match.md", source)
        val editor = myFixture.editor

        // Single caret on shared boundary 6 touches both [2, 6] and [6, 12].
        editor.caretModel.moveToOffset(6)
        val boundarySnap = CaretActivitySnapshot.capture(editor)
        assertEquals(
            ranges.filter { it.touches(6) }.toSet(),
            boundarySnap.queryActive(index, inclusiveEnd = true).toSet(),
        )
        assertEquals(
            ranges.filter { it.contains(6) }.toSet(),
            boundarySnap.queryActive(index, inclusiveEnd = false).toSet(),
        )

        // Multicaret + selection covering nested ranges.
        editor.caretModel.setCaretsAndSelections(
            listOf(
                CaretState(
                    editor.offsetToLogicalPosition(3),
                    null,
                    null,
                ),
                CaretState(
                    editor.offsetToLogicalPosition(20),
                    editor.offsetToLogicalPosition(16),
                    editor.offsetToLogicalPosition(21),
                ),
                CaretState(
                    editor.offsetToLogicalPosition(35),
                    null,
                    null,
                ),
            )
        )
        val multiSnap = CaretActivitySnapshot.capture(editor)
        val expectedMultiInclusive = ranges.filter { range ->
            editor.caretModel.allCarets.any { caret ->
                range.touches(caret.offset) ||
                    (caret.hasSelection() && range.intersects(caret.selectionStart, caret.selectionEnd))
            }
        }.toSet()
        assertEquals(expectedMultiInclusive, multiSnap.queryActive(index, inclusiveEnd = true).toSet())
        for (range in ranges) {
            assertEquals(range in expectedMultiInclusive, multiSnap.isActive(range))
        }
    }

    fun testPlainProseCaretMoveDoesZeroFoldingBatchesAndZeroHighlighterChurnOn250KbCorpus() {
        val source = buildMixedMarkdownBenchmarkCorpus(targetBytes = 250 * 1024)
        myFixture.configureByText("activity-250kb.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val initialStamp = doc.modificationStamp

        val firstProse = source.indexOf("Plain body prose") + 2
        val secondProse = source.indexOf("Plain body prose", startIndex = firstProse + 10) + 2
        assertTrue(firstProse > 0 && secondProse > firstProse)
        editor.caretModel.moveToOffset(firstProse)

        val initialScreenReader = ScreenReader.isActive()
        ScreenReader.setActive(false)
        val listenerLifetime = Disposer.newDisposable("activity-250kb-listeners")
        Disposer.register(testRootDisposable, listenerLifetime)
        val foldingCounter = ActivityCountingFoldingListener()
        (editor.foldingModel as FoldingModelEx).addListener(foldingCounter, listenerLifetime)
        val markupCounter = ActivityCountingMarkupListener()
        (editor.markupModel as MarkupModelEx).addMarkupModelListener(listenerLifetime, markupCounter)

        val derived = NativeDerivedPresentationController(
            editor = editor,
            runtime = NoOpDerivedRuntime(),
            settingsProvider = { stubActivitySettings() },
            richPresentationEnabled = { true },
        )
        val hostResources = NativeHostResourcePresentationController(
            editor = editor,
            documentPathProvider = { null },
            richPresentationEnabled = { true },
        )
        val rawHtml = NativeRawHtmlPresentationController(
            editor = editor,
            renderer = NoOpRawHtmlActivityRenderer,
            richPresentationEnabled = { true },
        )
        var controller: NativePresentationController? = null
        try {
            controller = NativePresentationController(
                editor = editor,
                configGeneration = { 1L },
                derivedPresentation = derived,
                hostResources = hostResources,
                rawHtmlPresentation = rawHtml,
                richPresentationEnabled = { true },
            )
            val baseline = controller.evidenceSnapshot()
            assertEquals(ProjectionPlanStatus.READY, baseline.planStatus)

            // 1. Plain prose -> plain prose: ZERO folding batches, ZERO highlighter churn.
            foldingCounter.reset()
            markupCounter.reset()
            editor.caretModel.moveToOffset(secondProse)
            assertEquals(0, foldingCounter.batchEnds)
            assertEquals(0, markupCounter.added)
            assertEquals(0, markupCounter.removed)
            assertEquals(source, doc.text)
            assertEquals(initialStamp, doc.modificationStamp)

            // 2. Plain prose -> blockquote: localized reveal, <= 2 folding batches, no highlighter churn.
            val quoteOffset = source.indexOf("Quoted line") + 2
            foldingCounter.reset()
            markupCounter.reset()
            editor.caretModel.moveToOffset(quoteOffset)
            assertEquals(
                "moving caret into blockquote must reveal it",
                baseline.blockQuoteInlays - 1,
                controller.evidenceSnapshot().blockQuoteInlays,
            )
            assertTrue("expected <= 2 folding batches, got ${foldingCounter.batchEnds}", foldingCounter.batchEnds in 1..2)
            assertEquals(0, markupCounter.removed)

            // 3. Move back to plain prose -> blockquote restored.
            editor.caretModel.moveToOffset(firstProse)
            assertEquals(baseline.blockQuoteInlays, controller.evidenceSnapshot().blockQuoteInlays)

            // 4. Move into inline bold/italic if present in corpus: strictly localized highlighter churn.
            val emphasisOffset = source.indexOf("**").takeIf { it >= 0 }?.plus(2)
                ?: source.indexOf("*").takeIf { it >= 0 }?.plus(1)
            if (emphasisOffset != null) {
                val highlightersBefore = controller.evidenceSnapshot().inlineOwnedHighlighters
                foldingCounter.reset()
                markupCounter.reset()
                editor.caretModel.moveToOffset(emphasisOffset)
                assertTrue(
                    "expected localized highlighter removal (< 10), got ${markupCounter.removed}",
                    markupCounter.removed in 1..9,
                )
                assertTrue(
                    "expected localized highlighter additions (< 10), got ${markupCounter.added}",
                    markupCounter.added < 10,
                )
                editor.caretModel.moveToOffset(firstProse)
                assertEquals(highlightersBefore, controller.evidenceSnapshot().inlineOwnedHighlighters)
            }
            assertEquals(source, doc.text)
            assertEquals(initialStamp, doc.modificationStamp)
        } finally {
            controller?.let(Disposer::dispose)
            Disposer.dispose(listenerLifetime)
            ScreenReader.setActive(initialScreenReader)
        }
    }

    fun testMultiCaretAndSelectionRevealAndRestoreExactState() {
        val source = """
            # Heading One

            > Block quote body line

            Plain prose ***bold and italic*** tail text.

            Rest anchor line.
        """.trimIndent() + "\n"
        myFixture.configureByText("activity-multicaret.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val initialStamp = doc.modificationStamp
        val restOffset = source.indexOf("Rest anchor") + 2
        editor.caretModel.moveToOffset(restOffset)

        val initialScreenReader = ScreenReader.isActive()
        ScreenReader.setActive(false)
        var controller: NativePresentationController? = null
        try {
            controller = NativePresentationController(
                editor = editor,
                configGeneration = { 1L },
                richPresentationEnabled = { true },
            )
            val baseline = controller.evidenceSnapshot()
            assertEquals(ProjectionPlanStatus.READY, baseline.planStatus)
            assertEquals(1, baseline.headingInlays + baseline.headingModels.let { if (baseline.headingFolds > 0) 1 else 0 })
            assertEquals(1, baseline.blockQuoteInlays)

            val headingOffset = source.indexOf("Heading One") + 2
            val quoteStart = source.indexOf("Block quote")
            val quoteEnd = quoteStart + 5
            val boldItalicOffset = source.indexOf("bold and italic") + 4

            editor.caretModel.setCaretsAndSelections(
                listOf(
                    CaretState(editor.offsetToLogicalPosition(headingOffset), null, null),
                    CaretState(
                        editor.offsetToLogicalPosition(quoteEnd),
                        editor.offsetToLogicalPosition(quoteStart),
                        editor.offsetToLogicalPosition(quoteEnd),
                    ),
                    CaretState(editor.offsetToLogicalPosition(boldItalicOffset), null, null),
                )
            )
            val active = controller.evidenceSnapshot()
            assertEquals("heading must be revealed", 0, active.headingFolds)
            assertEquals("blockquote must be revealed", 0, active.blockQuoteInlays)
            assertTrue(
                "inline highlighters must drop for revealed bold+italic span",
                active.inlineOwnedHighlighters < baseline.inlineOwnedHighlighters,
            )

            editor.caretModel.setCaretsAndSelections(
                listOf(CaretState(editor.offsetToLogicalPosition(restOffset), null, null))
            )
            val restored = controller.evidenceSnapshot()
            assertEquals(baseline.headingFolds, restored.headingFolds)
            assertEquals(baseline.blockQuoteInlays, restored.blockQuoteInlays)
            assertEquals(baseline.inlineOwnedHighlighters, restored.inlineOwnedHighlighters)
            assertEquals(source, doc.text)
            assertEquals(initialStamp, doc.modificationStamp)
        } finally {
            controller?.let(Disposer::dispose)
            ScreenReader.setActive(initialScreenReader)
        }
    }

    fun testMouseRevealThenCaretMoveReconcilesPreviousBlock() {
        val source = "> Quoted block\n\nPlain anchor line.\n"
        myFixture.configureByText("activity-mouse-reveal.md", source)
        val editor = myFixture.editor
        val anchorOffset = source.indexOf("Plain anchor") + 2
        editor.caretModel.moveToOffset(anchorOffset)

        val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(editor.document, 1L))
        val tracker = NativeRangeActivityTracker<ProjectionRange, ProjectionRange>(
            keyOf = { it },
            rangeOf = { it },
        )
        val quoteRange = ProjectionRange(0, source.indexOf("\n\n"))
        val initialActive = tracker.reset(listOf(quoteRange), CaretActivitySnapshot.capture(editor), richEnabled = true)
        assertTrue(initialActive.isEmpty())

        // Simulate mouse reveal marking the quote active before refreshActivity sees the caret move.
        tracker.markRevealed(quoteRange)
        editor.caretModel.moveToOffset(2)
        assertNull(
            "caret already inside mouse-revealed block should yield no redundant delta",
            tracker.computeDelta(CaretActivitySnapshot.capture(editor), richEnabled = true),
        )

        // Now move caret back to plain anchor: tracker must emit deactivation to restore the block.
        editor.caretModel.moveToOffset(anchorOffset)
        val restoreDelta = tracker.computeDelta(CaretActivitySnapshot.capture(editor), richEnabled = true)
        val inc = checkNotNull(restoreDelta as? NativeRangeActivityTracker.Delta.Incremental) {
            "Expected Incremental delta"
        }
        assertTrue(inc.toActivate.isEmpty())
        assertEquals(listOf(quoteRange), inc.toDeactivate)
        assertEquals(ProjectionPlanStatus.READY, plan.status)
    }

    fun testCarriedDerivedArtifactReconcilesWhenCaretActivityChangesAcrossEdit() {
        val source = "$$\nx + y\n$$\n\n$TAIL_ANCHOR.\n"
        myFixture.configureByText("activity-carried-derived.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val anchor = source.indexOf(TAIL_ANCHOR) + 2
        editor.caretModel.moveToOffset(anchor)

        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = ImmediatePngRuntime(),
            settingsProvider = { stubActivitySettings() },
            richPresentationEnabled = { true },
            executeArtifactDecode = { it() },
        )
        try {
            val plan1 = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L))
            controller.applyPlan(plan1)
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(1, controller.evidenceSnapshot().ownedInlays)

            // Reveal the formula first.
            editor.caretModel.moveToOffset(4)
            controller.refreshActivity(plan1)
            assertEquals(0, controller.evidenceSnapshot().ownedInlays)
            assertEquals(1, controller.evidenceSnapshot().decodedArtifacts)

            // Edit elsewhere AND move caret back outside in one step before applying the new plan.
            WriteCommandAction.runWriteCommandAction(project) {
                doc.insertString(doc.textLength, "Extra line.\n")
            }
            editor.caretModel.moveToOffset(doc.text.indexOf(TAIL_ANCHOR) + 2)
            val plan2 = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L))
            controller.applyPlan(plan2)
            assertEquals(1, controller.evidenceSnapshot().lastPlanCarriedArtifacts)
            assertEquals(
                "carried artifact must be reinstalled immediately when caret moved outside across edit",
                1,
                controller.evidenceSnapshot().ownedInlays,
            )
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testTouchingComposedFontSpansReconcileWithoutLosingNeighborStyle() {
        val source = "***first*** ***second***\n\n$TAIL_ANCHOR.\n"
        myFixture.configureByText("activity-touching-composed.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val anchor = source.indexOf(TAIL_ANCHOR) + 2
        editor.caretModel.moveToOffset(anchor)

        val controller = NativeOrdinaryPresentationController(editor)
        fun composedCount(): Int =
            editor.markupModel.allHighlighters.count {
                it.isValid &&
                    it.layer == HighlighterLayer.ADDITIONAL_SYNTAX + 2 &&
                    it.getTextAttributes(editor.colorsScheme)?.fontType == (Font.BOLD or Font.ITALIC)
            }
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L))
            controller.applyPlan(plan, richPresentationEnabled = true)
            assertEquals(2, composedCount())

            editor.caretModel.moveToOffset(source.indexOf("first") + 2)
            controller.refreshActivity(plan, richPresentationEnabled = true)
            assertEquals("activating first span must keep second span's composed overlay", 1, composedCount())

            editor.caretModel.moveToOffset(anchor)
            controller.refreshActivity(plan, richPresentationEnabled = true)
            assertEquals("deactivating first span must restore both composed overlays", 2, composedCount())
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testNestedBoldWithManyItalicSpansReconcilesComposedOverlaysCorrectly() {
        val innerSpans = (0 until 120).joinToString(" ") { "*w$it*" }
        val source = "**intro $innerSpans end**\n\n$TAIL_ANCHOR.\n"
        myFixture.configureByText("activity-nested-bold-italics.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val anchor = source.indexOf(TAIL_ANCHOR) + 2
        editor.caretModel.moveToOffset(anchor)

        val controller = NativeOrdinaryPresentationController(editor)
        fun composedCount(): Int =
            editor.markupModel.allHighlighters.count {
                it.isValid &&
                    it.layer == HighlighterLayer.ADDITIONAL_SYNTAX + 2 &&
                    it.getTextAttributes(editor.colorsScheme)?.fontType == (Font.BOLD or Font.ITALIC)
            }
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L))
            controller.applyPlan(plan, richPresentationEnabled = true)
            assertEquals(120, composedCount())

            val selectionStart = source.indexOf("*w0*")
            val selectionEnd = source.indexOf("*w119*") + "*w119*".length
            editor.caretModel.moveToOffset(selectionStart)
            editor.selectionModel.setSelection(selectionStart, selectionEnd)
            controller.refreshActivity(plan, richPresentationEnabled = true)
            assertEquals("selecting nested italic spans inside bold must clear composed overlays", 0, composedCount())

            editor.selectionModel.removeSelection()
            editor.caretModel.moveToOffset(anchor)
            controller.refreshActivity(plan, richPresentationEnabled = true)
            assertEquals("restoring caret to tail anchor must restore all 120 composed overlays", 120, composedCount())
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testDeferredFootnoteRecoversDuringIncrementalCaretMoveAfterForeignFoldRemoval() {
        val source = "Alpha [^a] and beta [^b].\n\n[^a]: First note.\n\n[^b]: Second note.\n\nTail.\n"
        myFixture.configureByText("activity-deferred-footnote-incremental.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val tail = source.indexOf("Tail.") + 2
        editor.caretModel.moveToOffset(tail)

        val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L))
        val refA = plan.projections.first { it.kind == NativeProjectionKind.FOOTNOTE_REFERENCE }.sourceRange
        val refB = plan.projections.filter { it.kind == NativeProjectionKind.FOOTNOTE_REFERENCE }[1].sourceRange

        var foreignFold = checkNotNull(
            run {
                var region: com.intellij.openapi.editor.FoldRegion? = null
                editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
                    region = editor.foldingModel.addFoldRegion(refA.startOffset, refA.endOffset, "foreign")
                    region?.isExpanded = false
                }
                region
            }
        )
        val controller = NativeFootnotePresentationController(editor)
        try {
            controller.applyPlan(plan, richPresentationEnabled = true)
            // [^a] blocked, [^b], [^a]:, [^b]: presented = 3
            assertEquals(3, controller.evidenceSnapshot().fullyPresented)

            // Remove foreign fold blocking [^a], then move caret into [^b] (producing Incremental delta).
            editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
                editor.foldingModel.removeFoldRegion(foreignFold)
            }
            editor.caretModel.moveToOffset(refB.startOffset + 2)
            controller.refreshActivity(plan, richPresentationEnabled = true)
            // [^a] recovered + [^b] revealed + both definitions = 3
            val markers = editor.inlayModel.getInlineElementsInRange(0, doc.textLength)
                .mapNotNull { it.renderer as? NativeFootnoteMarkerRenderer }
            assertTrue(
                "deferred footnote [^a] must recover during incremental caret move into [^b]",
                markers.any { it.role == FootnoteRole.REFERENCE && it.sourceRange == refA },
            )
            assertFalse(
                "active footnote [^b] must be revealed",
                markers.any { it.role == FootnoteRole.REFERENCE && it.sourceRange == refB },
            )
        } finally {
            Disposer.dispose(controller)
            if (foreignFold.isValid) {
                editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
                    editor.foldingModel.removeFoldRegion(foreignFold)
                }
            }
        }
    }

    private fun stubActivitySettings() = MarkFlowRuntimeSettings(
        mermaidSizeMode = "FIT_TO_VIEWPORT",
        mermaidZoomPercent = 100,
        themeSource = "LIGHT",
        mermaidErrorDisplay = "INLINE_ERROR_BOX",
        katexDisplayDensity = "COMFORTABLE",
        mermaidSyntaxErrorMessage = "Diagram syntax error",
        fontFamily = "",
        baseFontSizePx = 16,
        ideColorScheme = mapOf("foreground" to "#112233"),
        ideFontFamily = "JetBrains Mono",
        ideDark = false,
        settingsRevision = 1,
    )

    private class ActivityCountingFoldingListener : FoldingListener {
        var batchEnds = 0
            private set

        override fun onFoldProcessingEnd() {
            batchEnds += 1
        }

        fun reset() {
            batchEnds = 0
        }
    }

    private class ActivityCountingMarkupListener : MarkupModelListener {
        var added = 0
            private set
        var removed = 0
            private set

        override fun afterAdded(highlighter: RangeHighlighterEx) {
            added += 1
        }

        override fun afterRemoved(highlighter: RangeHighlighterEx) {
            removed += 1
        }

        fun reset() {
            added = 0
            removed = 0
        }
    }

    private class ImmediatePngRuntime : DerivedRendererRuntime {
        override fun render(
            request: DerivedRendererRuntimeRequest,
            callback: (DerivedRendererRuntimeResult) -> Unit,
        ) {
            val image = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB)
            val bytes = ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
            callback(
                DerivedRendererRuntimeResult(
                    requestId = request.requestId,
                    kind = request.kind.wireName,
                    status = "success",
                    identity = request.identity,
                    presentationArtifact = DerivedRendererPresentationArtifact(
                        mediaType = "image/png",
                        contentBase64 = Base64.getEncoder().encodeToString(bytes),
                        width = 4,
                        height = 4,
                    ),
                )
            )
        }

        override fun cancel(requestId: String) = Unit
        override fun dispose() = Unit
    }

    private class NoOpDerivedRuntime : DerivedRendererRuntime {
        override fun render(
            request: DerivedRendererRuntimeRequest,
            callback: (DerivedRendererRuntimeResult) -> Unit,
        ) = Unit

        override fun cancel(requestId: String) = Unit
        override fun dispose() = Unit
    }

    private object NoOpRawHtmlActivityRenderer : NativeRawHtmlRenderer {
        override fun render(source: String, callback: (NativeRawHtmlRenderResult) -> Unit) = Unit
    }
}
