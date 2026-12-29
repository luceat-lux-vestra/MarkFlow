package com.algorist.markflow.settings

import com.algorist.markflow.MyBundle
import com.algorist.markflow.settings.state.ThemeSource
import com.intellij.testFramework.fixtures.BasePlatformTestCase
import java.awt.Container
import java.awt.GraphicsEnvironment
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JSpinner

class MarkFlowSettingsConfigurableTest : BasePlatformTestCase() {

    fun testDirectFontSizeInputMarksConfigurableModified() {
        val configurable = MarkFlowSettingsConfigurable()
        try {
            configurable.createComponent()
            val spinnerField = MarkFlowSettingsConfigurable::class.java
                .getDeclaredField("baseFontSizeSpinner")
                .apply { isAccessible = true }
            val spinner = spinnerField.get(configurable) as JSpinner
            val editor = spinner.editor as JSpinner.DefaultEditor
            val current = (spinner.value as Number).toInt()
            val min = MarkFlowSettingsService.BASE_FONT_SIZE_MIN
            val max = MarkFlowSettingsService.BASE_FONT_SIZE_MAX
            val entered = if (current < max) current + 1 else current - 1

            assertTrue("platform font-size range must be non-empty", min < max)
            assertTrue("test input must stay in the platform range", entered in min..max)
            editor.textField.text = entered.toString()

            assertTrue("direct spinner input should enable Apply", configurable.isModified())

            editor.textField.text = (min - 1).toString()
            assertTrue("below-minimum input should be recognized as modified", configurable.isModified())
            assertEquals(min, (spinner.value as Number).toInt())

            editor.textField.text = (max + 1).toString()
            assertTrue("above-maximum input should be recognized as modified", configurable.isModified())
            assertEquals(max, (spinner.value as Number).toInt())
        } finally {
            configurable.disposeUIResources()
        }
    }

    fun testApplyPreservesTypographyWhenOnlyAnotherOptionChanges() {
        val service = MarkFlowSettingsService.getInstance()
        val original = service.state.copy()
        val configurable = MarkFlowSettingsConfigurable()
        try {
            val ideFontFamily = MarkFlowIdeThemeService.getInstance().getSnapshot().fonts["codeFont"].orEmpty()
            val customFontFamily = GraphicsEnvironment.getLocalGraphicsEnvironment()
                .availableFontFamilyNames
                .firstOrNull { it.isNotBlank() && !it.equals(ideFontFamily, ignoreCase = true) }
            assertNotNull("test requires an installed font distinct from the IDE default", customFontFamily)

            val fontSize = (MarkFlowSettingsService.BASE_FONT_SIZE_MIN + 1)
                .coerceAtMost(MarkFlowSettingsService.BASE_FONT_SIZE_MAX)
            service.loadState(
                original.copy(
                    fontFamily = customFontFamily!!,
                    baseFontSizePx = fontSize,
                    themeSource = "IDE_SYNC"
                )
            )
            configurable.createComponent()

            val themeComboField = MarkFlowSettingsConfigurable::class.java
                .getDeclaredField("themeSourceCombo")
                .apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val themeCombo = themeComboField.get(configurable) as JComboBox<Any>
            themeCombo.selectedItem = ThemeSource.DARK

            configurable.apply()

            assertEquals(customFontFamily, service.state.fontFamily)
            assertEquals(fontSize, service.state.baseFontSizePx)
            assertEquals("DARK", service.state.themeSource)
        } finally {
            configurable.disposeUIResources()
            service.loadState(original)
        }
    }

