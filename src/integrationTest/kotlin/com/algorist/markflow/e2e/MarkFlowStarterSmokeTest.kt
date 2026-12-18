package com.algorist.markflow.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForIndicators
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Explicit isolated diagnostic entry points; canonical CI owns the shared Core cohort. */
class MarkFlowStarterSmokeTest {
    @Test
    fun launchesProductionNativeEditorRevealsFormatsPastesAndPersistsUserEditAcrossReopen() {
        runIsolatedCoreProof("markflow-starter-driver-persistence", "README.md", proof = ::provePersistenceInOpenProject)
    }

    internal fun provePersistenceInOpenProject(driver: Driver, fixturePath: Path, expectedSource: String) {
        check(Files.readAllBytes(fixturePath).contentEquals(expectedSource.toByteArray(StandardCharsets.UTF_8))) {
            "fixture source changed before Core Smoke proof"
        }
        val revealSource = "*emphasis*"
        val revealStart = expectedSource.indexOf(revealSource)
        check(revealStart >= 0) { "deterministic reveal fixture is missing" }
        val revealEnd = revealStart + revealSource.length
        val openingDelimiterEnd = revealStart + 1
        val strikeSource = "~~obsolete~~"
        val strikeStart = expectedSource.indexOf(strikeSource)
        check(strikeStart >= 0) { "deterministic strikethrough fixture is missing" }
        val strikeEnd = strikeStart + strikeSource.length
        val strikeOpeningDelimiterEnd = strikeStart + 2
        val formattingTarget = "formatme"
        val formattingStart = expectedSource.indexOf(formattingTarget)
        check(formattingStart >= 0) { "deterministic formatting fixture is missing" }
        val formattingEnd = formattingStart + formattingTarget.length
        val expectedBoldSources = listOf("**", "__").map { marker ->
            expectedSource.replaceRange(
                formattingStart,
                formattingEnd,
                marker + formattingTarget + marker,
            )
        }

        val pasteMarkdown = "**e2e-markdown-paste**"
        val pastePlain = "e2e-plain-paste"
        val outsidePasteTarget = "outside-paste"
        val outsidePasteStart = expectedSource.indexOf(outsidePasteTarget)
        check(outsidePasteStart >= 0) { "deterministic outside-code paste fixture is missing" }
        val expectedOutsidePasteSource = expectedSource.replaceRange(
            outsidePasteStart,
            outsidePasteStart + outsidePasteTarget.length,
            pasteMarkdown,
        )
        val codePasteTarget = "inside-code-paste"
        val codePasteStart = expectedSource.indexOf(codePasteTarget)
        check(codePasteStart >= 0) { "deterministic code paste fixture is missing" }
        val expectedCodePasteSource = expectedSource.replaceRange(
            codePasteStart,
            codePasteStart + codePasteTarget.length,
            pastePlain,
        )

        val multicaretMarkdown = "**multicaret-markdown**"
        val multicaretPlain = "multicaret-plain"
        val multicaretTargetA = "multicaret-a"
        val multicaretTargetB = "multicaret-b"
        val multicaretStart = expectedSource.indexOf(multicaretTargetA)
        check(multicaretStart >= 0 && expectedSource.indexOf(multicaretTargetB) >= 0) {
            "deterministic multicaret paste fixture is missing"
        }
        val expectedMulticaretPasteSource = expectedSource
            .replace(multicaretTargetA, multicaretMarkdown + multicaretTargetA)
            .replace(multicaretTargetB, multicaretMarkdown + multicaretTargetB)

        val columnMarkdown = "# column-one\n# column-two"
        val columnPlain = "column-plain"
        val columnTargetA = "column-a"
        val columnTargetB = "column-b"
        val columnStart = expectedSource.indexOf(columnTargetA)
        check(columnStart >= 0 && expectedSource.indexOf(columnTargetB) >= 0) {
            "deterministic column paste fixture is missing"
        }
        val expectedColumnPasteSource = expectedSource
            .replace(columnTargetA, "# column-one" + columnTargetA)
            .replace(columnTargetB, "# column-two" + columnTargetB)

        val appendedText = "Persistence marker saved and reopened"
        val expectedPersistedSource = expectedSource + appendedText
        val markFlow = MarkFlowIdeDriver(driver)
        val editor = markFlow.openMarkdown("README.md")
        check(markFlow.source(editor) == expectedSource) {
            "opened native editor Document differs from deterministic fixture source"
        }
        check(!markFlow.isDirty(editor)) {
            "opening the fixture must not dirty the authoritative Document"
        }

        val revealSourceBefore = markFlow.source(editor)
        val revealStampBefore = markFlow.modificationStamp(editor)
        markFlow.assertProductionProjectionAttached(editor)
        try {
            check(markFlow.isNativeProjectionAttached(editor)) {
                "production native MarkFlow projection is not attached"
            }
            check(markFlow.isNativeProjectionPlanReady(editor)) {
                "native projection E2E plan is not READY"
            }
            check(markFlow.hasProjection(editor, "EMPHASIS", revealStart, revealEnd)) {
                "attached MarkFlow plan does not contain the deterministic emphasis projection"
            }
            check(markFlow.hasProjection(editor, "STRIKETHROUGH", strikeStart, strikeEnd)) {
                "attached MarkFlow plan does not contain the deterministic strikethrough projection"
            }
            waitFor(
                message = "inactive strikethrough opening delimiter is concealed",
                timeout = 10.seconds,
                getter = { markFlow.isFoldCollapsed(editor, strikeStart, strikeOpeningDelimiterEnd) },
                checker = { collapsed -> collapsed },
            )
            markFlow.clickText(editor, "obsolete")
            waitFor(
                message = "mouse caret entering strikethrough reveals exact opening delimiter",
                timeout = 10.seconds,
                getter = { markFlow.isFoldCollapsed(editor, strikeStart, strikeOpeningDelimiterEnd) },
                checker = { collapsed -> !collapsed },
            )
            check(markFlow.source(editor) == revealSourceBefore) {
                "strikethrough reveal changed authoritative Markdown source"
            }
            check(markFlow.modificationStamp(editor) == revealStampBefore) {
                "strikethrough reveal changed the authoritative Document modification stamp"
            }
            check(!markFlow.isDirty(editor)) {
                "strikethrough reveal dirtied the authoritative Document"
            }
            markFlow.clickText(editor, "deterministic")
            waitFor(
                message = "moving caret away restores inactive strikethrough presentation",
                timeout = 10.seconds,
                getter = { markFlow.isFoldCollapsed(editor, strikeStart, strikeOpeningDelimiterEnd) },
                checker = { collapsed -> collapsed },
            )

            waitFor(
                message = "inactive emphasis opening delimiter is concealed",
                timeout = 10.seconds,
                getter = { markFlow.isFoldCollapsed(editor, revealStart, openingDelimiterEnd) },
                checker = { collapsed -> collapsed },
            )

            markFlow.clickText(editor, "emphasis")
            waitFor(
                message = "mouse caret entering emphasis reveals exact opening delimiter",
                timeout = 10.seconds,
                getter = { markFlow.isFoldCollapsed(editor, revealStart, openingDelimiterEnd) },
                checker = { collapsed -> !collapsed },
            )
            check(markFlow.source(editor) == revealSourceBefore) {
                "caret-driven reveal changed authoritative Markdown source"
            }
            check(markFlow.modificationStamp(editor) == revealStampBefore) {
                "caret-driven reveal changed the authoritative Document modification stamp"
            }
            check(!markFlow.isDirty(editor)) {
                "caret-driven reveal dirtied the authoritative Document"
            }

            markFlow.clickText(editor, "deterministic")
            waitFor(
                message = "moving caret away restores inactive emphasis presentation",
                timeout = 10.seconds,
                getter = { markFlow.isFoldCollapsed(editor, revealStart, openingDelimiterEnd) },
                checker = { collapsed -> collapsed },
            )
            check(markFlow.source(editor) == revealSourceBefore)
            check(markFlow.modificationStamp(editor) == revealStampBefore)
            check(!markFlow.isDirty(editor))
        } finally {
            markFlow.assertProductionProjectionStillAttached(editor)
        }

        markFlow.selectRangeWithKeyboard(editor, formattingStart, formattingTarget.length)
        markFlow.invokeMarkdownBold(editor)
        waitFor(
            message = "bundled Markdown bold action wraps only the keyboard-selected source range",
            timeout = 10.seconds,
            getter = { markFlow.source(editor) },
            checker = { source -> source in expectedBoldSources },
        )
        val boldSource = markFlow.source(editor)
        check(markFlow.isDirty(editor)) {
            "source-local Markdown action must dirty the authoritative Document"
        }

        markFlow.undo(editor)
        waitFor(
            message = "Undo restores the exact pre-format Markdown source",
            timeout = 10.seconds,
            getter = { markFlow.source(editor) },
            checker = { source -> source == expectedSource },
        )

        markFlow.redo(editor)
        waitFor(
            message = "Redo restores the exact source-local bold edit",
            timeout = 10.seconds,
            getter = { markFlow.source(editor) },
            checker = { source -> source == boldSource },
        )
        check(markFlow.isDirty(editor)) {
            "Redo of the Markdown action must dirty the authoritative Document"
        }

        markFlow.undo(editor)
        waitFor(
            message = "formatting proof cleanup restores original source",
            timeout = 10.seconds,
            getter = { markFlow.source(editor) },
            checker = { source -> source == expectedSource },
        )
        markFlow.save(editor, fixturePath, expectedSource)
        check(Files.readAllBytes(fixturePath).contentEquals(expectedSource.toByteArray(StandardCharsets.UTF_8))) {
            "formatting proof cleanup changed deterministic fixture bytes"
        }

        try {
            markFlow.resetToSingleCaret(editor, outsidePasteStart)
            markFlow.selectRangeWithKeyboard(editor, outsidePasteStart, outsidePasteTarget.length)
            markFlow.seedMarkdownClipboard(pasteMarkdown, pastePlain)
            markFlow.paste(editor)
            waitFor(
                message = "user paste prefers text/markdown outside parser-proven code",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedOutsidePasteSource },
            )
            check(markFlow.isDirty(editor)) {
                "outside-code user paste must dirty the authoritative Document"
            }

            markFlow.undo(editor)
            waitFor(
                message = "Undo restores exact source after outside-code Markdown paste",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedSource },
            )
            markFlow.redo(editor)
            waitFor(
                message = "Redo restores exact Markdown-preferred paste",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedOutsidePasteSource },
            )
            markFlow.undo(editor)
            waitFor(
                message = "outside-code paste cleanup restores original source",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedSource },
            )

            markFlow.resetToSingleCaret(editor, codePasteStart)
            markFlow.selectRangeWithKeyboard(editor, codePasteStart, codePasteTarget.length)
            markFlow.seedMarkdownClipboard(pasteMarkdown, pastePlain)
            markFlow.paste(editor)
            waitFor(
                message = "user paste preserves platform plain text in parser-proven code",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedCodePasteSource },
            )

            markFlow.undo(editor)
            waitFor(
                message = "Undo restores exact source after code-context paste",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedSource },
            )
            markFlow.redo(editor)
            waitFor(
                message = "Redo restores exact code-context plain paste",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedCodePasteSource },
            )
            markFlow.undo(editor)
            waitFor(
                message = "code-context paste cleanup restores original source",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedSource },
            )

            markFlow.resetToSingleCaret(editor, multicaretStart)
            markFlow.cloneCaretBelow(editor)
            check(markFlow.caretCount(editor) == 2) {
                "representative multicaret paste setup did not create two user carets"
            }
            markFlow.seedMarkdownClipboard(
                multicaretMarkdown,
                multicaretPlain,
                singleSourceCaret = true,
            )
            markFlow.paste(editor)
            waitFor(
                message = "multicaret user paste preserves single-source Markdown preference and platform duplication",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedMulticaretPasteSource },
            )
            check(markFlow.caretCount(editor) == 2) {
                "multicaret user paste changed destination caret cardinality"
            }

            markFlow.undo(editor)
            waitFor(
                message = "Undo restores exact source after multicaret paste",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedSource },
            )
            markFlow.redo(editor)
            waitFor(
                message = "Redo restores exact multicaret Markdown paste",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedMulticaretPasteSource },
            )
            markFlow.undo(editor)
            waitFor(
                message = "multicaret paste cleanup restores original source",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedSource },
            )
            markFlow.removeSecondaryCarets(editor)

            markFlow.resetToSingleCaret(editor, columnStart)
            markFlow.setColumnMode(editor, true)
            markFlow.seedMarkdownClipboard(columnMarkdown, columnPlain)
            markFlow.paste(editor)
            waitFor(
                message = "column-mode user paste distributes Markdown through the platform column path",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedColumnPasteSource },
            )
            check(markFlow.caretCount(editor) == 2) {
                "column-mode paste did not create the expected two platform carets"
            }

            markFlow.undo(editor)
            waitFor(
                message = "Undo restores exact source after column-mode paste",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedSource },
            )
            markFlow.redo(editor)
            waitFor(
                message = "Redo restores exact column-mode Markdown paste",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedColumnPasteSource },
            )
            markFlow.undo(editor)
            waitFor(
                message = "column-mode paste cleanup restores original source",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedSource },
            )
        } finally {
            markFlow.setColumnMode(editor, false)
            markFlow.removeSecondaryCarets(editor)
            markFlow.clearClipboard()
        }

        check(markFlow.source(editor) == expectedSource) {
            "Markdown-aware paste proof did not restore the exact original source"
        }
        check(Files.readAllBytes(fixturePath).contentEquals(expectedSource.toByteArray(StandardCharsets.UTF_8))) {
            "unsaved Markdown-aware paste proof changed fixture bytes"
        }
        markFlow.save(editor, fixturePath, expectedSource)
        check(!markFlow.isDirty(editor)) {
            "explicit SaveAll after paste proof must clear platform dirty tracking"
        }
        check(Files.readAllBytes(fixturePath).contentEquals(expectedSource.toByteArray(StandardCharsets.UTF_8))) {
            "Markdown-aware paste cleanup changed deterministic fixture bytes"
        }

        markFlow.appendAtEnd(editor, appendedText)
        check(markFlow.source(editor) == expectedPersistedSource) {
            "real editor input did not update the authoritative Document exactly"
        }
        check(markFlow.isDirty(editor)) {
            "real editor input must dirty the authoritative Document before save"
        }

        markFlow.save(editor, fixturePath, expectedPersistedSource)
        markFlow.close(editor)

        val reopenedEditor = markFlow.openMarkdown("README.md")
        check(markFlow.source(reopenedEditor) == expectedPersistedSource) {
            "reopened native editor Document differs from the exact saved source"
        }
        check(!markFlow.isDirty(reopenedEditor)) {
            "reopened persisted source must start clean"
        }
        check(Files.readAllBytes(fixturePath).contentEquals(expectedPersistedSource.toByteArray(StandardCharsets.UTF_8))) {
            "persisted file bytes differ from the authoritative reopened Document"
        }
        markFlow.close(reopenedEditor)
    }

    @Test
    fun referenceDefinitionLifecycleRevealsEditsUndoesRedoesSavesAndRestoresFoldAfterReopen() {
        runIsolatedCoreProof("markflow-starter-reference-definition-lifecycle", "REFERENCE_DEFINITION.md", proof = ::proveReferenceDefinitionInOpenProject)
    }

    internal fun proveReferenceDefinitionInOpenProject(driver: Driver, fixturePath: Path, originalSource: String) {
        check(Files.readAllBytes(fixturePath).contentEquals(originalSource.toByteArray(StandardCharsets.UTF_8))) {
            "fixture source changed before Core Smoke proof"
        }
        val definitionLine = """[docs]: https://example.com/original "Original title""""
        val definitionStart = originalSource.indexOf(definitionLine)
        check(definitionStart >= 0) { "deterministic reference-definition fixture is missing" }
        val definitionEnd = definitionStart + definitionLine.length
        val originalPayload = """https://example.com/original "Original title""""
        val payloadStart = originalSource.indexOf(originalPayload, definitionStart)
        check(payloadStart >= definitionStart) { "reference-definition editable payload is missing" }
        val payloadEnd = payloadStart + originalPayload.length
        val replacementPayload = """https://example.com/edited "Edited title""""
        val editedSource = originalSource.replaceRange(payloadStart, payloadEnd, replacementPayload)
        val editedDefinitionLine = """[docs]: https://example.com/edited "Edited title""""
        val editedDefinitionStart = editedSource.indexOf(editedDefinitionLine)
        check(editedDefinitionStart >= 0) { "edited definition range cannot be derived" }
        val editedDefinitionEnd = editedDefinitionStart + editedDefinitionLine.length
        val externalPayload = """https://example.com/external "External title""""
        val externalSource = editedSource.replaceRange(
            payloadStart,
            payloadStart + replacementPayload.length,
            externalPayload,
        )
        val externalDefinitionLine = """[docs]: https://example.com/external "External title""""
        val externalDefinitionStart = externalSource.indexOf(externalDefinitionLine)
        check(externalDefinitionStart >= 0) { "external definition range cannot be derived" }
        val externalDefinitionEnd = externalDefinitionStart + externalDefinitionLine.length
        val originalTailOffset = originalSource.indexOf("Tail anchor.") + 1
        val editedTailOffset = editedSource.indexOf("Tail anchor.") + 1
        val externalTailOffset = externalSource.indexOf("Tail anchor.") + 1
        check(originalTailOffset > 0 && editedTailOffset > 0 && externalTailOffset > 0) {
            "tail anchor fixture is missing"
        }

        val markFlow = MarkFlowIdeDriver(driver)
        val editor = markFlow.openMarkdown("REFERENCE_DEFINITION.md")

        check(markFlow.source(editor) == originalSource) {
            "opened reference-definition fixture differs from exact source bytes"
        }
        check(!markFlow.isDirty(editor)) {
            "opening the reference-definition fixture must not dirty the Document"
        }
        markFlow.assertProductionProjectionAttached(editor)
        check(markFlow.isNativeProjectionPlanReady(editor)) {
            "reference-definition projection plan is not READY"
        }
        check(
            markFlow.hasProjection(
                editor,
                "REFERENCE_DEFINITION",
                definitionStart,
                definitionEnd,
            )
        ) {
            "production plan does not contain the exact reference-definition projection"
        }

        markFlow.resetToSingleCaret(editor, originalTailOffset)
        waitFor(
            message = "inactive reference definition is one collapsed full-range fold",
            timeout = 10.seconds,
            getter = { markFlow.isFoldCollapsed(editor, definitionStart, definitionEnd) },
            checker = { collapsed -> collapsed },
        )

        val revealSourceBefore = markFlow.source(editor)
        val revealStampBefore = markFlow.modificationStamp(editor)
        val destinationProbeOffset = payloadStart + "https://".length
        markFlow.resetToSingleCaret(editor, destinationProbeOffset)
        waitFor(
            message = "caret entering reference definition reveals exact source",
            timeout = 10.seconds,
            getter = { markFlow.isFoldCollapsed(editor, definitionStart, definitionEnd) },
            checker = { collapsed -> !collapsed },
        )
        check(markFlow.source(editor) == revealSourceBefore) {
            "reference-definition reveal changed authoritative source"
        }
        check(markFlow.modificationStamp(editor) == revealStampBefore) {
            "reference-definition reveal changed Document modification stamp"
        }
        check(!markFlow.isDirty(editor)) {
            "reference-definition reveal dirtied the Document"
        }

        markFlow.selectRangeWithKeyboard(editor, payloadStart, originalPayload.length)
        markFlow.typeText(editor, replacementPayload)
        waitFor(
            message = "reference-definition destination/title edit changes only the selected payload",
            timeout = 10.seconds,
            getter = { markFlow.source(editor) },
            checker = { source -> source == editedSource },
        )
        check(markFlow.isDirty(editor)) {
            "reference-definition edit must dirty the authoritative Document"
        }
        check(markFlow.modificationStamp(editor) != revealStampBefore) {
            "reference-definition edit must advance the Document modification stamp"
        }

        markFlow.undo(editor)
        waitFor(
            message = "Undo restores exact original reference-definition bytes",
            timeout = 10.seconds,
            getter = { markFlow.source(editor) },
            checker = { source -> source == originalSource },
        )
        markFlow.redo(editor)
        waitFor(
            message = "Redo restores exact edited reference-definition bytes",
            timeout = 10.seconds,
            getter = { markFlow.source(editor) },
            checker = { source -> source == editedSource },
        )
        check(markFlow.isDirty(editor)) {
            "redo of the reference-definition edit must leave the Document dirty"
        }

        markFlow.resetToSingleCaret(editor, editedTailOffset)
        waitFor(
            message = "edited reference definition projection is rebuilt at its exact range",
            timeout = 10.seconds,
            getter = {
                markFlow.hasProjection(
                    editor,
                    "REFERENCE_DEFINITION",
                    editedDefinitionStart,
                    editedDefinitionEnd,
                )
            },
            checker = { present -> present },
        )
        waitFor(
            message = "edited inactive reference definition regains one collapsed full-range fold",
            timeout = 10.seconds,
            getter = {
                markFlow.isFoldCollapsed(
                    editor,
                    editedDefinitionStart,
                    editedDefinitionEnd,
                )
            },
            checker = { collapsed -> collapsed },
        )

        markFlow.save(editor, fixturePath, editedSource)
        check(!markFlow.isDirty(editor)) {
            "saving reference-definition edit must clear platform dirty tracking"
        }
        markFlow.close(editor)

        val reopened = markFlow.openMarkdown("REFERENCE_DEFINITION.md")
        check(markFlow.source(reopened) == editedSource) {
            "reopened reference-definition Document differs from persisted bytes"
        }
        check(!markFlow.isDirty(reopened)) {
            "reopened reference-definition Document must start clean"
        }
        markFlow.assertProductionProjectionAttached(reopened)
        check(markFlow.isNativeProjectionPlanReady(reopened)) {
            "reopened reference-definition projection plan is not READY"
        }
        markFlow.resetToSingleCaret(reopened, editedTailOffset)
        waitFor(
            message = "reopened edited definition restores exact parser-owned projection",
            timeout = 10.seconds,
            getter = {
                markFlow.hasProjection(
                    reopened,
                    "REFERENCE_DEFINITION",
                    editedDefinitionStart,
                    editedDefinitionEnd,
                )
            },
            checker = { present -> present },
        )
        waitFor(
            message = "reopened inactive reference definition restores collapsed metadata fold",
            timeout = 10.seconds,
            getter = {
                markFlow.isFoldCollapsed(
                    reopened,
                    editedDefinitionStart,
                    editedDefinitionEnd,
                )
            },
            checker = { collapsed -> collapsed },
        )
        check(
            Files.readAllBytes(fixturePath)
                .contentEquals(editedSource.toByteArray(StandardCharsets.UTF_8))
        ) {
            "reopened fixture bytes differ from the authoritative edited source"
        }


        val themeSourceBefore = markFlow.source(reopened)
        val themeStampBefore = markFlow.modificationStamp(reopened)
        val initialDarkTheme = markFlow.isIdeThemeDark()
        val initialThemeId = markFlow.ideThemeId()
        val restoreTheme = markFlow.captureIdeThemeRestorer()
        try {
            markFlow.switchIdeTheme(dark = !initialDarkTheme)
            waitFor(
                message = "reference-definition projection remains ready after IDE theme transition",
                timeout = 20.seconds,
                getter = { markFlow.isNativeProjectionPlanReady(reopened) },
                checker = { ready -> ready },
            )
            markFlow.resetToSingleCaret(reopened, editedTailOffset)
            waitFor(
                message = "reference-definition fold survives opposite IDE theme",
                timeout = 20.seconds,
                getter = {
                    markFlow.isFoldCollapsed(
                        reopened,
                        editedDefinitionStart,
                        editedDefinitionEnd,
                    )
                },
                checker = { collapsed -> collapsed },
            )
            check(markFlow.source(reopened) == themeSourceBefore) {
                "IDE theme transition changed authoritative reference-definition source"
            }
            check(markFlow.modificationStamp(reopened) == themeStampBefore) {
                "IDE theme transition changed Document modification stamp"
            }
            check(!markFlow.isDirty(reopened)) {
                "IDE theme transition dirtied the reference-definition Document"
            }
            markFlow.assertProductionProjectionStillAttached(reopened)

            restoreTheme()
            waitFor(
                message = "reference-definition fold survives restored IDE theme",
                timeout = 20.seconds,
                getter = {
                    markFlow.isFoldCollapsed(
                        reopened,
                        editedDefinitionStart,
                        editedDefinitionEnd,
                    )
                },
                checker = { collapsed -> collapsed },
            )
            check(markFlow.source(reopened) == themeSourceBefore) {
                "restoring IDE theme changed authoritative reference-definition source"
            }
            check(markFlow.modificationStamp(reopened) == themeStampBefore) {
                "restoring IDE theme changed Document modification stamp"
            }
            check(!markFlow.isDirty(reopened)) {
                "restoring IDE theme dirtied the reference-definition Document"
            }
        } finally {
            if (markFlow.ideThemeId() != initialThemeId) {
                restoreTheme()
            }
        }

        val stampBeforeExternalChange = markFlow.modificationStamp(reopened)
        Files.writeString(fixturePath, externalSource, StandardCharsets.UTF_8)
        markFlow.synchronizeExternalChanges(reopened)
        waitFor(
            message = "platform reloads externally changed reference-definition bytes",
            timeout = 20.seconds,
            getter = { markFlow.source(reopened) },
            checker = { source -> source == externalSource },
        )
        check(markFlow.modificationStamp(reopened) != stampBeforeExternalChange) {
            "external file reload did not advance the authoritative Document stamp"
        }
        check(!markFlow.isDirty(reopened)) {
            "clean external file reload must remain platform-clean"
        }
        check(
            Files.readAllBytes(fixturePath)
                .contentEquals(externalSource.toByteArray(StandardCharsets.UTF_8))
        ) {
            "external file bytes differ from the platform-reloaded Document"
        }
        markFlow.assertProductionProjectionStillAttached(reopened)
        waitFor(
            message = "external reload rebuilds a ready reference-definition plan",
            timeout = 20.seconds,
            getter = { markFlow.isNativeProjectionPlanReady(reopened) },
            checker = { ready -> ready },
        )
        waitFor(
            message = "external reload rebuilds exact parser-owned reference definition",
            timeout = 20.seconds,
            getter = {
                markFlow.hasProjection(
                    reopened,
                    "REFERENCE_DEFINITION",
                    externalDefinitionStart,
                    externalDefinitionEnd,
                )
            },
            checker = { present -> present },
        )
        markFlow.resetToSingleCaret(reopened, externalTailOffset)
        waitFor(
            message = "externally reloaded inactive reference definition regains metadata fold",
            timeout = 20.seconds,
            getter = {
                markFlow.isFoldCollapsed(
                    reopened,
                    externalDefinitionStart,
                    externalDefinitionEnd,
                )
            },
            checker = { collapsed -> collapsed },
        )
        markFlow.close(reopened)
    }

    @Test
    fun thematicBreakVariantsRevealEditAndPersistBesideLineBreakAdjacency() {
        runIsolatedCoreProof("markflow-starter-thematic-break-variants", "THEMATIC-BREAKS.md", ::prepareThematicFixture, ::proveThematicBreakInOpenProject)
    }

    internal fun proveThematicBreakInOpenProject(driver: Driver, fixturePath: Path, originalSource: String) {
        check(Files.readAllBytes(fixturePath).contentEquals(originalSource.toByteArray(StandardCharsets.UTF_8))) {
            "fixture source changed before Core Smoke proof"
        }
        val hardBreakRanges = listOf(
            "Heading-adjacent hard break\\" to 1,
            "- List hard break\\" to 1,
            "Paragraph hard break with spaces  " to 2,
        ).map { lineAndMarkerLength ->
            val line = lineAndMarkerLength.first
            val markerLength = lineAndMarkerLength.second
            val lineStart = originalSource.indexOf(line)
            check(lineStart >= 0) { "line-break adjacency fixture is missing: $line" }
            val end = lineStart + line.length
            (end - markerLength) to end
        }
        val thematicRanges = listOf("---", "***", "___").map { marker ->
            val start = originalSource.indexOf("\n$marker\n") + 1
            check(start > 0) { "thematic-break fixture is missing: $marker" }
            Triple(marker, start, start + marker.length)
        }
        val editStart = thematicRanges.single { it.first == "***" }.second
        val editEnd = editStart + 3
        val editedSource = originalSource.replaceRange(editStart, editEnd, "___")
        val tailOffset = originalSource.indexOf("Tail anchor.") + 1
        check(tailOffset > 0) { "thematic-break tail fixture is missing" }

        val markFlow = MarkFlowIdeDriver(driver)
        val editor = markFlow.openMarkdown("THEMATIC-BREAKS.md")

        check(markFlow.source(editor) == originalSource) {
            "opened thematic-break fixture differs from exact source bytes"
        }
        check(!markFlow.isDirty(editor))
        markFlow.assertProductionProjectionAttached(editor)
        check(markFlow.isNativeProjectionPlanReady(editor))

        hardBreakRanges.forEach { startAndEnd ->
            val start = startAndEnd.first
            val end = startAndEnd.second
            check(markFlow.hasProjection(editor, "HARD_LINE_BREAK", start, end)) {
                "adjacent hard-break projection is missing at $start..$end"
            }
        }
        thematicRanges.forEach { markerStartEnd ->
            val marker = markerStartEnd.first
            val start = markerStartEnd.second
            val end = markerStartEnd.third
            check(markFlow.hasProjection(editor, "THEMATIC_BREAK", start, end)) {
                "thematic-break projection is missing for exact marker $marker"
            }
        }

        markFlow.resetToSingleCaret(editor, tailOffset)
        thematicRanges.forEach { markerStartEnd ->
            val marker = markerStartEnd.first
            val start = markerStartEnd.second
            val end = markerStartEnd.third
            waitFor(
                message = "inactive thematic marker $marker is concealed",
                timeout = 10.seconds,
                getter = { markFlow.isFoldCollapsedCovering(editor, start, end) },
                checker = { it },
            )

            val sourceBeforeReveal = markFlow.source(editor)
            val stampBeforeReveal = markFlow.modificationStamp(editor)
            markFlow.resetToSingleCaret(editor, start)
            waitFor(
                message = "caret reveals exact thematic marker $marker",
                timeout = 10.seconds,
                getter = { markFlow.isFoldCollapsedCovering(editor, start, end) },
                checker = { collapsed -> !collapsed },
            )
            check(markFlow.source(editor) == sourceBeforeReveal) {
                "revealing thematic marker $marker changed authoritative source"
            }
            check(markFlow.modificationStamp(editor) == stampBeforeReveal) {
                "revealing thematic marker $marker changed Document modification stamp"
            }
            check(!markFlow.isDirty(editor))

            markFlow.resetToSingleCaret(editor, tailOffset)
            val reconcealed = waitFor(
                message = "thematic marker $marker reconceals after caret leaves",
                timeout = 10.seconds,
                getter = { markFlow.isFoldCollapsedCovering(editor, start, end) },
                checker = { collapsed -> collapsed },
            )
            check(reconcealed) {
                "thematic marker $marker did not remain concealed after caret left"
            }
        }

        markFlow.resetToSingleCaret(editor, editStart)
        waitFor(
            message = "editable thematic marker is revealed",
            timeout = 10.seconds,
            getter = { markFlow.isFoldCollapsedCovering(editor, editStart, editEnd) },
            checker = { collapsed -> !collapsed },
        )
        markFlow.selectRangeWithKeyboard(editor, editStart, 3)
        markFlow.typeText(editor, "___")
        waitFor(
            message = "thematic marker edit preserves exact user bytes",
            timeout = 10.seconds,
            getter = { markFlow.source(editor) },
            checker = { it == editedSource },
        )
        check(markFlow.isDirty(editor))

        markFlow.undo(editor)
        waitFor(
            message = "Undo restores exact thematic marker source",
            timeout = 10.seconds,
            getter = { markFlow.source(editor) },
            checker = { it == originalSource },
        )
        markFlow.redo(editor)
        waitFor(
            message = "Redo restores exact edited thematic marker source",
            timeout = 10.seconds,
            getter = { markFlow.source(editor) },
            checker = { it == editedSource },
        )

        markFlow.resetToSingleCaret(editor, tailOffset)
        waitFor(
            message = "edited thematic projection rebuilds at exact marker range",
            timeout = 10.seconds,
            getter = { markFlow.hasProjection(editor, "THEMATIC_BREAK", editStart, editEnd) },
            checker = { it },
        )
        waitFor(
            message = "edited thematic marker regains inactive presentation",
            timeout = 10.seconds,
            getter = { markFlow.isFoldCollapsedCovering(editor, editStart, editEnd) },
            checker = { it },
        )

        markFlow.save(editor, fixturePath, editedSource)
        check(
            Files.readAllBytes(fixturePath)
                .contentEquals(editedSource.toByteArray(StandardCharsets.UTF_8))
        ) {
            "thematic-break save did not persist exact edited bytes"
        }
        check(!markFlow.isDirty(editor))
        markFlow.close(editor)

        val reopened = markFlow.openMarkdown("THEMATIC-BREAKS.md")
        check(markFlow.source(reopened) == editedSource) {
            "reopened thematic-break Document differs from persisted bytes"
        }
        check(!markFlow.isDirty(reopened))
        markFlow.assertProductionProjectionAttached(reopened)
        check(markFlow.isNativeProjectionPlanReady(reopened))
        listOf("---", "___", "___").zip(thematicRanges).forEach { markerAndRange ->
            val marker = markerAndRange.first
            val range = markerAndRange.second
            val start = range.second
            val end = range.third
            check(editedSource.substring(start, end) == marker)
            check(markFlow.hasProjection(reopened, "THEMATIC_BREAK", start, end)) {
                "reopened thematic projection is missing for $marker at $start..$end"
            }
        }

        markFlow.resetToSingleCaret(reopened, tailOffset)
        waitFor(
            message = "reopened edited thematic marker restores inactive presentation",
            timeout = 10.seconds,
            getter = { markFlow.isFoldCollapsedCovering(reopened, editStart, editEnd) },
            checker = { it },
        )

        val themeSourceBefore = markFlow.source(reopened)
        val themeStampBefore = markFlow.modificationStamp(reopened)
        val initialDarkTheme = markFlow.isIdeThemeDark()
        val initialThemeId = markFlow.ideThemeId()
        val restoreTheme = markFlow.captureIdeThemeRestorer()
        try {
            markFlow.switchIdeTheme(dark = !initialDarkTheme)
            waitFor(
                message = "thematic projection remains ready after IDE theme transition",
                timeout = 20.seconds,
                getter = { markFlow.isNativeProjectionPlanReady(reopened) },
                checker = { it },
            )
            waitFor(
                message = "thematic fold survives opposite IDE theme",
                timeout = 20.seconds,
                getter = { markFlow.isFoldCollapsedCovering(reopened, editStart, editEnd) },
                checker = { it },
            )
            check(markFlow.source(reopened) == themeSourceBefore)
            check(markFlow.modificationStamp(reopened) == themeStampBefore)
            check(!markFlow.isDirty(reopened))
            markFlow.assertProductionProjectionStillAttached(reopened)
        } finally {
            if (markFlow.ideThemeId() != initialThemeId) {
                restoreTheme()
            }
        }
        waitFor(
            message = "thematic fold survives restored IDE theme",
            timeout = 20.seconds,
            getter = { markFlow.isFoldCollapsedCovering(reopened, editStart, editEnd) },
            checker = { it },
        )
        check(markFlow.source(reopened) == themeSourceBefore)
        check(markFlow.modificationStamp(reopened) == themeStampBefore)
        check(!markFlow.isDirty(reopened))
        markFlow.assertProductionProjectionStillAttached(reopened)
        markFlow.close(reopened)
    }

}

