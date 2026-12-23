package com.algorist.markflow.editor.native

import com.intellij.openapi.fileEditor.FileEditorProvider
import com.intellij.openapi.fileEditor.FileEditorState
import com.intellij.openapi.fileEditor.FileEditorStateLevel
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.JDOMUtil
import com.intellij.testFramework.LightVirtualFile
import org.jdom.Element
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class MarkFlowOwnedNativeFileEditorStatePersistenceTest {
    private val file = LightVirtualFile("owned.md")
    private val project = Proxy.newProxyInstance(
        Project::class.java.classLoader,
        arrayOf(Project::class.java),
    ) { _, method, _ -> error("State serialization must not call Project.${method.name}") } as Project

    @Test
    fun writesAndReadsExactCoordinatesAcrossFreshProviderInstances() {
        val expected = MarkFlowOwnedNativeFileEditorState(75_242, 75_201, 75_242, 43_500, 1_048)
        val target = Element("state")
            .setAttribute("ide-owned", "preserve")
            .addContent(Element("other-provider-data"))

        val writer: FileEditorProvider = MarkFlowOwnedNativeFileEditorProvider()
        writer.writeState(expected.copy(verticalScrollOffset = 1), project, target)
        writer.writeState(expected, project, target)

        val parsed = JDOMUtil.load(JDOMUtil.writeElement(target))
        val reader: FileEditorProvider = MarkFlowOwnedNativeFileEditorProvider()
        assertEquals(expected, reader.readState(parsed, project, lazyOf(file)))
        assertEquals("preserve", parsed.getAttributeValue("ide-owned"))
        assertEquals(listOf("other-provider-data", "markflow-editor-state"), parsed.children.map { it.name })
    }

    @Test
    fun writesStateWithoutSelectionAndIgnoresForeignState() {
        val expected = MarkFlowOwnedNativeFileEditorState(8, -1, -1, 200, 2)
        val writer: FileEditorProvider = MarkFlowOwnedNativeFileEditorProvider()
        val target = Element("state")
        writer.writeState(expected, project, target)
        writer.writeState(FileEditorState.INSTANCE, project, target)

        val reader: FileEditorProvider = MarkFlowOwnedNativeFileEditorProvider()
        val parsed = JDOMUtil.load(JDOMUtil.writeElement(target))
        assertEquals(expected, reader.readState(parsed, project, lazyOf(file)))
    }

    @Test
    fun invalidOwnedStateClearsOnlyStaleOwnedCoordinatesFromReusedTarget() {
        val previous = MarkFlowOwnedNativeFileEditorState(8, -1, -1, 200, 2)
        val writer: FileEditorProvider = MarkFlowOwnedNativeFileEditorProvider()
        val target = Element("state")
            .setAttribute("ide-owned", "preserve")
            .addContent(Element("other-provider-data"))
        writer.writeState(previous, project, target)
        assertEquals(previous, writer.readState(target, project, lazyOf(file)))

        writer.writeState(previous.copy(selectionStart = 0), project, target)
        val parsed = JDOMUtil.load(JDOMUtil.writeElement(target))
        val reader: FileEditorProvider = MarkFlowOwnedNativeFileEditorProvider()
        assertSame(FileEditorState.INSTANCE, reader.readState(parsed, project, lazyOf(file)))
        assertEquals("preserve", parsed.getAttributeValue("ide-owned"))
        assertEquals(listOf("other-provider-data"), parsed.children.map { it.name })

        val current = previous.copy(caretOffset = 3)
        writer.writeState(current, project, parsed)
        assertEquals(current, reader.readState(parsed, project, lazyOf(file)))
    }

    @Test
    fun oldOrInvalidXmlReturnsDefaultState() {
        val provider: FileEditorProvider = MarkFlowOwnedNativeFileEditorProvider()
        fun assertDefaults(source: Element) {
            assertSame(FileEditorState.INSTANCE, provider.readState(source, project, lazyOf(file)))
        }

        assertDefaults(Element("state"))
        assertDefaults(Element("state").addContent(Element("old-other-state").setAttribute("caret-offset", "75")))
        val valid = Element("state")
        provider.writeState(MarkFlowOwnedNativeFileEditorState(75, -1, -1, 130, 3), project, valid)
        for ((attribute, value) in listOf(
            "version" to null,
            "version" to "2",
            "caret-offset" to "garbage",
            "caret-offset" to "-1",
            "caret-offset" to "2147483648",
            "vertical-scroll-offset" to "-1",
            "selection-start" to "5",
            "selection-end" to "0",
            "caret-line" to "-2",
        )) {
            val invalid = valid.clone()
            val fields = invalid.getChild("markflow-editor-state")
            if (value == null) fields.removeAttribute(attribute) else fields.setAttribute(attribute, value)
            assertDefaults(invalid)
        }
        assertDefaults(valid.clone().addContent(valid.getChild("markflow-editor-state").clone()))
    }

    @Test
    fun missingBackingFileReturnsNoStateInsteadOfRetainingHistory() {
        val provider: FileEditorProvider = MarkFlowOwnedNativeFileEditorProvider()
        val valid = Element("state")
        provider.writeState(MarkFlowOwnedNativeFileEditorState(75, -1, -1, 130, 3), project, valid)

        for (xml in listOf(valid, Element("state"))) {
            val missing = lazy { null }
            assertSame(FileEditorState.NO_STATE, provider.readState(xml, project, missing))
            assertTrue(missing.isInitialized())
        }
    }

    @Test
    fun navigationMergesOnlyNearbyKnownPositions() {
        val here = MarkFlowOwnedNativeFileEditorState(80, -1, -1, 0, 5)
        val nearby = here.copy(caretOffset = 105, caretLine = 8)
        val tooManyLines = here.copy(caretOffset = 105, caretLine = 9)
        val far = here.copy(caretOffset = 75_242, verticalScrollOffset = 43_500, caretLine = 1_048)
        val farOnSameLongLine = here.copy(caretOffset = 5_000)
        val unlocated = nearby.copy(caretLine = -1)

        assertTrue(here.canBeMergedWith(nearby, FileEditorStateLevel.NAVIGATION))
        assertTrue(nearby.canBeMergedWith(here, FileEditorStateLevel.NAVIGATION))
        assertFalse(here.canBeMergedWith(far, FileEditorStateLevel.NAVIGATION))
        assertFalse(here.canBeMergedWith(tooManyLines, FileEditorStateLevel.NAVIGATION))
        assertFalse(here.canBeMergedWith(farOnSameLongLine, FileEditorStateLevel.NAVIGATION))
        assertFalse(here.canBeMergedWith(unlocated, FileEditorStateLevel.NAVIGATION))
        assertFalse(here.canBeMergedWith(FileEditorState.INSTANCE, FileEditorStateLevel.NAVIGATION))
        assertFalse(here.canBeMergedWith(nearby, FileEditorStateLevel.FULL))
        assertFalse(here.canBeMergedWith(nearby, FileEditorStateLevel.UNDO))
    }
}
