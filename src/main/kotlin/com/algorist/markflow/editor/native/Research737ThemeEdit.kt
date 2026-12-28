package com.algorist.markflow.editor.native

import com.algorist.markflow.settings.MarkFlowIdeThemeService
import com.algorist.markflow.settings.MarkFlowSettingsService
import com.google.gson.GsonBuilder
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.command.WriteCommandAction
import com.intellij.openapi.editor.Editor
import com.intellij.openapi.editor.colors.EditorColors
import com.intellij.openapi.editor.colors.EditorColorsListener
import com.intellij.openapi.editor.colors.EditorColorsManager
import com.intellij.openapi.editor.colors.EditorFontType
import com.intellij.openapi.editor.ex.EditorEx
import com.intellij.openapi.editor.impl.view.IterationState
import com.intellij.openapi.editor.markup.HighlighterLayer
import com.intellij.openapi.editor.markup.HighlighterTargetArea
import com.intellij.openapi.editor.markup.RangeHighlighter
import com.intellij.openapi.editor.markup.TextAttributes
import com.intellij.openapi.fileEditor.FileDocumentManager
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.fileEditor.TextEditor
import com.intellij.openapi.project.Project
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.ui.ColorUtil
import com.intellij.util.ui.accessibility.ScreenReader
import java.awt.Color
import java.awt.Font
import java.awt.Rectangle
import java.awt.RenderingHints
import java.awt.Robot
import java.awt.Toolkit
import java.awt.image.BufferedImage
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO

/**
 * A separate research-only complement to the already qualified #737 owned-reveal proof.
 * Actual global editor color-scheme event, then one real fixture Document edit; no forced
 * refresh or caret motion after either event. Read-only pinned native effective attributes
 * and stable displayed glyphs are checked independently with fixture-local positive controls.
 * The normal canonical probe/marker gate is not substituted by this evidence.
 */
internal object Research737ThemeEdit {
    private const val TOKEN = "WavyGlyph"
    private val composed = setOf(NativeProjectionKind.EMPHASIS, NativeProjectionKind.STRONG)
    private val originalGain = Row("gain", "Outer **outer  WavyGlyph  outer** end", "BOLD", setOf(NativeProjectionKind.STRONG))
    private val editedGain = Row("gain", "Outer **outer *WavyGlyph* outer** end", "BOTH", composed)
    private val originalLoss = Row("loss", "Outer *outer **WavyGlyph** outer* end", "BOTH", composed)
    private val editedLoss = Row("loss", "Outer *outer   WavyGlyph   outer* end", "ITALIC", setOf(NativeProjectionKind.EMPHASIS))
    private val plain = Row("plain", "Plain WavyGlyph end", "PLAIN", emptySet())
    private val triple = Row("triple", "Combined ***WavyGlyph*** end", "BOTH", composed)
    private val link = Row("link", "Link [***WavyGlyph***](https://example.invalid/737) end", "BOTH", composed + NativeProjectionKind.LINK)
    private val originalRows = listOf(plain, triple, originalGain, originalLoss, link)
    private val editedRows = listOf(plain, triple, editedGain, editedLoss, link)
    private val semanticKinds = composed + NativeProjectionKind.LINK
    private val forcedStyles = linkedMapOf("BOLD" to Font.BOLD, "ITALIC" to Font.ITALIC, "BOTH" to (Font.BOLD or Font.ITALIC))

    private fun text(rows: List<Row>) = (rows.map { it.text } + "Tail caret here.").joinToString("\n\n", postfix = "\n")

