package com.algorist.markflow.editor.native

import com.algorist.markflow.file.MarkFlowFileSupport
import com.algorist.markflow.renderer.DerivedRendererRuntime
import com.algorist.markflow.renderer.DerivedRendererRuntimeProvider
import com.algorist.markflow.settings.MarkFlowPresentationSettingsSink
import com.algorist.markflow.settings.MarkFlowSettingsService
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.progress.ProcessCanceledException
import com.intellij.openapi.util.Key
import com.intellij.util.ui.accessibility.ScreenReader
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicInteger

/** #563 production presentation owner. Only the owned FileEditor is registered for attachment. */
internal object NativeMarkFlowProductionLifecycle {
    private val controllerKey = Key.create<NativePresentationController>(
        "com.algorist.markflow.native.production.controller"
    )
    private val ownedControllers = IdentityHashMap<Editor, NativePresentationController>()
    private val liveOwnedControllers = AtomicInteger(0)
    private var siblingRecoveryInProgress = false

    private fun controller(editor: Editor): NativePresentationController? = editor.getUserData(controllerKey)

    internal fun hasControllerForDiagnostics(editor: Editor): Boolean = controller(editor) != null

    fun ownedController(editor: Editor): NativePresentationController? {
        ApplicationManager.getApplication().assertIsDispatchThread()
        return ownedControllers[editor]
    }

    internal val liveOwnedControllerCountForDiagnostics: Int
        get() = liveOwnedControllers.get()

    private fun attachController(
        editor: Editor,
        planner: (ProjectionSnapshot) -> NativeProjectionPlan,
    ): Boolean {
        ApplicationManager.getApplication().assertIsDispatchThread()
        if (!isAttachEligible(editor)) return false

        var hostResources: NativeHostResourcePresentationController? = null
        var derivedPresentation: NativeDerivedPresentationController? = null
        var rawHtmlPresentation: NativeRawHtmlPresentationController? = null
        val foldingLease = OwnedScreenReaderFoldingLease.forOwnedEditor(editor)
        val constructionCleanup = NativePresentationConstructionCleanupState()
        return try {
            val richEnabled = { !ScreenReader.isActive() && foldingLease?.sourceVisibilityRequired != true }
            val artifactBudget = NativePresentationArtifactBudget()
            hostResources = NativeHostResourcePresentationController(
                editor = editor,
                richPresentationEnabled = richEnabled,
                artifactBudget = artifactBudget,
            )
            derivedPresentation = NativeDerivedPresentationController(
                editor = editor,
                runtime = null,
                runtimeProvider = ::createRendererRuntimeOrNull,
                richPresentationEnabled = richEnabled,
                artifactBudget = artifactBudget,
            )
            rawHtmlPresentation = NativeRawHtmlPresentationController(
                editor = editor,
                richPresentationEnabled = richEnabled,
                artifactBudget = artifactBudget,
            )
            val controller = NativePresentationController(
                editor = editor,
                configGeneration = {
                    MarkFlowSettingsService.getInstance().runtimeSettings().settingsRevision.toLong()
                },
                derivedPresentation = derivedPresentation,
                hostResources = hostResources,
                rawHtmlPresentation = rawHtmlPresentation,
                richPresentationEnabled = richEnabled,
                screenReaderFoldingLease = foldingLease,
                planner = planner,
                recoverOwnedSiblingsAfterFailure = ::recoverOwnedSiblingsAfterFailure,
                constructionCleanupState = constructionCleanup,
                asyncInitialAttach = true,
                onAsyncInitialAttachFailure = { failedController, failure ->
                    handleAsyncInitialAttachFailure(editor, failedController, failure)
                },
            )
            editor.putUserData(controllerKey, controller)
            true
        } catch (initialFailure: Throwable) {
            handleAttachFailure(
                initialFailure = initialFailure,
                rawHtmlPresentation = rawHtmlPresentation,
                derivedPresentation = derivedPresentation,
                hostResources = hostResources,
                constructionCleanup = constructionCleanup,
                foldingLease = foldingLease,
            )
        }
    }

    private fun isAttachEligible(editor: Editor): Boolean {
        if (editor.isDisposed || editor.isViewer || controller(editor) != null) return false
        val project = editor.project ?: return false
        if (project.isDisposed) return false
        val file = FileDocumentManager.getInstance().getFile(editor.document) ?: return false
        return MarkFlowFileSupport.isMarkFlowTarget(file)
    }

    private fun handleAttachFailure(
        initialFailure: Throwable,
        rawHtmlPresentation: NativeRawHtmlPresentationController?,
        derivedPresentation: NativeDerivedPresentationController?,
        hostResources: NativeHostResourcePresentationController?,
        constructionCleanup: NativePresentationConstructionCleanupState,
        foldingLease: OwnedScreenReaderFoldingLease?,
    ): Boolean {
        val cleanup = runCatching { cleanupPartial(rawHtmlPresentation, derivedPresentation, hostResources) }.exceptionOrNull()
        val failure = if (cleanup == null) initialFailure else combineNativePresentationFailures(initialFailure, cleanup)
        if (failure is Error || failure.isNativePresentationControlFlow()) throw failure
        // A failed terminal cleanup may leave an exact old fold or source
        // lease even for an initially OFF editor. Do not claim a safe
        // ownerless fallback; the FileEditor constructor releases this editor.
        if (constructionCleanup.failed || cleanup != null || foldingLease?.sourceVisibilityRequired == true) {
            throw failure
        }
        LOG.warn(
            "MarkFlow native production presentation could not attach; exact source editor remains available",
            failure,
        )
        return false
    }

