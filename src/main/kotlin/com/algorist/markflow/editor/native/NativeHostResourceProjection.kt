package com.algorist.markflow.editor.native

import com.algorist.markflow.trust.ExternalNavigationPolicy
import java.util.Locale

internal enum class NativeHostResourceKind {
    LOCAL_IMAGE,
    EXTERNAL_LINK,
}

/** Immutable host-resource intent derived from one exact #145 projection generation. */
internal data class NativeHostResourceProjection(
    val kind: NativeHostResourceKind,
    val sourceRange: ProjectionRange,
    val activationRange: ProjectionRange?,
    val target: String,
)

/**
 * Conservative #147 scanner layered on the parser-proven #145 plan. References use the
 * parser-owned source range and destination before scanning explicit inline targets.
 *
 * Parser-owned literal code and reference-definition lines are excluded. Supported host intents are
 * limited to document-relative image targets and explicit HTTP(S) links. Unsupported/ambiguous
 * constructs remain exact source and acquire no host capability.
 */
internal object NativeHostResourceProjectionPlanner {
    private val definitionPattern = Regex(
        pattern = """(?m)^[ \t]{0,3}\[([^\x5D\r\n]+)]\s*:\s*(?:<([^>\r\n]+)>|([^\s\r\n]+))(?:[ \t]+(?:"[^"\r\n]*"|'[^'\r\n]*'|\([^\x29\r\n]*\)))?[ \t]*$"""
    )
    private val labelWhitespace = Regex("\\s+")
    private val schemePrefix = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")

