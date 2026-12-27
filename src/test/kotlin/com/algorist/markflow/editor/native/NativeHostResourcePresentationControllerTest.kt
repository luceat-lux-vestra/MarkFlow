package com.algorist.markflow.editor.native

import com.algorist.markflow.trust.NativeLocalImageArtifact
import com.algorist.markflow.trust.NativeLocalImageResult
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import java.awt.image.BufferedImage
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class NativeHostResourcePresentationControllerTest : BasePlatformTestCase() {
    fun testExternalNavigationRequiresExplicitGestureAndCurrentAuthorizedLink() {
        val source = "[allowed](https://example.com/docs) and [blocked](javascript:alert(1))\n"
        myFixture.configureByText("navigation.md", source)
        val opened = mutableListOf<String>()
        val host = NativeHostResourcePresentationController(
            editor = myFixture.editor,
            documentPathProvider = { null },
            externalNavigator = { uri -> opened += uri.toString() },
            richPresentationEnabled = { false },
        )
        val controller = NativePresentationController(
            editor = myFixture.editor,
            hostResources = host,
        )
        try {
            val sourceBefore = myFixture.editor.document.text
            val stampBefore = myFixture.editor.document.modificationStamp
            val allowedOffset = source.indexOf("allowed") + 2
            val blockedOffset = source.indexOf("blocked") + 2

            assertFalse(host.activateExternalLinkAt(allowedOffset, explicitUserGesture = false))
            assertTrue(host.activateExternalLinkAt(allowedOffset, explicitUserGesture = true))
            assertFalse(host.activateExternalLinkAt(blockedOffset, explicitUserGesture = true))
            assertEquals(listOf("https://example.com/docs"), opened)

            val evidence = host.evidenceSnapshot()
            assertEquals(1, evidence.externalLinks)
            assertEquals(1L, evidence.navigationAccepted)
            assertEquals(2L, evidence.navigationRejected)
            assertEquals(sourceBefore, myFixture.editor.document.text)
            assertEquals(stampBefore, myFixture.editor.document.modificationStamp)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testStaleDocumentIdentityRejectsPreviouslyPlannedNavigation() {
        val source = "[allowed](https://example.com/docs)\n"
        myFixture.configureByText("stale-navigation.md", source)
        val opened = mutableListOf<String>()
        val host = NativeHostResourcePresentationController(
            editor = myFixture.editor,
            documentPathProvider = { null },
            externalNavigator = { uri -> opened += uri.toString() },
            richPresentationEnabled = { false },
        )
        val controller = NativePresentationController(
            editor = myFixture.editor,
            hostResources = host,
        )
        try {
            val allowedOffset = source.indexOf("allowed") + 2
            WriteCommandAction.writeCommandAction(project)
                .withName("MarkFlow #147 stale navigation proof")
                .run<RuntimeException> {
                    myFixture.editor.document.insertString(myFixture.editor.document.textLength, "fresh")
                }

            assertFalse(host.activateExternalLinkAt(allowedOffset, explicitUserGesture = true))
            assertTrue(opened.isEmpty())
            assertEquals(1L, host.evidenceSnapshot().navigationRejected)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testAccessibilityFallbackKeepsLocalImageSourceVisible() {
        val source = "before\n\n![alt](images/example.png)\n\nafter\n"
        myFixture.configureByText("accessibility-image.md", source)
        val host = NativeHostResourcePresentationController(
            editor = myFixture.editor,
            documentPathProvider = { error("image resolver must not run in accessibility fallback") },
            richPresentationEnabled = { false },
        )
        val controller = NativePresentationController(
            editor = myFixture.editor,
            hostResources = host,
        )
        try {
            val evidence = host.evidenceSnapshot()
            assertEquals(1, evidence.localImages)
            assertEquals(1L, evidence.accessibilityFallbacks)
            assertEquals(0, evidence.pendingImageLoads)
            assertEquals(0, evidence.ownedImageInlays)
            assertEquals(0, evidence.ownedImageFolds)
            assertEquals(source, myFixture.editor.document.text)
        } finally {
            Disposer.dispose(controller)
        }
    }

    fun testActiveModeRejectsPendingImageResultBeforeOwnerRefresh() {
        val source = "before\n\n![alt](image.png)\n\nafter\n"
        myFixture.configureByText("screen-reader-image-result.md", source)
        val editor = myFixture.editor
        editor.caretModel.moveToOffset(0)
        val stamp = editor.document.modificationStamp
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var enabled = true
        val host = NativeHostResourcePresentationController(
            editor = editor,
            documentPathProvider = { Path.of("test.md") },
            imageResolver = { _, _ ->
                entered.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                NativeLocalImageResult.Success(
                    NativeLocalImageArtifact(BufferedImage(1, 1, BufferedImage.TYPE_INT_ARGB), "image/png"),
                )
            },
            richPresentationEnabled = { enabled },
        )
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(editor.document, 1L))
            host.applyPlan(plan)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            enabled = false
            release.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (host.evidenceSnapshot().pendingImageLoads > 0 && System.nanoTime() < deadline) {
                UIUtil.dispatchAllInvocationEvents()
                Thread.sleep(10)
            }
            val evidence = host.evidenceSnapshot()
            assertEquals(0, evidence.pendingImageLoads)
            assertEquals(0, evidence.decodedImages)
            assertEquals(0, evidence.ownedImageInlays)
            assertEquals(0, evidence.ownedImageFolds)
            assertEquals(1L, evidence.staleImageResultsRejected)
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)
        } finally {
            release.countDown()
            Disposer.dispose(host)
        }
    }

    fun testLocalImageSizingNeverUpscalesAndBoundsLargeHeight() {
        assertEquals(800 to 400, calculateNativeLocalImageDimensions(800, 400, 1200))
        assertEquals(400 to 200, calculateNativeLocalImageDimensions(800, 400, 400))
        assertEquals(102 to 1024, calculateNativeLocalImageDimensions(1000, 10_000, 2000))
    }

    fun testWrappedHttpAutolinkUsesExplicitHostNavigationWhileUnsupportedLinkLikeSyntaxStaysInert() {
        val source = """<https://example.com/docs>
<user@example.com>
https://example.com/bare
Footnote-like syntax.[^note]
[^note]: https://example.com/footnote
"""
        myFixture.configureByText("autolink-navigation.md", source)
        val opened = mutableListOf<String>()
        val host = NativeHostResourcePresentationController(
            editor = myFixture.editor,
            documentPathProvider = { null },
            externalNavigator = { uri -> opened += uri.toString() },
            richPresentationEnabled = { false },
        )
        val controller = NativePresentationController(
            editor = myFixture.editor,
            hostResources = host,
        )
        try {
            val sourceBefore = myFixture.editor.document.text
            val stampBefore = myFixture.editor.document.modificationStamp
            val wrappedOffset = source.indexOf("https://example.com/docs") + 2
            val emailOffset = source.indexOf("user@example.com") + 2
            val bareOffset = source.indexOf("https://example.com/bare") + 2
            val footnoteOffset = source.indexOf("[^note]") + 2

            assertFalse(host.activateExternalLinkAt(wrappedOffset, explicitUserGesture = false))
            assertTrue(host.activateExternalLinkAt(wrappedOffset, explicitUserGesture = true))
            assertFalse(host.activateExternalLinkAt(emailOffset, explicitUserGesture = true))
            assertFalse(host.activateExternalLinkAt(bareOffset, explicitUserGesture = true))
            assertFalse(host.activateExternalLinkAt(footnoteOffset, explicitUserGesture = true))
            assertEquals(listOf("https://example.com/docs"), opened)

            val evidence = host.evidenceSnapshot()
            assertEquals(1, evidence.externalLinks)
            assertEquals(1L, evidence.navigationAccepted)
            assertEquals(4L, evidence.navigationRejected)
            assertEquals(sourceBefore, myFixture.editor.document.text)
            assertEquals(stampBefore, myFixture.editor.document.modificationStamp)
        } finally {
            Disposer.dispose(controller)
        }
    }

}
