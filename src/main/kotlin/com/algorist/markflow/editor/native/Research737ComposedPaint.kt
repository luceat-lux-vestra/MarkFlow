package com.algorist.markflow.editor.native

import com.google.gson.GsonBuilder
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.util.ui.accessibility.ScreenReader
import java.awt.Font
import java.awt.Rectangle
import java.awt.image.BufferedImage
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO

/**
 * Research-only installed-editor discriminator on the pinned SDK.
 * Actual Swing editor content paint versus the same line with one temporary,
 * fixture-owned, non-PLAIN native font highlighter. No renderer or product edits.
 * A distinct, stable calibration is mandatory before any style classification.
 */
internal object Research737ComposedPaint {
    private const val TOKEN = "WavyGlyph"
    private val rows =
        listOf(
            Row("plain", "Plain WavyGlyph end", "PLAIN", emptySet()),
            Row("italic", "Italic *WavyGlyph* end", "ITALIC", setOf(NativeProjectionKind.EMPHASIS)),
            Row("bold", "Bold **WavyGlyph** end", "BOLD", setOf(NativeProjectionKind.STRONG)),
            Row(
                "triple",
                "Combined ***WavyGlyph*** end",
                "BOTH",
                setOf(NativeProjectionKind.EMPHASIS, NativeProjectionKind.STRONG),
            ),
            Row(
                "strong-outer",
                "Outer **outer *WavyGlyph* outer** end",
                "BOTH",
                setOf(NativeProjectionKind.EMPHASIS, NativeProjectionKind.STRONG),
            ),
            Row(
                "emphasis-outer",
                "Outer *outer **WavyGlyph** outer* end",
                "BOTH",
                setOf(NativeProjectionKind.EMPHASIS, NativeProjectionKind.STRONG),
            ),
            Row(
                "link",
                "Link [***WavyGlyph***](https://example.invalid/737) end",
                "BOTH",
                setOf(NativeProjectionKind.EMPHASIS, NativeProjectionKind.STRONG, NativeProjectionKind.LINK),
            ),
        )
    private val source = (rows.map { it.text } + "Tail caret here.").joinToString("\n\n", postfix = "\n")
    private val semanticKinds = setOf(NativeProjectionKind.EMPHASIS, NativeProjectionKind.STRONG, NativeProjectionKind.LINK)
    private val forcedStyles = linkedMapOf("BOLD" to Font.BOLD, "ITALIC" to Font.ITALIC, "BOTH" to (Font.BOLD or Font.ITALIC))