internal fun prepareThematicFixture(projectPath: Path) {
    val originalSource = listOf(
        "# Heading neighbor",
        "",
        "Heading-adjacent hard break\\",
        "heading continuation.",
        "",
        "- List hard break\\",
        "  list continuation.",
        "",
        "Paragraph hard break with spaces  ",
        "paragraph continuation.",
        "",
        "---",
        "",
        "***",
        "",
        "___",
        "",
        "Tail anchor.",
        "",
    ).joinToString("\n")
    val fixturePath = projectPath.resolve("THEMATIC-BREAKS.md")
    Files.writeString(fixturePath, originalSource, StandardCharsets.UTF_8)
}

private fun runIsolatedCoreProof(
    name: String,
    fileName: String,
    prepare: (Path) -> Unit = {},
    proof: (Driver, Path, String) -> Unit,
) {
    val sandbox = Files.createTempDirectory("markflow-core-diagnostic-")
    try {
        val project = copyOrdinaryFixture(sandbox.resolve("project"))
        prepare(project)
        val file = project.resolve(fileName)
        val source = Files.readString(file, StandardCharsets.UTF_8)
        runOrdinarySession(name, project) {
            waitForIndicators(5.minutes)
            verifyMarkdownFixtureProject(this, project)
            check(Path.of(singleProject().getBasePath()).toAbsolutePath().normalize() == project)
            proof(this, file, source)
        }
    } finally {
        sandbox.toFile().deleteRecursively()
    }
}