    fun plan(basePlan: NativeProjectionPlan): List<NativeHostResourceProjection> {
        if (basePlan.status != ProjectionPlanStatus.READY) return emptyList()
        val source = basePlan.identity.source
        val literal = SourceRangeExclusions(basePlan.literalCodeRanges())
        // Ordinary code projections are excluded during the lexical host walk. An IMAGE's
        // suppressed description can contain literal spans; the existing host scan must still
        // recognize a real outer image or enclosing LINK. The final parser-owned containment
        // check below prevents a nested or partial intent from acquiring host capability.
        val projectedLiteral = SourceRangeExclusions(basePlan.projections.literalProjectionRanges())
        val definitions = collectDefinitions(source, literal)
        val excluded = SourceRangeExclusions(projectedLiteral.ranges + definitions.ranges)
        val linksByRange = basePlan.projections.asSequence()
            .filter { it.kind == NativeProjectionKind.LINK }
            .associateBy { it.sourceRange }
        val output = mutableListOf<NativeHostResourceProjection>()
        // Index exact parser-owned reference syntax by start. Reference authority does not require
        // the legacy line scanner to recognize the definition (e.g. inside block quotes or list
        // items). The left-to-right host walk still owns consumption/precedence: a nested image
        // inside an outer link must not acquire a second overlapping resource.
        val referencesByStart = buildMap<Int, ParserReference> {
            basePlan.projections.asSequence()
                .filter { it.kind == NativeProjectionKind.LINK }
                .forEach { link ->
                    val destination = link.resolvedReferenceDestination ?: return@forEach
                    val activation = link.contentRanges.singleOrNull() ?: return@forEach
                    if (!link.sourceRange.isInside(source) || !activation.isInside(source) ||
                        activation.startOffset < link.sourceRange.startOffset ||
                        activation.endOffset > link.sourceRange.endOffset
                    ) return@forEach
                    put(link.sourceRange.startOffset, ParserReference(link.sourceRange, destination, activation))
                }
            basePlan.imageReferenceDestinations.forEach { (range, destination) ->
                if (range.isInside(source)) put(range.startOffset, ParserReference(range, destination, null))
            }
        }

        var index = 0
        val cursor = excluded.cursor()
        while (index < source.length) {
            val excludedRange = cursor.covering(index)
            if (excludedRange != null) {
                index = excludedRange.endOffset
                continue
            }
            if (isEscaped(source, index)) {
                index += 1
                continue
            }

            val reference = referencesByStart[index]
            if (reference != null) {
                // Preserve the conservative host context restrictions and exact source ownership.
                // No text-scanned definition or reinterpreted label can grant a reference target.
                if (!excluded.intersects(reference.range)) {
                    val image = reference.activation == null
                    val target = exactReferenceDestination(source, reference.destination, image)
                    val kind = when {
                        target == null -> null
                        image && isPotentialDocumentRelativeImage(target) -> NativeHostResourceKind.LOCAL_IMAGE
                        !image && ExternalNavigationPolicy.validateHttpUrl(target) != null -> NativeHostResourceKind.EXTERNAL_LINK
                        else -> null
                    }
                    if (target != null && kind != null) {
                        output += NativeHostResourceProjection(kind, reference.range, reference.activation, target)
                    }
                }
                index = reference.range.endOffset
                continue
            }

            val image = source[index] == '!' && index + 1 < source.length && source[index + 1] == '['
            val bracketStart = when {
                image -> index + 1
                source[index] == '[' -> index
                else -> {
                    index += 1
                    continue
                }
            }
            val sourceStart = index
            val labelEnd = findClosingBracket(source, bracketStart + 1, excluded) ?: run {
                index += 1
                continue
            }
            val label = source.substring(bracketStart + 1, labelEnd)
            val parsed = parseTarget(source, labelEnd + 1, label, definitions.targets, excluded)
            if (parsed == null) {
                index = labelEnd + 1
                continue
            }

            val resourceRange = ProjectionRange(sourceStart, parsed.syntaxEnd)
            // The legacy scanner still consumes recognized reference-like syntax exactly as
            // before, but never grants it host authority. Only explicit inline targets reach
            // this policy branch; parser-owned references were handled above.
            if (parsed.referenceLabel != null) {
                index = parsed.syntaxEnd
                continue
            }
            val target = parsed.target
            val kind = when {
                image && isPotentialDocumentRelativeImage(target) -> NativeHostResourceKind.LOCAL_IMAGE
                !image &&
                    label.isNotEmpty() &&
                    ExternalNavigationPolicy.validateHttpUrl(target) != null ->
                    NativeHostResourceKind.EXTERNAL_LINK
                else -> null
            }
            if (kind != null) {
                output += NativeHostResourceProjection(
                    kind = kind,
                    sourceRange = resourceRange,
                    activationRange = if (kind == NativeHostResourceKind.EXTERNAL_LINK) {
                        ProjectionRange(bracketStart + 1, labelEnd)
                    } else {
                        null
                    },
                    target = target,
                )
            }
            index = parsed.syntaxEnd
        }

        output += wrappedHttpAutolinkResources(basePlan, source)

        return output
            .filterNot { resource ->
                val range = resource.sourceRange
                projectedLiteral.intersects(range) ||
                    (literal.intersects(range) && (
                        literal.covering(range.startOffset) != null ||
                            literal.covering(range.endOffset - 1) != null ||
                            !matchesParserContainerDestination(basePlan, resource, linksByRange)
                        ))
            }
            .sortedWith(
                compareBy<NativeHostResourceProjection> { it.sourceRange.startOffset }
                    .thenBy { it.sourceRange.endOffset }
                    .thenBy { it.kind.ordinal }
            )
    }

    /**
     * A literal span within an image description can make a lexical bracket/target scan disagree
     * with the parser even when the enclosing source endpoints agree. The overlap exception
     * therefore preserves an existing intent only if both the parser-selected destination and,
     * for links, activation range agree exactly. Mismatches remain source, not a new host intent.
     */
    private fun matchesParserContainerDestination(
        plan: NativeProjectionPlan,
        resource: NativeHostResourceProjection,
        linksByRange: Map<ProjectionRange, NativeProjection>,
    ): Boolean {
        val range = resource.sourceRange
        val image = resource.kind == NativeHostResourceKind.LOCAL_IMAGE
        val destination = if (image) {
            if (range !in plan.parserOwnedImageRanges || resource.activationRange != null) return false
            plan.imageReferenceDestinations[range] ?: plan.parserInlineDestinationRanges[range]
        } else {
            val link = linksByRange[range] ?: return false
            val activation = link.contentRanges.singleOrNull() ?: return false
            if (resource.activationRange != activation) return false
            link.resolvedReferenceDestination ?: plan.parserInlineDestinationRanges[range]
        } ?: return false
        return exactReferenceDestination(plan.identity.source, destination, image) == resource.target
    }

