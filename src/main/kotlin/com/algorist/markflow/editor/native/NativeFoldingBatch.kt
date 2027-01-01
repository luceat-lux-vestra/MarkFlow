package com.algorist.markflow.editor.native

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.Inlay
import com.intellij.openapi.editor.ex.FoldingModelEx
import java.util.IdentityHashMap

private data class PostFoldingStep(
    val action: () -> Unit,
    val onAbort: () -> Unit,
)

private class ActivePresentationBatch(private val editor: Editor) {
    var depth: Int = 0
    var inInlayFlush: Boolean = false
    val inlaysToDispose = mutableListOf<Inlay<*>>()
    val postFoldingSteps = mutableListOf<PostFoldingStep>()
    val postInlayFoldingActions = mutableListOf<() -> Unit>()

    fun flush(aborted: Boolean) {
        if (editor.isDisposed) {
            inlaysToDispose.clear()
            postFoldingSteps.clear()
            postInlayFoldingActions.clear()
            return
        }
        var failure: Throwable? = null
        if (aborted) {
            failure = collectFailure(failure) {
                completeNativePresentationCleanup(postFoldingSteps) { it.onAbort() }
            }
        }
        if (inlaysToDispose.isNotEmpty() || (!aborted && postFoldingSteps.isNotEmpty())) {
            failure = collectFailure(failure) { flushInlays(aborted) }
        }
        if (postInlayFoldingActions.isNotEmpty() && !editor.isDisposed) {
            failure = collectFailure(failure) { flushPostInlayFolds() }
        }
        inlaysToDispose.clear()
        postFoldingSteps.clear()
        postInlayFoldingActions.clear()
        failure?.let { throw it }
    }

    private fun flushInlays(aborted: Boolean) {
        val disposals = inlaysToDispose.toList()
        val steps = if (aborted) emptyList() else postFoldingSteps.toList()
        inlaysToDispose.clear()
        postFoldingSteps.clear()
        inInlayFlush = true
        try {
            editor.inlayModel.execute(true) {
                completeNativePresentationDisposal(
                    {
                        completeNativePresentationCleanup(disposals) { inlay ->
                            if (inlay.isValid) inlay.dispose()
                        }
                    },
                    {
                        if (steps.isNotEmpty()) {
                            completeNativePresentationCleanup(steps) { it.action() }
                        }
                    },
                )
            }
        } finally {
            inInlayFlush = false
        }
    }

    private fun flushPostInlayFolds() {
        val actions = postInlayFoldingActions.toList()
        postInlayFoldingActions.clear()
        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            completeNativePresentationCleanup(actions) { it() }
        }
    }

    private fun collectFailure(existing: Throwable?, block: () -> Unit): Throwable? =
        try {
            block()
            existing
        } catch (next: Throwable) {
            existing?.let { combineNativePresentationFailures(it, next) } ?: next
        }
}

// EDT-only map of active per-controller presentation batches. Always removed in finally.
private val activePresentationBatches = IdentityHashMap<Editor, ActivePresentationBatch>()

/**
 * Runs one controller's folding and inlay mutations in strictly disjoint platform batches (#739 P0-2).
 *
 * On pinned IDEA 2026.3 (IU-263.7307.200):
 * - Nested `runBatchFoldingOperationDoNotCollapseCaret` defers `FoldRegionsCache.rebuild()` until
 *   the outermost folding batch exits, eliminating O(F^2) rebuilds.
 * - Mutating inlays while `foldingModel.isInBatchFoldingOperation()` is true triggers
 *   `VisualLineFragmentsIterator` assertions against an un-rebuilt fold cache.
 * - Entering `runBatchFoldingOperation` while `inlayModel.isInBatchMode()` is true logs an error.
 *
 * Therefore, this helper runs all fold mutations inside ONE folding batch, queues inlay disposals
 * and inlay creations, flushes them inside ONE `inlayModel.execute(true)` AFTER the folding batch
 * exits, and executes any resulting fold rollbacks inside ONE trailing folding batch.
 */
internal fun Editor.withBatchedPresentation(block: () -> Unit) {
    if (isDisposed) {
        block()
        return
    }
    val existing = activePresentationBatches[this]
    if (existing != null) {
        existing.depth += 1
        try {
            block()
        } finally {
            existing.depth -= 1
        }
        return
    }
    val batch = ActivePresentationBatch(this)
    batch.depth = 1
    activePresentationBatches[this] = batch
    var bodyFailure: Throwable? = null
    try {
        try {
            foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
                block()
            }
        } catch (failure: Throwable) {
            bodyFailure = failure
        }
    } finally {
        var flushFailure: Throwable? = null
        try {
            batch.flush(aborted = bodyFailure != null)
        } catch (failure: Throwable) {
            flushFailure = failure
        } finally {
            activePresentationBatches.remove(this)
        }
        if (bodyFailure != null) {
            throw if (flushFailure == null) bodyFailure else combineNativePresentationFailures(bodyFailure, flushFailure)
        }
        if (flushFailure != null) {
            throw flushFailure
        }
    }
}

internal fun Editor.disposeInlayInPresentationBatch(inlay: Inlay<*>) {
    if (!inlay.isValid) return
    val batch = activePresentationBatches[this]
    if (batch != null && !batch.inInlayFlush) {
        batch.inlaysToDispose += inlay
    } else {
        inlay.dispose()
    }
}

internal fun Editor.afterFoldingBatch(
    onAbort: () -> Unit = {},
    action: () -> Unit,
) {
    val batch = activePresentationBatches[this]
    if (batch != null && !batch.inInlayFlush) {
        batch.postFoldingSteps += PostFoldingStep(action, onAbort)
    } else {
        action()
    }
}

internal fun Editor.runAfterInlayBatchFolding(action: () -> Unit) {
    if (isDisposed) return
    val batch = activePresentationBatches[this]
    if (batch != null && batch.inInlayFlush) {
        batch.postInlayFoldingActions += action
    } else {
        foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            action()
        }
    }
}

internal fun Editor.foldRegionsOverlapping(startOffset: Int, endOffset: Int): List<FoldRegion> {
    val model = foldingModel
    return if (model is FoldingModelEx) {
        model.getRegionsOverlappingWith(startOffset, endOffset)
    } else {
        model.allFoldRegions.asList()
    }
}
