package com.algorist.markflow.settings.state

enum class MermaidSizeMode {
    FIT_TO_VIEWPORT,
    ACTUAL_SIZE_SCROLL,
    SHRINK_TO_FIT
}

enum class ThemeSource {
    IDE_SYNC,
    LIGHT,
    DARK
}

enum class MermaidErrorDisplay {
    INLINE_ERROR_BOX,
    SILENT_LOG_ONLY
}

enum class KatexDisplayDensity {
    COMPACT,
    COMFORTABLE
}

data class MarkFlowSettingsState(
    var mermaidSizeMode: String = MermaidSizeMode.FIT_TO_VIEWPORT.name,
    var mermaidZoomPercent: Int = 100,
    var themeSource: String = ThemeSource.IDE_SYNC.name,
    var fontFamily: String = DEFAULT_FONT_FAMILY,
    var baseFontSizePx: Int = DEFAULT_BASE_FONT_SIZE_PX,
    var mermaidErrorDisplay: String = MermaidErrorDisplay.INLINE_ERROR_BOX.name,
    var katexDisplayDensity: String = KatexDisplayDensity.COMFORTABLE.name
) {
    companion object {
        /**
         * Legacy persisted font-family field retained for `markflow.xml` and runtime payload
         * compatibility. Ordinary Markdown body text, code blocks, and tables follow the active
         * IntelliJ editor font (headings scale from the editor font size using the IDE UI label
         * font, and raw HTML previews use the Swing UI text-area font); this field is not
         * exposed in the settings UI or consumed by native or derived renderers.
         */
        const val DEFAULT_FONT_FAMILY = ""

        /** Default KaTeX math font size in px. */
        const val DEFAULT_BASE_FONT_SIZE_PX = 16
    }
}

data class MarkFlowRuntimeSettings(
    val mermaidSizeMode: String,
    val mermaidZoomPercent: Int,
    val themeSource: String,
    val mermaidErrorDisplay: String,
    val katexDisplayDensity: String,
    val mermaidSyntaxErrorMessage: String,
    val fontFamily: String,
    val baseFontSizePx: Int,
    val ideColorScheme: Map<String, String> = emptyMap(),
    val ideFontFamily: String? = null,
    val ideDark: Boolean = false,
    val settingsRevision: Int
)