    internal fun exactReferenceDestination(source: String, destination: ProjectionRange, image: Boolean): String? {
        if (!destination.isInside(source)) return null
        // Remove only the explicit angle destination delimiters, without allocating a raw copy.
        // Bound the extracted range by the existing kind-specific host limit before substring;
        // repeated references must not allocate arbitrarily large destination copies on the EDT.
        val bracketed = source[destination.startOffset] == '<' && source[destination.endOffset - 1] == '>'
        val start = destination.startOffset + if (bracketed) 1 else 0
        val end = destination.endOffset - if (bracketed) 1 else 0
        val limit = if (image) MAX_TARGET_LENGTH else ExternalNavigationPolicy.MAX_URL_LENGTH
        if (end - start > limit) return null
        // The existing raw image/HTTP(S) allowlists remain authoritative.
        return source.substring(start, end)
    }

    /**
     * Angle-autolink navigation is derived only from parser-proven LINK projections. Bare GFM URL
     * text fails closed in the projection layer and cannot reacquire host capability here.
     */
    private fun wrappedHttpAutolinkResources(
        basePlan: NativeProjectionPlan,
        source: String,
    ): List<NativeHostResourceProjection> =
        basePlan.projections
            .asSequence()
            .filter { projection -> projection.kind == NativeProjectionKind.LINK }
            .mapNotNull { projection ->
                val range = projection.sourceRange
                if (
                    range.endOffset - range.startOffset <= 2 ||
                    source[range.startOffset] != '<' ||
                    source[range.endOffset - 1] != '>'
                ) {
                    return@mapNotNull null
                }
                val activationRange = ProjectionRange(range.startOffset + 1, range.endOffset - 1)
                val target = source.substring(activationRange.startOffset, activationRange.endOffset)
                if (ExternalNavigationPolicy.validateHttpUrl(target) == null) return@mapNotNull null
                NativeHostResourceProjection(
                    kind = NativeHostResourceKind.EXTERNAL_LINK,
                    sourceRange = range,
                    activationRange = activationRange,
                    target = target,
                )
            }
            .toList()

    private fun collectDefinitions(
        source: String,
        parserExcluded: SourceRangeExclusions,
    ): Definitions {
        val targets = LinkedHashMap<String, String>()
        val ranges = mutableListOf<ProjectionRange>()
        definitionPattern.findAll(source).forEach { match ->
            if (parserExcluded.intersects(match.range.first, match.range.last + 1)) return@forEach
            val label = normalizeLabel(match.groupValues[1])
            if (label.isEmpty()) return@forEach
            val target = match.groupValues[2].ifEmpty { match.groupValues[3] }
            if (target.isEmpty()) return@forEach
            targets.putIfAbsent(label, target)
            if (match.range.last >= match.range.first) {
                ranges += ProjectionRange(match.range.first, match.range.last + 1)
            }
        }
        return Definitions(targets, ranges)
    }

    private fun parseTarget(
        source: String,
        offset: Int,
        label: String,
        definitions: Map<String, String>,
        excluded: SourceRangeExclusions,
    ): ParsedTarget? {
        if (offset >= source.length || excluded.covering(offset) != null) {
            val shortcut = definitions[normalizeLabel(label)] ?: return null
            return ParsedTarget(shortcut, offset, referenceLabel = label)
        }
        return when (source[offset]) {
            '(' -> parseInlineTarget(source, offset, excluded)
            '[' -> parseReferenceTarget(source, offset, label, definitions, excluded)
            else -> definitions[normalizeLabel(label)]?.let { ParsedTarget(it, offset, referenceLabel = label) }
        }
    }

