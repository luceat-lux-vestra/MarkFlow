package com.algorist.markflow.editor.native

import com.algorist.markflow.renderer.DerivedRendererPresentationArtifact

/**
 * One owner-local, one-shot diagnostic witness at the real artifact-decode boundary.
 * State is EDT-owned by the actual presentation owner/probe. Normal decoding never
 * waits. An unconsumed diagnostic task is discarded when its owner is disposed.
 */
internal class NativeArtifactDecodeHold(private val submit: ((() -> Unit) -> Unit)) {
    internal data class Witness(val kind: String, val width: Int, val height: Int)
    var witness: Witness? = null
        private set
    private var task: (() -> Unit)? = null
    private var closed = false
    var released: Boolean = false
        private set
    var staleRejected: Boolean = false
        private set

    fun capture(kind: String, artifact: DerivedRendererPresentationArtifact, decode: () -> Unit): Boolean {
        if (closed || witness != null) return false
        witness = Witness(kind, artifact.width, artifact.height)
        task = decode
        return true
    }

    fun release() {
        check(!closed) { "artifact decode hold already closed" }
        val captured = checkNotNull(task) { "no real renderer artifact captured" }
        // Transfer exactly once to the ordinary production executor. If submission
        // fails, the probe fails rather than replaying or fabricating a result.
        task = null
        closed = true
        released = true
        submit(captured)
    }

    /** Called only by this captured task's actual EDT stale-generation rejection. */
    fun acknowledgeStaleRejection() {
        check(released && !staleRejected) { "unreleased or duplicate decode rejection witness" }
        staleRejected = true
    }

    fun close() {
        task = null
        closed = true
    }
}
