package com.algorist.markflow.editor.native

import com.algorist.markflow.renderer.DerivedRendererRuntime
import com.algorist.markflow.renderer.DerivedRendererRuntimeRequest
import com.algorist.markflow.renderer.DerivedRendererRuntimeResult
import com.algorist.markflow.settings.state.MarkFlowRuntimeSettings
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.EditorCustomElementRenderer
import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.InlayModel
import com.intellij.openapi.editor.ex.FoldingListener
import com.intellij.openapi.editor.ex.FoldingModelEx
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.accessibility.ScreenReader
import java.awt.Graphics
import java.awt.Rectangle

class NativeFoldingBatchTest : BasePlatformTestCase() {

    fun testFullControllerBatchesAreConstantAcrossDocumentSizes() {
        val smallBatches = measureFullControllerBatches(targetBytes = 12 * 1024, fileName = "folding-batch-12kb.md")
        val largeBatches = measureFullControllerBatches(targetBytes = 250 * 1024, fileName = "folding-batch-250kb.md")

        assertTrue("12KB applyPlan batches should be <= 12 (was ${smallBatches.apply})", smallBatches.apply <= 12)
        assertTrue("250KB applyPlan batches should be <= 12 (was ${largeBatches.apply})", largeBatches.apply <= 12)
        assertEquals(
            "applyPlan folding batch count must remain O(1) across 12KB vs 250KB",
            smallBatches.apply,
            largeBatches.apply,
        )
        assertTrue("12KB refresh batches must run and be <= 12 (was ${smallBatches.refresh})", smallBatches.refresh in 1..12)
        assertTrue("250KB refresh batches must run and be <= 12 (was ${largeBatches.refresh})", largeBatches.refresh in 1..12)
        assertTrue("12KB dispose batches should be <= 12 (was ${smallBatches.dispose})", smallBatches.dispose <= 12)
        assertTrue("250KB dispose batches should be <= 12 (was ${largeBatches.dispose})", largeBatches.dispose <= 12)
    }

    fun testStandaloneBlockQuoteListAndTableControllersBatchManyInlaysAndFolds() {
        val source = buildString {
            append("Intro line\n\n")
            repeat(60) { i ->
                append("> Quote block $i\n\n")
                append("- List item $i\n\n")
                append("| H1 | H2 |\n| --- | --- |\n| a$i | b$i |\n\n")
            }
        }
        myFixture.configureByText("folding-batch-standalone-blocks.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val initialStamp = doc.modificationStamp
        editor.caretModel.moveToOffset(2)

        val foldingListener = CountingFoldingListener()
        val inlayListener = CountingInlayListener()
        val listenerLifetime = Disposer.newDisposable("standalone-blocks-batch-listener")
        Disposer.register(testRootDisposable, listenerLifetime)
        (editor.foldingModel as FoldingModelEx).addListener(foldingListener, listenerLifetime)
        editor.inlayModel.addListener(inlayListener, listenerLifetime)

        val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L))
        assertEquals(ProjectionPlanStatus.READY, plan.status)