    private fun parseInlineTarget(
        source: String,
        openParen: Int,
        excluded: SourceRangeExclusions,
    ): ParsedTarget? {
        var index = openParen + 1
        while (index < source.length && source[index] in INLINE_SPACE) index += 1
        if (index >= source.length || source[index] == '\n' || excluded.covering(index) != null) return null

        val target: String
        if (source[index] == '<') {
            val start = ++index
            while (index < source.length && source[index] != '>' && source[index] != '\n') {
                if (excluded.covering(index) != null) return null
                index += 1
            }
            if (index >= source.length || source[index] != '>') return null
            target = source.substring(start, index)
            index += 1
        } else {
            val start = index
            var nested = 0
            while (index < source.length) {
                if (excluded.covering(index) != null) return null
                val ch = source[index]
                if (ch == '\n') return null
                if (ch == '\\' && index + 1 < source.length) {
                    index += 2
                    continue
                }
                if (ch == '(') nested += 1
                if (ch == ')') {
                    if (nested == 0) break
                    nested -= 1
                }
                if (nested == 0 && ch in INLINE_SPACE) break
                index += 1
            }
            if (index == start) return null
            target = source.substring(start, index)
        }

        while (index < source.length && source[index] in INLINE_SPACE) index += 1
        if (index >= source.length) return null
        if (source[index] != ')') {
            index = skipOptionalTitle(source, index) ?: return null
            while (index < source.length && source[index] in INLINE_SPACE) index += 1
            if (index >= source.length || source[index] != ')') return null
        }
        return ParsedTarget(target, index + 1)
    }

    private fun skipOptionalTitle(source: String, start: Int): Int? {
        if (start >= source.length) return null
        val opener = source[start]
        val closer = when (opener) {
            '"' -> '"'
            '\'' -> '\''
            '(' -> ')'
            else -> return null
        }
        var index = start + 1
        while (index < source.length && source[index] != '\n') {
            if (source[index] == '\\' && index + 1 < source.length) {
                index += 2
                continue
            }
            if (source[index] == closer) return index + 1
            index += 1
        }
        return null
    }

    private fun parseReferenceTarget(
        source: String,
        openBracket: Int,
        fallbackLabel: String,
        definitions: Map<String, String>,
        excluded: SourceRangeExclusions,
    ): ParsedTarget? {
        val close = findClosingBracket(source, openBracket + 1, excluded) ?: return null
        val explicit = source.substring(openBracket + 1, close)
        val label = explicit.ifEmpty { fallbackLabel }
        val target = definitions[normalizeLabel(label)] ?: return null
        return ParsedTarget(target, close + 1, referenceLabel = label)
    }

    private fun findClosingBracket(
        source: String,
        start: Int,
        excluded: SourceRangeExclusions,
    ): Int? {
        var depth = 0
        var index = start
        while (index < source.length) {
            if (excluded.covering(index) != null) return null
            val ch = source[index]
            if (ch == '\n' && depth == 0) return null
            if (ch == '\\' && index + 1 < source.length) {
                index += 2
                continue
            }
            when (ch) {
                '[' -> depth += 1
                ']' -> if (depth == 0) return index else depth -= 1
            }
            index += 1
        }
        return null
    }

    private fun normalizeLabel(raw: String): String =
        labelWhitespace.replace(raw.trim(), " ").lowercase(Locale.ROOT)

    private fun isPotentialDocumentRelativeImage(target: String): Boolean {
        if (target.isBlank() || target.length > MAX_TARGET_LENGTH) return false
        if (target.any(Character::isISOControl)) return false
        if (target.startsWith('/') || target.startsWith('\\') || target.startsWith("//") || target.startsWith("\\\\")) return false
        if (schemePrefix.containsMatchIn(target)) return false
        return true
    }

    private fun isEscaped(source: String, offset: Int): Boolean {
        var slashes = 0
        var index = offset - 1
        while (index >= 0 && source[index] == '\\') {
            slashes += 1
            index -= 1
        }
        return slashes % 2 == 1
    }

    private data class Definitions(
        val targets: Map<String, String>,
        val ranges: List<ProjectionRange>,
    )

    private data class ParserReference(
        val range: ProjectionRange,
        val destination: ProjectionRange,
        val activation: ProjectionRange?,
    )

    private data class ParsedTarget(
        val target: String,
        val syntaxEnd: Int,
        val referenceLabel: String? = null,
    )

    private const val MAX_TARGET_LENGTH = 4096
    private val INLINE_SPACE = setOf(' ', '\t')
}
