package com.algorist.markflow.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.sdk.waitFor
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

class MarkFlowStarterTableTest {
    @Test
    fun revealsNativeTableByMouseAndProvesPasteUndoRedoAndPersistedReopen() {
        runIsolatedOrdinaryProof("markflow-starter-driver-table", "README.md") { driver, fixturePath, source ->
            proveInOpenProject(driver, fixturePath, source)
        }
    }

    internal fun proveInOpenProject(driver: Driver, fixturePath: Path, expectedSource: String) {
        check(Files.readAllBytes(fixturePath).contentEquals(expectedSource.toByteArray(StandardCharsets.UTF_8))) {
            "fixture source changed before table proof"
        }

        val tableSource = "| Table key | Table value |\n| --- | --- |\n| alpha | table-edit |"
        val tableStart = expectedSource.indexOf(tableSource)
        check(tableStart >= 0 && expectedSource.lastIndexOf(tableSource) == tableStart) {
            "deterministic table fixture must contain exactly one supported GFM table"
        }
        // For this leading-pipe GFM syntax the JetBrains CELL source range starts immediately after
        // the leading `|`. The unit parser/model contract pins that boundary independently of this
        // Driver acceptance test.
        val firstCellSourceBoundary = tableStart + 1
        val editTarget = "table-edit"
        val editStart = expectedSource.indexOf(editTarget, tableStart)
        check(editStart >= tableStart) { "deterministic table edit target is missing" }
        val editedText = "table-edited"
        val expectedEditedSource = expectedSource.replaceRange(
            editStart,
            editStart + editTarget.length,
            editedText,
        )
        val pastedMarkdown = "**table-paste**"
        val expectedPastedSource = expectedSource.replaceRange(
            editStart,
            editStart + editTarget.length,
            pastedMarkdown,
        )

        val markFlow = MarkFlowIdeDriver(driver)
        val editor = markFlow.openMarkdown("README.md")
        check(markFlow.source(editor) == expectedSource) {
            "opened native editor Document differs from deterministic table fixture source"
        }
        check(!markFlow.isDirty(editor)) {
            "opening the table fixture must not dirty the authoritative Document"
        }

        // Keep the primary caret outside the table before observing the production-owned
        // projection. The table must therefore start in its inactive rich presentation.
        markFlow.clickText(editor, "deterministic")
        val sourceBeforeReveal = markFlow.source(editor)
        val stampBeforeReveal = markFlow.modificationStamp(editor)

        markFlow.assertProductionProjectionAttached(editor)
        try {
            check(markFlow.isNativeProjectionAttached(editor)) {
                "production native MarkFlow projection is not attached for table acceptance"
            }
            check(markFlow.isNativeProjectionPlanReady(editor)) {
                "native table projection plan is not READY"
            }
            waitFor(
                message = "inactive supported GFM table owns the platform-safe fold partition and block inlay",
                timeout = 10.seconds,
                getter = {
                    Triple(
                        markFlow.tableModels(editor),
                        markFlow.tableOwnedInlays(editor),
                        markFlow.tableOwnedFolds(editor),
                    )
                },
                checker = { it.first == 1 && it.second == 1 && it.third == 2 },
            )
            check(markFlow.source(editor) == sourceBeforeReveal) {
                "inactive table presentation changed authoritative Markdown source"
            }
            check(markFlow.modificationStamp(editor) == stampBeforeReveal) {
                "inactive table presentation changed the authoritative Document modification stamp"
            }
            check(!markFlow.isDirty(editor)) {
                "inactive table presentation dirtied the authoritative Document"
            }

            val mouseRevealsBefore = markFlow.tableMouseReveals(editor)
            markFlow.clickNativeTableInlay(editor)
            waitFor(
                message = "normal mouse click reveals the exact table source",
                timeout = 10.seconds,
                getter = {
                    Triple(
                        markFlow.tableOwnedInlays(editor),
                        markFlow.tableOwnedFolds(editor),
                        markFlow.tableMouseReveals(editor),
                    )
                },
                checker = { inlaysFoldsReveals ->
                    val inlays = inlaysFoldsReveals.first
                    val folds = inlaysFoldsReveals.second
                    val reveals = inlaysFoldsReveals.third
                    inlays == 0 && folds == 0 && reveals == mouseRevealsBefore + 1
                },
            )
            check(markFlow.primaryCaretOffset(editor) == firstCellSourceBoundary) {
                "native table mouse reveal did not place the caret at the parser-proven first-cell source boundary"
            }
            check(markFlow.source(editor) == sourceBeforeReveal) {
                "mouse table reveal changed authoritative Markdown source"
            }
            check(markFlow.modificationStamp(editor) == stampBeforeReveal) {
                "mouse table reveal changed the authoritative Document modification stamp"
            }
            check(!markFlow.isDirty(editor)) {
                "mouse table reveal dirtied the authoritative Document"
            }

            try {
                markFlow.selectRangeWithKeyboard(editor, editStart, editTarget.length)
                markFlow.seedMarkdownClipboard(pastedMarkdown, "table-paste-plain")
                markFlow.paste(editor)
                waitFor(
                    message = "Markdown paste inside the revealed table mutates only the selected cell span",
                    timeout = 10.seconds,
                    getter = { markFlow.source(editor) },
                    checker = { source -> source == expectedPastedSource },
                )
                check(markFlow.isDirty(editor)) {
                    "real table paste must dirty the authoritative Document"
                }
                markFlow.undo(editor)
                waitFor(
                    message = "Undo after table paste restores exact original table source",
                    timeout = 10.seconds,
                    getter = { markFlow.source(editor) },
                    checker = { source -> source == expectedSource },
                )
            } finally {
                markFlow.clearClipboard()
            }

            markFlow.selectRangeWithKeyboard(editor, editStart, editTarget.length)
            markFlow.typeText(editor, editedText)
            waitFor(
                message = "real keyboard edit changes only the revealed table target span",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedEditedSource },
            )
            check(markFlow.isDirty(editor)) {
                "real table source edit must dirty the authoritative Document"
            }

            markFlow.undo(editor)
            waitFor(
                message = "Undo restores exact original table source",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedSource },
            )
            markFlow.redo(editor)
            waitFor(
                message = "Redo restores exact source-local table edit",
                timeout = 10.seconds,
                getter = { markFlow.source(editor) },
                checker = { source -> source == expectedEditedSource },
            )