    private fun handleAsyncInitialAttachFailure(
        editor: Editor,
        controller: NativePresentationController,
        initialFailure: Throwable,
    ) {
        val cleanupFailure = runCatching {
            if (ownedControllers[editor] === controller) {
                check(releaseOwned(editor, editorBeingReleased = false)) {
                    "failed to release MarkFlow controller after async initial attach failure"
                }
            } else {
                controller.disposeAndRetireTree()
            }
        }.exceptionOrNull()
        val combined = cleanupFailure?.let { combineNativePresentationFailures(initialFailure, it) } ?: initialFailure
        if (combined is Error || combined.isNativePresentationControlFlow() || cleanupFailure != null) {
            throw combined
        }
        LOG.warn(
            "MarkFlow native production presentation async initial attach failed; exact source editor remains available",
            combined,
        )
    }

    /**
     * Attach presentation under the MarkFlow-owned FileEditor lifecycle.
     *
     * The owned registry is the only production attachment surface, so a bundled IntelliJ editor
     * can never acquire MarkFlow presentation merely by being eligible Markdown.
     */
    fun attachOwned(
        editor: Editor,
        planner: (ProjectionSnapshot) -> NativeProjectionPlan = NativeMarkdownProjectionPlanner::plan,
    ): Boolean {
        if (!ApplicationManager.getApplication().isDispatchThread) {
            ApplicationManager.getApplication().invokeLater { attachOwned(editor, planner) }
            return false
        }
        if (ownedControllers.containsKey(editor)) return false
        if (!attachController(editor, planner)) return false
        val controller = controller(editor) ?: return false
        ownedControllers[editor] = controller
        liveOwnedControllers.incrementAndGet()
        return true
    }

    fun releaseOwned(editor: Editor, editorBeingReleased: Boolean = false): Boolean {
        if (!ApplicationManager.getApplication().isDispatchThread) {
            check(!editorBeingReleased) { "terminal owned editor release must be synchronous on its owner EDT" }
            ApplicationManager.getApplication().invokeLater { releaseOwned(editor) }
            return false
        }
        val owned = ownedControllers[editor] ?: return false
        if (controller(editor) !== owned) return false
        if (!editorBeingReleased) {
            val prepared = try {
                owned.prepareLiveRelease()
            } catch (failure: IllegalStateException) {
                if (failure.isNativePresentationControlFlow()) throw failure
                LOG.warn("MarkFlow live editor presentation detach deferred after restoration failure", failure)
                return false
            }
            if (!prepared) return false
        } else {
            owned.prepareForOwnedEditorRelease()
        }
        editor.putUserData(controllerKey, null)
        ownedControllers.remove(editor)
        liveOwnedControllers.decrementAndGet()
        // Ownership has committed to terminal detachment; cancellation/fatal
        // cleanup cannot strand a disposed controller in the registry.
        try {
            owned.disposeAndRetireTree()
        } catch (failure: Exception) {
            if (failure.isNativePresentationControlFlow()) throw failure
            LOG.warn("MarkFlow native production presentation dispose failed", failure)
        }
        return true
    }

    /**
     * A failed MarkFlow listener may abort the platform's property dispatch.
     * Only already registered owned controllers are eligible; there is no
     * change to platform listener registration, foreign editors or global mode.
     */
    private fun recoverOwnedSiblingsAfterFailure(failed: NativePresentationController) {
        ApplicationManager.getApplication().assertIsDispatchThread()
        if (siblingRecoveryInProgress) return
        siblingRecoveryInProgress = true
        try {
            val siblings = ownedControllers.values.filter { it !== failed }
            val operations = siblings.map { sibling ->
                { sibling.recoverScreenReaderSourceAfterSiblingFailure() }
            }
            completeNativePresentationDisposal(*operations.toTypedArray())
        } finally {
            siblingRecoveryInProgress = false
        }
    }

    /** Refresh only live MarkFlow-owned presentation controllers. */
    fun refreshOwned() {
        val application = ApplicationManager.getApplication()
        if (!application.isDispatchThread) {
            application.invokeLater(::refreshOwned)
            return
        }
        ownedControllers.values.toList().forEach(::refreshController)
    }

    private fun refreshController(controller: NativePresentationController) {
        runCatching { controller.refreshNow() }
            .onFailure { failure ->
                if (failure is Error || failure.isNativePresentationControlFlow()) throw failure
                LOG.warn(
                    "MarkFlow native production presentation refresh failed; exact source remains authoritative",
                    failure,
                )
            }
    }

    private fun createRendererRuntimeOrNull(): DerivedRendererRuntime? = try {
        DerivedRendererRuntimeProvider.createOrNull()
    } catch (failure: ProcessCanceledException) {
        throw failure
    } catch (failure: Throwable) {
        LOG.warn(
            "MarkFlow optional derived renderer unavailable; native source editing continues without rich derived previews",
            failure,
        )
        null
    }

    private fun cleanupPartial(
        rawHtmlPresentation: NativeRawHtmlPresentationController?,
        derivedPresentation: NativeDerivedPresentationController?,
        hostResources: NativeHostResourcePresentationController?,
    ) {
        completeNativePresentationDisposal(
            { rawHtmlPresentation?.let(::retireNativePresentationTree) },
            { derivedPresentation?.let(::retireNativePresentationTree) },
            { hostResources?.let(::retireNativePresentationTree) },
        )
    }

    private val LOG = Logger.getInstance(NativeMarkFlowProductionLifecycle::class.java)
}

/** Base-plugin presentation invalidation sink; optional renderer ownership remains separate. */
class NativeMarkFlowPresentationSettingsSink : MarkFlowPresentationSettingsSink {
    override fun presentationSettingsChanged() {
        NativeMarkFlowProductionLifecycle.refreshOwned()
    }
}
