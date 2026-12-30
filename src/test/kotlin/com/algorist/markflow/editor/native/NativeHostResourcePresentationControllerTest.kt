package com.algorist.markflow.editor.native

import com.algorist.markflow.trust.NativeLocalImageArtifact
import com.algorist.markflow.trust.NativeLocalImageResult
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.util.Disposer
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import com.intellij.util.ui.UIUtil
import com.intellij.util.ui.accessibility.ScreenReader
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

    fun testGeometryOnlyRevocationRetainsOnlyPreviouslyValidatedExactNavigation() {
        val source = "[allowed][docs]\n\n[docs]: https://example.com/docs\n\n" +
            "[relative](other.md)\n\n![image](local.png)\n"
        myFixture.configureByText("source-only-navigation.md", source)
        val editor = myFixture.editor
        val opened = mutableListOf<String>()
        val host = NativeHostResourcePresentationController(
            editor = editor,
            documentPathProvider = { error("no image work during source-only navigation test") },
            externalNavigator = { uri -> opened += uri.toString() },
            richPresentationEnabled = { false },
        )
        try {
            val initial = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(editor.document, 3L))
            host.applyPlan(initial)
            assertEquals(initial.identity, host.evidenceSnapshot().navigationIdentity)
            assertEquals(1, host.evidenceSnapshot().externalLinks)
            assertEquals(1, host.evidenceSnapshot().localImages)
            val allowed = source.indexOf("allowed") + 2
            val relative = source.indexOf("relative") + 2
            val image = source.indexOf("image") + 2
            val stamp = editor.document.modificationStamp

            host.revokeForSource(retainValidatedNavigation = true)
            val revoked = host.evidenceSnapshot()
            assertNull(revoked.planIdentity)
            assertEquals(initial.identity, revoked.navigationIdentity)
            assertEquals(1, revoked.externalLinks)
            assertEquals(0, revoked.localImages)
            assertEquals(0, revoked.pendingImageLoads)
            assertEquals(0, revoked.decodedImages)
            assertEquals(0, revoked.ownedImageInlays)
            assertEquals(0, revoked.ownedImageFolds)
            assertFalse(host.activateExternalLinkAt(allowed, explicitUserGesture = false))
            assertFalse(host.activateExternalLinkAt(relative, explicitUserGesture = true))
            assertFalse(host.activateExternalLinkAt(image, explicitUserGesture = true))
            assertTrue(host.activateExternalLinkAt(allowed, explicitUserGesture = true))
            assertEquals(listOf("https://example.com/docs"), opened)
            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)

            // The same exact spelling and offset are not authority after a
            // source/stamp change, even when the actual edit is elsewhere.
            WriteCommandAction.writeCommandAction(project).withName("stale retained link negative control")
                .run<RuntimeException> { editor.document.insertString(editor.document.textLength, "fresh") }
            assertFalse(host.activateExternalLinkAt(allowed, explicitUserGesture = true))
            assertEquals(1, opened.size)
            assertNull(host.evidenceSnapshot().navigationIdentity)

            val fresh = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(editor.document, 4L))
            host.applyPlan(fresh)
            assertTrue(host.activateExternalLinkAt(allowed, explicitUserGesture = true))
            assertEquals(2, opened.size)
            host.applyPlan(fresh.copy(status = ProjectionPlanStatus.DEGRADED_TO_SOURCE))
            host.revokeForSource()
            assertNull("degraded replacement may not recover navigation from earlier metadata",
                host.evidenceSnapshot().navigationIdentity)
            assertFalse(host.activateExternalLinkAt(allowed, explicitUserGesture = true))
            assertEquals(2, opened.size)

            host.applyPlan(fresh)
            assertEquals(fresh.identity, host.evidenceSnapshot().navigationIdentity)
            host.revokeForSource()
            assertNull("ordinary source revocation is not a geometry-only failure",
                host.evidenceSnapshot().navigationIdentity)
            assertFalse(host.activateExternalLinkAt(allowed, explicitUserGesture = true))
            host.applyPlan(fresh)
            assertEquals(fresh.identity, host.evidenceSnapshot().navigationIdentity)
            host.dispose()
            assertNull(host.evidenceSnapshot().navigationIdentity)
            assertFalse(host.activateExternalLinkAt(allowed, explicitUserGesture = true))
            assertEquals(2, opened.size)
        } finally {
            retireNativePresentationTree(host)
        }
    }

    fun testParentPublishesNavigationOnlyAfterCompleteCurrentReplacement() {
        val source = "[allowed](https://example.com/docs)\n\n<div>raw fixture</div>\n"
        myFixture.configureByText("navigation-replacement.md", source)
        val editor = myFixture.editor
        val stamp = editor.document.modificationStamp
        val allowed = source.indexOf("allowed") + 2
        editor.caretModel.moveToOffset(allowed)
        val previousMode = ScreenReader.isActive()
        val opened = mutableListOf<String>()
        val configurationFailure = IllegalStateException("configuration replacement failed")
        val ownerFailure = IllegalStateException("late owner application failed")
        var failConfiguration = false
        var failOwner = false
        var degradePlan = false
        var discardPlan = false
        var ownerApplications = 0
        var controller: NativePresentationController? = null
        var rawOwner: NativeRawHtmlPresentationController? = null
        var hostOwner: NativeHostResourcePresentationController? = null
        try {
            ScreenReader.setActive(false)
            val host = NativeHostResourcePresentationController(
                editor = editor,
                documentPathProvider = { null },
                externalNavigator = { uri -> opened += uri.toString() },
                richPresentationEnabled = { false },
            )
            hostOwner = host
            val raw = NativeRawHtmlPresentationController(
                editor = editor,
                renderer = NativeRawHtmlRenderer { _, _ ->
                    ownerApplications++
                    // This owner runs after the host resource owner; navigation
                    // must not be published while a later owner can still fail.
                    assertNull(host.evidenceSnapshot().navigationIdentity)
                    assertFalse(host.activateExternalLinkAt(allowed, explicitUserGesture = true))
                    if (failOwner) throw ownerFailure
                },
                richPresentationEnabled = { true },
            )
            rawOwner = raw
            val parent = NativePresentationController(
                editor = editor,
                configGeneration = {
                    if (failConfiguration) {
                        assertNull(host.evidenceSnapshot().navigationIdentity)
                        throw configurationFailure
                    }
                    3L
                },
                planner = { snapshot ->
                    val plan = NativeMarkdownProjectionPlanner.plan(snapshot)
                    when {
                        degradePlan -> plan.copy(status = ProjectionPlanStatus.DEGRADED_TO_SOURCE)
                        discardPlan -> plan.copy(identity = plan.identity.copy(configGeneration = 4L))
                        else -> plan
                    }
                },
                hostResources = host,
                rawHtmlPresentation = raw,
            )
            controller = parent
            val identity = checkNotNull(host.evidenceSnapshot().navigationIdentity)
            assertEquals(1, ownerApplications)
            assertTrue(host.activateExternalLinkAt(allowed, explicitUserGesture = true))

            fun assertDenied() {
                assertNull(host.evidenceSnapshot().navigationIdentity)
                assertFalse(host.activateExternalLinkAt(allowed, explicitUserGesture = true))
                assertEquals(source, editor.document.text)
                assertEquals(stamp, editor.document.modificationStamp)
                assertEquals(allowed, editor.caretModel.offset)
            }

            fun recover() {
                assertEquals(ProjectionApplyResult.APPLIED, parent.refreshNow())
                assertEquals(identity, host.evidenceSnapshot().navigationIdentity)
                assertTrue(host.activateExternalLinkAt(allowed, explicitUserGesture = true))
            }

            failConfiguration = true
            assertSame(configurationFailure, runCatching { parent.refreshNow() }.exceptionOrNull())
            assertDenied()
            failConfiguration = false
            recover()

            degradePlan = true
            assertEquals(ProjectionApplyResult.DEGRADED_TO_SOURCE, parent.refreshNow())
            assertDenied()
            degradePlan = false
            recover()

            discardPlan = true
            assertEquals(ProjectionApplyResult.STALE_REJECTED, parent.refreshNow())
            assertDenied()
            discardPlan = false
            recover()

            failOwner = true
            val before = ownerApplications
            assertSame(ownerFailure, runCatching { parent.refreshNow() }.exceptionOrNull())
            assertEquals(before + 1, ownerApplications)
            assertEquals(identity, host.evidenceSnapshot().planIdentity)
            assertDenied()
            failOwner = false
            recover()
            assertEquals(List(5) { "https://example.com/docs" }, opened)
        } finally {
            try {
                val parent = controller
                if (parent != null) parent.disposeAndRetireTree()
                else completeNativePresentationDisposal(
                    { rawOwner?.let(::retireNativePresentationTree) },
                    { hostOwner?.let(::retireNativePresentationTree) },
                )
            } finally {
                ScreenReader.setActive(previousMode)
            }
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

    fun testLocalImageInlayUsesSharedViewportInsetReflowsAndCleansUpListeners() {
        val source = "before\n\n![alt](wide.png)\n\nafter\n"
        myFixture.configureByText("wide-local-image.md", source)
        val editor = myFixture.editor as com.intellij.openapi.editor.impl.EditorImpl
        editor.caretModel.moveToOffset(0)
        val stamp = editor.document.modificationStamp
        val originalFontSize = editor.colorsScheme.editorFontSize2D
        val image = BufferedImage(600, 200, BufferedImage.TYPE_INT_ARGB)
        val host = NativeHostResourcePresentationController(
            editor = editor,
            documentPathProvider = { Path.of("test.md") },
            imageResolver = { _, _ ->
                NativeLocalImageResult.Success(NativeLocalImageArtifact(image, "image/png"))
            },
            richPresentationEnabled = { true },
        )
        try {
            val plan = NativeMarkdownProjectionPlanner.plan(ProjectionSnapshot.capture(editor.document, 1L))
            host.applyPlan(plan)
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (host.evidenceSnapshot().ownedImageInlays == 0 && System.nanoTime() < deadline) {
                UIUtil.dispatchAllInvocationEvents()
                Thread.sleep(10)
            }
            val inlay = editor.inlayModel.getBlockElementsInRange(0, editor.document.textLength)
                .single { it.renderer.javaClass.name.endsWith(".NativeLocalImageInlayRenderer") }
            val policy = editorSchemeLayoutPolicy(editor)
            editor.contentComponent.setSize(0, 0)
            assertEquals(
                "unmeasured detached editor must keep intrinsic image width",
                600,
                inlay.renderer.calcWidthInPixels(inlay),
            )
            assertEquals(200, inlay.renderer.calcHeightInPixels(inlay))

            // Prime ScrollingModelImpl.viewportPositioned so subsequent resizes notify VisibleAreaListener.
            editor.scrollPane.viewport.setSize(800, 300)
            editor.scrollPane.viewport.setSize(400, 300)
            UIUtil.dispatchAllInvocationEvents()
            val expectedNarrow = policy.blockContentWidth { image.width }
            assertEquals(expectedNarrow, inlay.widthInPixels)

            editor.setFontSize(originalFontSize + 10f)
            UIUtil.dispatchAllInvocationEvents()
            val expectedAfterFont = editorSchemeLayoutPolicy(editor).blockContentWidth { image.width }
            assertTrue("larger editor font must widen the shared gutter inset", expectedAfterFont < expectedNarrow)
            assertEquals(expectedAfterFont, inlay.widthInPixels)

            assertEquals(source, editor.document.text)
            assertEquals(stamp, editor.document.modificationStamp)
            Disposer.dispose(host)
            assertFalse(inlay.isValid)
            // Post-dispose viewport/font events must remain inert.
            editor.scrollPane.viewport.setSize(250, 300)
            editor.setFontSize(originalFontSize)
            UIUtil.dispatchAllInvocationEvents()
            assertEquals(0, host.evidenceSnapshot().ownedImageInlays)
        } finally {
            editor.setFontSize(originalFontSize)
            retireNativePresentationTree(host)
        }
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