    fun testUiExposesOnlyActiveScopedControlsAndAccurateDescriptions() {
        val service = MarkFlowSettingsService.getInstance()
        val original = service.state.copy()
        val configurable = MarkFlowSettingsConfigurable()
        try {
            val ideFontFamily = MarkFlowIdeThemeService.getInstance().getSnapshot().fonts["codeFont"].orEmpty()
            val legacyFontFamily = GraphicsEnvironment.getLocalGraphicsEnvironment()
                .availableFontFamilyNames
                .firstOrNull { it.isNotBlank() && !it.equals(ideFontFamily, ignoreCase = true) }
            assertNotNull("test requires an installed font distinct from the IDE default", legacyFontFamily)

            service.loadState(
                original.copy(
                    fontFamily = legacyFontFamily!!,
                    themeSource = "IDE_SYNC",
                    baseFontSizePx = 16
                )
            )
            val root = configurable.createComponent() as Container

            val fieldNames = MarkFlowSettingsConfigurable::class.java.declaredFields.map { it.name }.toSet()
            assertFalse("unconsumed fontFamilyCombo control must not be exposed", "fontFamilyCombo" in fieldNames)

            val labels = collectLabels(root)
            val labelTexts = labels.mapNotNull { it.text }
            assertTrue(labelTexts.contains(MyBundle.message("settings.markflow.section.editor")))
            val noteText = MyBundle.message("settings.markflow.editor.note")
            assertTrue(labelTexts.any { it.contains("<html>") && it.contains("width:") && it.contains(noteText) })
            assertTrue(labelTexts.contains(MyBundle.message("settings.markflow.section.mermaid")))
            assertTrue(labelTexts.contains(MyBundle.message("settings.markflow.section.katex")))
            assertFalse("removed unconsumed Font family label must not appear", labelTexts.contains("Font family"))

            val themeComboField = MarkFlowSettingsConfigurable::class.java
                .getDeclaredField("themeSourceCombo")
                .apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val themeCombo = themeComboField.get(configurable) as JComboBox<Any>
            val themeLabel = labels.single { it.text == MyBundle.message("settings.markflow.themeSource") }
            assertSame(themeCombo, themeLabel.labelFor)
            assertEquals(MyBundle.message("settings.markflow.themeSource.tooltip"), themeLabel.toolTipText)
            assertEquals(themeLabel.toolTipText, themeCombo.accessibleContext.accessibleDescription)
            assertTrue(themeLabel.toolTipText.contains("Mermaid diagrams and diagram cards"))

            val spinnerField = MarkFlowSettingsConfigurable::class.java
                .getDeclaredField("baseFontSizeSpinner")
                .apply { isAccessible = true }
            val spinner = spinnerField.get(configurable) as JSpinner
            val fontSizeLabel = labels.single { it.text == MyBundle.message("settings.markflow.baseFontSize") }
            val fontSizeTooltip = fontSizeLabel.toolTipText.orEmpty()
            assertSame(spinner, fontSizeLabel.labelFor)
            assertEquals(fontSizeTooltip, spinner.accessibleContext.accessibleDescription)
            assertTrue(fontSizeTooltip.contains("KaTeX"))
            assertFalse(
                "math font size tooltip must not promise body text and headings",
                fontSizeTooltip.contains("Applied to body text and headings")
            )

            val revisionBefore = service.runtimeSettings().settingsRevision
            themeCombo.selectedItem = ThemeSource.DARK

            val updatedSize = if (service.state.baseFontSizePx < MarkFlowSettingsService.BASE_FONT_SIZE_MAX) {
                service.state.baseFontSizePx + 1
            } else {
                service.state.baseFontSizePx - 1
            }
            spinner.value = updatedSize

            assertTrue(configurable.isModified())
            configurable.apply()

            val runtime = service.runtimeSettings()
            assertEquals(legacyFontFamily, service.state.fontFamily)
            assertEquals(legacyFontFamily, runtime.fontFamily)
            assertEquals("DARK", service.state.themeSource)
            assertEquals("DARK", runtime.themeSource)
            assertEquals(updatedSize, service.state.baseFontSizePx)
            assertEquals(updatedSize, runtime.baseFontSizePx)
            assertTrue("applying setting changes must bump settingsRevision", runtime.settingsRevision > revisionBefore)
        } finally {
            configurable.disposeUIResources()
            service.loadState(original)
        }
    }

    private fun collectLabels(container: Container): List<JLabel> {
        val result = mutableListOf<JLabel>()
        for (component in container.components) {
            if (component is JLabel) result += component
            if (component is Container) result += collectLabels(component)
        }
        return result
    }
}