    fun run(
        project: Project,
        destination: Path,
        expectJcef: Boolean,
    ) {
        check(!onEdt { ScreenReader.isActive() })
        val countsBefore = owners()
        val base = requireNotNull(project.basePath)
        val temp = Files.createTempDirectory(Path.of(base), ".markflow-research-737-")
        val path = temp.resolve("composed-style.md")
        Files.createDirectories(destination)
        Files.writeString(path, source, StandardCharsets.UTF_8)
        val file = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
        val manager = project.getService(FileEditorManager::class.java)
        val report =
            linkedMapOf<String, Any>(
                "schema" to "markflow-research-737/v1",
                "ideBuild" to ApplicationInfo.getInstance().build.asString(),
                "expectJcef" to expectJcef,
                "sourceSha256" to digest(source.toByteArray(StandardCharsets.UTF_8)),
                "sourceLength" to source.length,
                "ownersBefore" to listOf(countsBefore.first, countsBefore.second),
            )
        try {
            val editorList =
                onEdt {
                    manager.openFile(file, false)
                    manager.getEditors(file).toList()
                }
            val owner = editorList.filterIsInstance<MarkFlowOwnedNativeFileEditor>().single()
            val bundled = editorList.filterIsInstance<TextEditor>().filter { it !== owner }
            val doc = onEdt { requireNotNull(FileDocumentManager.getInstance().getDocument(file)) }
            val editor = owner.editor
            check(bundled.isNotEmpty())
            val tail = source.indexOf("Tail caret here.") + 2
            onEdt {
                manager.setSelectedEditor(file, MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID)
                editor.caretModel.moveToOffset(tail)
                editor.selectionModel.removeSelection()
                editor.scrollingModel.scrollVertically(0)
                editor.scrollingModel.scrollHorizontally(0)
                editor.contentComponent.requestFocusInWindow()
            }
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            var ready = onEdt { selectedAndVisible(manager, file, owner) }
            while (!ready && System.nanoTime() < deadline) {
                Thread.sleep(75)
                ready = onEdt { selectedAndVisible(manager, file, owner) }
            }
            check(ready) { "research editor not selected, laid out and visible" }

            onEdt {
                val stamp = doc.modificationStamp
                val scheme = editor.colorsScheme
                val viewport = Rectangle(editor.scrollingModel.visibleArea)
                val controller = requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(editor))
                check(controller.currentPlan?.status == ProjectionPlanStatus.READY)
                check(editor.document === doc && doc.text == source)
                check(
                    bundled.all {
                        it.editor.document === doc && it.editor !== editor &&
                            !NativeMarkFlowProductionLifecycle.hasControllerForDiagnostics(it.editor)
                    },
                )
                check(manager.getSelectedEditor(file) === owner)
                check(editor.caretModel.offset == tail && !editor.selectionModel.hasSelection())
                val ownedCount = owners()
                check(ownedCount.first == countsBefore.first + 1 && ownedCount.second == countsBefore.second + 1)
                report["sourceStampBefore"] = stamp
                report["ownersOpened"] = listOf(ownedCount.first, ownedCount.second)
                report["sourceIdentity"] = true
                report["ownerIsolation"] = true
                report["viewport"] = listOf(viewport.x, viewport.y, viewport.width, viewport.height)
                report["scheme"] = scheme.name
                val observed = mutableListOf<Map<String, Any>>()
                report["observations"] = observed

                rows.forEachIndexed { index, row ->
                    val start = doc.getLineStartOffset(index * 2) + row.text.indexOf(TOKEN)
                    val end = start + TOKEN.length
                    check(source.substring(start, end) == TOKEN)
                    val plan = requireNotNull(controller.currentPlan)
                    check(plan.identity.source == source && plan.status == ProjectionPlanStatus.READY)
                    val covering =
                        plan.projections.filter { projection ->
                            projection.kind in semanticKinds &&
                                start >= projection.sourceRange.startOffset && end <= projection.sourceRange.endOffset
                        }
                    check(covering.map { it.kind }.toSet() == row.semantic) {
                        "missing parser-proven semantic coverage for ${row.id}"
                    }
                    check((start until end).none(editor.foldingModel::isOffsetCollapsed))
                    val record = observe(editor, destination, row.id, start, end, row.expected)
                    observed += record + ("semantic" to covering.map { it.kind.name }.distinct().sorted())
                    check(doc.text == source && doc.modificationStamp == stamp)
                    check(editor.caretModel.offset == tail && !editor.selectionModel.hasSelection())
                    check(editor.colorsScheme === scheme && editor.scrollingModel.visibleArea == viewport)
                    check(owners() == ownedCount && manager.getSelectedEditor(file) === owner)
                    persist(destination, report)
                }

                // The composed glyph must reveal all of its parser-owned delimiter folds
                // with caret activity and return to the same independently calibrated
                // inactive paint when the caret leaves. No source mutation is authorized.
                val row = rows.single { it.id == "triple" }
                val start = source.indexOf(row.text) + row.text.indexOf(TOKEN)
                val end = start + TOKEN.length
                val current = requireNotNull(controller.currentPlan)
                val projected =
                    current.projections.filter {
                        it.kind in row.semantic && start >= it.sourceRange.startOffset && end <= it.sourceRange.endOffset
                    }
                val delimiterOffsets =
                    projected
                        .flatMap { it.syntaxRanges }
                        .flatMap {
                            (it.startOffset until it.endOffset).toList()
                        }.distinct()
                check(delimiterOffsets.isNotEmpty())
                check(delimiterOffsets.all(editor.foldingModel::isOffsetCollapsed)) { "inactive delimiters not concealed" }
                editor.caretModel.moveToOffset(start + 2)
                check(delimiterOffsets.none(editor.foldingModel::isOffsetCollapsed)) { "active caret did not reveal syntax" }
                check(doc.text == source && doc.modificationStamp == stamp && editor.caretModel.offset == start + 2)
                val activeArea = paintArea(editor, start, end)
                report["activeReveal"] =
                    linkedMapOf(
                        "sha256" to paint(editor, destination, "triple-active", activeArea),
                        "bounds" to listOf(activeArea.x, activeArea.y, activeArea.width, activeArea.height),
                        "visibleDelimiterOffsets" to delimiterOffsets.sorted(),
                    )
                editor.caretModel.moveToOffset(tail)
                check(delimiterOffsets.all(editor.foldingModel::isOffsetCollapsed))
                val restored = observe(editor, destination, "triple-restored", start, end, row.expected)
                val first = observed.single { it["id"] == "triple" }
                check(first["natural"] == restored["natural"]) { "restored inactive paint changed after caret reveal" }
                check(first["actual"] == restored["actual"] && first["controls"] == restored["controls"])
                observed += restored + ("semantic" to projected.map { it.kind.name }.distinct().sorted())
                check(doc.text == source && doc.modificationStamp == stamp && editor.caretModel.offset == tail)
                check(owners() == ownedCount && bundled.all { !NativeMarkFlowProductionLifecycle.hasControllerForDiagnostics(it.editor) })
                report["sourceStampAfter"] = doc.modificationStamp
                report["exactCaretRevealRestore"] = true
                report["terminal"] = "OBSERVED"
                persist(destination, report)
            }
        } finally {
            onEdt { manager.closeFile(file) }
            val countsAfter = owners()
            check(countsAfter == countsBefore) { "research fixture owner counts not restored" }
            check(temp.toFile().deleteRecursively()) { "research fixture directory cleanup failed" }
            report["ownersAfter"] = listOf(countsAfter.first, countsAfter.second)
            report["cleanup"] = true
            persist(destination, report)
        }
    }

    private fun selectedAndVisible(
        manager: FileEditorManager,
        file: com.intellij.openapi.vfs.VirtualFile,
        owner: MarkFlowOwnedNativeFileEditor,
    ): Boolean {
        val editor = owner.editor
        return manager.getSelectedEditor(file) === owner && editor.contentComponent.isShowing &&
            editor.contentComponent.width > 0 && editor.scrollingModel.visibleArea.width > 0 &&
            editor.scrollingModel.visibleArea.height > 0 && !editor.isDisposed
    }

    private fun observe(
        editor: Editor,
        destination: Path,
        id: String,
        start: Int,
        end: Int,
        expected: String,
    ): Map<String, Any> {
        val area = paintArea(editor, start, end)
        val natural = paint(editor, destination, "$id-natural", area)
        val controls =
            forcedStyles.mapValues { (label, font) ->
                val h =
                    editor.markupModel.addRangeHighlighter(
                        start,
                        end,
                        HighlighterLayer.ADDITIONAL_SYNTAX + 2,
                        TextAttributes().apply { fontType = font },
                        HighlighterTargetArea.EXACT_RANGE,
                    )
                try {
                    check(h.isValid)
                    paint(editor, destination, "$id-$label", area)
                } finally {
                    if (h.isValid) editor.markupModel.removeHighlighter(h)
                }
            }
        val stable = paint(editor, destination, "$id-restored", area)
        check(natural == stable) { "unmodified glyph repaint not stable after probes: $id" }
        check(controls.values.toSet().size == controls.size) { "font calibration is visually ambiguous: $id" }
        val matches = controls.filterValues { it == natural }.keys
        val actual = matches.singleOrNull() ?: if (id == "plain" && matches.isEmpty()) "PLAIN" else "UNCLASSIFIED"
        return linkedMapOf(
            "id" to id,
            "expected" to expected,
            "actual" to actual,
            "natural" to natural,
            "controls" to controls,
            "restored" to stable,
            "bounds" to listOf(area.x, area.y, area.width, area.height),
            "classifier" to "EXACT_NATIVE_CONTENT_PAINT",
        )
    }

    private fun paintArea(
        editor: Editor,
        start: Int,
        end: Int,
    ): Rectangle {
        val line = editor.offsetToVisualPosition(start).line
        check(editor.offsetToVisualPosition(end).line == line) { "token wraps" }
        val y = editor.visualLineToY(line)
        val view = editor.scrollingModel.visibleArea
        val area = Rectangle(view.x, y, view.width.coerceAtMost(1200), editor.lineHeight)
        check(area.width in 1..1200 && area.height in 1..96)
        check(view.contains(area)) { "glyph row outside visible viewport" }
        check(editor.offsetToXY(end).x < area.x + area.width)
        check(editor.offsetToXY(start).x >= area.x)
        return area
    }

    private fun paint(
        editor: Editor,
        destination: Path,
        name: String,
        area: Rectangle,
    ): String {
        val component = editor.contentComponent
        check(area.x >= 0 && area.y >= 0 && area.x + area.width <= component.width && area.y + area.height <= component.height)
        val image = BufferedImage(area.width, area.height, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            graphics.translate(-area.x, -area.y)
            graphics.clip = area
            component.paint(graphics)
        } finally {
            graphics.dispose()
        }
        val pixels = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
        check(pixels.any { it != pixels[0] }) { "empty native content paint: $name" }
        val path = destination.resolve("$name.png")
        check(ImageIO.write(image, "png", path.toFile()))
        return digest(Files.readAllBytes(path))
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun owners() =
        onEdt {
            MarkFlowOwnedNativeFileEditor.liveEditorCountForDiagnostics to
                MarkFlowOwnedNativeFileEditor.livePresentationOwnerCountForDiagnostics
        }

    private fun persist(
        destination: Path,
        values: Map<String, Any>,
    ) {
        Files.writeString(destination.resolve("observation.json"), GsonBuilder().setPrettyPrinting().create().toJson(values))
    }

    private fun <T> onEdt(block: () -> T): T {
        if (ApplicationManager.getApplication().isDispatchThread) return block()
        var result: Result<T>? = null
        ApplicationManager.getApplication().invokeAndWait { result = runCatching(block) }
        return requireNotNull(result).getOrThrow()
    }

    private data class Row(
        val id: String,
        val text: String,
        val expected: String,
        val semantic: Set<NativeProjectionKind>,
    )
}
