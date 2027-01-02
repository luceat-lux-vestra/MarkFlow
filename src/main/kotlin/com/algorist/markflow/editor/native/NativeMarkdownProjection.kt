package com.algorist.markflow.editor.native

import com.intellij.openapi.application.ReadAction
import com.intellij.openapi.editor.Document
import com.intellij.openapi.progress.ProcessCanceledException
import org.intellij.markdown.IElementType
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.MarkdownTokenTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.ast.getTextInNode
import org.intellij.markdown.flavours.gfm.GFMElementTypes
import org.intellij.markdown.flavours.gfm.GFMTokenTypes
import org.intellij.markdown.parser.LinkMap
import org.intellij.plugins.markdown.lang.parser.MarkdownParserManager

/** Immutable identity for one projection input generation. */
internal data class ProjectionSourceIdentity(
    val modificationStamp: Long,
    val source: String,
    val configGeneration: Long,
) {
    // Remembered immutable Document CharSequence snapshot (DocumentImpl.getImmutableCharSequence
    // returns an immutable snapshot in idea/263.7307.200). Enables O(1) reference equality on the
    // hot path while keeping exact char-by-char verification whenever the reference differs.
    @Volatile
    private var capturedCharSequence: CharSequence? = null

    internal fun withCapturedCharSequence(chars: CharSequence): ProjectionSourceIdentity = apply {
        capturedCharSequence = chars
    }

    internal fun matchesDocument(
        document: Document,
        currentConfigGeneration: Long = configGeneration,
    ): Boolean {
        if (currentConfigGeneration != configGeneration) return false
        if (document.modificationStamp != modificationStamp) return false
        val currentChars = document.immutableCharSequence
        if (currentChars.length != source.length) return false
        if (capturedCharSequence === currentChars) return true
        if (!charSequenceEquals(currentChars, source)) return false
        capturedCharSequence = currentChars
        return true
    }
}

/** Immutable input captured atomically from the authoritative IntelliJ [Document]. */
internal data class ProjectionSnapshot(
    val identity: ProjectionSourceIdentity,
) {
    val source: String
        get() = identity.source

    companion object {
        fun capture(document: Document, configGeneration: Long): ProjectionSnapshot =
            ReadAction.computeBlocking<ProjectionSnapshot, RuntimeException> {
                val chars = document.immutableCharSequence
                ProjectionSnapshot(
                    ProjectionSourceIdentity(
                        modificationStamp = document.modificationStamp,
                        source = chars.toString(),
                        configGeneration = configGeneration,
                    ).withCapturedCharSequence(chars)
                )
            }
    }
}

internal fun charSequenceEquals(first: CharSequence, second: CharSequence): Boolean {
    if (first === second) return true
    val length = first.length
    if (length != second.length) return false
    for (i in 0 until length) {
        if (first[i] != second[i]) return false
    }
    return true
}

/**
 * Verifies source neutrality around derived presentation mutations without allocating a full
 * Document `String` copy on every element.
 */
internal class NativeDocumentNeutralityGuard(
    private val document: Document,
) {
    private val stampBefore: Long = document.modificationStamp
    private val charsBefore: CharSequence = document.immutableCharSequence

    fun verifyUnchanged(subject: String) {
        check(document.modificationStamp == stampBefore) {
            "$subject changed the authoritative Document modification stamp"
        }
        val charsAfter = document.immutableCharSequence
        check(charsAfter === charsBefore || charSequenceEquals(charsAfter, charsBefore)) {
            "$subject changed the authoritative Document source"
        }
    }
}

internal data class ProjectionRange(
    val startOffset: Int,
    val endOffset: Int,
) {
    init {
        require(startOffset >= 0) { "projection range start must be non-negative" }
        require(endOffset > startOffset) { "projection range must be non-empty" }
    }

    fun isInside(source: String): Boolean = endOffset <= source.length

    fun intersects(start: Int, end: Int): Boolean = start < endOffset && end > startOffset

    /** Parser/document ranges are half-open: [startOffset, endOffset). */
    fun contains(offset: Int): Boolean = offset in startOffset until endOffset

    /**
     * Presentation reveal is intentionally boundary-inclusive. A caret immediately before/after a
     * concealed delimiter must not sit against a hidden fold and be pushed by editor folding.
     * Semantic/parser containment remains [contains]'s half-open contract.
     */
    fun touches(offset: Int): Boolean = offset in startOffset..endOffset
}

internal enum class NativeProjectionKind {
    PARAGRAPH,
    HEADING,
    EMPHASIS,
    STRONG,
    STRIKETHROUGH,
    LINK,
    FOOTNOTE_REFERENCE,
    REFERENCE_DEFINITION,
    FOOTNOTE_DEFINITION,
    UNORDERED_LIST,
    ORDERED_LIST,
    LIST_ITEM,
    BLOCK_QUOTE,
    INLINE_CODE,
    CODE_FENCE,
    CODE_BLOCK,
    HARD_LINE_BREAK,
    THEMATIC_BREAK,
    TABLE,
    TABLE_HEADER,
    TABLE_ROW,
}

internal data class NativeReferenceDefinitionRanges(
    val label: ProjectionRange,
    val destination: ProjectionRange,
    val title: ProjectionRange? = null,
)