    fun run(
        project: Project,
        destination: Path,
        expectJcef: Boolean,
    ) {
        check(!onEdt { ScreenReader.isActive() })
        val initial = text(originalRows)
        val edited = text(editedRows)
        val beforeSpan = originalGain.text + "\n\n" + originalLoss.text
        val afterSpan = editedGain.text + "\n\n" + editedLoss.text
        val editStart = initial.indexOf(beforeSpan)
        check(editStart >= 0 && beforeSpan.length == afterSpan.length && beforeSpan != afterSpan)
        check(initial.replaceRange(editStart, editStart + beforeSpan.length, afterSpan) == edited)
        val tail = initial.indexOf("Tail caret here.") + 2
        check(edited.indexOf("Tail caret here.") + 2 == tail)
        val countsBefore = owners()
        val temp = Files.createTempDirectory(Path.of(requireNotNull(project.basePath)), ".markflow-research-737-theme-edit-")
        val path = temp.resolve("theme-edit-composed.md")
        Files.createDirectories(destination)
        Files.writeString(path, initial, StandardCharsets.UTF_8)
        val file = requireNotNull(LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path))
        val manager = project.getService(FileEditorManager::class.java)
        val colors = EditorColorsManager.getInstance()
        val originalScheme = onEdt { colors.globalScheme }
        val originalBackground = originalScheme.defaultBackground.rgb
        val originalDark = ColorUtil.isDark(originalScheme.defaultBackground)
        val oppositeScheme =
            onEdt {
                if (originalDark) {
                    requireNotNull(colors.getScheme(EditorColorsManager.getDefaultSchemeName()))
                } else {
                    colors.allSchemes.first { ColorUtil.isDark(it.defaultBackground) }
                }
            }
        check(ColorUtil.isDark(oppositeScheme.defaultBackground) != originalDark)
        val service = onEdt { MarkFlowIdeThemeService.getInstance() }
        val received = AtomicInteger(0)
        val connection = ApplicationManager.getApplication().messageBus.connect()
        connection.subscribe(EditorColorsManager.TOPIC, EditorColorsListener { received.incrementAndGet() })
        val report =
            linkedMapOf<String, Any>(
                "schema" to "markflow-research-737/theme-edit-v1",
                "ideBuild" to ApplicationInfo.getInstance().build.asString(),
                "expectJcef" to expectJcef,
                "originalSourceSha256" to digest(initial.toByteArray(StandardCharsets.UTF_8)),
                "editedSourceSha256" to digest(edited.toByteArray(StandardCharsets.UTF_8)),
                "sourceLength" to initial.length,
                "ownersBefore" to listOf(countsBefore.first, countsBefore.second),
                "editStart" to editStart,
                "editEnd" to editStart + beforeSpan.length,
                "caret" to tail,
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
            onEdt {
                manager.setSelectedEditor(file, MarkFlowOwnedNativeFileEditorProvider.EDITOR_TYPE_ID)
                editor.caretModel.moveToOffset(tail)
                editor.selectionModel.removeSelection()
                editor.scrollingModel.scrollVertically(0)
                editor.scrollingModel.scrollHorizontally(0)
                editor.contentComponent.requestFocusInWindow()
            }
            await("visible actual editor") { selectedAndVisible(manager, file, owner) }
            val ownerCount = owners()
            check(ownerCount.first == countsBefore.first + 1 && ownerCount.second == countsBefore.second + 1)
            report["ownersOpened"] = listOf(ownerCount.first, ownerCount.second)
            val controller = onEdt { requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(editor)) }
            val initialStamp = onEdt { doc.modificationStamp }
            val initialRevision = onEdt { requireNotNull(controller.currentPlan).identity.configGeneration }
            val robot = Robot()
            val stages = mutableListOf<Map<String, Any>>()
            report["stages"] = stages

            fun assertState(
                expectedSource: String,
                stamp: Long,
                revision: Long,
                background: Int,
            ) {
                check(editor.document === doc && doc.text == expectedSource && doc.modificationStamp == stamp)
                check(editor.caretModel.offset == tail && !editor.selectionModel.hasSelection())
                check(editor.colorsScheme.defaultBackground.rgb == background)
                check(colors.globalScheme.defaultBackground.rgb == background)
                check(NativeMarkFlowProductionLifecycle.ownedController(editor) === controller)
                check(manager.getSelectedEditor(file) === owner && selectedAndVisible(manager, file, owner))
                check(owners() == ownerCount)
                check(
                    bundled.all {
                        it.editor.document === doc && it.editor !== editor &&
                            !NativeMarkFlowProductionLifecycle.hasControllerForDiagnostics(it.editor)
                    },
                )
                val plan = requireNotNull(controller.currentPlan)
                check(plan.status == ProjectionPlanStatus.READY)
                check(
                    plan.identity.source == expectedSource && plan.identity.modificationStamp == stamp &&
                        plan.identity.configGeneration == revision,
                )
                check(
                    MarkFlowSettingsService
                        .getInstance()
                        .runtimeSettings()
                        .settingsRevision
                        .toLong() == revision,
                )
            }

