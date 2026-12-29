package com.algorist.markflow.settings

import com.intellij.application.options.EditorFontsConstants
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.components.PersistentStateComponent
import com.intellij.openapi.components.State
import com.intellij.openapi.components.Storage
import com.intellij.openapi.diagnostic.Logger
import com.intellij.util.xmlb.XmlSerializerUtil
import java.awt.GraphicsEnvironment
import java.util.concurrent.atomic.AtomicInteger
import com.algorist.markflow.MarkFlowDiagnostics
import com.algorist.markflow.MyBundle
import com.algorist.markflow.settings.state.KatexDisplayDensity
import com.algorist.markflow.settings.state.MarkFlowRuntimeSettings
import com.algorist.markflow.settings.state.MarkFlowSettingsState
import com.algorist.markflow.settings.state.MermaidErrorDisplay
import com.algorist.markflow.settings.state.MermaidSizeMode
import com.algorist.markflow.settings.state.ThemeSource

@State(name = "MarkFlowSettings", storages = [Storage("markflow.xml")])
class MarkFlowSettingsService : PersistentStateComponent<MarkFlowSettingsState> {

    private var state = MarkFlowSettingsState()

    override fun getState(): MarkFlowSettingsState = state

    override fun loadState(state: MarkFlowSettingsState) {
        XmlSerializerUtil.copyBean(state, this.state)
        normalize()
        settingsRevision.incrementAndGet()
        if (MarkFlowDiagnostics.enabled) {
            LOG.warn("MARKFLOW_SETTINGS loadState themeSource=${this.state.themeSource}")
        }
    }

    fun updateFromUi(newState: MarkFlowSettingsState) {
        val previousState = state.copy().also { normalize(it) }
        XmlSerializerUtil.copyBean(newState, state)
        normalize()
        val changed = previousState != state
        val nextRevision = if (changed) settingsRevision.incrementAndGet() else settingsRevision.get()
        if (MarkFlowDiagnostics.enabled) {
            LOG.warn(
                "MARKFLOW_SETTINGS updateFromUi changed=$changed, " +
                    "themeSource=${previousState.themeSource} -> ${state.themeSource}, revision=$nextRevision"
            )
        }
        if (changed) {
            MarkFlowPresentationSettingsNotifier.notifyChanged()
        }
    }

    fun runtimeSettings(): MarkFlowRuntimeSettings {
        normalize()
        val resolvedThemeSource = resolveThemeSourceForRuntime()
        val revision = settingsRevision.get()
        val snapshot = MarkFlowIdeThemeService.getInstance().getSnapshot()
        if (MarkFlowDiagnostics.enabled) {
            LOG.warn(
                "MARKFLOW_SETTINGS runtimeSettings themeSource=${state.themeSource}, " +
                    "resolvedThemeSource=$resolvedThemeSource, revision=$revision"
            )
        }
        return runtimeSettingsFromSnapshot(snapshot, resolvedThemeSource, revision)
    }

    /** Builds the host payload from a captured snapshot; kept separate for contract regression tests. */
    internal fun runtimeSettingsFromSnapshot(
        snapshot: MarkFlowIdeThemeService.Snapshot,
        resolvedThemeSource: String = resolveThemeSourceForRuntime(),
        revision: Int = settingsRevision.get()
    ): MarkFlowRuntimeSettings {
        normalize()
        return MarkFlowRuntimeSettings(
            mermaidSizeMode = state.mermaidSizeMode,
            mermaidZoomPercent = state.mermaidZoomPercent,
            themeSource = resolvedThemeSource,
            mermaidErrorDisplay = state.mermaidErrorDisplay,
            katexDisplayDensity = state.katexDisplayDensity,
            mermaidSyntaxErrorMessage = MyBundle.message("preview.mermaid.syntaxError"),
            fontFamily = resolveRuntimeFontFamily(state.fontFamily, snapshot.fonts["codeFont"].orEmpty()),
            baseFontSizePx = state.baseFontSizePx,
            ideColorScheme = snapshot.colors,
            ideFontFamily = snapshot.fonts["codeFont"],
            ideDark = snapshot.dark,
            settingsRevision = revision
        )
    }