            markFlow.clickText(editor, "deterministic")
            waitFor(
                message = "moving the caret away restores inactive table presentation",
                timeout = 10.seconds,
                getter = { markFlow.tableOwnedInlays(editor) to markFlow.tableOwnedFolds(editor) },
                checker = { it.first == 1 && it.second == 2 },
            )
        } finally {
            markFlow.assertProductionProjectionStillAttached(editor)
        }

        check(markFlow.source(editor) == expectedEditedSource) {
            "table acceptance proof lost the exact source-local edit before persistence"
        }
        check(Files.readAllBytes(fixturePath).contentEquals(expectedSource.toByteArray(StandardCharsets.UTF_8))) {
            "unsaved table edit changed fixture bytes before explicit save"
        }

        markFlow.save(editor, fixturePath, expectedEditedSource)
        check(!markFlow.isDirty(editor)) {
            "explicit SaveAll after table edit must clear platform dirty tracking"
        }
        check(
            Files.readAllBytes(fixturePath)
                .contentEquals(expectedEditedSource.toByteArray(StandardCharsets.UTF_8))
        ) {
            "saved table edit bytes differ from the exact authoritative Document"
        }

        markFlow.close(editor)
        val reopened = markFlow.openMarkdown("README.md")
        check(markFlow.source(reopened) == expectedEditedSource) {
            "close/reopen did not restore the exact persisted table edit"
        }
        check(!markFlow.isDirty(reopened)) {
            "reopened persisted table edit must start clean"
        }
        markFlow.clickText(reopened, "deterministic")
        waitFor(
            message = "reopened persisted table regains inactive native presentation",
            timeout = 10.seconds,
            getter = { markFlow.tableOwnedInlays(reopened) to markFlow.tableOwnedFolds(reopened) },
            checker = { it.first == 1 && it.second == 2 },
        )
        check(markFlow.source(reopened) == expectedEditedSource) {
            "reopened inactive table presentation changed persisted source"
        }
        markFlow.close(reopened)
    }
}
