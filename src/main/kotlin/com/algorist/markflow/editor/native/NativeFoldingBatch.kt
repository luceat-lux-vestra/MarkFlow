package com.algorist.markflow.editor.native

import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.FoldRegion
import com.intellij.openapi.editor.Inlay

private data class PostFoldingStep(
    val action: () -> Unit,
    val onAbort: () -> Unit,
    var completed: Boolean = false,
)

/**
 * Per-controller EDT-only coordinator that runs folding and inlay mutations in strictly disjoint
 * platform batches (#739 P0-2).
 *
 * Owned directly by each presentation controller (zero process-global mutable state):
 * - Nested `runBatchFoldingOperationDoNotCollapseCaret` defers `FoldRegionsCache.rebuild()` until
 *   the outermost folding batch exits, eliminating O(F^2) rebuilds.
 * - Mutating inlays while `foldingModel.isInBatchFoldingOperation()` is true triggers
 *   `VisualLineFragmentsIterator` assertions against an un-rebuilt fold cache.
 * - Entering `runBatchFoldingOperation` while `inlayModel.isInBatchMode()` is true logs an error.
 *
 * Phase 1 executes fold mutations in one folding batch. Phase 2 flushes queued inlay disposals
 * and inlay additions in one `inlayModel.execute(true)`. Phase 3 executes queued rollbacks or
 * reentrant folding actions in one trailing folding batch.
 */
