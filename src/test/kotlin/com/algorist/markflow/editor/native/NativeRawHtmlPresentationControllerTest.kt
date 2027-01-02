package com.algorist.markflow.editor.native

import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import java.awt.image.BufferedImage
import java.nio.file.Files
import java.nio.file.Path

class NativeRawHtmlPresentationControllerTest : BasePlatformTestCase() {
    fun testSafeInlinePreviewIsSourceNeutralAndCaretRevealRestoresExactSource() {
        val source = "Before <span>safe content</span> after.\n"
        myFixture.configureByText("safe-html.md", source)
        myFixture.editor.caretModel.moveToOffset(0)
        val stampBefore = myFixture.editor.document.modificationStamp
        val controller = NativeRawHtmlPresentationController(myFixture.editor, SuccessRenderer)

        controller.applyPlan(plan())
        assertEquals(1, controller.evidenceSnapshot().fragments)
        assertEquals(1, controller.evidenceSnapshot().decodedArtifacts)
        assertEquals(1, controller.evidenceSnapshot().ownedInlays)
        assertEquals(1, controller.evidenceSnapshot().ownedFolds)
        assertEquals(source, myFixture.editor.document.text)
        assertEquals(stampBefore, myFixture.editor.document.modificationStamp)

        val htmlOffset = source.indexOf("safe content")
        myFixture.editor.caretModel.moveToOffset(htmlOffset)
        assertEquals(0, controller.evidenceSnapshot().ownedInlays)
        assertEquals(0, controller.evidenceSnapshot().ownedFolds)
        assertEquals(source, myFixture.editor.document.text)

        myFixture.editor.caretModel.moveToOffset(0)
        assertEquals(1, controller.evidenceSnapshot().ownedInlays)
        assertEquals(1, controller.evidenceSnapshot().ownedFolds)
        assertEquals(source, myFixture.editor.document.text)
        Disposer.dispose(controller)
    }

    fun testRepositoryRawHtmlExampleProducesRealSafePresentationAndLocalFallbacks() {
        val source = Files.readString(
            Path.of("examples", "raw-html-support.md").toAbsolutePath().normalize()
        )
        myFixture.configureByText("raw-html-support.md", source)
        myFixture.editor.caretModel.moveToOffset(0)
        val stampBefore = myFixture.editor.document.modificationStamp
        val controller = NativeRawHtmlPresentationController(
            editor = myFixture.editor,
            renderer = SynchronousProductionRenderer,
        )

        controller.applyPlan(plan())
        val evidence = controller.evidenceSnapshot()

        assertTrue("repository example produced no raw-HTML fragments", evidence.fragments > 0)
        assertTrue("safe repository example fragments produced no decoded artifacts", evidence.decodedArtifacts > 0)
        assertTrue("safe repository example fragments produced no visible inlays", evidence.ownedInlays > 0)
        assertEquals(evidence.ownedInlays, evidence.ownedFolds)
        assertTrue("blocked/unsupported example cases did not exercise exact-source fallback", evidence.blockedPreviews > 0)
        assertEquals(0L, evidence.rendererFailures)
        assertEquals(source, myFixture.editor.document.text)
        assertEquals(stampBefore, myFixture.editor.document.modificationStamp)
        Disposer.dispose(controller)
    }

    fun testAccessibilityFallbackKeepsExactSourceAndSkipsRenderer() {
        val source = "Before <span>safe</span> after.\n"
        myFixture.configureByText("accessible-html.md", source)
        val renderer = DeferredRenderer()
        val controller = NativeRawHtmlPresentationController(
            editor = myFixture.editor,
            renderer = renderer,
            richPresentationEnabled = { false },
        )

        controller.applyPlan(plan())
        val evidence = controller.evidenceSnapshot()
        assertEquals(1, evidence.fragments)
        assertEquals(1L, evidence.accessibilityFallbacks)
        assertEquals(0, evidence.pendingRequests)
        assertEquals(0, evidence.ownedInlays)
        assertEquals(0, evidence.ownedFolds)
        assertTrue(renderer.callbacks.isEmpty())
        assertEquals(source, myFixture.editor.document.text)
        Disposer.dispose(controller)
    }