    private fun resolveThemeSourceForRuntime(): String {
        return when (state.themeSource) {
            ThemeSource.IDE_SYNC.name -> {
                // IDE_SYNC = live IDE palette sync (Approach C): the IDE is the color source of
                // truth and the palette is always resolved on the backend side.
                if (MarkFlowDiagnostics.enabled) {
                    LOG.warn("MARKFLOW_SETTINGS resolveTheme IDE_SYNC(palette)")
                }
                ThemeSource.IDE_SYNC.name
            }

            ThemeSource.LIGHT.name, ThemeSource.DARK.name -> {
                if (MarkFlowDiagnostics.enabled) {
                    LOG.warn("MARKFLOW_SETTINGS resolveTheme explicit=${state.themeSource}")
                }
                state.themeSource
            }

            else -> ThemeSource.LIGHT.name
        }
    }

    private fun normalize(target: MarkFlowSettingsState = state) {
        normalizeState(target)
    }

    /**
     * Coerce every enum field to a known value and every numeric field to its valid range,
     * mutating [target] in place. Pure logic (no platform access) so it can be unit-tested
     * against a hand-built [MarkFlowSettingsState].
     */
    fun normalizeState(target: MarkFlowSettingsState): MarkFlowSettingsState {
        target.mermaidSizeMode = normalizeEnum(target.mermaidSizeMode, MermaidSizeMode.FIT_TO_VIEWPORT)
        target.themeSource = normalizeEnum(target.themeSource, ThemeSource.LIGHT)
        target.mermaidErrorDisplay = normalizeEnum(target.mermaidErrorDisplay, MermaidErrorDisplay.INLINE_ERROR_BOX)
        target.katexDisplayDensity = normalizeEnum(target.katexDisplayDensity, KatexDisplayDensity.COMFORTABLE)
        target.mermaidZoomPercent = target.mermaidZoomPercent.coerceIn(50, 200)
        target.baseFontSizePx = target.baseFontSizePx.coerceIn(BASE_FONT_SIZE_MIN, BASE_FONT_SIZE_MAX)
        target.fontFamily = normalizeFontFamily(target.fontFamily)
        return target
    }

    /**
     * Normalize the legacy persisted font-family preference retained for `markflow.xml`
     * compatibility. Trim whitespace only; the active settings UI does not expose a body-font
     * override because Markdown body text, code blocks, and tables follow IntelliJ Editor Font
     * settings (headings scale from the editor font size using the IDE UI label font, and raw
     * HTML previews use the Swing UI text-area font).
     */
    private fun normalizeFontFamily(raw: String): String {
        return raw.trim()
    }

    /**
     * Keep legacy runtime payloads safe if a persisted family from another machine is not
     * installed, falling back to an empty string so consumers never receive an unavailable font.
     */
    private fun resolveRuntimeFontFamily(persisted: String, ideFontFamily: String): String {
        if (persisted.isBlank()) return ""
        return FontFamilyOptions.resolvePersistedValue(
            GraphicsEnvironment.getLocalGraphicsEnvironment().availableFontFamilyNames.toList(),
            ideFontFamily,
            persisted
        )
    }

    private inline fun <reified T : Enum<T>> normalizeEnum(raw: String, fallback: T): String {
        return enumValues<T>().firstOrNull { it.name == raw }?.name ?: fallback.name
    }

    companion object {
        private val LOG = Logger.getInstance(MarkFlowSettingsService::class.java)
        private val settingsRevision = AtomicInteger(1)

        val BASE_FONT_SIZE_MIN: Int
            get() = EditorFontsConstants.getMinEditorFontSize()

        val BASE_FONT_SIZE_MAX: Int
            get() = EditorFontsConstants.getMaxEditorFontSize()
        const val DEFAULT_BASE_FONT_SIZE_PX = MarkFlowSettingsState.DEFAULT_BASE_FONT_SIZE_PX

        fun getInstance(): MarkFlowSettingsService {
            return ApplicationManager.getApplication().getService(MarkFlowSettingsService::class.java)
        }

        /**
         * Bumps the presentation-settings revision so stale derived work is rejected.
         * Used by the IDE theme service when the live IDE palette changes (IDE_SYNC).
         */
        fun bumpRuntimeSettingsRevision(): Int {
            return settingsRevision.incrementAndGet()
        }
    }
}