internal data class NativeFootnoteProjectionMetadata(
    val label: String,
    val number: Int,
    val labelRange: ProjectionRange,
    val bodyRange: ProjectionRange? = null,
)

/** A table cell ordinal has either an exact nonempty range or a parser-proven empty anchor. */
internal data class NativeTableCellSlot(
    val sourceRange: ProjectionRange?,
    val sourceAnchorOffset: Int,
)

/** Parser-owned table structure, separate from ordinary nonempty projection ranges. */
internal sealed interface NativeTableProjectionMetadata {
    data class Table(val rowRanges: List<ProjectionRange>) : NativeTableProjectionMetadata
    data class Row(val cells: List<NativeTableCellSlot>) : NativeTableProjectionMetadata
}

internal data class NativeProjection(
    val kind: NativeProjectionKind,
    val sourceRange: ProjectionRange,
    val syntaxRanges: List<ProjectionRange> = emptyList(),
    val contentRanges: List<ProjectionRange> = emptyList(),
    val block: Boolean,
    val headingLevel: Int? = null,
    val referenceDefinitionRanges: NativeReferenceDefinitionRanges? = null,
    val footnote: NativeFootnoteProjectionMetadata? = null,
    // For an ordinary reference LINK, the parser-selected definition's exact destination range.
    // Unlike presentation ranges, this may reside outside sourceRange in the same snapshot.
    val resolvedReferenceDestination: ProjectionRange? = null,
    val tableMetadata: NativeTableProjectionMetadata? = null,
)

internal enum class ProjectionPlanStatus {
    READY,
    DEGRADED_TO_SOURCE,
}

/**
 * Immutable derived plan. It never owns or mutates Markdown source.
 *
 * [failureClass] is intentionally limited to a type name so parser failures do not copy document
 * content into diagnostics by accident.
 */
internal data class NativeProjectionPlan(
    val identity: ProjectionSourceIdentity,
    val projections: List<NativeProjection>,
    val status: ProjectionPlanStatus,
    val failureClass: String? = null,
    // Exact parser-owned IMAGE source ranges and selected reference destination ranges.
    // Never insert image children into ordinary LINK presentation.
    val imageReferenceDestinations: Map<ProjectionRange, ProjectionRange> = emptyMap(),
    // Validated AST authority, independent of ordinary presentation traversal. Image descriptions
    // can contain code spans even though their children have no ordinary projection.
    val parserLiteralCodeRanges: List<ProjectionRange> = projections.literalProjectionRanges(),
    val parserOwnedImageRanges: Set<ProjectionRange> = emptySet(),
    // Exact parser-selected inline destination for an IMAGE or LINK source range. This is
    // comparison evidence for existing host intents, never a new resource-intent producer.
    val parserInlineDestinationRanges: Map<ProjectionRange, ProjectionRange> = emptyMap(),
    // Pre-extracted raw-HTML fragments from the single MarkdownParserManager AST pass (#739 P1-1).
    // Null for DEGRADED_TO_SOURCE plans produced by NativeMarkdownProjectionPlanner and for
    // synthetic test plans constructed directly without precomputed raw-HTML fragments.
    val rawHtmlProjections: List<NativeRawHtmlProjection>? = null,
)

internal fun parseMarkdownAst(source: CharSequence): ASTNode {
    val parser = MarkdownParserManager.createMarkdownParser(
        MarkdownParserManager.FLAVOUR,
        assertionsEnabled = false,
    )
    return parser.parse(
        MarkdownElementTypes.MARKDOWN_FILE,
        source,
        parseInlines = true,
    )
}

/**
 * Snapshot-only Markdown projection planner for the native editor.
 *
 * The bundled JetBrains Markdown parser is used only as a maintained range parser. The result is
 * immutable presentation intent; it is never a second editable Markdown representation.
 */
internal object NativeMarkdownProjectionPlanner {
    private val headingTypes = setOf(
        MarkdownElementTypes.ATX_1,
        MarkdownElementTypes.ATX_2,
        MarkdownElementTypes.ATX_3,
        MarkdownElementTypes.ATX_4,
        MarkdownElementTypes.ATX_5,
        MarkdownElementTypes.ATX_6,
        MarkdownElementTypes.SETEXT_1,
        MarkdownElementTypes.SETEXT_2,
    )

    private val linkTypes = setOf(
        MarkdownElementTypes.INLINE_LINK,
        MarkdownElementTypes.FULL_REFERENCE_LINK,
        MarkdownElementTypes.SHORT_REFERENCE_LINK,
        MarkdownElementTypes.AUTOLINK,
    )

    fun plan(snapshot: ProjectionSnapshot): NativeProjectionPlan =
        plan(snapshot, ::parseMarkdownAst)