        val blockQuotes = NativeBlockQuotePresentationController(editor)
        val lists = NativeListPresentationController(editor)
        val tables = NativeTablePresentationController(editor)
        try {
            foldingListener.reset(); inlayListener.reset()
            blockQuotes.applyPlan(plan, richPresentationEnabled = true)
            assertEquals(60, blockQuotes.evidenceSnapshot().ownedInlays)
            assertEquals("60 blockquotes must apply in 1 folding batch", 1, foldingListener.batchEnds)
            assertEquals("60 blockquotes must apply in 1 inlay batch", 1, inlayListener.batchStarts)

            foldingListener.reset(); inlayListener.reset()
            lists.applyPlan(plan, richPresentationEnabled = true)
            assertEquals(60, lists.evidenceSnapshot().ownedInlays)
            assertEquals("60 lists must apply in 1 folding batch", 1, foldingListener.batchEnds)
            assertEquals("60 lists must apply in 1 inlay batch", 1, inlayListener.batchStarts)

            foldingListener.reset(); inlayListener.reset()
            tables.applyPlan(plan)
            assertEquals(60, tables.evidenceSnapshot().ownedInlays)
            assertEquals("60 tables must apply in 1 folding batch", 1, foldingListener.batchEnds)
            assertEquals("60 tables must apply in 1 inlay batch", 1, inlayListener.batchStarts)

            foldingListener.reset(); inlayListener.reset()
            blockQuotes.clearPresentation()
            assertEquals("clearing 60 blockquotes must use 1 folding batch", 1, foldingListener.batchEnds)
            assertEquals("clearing 60 blockquotes must use 1 inlay batch", 1, inlayListener.batchStarts)
            assertEquals(0, blockQuotes.evidenceSnapshot().ownedInlays)
            assertEquals(0, blockQuotes.evidenceSnapshot().ownedFolds)

            foldingListener.reset(); inlayListener.reset()
            lists.clearPresentation()
            assertEquals("clearing 60 lists must use 1 folding batch", 1, foldingListener.batchEnds)
            assertEquals("clearing 60 lists must use 1 inlay batch", 1, inlayListener.batchStarts)
            assertEquals(0, lists.evidenceSnapshot().ownedInlays)
            assertEquals(0, lists.evidenceSnapshot().ownedFolds)

            foldingListener.reset(); inlayListener.reset()
            Disposer.dispose(tables)
            assertEquals("disposing 60 tables must use 1 folding batch", 1, foldingListener.batchEnds)
            assertEquals("disposing 60 tables must use 1 inlay batch", 1, inlayListener.batchStarts)
            assertEquals(0, tables.evidenceSnapshot().ownedInlays)
            assertEquals(0, tables.evidenceSnapshot().ownedFolds)
            assertEquals(0, editor.foldingModel.allFoldRegions.size)

            assertEquals(source, doc.text)
            assertEquals(initialStamp, doc.modificationStamp)
        } finally {
            Disposer.dispose(blockQuotes)
            Disposer.dispose(lists)
            Disposer.dispose(tables)
        }
    }

    fun testStandaloneDerivedControllerBatchesManyReservedFoldsIntoOnePass() {
        val mathSource = buildString {
            append("Intro line\n\n")
            repeat(150) { i ->
                append("$$\nx_{$i} + y_{$i}\n$$\n\n")
            }
        }
        myFixture.configureByText("folding-batch-derived.md", mathSource)
        val editor = myFixture.editor
        val doc = editor.document
        val initialStamp = doc.modificationStamp
        editor.caretModel.moveToOffset(2)

        val listener = CountingFoldingListener()
        val listenerLifetime = Disposer.newDisposable("derived-folding-batch-listener")
        Disposer.register(testRootDisposable, listenerLifetime)
        (editor.foldingModel as FoldingModelEx).addListener(listener, listenerLifetime)

        val controller = NativeDerivedPresentationController(
            editor = editor,
            runtime = AcceptingStubRuntime(),
            settingsProvider = { stubSettings() },
            richPresentationEnabled = { true },
        )
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L))
            listener.reset()
            controller.applyPlan(plan)
            assertEquals(150, controller.evidenceSnapshot().ownedFolds)
            assertEquals("150 reserved folds must fire onFoldProcessingEnd exactly once", 1, listener.batchEnds)
            assertEquals(mathSource, doc.text)
            assertEquals(initialStamp, doc.modificationStamp)

            listener.reset()
            Disposer.dispose(controller)
            assertEquals("disposing 150 reserved folds must fire onFoldProcessingEnd exactly once", 1, listener.batchEnds)
            assertEquals(0, editor.foldingModel.allFoldRegions.size)
            assertEquals(mathSource, doc.text)
            assertEquals(initialStamp, doc.modificationStamp)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testBatchRollsBackFoldsAndDisposesInlaysOnFailureAndAbort() {
        val source = buildNumberedLines()
        myFixture.configureByText("folding-batch-rollback.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val batch = NativePresentationBatch(editor)

        val listener = CountingFoldingListener()
        val listenerLifetime = Disposer.newDisposable("rollback-batch-listener")
        Disposer.register(testRootDisposable, listenerLifetime)
        (editor.foldingModel as FoldingModelEx).addListener(listener, listenerLifetime)

        // Case A: an afterFolding step throws after an earlier step succeeded.
        var keptInlay: Inlay<*>? = null
        var keptFold: FoldRegion? = null
        var rolledBackFold: FoldRegion? = null
        val stepError = runCatching {
            batch.run {
                val f1 = checkNotNull(editor.foldingModel.addFoldRegion(doc.getLineStartOffset(0), doc.getLineEndOffset(0), ""))
                val f2 = checkNotNull(editor.foldingModel.addFoldRegion(doc.getLineStartOffset(1), doc.getLineEndOffset(1), ""))
                f1.isExpanded = false
                f2.isExpanded = false
                keptFold = f1
                rolledBackFold = f2
                batch.afterFolding(onAbort = { batch.removeFolds(listOf(f1)) }) {
                    keptInlay = editor.inlayModel.addInlineElement(doc.getLineEndOffset(0), true, StubInlayRenderer)
                }
                batch.afterFolding(onAbort = { batch.removeFolds(listOf(f2)) }) {
                    throw IllegalStateException("simulated inlay failure")
                }
            }
        }.exceptionOrNull()
        assertTrue(stepError is IllegalStateException)
        assertTrue("successful step inlay must stay valid", keptInlay?.isValid == true)
        assertTrue("successful step fold must stay valid", keptFold?.isValid == true)
        assertFalse("failing step fold must be rolled back", rolledBackFold?.isValid == true)
        keptInlay?.takeIf { it.isValid }?.dispose()
        keptFold?.let { batch.removeFolds(listOf(it)) }
        assertEquals(0, editor.foldingModel.allFoldRegions.size)

        // Case B: aborted folding pass disposes queued inlays and rolls back 20 folds in ONE trailing batch.
        val existingInlays = (0 until 5).map { i ->
            checkNotNull(editor.inlayModel.addInlineElement(doc.getLineEndOffset(i), true, StubInlayRenderer))
        }
        val abortedFolds = mutableListOf<FoldRegion>()
        listener.reset()
        val abortError = runCatching {
            batch.run {
                existingInlays.forEach { batch.disposeInlay(it) }
                repeat(20) { i ->
                    val fold = checkNotNull(editor.foldingModel.addFoldRegion(doc.getLineStartOffset(i + 5), doc.getLineEndOffset(i + 5), ""))
                    fold.isExpanded = false
                    abortedFolds += fold
                    batch.afterFolding(onAbort = { batch.removeFolds(listOf(fold)) }) {
                        error("must never execute on aborted pass")
                    }
                }
                throw IllegalStateException("simulated folding abort")
            }
        }.exceptionOrNull()
        assertTrue(abortError is IllegalStateException)
        assertTrue("queued inlays must be disposed even when folding aborts", existingInlays.all { !it.isValid })
        assertTrue("all 20 aborted folds must be rolled back", abortedFolds.all { !it.isValid })
        assertEquals(0, editor.foldingModel.allFoldRegions.size)
        // 1 outer aborted batch + 1 trailing batched rollback = 2 total batch ends.
        assertEquals("20 aborted rollbacks must execute in one trailing folding batch", 2, listener.batchEnds)
    }

    fun testDrainLimitOverflowAbortsRemainingStepsDisposesInlaysAndThrows() {
        val source = buildNumberedLines()
        myFixture.configureByText("folding-batch-drain-overflow.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val batch = NativePresentationBatch(editor)

        val overflowInlay = checkNotNull(
            editor.inlayModel.addInlineElement(doc.getLineStartOffset(10), true, StubInlayRenderer)
        )
        var overflowFold: FoldRegion? = null
        var overflowActionRan = false

        fun schedulePass(remaining: Int) {
            batch.afterFolding {
                batch.run {
                    if (remaining > 0) {
                        schedulePass(remaining - 1)
                    } else {
                        val fold = checkNotNull(
                            editor.foldingModel.addFoldRegion(doc.getLineStartOffset(10), doc.getLineEndOffset(10), "")
                        )
                        fold.isExpanded = false
                        overflowFold = fold
                        batch.disposeInlay(overflowInlay)
                        batch.afterFolding(
                            onAbort = { if (fold.isValid) editor.foldingModel.removeFoldRegion(fold) },
                        ) {
                            overflowActionRan = true
                        }
                    }
                }
            }
        }

        val error = runCatching {
            batch.run {
                schedulePass(remaining = 3)
            }
        }.exceptionOrNull()

        val message = error?.message.orEmpty()
        assertTrue("Expected IllegalStateException, got $error", error is IllegalStateException)
        assertTrue(
            "Expected drain limit message, got $message",
            message.contains("exceeded max drain passes"),
        )
        assertFalse("overflow step action must not execute", overflowActionRan)
        assertFalse("overflow queued inlay must be disposed", overflowInlay.isValid)
        assertNotNull("overflow fold should have been created on pass 4", overflowFold)
        assertFalse("overflow fold must be rolled back", overflowFold?.isValid == true)
        assertEquals(0, editor.foldingModel.allFoldRegions.size)
    }

    fun testMidDrainExceptionAbortsNewlyQueuedWorkAndPreservesOriginalError() {
        val source = buildNumberedLines()
        myFixture.configureByText("folding-batch-mid-drain-exception.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val batch = NativePresentationBatch(editor)

        val deferredInlay = checkNotNull(
            editor.inlayModel.addInlineElement(doc.getLineStartOffset(12), true, StubInlayRenderer)
        )
        var deferredFold: FoldRegion? = null
        var deferredActionRan = false

        val error = runCatching {
            batch.run {
                batch.afterFolding {
                    batch.run {
                        val fold = checkNotNull(
                            editor.foldingModel.addFoldRegion(doc.getLineStartOffset(12), doc.getLineEndOffset(12), "")
                        )
                        fold.isExpanded = false
                        deferredFold = fold
                        batch.disposeInlay(deferredInlay)
                        batch.afterFolding(
                            onAbort = { if (fold.isValid) editor.foldingModel.removeFoldRegion(fold) },
                        ) {
                            deferredActionRan = true
                        }
                    }
                }
                batch.afterFolding {
                    throw IllegalArgumentException("synthetic step failure")
                }
            }
        }.exceptionOrNull()

        assertTrue("Expected IllegalArgumentException, got $error", error is IllegalArgumentException)
        assertEquals("synthetic step failure", error?.message)
        assertFalse("deferred step action must not execute after mid-drain exception", deferredActionRan)
        assertFalse("deferred queued inlay must be disposed", deferredInlay.isValid)
        assertNotNull("deferred fold should have been created", deferredFold)
        assertFalse("deferred fold must be rolled back", deferredFold?.isValid == true)
        assertEquals(0, editor.foldingModel.allFoldRegions.size)
    }

    fun testImmediateAfterFoldingRunsOnAbortWhenActionThrows() {
        val source = buildNumberedLines()
        myFixture.configureByText("folding-batch-immediate-abort.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val batch = NativePresentationBatch(editor)

        var fold: FoldRegion? = null
        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            fold = checkNotNull(editor.foldingModel.addFoldRegion(doc.getLineStartOffset(2), doc.getLineEndOffset(2), ""))
            fold?.isExpanded = false
        }
        val installedFold = checkNotNull(fold)
        val error = runCatching {
            batch.afterFolding(onAbort = { batch.removeFolds(listOf(installedFold)) }) {
                throw IllegalStateException("async inlay install failed")
            }
        }.exceptionOrNull()

        assertTrue("Expected IllegalStateException, got $error", error is IllegalStateException)
        assertEquals("async inlay install failed", error?.message)
        assertFalse("fold must be rolled back when immediate afterFolding throws", installedFold.isValid)
        assertEquals(0, editor.foldingModel.allFoldRegions.size)
    }

    fun testFailedInlayDisposalIsRetainedAndDisposedOnSubsequentBatchRun() {
        val source = buildNumberedLines()
        myFixture.configureByText("folding-batch-retry-inlay-dispose.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val batch = NativePresentationBatch(editor)

        val realInlay = checkNotNull(
            editor.inlayModel.addInlineElement(doc.getLineStartOffset(5), true, StubInlayRenderer)
        )
        val flakyInlay = FlakyDisposeInlay(realInlay, remainingFailures = 2)

        val firstError = runCatching {
            batch.run {
                batch.disposeInlay(flakyInlay)
            }
        }.exceptionOrNull()
        assertTrue("Expected IllegalStateException, got $firstError", firstError is IllegalStateException)
        assertEquals("transient inlay disposal failure", firstError?.message)
        assertEquals("expected inlay-batch and fallback disposal attempts", 2, flakyInlay.disposeAttempts)
        assertTrue("real inlay must remain valid while disposal keeps failing", realInlay.isValid)

        batch.run {}
        assertFalse("retained failed inlay must be disposed on subsequent batch run", realInlay.isValid)
        assertEquals(3, flakyInlay.disposeAttempts)

        batch.run {}
        assertEquals("disposed inlay must not be retried again", 3, flakyInlay.disposeAttempts)
    }

    fun testFoldRegionsOverlappingPreservesForeignFoldContainmentAndBlocking() {
        val source = buildString {
            append("# Title\n\n")
            append("> Quoted foreign line\n\n")
            append("- list item foreign\n\n")
            append("```kotlin\nval a = 1\n```\n\n")
            append("    indented foreign\n\n")
            append("Tail paragraph\n")
        }
        myFixture.configureByText("folding-overlap-foreign.md", source)
        val editor = myFixture.editor
        val doc = editor.document
        val initialStamp = doc.modificationStamp
        editor.caretModel.moveToOffset(source.indexOf("Tail paragraph") + 2)

        val quoteStart = source.indexOf("> Quoted")
        val quoteEnd = source.indexOf("\n\n- list")
        val listStart = source.indexOf("- list")
        val listEnd = source.indexOf("\n\n```kotlin")
        val fenceStart = source.indexOf("```kotlin")
        val fenceEnd = source.indexOf("\n\n    indented")
        val indentedStart = source.indexOf("    indented")
        val indentedEnd = source.indexOf("\n\nTail paragraph")
        val headingEnd = doc.getLineEndOffset(0)

        val foreignFolds = mutableListOf<FoldRegion>()
        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            listOf(
                0 to headingEnd,
                quoteStart to quoteEnd,
                listStart to listEnd,
                fenceStart to fenceEnd,
                indentedStart to indentedEnd,
            ).forEach { (start, end) ->
                val fold = checkNotNull(editor.foldingModel.addFoldRegion(start, end, "foreign"))
                fold.isExpanded = false
                foreignFolds += fold
            }
        }

        val overlappingQuote = editor.foldRegionsOverlapping(quoteStart, quoteEnd)
        assertTrue(overlappingQuote.any { it.startOffset == quoteStart && it.endOffset == quoteEnd })
        assertFalse(overlappingQuote.any { it.startOffset == indentedStart && it.endOffset == indentedEnd })

        val ordinary = NativeOrdinaryPresentationController(editor)
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L))
            ordinary.applyPlan(plan, richPresentationEnabled = true)
            val evidence = ordinary.evidenceSnapshot()
            // Every block covered by a collapsed foreign fold must fail closed rather than stealing it.
            assertEquals(0, evidence.headingInlays)
            assertEquals(0, evidence.blockQuoteInlays)
            assertEquals(0, evidence.listInlays)
            assertEquals(0, evidence.fencedCodeInlays)
            assertEquals(0, evidence.indentedCodeInlays)
            assertTrue(foreignFolds.all { it.isValid && !it.isExpanded })
            assertEquals(source, doc.text)
            assertEquals(initialStamp, doc.modificationStamp)
        } finally {
            Disposer.dispose(ordinary)
            editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
                foreignFolds.forEach { if (it.isValid) editor.foldingModel.removeFoldRegion(it) }
            }
        }
    }

    private data class BatchCounts(val apply: Int, val refresh: Int, val dispose: Int)

    private fun measureFullControllerBatches(targetBytes: Int, fileName: String): BatchCounts {
        val source = buildMixedMarkdownBenchmarkCorpus(targetBytes = targetBytes)
        myFixture.configureByText(fileName, source)
        val editor = myFixture.editor
        val doc = editor.document
        val initialStamp = doc.modificationStamp
        editor.caretModel.moveToOffset(source.indexOf("Plain body prose") + 2)

        val listener = CountingFoldingListener()
        val listenerLifetime = Disposer.newDisposable("folding-batch-listener-$fileName")
        Disposer.register(testRootDisposable, listenerLifetime)
        (editor.foldingModel as FoldingModelEx).addListener(listener, listenerLifetime)

        val initialScreenReader = ScreenReader.isActive()
        ScreenReader.setActive(false)
        val derived = NativeDerivedPresentationController(
            editor = editor,
            runtime = AcceptingStubRuntime(),
            settingsProvider = { stubSettings() },
            richPresentationEnabled = { true },
        )
        val hostResources = NativeHostResourcePresentationController(
            editor = editor,
            documentPathProvider = { null },
            richPresentationEnabled = { true },
        )
        val rawHtml = NativeRawHtmlPresentationController(
            editor = editor,
            renderer = NoOpRawHtmlRenderer,
            richPresentationEnabled = { true },
        )
        var controller: NativePresentationController? = null
        try {
            listener.reset()
            controller = NativePresentationController(
                editor = editor,
                configGeneration = { 1L },
                derivedPresentation = derived,
                hostResources = hostResources,
                rawHtmlPresentation = rawHtml,
                richPresentationEnabled = { true },
            )
            val applyBatches = listener.batchEnds
            val evidence = controller.evidenceSnapshot()
            assertEquals(ProjectionPlanStatus.READY, evidence.planStatus)
            assertTrue(evidence.ownedFolds > 0)
            assertTrue(derived.evidenceSnapshot().ownedFolds > 0)
            assertEquals(source, doc.text)
            assertEquals(initialStamp, doc.modificationStamp)

            val quotesBeforeRefresh = evidence.blockQuoteInlays
            listener.reset()
            editor.caretModel.moveToOffset(source.indexOf("Quoted line") + 2)
            val refreshBatches = listener.batchEnds
            assertEquals(
                "moving caret into blockquote must reveal that blockquote",
                quotesBeforeRefresh - 1,
                controller.evidenceSnapshot().blockQuoteInlays,
            )
            assertEquals(source, doc.text)
            assertEquals(initialStamp, doc.modificationStamp)

            listener.reset()
            Disposer.dispose(controller)
            controller = null
            val disposeBatches = listener.batchEnds
            assertEquals(0, editor.foldingModel.allFoldRegions.size)
            assertEquals(source, doc.text)
            assertEquals(initialStamp, doc.modificationStamp)
            return BatchCounts(apply = applyBatches, refresh = refreshBatches, dispose = disposeBatches)
        } finally {
            controller?.let(Disposer::dispose)
            Disposer.dispose(listenerLifetime)
            ScreenReader.setActive(initialScreenReader)
        }
    }

    private fun stubSettings() = MarkFlowRuntimeSettings(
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

    private object StubInlayRenderer : EditorCustomElementRenderer {
        override fun calcWidthInPixels(inlay: Inlay<*>): Int = 8
        override fun paint(
            inlay: Inlay<*>,
            g: Graphics,
            targetRegion: Rectangle,
            textAttributes: TextAttributes,
        ) = Unit
    }

    private class CountingFoldingListener : FoldingListener {
        var batchEnds = 0
            private set

        override fun onFoldProcessingEnd() {
            batchEnds += 1
        }

        fun reset() {
            batchEnds = 0
        }
    }

    private class CountingInlayListener : InlayModel.Listener {
        var batchStarts = 0
            private set

        override fun onBatchModeStart(editor: Editor) {
            batchStarts += 1
        }

        fun reset() {
            batchStarts = 0
        }
    }

    private class AcceptingStubRuntime : DerivedRendererRuntime {
        override fun render(
            request: DerivedRendererRuntimeRequest,
            callback: (DerivedRendererRuntimeResult) -> Unit,
        ) = Unit

        override fun cancel(requestId: String) = Unit
        override fun dispose() = Unit
    }

    private fun buildNumberedLines(count: Int = 30): String =
        buildString { repeat(count) { i -> append("line-$i content\n") } }

    private class FlakyDisposeInlay<T : EditorCustomElementRenderer>(
        private val delegate: Inlay<T>,
        private var remainingFailures: Int,
    ) : Inlay<T> by delegate {
        var disposeAttempts = 0
            private set

        override fun dispose() {
            disposeAttempts += 1
            if (remainingFailures > 0) {
                remainingFailures -= 1
                throw IllegalStateException("transient inlay disposal failure")
            }
            delegate.dispose()
        }
    }

    private object NoOpRawHtmlRenderer : NativeRawHtmlRenderer {
        override fun render(source: String, callback: (NativeRawHtmlRenderResult) -> Unit) = Unit
    }
}
