package com.algorist.markflow.editor.native

import com.algorist.markflow.renderer.DerivedRendererRuntime
import com.algorist.markflow.renderer.DerivedRendererRuntimeRequest
import com.algorist.markflow.renderer.DerivedRendererRuntimeResult
import com.algorist.markflow.settings.state.MarkFlowRuntimeSettings
import com.intellij.openapi.editor.ex.FoldingListener
import com.intellij.openapi.editor.ex.FoldingModelEx
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.accessibility.ScreenReader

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
        assertTrue("12KB refresh batches should be <= 12 (was ${smallBatches.refresh})", smallBatches.refresh <= 12)
        assertTrue("250KB refresh batches should be <= 12 (was ${largeBatches.refresh})", largeBatches.refresh <= 12)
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

        val listener = CountingFoldingListener()
        val listenerLifetime = Disposer.newDisposable("standalone-blocks-batch-listener")
        Disposer.register(testRootDisposable, listenerLifetime)
        (editor.foldingModel as FoldingModelEx).addListener(listener, listenerLifetime)

        val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(doc, 1L))
        assertEquals(ProjectionPlanStatus.READY, plan.status)

        val blockQuotes = NativeBlockQuotePresentationController(editor)
        val lists = NativeListPresentationController(editor)
        val tables = NativeTablePresentationController(editor)
        try {
            listener.reset()
            blockQuotes.applyPlan(plan, richPresentationEnabled = true)
            assertEquals(60, blockQuotes.evidenceSnapshot().ownedInlays)
            assertEquals("60 blockquotes must apply in 1 folding batch", 1, listener.batchEnds)

            listener.reset()
            lists.applyPlan(plan, richPresentationEnabled = true)
            assertEquals(60, lists.evidenceSnapshot().ownedInlays)
            assertEquals("60 lists must apply in 1 folding batch", 1, listener.batchEnds)

            listener.reset()
            tables.applyPlan(plan)
            assertEquals(60, tables.evidenceSnapshot().ownedInlays)
            assertEquals("60 tables must apply in 1 folding batch", 1, listener.batchEnds)

            listener.reset()
            blockQuotes.clearPresentation()
            assertEquals("clearing 60 blockquotes must use 1 folding batch", 1, listener.batchEnds)

            listener.reset()
            lists.clearPresentation()
            assertEquals("clearing 60 lists must use 1 folding batch", 1, listener.batchEnds)

            listener.reset()
            Disposer.dispose(tables)
            assertEquals("disposing 60 tables must use 1 folding batch", 1, listener.batchEnds)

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

        val foreignFolds = mutableListOf<com.intellij.openapi.editor.FoldRegion>()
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
        val source = buildMixedCorpus(targetBytes = targetBytes)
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

            listener.reset()
            editor.caretModel.moveToOffset(source.indexOf("Quoted line") + 2)
            val refreshBatches = listener.batchEnds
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

    private class AcceptingStubRuntime : DerivedRendererRuntime {
        override fun render(
            request: DerivedRendererRuntimeRequest,
            callback: (DerivedRendererRuntimeResult) -> Unit,
        ) = Unit

        override fun cancel(requestId: String) = Unit
        override fun dispose() = Unit
    }

    private object NoOpRawHtmlRenderer : NativeRawHtmlRenderer {
        override fun render(source: String, callback: (NativeRawHtmlRenderResult) -> Unit) = Unit
    }

    private fun buildMixedCorpus(targetBytes: Int): String {
        val sb = StringBuilder(targetBytes + 2048)
        var i = 0
        while (sb.length < targetBytes) {
            i++
            sb.append(
                """
## Section $i

Plain body prose with *emphasis*, **strong**, `inline code`, [link](https://example.com/$i), and a note.[^fn-$i]

- item one $i
- [x] done task $i

> Quoted line $i with context.

```kotlin
fun sample$i(x: Int): Int = x + $i
```

    indented code line $i

| Col A | Col B |
| --- | --- |
| val$i | desc$i |

<div>raw block $i</div>

Inline <span>html $i</span> text, ![img](img-$i.png), math ${'$'}a_{$i}+b_{$i}${'$'}, display:

${'$'}${'$'}
\int_0^1 x^{$i}\,dx
${'$'}${'$'}

```mermaid
graph LR
  A$i --> B$i
```

[^fn-$i]: Footnote definition $i.

""".trimIndent()
            )
            sb.append("\n\n")
        }
        return sb.toString()
    }
}