    internal fun plan(
        snapshot: ProjectionSnapshot,
        parseAst: (CharSequence) -> ASTNode,
        extractRawHtml: (ASTNode, String) -> List<NativeRawHtmlProjection> =
            NativeRawHtmlProjectionPlanner::planFromAst,
    ): NativeProjectionPlan {
        val source = snapshot.source
        val parserSource: CharSequence = source
        return try {
            val root = parseAst(parserSource)
            val rangeAuthority = validateTree(root, source)

            // Recognition of a reference-shaped node is not proof of a resolved reference.
            // Use the same definition/label authority as the bundled Markdown renderer, at most
            // once per plan and only if a supported ordinary/image reference needs resolution.
            val linkMap = lazy(LazyThreadSafetyMode.NONE) { LinkMap.buildLinkMap(root, parserSource) }
            val footnotes = NativeFootnoteSemanticParser.parse(root, source)
            val footnoteDefinitionRanges = footnotes.definitions
                .map(NativeFootnoteSemanticParser.Definition::sourceRange)
                .toSet()
            val imageReferenceDestinations = linkedMapOf<ProjectionRange, ProjectionRange>()
            val ordinaryProjections = buildList {
                collect(root, source, linkMap, this, imageReferenceDestinations)
            }.filterNot { projection ->
                projection.kind == NativeProjectionKind.REFERENCE_DEFINITION &&
                    projection.sourceRange in footnoteDefinitionRanges
            }
            val projections = (ordinaryProjections + footnoteProjections(footnotes))
                .sortedWith(
                    compareBy<NativeProjection> { it.sourceRange.startOffset }
                        .thenBy { it.sourceRange.endOffset }
                        .thenBy { it.kind.ordinal }
                )
            val rawHtmlProjections = try {
                extractRawHtml(root, source)
            } catch (failure: Exception) {
                if (failure is ProcessCanceledException) throw failure
                emptyList()
            }

            NativeProjectionPlan(
                identity = snapshot.identity,
                projections = projections,
                status = ProjectionPlanStatus.READY,
                imageReferenceDestinations = imageReferenceDestinations.toMap(),
                parserLiteralCodeRanges = rangeAuthority.literalCode,
                parserOwnedImageRanges = rangeAuthority.images,
                parserInlineDestinationRanges = rangeAuthority.inlineDestinations,
                rawHtmlProjections = rawHtmlProjections,
            )
        } catch (failure: Exception) {
            if (failure is ProcessCanceledException) throw failure
            NativeProjectionPlan(
                identity = snapshot.identity,
                projections = emptyList(),
                status = ProjectionPlanStatus.DEGRADED_TO_SOURCE,
                failureClass = failure.javaClass.name,
            )
        }
    }

    private fun footnoteProjections(
        semantics: NativeFootnoteSemanticParser.Result,
    ): List<NativeProjection> = buildList {
        semantics.references.forEach { reference ->
            add(
                NativeProjection(
                    kind = NativeProjectionKind.FOOTNOTE_REFERENCE,
                    sourceRange = reference.sourceRange,
                    syntaxRanges = listOf(reference.sourceRange),
                    block = false,
                    footnote = NativeFootnoteProjectionMetadata(
                        label = reference.label,
                        number = reference.number,
                        labelRange = reference.labelRange,
                    ),
                )
            )
        }
        semantics.definitions.forEach { definition ->
            add(
                NativeProjection(
                    kind = NativeProjectionKind.FOOTNOTE_DEFINITION,
                    sourceRange = definition.sourceRange,
                    contentRanges = listOf(definition.bodyRange),
                    block = true,
                    footnote = NativeFootnoteProjectionMetadata(
                        label = definition.label,
                        number = definition.number,
                        labelRange = definition.labelRange,
                        bodyRange = definition.bodyRange,
                    ),
                )
            )
        }
    }

    private fun collect(
        node: ASTNode,
        source: String,
        linkMap: Lazy<LinkMap>,
        output: MutableList<NativeProjection>,
        imageReferenceDestinations: MutableMap<ProjectionRange, ProjectionRange>,
    ) {
        // #147 owns image/resource presentation. An IMAGE contains a link-shaped subtree, but that
        // is image syntax rather than an ordinary clickable link. Keep the parser's reference
        // definition authority separately and never project or traverse image children as links.
        if (node.type == MarkdownElementTypes.IMAGE) {
            val range = projectionRangeOrNull(node.startOffset, node.endOffset, source) ?: return
            val reference = node.children.singleOrNull { child ->
                child.type == MarkdownElementTypes.FULL_REFERENCE_LINK ||
                    child.type == MarkdownElementTypes.SHORT_REFERENCE_LINK
            }
            if (reference != null) {
                val referenceRange = projectionRangeOrNull(reference.startOffset, reference.endOffset, source)
                // Image labels beginning with a caret are still image syntax; only ordinary
                // link/footnote presentation reserves those labels.
                if (referenceRange != null) {
                    resolvedReferenceDestinationRange(resolvedReferenceLinkInfo(reference, source, linkMap), source)
                        ?.let { destination -> imageReferenceDestinations[range] = destination }
                }
            }
            return
        }

        projectionFor(node, source, linkMap)?.let(output::add)
        if (node.type == MarkdownElementTypes.PARAGRAPH) {
            hardLineBreakProjections(node, source).forEach(output::add)
        }
        node.children.forEach { child -> collect(child, source, linkMap, output, imageReferenceDestinations) }
    }

