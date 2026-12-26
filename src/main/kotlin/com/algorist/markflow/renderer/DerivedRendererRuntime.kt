package com.algorist.markflow.renderer

import com.intellij.openapi.Disposable
import com.intellij.openapi.extensions.ExtensionPointName

/**
 * Base-safe host contract for the isolated derived-renderer runtime.
 *
 * This API contains no JCEF, browser-editor, Document, editor-session, or source-mutation types.
 * Implementations live behind optional dependency descriptors.
 */
interface DerivedRendererRuntime : Disposable {
    /** False only after a runtime terminally retires; owning editor may select a fresh realm. */
    val acceptsRequests: Boolean
        get() = true

    /** A terminal owner may decline replacement until its resource cleanup is complete. */
    val canReplaceAfterRetirement: Boolean
        get() = true

    fun render(request: DerivedRendererRuntimeRequest, callback: (DerivedRendererRuntimeResult) -> Unit)
    fun cancel(requestId: String)
}

/**
 * Retain a live owner; retire an unusable one before asking its existing provider for a replacement.
 * If disposal is in progress or cleanup is uncertain, retain the quarantined owner; this
 * selector cannot infer that repeating a partially completed JCEF disposal is safe or proof
 * that the native realm closed. Callers must check [DerivedRendererRuntime.acceptsRequests]
 * before dispatch.
 */
internal fun retainOrReplaceRendererRuntime(
    current: DerivedRendererRuntime?,
    provider: (() -> DerivedRendererRuntime?)?,
): DerivedRendererRuntime? {
    if (current?.acceptsRequests == true) return current
    if (current != null) {
        if (!current.canReplaceAfterRetirement) return current
        if (runCatching { current.dispose() }.isFailure || !current.canReplaceAfterRetirement) return current
    }
    return provider?.invoke()
}

data class DerivedRendererRuntimeRequest(
    val requestId: String,
    val kind: DerivedRendererKind,
    val source: String,
    val configJson: String,
    val identity: DerivedRendererIdentity,
)

enum class DerivedRendererKind(val wireName: String) {
    MERMAID("mermaid"),
    KATEX("katex"),
}

data class DerivedRendererIdentity(
    val sourceGeneration: String,
    val configGeneration: String,
)

/**
 * Optional inert artifact already converted into a bounded host-paintable representation.
 *
 * The selected #144 runtime emits PNG bytes as Base64 so native presentation never needs JCEF,
 * DOM, Mermaid, KaTeX, navigation, or filesystem authority. The original SVG/HTML artifact remains
 * available on [DerivedRendererRuntimeResult] for fidelity/evidence and non-native consumers.
 */
data class DerivedRendererPresentationArtifact(
    val mediaType: String,
    val contentBase64: String,
    val width: Int,
    val height: Int,
)

data class DerivedRendererRuntimeResult(
    val requestId: String,
    val status: String,
    val kind: String?,
    val identity: DerivedRendererIdentity,
    val mediaType: String? = null,
    val content: String? = null,
    val presentationArtifact: DerivedRendererPresentationArtifact? = null,
    val code: String? = null,
    val retryable: Boolean = false,
    val message: String? = null,
)

interface DerivedRendererRuntimeFactory {
    fun create(): DerivedRendererRuntime

    companion object {
        val EP_NAME: ExtensionPointName<DerivedRendererRuntimeFactory> =
            ExtensionPointName.create("com.algorist.markflow.derivedRendererRuntimeFactory")
    }
}

object DerivedRendererRuntimeProvider {
    fun createOrNull(): DerivedRendererRuntime? {
        val factory = DerivedRendererRuntimeFactory.EP_NAME.extensionList.singleOrNull() ?: return null
        return factory.create()
    }
}