            fun measure(
                id: String,
                rows: List<Row>,
                source: String,
                stamp: Long,
                revision: Long,
                background: Int,
            ): Map<String, RangeHighlighter> {
                val data =
                    onEdt {
                        assertState(source, stamp, revision, background)
                        val snapshot = service.getSnapshot()
                        val expectedHex = String.format("#%06x", background and 0x00FFFFFF)
                        check(snapshot.colors["background"] == expectedHex)
                        check(snapshot.dark == ColorUtil.isDark(editor.colorsScheme.defaultBackground))
                        linkedMapOf<String, Any>(
                            "id" to id,
                            "scheme" to colors.globalScheme.name,
                            "editorBackground" to background,
                            "dark" to snapshot.dark,
                            "themeServiceBackground" to expectedHex,
                            "themeEvents" to received.get(),
                            "sourceSha256" to digest(doc.text.toByteArray(StandardCharsets.UTF_8)),
                            "sourceStamp" to stamp,
                            "configGeneration" to revision,
                            "sourceIdentity" to true,
                            "ownerIsolation" to true,
                            "caret" to editor.caretModel.offset,
                            "viewport" to bounds(Rectangle(editor.scrollingModel.visibleArea)),
                        )
                    }
                stages += data
                report["stage"] = "$id-controls"
                persist(destination, report)
                data["schemeFontControls"] = onEdt { schemeFontControls(editor, destination, id) }
                val results = mutableListOf<Map<String, Any>>()
                data["observations"] = results
                val handles = mutableMapOf<String, RangeHighlighter>()
                rows.forEachIndexed { index, row ->
                    val start = onEdt { doc.getLineStartOffset(index * 2) + row.text.indexOf(TOKEN) }
                    val end = start + TOKEN.length
                    val coverage =
                        onEdt {
                            assertState(source, stamp, revision, background)
                            check(source.substring(start, end) == TOKEN)
                            val plan = requireNotNull(controller.currentPlan)
                            val covering =
                                plan.projections.filter {
                                    it.kind in semanticKinds && start >= it.sourceRange.startOffset && end <= it.sourceRange.endOffset
                                }
                            check(covering.map { it.kind }.toSet() == row.semantic)
                            check((start until end).none(editor.foldingModel::isOffsetCollapsed))
                            val overlays = composedHandles(editor, start, end)
                            check(overlays.size == if (row.expected == "BOTH") 1 else 0) {
                                "unexpected composed highlighter at $id/${row.id}"
                            }
                            overlays.singleOrNull()?.let { handles[row.id] = it }
                            covering.map { it.kind.name }.distinct().sorted()
                        }
                    val observation =
                        observe(editor, robot, destination, report, "$id-${row.id}", start, end, row.expected, coverage) {
                            assertState(source, stamp, revision, background)
                        }.toMutableMap()
                    observation["composedOverlayCount"] = if (row.id in handles) 1 else 0
                    results += observation
                    check(observation["actual"] == row.expected) { "incorrect actual composed font: $id/${row.id}" }
                    report.remove("currentRow")
                    persist(destination, report)
                }
                return handles
            }