    /**
     * CommonMark hard line breaks are inline semantics owned by a parser-proven paragraph/EOL.
     * The parser exposes the physical EOL but not a dedicated hard-break node, so derive only the
     * exact lexical marker immediately preceding a direct paragraph EOL. Soft breaks produce no
     * projection. The authoritative newline is intentionally outside the projection range.
     */
    private fun hardLineBreakProjections(node: ASTNode, source: String): List<NativeProjection> {
        if (node.type != MarkdownElementTypes.PARAGRAPH) return emptyList()
        return node.children.mapNotNull { child ->
            if (child.type != MarkdownTokenTypes.EOL || child.startOffset <= node.startOffset) {
                return@mapNotNull null
            }
            val eolStart = child.startOffset
            val lineStart = source.lastIndexOf('\n', eolStart - 1)
                .let { previous -> maxOf(node.startOffset, previous + 1) }

            var slashCursor = eolStart - 1
            while (slashCursor >= lineStart && source[slashCursor] == '\\') slashCursor -= 1
            val trailingBackslashes = eolStart - 1 - slashCursor

            val markerStart = if (trailingBackslashes % 2 == 1) {
                eolStart - 1
            } else {
                var spaceCursor = eolStart - 1
                while (spaceCursor >= lineStart && source[spaceCursor] == ' ') spaceCursor -= 1
                val trailingSpaces = eolStart - 1 - spaceCursor
                if (trailingSpaces < 2) return@mapNotNull null
                spaceCursor + 1
            }
            if (markerStart <= lineStart || source.substring(lineStart, markerStart).none { !it.isWhitespace() }) {
                return@mapNotNull null
            }

            val markerRange = ProjectionRange(markerStart, eolStart)
            NativeProjection(
                kind = NativeProjectionKind.HARD_LINE_BREAK,
                sourceRange = markerRange,
                syntaxRanges = listOf(markerRange),
                block = false,
            )
        }
    }

    private fun projectionFor(node: ASTNode, source: String, linkMap: Lazy<LinkMap>): NativeProjection? {
        if (node.endOffset <= node.startOffset) return null

        val kind = when (node.type) {
            MarkdownElementTypes.PARAGRAPH -> NativeProjectionKind.PARAGRAPH
            in headingTypes -> NativeProjectionKind.HEADING
            MarkdownElementTypes.EMPH -> NativeProjectionKind.EMPHASIS
            MarkdownElementTypes.STRONG -> NativeProjectionKind.STRONG
            GFMElementTypes.STRIKETHROUGH -> NativeProjectionKind.STRIKETHROUGH
            in linkTypes -> NativeProjectionKind.LINK
            MarkdownElementTypes.LINK_DEFINITION -> NativeProjectionKind.REFERENCE_DEFINITION
            MarkdownElementTypes.UNORDERED_LIST -> NativeProjectionKind.UNORDERED_LIST
            MarkdownElementTypes.ORDERED_LIST -> NativeProjectionKind.ORDERED_LIST
            MarkdownElementTypes.LIST_ITEM -> NativeProjectionKind.LIST_ITEM
            MarkdownElementTypes.BLOCK_QUOTE -> NativeProjectionKind.BLOCK_QUOTE
            MarkdownElementTypes.CODE_SPAN -> NativeProjectionKind.INLINE_CODE
            MarkdownElementTypes.CODE_FENCE -> NativeProjectionKind.CODE_FENCE
            MarkdownElementTypes.CODE_BLOCK -> NativeProjectionKind.CODE_BLOCK
            MarkdownTokenTypes.HORIZONTAL_RULE -> NativeProjectionKind.THEMATIC_BREAK
            GFMElementTypes.TABLE -> NativeProjectionKind.TABLE
            GFMElementTypes.HEADER -> NativeProjectionKind.TABLE_HEADER
            GFMElementTypes.ROW -> NativeProjectionKind.TABLE_ROW
            else -> return null
        }

        val sourceRange = ProjectionRange(node.startOffset, node.endOffset)
        check(sourceRange.isInside(source)) {
            "parser produced an out-of-bounds projection range"
        }
        val referenceLink = kind == NativeProjectionKind.LINK &&
            (node.type == MarkdownElementTypes.FULL_REFERENCE_LINK || node.type == MarkdownElementTypes.SHORT_REFERENCE_LINK)
        val resolvedReference = if (referenceLink && !hasFootnoteLikeReferenceLabel(node, source, sourceRange)) {
            resolvedReferenceLinkInfo(node, source, linkMap)
        } else {
            null
        }
        if (kind == NativeProjectionKind.LINK &&
            !isSupportedLinkProjection(node, source, sourceRange, resolvedReference != null)
        ) {
            return null
        }
        val definitionRanges = if (kind == NativeProjectionKind.REFERENCE_DEFINITION) {
            referenceDefinitionRanges(node, source, sourceRange) ?: return null
        } else {
            null
        }

        return NativeProjection(
            kind = kind,
            sourceRange = sourceRange,
            syntaxRanges = syntaxRangesFor(kind, node, source, sourceRange),
            contentRanges = contentRangesFor(kind, node, source, sourceRange),
            block = kind in BLOCK_KINDS,
            headingLevel = if (kind == NativeProjectionKind.HEADING) headingLevelFor(node.type) else null,
            referenceDefinitionRanges = definitionRanges,
            resolvedReferenceDestination = resolvedReferenceDestinationRange(resolvedReference, source),
            tableMetadata = tableMetadataFor(kind, node, source, sourceRange),
        )
    }

