package com.algorist.markflow.editor.native

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.ex.FoldingModelEx

/**
 * Lease the folding visibility mode of one owned editor, never its regions.
 * Restore only when doing so cannot conceal an active caret/selection in a foreign
 * collapsed region. Otherwise the owned editor keeps the source-safe lease until
 * ordinary settled activity can retry, or it is actually being destroyed.
 */
internal class OwnedScreenReaderFoldingLease(
    private val readEnabled: () -> Boolean,
    private val writeEnabled: (Boolean) -> Unit,
    private val refreshGeometry: () -> Unit,
    private val assertOwnerThread: () -> Unit = {},
    private val captureRestoreConflict: () -> (() -> Boolean) = { { false } },
) {
    private var previousEnabled: Boolean? = null
    private var restoreConflict: (() -> Boolean)? = null
    private var editorBeingReleased = false
    @Volatile
    var sourceVisibilityRequired: Boolean = false
        private set
    var restorationDeferred: Boolean = false
        private set
    private var geometryDirty = false
    private var draining = false
    private var requestedMode: Boolean? = null
    private var closing = false
    private var closed = false

    val reconciliationInProgress: Boolean
        get() = draining

    /** A failed geometry invalidation remains owed until a maintained refresh succeeds. */
    val geometryVerified: Boolean
        get() = !geometryDirty

    fun reconcile(screenReaderActive: Boolean) {
        assertOwnerThread()
        if (closing || closed) return
        requestedMode = screenReaderActive
        drain()
    }

    /** Restore successfully before allowing a detached but still-live editor. */
    fun prepareLiveRelease(): Boolean {
        assertOwnerThread()
        if (closed) return true
        if (draining || hasRestoreConflict()) return false
        try {
            close()
        } catch (failure: Throwable) {
            // A failed live-detach preflight leaves the existing controller/lease
            // owned and able to retry on later ordinary activity.
            closing = false
            requestedMode = null
            throw failure
        }
        return closed
    }

    fun close(editorIsBeingReleased: Boolean = false) {
        assertOwnerThread()
        if (closed) return
        check(editorIsBeingReleased || !hasRestoreConflict()) {
            "cannot retire a source-safe folding lease while an active caret/selection conflicts"
        }
        editorBeingReleased = editorBeingReleased || editorIsBeingReleased
        closing = true
        requestedMode = false
        drain()
    }

    private fun drain() {
        // A synchronous layout listener may request the same mode. Complete the current
        // operation first; never nest model writes/rebuilds or enter a folding batch.
        if (draining) return
        draining = true
        try {
            repeat(4) {
                val mode = if (closing) false else requestedMode ?: return
                requestedMode = null
                if (mode) acquire() else restore()
                if (closing && !mode) {
                    closed = true
                    return
                }
                if (requestedMode == null && !closing) return
            }
            // Pathological synchronous mode churn must not discard a final ON
            // request or force foreign concealment back on. One bounded raw-mode
            // recovery leaves ordinary settled activity able to retry the real mode.
            acquire()
            if (closing) {
                restore()
                closed = true
                return
            }
            restorationDeferred = true
            error("owned screen reader folding mode did not settle")
        } finally {
            draining = false
        }
    }

    private fun acquire() {
        if (previousEnabled == null) previousEnabled = readEnabled()
        sourceVisibilityRequired = true
        restorationDeferred = false
        // The platform returns no fold regions while disabled. Snapshot references
        // while enabled; public add/create APIs reject new normal/custom folds while
        // disabled, and live region references track later offsets/state/invalidation.
        try {
            if (readEnabled()) restoreConflict = captureRestoreConflict()
            applyEnabled(false, recoverDisabledRefresh = true)
        } catch (failure: Throwable) {
            val restoration = runCatching { restore() }.exceptionOrNull()
            // A successful rollback restores the prior flag, but does not satisfy
            // the requested ON mode. Retry only on later settled editor activity.
            restorationDeferred = true
            throw if (restoration == null) failure else combineNativePresentationFailures(failure, restoration)
        }
    }

    private fun hasRestoreConflict(): Boolean =
        previousEnabled == true && (restoreConflict?.invoke() ?: false)

    private fun restore() {
        val prior = previousEnabled ?: run {
            // OFF after an acquisition rollback has no lease to restore.
            // Do not retain an obsolete ON retry across the mode change.
            restorationDeferred = false
            return
        }
        if (hasRestoreConflict()) {
            // Turning the flag on would make the platform map a live caret into a
            // collapsed region without its normal caret-collapse transition. Do not
            // move carets, alter foreign folds or evaluate the broken enabled view.
            applyEnabled(false)
            restorationDeferred = true
            if (closing) {
                check(editorBeingReleased) { "cannot restore conflicting folding policy on a live editor" }
                // The owned FileEditor now releases this exact editor in its finally
                // block. Keep safe source until destruction, not an invalid enabled view.
                previousEnabled = null
                restoreConflict = null
                restorationDeferred = false
            }
            return
        }
        // Reinit may synchronously notify caret listeners. The raw lease remains
        // active until success, but no redundant deferred retry is scheduled.
        restorationDeferred = false
        try {
            applyEnabled(prior)
        } catch (failure: Throwable) {
            // Never leave the rich path enabled after a failed restoration refresh.
            restorationDeferred = true
            if (prior) {
                val recovery = runCatching { applyEnabled(false) }.exceptionOrNull()
                if (recovery != null) throw combineNativePresentationFailures(failure, recovery)
            }
            throw failure
        }
        previousEnabled = null
        restoreConflict = null
        restorationDeferred = false
        sourceVisibilityRequired = false
    }

    private fun applyEnabled(enabled: Boolean, recoverDisabledRefresh: Boolean = false) {
        if (readEnabled() != enabled) {
            geometryDirty = true
            writeEnabled(enabled)
        }
        // A failed invalidate remains owed even if the flag was already written.
        if (geometryDirty) {
            try {
                refreshGeometry()
            } catch (failure: Throwable) {
                // Only a recoverable failure in actual disabled ON geometry may
                // receive one repair attempt. Never retry mode writes, foreign
                // capture, restoration, terminal close or critical flow.
                if (!recoverDisabledRefresh || enabled || closing || requestedMode == false ||
                    !failure.isRecoverableNativeAccessibilityLayoutFailure()
                ) throw failure
                val retry = runCatching {
                    if (readEnabled()) throw failure
                    refreshGeometry()
                    if (readEnabled()) throw failure
                }.exceptionOrNull()
                if (retry != null) throw combineNativePresentationFailures(failure, retry)
                // The maintained operation completed in the actual raw mode.
                LOG.warn("MarkFlow accessibility ON geometry recovered with one bounded refresh", failure)
            }
            geometryDirty = false
        }
    }

    companion object {
        private val LOG = Logger.getInstance(OwnedScreenReaderFoldingLease::class.java)

        /** Only the production owned-editor attachment calls this adapter. */
        fun forOwnedEditor(editor: Editor): OwnedScreenReaderFoldingLease? {
            val nativeEditor = editor as? EditorEx ?: return null
            val model = nativeEditor.foldingModel as? FoldingModelEx ?: return null
            return OwnedScreenReaderFoldingLease(
                readEnabled = { model.isFoldingEnabled },
                writeEnabled = model::setFoldingEnabled,
                refreshGeometry = {
                    model.rebuild()
                    // A flag/rebuild alone leaves cached caret geometry stale. Refresh
                    // this owned editor through its maintained API without moving carets
                    // or editing folds. Previously hidden long lines may still need
                    // ordinary caret navigation before the platform recomputes soft wraps.
                    nativeEditor.reinitSettings()
                    nativeEditor.repaint(0, nativeEditor.document.textLength)
                    nativeEditor.contentComponent.revalidate()
                    nativeEditor.component.revalidate()
                },
                assertOwnerThread = { ApplicationManager.getApplication().assertIsDispatchThread() },
                captureRestoreConflict = {
                    check(model.isFoldingEnabled) { "capture folding regions before suspending the model" }
                    val regions = model.allFoldRegions.toList()
                    val conflict: () -> Boolean = {
                        val carets = nativeEditor.caretModel.allCarets
                        regions.any { region ->
                            // The original region object must still belong to this model.
                            // Public exact lookup is available while folding is disabled;
                            // allFoldRegions is deliberately empty. Never alter the region.
                            region.isValid && !region.isExpanded && region.startOffset < region.endOffset &&
                                model.getFoldRegion(region.startOffset, region.endOffset) === region &&
                                carets.any { caret ->
                                    blocksSafeFoldingRestoration(
                                        region.startOffset, region.endOffset, caret.offset,
                                        caret.selectionStart, caret.selectionEnd,
                                    )
                                }
                        }
                    }
                    conflict
                },
            )
        }
    }
}


/** A fold-boundary caret is legal; interior carets or selected source must remain visible. */
internal fun blocksSafeFoldingRestoration(
    foldStart: Int,
    foldEnd: Int,
    caretOffset: Int,
    selectionStart: Int,
    selectionEnd: Int,
): Boolean =
    foldStart < foldEnd &&
        (caretOffset > foldStart && caretOffset < foldEnd ||
            selectionStart < selectionEnd && selectionStart < foldEnd && selectionEnd > foldStart)