            report["stage"] = "initial"
            persist(destination, report)
            val first = measure("initial", originalRows, initial, initialStamp, initialRevision, originalBackground)
            check(onEdt { first.values.all { it.isValid } })
            val eventBefore = received.get()
            val changedBackground = oppositeScheme.defaultBackground.rgb
            report["stage"] = "theme-request"
            persist(destination, report)
            onEdt { colors.setGlobalScheme(oppositeScheme) }
            await("actual global color-scheme event and refreshed owned plan") {
                val plan = controller.currentPlan
                received.get() > eventBefore && colors.globalScheme.defaultBackground.rgb == changedBackground &&
                    editor.colorsScheme.defaultBackground.rgb == changedBackground &&
                    service.getSnapshot().dark != originalDark && plan != null &&
                    plan.identity.configGeneration > initialRevision &&
                    plan.identity.configGeneration ==
                    MarkFlowSettingsService
                        .getInstance()
                        .runtimeSettings()
                        .settingsRevision
                        .toLong() &&
                    plan.identity.modificationStamp == initialStamp && plan.identity.source == initial &&
                    plan.status == ProjectionPlanStatus.READY
            }
            val themedRevision = onEdt { requireNotNull(controller.currentPlan).identity.configGeneration }
            report["actualThemeEvent"] = true
            report["initialOverlaysRetiredOnTheme"] = onEdt { first.values.none { it.isValid } }
            check(report["initialOverlaysRetiredOnTheme"] == true)
            val themed = measure("theme", originalRows, initial, initialStamp, themedRevision, changedBackground)
            check(onEdt { themed.values.all { it.isValid } })
            val beforeEditEvents = received.get()
            report["stage"] = "actual-document-edit"
            persist(destination, report)
            // Real document write command in the selected installed synthetic editor, same-length
            // span with two independently changing semantic contracts. No direct planner/refresh.
            onEdt {
                assertState(initial, initialStamp, themedRevision, changedBackground)
                WriteCommandAction.runWriteCommandAction(project) {
                    doc.replaceString(editStart, editStart + beforeSpan.length, afterSpan)
                }
                check(doc.text == edited && doc.modificationStamp != initialStamp)
                check(editor.caretModel.offset == tail && !editor.selectionModel.hasSelection())
            }
            val editedStamp = onEdt { doc.modificationStamp }
            await("natural document-listener plan refresh") {
                val plan = controller.currentPlan
                plan != null && plan.status == ProjectionPlanStatus.READY && plan.identity.source == edited &&
                    plan.identity.modificationStamp == editedStamp && plan.identity.configGeneration == themedRevision
            }
            check(received.get() == beforeEditEvents)
            report["actualDocumentWriteCommand"] = true
            report["themedOverlaysRetiredOnEdit"] = onEdt { themed.values.none { it.isValid } }
            check(report["themedOverlaysRetiredOnEdit"] == true)
            val after = measure("edit", editedRows, edited, editedStamp, themedRevision, changedBackground)
            check(onEdt { after.values.all { it.isValid } })
            onEdt {
                assertState(edited, editedStamp, themedRevision, changedBackground)
                FileDocumentManager.getInstance().saveDocument(doc)
                assertState(edited, editedStamp, themedRevision, changedBackground)
            }
            check(Files.readString(path, StandardCharsets.UTF_8) == edited)
            report["savedSyntheticSourceExact"] = true
            report["stage"] = "complete"
            report["terminal"] = "OBSERVED"
            persist(destination, report)
        } finally {
            try {
                onEdt {
                    try {
                        // Only the known synthetic fixture can be saved on exceptional exit.
                        val fixtureDoc = FileDocumentManager.getInstance().getCachedDocument(file)
                        if (fixtureDoc != null && fixtureDoc.text == edited) FileDocumentManager.getInstance().saveDocument(fixtureDoc)
                        manager.closeFile(file)
                    } finally {
                        if (colors.globalScheme.name != originalScheme.name ||
                            colors.globalScheme.defaultBackground.rgb != originalBackground
                        ) {
                            colors.setGlobalScheme(originalScheme)
                        }
                    }
                }
                await("original global scheme restored") {
                    colors.globalScheme.name == originalScheme.name && colors.globalScheme.defaultBackground.rgb == originalBackground &&
                        service.getSnapshot().dark == originalDark &&
                        service.getSnapshot().colors["background"] == String.format("#%06x", originalBackground and 0x00FFFFFF)
                }
                report["globalSchemeRestored"] = true
            } finally {
                connection.disconnect()
                val countsAfter = owners()
                report["ownersAfter"] = listOf(countsAfter.first, countsAfter.second)
                report["cleanup"] = countsAfter == countsBefore && temp.toFile().deleteRecursively()
                persist(destination, report)
                check(report["cleanup"] == true)
            }
        }
    }

    private fun await(
        label: String,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (!onEdt(condition)) {
            check(System.nanoTime() < deadline) { "did not observe $label" }
            Thread.sleep(75)
        }
    }

    private fun composedHandles(
        editor: Editor,
        start: Int,
        end: Int,
    ): List<RangeHighlighter> =
        editor.markupModel.allHighlighters.filter {
            it.isValid && it.layer == HighlighterLayer.ADDITIONAL_SYNTAX + 2 && it.startOffset <= start && it.endOffset >= end &&
                it.targetArea == HighlighterTargetArea.EXACT_RANGE &&
                it.getTextAttributes(editor.colorsScheme)?.let { attrs ->
                    attrs.fontType == (Font.BOLD or Font.ITALIC) && attrs.foregroundColor == null &&
                        attrs.backgroundColor == null && attrs.effectColor == null
                } == true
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

    private data class PairPaint(
        val screen: String,
        val offscreen: String,
        val screenBounds: Rectangle,
    )

    private fun bounds(area: Rectangle) = listOf(area.x, area.y, area.width, area.height)

    // Read only, pinned research oracle: same constructor flags as LineChunk.layout.
    private fun effective(
        editor: Editor,
        start: Int,
        end: Int,
    ): Map<String, Any> {
        val doc = editor.document
        val line = doc.getLineNumber(start)
        val iterator =
            IterationState(editor as EditorEx, doc.getLineStartOffset(line), doc.getLineEndOffset(line), null, false, true, false, false)
        val segments = mutableListOf<Map<String, Any>>()
        var covered = start
        while (!iterator.atEnd()) {
            val a = maxOf(start, iterator.startOffset)
            val b = minOf(end, iterator.endOffset)
            if (a < b) {
                check(a == covered) { "font iteration gap" }
                val attrs = iterator.mergedAttributes
                val font =
                    when (attrs.fontType) {
                        Font.PLAIN -> "PLAIN"
                        Font.BOLD -> "BOLD"
                        Font.ITALIC -> "ITALIC"
                        Font.BOLD or Font.ITALIC -> "BOTH"
                        else -> "UNKNOWN"
                    }
                segments +=
                    linkedMapOf(
                        "start" to a - start,
                        "end" to b - start,
                        "font" to font,
                        "foreground" to requireNotNull(attrs.foregroundColor).rgb,
                        "effectType" to (attrs.effectType?.name ?: "NONE"),
                        "effectColor" to (attrs.effectColor?.rgb ?: "NONE"),
                    )
                covered = b
            }
            if (iterator.endOffset >= end) break
            val before = iterator.endOffset
            iterator.advance()
            check(iterator.atEnd() || iterator.endOffset > before) { "font iteration stalled" }
        }
        check(covered == end && segments.isNotEmpty()) { "incomplete actual font iteration" }
        val style = segments.map { it["font"] }.distinct().singleOrNull() ?: "MIXED"
        return linkedMapOf("font" to style, "segments" to segments)
    }

    private fun linkAuthority(
        editor: Editor,
        start: Int,
        end: Int,
        layout: Map<String, Any>,
    ): Map<String, Any> {
        val plan = requireNotNull(requireNotNull(NativeMarkFlowProductionLifecycle.ownedController(editor)).currentPlan)
        val link =
            plan.projections.single {
                it.kind == NativeProjectionKind.LINK && start >= it.sourceRange.startOffset && end <= it.sourceRange.endOffset
            }
        val range = link.contentRanges.single()
        val highlighter =
            editor.markupModel.allHighlighters.single {
                it.isValid && it.textAttributesKey == EditorColors.REFERENCE_HYPERLINK_COLOR &&
                    it.startOffset == range.startOffset && it.endOffset == range.endOffset
            }
        check(highlighter.layer == HighlighterLayer.ADDITIONAL_SYNTAX + 1)
        check(highlighter.targetArea == HighlighterTargetArea.EXACT_RANGE)
        val expected = requireNotNull(editor.colorsScheme.getAttributes(EditorColors.REFERENCE_HYPERLINK_COLOR))
        val actual = requireNotNull(highlighter.getTextAttributes(editor.colorsScheme))
        check(
            actual.foregroundColor == expected.foregroundColor && actual.effectColor == expected.effectColor &&
                actual.effectType == expected.effectType,
        )
        val foreground = requireNotNull(expected.foregroundColor).rgb
        val effectType = expected.effectType?.name ?: "NONE"
        val effectColor = expected.effectColor?.rgb ?: "NONE"
        val segments = (layout["segments"] as List<*>).map { it as Map<*, *> }
        check(segments.all { it["foreground"] == foreground })
        if (expected.effectColor != null) {
            check(segments.all { it["effectType"] == effectType && it["effectColor"] == effectColor })
        }
        return linkedMapOf(
            "referenceHyperlinkKey" to true,
            "layer" to highlighter.layer,
            "exactRange" to true,
            "range" to listOf(range.startOffset, range.endOffset),
            "foreground" to foreground,
            "effectType" to effectType,
            "effectColor" to effectColor,
        )
    }

    private fun schemeFontControls(
        editor: Editor,
        destination: Path,
        stage: String,
    ): Map<String, Any> {
        val controls = linkedMapOf<String, Any>()
        for ((style, type) in listOf(
            "PLAIN" to EditorFontType.PLAIN,
            "BOLD" to EditorFontType.BOLD,
            "ITALIC" to EditorFontType.ITALIC,
            "BOTH" to EditorFontType.BOLD_ITALIC,
        )) {
            val font = editor.colorsScheme.getFont(type)
            val image = BufferedImage(320, 80, BufferedImage.TYPE_INT_RGB)
            val g = image.createGraphics()
            try {
                g.color = Color.WHITE
                g.fillRect(0, 0, image.width, image.height)
                g.color = Color.BLACK
                g.font = font
                g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON)
                g.drawString(TOKEN, 10, 45)
            } finally {
                g.dispose()
            }
            val pixels = image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
            check(pixels.any { it != pixels[0] }) { "empty independent scheme font raster: $style" }
            val sha = writeImage(destination, "$stage-awt-$style", image)
            controls[style] =
                linkedMapOf(
                    "fontName" to font.fontName,
                    "family" to font.family,
                    "javaStyle" to font.style,
                    "size" to font.size2D,
                    "canDisplay" to (font.canDisplayUpTo(TOKEN) == -1),
                    "sha256" to sha,
                )
        }
        return controls
    }

    private fun observe(
        editor: Editor,
        robot: Robot,
        destination: Path,
        report: MutableMap<String, Any>,
        id: String,
        start: Int,
        end: Int,
        expected: String,
        semantic: List<String>,
        invariant: () -> Unit,
    ): Map<String, Any> {
        val area =
            onEdt {
                invariant()
                paintArea(editor, start, end)
            }
        val record =
            linkedMapOf<String, Any>(
                "id" to id,
                "expected" to expected,
                "semantic" to semantic,
                "bounds" to bounds(area),
                "classifier" to "EXACT_DISPLAYED_NATIVE_PAINT_AND_LAYOUT",
            )
        report["currentRow"] = record

        fun phase(name: String) {
            report["stage"] = "$id-$name"
            persist(destination, report)
        }

        fun image(name: String): PairPaint {
            phase(name)
            val result = capture(editor, robot, destination, "$id-$name", area)
            val actualBounds = bounds(result.screenBounds)
            val priorBounds = record["screenBounds"]
            if (priorBounds ==
                null
            ) {
                record["screenBounds"] = actualBounds
            } else {
                check(priorBounds == actualBounds) { "displayed crop moved: $id" }
            }
            onEdt { invariant() }
            return result
        }
        val naturalEffective = onEdt { effective(editor, start, end) }
        record["naturalEffective"] = naturalEffective
        if ("LINK" in semantic) {
            record["linkAuthority"] = onEdt { linkAuthority(editor, start, end, naturalEffective) }
        }
        val natural = image("natural")
        record["natural"] = natural.screen
        record["naturalOffscreen"] = natural.offscreen

        // On the known plain row, prove that the selected onscreen crop responds to a
        // fixture-local actual markup attribute even before font-style classification.
        if (id.endsWith("-plain")) {
            val original = (naturalEffective["segments"] as List<*>).map { (it as Map<*, *>)["foreground"] }.toSet()
            val color = if (Color.MAGENTA.rgb in original) Color.CYAN else Color.MAGENTA
            val h =
                onEdt {
                    editor.markupModel.addRangeHighlighter(
                        start,
                        end,
                        HighlighterLayer.ADDITIONAL_SYNTAX + 3,
                        TextAttributes().apply { foregroundColor = color },
                        HighlighterTargetArea.EXACT_RANGE,
                    )
                }
            try {
                val forced =
                    onEdt {
                        check(h.isValid && h.getTextAttributes(editor.colorsScheme)?.foregroundColor == color)
                        effective(editor, start, end)
                    }
                record["colorEffective"] = forced
                check(
                    (forced["segments"] as List<*>).all { (it as Map<*, *>)["foreground"] == color.rgb },
                ) { "foreground control not effective" }
                val rgb = image("color-control")
                record["colorControl"] = linkedMapOf("screen" to rgb.screen, "offscreen" to rgb.offscreen, "rgb" to color.rgb)
                phase("color-checked")
                check(rgb.screen != natural.screen) { "actual displayed foreground control did not change" }
            } finally {
                onEdt { if (h.isValid) editor.markupModel.removeHighlighter(h) }
            }
            val restoredColor = image("color-restored")
            record["colorRestored"] = linkedMapOf("screen" to restoredColor.screen, "offscreen" to restoredColor.offscreen)
            phase("color-restored-checked")
            check(restoredColor.screen == natural.screen) { "foreground control restoration changed native displayed glyphs" }
        }
        val controls = linkedMapOf<String, String>()
        val controlsOffscreen = linkedMapOf<String, String>()
        val controlsEffective = linkedMapOf<String, Any>()
        val controlsHighlighter = linkedMapOf<String, Int>()
        record["controlsHighlighter"] = controlsHighlighter
        record["controls"] = controls
        record["controlsOffscreen"] = controlsOffscreen
        record["controlsEffective"] = controlsEffective
        for ((label, font) in forcedStyles) {
            phase("$label-install")
            val h =
                onEdt {
                    editor.markupModel.addRangeHighlighter(
                        start,
                        end,
                        HighlighterLayer.ADDITIONAL_SYNTAX + 3,
                        TextAttributes().apply { fontType = font },
                        HighlighterTargetArea.EXACT_RANGE,
                    )
                }
            try {
                val forced =
                    onEdt {
                        check(h.isValid)
                        val actualFont = h.getTextAttributes(editor.colorsScheme)?.fontType
                        check(actualFont == font) { "forced highlighter attribute missing" }
                        controlsHighlighter[label] = actualFont
                        effective(editor, start, end)
                    }
                controlsEffective[label] = forced
                phase("$label-effective")
                check(forced["font"] == label) { "forced effective layout style mismatch for $id/$label" }
                val paint = image(label)
                controls[label] = paint.screen
                controlsOffscreen[label] = paint.offscreen
                phase("$label-captured")
            } finally {
                onEdt { if (h.isValid) editor.markupModel.removeHighlighter(h) }
            }
        }
        val stable = image("restored")
        record["restored"] = stable.screen
        record["restoredOffscreen"] = stable.offscreen
        record["restoredEffective"] = onEdt { effective(editor, start, end) }
        phase("classification")
        check(natural.screen == stable.screen) { "unmodified displayed glyph paint not stable after probes: $id" }
        check(naturalEffective == record["restoredEffective"]) { "effective layout not restored: $id" }
        check(controls.values.toSet().size == controls.size) { "actual displayed font calibration is visually ambiguous: $id" }
        val matches = controls.filterValues { it == natural.screen }.keys
        val actual = matches.singleOrNull() ?: if (id.endsWith("-plain") && matches.isEmpty()) "PLAIN" else "UNCLASSIFIED"
        record["actual"] = actual
        phase("classified")
        check(actual == naturalEffective["font"]) { "displayed glyph classification disagrees with actual layout: $id" }
        return record
    }

    private fun capture(
        editor: Editor,
        robot: Robot,
        destination: Path,
        name: String,
        area: Rectangle,
    ): PairPaint {
        check(!ApplicationManager.getApplication().isDispatchThread)

        fun screen(): Pair<Rectangle, BufferedImage> {
            val screenArea =
                onEdt {
                    val component = editor.contentComponent
                    check(component.isShowing && editor.scrollingModel.visibleArea.contains(area))
                    val pos = component.locationOnScreen
                    component.paintImmediately(area)
                    Rectangle(pos.x + area.x, pos.y + area.y, area.width, area.height)
                }
            Toolkit.getDefaultToolkit().sync()
            val image = robot.createScreenCapture(screenArea).also { check(it.width == area.width && it.height == area.height) }
            return screenArea to image
        }
        val (firstBounds, first) = screen()
        val (secondBounds, second) = screen()
        check(firstBounds == secondBounds) { "displayed crop moved during stable capture: $name" }
        val pixels = first.getRGB(0, 0, area.width, area.height, null, 0, area.width)
        check(pixels.any { it != pixels[0] }) { "empty displayed native content: $name" }
        check(pixels.contentEquals(second.getRGB(0, 0, area.width, area.height, null, 0, area.width))) {
            "displayed screen capture unstable: $name"
        }
        val screenSha = writeImage(destination, name, first)
        val offscreen = onEdt { paint(editor, destination, "$name-offscreen", area) }
        return PairPaint(screenSha, offscreen, firstBounds)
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
        return writeImage(destination, name, image)
    }

    private fun writeImage(
        destination: Path,
        name: String,
        image: BufferedImage,
    ): String {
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