    private fun syntaxRangesFor(
        kind: NativeProjectionKind,
        node: ASTNode,
        source: String,
        sourceRange: ProjectionRange,
    ): List<ProjectionRange> {
        if (kind == NativeProjectionKind.LINK) {
            return linkSyntaxRanges(node, source, sourceRange)
        }
        if (kind == NativeProjectionKind.THEMATIC_BREAK) {
            return listOf(sourceRange)
        }

        val syntaxTypes = when (kind) {
            NativeProjectionKind.HEADING -> setOf(
                MarkdownTokenTypes.ATX_HEADER,
                MarkdownTokenTypes.SETEXT_1,
                MarkdownTokenTypes.SETEXT_2,
            )
            NativeProjectionKind.EMPHASIS,
            NativeProjectionKind.STRONG,
            -> setOf(MarkdownTokenTypes.EMPH)
            NativeProjectionKind.STRIKETHROUGH -> setOf(GFMTokenTypes.TILDE)
            NativeProjectionKind.LIST_ITEM -> setOf(
                MarkdownTokenTypes.LIST_BULLET,
                MarkdownTokenTypes.LIST_NUMBER,
            )
            NativeProjectionKind.BLOCK_QUOTE -> setOf(MarkdownTokenTypes.BLOCK_QUOTE)
            NativeProjectionKind.INLINE_CODE -> setOf(
                MarkdownTokenTypes.BACKTICK,
                MarkdownTokenTypes.ESCAPED_BACKTICKS,
            )
            NativeProjectionKind.TABLE -> setOf(GFMTokenTypes.TABLE_SEPARATOR)
            NativeProjectionKind.CODE_FENCE -> setOf(
                MarkdownTokenTypes.CODE_FENCE_START,
                MarkdownTokenTypes.CODE_FENCE_END,
            )
            else -> emptySet()
        }
        if (syntaxTypes.isEmpty()) return emptyList()
        val parserRanges = if (kind == NativeProjectionKind.BLOCK_QUOTE) {
            descendantRanges(node, syntaxTypes, source, sourceRange)
        } else {
            directChildRanges(node, syntaxTypes, source, sourceRange)
        }
        return when (kind) {
            NativeProjectionKind.STRIKETHROUGH -> coalesceAdjacentRanges(parserRanges)
            NativeProjectionKind.LIST_ITEM,
            NativeProjectionKind.BLOCK_QUOTE,
            -> parserRanges.mapNotNull { range -> trimMarkerSeparator(range, source) }
            else -> parserRanges
        }
    }

    /**
     * GFM strikethrough delimiters are parser-owned TILDE tokens. Coalesce only directly adjacent
     * parser ranges within one parser-proven delimiter so the exact parser-proven delimiter spelling
     * is preserved without reconstructing or scanning Markdown syntax ourselves.
     */
    private fun coalesceAdjacentRanges(ranges: List<ProjectionRange>): List<ProjectionRange> {
        if (ranges.isEmpty()) return emptyList()
        val result = mutableListOf<ProjectionRange>()
        var current = ranges.first()
        ranges.drop(1).forEach { range ->
            current = if (current.endOffset == range.startOffset) {
                ProjectionRange(current.startOffset, range.endOffset)
            } else {
                result += current
                range
            }
        }
        result += current
        return result
    }

    /**
     * LIST_BULLET/LIST_NUMBER/BLOCK_QUOTE tokens can include the separator whitespace following the
     * marker. Presentation owns only the actual marker: preserve the parser-proven separator bytes
     * exactly rather than folding them into a placeholder.
     */
    private fun trimMarkerSeparator(range: ProjectionRange, source: String): ProjectionRange? {
        var end = range.endOffset
        while (end > range.startOffset && source[end - 1].isWhitespace()) end -= 1
        return projectionRangeOrNull(range.startOffset, end, source)
    }

    /**
     * Structured content ranges are parser-owned semantic children, not guessed text splits.
     * Tables use CELL ranges. Links use the text/label content inside parser-proven brackets so the
     * presentation can conceal only the syntax around the visible label.
     */
    private fun contentRangesFor(
        kind: NativeProjectionKind,
        node: ASTNode,
        source: String,
        sourceRange: ProjectionRange,
    ): List<ProjectionRange> = when (kind) {
        NativeProjectionKind.HEADING ->
            headingVisibleRange(node, source, sourceRange)?.let(::listOf).orEmpty()
        NativeProjectionKind.TABLE_HEADER,
        NativeProjectionKind.TABLE_ROW,
        -> directChildRanges(node, setOf(GFMTokenTypes.CELL), source, sourceRange)
        NativeProjectionKind.LINK -> linkVisibleRange(node, source, sourceRange)?.let(::listOf).orEmpty()
        else -> emptyList()
    }

    private fun tableMetadataFor(
        kind: NativeProjectionKind,
        node: ASTNode,
        source: String,
        sourceRange: ProjectionRange,
    ): NativeTableProjectionMetadata? = when (kind) {
        NativeProjectionKind.TABLE -> {
            val rows = node.children.filter { it.type == GFMElementTypes.HEADER || it.type == GFMElementTypes.ROW }
            val ranges = rows.mapNotNull { row -> projectionRangeOrNull(row.startOffset, row.endOffset, source) }
            if (ranges.size != rows.size || ranges.isEmpty() || ranges.any {
                    it.startOffset < sourceRange.startOffset || it.endOffset > sourceRange.endOffset
                }) {
                null
            } else {
                NativeTableProjectionMetadata.Table(ranges)
            }
        }
        NativeProjectionKind.TABLE_HEADER,
        NativeProjectionKind.TABLE_ROW,
        -> tableCellSlotsFor(node, source, sourceRange)?.let { NativeTableProjectionMetadata.Row(it) }
        else -> null
    }