    fun testActiveModeRejectsPendingHtmlResultBeforeOwnerRefresh() {
        val source = "Before <span>safe</span> after.\n"
        myFixture.configureByText("screen-reader-html-result.md", source)
        myFixture.editor.caretModel.moveToOffset(0)
        val stamp = myFixture.editor.document.modificationStamp
        var enabled = true
        val renderer = DeferredRenderer()
        val controller = NativeRawHtmlPresentationController(
            editor = myFixture.editor,
            renderer = renderer,
            richPresentationEnabled = { enabled },
        )
        Disposer.register(testRootDisposable, controller)
        val current = plan()
        controller.applyPlan(current)
        assertEquals(1, renderer.callbacks.size)
        enabled = false
        renderer.callbacks.single()(NativeRawHtmlRenderResult.Success(onePixel()))
        UIUtil.dispatchAllInvocationEvents()
        val withheld = controller.evidenceSnapshot()
        assertEquals(0, withheld.decodedArtifacts)
        assertEquals(0, withheld.ownedInlays)
        assertEquals(0, withheld.ownedFolds)
        assertEquals(1L, withheld.staleResultsRejected)
        controller.applyPlan(current)
        enabled = true
        controller.applyPlan(current)
        renderer.callbacks.last()(NativeRawHtmlRenderResult.Success(onePixel()))
        UIUtil.dispatchAllInvocationEvents()
        assertEquals(1, controller.evidenceSnapshot().ownedInlays)
        assertEquals(source, myFixture.editor.document.text)
        assertEquals(stamp, myFixture.editor.document.modificationStamp)
    }

    fun testBlockedOrFailedPreviewLeavesOnlyExactEditableSource() {
        val source = "Before <span>safe</span> after.\n"
        myFixture.configureByText("blocked-html.md", source)
        myFixture.editor.caretModel.moveToOffset(0)

        val blocked = NativeRawHtmlPresentationController(
            myFixture.editor,
            NativeRawHtmlRenderer { _, callback -> callback(NativeRawHtmlRenderResult.Blocked("ACTIVE_TAG")) },
        )
        blocked.applyPlan(plan())
        assertEquals(1L, blocked.evidenceSnapshot().blockedPreviews)
        assertEquals(0, blocked.evidenceSnapshot().ownedInlays)
        assertEquals(0, blocked.evidenceSnapshot().ownedFolds)
        assertEquals(source, myFixture.editor.document.text)
        Disposer.dispose(blocked)

        val failed = NativeRawHtmlPresentationController(
            myFixture.editor,
            NativeRawHtmlRenderer { _, callback -> callback(NativeRawHtmlRenderResult.Failure("SYNTHETIC")) },
        )
        failed.applyPlan(plan())
        assertEquals(1L, failed.evidenceSnapshot().rendererFailures)
        assertEquals(0, failed.evidenceSnapshot().ownedInlays)
        assertEquals(0, failed.evidenceSnapshot().ownedFolds)
        assertEquals(source, myFixture.editor.document.text)
        Disposer.dispose(failed)
    }

    fun testDocumentMutationInvalidatesPendingPreviewBeforeLateResult() {
        val source = "Before <span>safe</span> after.\n"
        myFixture.configureByText("stale-html.md", source)
        myFixture.editor.caretModel.moveToOffset(0)
        val renderer = DeferredRenderer()
        val controller = NativeRawHtmlPresentationController(myFixture.editor, renderer)

        controller.applyPlan(plan())
        assertEquals(1, controller.evidenceSnapshot().pendingRequests)
        assertEquals(1, renderer.callbacks.size)

        WriteCommandAction.runWriteCommandAction(project) {
            myFixture.editor.document.insertString(myFixture.editor.document.textLength, "new source\n")
        }
        val editedSource = myFixture.editor.document.text
        assertEquals(0, controller.evidenceSnapshot().pendingRequests)
        assertEquals(1L, controller.evidenceSnapshot().staleResultsRejected)
        assertEquals(0, controller.evidenceSnapshot().ownedInlays)
        assertEquals(0, controller.evidenceSnapshot().ownedFolds)

        renderer.callbacks.single().invoke(NativeRawHtmlRenderResult.Success(onePixel()))
        UIUtil.dispatchAllInvocationEvents()
        assertEquals(0, controller.evidenceSnapshot().ownedInlays)
        assertEquals(0, controller.evidenceSnapshot().ownedFolds)
        assertEquals(editedSource, myFixture.editor.document.text)
        Disposer.dispose(controller)
    }

    fun testDisposeReleasesOwnedPresentation() {
        myFixture.configureByText("dispose-html.md", "Before <span>safe</span> after.\n")
        myFixture.editor.caretModel.moveToOffset(0)
        val controller = NativeRawHtmlPresentationController(myFixture.editor, SuccessRenderer)

        controller.applyPlan(plan())
        assertEquals(1, controller.evidenceSnapshot().ownedInlays)
        assertEquals(1, controller.evidenceSnapshot().ownedFolds)

        Disposer.dispose(controller)
        assertEquals(0, controller.evidenceSnapshot().ownedInlays)
        assertEquals(0, controller.evidenceSnapshot().ownedFolds)
    }

