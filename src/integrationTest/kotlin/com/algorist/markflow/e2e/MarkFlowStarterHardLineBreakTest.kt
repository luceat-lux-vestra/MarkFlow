package com.algorist.markflow.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

class MarkFlowStarterHardLineBreakTest {
    @Test
    fun revealsEditsUndoesRedoesSavesReopensAndSurvivesThemeTransition() {
        runIsolatedOrdinaryProof("markflow-starter-hard-line-break-lifecycle", "HARD-LINE-BREAK.md") { driver, fixturePath, source ->
            proveInOpenProject(driver, fixturePath, source)
        }
    }

    internal fun proveInOpenProject(driver: Driver, fixturePath: Path, originalSource: String) {
        check(Files.readAllBytes(fixturePath).contentEquals(originalSource.toByteArray(StandardCharsets.UTF_8))) {
            "fixture source changed before hard-line-break proof"
        }
        val backslashLine = "Backslash hard break starts here"
        val twoSpaceLine = "Two-space hard break starts here"
        val softLine = "Soft line break starts here"
        val backslashStart = originalSource.indexOf(backslashLine) + backslashLine.length
        val twoSpaceStart = originalSource.indexOf(twoSpaceLine) + twoSpaceLine.length
        val softBoundary = originalSource.indexOf(softLine) + softLine.length
        val tailOffset = originalSource.indexOf("Tail anchor.") + 2
        check(backslashStart >= backslashLine.length)
        check(twoSpaceStart >= twoSpaceLine.length)
        check(softBoundary >= softLine.length)
        check(tailOffset >= 2)
        check(originalSource.substring(backslashStart, backslashStart + 2) == "\\\n") {
            "backslash hard-break marker fixture is missing"
        }
        check(originalSource.substring(twoSpaceStart, twoSpaceStart + 3) == "  \n") {
            "two-space hard-break marker fixture is missing"
        }
        check(originalSource[softBoundary] == '\n') {
            "soft-break fixture must end directly at a physical newline"
        }

        val editedSource = originalSource.replaceRange(backslashStart, backslashStart + 1, "  ")
        val editedBackslashStart = editedSource.indexOf(backslashLine) + backslashLine.length
        val editedTwoSpaceStart = editedSource.indexOf(twoSpaceLine) + twoSpaceLine.length
        val editedTailOffset = editedSource.indexOf("Tail anchor.") + 2

        val markFlow = MarkFlowIdeDriver(driver)
        val editor = markFlow.openMarkdown("HARD-LINE-BREAK.md")

        check(markFlow.source(editor) == originalSource) {
            "opened hard-line-break fixture differs from authoritative Markdown source"
        }
        check(!markFlow.isDirty(editor)) {
            "opening hard-line-break fixture must not dirty the authoritative Document"
        }
        markFlow.assertProductionProjectionAttached(editor)
        check(markFlow.isNativeProjectionPlanReady(editor)) {
            "hard-line-break native projection plan is not READY"
        }
        check(markFlow.hasProjection(editor, "HARD_LINE_BREAK", backslashStart, backslashStart + 1)) {
            "backslash hard break is missing its exact marker projection"
        }
        check(markFlow.hasProjection(editor, "HARD_LINE_BREAK", twoSpaceStart, twoSpaceStart + 2)) {
            "two-space hard break is missing its exact marker projection"
        }
        check(!markFlow.hasProjection(editor, "HARD_LINE_BREAK", softBoundary, softBoundary + 1)) {
            "soft line break must not acquire a hard-break projection"
        }

        markFlow.resetToSingleCaret(editor, tailOffset)
        waitFor(
            message = "inactive backslash hard-break marker is concealed",
            timeout = 10.seconds,
            getter = { markFlow.isFoldCollapsed(editor, backslashStart, backslashStart + 1) },
            checker = { it },
        )
        waitFor(
            message = "inactive two-space hard-break marker is concealed",
            timeout = 10.seconds,
            getter = { markFlow.isFoldCollapsed(editor, twoSpaceStart, twoSpaceStart + 2) },
            checker = { it },
        )

        val revealSourceBefore = markFlow.source(editor)
        val revealStampBefore = markFlow.modificationStamp(editor)
        markFlow.resetToSingleCaret(editor, backslashStart)
        waitFor(
            message = "caret entering hard-break marker reveals exact source",
            timeout = 10.seconds,
            getter = { markFlow.isFoldCollapsed(editor, backslashStart, backslashStart + 1) },
            checker = { collapsed -> !collapsed },
        )
        check(markFlow.source(editor) == revealSourceBefore) {
            "caret reveal changed authoritative hard-break source"
        }
        check(markFlow.modificationStamp(editor) == revealStampBefore) {
            "caret reveal changed hard-break Document modification stamp"
        }
        check(!markFlow.isDirty(editor)) {
            "caret reveal dirtied the hard-break Document"
        }

        markFlow.selectRangeWithKeyboard(editor, backslashStart, 1)
        markFlow.typeText(editor, "  ")
        waitFor(
            message = "editing the revealed hard-break marker preserves exact user bytes",
            timeout = 10.seconds,
            getter = { markFlow.source(editor) },
            checker = { it == editedSource },
        )
        check(markFlow.isDirty(editor)) {
            "hard-break marker edit must dirty the authoritative Document"
        }

        markFlow.undo(editor)
        waitFor(
            message = "Undo restores exact backslash hard-break source",
            timeout = 10.seconds,
            getter = { markFlow.source(editor) },
            checker = { it == originalSource },
        )
        markFlow.redo(editor)
        waitFor(
            message = "Redo restores exact two-space replacement source",
            timeout = 10.seconds,
            getter = { markFlow.source(editor) },
            checker = { it == editedSource },
        )

        markFlow.resetToSingleCaret(editor, editedTailOffset)
        waitFor(
            message = "edited hard-break projection rebuilds at exact two-space range",
            timeout = 10.seconds,
            getter = { markFlow.hasProjection(editor, "HARD_LINE_BREAK", editedBackslashStart, editedBackslashStart + 2) },
            checker = { it },
        )
        check(markFlow.hasProjection(editor, "HARD_LINE_BREAK", editedTwoSpaceStart, editedTwoSpaceStart + 2)) {
            "untouched two-space hard break lost its exact marker projection"
        }

        markFlow.save(editor, fixturePath, editedSource)
        val expectedBytes = editedSource.toByteArray(StandardCharsets.UTF_8)
        val persistedBytes = Files.readAllBytes(fixturePath)
        check(persistedBytes.contentEquals(expectedBytes)) {
            val sharedLength = minOf(expectedBytes.size, persistedBytes.size)
            val firstMismatch = (0 until sharedLength).firstOrNull { expectedBytes[it] != persistedBytes[it] }
                ?: sharedLength
            val sourceMatches = runCatching { markFlow.source(editor) == editedSource }.getOrNull()
            val dirty = runCatching { markFlow.isDirty(editor) }.getOrNull()
            val stamp = runCatching { markFlow.modificationStamp(editor) }.getOrNull()
            "hard-break save did not persist exact edited Markdown bytes: " +
                "expectedSize=${expectedBytes.size} actualSize=${persistedBytes.size} " +
                "firstMismatch=$firstMismatch expectedByte=${expectedBytes.getOrNull(firstMismatch)} " +
                "actualByte=${persistedBytes.getOrNull(firstMismatch)} " +
                "documentMatches=$sourceMatches dirty=$dirty modificationStamp=$stamp"
        }
        markFlow.close(editor)

        val reopened = markFlow.openMarkdown("HARD-LINE-BREAK.md")
        check(markFlow.source(reopened) == editedSource) {
            "reopened hard-break Document differs from exact persisted bytes"
        }
        check(!markFlow.isDirty(reopened)) {
            "reopened hard-break Document must start clean"
        }
        markFlow.assertProductionProjectionAttached(reopened)
        check(markFlow.isNativeProjectionPlanReady(reopened))
        markFlow.resetToSingleCaret(reopened, editedTailOffset)
        waitFor(
            message = "reopened edited hard-break marker restores inactive concealment",
            timeout = 10.seconds,
            getter = { markFlow.isFoldCollapsed(reopened, editedBackslashStart, editedBackslashStart + 2) },
            checker = { it },
        )

        val themeSourceBefore = markFlow.source(reopened)
        val themeStampBefore = markFlow.modificationStamp(reopened)
        val initialDarkTheme = markFlow.isIdeThemeDark()
        try {
            markFlow.switchIdeTheme(dark = !initialDarkTheme)
            waitFor(
                message = "hard-break projection remains ready after IDE theme transition",
                timeout = 20.seconds,
                getter = { markFlow.isNativeProjectionPlanReady(reopened) },
                checker = { it },
            )
            waitFor(
                message = "hard-break marker remains concealed after IDE theme transition",
                timeout = 20.seconds,
                getter = { markFlow.isFoldCollapsed(reopened, editedBackslashStart, editedBackslashStart + 2) },
                checker = { it },
            )
            check(markFlow.source(reopened) == themeSourceBefore)
            check(markFlow.modificationStamp(reopened) == themeStampBefore)
            check(!markFlow.isDirty(reopened))
            markFlow.assertProductionProjectionStillAttached(reopened)
        } finally {
            if (markFlow.isIdeThemeDark() != initialDarkTheme) {
                markFlow.switchIdeTheme(dark = initialDarkTheme)
            }
        }
        waitFor(
            message = "hard-break marker remains concealed after restoring IDE theme",
            timeout = 20.seconds,
            getter = { markFlow.isFoldCollapsed(reopened, editedBackslashStart, editedBackslashStart + 2) },
            checker = { it },
        )
        check(markFlow.source(reopened) == themeSourceBefore) {
            "restoring IDE theme changed authoritative hard-break source"
        }
        check(markFlow.modificationStamp(reopened) == themeStampBefore) {
            "restoring IDE theme changed hard-break Document modification stamp"
        }
        check(!markFlow.isDirty(reopened)) {
            "restoring IDE theme dirtied the hard-break Document"
        }
        markFlow.assertProductionProjectionStillAttached(reopened)
        markFlow.close(reopened)
    }
}