    private fun tableCellSlotsFor(
        row: ASTNode,
        source: String,
        rowRange: ProjectionRange,
    ): List<NativeTableCellSlot>? {
        // Keep parser child order. A 0:0 CELL is an ordinal, not a source range.
        return row.children.mapIndexedNotNull { index, child ->
            if (child.type != GFMTokenTypes.CELL) return@mapIndexedNotNull null
            if (child.startOffset == child.endOffset) {
                val anchor = emptyTableCellAnchor(row, index, source) ?: return null
                NativeTableCellSlot(null, anchor)
            } else {
                val range = projectionRangeOrNull(child.startOffset, child.endOffset, source) ?: return null
                if (range.startOffset < rowRange.startOffset || range.endOffset > rowRange.endOffset) return null
                NativeTableCellSlot(range, range.startOffset)
            }
        }
    }

    /**
     * Markdown 0.7.16 uses an empty CompositeASTNode (0:0) for an explicit zero-width CELL.
     * Accept this exact shape only as a direct table-row cell between two adjacent parser-proven
     * pipe tokens. The shared offset is a caret anchor, never a fabricated ProjectionRange.
     */
    private fun emptyTableCellAnchor(row: ASTNode, index: Int, source: String): Int? {
        if (row.type != GFMElementTypes.HEADER && row.type != GFMElementTypes.ROW) return null
        if (row.parent?.type != GFMElementTypes.TABLE) return null
        val cell = row.children.getOrNull(index) ?: return null
        if (cell.type != GFMTokenTypes.CELL || cell.children.isNotEmpty() || cell.startOffset != cell.endOffset) {
            return null
        }
        val previous = row.children.getOrNull(index - 1) ?: return null
        val next = row.children.getOrNull(index + 1) ?: return null
        fun isExactPipe(separator: ASTNode): Boolean =
            separator.type == GFMTokenTypes.TABLE_SEPARATOR &&
                separator.startOffset >= row.startOffset && separator.startOffset >= 0 &&
                separator.endOffset <= row.endOffset && separator.endOffset <= source.length &&
                separator.endOffset - separator.startOffset == 1 && source[separator.startOffset] == '|'

        if (!isExactPipe(previous) || !isExactPipe(next) || previous.endOffset != next.startOffset) return null
        val anchor = next.startOffset
        return anchor.takeIf { cell.startOffset == 0 || cell.startOffset == anchor }
    }

    private fun headingLevelFor(type: IElementType): Int? = when (type) {
        MarkdownElementTypes.ATX_1,
        MarkdownElementTypes.SETEXT_1,
        -> 1
        MarkdownElementTypes.ATX_2,
        MarkdownElementTypes.SETEXT_2,
        -> 2
        MarkdownElementTypes.ATX_3 -> 3
        MarkdownElementTypes.ATX_4 -> 4
        MarkdownElementTypes.ATX_5 -> 5
        MarkdownElementTypes.ATX_6 -> 6
        else -> null
    }

    /**
     * Derives one visible heading range from the parser-proven heading node and marker token bounds.
     * No semantic text reconstruction is performed: leading/trailing whitespace inside the parser
     * heading content is excluded only from presentation while all original bytes remain authoritative.
     */
    private fun headingVisibleRange(
        node: ASTNode,
        source: String,
        sourceRange: ProjectionRange,
    ): ProjectionRange? {
        val syntax = directChildRanges(
            node,
            setOf(
                MarkdownTokenTypes.ATX_HEADER,
                MarkdownTokenTypes.SETEXT_1,
                MarkdownTokenTypes.SETEXT_2,
            ),
            source,
            sourceRange,
        )
        if (syntax.isEmpty()) return null

        val isSetext = node.type == MarkdownElementTypes.SETEXT_1 || node.type == MarkdownElementTypes.SETEXT_2
        var start = if (isSetext) sourceRange.startOffset else syntax.first().endOffset
        var end = if (isSetext || syntax.size > 1) syntax.last().startOffset else sourceRange.endOffset

        while (start < end && source[start].isWhitespace()) start += 1
        while (end > start && source[end - 1].isWhitespace()) end -= 1
        return projectionRangeOrNull(start, end, source)
    }

    /**
     * Parser recognition is intentionally broader than MarkFlow's maintained link contract.
     * Keep ordinary inline/reference links and CommonMark angle autolinks only when the parser
     * proves one non-empty visible semantic range, and reference links have a matching definition
     * under [LinkMap]. Fail closed for unresolved references, unsupported bare GFM autolink
     * literals, footnote-like reference labels, or recognized links without visible content.
     */
    private fun isSupportedLinkProjection(
        node: ASTNode,
        source: String,
        sourceRange: ProjectionRange,
        referenceResolved: Boolean,
    ): Boolean {
        val supportedShape = when (node.type) {
            MarkdownElementTypes.AUTOLINK -> isWrappedAutolink(node, source, sourceRange)
            MarkdownElementTypes.FULL_REFERENCE_LINK,
            MarkdownElementTypes.SHORT_REFERENCE_LINK,
            -> referenceResolved
            else -> true
        }
        return supportedShape && linkVisibleRange(node, source, sourceRange) != null
    }