    fun testParentPresentationControllerDisposesRawHtmlThroughDisposerTree() {
        myFixture.configureByText("parent-dispose.md", "# heading\n")
        val rawHtml = NativeRawHtmlPresentationController(myFixture.editor, SuccessRenderer)
        val parent = NativePresentationController(
            editor = myFixture.editor,
            rawHtmlPresentation = rawHtml,
        )

        assertFalse(Disposer.isDisposed(rawHtml))
        Disposer.dispose(parent)
        assertTrue(Disposer.isDisposed(rawHtml))
    }

    fun testBlockRawHtmlInlayUsesSharedViewportInsetReflowsAndCleansUpListeners() {
        val source = "Before\n\n<div>safe block</div>\n\nAfter\n"
        myFixture.configureByText("wide-block-html.md", source)
        val editor = myFixture.editor as com.intellij.openapi.editor.impl.EditorImpl
        editor.caretModel.moveToOffset(0)
        val stamp = editor.document.modificationStamp
        val originalFontSize = editor.colorsScheme.editorFontSize2D
        val image = BufferedImage(600, 200, BufferedImage.TYPE_INT_ARGB)
        val controller = NativeRawHtmlPresentationController(
            editor = editor,
            renderer = NativeRawHtmlRenderer { _, callback ->
                callback(NativeRawHtmlRenderResult.Success(image))
            },
        )
        try {
            controller.applyPlan(plan())
            val inlay = editor.inlayModel.getBlockElementsInRange(0, editor.document.textLength)
                .single { it.renderer.javaClass.name.endsWith(".NativeRawHtmlRasterInlayRenderer") }
            val policy = editorSchemeLayoutPolicy(editor)
            editor.contentComponent.setSize(0, 0)
            assertEquals(
                "unmeasured detached editor must keep intrinsic block HTML width",
                600,
                inlay.renderer.calcWidthInPixels(inlay),
            )
            assertEquals(200, inlay.renderer.calcHeightInPixels(inlay))

            // Prime ScrollingModelImpl.viewportPositioned so subsequent resizes notify VisibleAreaListener.
            editor.scrollPane.viewport.setSize(800, 300)
            editor.scrollPane.viewport.setSize(400, 300)
            com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents()
            val expectedNarrow = policy.blockContentWidth { image.width }
            assertEquals(expectedNarrow, inlay.widthInPixels)

            editor.setFontSize(originalFontSize + 10f)
            com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents()
            val expectedAfterFont = editorSchemeLayoutPolicy(editor).blockContentWidth { image.width }
            assertTrue("larger editor font must widen the shared gutter inset", expectedAfterFont < expectedNarrow)
            assertEquals(expectedAfterFont, inlay.widthInPixels)

            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)
            Disposer.dispose(controller)
            assertFalse(inlay.isValid)
            // Post-dispose viewport/font events must remain inert.
            editor.scrollPane.viewport.setSize(250, 300)
            editor.setFontSize(originalFontSize)
            com.intellij.util.ui.UIUtil.dispatchAllInvocationEvents()
            assertEquals(0, controller.evidenceSnapshot().ownedInlays)
        } finally {
            editor.setFontSize(originalFontSize)
            retireNativePresentationTree(controller)
        }
    }

    private fun plan(): NativeProjectionPlan = NativeMarkdownProjectionPlanner.plan(
        ProjectionSnapshot.capture(myFixture.editor.document, configGeneration = 1L)
    ).also { assertEquals(ProjectionPlanStatus.READY, it.status) }

    private object SuccessRenderer : NativeRawHtmlRenderer {
        override fun render(source: String, callback: (NativeRawHtmlRenderResult) -> Unit) {
            callback(NativeRawHtmlRenderResult.Success(onePixel()))
        }
    }

    private class DeferredRenderer : NativeRawHtmlRenderer {
        val callbacks = mutableListOf<(NativeRawHtmlRenderResult) -> Unit>()

        override fun render(source: String, callback: (NativeRawHtmlRenderResult) -> Unit) {
            callbacks += callback
        }
    }

    private object SynchronousProductionRenderer : NativeRawHtmlRenderer {
        override fun render(source: String, callback: (NativeRawHtmlRenderResult) -> Unit) {
            when (val sanitized = NativeRawHtmlSanitizer.sanitize(source)) {
                is NativeRawHtmlSanitizationResult.Blocked ->
                    callback(NativeRawHtmlRenderResult.Blocked(sanitized.code))
                is NativeRawHtmlSanitizationResult.Safe -> {
                    val image = NativeSwingRawHtmlRenderer.rasterizeSanitized(sanitized.html)
                    callback(NativeRawHtmlRenderResult.Success(image))
                }
            }
        }
    }

    companion object {
        private fun onePixel() = BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB)
    }
}