internal class NativePresentationBatch(
    private val editor: Editor,
    private val onBatchEnd: ((Set<Any>) -> Unit)? = null,
) {
    private var active = false
    private var inInlayFlush = false
    internal val isActive: Boolean
        get() = active
    private val batchOwners = LinkedHashSet<Any>()
    private val inlaysToDispose = mutableListOf<Inlay<*>>()
    private val postFoldingSteps = mutableListOf<PostFoldingStep>()
    private val postInlayFoldingActions = mutableListOf<() -> Unit>()
    private val failedInlayDisposals = LinkedHashSet<Inlay<*>>()

    fun run(owner: Any? = null, block: () -> Unit) {
        if (editor.isDisposed) {
            batchOwners.clear()
            failedInlayDisposals.clear()
            block()
            return
        }
        if (owner != null) {
            batchOwners += owner
        }
        if (inInlayFlush) {
            postInlayFoldingActions += block
            return
        }
        if (active) {
            block()
            return
        }
        active = true
        var bodyCompleted = false
        var completedOwners: Set<Any> = emptySet()
        try {
            completeNativePresentationDisposal(
                {
                    editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
                        block()
                    }
                    bodyCompleted = true
                },
                {
                    drainQueues(aborted = !bodyCompleted)
                },
            )
        } finally {
            completedOwners = if (batchOwners.isEmpty()) emptySet() else batchOwners.toSet()
            batchOwners.clear()
            active = false
            inInlayFlush = false
            inlaysToDispose.clear()
            postFoldingSteps.clear()
            postInlayFoldingActions.clear()
            if (editor.isDisposed) failedInlayDisposals.clear()
            if (bodyCompleted && !editor.isDisposed) {
                onBatchEnd?.invoke(completedOwners)
            }
        }
    }

    fun disposeInlay(inlay: Inlay<*>) {
        if (!inlay.isValid) {
            failedInlayDisposals.remove(inlay)
            return
        }
        if (active && !inInlayFlush) {
            inlaysToDispose += inlay
        } else {
            disposeInlayRecordingOutcome(inlay)
        }
    }

    fun afterFolding(
        onAbort: () -> Unit = {},
        action: () -> Unit,
    ) {
        if (active && !inInlayFlush) {
            postFoldingSteps += PostFoldingStep(action, onAbort)
        } else {
            var completed = false
            completeNativePresentationDisposal(
                {
                    action()
                    completed = true
                },
                {
                    if (!completed) onAbort()
                },
            )
        }
    }

    fun runAfterInlayFolding(action: () -> Unit) {
        if (editor.isDisposed) return
        if (active && inInlayFlush) {
            postInlayFoldingActions += action
        } else {
            editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
                action()
            }
        }
    }

    fun removeFolds(folds: List<FoldRegion>) {
        if (editor.isDisposed || folds.none(FoldRegion::isValid)) return
        runAfterInlayFolding {
            completeNativePresentationCleanup(folds.asReversed()) { fold ->
                if (fold.isValid) editor.foldingModel.removeFoldRegion(fold)
            }
        }
    }

    private fun hasPendingWork(): Boolean =
        inlaysToDispose.isNotEmpty() || postFoldingSteps.isNotEmpty() || postInlayFoldingActions.isNotEmpty()

    private fun drainQueues(aborted: Boolean) {
        var currentAborted = aborted
        var passes = 0
        var loopCompleted = false
        requeueFailedInlayDisposals()
        completeNativePresentationDisposal(
            {
                while (
                    !editor.isDisposed &&
                    passes < MAX_DRAIN_PASSES &&
                    hasPendingWork()
                ) {
                    val passAborted = currentAborted
                    currentAborted = false
                    passes += 1
                    completeNativePresentationDisposal(
                        { flushInlaysAndRollbacks(passAborted) },
                        { flushPostInlayFolds() },
                    )
                }
                loopCompleted = true
            },
            {
                if (!editor.isDisposed && hasPendingWork()) {
                    completeNativePresentationDisposal(
                        { flushInlaysAndRollbacks(aborted = true) },
                        { flushPostInlayFolds() },
                        { disposeQueuedInlaysOnly() },
                        {
                            if (loopCompleted) {
                                error("NativePresentationBatch exceeded max drain passes ($MAX_DRAIN_PASSES)")
                            }
                        },
                    )
                }
            },
        )
    }

    private fun disposeQueuedInlaysOnly() {
        if (editor.isDisposed || inlaysToDispose.isEmpty()) return
        val pending = inlaysToDispose.toList()
        val disposedMask = BooleanArray(pending.size)
        inlaysToDispose.clear()
        completeNativePresentationDisposal(
            { executeInlayFlush(pending, disposedMask, emptyList()) },
            { disposeRemainingInlays(pending, disposedMask) },
        )
    }

    private fun flushInlaysAndRollbacks(aborted: Boolean) {
        val pendingDisposals = inlaysToDispose.toList()
        val disposedMask = BooleanArray(pendingDisposals.size)
        val steps = postFoldingSteps.toList()
        inlaysToDispose.clear()
        postFoldingSteps.clear()

        if (aborted) {
            steps.forEach { postInlayFoldingActions += it.onAbort }
            if (pendingDisposals.isEmpty()) return
        }

        val activeSteps = if (aborted) emptyList() else steps
        completeNativePresentationDisposal(
            { executeInlayFlush(pendingDisposals, disposedMask, activeSteps) },
            { disposeRemainingInlays(pendingDisposals, disposedMask) },
            { queueUncompletedRollbacks(activeSteps) },
        )
    }

    private fun executeInlayFlush(
        pendingDisposals: List<Inlay<*>>,
        disposedMask: BooleanArray,
        activeSteps: List<PostFoldingStep>,
    ) {
        if (pendingDisposals.isEmpty() && activeSteps.isEmpty()) return
        inInlayFlush = true
        try {
            editor.inlayModel.execute(true) {
                completeNativePresentationDisposal(
                    {
                        completeNativePresentationCleanup(pendingDisposals.indices) { idx ->
                            val inlay = pendingDisposals[idx]
                            disposeInlayRecordingOutcome(inlay)
                            disposedMask[idx] = true
                        }
                    },
                    {
                        completeNativePresentationCleanup(activeSteps) { step ->
                            step.action()
                            step.completed = true
                        }
                    },
                )
            }
        } finally {
            inInlayFlush = false
        }
    }

    private fun disposeRemainingInlays(
        pendingDisposals: List<Inlay<*>>,
        disposedMask: BooleanArray,
    ) {
        if (editor.isDisposed) {
            failedInlayDisposals.clear()
            return
        }
        completeNativePresentationCleanup(pendingDisposals.indices) { idx ->
            if (!disposedMask[idx]) {
                disposeInlayRecordingOutcome(pendingDisposals[idx])
            }
        }
    }

    private fun disposeInlayRecordingOutcome(inlay: Inlay<*>) {
        if (!inlay.isValid) {
            failedInlayDisposals.remove(inlay)
            return
        }
        try {
            inlay.dispose()
        } finally {
            recordInlayDisposalOutcome(inlay)
        }
    }

    private fun requeueFailedInlayDisposals() {
        if (editor.isDisposed) {
            failedInlayDisposals.clear()
            return
        }
        if (failedInlayDisposals.isEmpty()) return
        val alreadyQueued = if (inlaysToDispose.isEmpty()) emptySet() else inlaysToDispose.toHashSet()
        val iterator = failedInlayDisposals.iterator()
        while (iterator.hasNext()) {
            val inlay = iterator.next()
            iterator.remove()
            if (inlay.isValid && inlay !in alreadyQueued) {
                inlaysToDispose += inlay
            }
        }
    }

    private fun recordInlayDisposalOutcome(inlay: Inlay<*>) {
        if (editor.isDisposed || !inlay.isValid) {
            failedInlayDisposals.remove(inlay)
        } else {
            failedInlayDisposals += inlay
        }
    }

    private fun queueUncompletedRollbacks(activeSteps: List<PostFoldingStep>) {
        activeSteps.forEach { step ->
            if (!step.completed) postInlayFoldingActions += step.onAbort
        }
    }

    private fun flushPostInlayFolds() {
        if (editor.isDisposed || postInlayFoldingActions.isEmpty()) return
        val actions = postInlayFoldingActions.toList()
        postInlayFoldingActions.clear()
        editor.foldingModel.runBatchFoldingOperationDoNotCollapseCaret {
            completeNativePresentationCleanup(actions) { it() }
        }
    }

    companion object {
        private const val MAX_DRAIN_PASSES = 4
    }
}

internal fun Editor.foldRegionsOverlapping(startOffset: Int, endOffset: Int): List<FoldRegion> {
    val model = foldingModel
    return if (model is com.intellij.openapi.editor.ex.FoldingModelEx) {
        model.getRegionsOverlappingWith(startOffset, endOffset)
    } else {
        model.allFoldRegions.asList()
    }
}