    private fun resolvedReferenceLinkInfo(node: ASTNode, source: String, linkMap: Lazy<LinkMap>): LinkMap.LinkInfo? {
        // ReferenceLinksGeneratingProvider uses the bracketed LINK_LABEL for shortcut,
        // collapsed and full references. Delegate normalization and first-definition precedence
        // to LinkMap rather than interpreting the visible label or rescanning Markdown text.
        val label = node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_LABEL } ?: return null
        return linkMap.value.getLinkInfo(label.getTextInNode(source))
    }

    private fun resolvedReferenceDestinationRange(info: LinkMap.LinkInfo?, source: String): ProjectionRange? =
        info?.node?.children
            ?.singleOrNull { child -> child.type == MarkdownElementTypes.LINK_DESTINATION }
            ?.let { child -> projectionRangeOrNull(child.startOffset, child.endOffset, source) }

    private fun isWrappedAutolink(
        node: ASTNode,
        source: String,
        sourceRange: ProjectionRange,
    ): Boolean =
        node.type == MarkdownElementTypes.AUTOLINK &&
            sourceRange.endOffset - sourceRange.startOffset >= 2 &&
            source[sourceRange.startOffset] == '<' &&
            source[sourceRange.endOffset - 1] == '>'

    private fun hasFootnoteLikeReferenceLabel(
        node: ASTNode,
        source: String,
        sourceRange: ProjectionRange,
    ): Boolean =
        node.children
            .asSequence()
            .filter { child -> child.type == MarkdownElementTypes.LINK_LABEL }
            .mapNotNull { label -> bracketContentRange(label, source, sourceRange) }
            .any { labelRange -> source[labelRange.startOffset] == '^' }

    private fun linkSyntaxRanges(
        node: ASTNode,
        source: String,
        sourceRange: ProjectionRange,
    ): List<ProjectionRange> {
        val visible = linkVisibleRange(node, source, sourceRange) ?: return emptyList()
        return buildList {
            projectionRangeOrNull(sourceRange.startOffset, visible.startOffset, source)?.let(::add)
            projectionRangeOrNull(visible.endOffset, sourceRange.endOffset, source)?.let(::add)
        }
    }

    private fun linkVisibleRange(
        node: ASTNode,
        source: String,
        sourceRange: ProjectionRange,
    ): ProjectionRange? {
        if (isWrappedAutolink(node, source, sourceRange)) {
            return projectionRangeOrNull(
                sourceRange.startOffset + 1,
                sourceRange.endOffset - 1,
                source,
            )
        }

        val textContainer = node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_TEXT }
            ?: if (node.type == MarkdownElementTypes.SHORT_REFERENCE_LINK) {
                node.children.firstOrNull { it.type == MarkdownElementTypes.LINK_LABEL }
            } else {
                null
            }
            ?: return null

        return bracketContentRange(textContainer, source, sourceRange)
    }

    private fun bracketContentRange(
        container: ASTNode,
        source: String,
        sourceRange: ProjectionRange,
    ): ProjectionRange? {
        val children = container.children
        val first = children.firstOrNull()
        val last = children.lastOrNull()
        val range = when {
            first != null &&
                last != null &&
                first.type == MarkdownTokenTypes.LBRACKET &&
                last.type == MarkdownTokenTypes.RBRACKET ->
                projectionRangeOrNull(first.endOffset, last.startOffset, source)
            container.endOffset - container.startOffset >= 2 &&
                source[container.startOffset] == '[' &&
                source[container.endOffset - 1] == ']' ->
                projectionRangeOrNull(container.startOffset + 1, container.endOffset - 1, source)
            else -> null
        } ?: return null
        if (range.startOffset < sourceRange.startOffset || range.endOffset > sourceRange.endOffset) return null
        return range
    }

    private fun projectionRangeOrNull(start: Int, end: Int, source: String): ProjectionRange? {
        if (end <= start) return null
        return ProjectionRange(start, end).takeIf { it.isInside(source) }
    }

    /**
     * A reference definition is a parser-owned block. Preserve the exact source range and expose
     * only the parser's semantic children; never rescan or normalize label/destination/title text.
     * Missing required label/destination proof fails closed to ordinary editable source.
     */
    private fun referenceDefinitionRanges(
        node: ASTNode,
        source: String,
        sourceRange: ProjectionRange,
    ): NativeReferenceDefinitionRanges? {
        if (node.type != MarkdownElementTypes.LINK_DEFINITION) return null
        if (hasFootnoteLikeReferenceLabel(node, source, sourceRange)) return null

        fun directChild(type: IElementType): ProjectionRange? =
            directChildRanges(node, setOf(type), source, sourceRange).singleOrNull()

        val label = directChild(MarkdownElementTypes.LINK_LABEL) ?: return null
        val destination = directChild(MarkdownElementTypes.LINK_DESTINATION) ?: return null
        val title = directChild(MarkdownElementTypes.LINK_TITLE)
        return NativeReferenceDefinitionRanges(
            label = label,
            destination = destination,
            title = title,
        )
    }

    private fun directChildRanges(
        node: ASTNode,
        acceptedTypes: Set<IElementType>,
        source: String,
        sourceRange: ProjectionRange,
    ): List<ProjectionRange> =
        node.children
            .asSequence()
            .filter { child -> child.type in acceptedTypes && child.endOffset > child.startOffset }
            .map { child -> ProjectionRange(child.startOffset, child.endOffset) }
            .filter { range ->
                range.isInside(source) &&
                    range.startOffset >= sourceRange.startOffset &&
                    range.endOffset <= sourceRange.endOffset
            }
            .distinct()
            .sortedBy(ProjectionRange::startOffset)
            .toList()

    /**
     * Blockquote marker tokens for later physical lines may be nested below paragraph/container
     * nodes rather than exposed as direct children of the BLOCK_QUOTE node. Keep parser ownership:
     * walk only the parser AST and collect exact accepted token ranges, never rescan Markdown text.
     */
    private fun descendantRanges(
        node: ASTNode,
        acceptedTypes: Set<IElementType>,
        source: String,
        sourceRange: ProjectionRange,
    ): List<ProjectionRange> {
        val ranges = mutableListOf<ProjectionRange>()

        fun collect(parent: ASTNode) {
            parent.children.forEach { child ->
                if (child.type in acceptedTypes && child.endOffset > child.startOffset) {
                    val range = ProjectionRange(child.startOffset, child.endOffset)
                    if (
                        range.isInside(source) &&
                        range.startOffset >= sourceRange.startOffset &&
                        range.endOffset <= sourceRange.endOffset
                    ) {
                        ranges += range
                    }
                }
                collect(child)
            }
        }

        collect(node)
        return ranges.distinct().sortedBy(ProjectionRange::startOffset)
    }

    private data class ParserRangeAuthority(
        val literalCode: List<ProjectionRange>,
        val images: Set<ProjectionRange>,
        val inlineDestinations: Map<ProjectionRange, ProjectionRange>,
    )

    private fun validateTree(root: ASTNode, source: String): ParserRangeAuthority {
        val literalCode = mutableListOf<ProjectionRange>()
        val images = linkedSetOf<ProjectionRange>()
        val inlineDestinations = linkedMapOf<ProjectionRange, ProjectionRange>()
        fun inlineDestination(node: ASTNode): ProjectionRange? {
            if (node.type != MarkdownElementTypes.INLINE_LINK) return null
            val destination = node.children.singleOrNull { it.type == MarkdownElementTypes.LINK_DESTINATION }
                ?: return null
            return projectionRangeOrNull(destination.startOffset, destination.endOffset, source)
        }
        fun validate(node: ASTNode, parent: ASTNode?, index: Int) {
            check(node.startOffset >= 0)
            check(node.endOffset >= node.startOffset)
            check(node.endOffset <= source.length)
            if (parent != null) {
                // This is the only known out-of-parent sentinel. All other AST ranges, including
                // nonempty table cells and unproven empty nodes, retain the original strict checks.
                if (node.startOffset == 0 && node.endOffset == 0 &&
                    emptyTableCellAnchor(parent, index, source) != null
                ) {
                    return
                }
                check(node.startOffset >= parent.startOffset)
                check(node.endOffset <= parent.endOffset)
            }
            if (node.endOffset > node.startOffset) {
                when (node.type) {
                    MarkdownElementTypes.CODE_SPAN, MarkdownElementTypes.CODE_FENCE, MarkdownElementTypes.CODE_BLOCK ->
                        literalCode += ProjectionRange(node.startOffset, node.endOffset)
                    MarkdownElementTypes.IMAGE -> {
                        val range = ProjectionRange(node.startOffset, node.endOffset)
                        images += range
                        node.children.singleOrNull { it.type == MarkdownElementTypes.INLINE_LINK }
                            ?.let(::inlineDestination)?.let { inlineDestinations[range] = it }
                    }
                    MarkdownElementTypes.INLINE_LINK -> inlineDestination(node)?.let {
                        inlineDestinations[ProjectionRange(node.startOffset, node.endOffset)] = it
                    }
                }
            }
            node.children.forEachIndexed { childIndex, child -> validate(child, node, childIndex) }
        }
        validate(root, null, -1)
        return ParserRangeAuthority(literalCode.toList(), images.toSet(), inlineDestinations.toMap())
    }

    private val BLOCK_KINDS = setOf(
        NativeProjectionKind.PARAGRAPH,
        NativeProjectionKind.HEADING,
        NativeProjectionKind.UNORDERED_LIST,
        NativeProjectionKind.ORDERED_LIST,
        NativeProjectionKind.LIST_ITEM,
        NativeProjectionKind.BLOCK_QUOTE,
        NativeProjectionKind.REFERENCE_DEFINITION,
        NativeProjectionKind.FOOTNOTE_DEFINITION,
        NativeProjectionKind.CODE_FENCE,
        NativeProjectionKind.CODE_BLOCK,
        NativeProjectionKind.THEMATIC_BREAK,
        NativeProjectionKind.TABLE,
        NativeProjectionKind.TABLE_HEADER,
        NativeProjectionKind.TABLE_ROW,
    )
}
