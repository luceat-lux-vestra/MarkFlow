package com.algorist.markflow.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.Editor
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.ui.components.common.JEditorUiComponent
import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.ui.remote.Component
import com.intellij.driver.sdk.ui.remote.Window
import com.intellij.driver.sdk.WaitForException
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForIndicators
import com.intellij.driver.sdk.ui.ui
import com.intellij.driver.sdk.ui.components.common.jcef
import com.intellij.ide.starter.driver.engine.runIdeWithDriver
import com.intellij.ide.starter.models.IdeInfo
import com.intellij.ide.starter.models.TestCase
import com.intellij.ide.starter.project.LocalProjectInfo
import com.intellij.tools.ide.starter.product.idea.ultimate.IdeaUltimate
import com.intellij.ide.starter.plugins.PluginConfigurator
import com.intellij.ide.starter.runner.Starter
import org.junit.jupiter.api.Test
import java.awt.Rectangle
import java.awt.Robot
import java.awt.Toolkit
import java.awt.image.BufferedImage
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import javax.imageio.ImageIO
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Stage D: capture proof only. Missing captures and visual acceptance never become PASS. */
class MarkFlowStarterDifferentialManifestTest {
    private data class NativeCaseCapture(
        val source: String,
        val stamp: Long,
        val nativeViewport: Rectangle,
        val nativeEnvironment: String,
        val nativeRasterGeometry: String,
        val nativeHeadingGeometry: String,
        val reviewAnchorLine: Int?,
    )

    private fun parseKeyValueLines(raw: String): Map<String, String> =
        raw.lineSequence().mapNotNull { line ->
            val split = line.indexOf('=')
            if (split <= 0) null else line.substring(0, split) to line.substring(split + 1)
        }.toMap()

    // #750: evidence only, never another readiness attempt or an acceptance rule.
    // Keep the original wait's returned strings in memory. On success no new
    // driver calls or diagnostic files are produced.
    private class MermaidReferenceWaitObservation {
        private val startedNanos = System.nanoTime()
        private var pollCount = 0
        private var first: String? = null
        private var last: String? = null

        fun observe(value: String): String {
            if (pollCount == 0) first = value
            last = value
            pollCount++
            return value
        }

        fun timeoutLedger(
            failure: Throwable,
            context: String,
        ): String =
            "schema=markflow-reference-mermaid-timeout/v1\n" +
                "original_outcome=FAIL\noriginal_deadline_seconds=25\n" +
                "poll_count=$pollCount\nwait_elapsed_ns=" + (System.nanoTime() - startedNanos) + "\n" +
                context + "\noriginal_exception=" + failure.toString() + "\n" +
                "first_original_result_begin\n" + (first ?: "NOT_OBSERVED").take(4096) +
                "\nfirst_original_result_end\nlast_original_result_begin\n" +
                (last ?: "NOT_OBSERVED").take(4096) + "\nlast_original_result_end\n"
    }

    private fun isMermaidReadinessTimeout(
        failure: WaitForException,
        caseId: String,
    ): Boolean =
        failure.timeout == 25.seconds &&
            failure.errorMessage.startsWith(
                "Failed: Bundled Preview Mermaid SVG rendered for: $caseId. Actual: ",
            )

    private fun waitForMermaidReferenceSvg(
        caseId: String,
        readJs: (String) -> String,
        onReadinessTimeout: (WaitForException, MermaidReferenceWaitObservation) -> Unit,
    ) {
        val waitObservation = MermaidReferenceWaitObservation()
        try {
            if (caseId == "mermaid-flowchart-minimal" || caseId == "mermaid-gantt") {
                val requiredLabel =
                    if (caseId == "mermaid-gantt") {
                        "MarkFlow Example Schedule"
                    } else {
                        "Rendered correctly?"
                    }
                waitFor(
                    message = "Bundled Preview Mermaid SVG rendered for: " + caseId,
                    timeout = 25.seconds,
                    getter = {
                        readJs(mermaidReferenceSvgProbe(requiredLabel)).let(waitObservation::observe)
                    },
                    checker = {
                        it.startsWith("schema=markflow-reference-mermaid-svg-dom-geometry/v1\n")
                    },
                )
            } else {
                waitFor(
                    message = "Bundled Preview Mermaid SVG rendered for: " + caseId,
                    timeout = 25.seconds,
                    getter = {
                        readJs(
                            """
                            (() => {
                              const svgs = Array.from(document.querySelectorAll('svg'));
                              const sized = svgs.filter(svg => {
                                const r = svg.getBoundingClientRect();
                                return r.width > 40 && r.height > 40;
                              });
                              return sized.length > 0 ? 'MERMAID_SVG_READY:' + sized.length : 'WAITING:' + svgs.length;
                            })()
                            """.trimIndent(),
                        ).let(waitObservation::observe)
                    },
                    checker = { it.startsWith("MERMAID_SVG_READY:") },
                )
            }
        } catch (failure: WaitForException) {
            // A nested driver/component "document loaded" wait may also
            // throw WaitForException; preserve it as-is.
            if (!isMermaidReadinessTimeout(failure, caseId)) throw failure
            // This is the SAME original timeout, not a new check. The
            // snapshots happen after failure and cannot reclassify the wait.
            onReadinessTimeout(failure, waitObservation)
            throw failure
        }
    }

    // Exact files owned by this diagnostic (including local runs of its earlier
    // candidate). Clear only these names in each selected Mermaid case directory.
    private fun clearMermaidTimeoutEvidence(destination: Path) {
        for (name in listOf("original", "host", "dom", "persisted-source", "viewport")) {
            Files.deleteIfExists(destination.resolve("reference-mermaid-timeout-$name.txt"))
            Files.deleteIfExists(destination.resolve("reference-mermaid-timeout-$name-unavailable.txt"))
        }
        Files.deleteIfExists(destination.resolve("reference-mermaid-timeout-viewport.png"))
        Files.deleteIfExists(destination.resolve("reference-mermaid-timeout-viewport.pending.png"))
    }

    private class MermaidTimeoutEvidence(
        private val destination: Path,
        private val original: Throwable,
    ) {
        private val diagnosticStartedNanos = System.nanoTime()

        private fun retainFailure(secondary: Exception) {
            // An actual interruption or cancellation is NOT an ordinary failed
            // snapshot. Do not synthesize or clear the interrupt flag, or hide
            // control flow. The already-recorded original timeout stays in the
            // ledger and as a suppressed cause of the control-flow exception.
            if (
                secondary is InterruptedException || secondary is java.util.concurrent.CancellationException ||
                secondary is java.nio.channels.ClosedByInterruptException || Thread.currentThread().isInterrupted
            ) {
                if (secondary !== original) secondary.addSuppressed(original)
                throw secondary
            }
            if (secondary !== original) original.addSuppressed(secondary)
        }

        private fun recordUnavailable(
            name: String,
            secondary: Exception,
        ) {
            retainFailure(secondary)
            try {
                Files.writeString(
                    destination.resolve("reference-mermaid-timeout-$name-unavailable.txt"),
                    "sample_status=UNAVAILABLE\n" + secondary.toString() + "\n",
                    StandardCharsets.UTF_8,
                )
            } catch (writeFailure: java.io.IOException) {
                retainFailure(writeFailure)
            } catch (writeFailure: RuntimeException) {
                retainFailure(writeFailure)
            }
        }

        fun sample(
            name: String,
            capture: () -> String,
        ): Boolean {
            val started = System.nanoTime()
            return try {
                val evidence = capture()
                Files.writeString(
                    destination.resolve("reference-mermaid-timeout-$name.txt"),
                    evidence + "\nsample_status=RECORDED_NOT_ACCEPTANCE\n" +
                        "sample_started_after_timeout_capture_ns=" + (started - diagnosticStartedNanos) + "\n" +
                        "sample_elapsed_ns=" + (System.nanoTime() - started) + "\n",
                    StandardCharsets.UTF_8,
                )
                true
            } catch (secondary: java.io.IOException) {
                recordUnavailable(name, secondary)
                false
            } catch (secondary: RuntimeException) {
                recordUnavailable(name, secondary)
                false
            } catch (secondary: InterruptedException) {
                retainFailure(secondary)
                false
            }
        }
    }

    private fun captureMermaidReferenceTimeout(
        destination: Path,
        original: Throwable,
        ledger: String,
        readPersistedSource: () -> String,
        captureViewport: () -> String,
    ) {
        val evidence = MermaidTimeoutEvidence(destination, original)
        // Store the original timeout before independent local observations.
        // Skip optional work if interrupted or if the primary ledger could not
        // be written. No Driver/EDT/JMX calls, new thread, retry, or wait here.
        if (Thread.currentThread().isInterrupted || !evidence.sample("original") { ledger }) return
        if (Thread.currentThread().isInterrupted) return
        // Prefer the time-sensitive pixel sample before the bounded file read.
        evidence.sample("viewport", captureViewport)
        if (Thread.currentThread().isInterrupted) return
        evidence.sample("persisted-source", readPersistedSource)
    }

    private fun readMermaidTimeoutPersistedSource(
        fixture: Path,
        expectedSource: String,
    ): String {
        // Public, pre-created Starter sandbox fixture only. Persisted bytes do
        // not establish the live Document, browser identity, or DOM at timeout.
        val limit = 1024 * 1024
        val bytes = Files.newInputStream(fixture).use { it.readNBytes(limit + 1) }
        check(bytes.size <= limit) { "Timeout fixture exceeds bounded read" }
        val normalized = String(bytes, StandardCharsets.UTF_8).replace("\r\n", "\n").replace('\r', '\n')
        return "schema=markflow-reference-mermaid-timeout-persisted-source/v1\n" +
            "scope=PERSISTED_SANDBOX_FIXTURE_NOT_LIVE_DOCUMENT\n" +
            "byte_count=" + bytes.size + "\npersisted_source_sha256=" + sha(bytes) + "\n" +
            "persisted_normalized_matches=" + (normalized == expectedSource) + "\n"
    }

    private fun captureMermaidTimeoutViewport(
        destination: Path,
        lastKnownBounds: Rectangle?,
        capture: (Rectangle) -> BufferedImage,
    ): String {
        val bounds = requireNotNull(lastKnownBounds) { "No previously observed reference viewport" }
        require(
            bounds.width in 1..4096 && bounds.height in 1..4096 &&
                bounds.width.toLong() * bounds.height <= 4_194_304L,
        ) { "Timeout capture viewport exceeds bounded area" }
        // Same local Robot screenshot path as the original test, but no driver
        // access or wait-for-idle. This is a later pixel snapshot of the last
        // known viewport, not an assertion about the actual current DOM.
        val image = capture(bounds)
        check(image.width == bounds.width && image.height == bounds.height) { "Timeout viewport geometry mismatch" }
        // A failed encoding/write cannot make a partial image appear to be
        // the completed capture. The selected-case initialization owns both
        // paths; any leftover pending file is not qualified evidence.
        val pending = destination.resolve("reference-mermaid-timeout-viewport.pending.png")
        check(ImageIO.write(image, "png", pending.toFile())) {
            "Unable to encode timeout viewport image"
        }
        Files.move(
            pending,
            destination.resolve("reference-mermaid-timeout-viewport.png"),
            java.nio.file.StandardCopyOption.ATOMIC_MOVE,
        )
        return "schema=markflow-reference-mermaid-timeout-viewport/v1\n" +
            "scope=LAST_KNOWN_REFERENCE_BOUNDS_NOT_ATOMIC_LIVE_DOM_PROOF\n" +
            "bounds=" + bounds.x + "," + bounds.y + "," + bounds.width + "," + bounds.height + "\n" +
            "image=reference-mermaid-timeout-viewport.png\n"
    }

    private fun referenceDomSwapFingerprintProbe(): String =
        """
        (() => {
          const root = document.body || document.documentElement;
          const html = root ? root.innerHTML : '';
          const text = root ? (root.innerText || root.textContent || '') : '';
          let hash = 2166136261 >>> 0;
          for (let i = 0; i < html.length; i++) {
            hash ^= html.charCodeAt(i);
            hash = Math.imul(hash, 16777619) >>> 0;
          }
          const embedCount = document.querySelectorAll('svg, iframe, img').length;
          return [
            'schema=markflow-ref-dom-swap/v1',
            'html_len=' + html.length,
            'html_hash=' + hash.toString(16).padStart(8, '0'),
            'text_len=' + text.length,
            'embed_count=' + embedCount
          ].join('\n');
        })()
        """.trimIndent()

    private fun hasValidReferenceDomSwapFingerprint(raw: String): Boolean {
        val fields = parseKeyValueLines(raw)
        if (fields["schema"] != "markflow-ref-dom-swap/v1") return false
        val htmlLen = fields["html_len"]?.toIntOrNull() ?: return false
        val textLen = fields["text_len"]?.toIntOrNull() ?: return false
        val embedCount = fields["embed_count"]?.toIntOrNull() ?: return false
        val htmlHash = fields["html_hash"] ?: return false
        return htmlLen > 0 && textLen >= 0 && embedCount >= 0 &&
            htmlHash.matches(Regex("[0-9a-f]{8}"))
    }

    private fun referenceDomSwapObserved(previous: String, current: String): Boolean =
        hasValidReferenceDomSwapFingerprint(previous) &&
            hasValidReferenceDomSwapFingerprint(current) &&
            previous != current

    private fun referenceDomSwapNegativeControls(): Boolean {
        val validA = "schema=markflow-ref-dom-swap/v1\nhtml_len=120\nhtml_hash=1a2b3c4d\ntext_len=40\nembed_count=0"
        val validB = "schema=markflow-ref-dom-swap/v1\nhtml_len=180\nhtml_hash=9f8e7d6c\ntext_len=55\nembed_count=1"
        val emptyHtml = "schema=markflow-ref-dom-swap/v1\nhtml_len=0\nhtml_hash=811c9dc5\ntext_len=0\nembed_count=0"
        val wrongSchema = validB.replace("markflow-ref-dom-swap/v1", "wrong-schema/v0")
        return referenceDomSwapObserved(validA, validB) &&
            !referenceDomSwapObserved(validA, validA) &&
            !referenceDomSwapObserved(validA, emptyHtml) &&
            !referenceDomSwapObserved(validA, wrongSchema) &&
            !hasValidReferenceDomSwapFingerprint("NOT_READY")
    }

    // Keep #646's exact native-close predicate and deadline. A timeout remains
    // fatal even if the browser closes during this diagnostic observation.
    private fun awaitBundledReferenceClose(
        message: String,
        evidence: Path,
        closed: () -> Boolean,
        snapshot: () -> String,
    ) {
        try {
            waitFor(
                message = message,
                timeout = 20.seconds,
                getter = closed,
                checker = { it },
            )
        } catch (failure: WaitForException) {
            runCatching {
                Files.writeString(
                    evidence,
                    "phase=native-close-timeout\n" +
                        "observed_at_ms=" + System.currentTimeMillis() + "\n" +
                        snapshot(),
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.APPEND,
                )
            }.exceptionOrNull()?.let { diagnosticFailure ->
                failure.addSuppressed(diagnosticFailure)
            }
            throw failure
        }
    }

    private data class ReviewedSourceTarget(
        val sourceSha256: String,
        val line: Int,
        val startOffset: Int,
        val endOffsetExclusive: Int,
        val text: String,
    )

    // #353: reviewed full-89 acceptance must use exact source-range ownership
    // where one logical target can map to multiple Preview DOM nodes or where the
    // identity owner is a zero-width syntax marker. Routine default capture keeps
    // its existing unordered-list-only behavior; the controlled provider remains
    // on its separate reference path.
    private fun useSourceRangeProbeForCase(
        contract: String,
        caseId: String,
        explicitCaseIds: String?,
        sourceRangeCaptureDiagnostic: Boolean,
    ): Boolean =
        (contract == "capture" && explicitCaseIds != null && sourceRangeCaptureDiagnostic) ||
            (caseId == "md-unordered-list" &&
                (contract == "acceptance" ||
                    (contract == "capture" && explicitCaseIds == null))) ||
            (caseId == "md-nested-list" && contract == "acceptance") ||
            (caseId == "md-fenced-backtick" && contract == "acceptance") ||
            (caseId == "md-fenced-tilde" && contract == "acceptance") ||
            (caseId == "md-fence-length-info" && contract == "acceptance") ||
            (caseId == "md-mermaid-block" && contract == "acceptance") ||
            (caseId == "md-katex-display" && contract == "acceptance") ||
            (caseId == "md-blank-lines-whitespace" && contract == "acceptance") ||
            (caseId == "md-list-marker-variants" && contract == "acceptance")

    // Pure mode/identity regression checks run before starting the real IDE.
    private fun sourceRangeProbeModeNegativeControls(): Boolean =
        useSourceRangeProbeForCase("capture", "md-unordered-list", null, false) &&
            useSourceRangeProbeForCase("acceptance", "md-unordered-list", null, false) &&
            useSourceRangeProbeForCase("acceptance", "md-nested-list", null, false) &&
            useSourceRangeProbeForCase("acceptance", "md-fenced-backtick", null, false) &&
            useSourceRangeProbeForCase("acceptance", "md-fenced-tilde", null, false) &&
            useSourceRangeProbeForCase("acceptance", "md-fence-length-info", null, false) &&
            useSourceRangeProbeForCase("acceptance", "md-mermaid-block", null, false) &&
            useSourceRangeProbeForCase("acceptance", "md-katex-display", null, false) &&
            useSourceRangeProbeForCase("acceptance", "md-blank-lines-whitespace", null, false) &&
            useSourceRangeProbeForCase("acceptance", "md-list-marker-variants", null, false) &&
            !useSourceRangeProbeForCase("controlled-capture", "md-unordered-list", null, false) &&
            !useSourceRangeProbeForCase("controlled-capture", "md-nested-list", null, false) &&
            !useSourceRangeProbeForCase("controlled-capture", "md-fenced-backtick", null, false) &&
            !useSourceRangeProbeForCase("controlled-capture", "md-fenced-tilde", null, false) &&
            !useSourceRangeProbeForCase("controlled-capture", "md-fence-length-info", null, false) &&
            !useSourceRangeProbeForCase("controlled-capture", "md-mermaid-block", null, false) &&
            !useSourceRangeProbeForCase("controlled-capture", "md-katex-display", null, false) &&
            !useSourceRangeProbeForCase("controlled-capture", "md-blank-lines-whitespace", null, false) &&
            !useSourceRangeProbeForCase("controlled-capture", "md-list-marker-variants", null, false) &&
            !useSourceRangeProbeForCase("capture", "md-unordered-list", "md-unordered-list", false) &&
            !useSourceRangeProbeForCase("capture", "md-nested-list", null, false) &&
            !useSourceRangeProbeForCase("capture", "md-fenced-backtick", null, false) &&
            !useSourceRangeProbeForCase("capture", "md-fenced-tilde", null, false) &&
            !useSourceRangeProbeForCase("capture", "md-fence-length-info", null, false) &&
            !useSourceRangeProbeForCase("capture", "md-mermaid-block", null, false) &&
            !useSourceRangeProbeForCase("capture", "md-katex-display", null, false) &&
            !useSourceRangeProbeForCase("capture", "md-blank-lines-whitespace", null, false) &&
            !useSourceRangeProbeForCase("capture", "md-list-marker-variants", null, false) &&
            useSourceRangeProbeForCase("capture", "md-ordered-list", "md-ordered-list", true) &&
            !useSourceRangeProbeForCase("capture", "md-paragraph", null, false) &&
            !useSourceRangeProbeForCase("acceptance", "md-ordered-list", null, false) &&
            !useSourceRangeProbeForCase("controlled-capture", "md-paragraph", null, false)

    private fun mermaidClosingLine(source: String, openingLine: Int): Int {
        val sourceLines = source.split('\n')
        val opening = Regex("^ {0,3}(`{3,}|~{3,})mermaid[ \\t]*$")
            .matchEntire(sourceLines.getOrElse(openingLine) { "" })
            ?: error("#352 selected Mermaid case does not point at its opening fence")
        val fence = opening.groupValues[1]
        return (openingLine + 1 until sourceLines.size).firstOrNull { line ->
            val closing = sourceLines[line].trim()
            closing.length >= fence.length && closing.all { it == fence[0] }
        } ?: error("#352 selected Mermaid case has no closing fence")
    }

    private fun nativeRasterGeometryOwnsSourceLine(
        geometry: String,
        sourceLine: Int,
    ): Boolean {
        val rasterCount = geometry.lineSequence()
            .firstOrNull { it.startsWith("raster_count=") }
            ?.substringAfter('=')?.toIntOrNull()
            ?: return false
        val rasterLines = geometry.lineSequence()
            .filter { it.startsWith("index=") }
            .mapNotNull { row ->
                row.split('\t')
                    .firstOrNull { it.startsWith("source_line_zero_based=") }
                    ?.substringAfter('=')?.toIntOrNull()
            }.toList()
        return rasterLines.size == rasterCount &&
            rasterLines.count { it == sourceLine } == 1
    }

    private fun mermaidRasterReadinessNegativeControls(): Boolean {
        val firstOnly =
            "schema=markflow-native-raster-geometry/v1\nraster_count=1\n" +
                "index=0\tsource_line_zero_based=65\n"
        val both =
            "schema=markflow-native-raster-geometry/v1\nraster_count=2\n" +
                "index=0\tsource_line_zero_based=65\n" +
                "index=1\tsource_line_zero_based=146\n"
        val duplicateTarget =
            "schema=markflow-native-raster-geometry/v1\nraster_count=2\n" +
                "index=0\tsource_line_zero_based=146\n" +
                "index=1\tsource_line_zero_based=146\n"
        val malformed =
            "schema=markflow-native-raster-geometry/v1\nraster_count=2\n" +
                "index=0\tsource_line_zero_based=146\n"
        return mermaidClosingLine("```mermaid\nflowchart LR\n```", 0) == 2 &&
            !nativeRasterGeometryOwnsSourceLine(firstOnly, 146) &&
            nativeRasterGeometryOwnsSourceLine(both, 146) &&
            !nativeRasterGeometryOwnsSourceLine(duplicateTarget, 146) &&
            !nativeRasterGeometryOwnsSourceLine(malformed, 146)
    }

    /**
     * #353: the CEF being native-created and showing does not prove that its
     * pixels own the OS viewport. Three audited controlled-capture screenshots
     * instead showed the IDE tab strip and an intervening Loading overlay.
     *
     * This is a pinned stable IDEA 2026.3 *rejection* oracle, not visual parity.
     * The separate exact-source/browser DOM barrier must also succeed before
     * the final Robot screenshot is retained.
     */
    private fun referenceScreenshotContainsIdeChrome(image: BufferedImage): Boolean {
        if (image.width != 1200 || image.height != 800) return true
        val left = image.width / 6
        val right = image.width * 5 / 6
        var occupiedTop = 0
        var sampledTop = 0
        for (y in 0 until 42 step 3) {
            for (x in left until right step 3) {
                val rgb = image.getRGB(x, y)
                if (((rgb ushr 16) and 0xff) < 235 ||
                    ((rgb ushr 8) and 0xff) < 235 ||
                    (rgb and 0xff) < 235
                ) occupiedTop++
                sampledTop++
            }
        }
        var occupiedSeparator = 0
        var sampledSeparator = 0
        for (x in left until right step 3) {
            val rgb = image.getRGB(x, 38)
            if (((rgb ushr 16) and 0xff) < 240 ||
                ((rgb ushr 8) and 0xff) < 240 ||
                (rgb and 0xff) < 240
            ) occupiedSeparator++
            sampledSeparator++
        }
        // Exact-source run #41391032150: all three polluted references are
        // above 30% / 20%; the 84 uncontaminated references below 7% / 1%.
        return occupiedTop * 100 >= sampledTop * 15 &&
            occupiedSeparator * 100 >= sampledSeparator * 10
    }

    /** Deterministic valid-Preview and IDE-tabs/Loading negative images. */
    private fun controlledReferenceScreenshotNegativeControls(): Boolean {
        val clean = BufferedImage(1200, 800, BufferedImage.TYPE_INT_RGB)
        val graphics = clean.createGraphics()
        try {
            graphics.color = java.awt.Color.WHITE
            graphics.fillRect(0, 0, 1200, 800)
            graphics.color = java.awt.Color.BLACK
            graphics.fillRect(24, 80, 300, 20)
        } finally {
            graphics.dispose()
        }
        if (referenceScreenshotContainsIdeChrome(clean)) return false
        val contaminated = BufferedImage(1200, 800, BufferedImage.TYPE_INT_RGB)
        val ide = contaminated.createGraphics()
        try {
            ide.drawImage(clean, 0, 0, null)
            ide.color = java.awt.Color(225, 229, 238)
            ide.fillRect(200, 0, 800, 42) // native IDE tabs/separator
            ide.color = java.awt.Color(240, 242, 245)
            ide.fillRect(560, 360, 105, 76) // Loading overlay
            ide.color = java.awt.Color.GRAY
            ide.drawString("Loading...", 574, 423)
        } finally {
            ide.dispose()
        }
        return referenceScreenshotContainsIdeChrome(contaminated) &&
            referenceScreenshotContainsIdeChrome(
                BufferedImage(1199, 800, BufferedImage.TYPE_INT_RGB)
            )
    }

    private class Case(
        val id: String, val parent: String, val domain: String, val classification: String,
        val path: String, val bytes: ByteArray, val line: Int, val blockHash: String?,
        val visualExpectation: String, val comparable: Boolean,
        val sourceTarget: ReviewedSourceTarget? = null,
    )

    private data class AcceptanceDecision(
        val caseId: String,
        val manifestId: String,
        val sourceSha256: String,
        val blockSha256: String,
        val classification: String,
        val visualExpectation: String,
        val reviewResult: String,
        val evidenceSourceHead: String,
        val evidenceRunId: String,
        val reviewNote: String,
    )

    private val reviewedAcceptanceLedgerHeader =
        "case_id\tmanifest_case_id\tsource_sha256\tblock_sha256\tclassification\t" +
            "visual_reference_expectation\treview_result\tevidence_source_head\t" +
            "evidence_run_id\treview_note"

    // Observational only: keep proof order and original readiness predicates/deadlines.
    // Counts distinguish attempted and normally returned calls; elapsed includes failures.
    private class ReadinessTimings {
        private data class Sample(var calls: Int = 0, var returned: Int = 0, var nanos: Long = 0)
        private val phases = linkedMapOf<String, Sample>()

        fun <T> measure(phase: String, action: () -> T): T {
            val sample = phases.getOrPut(phase) { Sample() }
            sample.calls++
            val start = System.nanoTime()
            try {
                val result = action()
                sample.returned++
                return result
            } finally {
                sample.nanos += System.nanoTime() - start
            }
        }

        fun fields(): String = phases.entries.joinToString(" ") { (phase, sample) ->
            "${phase}_calls=${sample.calls} ${phase}_returned=${sample.returned} ${phase}_ns=${sample.nanos}"
        }
    }

    @Test
    fun boundedManifestCasesCaptureActualReferenceAndNative() {
        val root = Path.of("").toAbsolutePath().normalize()
        val manifest = Files.readAllBytes(root.resolve("fixtures/differential-acceptance/corpus.tsv"))
        val inventory = inventory(root, String(manifest, StandardCharsets.UTF_8))
        check(inventory.map { it.parent }.toSet().size == 88)
        check(inventory.map { it.id }.toSet().size == inventory.size)
        check(headingSourceIdentityNegativeControls()) { "Stage E2 heading-geometry negative controls failed" }
        check(renderedHeadingBoxNegativeControls()) { "Stage E5 native/DOM box identity negative controls failed" }
        check(followingTextAnchorNegativeControls()) { "Stage E6 paragraph-anchor negative controls failed" }
        check(candidateRasterScaleNegativeControls()) { "Stage E3 raster scale controls failed" }
        check(headingInkRasterNegativeControls()) { "Stage E16 heading raster-ink negative controls failed" }
        check(nativeHeadingPaintAllocationNegativeControls()) {
            "Stage E16/E19 controlled-B heading allocation negative controls failed"
        }
        check(headingInkVerticalNegativeControls()) { "Stage E19 heading raster Y negative controls failed" }
        check(controlledReferenceAnchorViewportNegativeControls()) {
            "#353 bundled Preview source-target full-viewport negative controls failed"
        }
        check(referencePaintSourceProofNegativeControls()) {
            "Reference first-paint source readiness negative controls failed"
        }
        check(acceptanceLedgerNegativeControls()) {
            "Full #353 acceptance-ledger negative controls failed"
        }
        check(sourceRangeProbeModeNegativeControls()) {
            "#353 exact source-range Preview probe mode/identity contract drifted"
        }
        check(mermaidRasterReadinessNegativeControls()) {
            "#353 source-owned Mermaid raster readiness controls failed"
        }
        check(controlledReferenceScreenshotNegativeControls()) {
            "#353 controlled reference OS screenshot negative controls failed"
        }
        check(referenceDomSwapNegativeControls()) {
            "#698 single-instance bundled Preview DOM swap negative controls failed"
        }
        // Stage D capture completion and full #353 acceptance are separate
        // contracts. Never infer release approval from a successful bounded
        // source-identical capture of only a bounded subset of 89 expanded cases.
        val contract = System.getProperty("markflow.differential.contract") ?: "capture"
        require(contract in setOf("capture", "acceptance", "controlled-capture")) {
            "Unknown differential contract: $contract"
        }
        // Expand one sequential real-IDE session rather than adding CI shards.
        // These ten cases remain CAPTURED_UNVERIFIED, not full #353 release acceptance.
        // #352's retained subset covers Gantt + sequence + class/state plus both large-flowchart
        // blocks so actual native geometry/scroll evidence includes normal, wide and tall diagrams.
        val defaultIds = "md-atx-headings-h1-h6,mermaid-flowchart-minimal,mermaid-gantt" +
            ",md-setext-headings,md-unordered-list,mermaid-sequence" +
            ",mermaid-class,mermaid-state,mermaid-flowchart-large--block-01" +
            ",mermaid-flowchart-large--block-02"
        val explicitCaseIds = System.getProperty("markflow.differential.caseIds")
        val selectedIds = if (contract == "acceptance" || contract == "controlled-capture") {
            check(explicitCaseIds == null) {
                "Full #353 acceptance cannot be reduced with differentialCaseIds"
            }
            inventory.map { it.id }
        } else {
            (explicitCaseIds ?: defaultIds).split(',').map { it.trim() }
        }
        check(selectedIds.isNotEmpty() && selectedIds.toSet().size == selectedIds.size)
        val sourceOwnershipDiagnostic =
            System.getProperty("markflow.differential.sourceOwnershipDiagnostic") == "true"
        val sourceRangeCaptureDiagnostic =
            System.getProperty("markflow.differential.sourceRangeCaptureDiagnostic") == "true"
        val representativeSourceCaseIds = setOf(
            "md-atx-headings-h1-h6",
            "md-paragraph",
            "md-unordered-list",
            "md-ordered-list",
            "md-nested-list",
            "md-task-list",
            "md-blockquote",
            "md-table-basic",
            "md-autolink",
            "md-fenced-backtick",
        )
        check(!(sourceOwnershipDiagnostic && sourceRangeCaptureDiagnostic)) {
            "#497 ownership and #498 source-range diagnostics are mutually exclusive"
        }
        if (sourceOwnershipDiagnostic) {
            check(contract == "capture" && explicitCaseIds != null) {
                "#497 source-ownership diagnostics require an explicit bounded capture"
            }
            check(selectedIds.size == representativeSourceCaseIds.size &&
                selectedIds.toSet() == representativeSourceCaseIds) {
                "#497 source-ownership diagnostic case set drifted: " + selectedIds
            }
        }
        if (sourceRangeCaptureDiagnostic) {
            check(contract == "capture" && explicitCaseIds != null) {
                "#498 source-range capture diagnostics require an explicit bounded capture"
            }
            check(selectedIds.size == representativeSourceCaseIds.size &&
                selectedIds.toSet() == representativeSourceCaseIds) {
                "#498 source-range capture diagnostic case set drifted: " + selectedIds
            }
        }
        if (contract == "capture" && explicitCaseIds == null) {
            val mermaidLayoutCohort = setOf(
                "mermaid-gantt",
                "mermaid-sequence",
                "mermaid-class",
                "mermaid-state",
                "mermaid-flowchart-large--block-01",
                "mermaid-flowchart-large--block-02",
            )
            check(mermaidLayoutCohort.all(selectedIds::contains)) {
                "#352 default layout cohort was silently reduced"
            }
        }
        val indexed = inventory.associateBy { it.id }
        val reviewFixture = "fixtures/visual-review/typical-markdown-document.md"
        val reviewBytes = Files.readAllBytes(root.resolve(reviewFixture))
        val reviewCases = if (contract == "capture" && explicitCaseIds == null) {
            listOf(
                Case("md-general-document-start", "review-only-general-document",
                    "markdown", "supported", reviewFixture, reviewBytes, 0, null,
                    "source-anchored-geometry", true),
                Case("md-general-document-middle", "review-only-general-document",
                    "markdown", "supported", reviewFixture, reviewBytes, 30, null,
                    "source-anchored-geometry", true),
                Case("md-general-document-end", "review-only-general-document",
                    "markdown", "supported", reviewFixture, reviewBytes, 60, null,
                    "source-anchored-geometry", true),
            )
        } else emptyList()
        check(reviewCases.map { it.id }.toSet().size == reviewCases.size &&
            reviewCases.none { it.id in indexed })
        val selected = reviewCases +
            selectedIds.map { requireNotNull(indexed[it]) { "Unknown case: " + it } }
        // Full WYSIWYG audit preparation: every supported, Preview-comparable
        // Markdown case gets a deterministic display anchor derived from the
        // reviewed markdown-anchors.tsv inventory. A reference definition has
        // no rendered DOM row of its own, so review its visible consumer in the
        // same exact fixture instead of manufacturing a Preview target.
        val visualAnchorOverrides = mapOf(
            "md-reference-definition" to 5,
        )
        val supportedComparableMarkdown = inventory.filter {
            it.domain == "markdown" &&
                it.classification == "supported" &&
                it.comparable &&
                it.visualExpectation == "source-anchored-geometry"
        }
        val reviewedSourceAnchorLines = supportedComparableMarkdown.associate { entry ->
            entry.id to (visualAnchorOverrides[entry.id] ?: entry.line)
        }
        check(reviewedSourceAnchorLines.keys ==
            supportedComparableMarkdown.map { it.id }.toSet()) {
            "Supported comparable Markdown source-anchor inventory drifted"
        }
        check(visualAnchorOverrides.keys.all(reviewedSourceAnchorLines::containsKey)) {
            "Visual source-anchor override is outside supported comparable Markdown"
        }
        val referenceDefinition = indexed.getValue("md-reference-definition")
        check(
            String(referenceDefinition.bytes, StandardCharsets.UTF_8)
                .split('\n').getOrNull(reviewedSourceAnchorLines.getValue("md-reference-definition")) ==
                "A [reference link][guide] and a collapsed [reference link][]."
        ) { "Reference-definition visible consumer anchor drifted" }
        val expectedNonComparableIds = setOf(
            "md-raw-html-hostile",
            "mermaid-agentflow",
        )
        if (contract == "capture") {
            check(selected.all { it.comparable && it.classification == "supported" })
        } else {
            check(reviewCases.isEmpty() && selected.size == inventory.size)
            check(selected.map { it.id }.toSet() == inventory.map { it.id }.toSet())
            val nonComparableIds = inventory.filter { !it.comparable }.map { it.id }.toSet()
            check(nonComparableIds == expectedNonComparableIds) {
                "Full-corpus IntelliJ Preview comparability inventory changed: " +
                    nonComparableIds.sorted()
            }
        }
        // Isolated controlled-reference migration proof. Never substitute this for
        // reviewed full acceptance or silently turn on a second reference renderer.
        val controlledFullCorpus = contract == "controlled-capture"
        val pilotIds = System.getProperty("markflow.differential.controlledCaseId")
            ?.takeIf { it.isNotBlank() }?.split(',')?.map { it.trim() }?.toSet()
        check(!controlledFullCorpus || pilotIds == null) {
            "Full controlled corpus must not be reduced to a pilot subset"
        }
        val controlledCaseIds = if (controlledFullCorpus) {
            inventory.filter { it.comparable }.map { it.id }.toSet()
        } else pilotIds
        if (pilotIds != null) {
            check(contract == "capture" && pilotIds.isNotEmpty() &&
                pilotIds.all {
                    it in setOf("md-atx-headings-h1-h6", "mermaid-flowchart-minimal")
                } && selectedIds.containsAll(pilotIds)) {
                "Controlled manifest DOM pilot requires selected H1-H6 / minimal Mermaid cases"
            }
        }
        if (controlledFullCorpus) {
            check(selected.size == 89 && controlledCaseIds?.size == 87) {
                "89-case controlled scope or Manifest preview classification changed"
            }
        }
        val sourceHead = ProcessBuilder("git", "rev-parse", "HEAD")
            .directory(root.toFile()).start().let {
                val actual = it.inputStream.bufferedReader().readText().trim()
                check(it.waitFor() == 0 && actual.matches(Regex("[0-9a-f]{40}")))
                actual
            }
        System.getenv("STARTER_SOURCE_SHA")?.takeIf { it.isNotBlank() }?.let {
            check(it == sourceHead) { "Non-authoritative Starter source checkout" }
        }
        val plugin = Path.of(requireNotNull(System.getProperty("path.to.build.plugin")))
        val version = requireNotNull(System.getProperty("markflow.test.platformVersion"))
        check(version == "2026.3")
        val output = root.resolve("build/e2e-evidence/derived-content/differential-manifest")
        Files.createDirectories(output)
        val progressFile = System.getenv("MARKFLOW_DIFFERENTIAL_PROGRESS_FILE")
            ?.takeIf { it.isNotBlank() }
            ?.let { raw ->
                val candidate = Path.of(raw)
                if (candidate.isAbsolute) candidate.normalize() else root.resolve(candidate).normalize()
            }
        // Keep the first three TSV columns stable for the existing watchdog.
        // The fourth is the selected-corpus ordinal, so a live PR log can show
        // exactly which case is running even if the IDE fails before artifacts upload.
        var currentCaseNumber = 0
        val totalCaseCount = selected.size
        fun heartbeat(phase: String, caseId: String = "-") {
            val target = progressFile ?: return
            target.parent?.let { parent -> Files.createDirectories(parent) }
            Files.writeString(
                target,
                System.currentTimeMillis().toString() + "\t" + phase + "\t" + caseId +
                    "\tcase=" + currentCaseNumber + "/" + totalCaseCount + "\n",
                StandardCharsets.UTF_8,
                java.nio.file.StandardOpenOption.CREATE,
                java.nio.file.StandardOpenOption.APPEND,
            )
        }
        heartbeat("test-start")
        val states = inventory.associate { it.id to "NOT_EXECUTED" }.toMutableMap()
        val structuralFailures = mutableListOf<String>()
        val sandbox = Files.createTempDirectory("markflow-353-manifest-")
        val project = sandbox.resolve("project")
        var failure: Throwable? = null
        // Fatal per-case driver failures are deferred until the IDE has closed cleanly.
        // Throwing them from inside useDriverAndCloseIde makes Starter start expensive
        // failure diagnostics against an already-degraded IDE before evidence is staged.
        var deferredDriverFailure: Throwable? = null
        try {
            val base = root.resolve("src/integrationTest/resources/projects/markdown-smoke")
            check(base.toFile().copyRecursively(project.toFile(), overwrite = true))
            // Full-corpus fixtures intentionally keep source bytes unchanged while
            // resolving their reviewed relative local-image references inside the
            // sandbox. Host-resource behavior must not degrade merely because the
            // original fixture lived in a different repository directory.
            writeDeterministicLocalImage(project.resolve("visual-proof.png"))
            writeDeterministicLocalImage(project.resolve("images/example.png"))
            // The heading font-size reflow probe uses the same production policy as every
            // other file. No fixture name or VM property is allowed to select alternate behavior.
            selected.firstOrNull { it.id == "md-atx-headings-h1-h6" }?.let { heading ->
                val productFixture = project.resolve("heading-layout-product.md")
                check(!Files.exists(productFixture))
                Files.write(productFixture, heading.bytes)
            }
            if (!controlledFullCorpus) {
                selected.filter { it.comparable }
                    .sortedBy { if (it.id.startsWith("mermaid-")) 0 else 1 }
                    .firstOrNull()
                    ?.let { firstComparable ->
                        val sharedRefFixture = project.resolve("__markflow_bundled_reference__.md")
                        check(!Files.exists(sharedRefFixture)) {
                            "Shared bundled reference fixture collision"
                        }
                        Files.write(sharedRefFixture, firstComparable.bytes)
                    }
            }
            Files.deleteIfExists(output.resolve("shared-reference-close-lifecycle.txt"))
            Files.deleteIfExists(output.resolve("shared-reference-close-failure.txt"))
            selected.forEach { entry ->
                val target = project.resolve(entry.id + ".md")
                check(!Files.exists(target)) { "Capture fixture collision" }
                Files.write(target, entry.bytes)
                val dest = output.resolve(entry.id)
                Files.createDirectories(dest)
                // A local rerun may reuse this case directory. Never retain
                // first-paint DOM proof from an earlier execution.
                Files.deleteIfExists(dest.resolve("reference-first-paint-dom.txt"))
                Files.deleteIfExists(dest.resolve("reference-first-paint-dom-before-recovery.txt"))
                if (entry.id.startsWith("mermaid-")) clearMermaidTimeoutEvidence(dest)
                Files.write(dest.resolve("source.md"), entry.bytes)
                Files.writeString(dest.resolve("identity.txt"),
                    "case_id=" + entry.id + "\nmanifest_id=" + entry.parent +
                    "\nclassification=" + entry.classification +
                    "\nvisual_reference_expectation=" + entry.visualExpectation +
                    "\nintellij_preview=" + (if (entry.comparable) "yes" else "no") +
                    "\nfixture=" + entry.path +
                    "\nsource_sha256=" + sha(entry.bytes) +
                    "\nblock_sha256=" + (entry.blockHash ?: "none") +
                    "\nsource_line_zero_based=" + entry.line +
                    "\nreview_source_line_zero_based=" +
                    (reviewedSourceAnchorLines[entry.id]?.toString() ?: "none") +
                    "\nsource_head=" + sourceHead +
                    "\nmanifest_sha256=" + sha(manifest) + "\n")
            }
            prepareMarkdownFixtureProject(project)
            heartbeat("starter-launch")
            val context = Starter.newContext(
                testName = when (contract) {
                    "acceptance" -> "markflow-353-full-manifest-real-pairs"
                    "controlled-capture" -> "markflow-353-full-controlled-manifest"
                    else -> "markflow-353-bounded-manifest-real-pairs"
                },
                testCase = starterTestCase(version, project)
            ).apply {
                PluginConfigurator(this).installPluginFromPath(plugin)
            }.applyVMOptionsPatch {
                addSystemProperty("ide.browser.jcef.enabled", true)
                addSystemProperty("ide.browser.jcef.testMode.enabled", true)
                // Keep IntelliJ's default global JSQuery pool (0).
                // The bundled MarkdownJCEFHtmlPanel configures 20 slots on its OWN
                // JBCefClient before native browser creation; no global override needed.
                addSystemProperty("idea.trust.all.projects", true)
                addSystemProperty("jb.consents.confirmation.enabled", false)
                addSystemProperty("sun.java2d.uiScale", "1.0")
                addSystemProperty("ide.ui.scale", "1.0")
            }
            val expectedIdeaExecutable = starterIdeExecutable(context)
            // Separate the in-project capture engine from the Starter process owner.
            // The caller still owns launch, close, deferred failure, and summary finalization.
            fun Driver.captureManifestInOpenProject(driverLaunchStart: Long) {
                val driverCallbackNanos = System.nanoTime() - driverLaunchStart
                val startupTimings = ReadinessTimings()
                try {
                    startupTimings.measure("initial_indicators") { waitForIndicators(5.minutes) }
                } finally {
                    println(
                        "MARKFLOW_MANIFEST_STARTUP_TIMING schema=markflow-manifest-startup-timing/v1" +
                            " source_head=" + sourceHead + " contract=" + contract +
                            " launch_to_driver_callback_ns=" + driverCallbackNanos +
                            " " + startupTimings.fields()
                    )
                }
                verifyMarkdownFixtureProject(this, project)
                heartbeat("ide-ready")
                val driver = this
                val markFlow = MarkFlowIdeDriver(driver)
                val visual = driver.utility(DifferentialManifestVisualRemote::class)
                val preview = driver.utility(DifferentialManifestPreviewRemote::class)
                val ownedReference = if (controlledCaseIds != null) {
                    driver.utility(DifferentialOwnedReferenceRemote::class)
                } else null
                val rendererLifecycle = driver.utility(DifferentialRendererLifecycleRemote::class)
                val rendererBaseline = driver.withContext(OnDispatcher.EDT) {
                    rendererLifecycle.liveRuntimeCount()
                }
                check(rendererBaseline == 0) {
                    "MarkFlow derived JCEF runtime leaked before #353 corpus start: $rendererBaseline"
                }
                val diagnostics = MarkFlowStarterDifferentialPreviewSmokeTest()
                val robot = Robot()
                fun stabilizeNativeCaptureViewport(
                    editor: Editor,
                    caseId: String,
                    boundary: String,
                    timings: ReadinessTimings,
                ): Rectangle {
                    var lastObserved: Rectangle? = null
                    for (attempt in 1..3) {
                        timings.measure("${boundary}_normalize") {
                            driver.withContext(OnDispatcher.EDT) {
                                visual.normalizeViewportForCapture(editor)
                            }
                        }
                        timings.measure("${boundary}_idle") { robot.waitForIdle() }
                        val first = timings.measure("${boundary}_geometry") {
                            driver.withContext(OnDispatcher.EDT) {
                                Rectangle(
                                    visual.contentScreenX(editor),
                                    visual.contentScreenY(editor),
                                    visual.contentWidth(editor),
                                    visual.contentHeight(editor),
                                )
                            }
                        }
                        lastObserved = first
                        if (first.width == 1200 && first.height == 760) {
                            // Require the normalized viewport to survive another idle/layout
                            // boundary before accepting it as evidence/capture geometry.
                            timings.measure("${boundary}_idle") { robot.waitForIdle() }
                            val confirmed = timings.measure("${boundary}_geometry") {
                                driver.withContext(OnDispatcher.EDT) {
                                    Rectangle(
                                        visual.contentScreenX(editor),
                                        visual.contentScreenY(editor),
                                        visual.contentWidth(editor),
                                        visual.contentHeight(editor),
                                    )
                                }
                            }
                            lastObserved = confirmed
                            if (confirmed.width == 1200 && confirmed.height == 760) {
                                return confirmed
                            }
                        }
                    }
                    error(
                        "Native capture viewport did not stabilize at 1200x760 for " +
                            caseId + " boundary=" + boundary + " observed=" + lastObserved
                    )
                }
                check(driver.withContext(OnDispatcher.EDT) {
                    preview.rasterGeometryNegativeControls()
                }) { "Stage D raster geometry negative controls failed" }
                check(driver.withContext(OnDispatcher.EDT) {
                    preview.nativeHeadingGeometryNegativeControls()
                }) { "Stage E1 source-span geometry negative controls failed" }
                check(driver.withContext(OnDispatcher.EDT) {
                    preview.rasterScrollNegativeControls()
                }) { "Stage E18 scroll-reachability negative controls failed" }
                check(driver.withContext(OnDispatcher.EDT) {
                    preview.sourceAnchorViewportNegativeControls()
                }) { "Stage E31 source-anchor viewport negative controls failed" }
                driver.withContext(OnDispatcher.EDT) { visual.prepareEditorChromeBeforeOpen() }
                val nativeCaptures = mutableMapOf<String, NativeCaseCapture>()
                for (index in selected.indices) {
                    val entry = selected[index]
                    currentCaseNumber = index + 1
                    val dest = output.resolve(entry.id)
                    states[entry.id] = "CAPTURE_FAILED"
                    heartbeat("case-start", entry.id)
                    val caseTimings = ReadinessTimings()
                    var caseEditor:
                        com.intellij.driver.sdk.ui.components.common.JEditorUiComponent? = null
                    var caseRemoteEditor: Editor? = null
                    var caseStamp: Long? = null
                    var caseFailure: Throwable? = null
                    var controlledPlatformPreviewBaseline: String? = null
                    try {
                        val editor = markFlow.openMarkdown(entry.id + ".md")
                        caseEditor = editor
                        markFlow.assertProductionProjectionAttached(editor)
                        val remoteEditor = editor.editor
                        caseRemoteEditor = remoteEditor
                        val source = String(entry.bytes, StandardCharsets.UTF_8)
                        check(markFlow.source(editor) == source)
                        val targetMermaidClosingLine = if (entry.domain == "mermaid") {
                            mermaidClosingLine(source, entry.line)
                        } else null
                        val stamp = markFlow.modificationStamp(editor)
                        caseStamp = stamp
                        heartbeat("case-opened", entry.id)
                        val runtime = driver.withContext(OnDispatcher.EDT) {
                            preview.jcefRuntimeEvidence()
                        }
                        Files.writeString(dest.resolve("jcef-runtime-evidence.txt"), runtime)
                        check(starterAppArmorProfileMatches(runtime, expectedIdeaExecutable)) {
                            "IDE runtime is not confined by the exact Starter-resolved AppArmor profile"
                        }
                        caseTimings.measure("native_prepare") {
                            driver.withContext(OnDispatcher.EDT) { visual.prepare(remoteEditor) }
                        }
                        // Caret outside the Mermaid fence avoids hiding its rendered inlay.
                        markFlow.resetToSingleCaret(editor, source.length)
                        driver.withContext(OnDispatcher.EDT) {
                            preview.showNativeAtSourceLine(remoteEditor, entry.line)
                        }
                        if (controlledFullCorpus) {
                            val before = driver.withContext(OnDispatcher.EDT) {
                                check(preview.nativeShowing(remoteEditor)) {
                                    "Controlled corpus must start with visible native Editor"
                                }
                                preview.previewLifecycleEvidence(remoteEditor)
                            }
                            Files.writeString(
                                dest.resolve("platform-preview-before-controlled.txt"), before
                            )
                            check(before.lineSequence().any {
                                it == "panel_component_showing=false"
                            }) {
                                "Platform Preview visibly active before controlled capture: " +
                                    entry.id
                            }
                            controlledPlatformPreviewBaseline = before
                        }
                        caseTimings.measure("native_derived_ready") {
                            waitFor(
                                message = "Native derived capture readiness: " + entry.id,
                                timeout = 50.seconds,
                                getter = { driver.withContext(OnDispatcher.EDT) {
                                    visual.visualEvidence(remoteEditor)
                                } },
                                checker = { evidence ->
                                    val values = evidence.split(';').mapNotNull { token ->
                                        val pieces = token.split('=')
                                        if (pieces.size == 2) pieces[1].toIntOrNull()?.let {
                                            pieces[0] to it
                                        } else null
                                    }.toMap()
                                    values["derivedPending"] == 0 &&
                                        (entry.domain != "mermaid" ||
                                            (values["derivedDecoded"] ?: 0) > 0)
                                }
                            )
                        }
                        targetMermaidClosingLine?.let { closingLine ->
                            caseTimings.measure("native_mermaid_ready") {
                                waitFor(
                                    message = "Native source-owned Mermaid raster readiness: " + entry.id,
                                    timeout = 20.seconds,
                                    getter = { driver.withContext(OnDispatcher.EDT) {
                                        preview.nativeRasterGeometry(remoteEditor)
                                    } },
                                    checker = { geometry ->
                                        nativeRasterGeometryOwnsSourceLine(geometry, closingLine)
                                    }
                                )
                            }
                        }
                        heartbeat("case-native-ready", entry.id)
                        driver.withContext(OnDispatcher.EDT) {
                            visual.normalizeEditorChromeForCapture(remoteEditor)
                        }
                        // Every supported/comparable Markdown case now carries an
                        // exact reviewed display anchor. Keep the caret inactive and
                        // navigate the real source-owned native presentation instead of
                        // moving into hidden Markdown merely to make it visible.
                        val reviewAnchorLine = reviewedSourceAnchorLines[entry.id]
                        if (reviewAnchorLine != null) {
                            driver.withContext(OnDispatcher.EDT) {
                                preview.showNativeAtSourceLine(remoteEditor, reviewAnchorLine)
                            }
                            caseTimings.measure("native_anchor_ready") {
                                waitFor(
                                    message = "Native reviewed source anchor visible: " + entry.id,
                                    timeout = 15.seconds,
                                    getter = { driver.withContext(OnDispatcher.EDT) {
                                        preview.nativeSourceAnchorViewport(remoteEditor, reviewAnchorLine)
                                    } },
                                    checker = { it.lineSequence().any { line ->
                                        line == "anchor_visible=true"
                                    } }
                                )
                            }
                            val anchorViewport = driver.withContext(OnDispatcher.EDT) {
                                preview.nativeSourceAnchorViewport(remoteEditor, reviewAnchorLine)
                            }
                            check(anchorViewport.lineSequence().any {
                                it == "anchor_visible=true"
                            }) { "Reviewed native source anchor is outside capture viewport" }
                            Files.writeString(
                                dest.resolve("native-source-anchor-viewport.txt"),
                                anchorViewport, StandardCharsets.UTF_8
                            )
                        }
                        stabilizeNativeCaptureViewport(
                            remoteEditor,
                            entry.id,
                            "before-native-evidence",
                            caseTimings,
                        )
                        val nativeEnvironment = driver.withContext(OnDispatcher.EDT) {
                            visual.environmentIdentity(remoteEditor)
                        }
                        val nativeRasterGeometry = driver.withContext(OnDispatcher.EDT) {
                            preview.nativeRasterGeometry(remoteEditor)
                        }
                        // Source-line coordinates and real heading inlay dimensions are
                        // observed only from the installed native production projection.
                        // These are NOT matched to platform DOM coordinates yet.
                        val nativeHeadingGeometry = driver.withContext(OnDispatcher.EDT) {
                            preview.nativeHeadingSourceGeometry(remoteEditor)
                        }
                        val measuredHeadings = nativeHeadingGeometry.lineSequence()
                            .firstOrNull { it.startsWith("measured_atx_heading_count=") }
                            ?.substringAfter('=')?.toIntOrNull()
                            ?: error("Stage E1 heading ledger is not parseable")
                        if (entry.id == "md-atx-headings-h1-h6") {
                            check(measuredHeadings == 6) {
                                "Stage E1 requires all six installed H1-H6 heading presentations"
                            }
                        }
                        Files.writeString(
                            dest.resolve("native-heading-source-geometry.txt"),
                            nativeHeadingGeometry, StandardCharsets.UTF_8
                        )
                        val nativePresentationWidth = nativeRasterGeometry.lineSequence()
                            .firstOrNull { it.startsWith("mermaid_presentation_width=") }
                            ?.substringAfter('=')?.toIntOrNull()
                            ?.takeIf { it > 0 }
                            ?: error("Stage D normalized Mermaid presentation width is not parseable")
                        val rasterCount = nativeRasterGeometry.lineSequence()
                            .firstOrNull { it.startsWith("raster_count=") }
                            ?.substringAfter('=')?.toIntOrNull()
                            ?: error("Stage D native raster geometry is not parseable")
                        val rasterRecords = nativeRasterGeometry.lineSequence()
                            .filter { it.startsWith("index=") }
                            .map { row ->
                                row.split('\t').associate { field ->
                                    val parts = field.split('=', limit = 2)
                                    check(parts.size == 2) { "Malformed native raster geometry" }
                                    parts[0] to parts[1]
                                }
                            }.toList()
                        check(rasterRecords.size == rasterCount) {
                            "Stage D raster count does not match measured records"
                        }
                        val targetRasterRecord = if (entry.domain == "mermaid") {
                            check(rasterCount >= 1) {
                                "Stage D Mermaid case has no measured native raster inlays"
                            }
                            // A manifest case identifies one Mermaid fence even when its Markdown
                            // file contains multiple fences. Native raster inlays are installed at
                            // each projection's source end, so resolve the exact target by that
                            // fence's closing source line instead of assuming one raster per file.
                            val closingLine = requireNotNull(targetMermaidClosingLine) {
                                "#352 Mermaid target closing line was not resolved"
                            }
                            val matches = rasterRecords.filter { record ->
                                record["source_line_zero_based"]?.toIntOrNull() == closingLine
                            }
                            check(matches.size == 1) {
                                "#352 target Mermaid block has no unique installed raster: " +
                                    entry.id + " closingLine=" + closingLine +
                                    " rasterLines=" + rasterRecords.map { it["source_line_zero_based"] }
                            }
                            matches.single()
                        } else null
                        Files.writeString(
                            dest.resolve("native-raster-geometry.txt"),
                            nativeRasterGeometry, StandardCharsets.UTF_8
                        )
                        if (entry.id == "mermaid-gantt") {
                            check(rasterCount == 1) { "Gantt must own exactly one measured native raster" }
                            val fields = requireNotNull(targetRasterRecord)
                            fun size(name: String): Int =
                                requireNotNull(fields[name]?.toIntOrNull()) { "Missing Gantt " + name }
                            val iw = size("intrinsic_width")
                            val ih = size("intrinsic_height")
                            val dw = size("displayed_width")
                            val dh = size("displayed_height")
                            if (ganttRasterExceededCandidateScale(iw, ih, dw, dh)) {
                                structuralFailures += listOf(
                                    entry.id, "CANDIDATE_GANTT_MAX_UPSCALE_X2",
                                    dw.toString() + "x" + dh,
                                    (iw * 2L).toString() + "x" + (ih * 2L)
                                ).joinToString("\t")
                            }
                            // Gantt x-axis geometry must be rendered from the actual native
                            // editor presentation width, not a hidden JCEF parent or fixed canvas.
                            if (iw != nativePresentationWidth) {
                                structuralFailures += listOf(
                                    entry.id, "GANTT_RENDER_WIDTH_VIEWPORT_MISMATCH",
                                    iw.toString(), nativePresentationWidth.toString()
                                ).joinToString("\t")
                            }
                        }
                        val native = stabilizeNativeCaptureViewport(
                            remoteEditor,
                            entry.id,
                            "before-native-screenshot",
                            caseTimings,
                        )
                        if (reviewAnchorLine != null) {
                            // Recheck at the actual screenshot boundary; prior inlay
                            // convergence must not be mistaken for a retained viewport.
                            val evidence = driver.withContext(OnDispatcher.EDT) {
                                preview.nativeSourceAnchorViewport(remoteEditor, reviewAnchorLine)
                            }
                            Files.writeString(dest.resolve("native-source-anchor-viewport.txt"),
                                evidence, StandardCharsets.UTF_8)
                            check(evidence.lineSequence().any { it == "anchor_visible=true" }) {
                                "Reviewed native source anchor drifted before screenshot"
                            }
                        }
                        check(ImageIO.write(robot.createScreenCapture(native), "png",
                            dest.resolve("markflow.png").toFile()))
                        // E18: physically scroll to each boundary of the same native
                        // decoded inlay, then retain the observable viewport and
                        // screenshots. Never infer true reachability from only the
                        // first (1200x760) screenshot. The source/caret are immutable.
                        if (entry.domain == "mermaid") {
                            val targetRasterIndex = requireNotNull(
                                targetRasterRecord?.get("index")?.toIntOrNull()
                            ) { "#352 target Mermaid raster index is unavailable" }
                            check(targetRasterIndex in 0 until rasterCount)
                            val beforeScroll = driver.withContext(OnDispatcher.EDT) {
                                preview.nativeVerticalScrollOffset(remoteEditor)
                            }
                            val beforeCaret = driver.withContext(OnDispatcher.EDT) {
                                preview.primaryCaretOffset(remoteEditor)
                            }
                            try {
                                for (edge in listOf("TOP", "BOTTOM")) {
                                    waitFor(
                                        message = "E18 real inlay " + edge + " reachable: " + entry.id,
                                        timeout = 15.seconds,
                                        getter = { driver.withContext(OnDispatcher.EDT) {
                                            preview.nativeRasterScrollProbe(
                                                remoteEditor, targetRasterIndex, edge
                                            )
                                        } },
                                        checker = { ledger -> ledger.lineSequence().any {
                                            it == "edge_visible=true"
                                        } }
                                    )
                                    val ledger = driver.withContext(OnDispatcher.EDT) {
                                        preview.nativeRasterScrollProbe(
                                            remoteEditor, targetRasterIndex, edge
                                        )
                                    }
                                    check(ledger.lineSequence().any { it == "edge_visible=true" }) {
                                        "E18 native raster " + edge + " never entered the viewport"
                                    }
                                    Files.writeString(
                                        dest.resolve("native-scroll-" + edge.lowercase() + ".txt"),
                                        ledger, StandardCharsets.UTF_8
                                    )
                                    caseTimings.measure("native_scroll_idle") { robot.waitForIdle() }
                                    check(ImageIO.write(
                                        robot.createScreenCapture(native), "png",
                                        dest.resolve("native-scroll-" + edge.lowercase() + ".png").toFile()
                                    ))
                                }
                            } finally {
                                driver.withContext(OnDispatcher.EDT) {
                                    preview.restoreNativeVerticalScroll(remoteEditor, beforeScroll)
                                }
                                waitFor(
                                    message = "E18 native scroll restored: " + entry.id,
                                    timeout = 15.seconds,
                                    getter = { driver.withContext(OnDispatcher.EDT) {
                                        preview.nativeVerticalScrollOffset(remoteEditor)
                                    } },
                                    checker = { it == beforeScroll }
                                )
                            }
                            check(driver.withContext(OnDispatcher.EDT) {
                                preview.sourceText(remoteEditor) == source &&
                                    preview.sourceStamp(remoteEditor) == stamp &&
                                    preview.primaryCaretOffset(remoteEditor) == beforeCaret
                            }) { "E18 scroll probe altered the authoritative source/caret" }
                        }
                        heartbeat("case-native-evidence-complete", entry.id)
                        // First migrate the source-bound lifecycle inside the existing manifest
                        // runner without replacing its old DOM geometry or acceptance ledger.
                        // This reference is closed natively before any platform Preview opens.
                        if (controlledCaseIds?.contains(entry.id) == true) {
                            val owned = requireNotNull(ownedReference)
                            val ownedDest = dest.resolve("controlled-reference")
                            Files.createDirectories(ownedDest)
                            val journal = ownedDest.resolve("native-events.tsv")
                            val closeMarker = ownedDest.resolve("native-close.marker")
                            val expectedSha = sha(entry.bytes)
                            heartbeat("case-owned-reference-open-start", entry.id)
                            val opened = driver.withContext(OnDispatcher.EDT) {
                                owned.openCorpusReference(
                                    remoteEditor, entry.id, expectedSha, entry.line,
                                    journal.toString(), closeMarker.toString()
                                )
                            }
                            Files.writeString(ownedDest.resolve("open.txt"), opened)
                            check(opened.contains("scope=CONTROLLED_CORPUS_EXISTING_NATIVE_EDITOR\n") &&
                                opened.contains("source_sha256=$expectedSha\n"))
                            waitFor(
                                message = "Manifest-owned JCEF native creation: " + entry.id,
                                timeout = 20.seconds,
                                getter = { driver.withContext(OnDispatcher.EDT) {
                                    owned.snapshot().contains("native_created=true\n")
                                } },
                                checker = { it }
                            )
                            val created = driver.withContext(OnDispatcher.EDT) { owned.snapshot() }
                            Files.writeString(ownedDest.resolve("native-created.txt"), created)
                            check(created.lineSequence().single {
                                it.startsWith("cef_native_id=")
                            }.substringAfter('=').toInt() > 0)
                            heartbeat("case-owned-reference-native-created", entry.id)
                            if (!controlledFullCorpus || entry.id in
                                setOf("md-atx-headings-h1-h6", "mermaid-flowchart-minimal")
                            ) {
                            var probe: Path? = null
                            var requests = 0
                            waitFor(
                                message = "Manifest-owned H1-H6 DOM text: " + entry.id,
                                timeout = 20.seconds,
                                getter = {
                                    val current = probe
                                    when {
                                        current == null -> {
                                            requests++
                                            val next = ownedDest.resolve("dom-$requests.txt")
                                            driver.withContext(OnDispatcher.EDT) {
                                                owned.requestRenderedText(next.toString())
                                            }
                                            probe = next
                                            false
                                        }
                                        !Files.exists(current) -> false
                                        else -> {
                                            val text = Files.readString(current)
                                            if ((entry.id == "md-atx-headings-h1-h6" &&
                                                    text.contains("Heading level 1") &&
                                                    text.contains("Paragraph after H6.")) ||
                                                (entry.id == "mermaid-flowchart-minimal" &&
                                                    text.contains("Rendered correctly?"))) {
                                                Files.writeString(ownedDest.resolve("dom-proof.txt"),
                                                    "first_heading=true\nlast_paragraph=true\n")
                                                true
                                            } else {
                                                probe = null
                                                false
                                            }
                                        }
                                    }
                                },
                                checker = { it }
                            )
                            }
                            val bounds = driver.withContext(OnDispatcher.EDT) {
                                owned.bounds().split(',').map(String::toInt)
                            }
                            check(bounds.size == 4)
                            // Preserve the genuine first-paint failure. A blank real CEF
                            // screenshot must never be promoted to CAPTURED_UNVERIFIED.
                            // Probe that *same* CEF only on failure to distinguish a
                            // rendered but off-screen DOM from a stalled renderer.
                            heartbeat("case-owned-reference-first-paint-start", entry.id)
                            val firstPaintFailure = runCatching {
                                waitFor(
                                    message = "Manifest-owned bundled JCEF first paint: " + entry.id,
                                    timeout = 20.seconds,
                                    getter = {
                                        robot.waitForIdle()
                                        val image = robot.createScreenCapture(
                                            Rectangle(bounds[0], bounds[1], bounds[2], bounds[3])
                                        )
                                        check(ImageIO.write(image, "png",
                                            ownedDest.resolve("pre-dom-first-paint.png").toFile()))
                                        diagnostics.referenceHasVisibleContent(image)
                                    },
                                    checker = { it }
                                )
                            }.exceptionOrNull()
                            if (firstPaintFailure == null) {
                                heartbeat("case-owned-reference-first-paint-complete", entry.id)
                            } else {
                                heartbeat("case-owned-reference-first-paint-failed", entry.id)
                            }
                            if (firstPaintFailure != null) {
                                val diagnostic = ownedDest.resolve("first-paint-failure.txt")
                                Files.writeString(
                                    diagnostic,
                                    "schema=markflow-controlled-jcef-first-paint-failure/v1\n" +
                                        "case_id=" + entry.id + "\n" +
                                        "source_sha256=$expectedSha\n" +
                                        "first_paint=FAIL\n" +
                                        "reason=" + firstPaintFailure.javaClass.name + ": " +
                                            firstPaintFailure.message + "\n" +
                                        "phase=before-dom-diagnostic\n" +
                                        driver.withContext(OnDispatcher.EDT) { owned.snapshot() }
                                )
                                // A failed diagnostic is *not* a recovery path: retain
                                // both its error and the original first-paint exception.
                                val domFailure = runCatching {
                                    val probePath = ownedDest.resolve(
                                        "first-paint-dom-diagnostic.txt"
                                    )
                                    driver.withContext(OnDispatcher.EDT) {
                                        owned.requestDomProbe(
                                            "generic-dom-geometry",
                                            controlledReferenceGenericDomProbe(
                                                entry.domain == "mermaid"
                                            ),
                                            probePath.toString()
                                        )
                                    }
                                    waitFor(
                                        message = "Failed-paint exact CEF DOM callback: " + entry.id,
                                        timeout = 8.seconds,
                                        getter = {
                                            Files.exists(probePath) &&
                                                Files.exists(
                                                    Path.of(probePath.toString() + ".identity")
                                                )
                                        },
                                        checker = { it }
                                    )
                                }.exceptionOrNull()
                                // The captured OS pixels and the exact CEF's
                                // JavaScript may disagree. Record that distinction
                                // instead of relabeling a blank screen as a PASS.
                                val bitmap = ImageIO.read(
                                    ownedDest.resolve("pre-dom-first-paint.png").toFile()
                                )
                                check(bitmap != null &&
                                    bitmap.width == bounds[2] && bitmap.height == bounds[3]) {
                                    "Failed first-paint screenshot is unreadable"
                                }
                                val baseRgb = bitmap.getRGB(0, 0)
                                var uniformPixels = true
                                pixelScan@ for (y in 0 until bitmap.height) {
                                    for (x in 0 until bitmap.width) {
                                        if (bitmap.getRGB(x, y) != baseRgb) {
                                            uniformPixels = false
                                            break@pixelScan
                                        }
                                    }
                                }
                                val probePath = ownedDest.resolve(
                                    "first-paint-dom-diagnostic.txt"
                                )
                                val probeIdentityPath = Path.of(
                                    probePath.toString() + ".identity"
                                )
                                val probeContents = if (domFailure == null &&
                                    Files.isRegularFile(probePath) &&
                                    Files.isRegularFile(probeIdentityPath)) {
                                    Files.readString(probePath)
                                } else ""
                                val identityContents = if (Files.isRegularFile(probeIdentityPath)) {
                                    Files.readString(probeIdentityPath)
                                } else ""
                                val sourceBoundDom = domFailure == null &&
                                    probeContents.startsWith(
                                        "schema=markflow-controlled-reference-generic-dom/v2\n"
                                    ) && identityContents.lineSequence().any {
                                        it == "case_id=" + entry.id
                                    } && identityContents.lineSequence().any {
                                        it == "source_sha256=$expectedSha"
                                    } && identityContents.lineSequence().any {
                                        it == "browser_identity=" + created.lineSequence().single {
                                            line -> line.startsWith("browser_identity=")
                                        }.substringAfter('=')
                                    } && identityContents.contains("status=OK\n")
                                val priorPaintedSameSource = selected.filter {
                                    it.id != entry.id &&
                                        states[it.id] == "CAPTURED_UNVERIFIED" &&
                                        it.bytes.contentEquals(entry.bytes)
                                }.map { it.id }
                                val visualClassification = when {
                                    uniformPixels && sourceBoundDom ->
                                        "UNIFORM_OS_SURFACE_WITH_LIVE_SOURCE_BOUND_DOM"
                                    uniformPixels -> "UNIFORM_OS_SURFACE_DOM_NOT_PROVEN"
                                    sourceBoundDom -> "NONUNIFORM_OS_SURFACE_WITH_LIVE_DOM"
                                    else -> "FIRST_PAINT_FAILED_UNCLASSIFIED"
                                }
                                Files.writeString(
                                    diagnostic,
                                    "phase=after-dom-diagnostic\n" +
                                        "diagnostic_result=" +
                                            (if (domFailure == null) "CALLBACK_RECORDED" else
                                                "FAILED_" + domFailure.javaClass.name) + "\n" +
                                        "visual_classification=$visualClassification\n" +
                                        "os_screenshot_width=" + bitmap.width + "\n" +
                                        "os_screenshot_height=" + bitmap.height + "\n" +
                                        "os_screenshot_uniform_rgb=" +
                                            (if (uniformPixels) Integer.toHexString(baseRgb)
                                             else "NONUNIFORM") + "\n" +
                                        "source_bound_dom_proven=$sourceBoundDom\n" +
                                        "previously_painted_same_source_cases=" +
                                            (if (priorPaintedSameSource.isEmpty()) "NONE" else
                                                priorPaintedSameSource.joinToString(",")) + "\n" +
                                        driver.withContext(OnDispatcher.EDT) { owned.snapshot() },
                                    StandardCharsets.UTF_8,
                                    java.nio.file.StandardOpenOption.APPEND
                                )
                                throw firstPaintFailure
                            }

                            // Additional browser-bound geometry evidence; the historical
                            // Driver-selected platform Preview path remains diagnostic only.
                            fun captureOwnedProbe(
                                name: String,
                                script: String,
                                schema: String,
                                accept: (String) -> Boolean = { true },
                            ) {
                                var current: Path? = null
                                var attempts = 0
                                waitFor(
                                    message = "Source-bound controlled JCEF $name: " + entry.id,
                                    timeout = 30.seconds,
                                    getter = {
                                        val path = current
                                        when {
                                            path == null -> {
                                                attempts++
                                                val next = ownedDest.resolve("$name-$attempts.txt")
                                                driver.withContext(OnDispatcher.EDT) {
                                                    owned.requestDomProbe(name, script, next.toString())
                                                }
                                                current = next
                                                false
                                            }
                                            !Files.exists(Path.of(path.toString() + ".identity")) -> false
                                            else -> {
                                                val text = Files.readString(path)
                                                val identity = Files.readString(
                                                    Path.of(path.toString() + ".identity")
                                                )
                                                val claims = listOf(
                                                    "probe_name=$name", "case_id=" + entry.id,
                                                    "source_sha256=$expectedSha",
                                                    "query_browser_bound=true", "status=OK"
                                                ) + created.lineSequence().filter {
                                                    it.startsWith("browser_identity=") ||
                                                        it.startsWith("cef_identity=") ||
                                                        it.startsWith("cef_native_id=")
                                                }.toList()
                                                check(claims.all { claim ->
                                                    identity.lineSequence().any { it == claim }
                                                }) { "Controlled DOM callback not from created browser/source" }
                                                if (!text.startsWith(schema + "\n") ||
                                                    !accept(text)) {
                                                    current = null
                                                    false
                                                } else {
                                                    Files.writeString(ownedDest.resolve("$name.txt"),
                                                        text + "\n")
                                                    Files.writeString(ownedDest.resolve("$name.identity"),
                                                        identity)
                                                    true
                                                }
                                            }
                                        }
                                    },
                                    checker = { it }
                                )
                            }
                            if (entry.id == "md-atx-headings-h1-h6") {
                                captureOwnedProbe(
                                    "heading-dom-geometry", headingReferenceDomProbe,
                                    "schema=markflow-reference-heading-dom-geometry/v1"
                                )
                                captureOwnedProbe(
                                    "following-paragraph-dom-geometry", followingParagraphDomProbe,
                                    "schema=markflow-reference-paragraph-text-range/v1"
                                )
                            } else if (entry.id == "mermaid-flowchart-minimal") {
                                captureOwnedProbe(
                                    "mermaid-svg-dom-geometry",
                                    mermaidReferenceSvgProbe("Rendered correctly?"),
                                    "schema=markflow-reference-mermaid-svg-dom-geometry/v1"
                                )
                            } else {
                                check(controlledFullCorpus)
                                captureOwnedProbe(
                                    "generic-dom-geometry",
                                    controlledReferenceGenericDomProbe(entry.domain == "mermaid"),
                                    "schema=markflow-controlled-reference-generic-dom/v2"
                                )
                                Files.writeString(
                                    ownedDest.resolve("dom-proof.txt"),
                                    "schema=markflow-controlled-reference-dom-proof/v1\n" +
                                        "case_id=" + entry.id + "\n" +
                                        "source_sha256=$expectedSha\n" +
                                        "probe_name=generic-dom-geometry\n" +
                                        "result=CAPTURED_UNVERIFIED\n"
                                )
                            }
                            if (entry.id == "md-autolink") {
                                val sourceOffset = source.split('\n')
                                    .take(entry.line).sumOf { it.length + 1 }
                                val scrollEvidence = driver.withContext(OnDispatcher.EDT) {
                                    owned.scrollToSourceAnchor()
                                }
                                Files.writeString(
                                    ownedDest.resolve("source-anchor-scroll.txt"),
                                    scrollEvidence, StandardCharsets.UTF_8
                                )
                                captureOwnedProbe(
                                    "source-anchor-viewport",
                                    controlledReferenceSourceAnchorViewportProbe(sourceOffset),
                                    "schema=markflow-controlled-reference-source-anchor-viewport/v1",
                                ) { evidence ->
                                    evidence.lineSequence().any { line ->
                                        line == "target_visible=true"
                                    }
                                }
                                val anchorEvidence = Files.readString(
                                    ownedDest.resolve("source-anchor-viewport.txt")
                                )
                                check(anchorEvidence.lineSequence().any {
                                    it == "target_visible=true"
                                }) {
                                    "Reviewed bundled Preview source anchor is outside capture viewport"
                                }
                                // The source-anchor viewport is now checked before
                                // the common post-DOM reviewed screenshot below.
                            }
                            val probeSnapshot = driver.withContext(OnDispatcher.EDT) {
                                owned.snapshot()
                            }
                            Files.writeString(ownedDest.resolve("dom-probes-complete.txt"),
                                probeSnapshot)
                            val completedProbes = probeSnapshot.lineSequence().single {
                                it.startsWith("dom_probe_completed=")
                            }.substringAfter('=').toInt()
                            check(probeSnapshot.contains("dom_probe_pending=false\n") &&
                                completedProbes >=
                                    (if (entry.id == "md-atx-headings-h1-h6") 2 else 1)
                            ) { "Controlled DOM callback barrier incomplete" }
                            // The initial nonblank image is only diagnostic. No
                            // CAPTURED_UNVERIFIED case may retain it as its reference.
                            // This barrier follows exact-browser/source-bound DOM probes
                            // and, when required, a source-target viewport scroll check.
                            check(probeSnapshot.contains("source_sha256=$expectedSha\n") &&
                                probeSnapshot.contains("native_created=true\n") &&
                                probeSnapshot.contains("panel_showing=true\n") &&
                                probeSnapshot.contains("callback_failure=NONE\n") &&
                                !probeSnapshot.contains("cef_closed=true\n") &&
                                created.lineSequence().filter {
                                    it.startsWith("browser_identity=") ||
                                        it.startsWith("cef_identity=")
                                }.all { owner -> probeSnapshot.lineSequence().any { it == owner } }) {
                                "Reviewed OS capture has no live exact-source/browser owner"
                            }
                            heartbeat("case-owned-reference-reviewed-paint-start", entry.id)
                            waitFor(
                                message = "Exact-browser reviewed OS reference paint: " + entry.id,
                                timeout = 20.seconds,
                                getter = {
                                    robot.waitForIdle()
                                    val image = robot.createScreenCapture(
                                        Rectangle(bounds[0], bounds[1], bounds[2], bounds[3])
                                    )
                                    if (!diagnostics.referenceHasVisibleContent(image) ||
                                        referenceScreenshotContainsIdeChrome(image)) {
                                        false
                                    } else {
                                        check(ImageIO.write(image, "png",
                                            ownedDest.resolve("intellij-preview.png").toFile()))
                                        true
                                    }
                                },
                                checker = { it }
                            )
                            Files.writeString(
                                ownedDest.resolve("reviewed-os-paint-proof.txt"),
                                "schema=markflow-controlled-reference-reviewed-os-paint/v1\n" +
                                    "case_id=" + entry.id + "\n" +
                                    "source_sha256=$expectedSha\n" +
                                    "reference_browser_identity=" +
                                    created.lineSequence().single {
                                        it.startsWith("browser_identity=")
                                    }.substringAfter('=') + "\n" +
                                    "exact_source_dom_barrier=COMPLETE\n" +
                                    "known_ide_chrome_pattern=ABSENT\n" +
                                    "result=CAPTURED_UNVERIFIED\n"
                            )
                            heartbeat("case-owned-reference-reviewed-paint-complete", entry.id)
                            heartbeat("case-owned-reference-close-start", entry.id)
                            val disposed = driver.withContext(OnDispatcher.EDT) { owned.close() }
                            Files.writeString(ownedDest.resolve("wrapper-disposed.txt"), disposed)
                            check(disposed.contains("jbcef_disposed=true\n"))
                            waitFor(
                                message = "Manifest-owned native onBeforeClose: " + entry.id,
                                timeout = 20.seconds,
                                getter = { Files.exists(closeMarker) },
                                checker = { it }
                            )
                            val closeProof = Files.readString(closeMarker)
                            check(closeProof.lineSequence().any { it == "on_before_close=true" } &&
                                created.lineSequence().filter { it.startsWith("cef_identity=") ||
                                    it.startsWith("browser_identity=") }.all { identity ->
                                    closeProof.lineSequence().any { it == identity }
                                })
                            waitFor(
                                message = "Manifest-owned CEF fully closed: " + entry.id,
                                timeout = 20.seconds,
                                getter = { driver.withContext(OnDispatcher.EDT) {
                                    owned.snapshot().contains("cef_closed=true\n")
                                } },
                                checker = { it }
                            )
                            val finished = driver.withContext(OnDispatcher.EDT) { owned.finish() }
                            Files.writeString(ownedDest.resolve("native-closed.txt"), finished)
                            check(finished.contains("native_before_close=true\n") &&
                                finished.contains("cef_closed=true\n") &&
                                finished.contains("callback_failure=NONE\n"))
                            heartbeat("case-owned-reference-native-close-complete", entry.id)
                            check(markFlow.source(editor) == source &&
                                markFlow.modificationStamp(editor) == stamp &&
                                !markFlow.isDirty(editor) &&
                                Files.readAllBytes(project.resolve(entry.id + ".md"))
                                    .contentEquals(entry.bytes))
                            Files.writeString(ownedDest.resolve("result.txt"),
                                "result=CAPTURED_UNVERIFIED\ncase_id=${entry.id}\n" +
                                    "source_sha256=$expectedSha\nnative_closed=true\n" +
                                    "full_differential_acceptance=false\n")
                            heartbeat("case-owned-reference-complete", entry.id)
                            if (controlledFullCorpus) {
                                states[entry.id] = "CAPTURED_UNVERIFIED"
                                heartbeat("case-controlled-evidence-complete", entry.id)
                            }
                        }
                        if (controlledFullCorpus && !entry.comparable) {
                            Files.writeString(
                                dest.resolve("reference-disposition.txt"),
                                "schema=markflow-differential-reference-disposition/v1\n" +
                                    "case_id=" + entry.id + "\n" +
                                    "classification=" + entry.classification + "\n" +
                                    "intellij_preview=NOT_APPLICABLE_BY_MANIFEST\n" +
                                    "result=CAPTURED_UNVERIFIED\n"
                            )
                            states[entry.id] = "CAPTURED_UNVERIFIED"
                            heartbeat("case-controlled-no-reference", entry.id)
                        }
                        if (!controlledFullCorpus) {
                        // E11: keep the measured FIT_TO_VIEWPORT capture as A, then
                        // measure the *same* production Editor with the existing
                        // SHRINK_TO_FIT setting as B. This is a test-only A/B:
                        // no new rendering implementation or relaxed acceptance.
                        if (entry.id == "mermaid-flowchart-minimal" || entry.id == "mermaid-gantt") {
                            val originalSource = source
                            val originalStamp = stamp
                            driver.withContext(OnDispatcher.EDT) {
                                visual.setMermaidSizeModeForDifferential(
                                    remoteEditor, "SHRINK_TO_FIT"
                                )
                            }
                            fun rasterRecord(geometry: String): Map<String, Int> {
                                val rows = geometry.lineSequence()
                                    .filter { it.startsWith("index=") }.toList()
                                check(rows.size == 1) { "E11 requires one real native raster" }
                                return rows.single().split('\t').associate { field ->
                                    val values = field.split('=', limit = 2)
                                    check(values.size == 2) { "E11 raster ledger malformed" }
                                    values[0] to requireNotNull(values[1].toIntOrNull()) {
                                        "E11 raster ledger value missing"
                                    }
                                }
                            }
                            val originalRaster = rasterRecord(nativeRasterGeometry)
                            // Mermaid's size mode also changes SVG useMaxWidth;
                            // the renderer may legitimately generate a different
                            // *intrinsic* PNG. Never assume FIT and SHRINK rasters
                            // are byte-/dimension-identical. Compare each mode
                            // against its own genuine decoded PNG instead.
                            waitFor(
                                message = "E11 real-IDE native SHRINK_TO_FIT settled",
                                timeout = 50.seconds,
                                getter = { driver.withContext(OnDispatcher.EDT) {
                                    runCatching {
                                        val visualState = visual.visualEvidence(remoteEditor)
                                        val raster = rasterRecord(
                                            preview.nativeRasterGeometry(remoteEditor)
                                        )
                                        visualState.contains("derivedPending=0") &&
                                            raster.getValue("displayed_width") in
                                                1..raster.getValue("intrinsic_width") &&
                                            raster.getValue("displayed_height") in
                                                1..raster.getValue("intrinsic_height")
                                    }.getOrDefault(false)
                                } },
                                checker = { it }
                            )
                            val shrinkEvidence = driver.withContext(OnDispatcher.EDT) {
                                preview.nativeRasterGeometry(remoteEditor)
                            }
                            val shrinkRaster = rasterRecord(shrinkEvidence)
                            check(shrinkRaster.getValue("displayed_width") in
                                    1..shrinkRaster.getValue("intrinsic_width") &&
                                shrinkRaster.getValue("displayed_height") in
                                    1..shrinkRaster.getValue("intrinsic_height")) {
                                "E11 SHRINK_TO_FIT enlarged or collapsed the rendered PNG"
                            }
                            check(shrinkRaster.getValue("bounds_width") >
                                    shrinkRaster.getValue("displayed_width") &&
                                shrinkRaster.getValue("bounds_height") >
                                    shrinkRaster.getValue("displayed_height")) {
                                "E11 must measure the Mermaid raster separately from its padded inlay"
                            }
                            Files.writeString(
                                dest.resolve("mermaid-shrink-native-raster-geometry.txt"),
                                shrinkEvidence
                            )
                            robot.waitForIdle()
                            check(ImageIO.write(robot.createScreenCapture(native), "png",
                                dest.resolve("mermaid-shrink-native.png").toFile()))
                            Files.writeString(
                                dest.resolve("mermaid-fit-versus-shrink-diagnostic.tsv"),
                                "schema=markflow-mermaid-real-ide-size-mode-ab/v1\n" +
                                    "gate=DIAGNOSTIC_ONLY_NO_REVIEWED_VISUAL_BASELINE\n" +
                                    "case_id\tmode\tintrinsic_width_px\tintrinsic_height_px\t" +
                                    "displayed_width_px\tdisplayed_height_px\n" +
                                    listOf(entry.id, "FIT_TO_VIEWPORT",
                                        originalRaster.getValue("intrinsic_width"),
                                        originalRaster.getValue("intrinsic_height"),
                                        originalRaster.getValue("displayed_width"),
                                        originalRaster.getValue("displayed_height"))
                                        .joinToString("\t") + "\n" +
                                    listOf(entry.id, "SHRINK_TO_FIT",
                                        shrinkRaster.getValue("intrinsic_width"),
                                        shrinkRaster.getValue("intrinsic_height"),
                                        shrinkRaster.getValue("displayed_width"),
                                        shrinkRaster.getValue("displayed_height"))
                                        .joinToString("\t") + "\n"
                            )
                            // Source authority, caret and mod stamp must survive
                            // the size-mode change; restore the original mode so
                            // subsequent cases are not coupled through settings.
                            check(driver.withContext(OnDispatcher.EDT) {
                                preview.sourceText(remoteEditor) == originalSource &&
                                    preview.sourceStamp(remoteEditor) == originalStamp
                            }) { "E11 mode A/B mutated the authoritative source" }
                            driver.withContext(OnDispatcher.EDT) {
                                visual.setMermaidSizeModeForDifferential(
                                    remoteEditor, "FIT_TO_VIEWPORT"
                                )
                            }
                        }

                        // #352: FIT_TO_VIEWPORT is intentionally the overview mode. For the
                        // representative wide/tall large-flowchart blocks, prove the documented
                        // detail mode really preserves the decoded raster size and that every
                        // oversized edge is reachable in the actual IntelliJ editor.
                        if (entry.id == "mermaid-flowchart-large--block-01" ||
                            entry.id == "mermaid-flowchart-large--block-02") {
                            val originalSource = source
                            val originalStamp = stamp
                            val targetSourceLine = requireNotNull(
                                targetRasterRecord?.get("source_line_zero_based")?.toIntOrNull()
                            ) { "#352 target source line unavailable before ACTUAL_SIZE_SCROLL" }
                            val beforeVertical = driver.withContext(OnDispatcher.EDT) {
                                preview.nativeVerticalScrollOffset(remoteEditor)
                            }
                            val beforeHorizontal = driver.withContext(OnDispatcher.EDT) {
                                preview.nativeHorizontalScrollOffset(remoteEditor)
                            }
                            var actualFailure: Throwable? = null
                            try {
                                driver.withContext(OnDispatcher.EDT) {
                                    visual.setMermaidSizeModeForDifferential(
                                        remoteEditor, "ACTUAL_SIZE_SCROLL"
                                    )
                                }
                                fun actualRecords(geometry: String): List<Map<String, String>> =
                                    geometry.lineSequence().filter { it.startsWith("index=") }
                                        .map { row ->
                                            row.split('\t').associate { field ->
                                                val values = field.split('=', limit = 2)
                                                check(values.size == 2) {
                                                    "#352 ACTUAL raster ledger malformed"
                                                }
                                                values[0] to values[1]
                                            }
                                        }.toList()
                                waitFor(
                                    message = "#352 ACTUAL_SIZE_SCROLL preserves intrinsic raster: " + entry.id,
                                    timeout = 50.seconds,
                                    getter = { driver.withContext(OnDispatcher.EDT) {
                                        runCatching {
                                            val state = visual.visualEvidence(remoteEditor)
                                            val rows = actualRecords(
                                                preview.nativeRasterGeometry(remoteEditor)
                                            )
                                            val target = rows.single {
                                                it["source_line_zero_based"]?.toIntOrNull() ==
                                                    targetSourceLine
                                            }
                                            state.contains("derivedPending=0") &&
                                                target["displayed_width"] == target["intrinsic_width"] &&
                                                target["displayed_height"] == target["intrinsic_height"]
                                        }.getOrDefault(false)
                                    } },
                                    checker = { it }
                                )
                                val actualGeometry = driver.withContext(OnDispatcher.EDT) {
                                    preview.nativeRasterGeometry(remoteEditor)
                                }
                                val actualRows = actualRecords(actualGeometry)
                                val actualTarget = actualRows.single {
                                    it["source_line_zero_based"]?.toIntOrNull() == targetSourceLine
                                }
                                val actualIndex = requireNotNull(
                                    actualTarget["index"]?.toIntOrNull()
                                )
                                check(actualTarget["displayed_width"] == actualTarget["intrinsic_width"] &&
                                    actualTarget["displayed_height"] == actualTarget["intrinsic_height"]) {
                                    "#352 ACTUAL_SIZE_SCROLL did not retain exact decoded raster dimensions"
                                }
                                Files.writeString(
                                    dest.resolve("mermaid-actual-native-raster-geometry.txt"),
                                    actualGeometry, StandardCharsets.UTF_8
                                )
                                driver.withContext(OnDispatcher.EDT) {
                                    preview.restoreNativeVerticalScroll(remoteEditor, beforeVertical)
                                    preview.restoreNativeHorizontalScroll(remoteEditor, beforeHorizontal)
                                }
                                robot.waitForIdle()
                                check(ImageIO.write(
                                    robot.createScreenCapture(native), "png",
                                    dest.resolve("mermaid-actual-native.png").toFile()
                                ))
                                for (edge in listOf("TOP", "BOTTOM")) {
                                    val ledger = waitFor(
                                        message = "#352 ACTUAL vertical edge reachable: " +
                                            entry.id + " " + edge,
                                        timeout = 20.seconds,
                                        getter = { driver.withContext(OnDispatcher.EDT) {
                                            preview.nativeRasterScrollProbe(
                                                remoteEditor, actualIndex, edge
                                            )
                                        } },
                                        checker = { it.lineSequence().any { row ->
                                            row == "edge_visible=true"
                                        } }
                                    )
                                    Files.writeString(
                                        dest.resolve(
                                            "mermaid-actual-scroll-" + edge.lowercase() + ".txt"
                                        ),
                                        ledger, StandardCharsets.UTF_8
                                    )
                                }
                                for (edge in listOf("LEFT", "RIGHT")) {
                                    val ledger = waitFor(
                                        message = "#352 ACTUAL horizontal edge reachable: " +
                                            entry.id + " " + edge,
                                        timeout = 20.seconds,
                                        getter = { driver.withContext(OnDispatcher.EDT) {
                                            preview.nativeRasterHorizontalScrollProbe(
                                                remoteEditor, actualIndex, edge
                                            )
                                        } },
                                        checker = { it.lineSequence().any { row ->
                                            row == "edge_visible=true"
                                        } }
                                    )
                                    Files.writeString(
                                        dest.resolve(
                                            "mermaid-actual-scroll-" + edge.lowercase() + ".txt"
                                        ),
                                        ledger, StandardCharsets.UTF_8
                                    )
                                }
                                check(driver.withContext(OnDispatcher.EDT) {
                                    preview.sourceText(remoteEditor) == originalSource &&
                                        preview.sourceStamp(remoteEditor) == originalStamp
                                }) { "#352 ACTUAL size/scroll probes mutated authoritative source" }
                            } catch (cause: Throwable) {
                                actualFailure = cause
                                throw cause
                            } finally {
                                val cleanup = runCatching {
                                    driver.withContext(OnDispatcher.EDT) {
                                        preview.restoreNativeVerticalScroll(
                                            remoteEditor, beforeVertical
                                        )
                                        preview.restoreNativeHorizontalScroll(
                                            remoteEditor, beforeHorizontal
                                        )
                                        visual.setMermaidSizeModeForDifferential(
                                            remoteEditor, "FIT_TO_VIEWPORT"
                                        )
                                    }
                                }
                                val cleanupError = cleanup.exceptionOrNull()
                                if (cleanupError != null) {
                                    if (actualFailure == null) throw cleanupError
                                    actualFailure.addSuppressed(cleanupError)
                                }
                            }
                        }
                        // FULL_CORPUS_CASE_EDITOR_LIFECYCLE_SINGLE_OWNER:
                        // Do not close the primary case editor here. The finally block below owns
                        // the only lifecycle transition for it: hide bundled Preview, prove the
                        // Markdown JCEF panel detached, then close the exact FileEditor/native Editor.
                        // The auxiliary production Heading editor uses a distinct file and owns
                        // its cleanup independently from the primary corpus case.
                        if (entry.id == "md-atx-headings-h1-h6") {
                            // Re-open the same authoritative source bytes through the production
                            // Heading path for topology, font reflow and screenshot evidence.
                            val cDest = output.resolve("heading-layout-product")
                            Files.createDirectories(cDest)
                            val candidate = markFlow.openMarkdown("heading-layout-product.md")
                            val cEditor = candidate.editor
                            var candidateFailure: Throwable? = null
                            try {
                                markFlow.assertProductionProjectionAttached(candidate)
                                check(markFlow.source(candidate) == source)
                                val cStamp = markFlow.modificationStamp(candidate)
                                driver.withContext(OnDispatcher.EDT) { visual.prepare(cEditor) }
                                markFlow.resetToSingleCaret(candidate, source.length)
                                driver.withContext(OnDispatcher.EDT) {
                                    preview.showNativeAtSourceLine(cEditor, entry.line)
                                }
                                waitFor(
                                    message = "Real product Heading line box settled",
                                    timeout = 50.seconds,
                                    getter = { driver.withContext(OnDispatcher.EDT) {
                                        visual.visualEvidence(cEditor)
                                    } },
                                    checker = { it.contains("derivedPending=0") }
                                )
                                val cLedger = driver.withContext(OnDispatcher.EDT) {
                                    preview.nativeHeadingReplacementGeometry(cEditor)
                                }
                                Files.writeString(cDest.resolve("native-product-heading-geometry.txt"),
                                    cLedger)
                                assertProductDefaultHeadingTopology(cLedger)
                                val area = driver.withContext(OnDispatcher.EDT) {
                                    Rectangle(
                                        visual.contentScreenX(cEditor), visual.contentScreenY(cEditor),
                                        visual.contentWidth(cEditor), visual.contentHeight(cEditor)
                                    )
                                }
                                check(area.width == 1200 && area.height == 760)
                                robot.waitForIdle()
                                check(ImageIO.write(robot.createScreenCapture(area), "png",
                                    cDest.resolve("markflow-production.png").toFile()))
                                check(markFlow.source(candidate) == source &&
                                    markFlow.modificationStamp(candidate) == cStamp &&
                                    Files.readAllBytes(project.resolve("heading-layout-product.md"))
                                        .contentEquals(entry.bytes))
                                Files.writeString(cDest.resolve("identity.txt"),
                                    "schema=markflow-heading-product-evidence/v1\n" +
                                        "source_head=" + sourceHead + "\n" +
                                        "source_sha256=" + sha(entry.bytes) + "\n" +
                                        "mode=DEFAULT_PRODUCT_NATIVE\n" +
                                        "visual_acceptance=UNVERIFIED\n")
                                // Validate actual live IDE source-owner dimensions
                                // at each font setting, not only em-policy math.
                                // Per-editor scheme is restored in finally and the
                                // authoritative Markdown source/stamp never changes.
                                val observed = mutableListOf<Pair<Int, Int>>()
                                var fontProbeFailure: Throwable? = null
                                try {
                                    for (fontPx in listOf(11, 13, 16, 20)) {
                                        val applied = driver.withContext(OnDispatcher.EDT) {
                                            preview.setNativeEditorFontSize(cEditor, fontPx)
                                        }
                                        val geometry = driver.withContext(OnDispatcher.EDT) {
                                            preview.nativeHeadingReplacementGeometry(cEditor)
                                        }
                                        Files.writeString(
                                            cDest.resolve("font-$fontPx-native-geometry.txt"),
                                            applied + geometry
                                        )
                                        val actualPx = applied.lineSequence().single {
                                            it.startsWith("actual_native_font_px=")
                                        }.substringAfter('=').toFloat()
                                        check(kotlin.math.abs(actualPx - fontPx) <= 1.0f) {
                                            "Editor font changed to unexpected size: $actualPx vs $fontPx"
                                        }
                                        assertProductDefaultHeadingTopology(geometry)
                                        val h2 = geometry.lineSequence().single {
                                            it.startsWith("level=2\t")
                                        }
                                        val heightPx = requireNotNull(
                                            Regex("fold_height_px=(\\d+)").find(h2)
                                        ) {
                                            "H2 custom fold height absent at $fontPx editor px"
                                        }.groupValues[1].toInt()
                                        check(heightPx > 0)
                                        observed += fontPx to heightPx
                                        robot.waitForIdle()
                                        check(ImageIO.write(
                                            robot.createScreenCapture(area), "png",
                                            cDest.resolve("font-$fontPx-product.png").toFile()
                                        ))
                                        check(markFlow.source(candidate) == source &&
                                            markFlow.modificationStamp(candidate) == cStamp)
                                    }
                                    check(observed.zipWithNext().all { smallerAndLarger ->
                                        val smaller = smallerAndLarger.first
                                        val larger = smallerAndLarger.second
                                        smaller.first < larger.first &&
                                            smaller.second < larger.second
                                    }) {
                                        "CustomFold did not reflow proportionally with actual IDE font size: $observed"
                                    }
                                    Files.writeString(
                                        cDest.resolve("font-size-reflow.txt"),
                                        "schema=markflow-heading-real-ide-reflow/v1\n" +
                                            "source_head=$sourceHead\n" +
                                            "observed_h2_fold_heights=" +
                                            observed.joinToString(",") { "${it.first}:${it.second}" } + "\n"
                                    )
                                } catch (cause: Throwable) {
                                    fontProbeFailure = cause
                                    throw cause
                                } finally {
                                    val restored = runCatching {
                                        driver.withContext(OnDispatcher.EDT) {
                                            preview.restoreNativeEditorFontSize(cEditor)
                                        }
                                    }
                                    val restoreError = restored.exceptionOrNull()
                                    if (restoreError != null) {
                                        if (fontProbeFailure == null) throw restoreError
                                        fontProbeFailure.addSuppressed(restoreError)
                                    }
                                }
                                check(markFlow.source(candidate) == source &&
                                    markFlow.modificationStamp(candidate) == cStamp)

                            } catch (cause: Throwable) {
                                candidateFailure = cause
                                throw cause
                            } finally {
                                val cleanup = runCatching { markFlow.close(candidate) }
                                val cleanupError = cleanup.exceptionOrNull()
                                if (cleanupError != null) {
                                    if (candidateFailure == null) throw cleanupError
                                    candidateFailure.addSuppressed(cleanupError)
                                }
                            }
                        }
                        check(markFlow.source(editor) == source)
                        check(Files.readAllBytes(project.resolve(entry.id + ".md")).contentEquals(entry.bytes))
                            nativeCaptures[entry.id] = NativeCaseCapture(
                                source = source,
                                stamp = stamp,
                                nativeViewport = native,
                                nativeEnvironment = nativeEnvironment,
                                nativeRasterGeometry = nativeRasterGeometry,
                                nativeHeadingGeometry = nativeHeadingGeometry,
                                reviewAnchorLine = reviewAnchorLine,
                            )
                            if (entry.comparable) {
                                heartbeat("case-native-complete", entry.id)
                            } else {
                                check(entry.id in expectedNonComparableIds) {
                                    "Only manifest-declared non-comparable cases may omit IntelliJ Preview: " +
                                        entry.id
                                }
                                Files.writeString(
                                    dest.resolve("reference-disposition.txt"),
                                    "schema=markflow-differential-reference-disposition/v1\n" +
                                        "case_id=" + entry.id + "\n" +
                                        "intellij_preview=NOT_APPLICABLE_BY_MANIFEST\n" +
                                        "visual_reference_expectation=" + entry.visualExpectation + "\n" +
                                        "classification=" + entry.classification + "\n"
                                )
                                Files.writeString(
                                    dest.resolve("identity.txt"),
                                    Files.readString(dest.resolve("identity.txt")) +
                                        "reference=NOT_APPLICABLE_BY_MANIFEST\nnative_viewport=" +
                                        native.width + "x" + native.height +
                                        "\npreview_viewport=NOT_APPLICABLE\n" + nativeEnvironment
                                )
                                Files.writeString(
                                    dest.resolve("reference-lifecycle.txt"),
                                    "schema=markflow-differential-reference-reuse/v1\n" +
                                        "case_id=" + entry.id + "\n" +
                                        "phase=not-applicable-by-manifest\n",
                                    StandardCharsets.UTF_8,
                                )
                                heartbeat("case-evidence-complete", entry.id)
                                states[entry.id] = "CAPTURED_UNVERIFIED"
                                heartbeat("case-complete", entry.id)
                            }
                        }
                    } catch (cause: Throwable) {
                        caseFailure = cause
                        heartbeat("case-failed", entry.id)
                        Files.writeString(dest.resolve("failure.txt"),
                            cause.javaClass.name + ": " + cause.message + "\n")
                        deferredDriverFailure = cause
                    } finally {
                        println(
                            "MARKFLOW_MANIFEST_READINESS_TIMING schema=markflow-manifest-readiness-timing/v1" +
                                " source_head=" + sourceHead + " contract=" + contract +
                                " case_id=" + entry.id + " body_returned=" + (caseFailure == null) +
                                " " + caseTimings.fields()
                        )
                        val opened = caseEditor
                        val remote = caseRemoteEditor
                        if (opened != null && remote != null &&
                            caseFailure == null) {
                            heartbeat("case-cleanup-start", entry.id)
                            val cleanup = runCatching {
                                val expectedStamp = caseStamp
                                check(driver.withContext(OnDispatcher.EDT) {
                                    preview.sourceText(remote) ==
                                        String(entry.bytes, StandardCharsets.UTF_8) &&
                                        (expectedStamp == null ||
                                            preview.sourceStamp(remote) == expectedStamp) &&
                                        !preview.sourceUnsaved(remote)
                                }) {
                                    "Case lifecycle close observed source identity drift: " +
                                        entry.id
                                }
                                if (controlledFullCorpus) {
                                    val before = checkNotNull(controlledPlatformPreviewBaseline) {
                                        "Missing pre-controlled platform Preview ownership snapshot"
                                    }
                                    val nativeVisibleAndAfter =
                                        driver.withContext(OnDispatcher.EDT) {
                                            preview.nativeShowing(remote) to
                                                preview.previewLifecycleEvidence(remote)
                                        }
                                    val nativeVisible = nativeVisibleAndAfter.first
                                    val after = nativeVisibleAndAfter.second
                                    Files.writeString(
                                        dest.resolve("reference-lifecycle.txt"),
                                        "schema=markflow-controlled-reference-cleanup/v2\n" +
                                            "case_id=" + entry.id + "\n" +
                                            "native_editor_showing=$nativeVisible\n" +
                                            "native_close_barrier=" +
                                                (if (entry.comparable) "FINISHED" else "NOT_APPLICABLE") +
                                            "\nphase=before-controlled\n" + before +
                                            "phase=after-controlled\n" + after
                                    )
                                    fun field(snapshot: String, key: String): String =
                                        snapshot.lineSequence().single {
                                            it.startsWith("$key=")
                                        }.substringAfter('=')
                                    val ownershipKeys = listOf(
                                        "layout", "preview_disposed", "panel_attached",
                                        "panel_identity", "panel_class", "wrapper_identity",
                                        "wrapper_direct_child_count", "wrapper_active_child_count",
                                        "wrapper_unowned_child_count"
                                    )
                                    check(nativeVisible &&
                                        field(after, "panel_component_showing") == "false" &&
                                        ownershipKeys.all { key ->
                                            field(before, key) == field(after, key)
                                        }
                                    ) {
                                        "Controlled case changed platform Preview ownership or " +
                                            "left it visible: " + entry.id +
                                            "; see reference-lifecycle.txt"
                                    }
                                } else {
                                    check(driver.withContext(OnDispatcher.EDT) {
                                        preview.nativeShowing(remote) &&
                                            !preview.referenceShowing(remote) &&
                                            !preview.referencePanelShowing(remote)
                                    }) {
                                        "Native Pass 1 unexpectedly showed bundled Preview: " + entry.id
                                    }
                                    Files.writeString(
                                        dest.resolve("native-lifecycle.txt"),
                                        "schema=markflow-native-pass1-cleanup/v1\n" +
                                            "case_id=" + entry.id + "\n" +
                                            "phase=native-only\n" +
                                            driver.withContext(OnDispatcher.EDT) {
                                                preview.previewLifecycleEvidence(remote)
                                            },
                                        StandardCharsets.UTF_8,
                                    )
                                }
                                markFlow.closeMarkdown(remote, entry.id + ".md")
                                waitFor(
                                    message = "MarkFlow derived JCEF runtime returns to baseline: " +
                                        entry.id,
                                    timeout = 20.seconds,
                                    getter = {
                                        driver.withContext(OnDispatcher.EDT) {
                                            rendererLifecycle.liveRuntimeCount()
                                        }
                                    },
                                    checker = { live -> live == rendererBaseline },
                                )
                                heartbeat("case-cleanup-complete", entry.id)
                            }
                            val cleanupError = cleanup.exceptionOrNull()
                            if (cleanupError != null) {
                                states[entry.id] = "CAPTURE_FAILED"
                                heartbeat("case-failed", entry.id)
                                Files.writeString(
                                    dest.resolve("cleanup-failure.txt"),
                                    "schema=markflow-manifest-cleanup-failure/v1\n" +
                                        "case_id=" + entry.id + "\n" +
                                        "reason=" + cleanupError.javaClass.name + ": " +
                                            (cleanupError.message ?: "NO_MESSAGE") + "\n" +
                                        "controlled_native_close=" +
                                            Files.exists(dest.resolve(
                                                "controlled-reference/native-close.marker"
                                            )) + "\n" +
                                        cleanupError.stackTraceToString() + "\n"
                                )
                                deferredDriverFailure = cleanupError
                            }
                        }
                        if (opened != null && remote != null &&
                            caseFailure != null) {
                            heartbeat("case-cleanup-deferred-to-ide-close", entry.id)
                            Files.writeString(
                                dest.resolve("reference-lifecycle.txt"),
                                "phase=deferred-to-ide-close-after-fatal-case\n" +
                                    "reason=preserve-primary-failure-and-exit-driver-cleanly\n",
                                StandardCharsets.UTF_8,
                                java.nio.file.StandardOpenOption.CREATE,
                                java.nio.file.StandardOpenOption.APPEND,
                            )
                        }
                    }
                    if (deferredDriverFailure != null) {
                        heartbeat("case-fatal-deferred-to-ide-close", entry.id)
                        return
                    }
                }
                heartbeat("native-pass-complete")
                if (!controlledFullCorpus && deferredDriverFailure == null) {
                    val comparableEntries = selected.filter { it.comparable }
                        .sortedBy { if (it.id.startsWith("mermaid-")) 0 else 1 }
                    if (comparableEntries.isNotEmpty()) {
                        val sharedRefFileName = "__markflow_bundled_reference__.md"
                        val sharedRefPath = project.resolve(sharedRefFileName)
                        check(Files.exists(sharedRefPath)) {
                            "Pre-created shared bundled reference fixture missing: $sharedRefFileName"
                        }
                        val firstEntry = comparableEntries.first()
                        var refOpened:
                            com.intellij.driver.sdk.ui.components.common.JEditorUiComponent? = null
                        var refRemoteEditor: Editor? = null
                        var refFailure: Throwable? = null
                        var lastComparableEntry: Case = firstEntry
                        var lastNormalizedSource: String =
                            String(firstEntry.bytes, StandardCharsets.UTF_8)
                                .replace("\r\n", "\n").replace('\r', '\n')
                        var lastRefStamp: Long? = null
                        var baselinePanelIdentity: String?
                        var baselineCefIdentity: String?
                        var previousBytes: ByteArray = firstEntry.bytes
                        var previousEntryLine: Int = firstEntry.line
                        var previewAttached = false
                        var reference: Rectangle?
                        var refIdentity: String
                        try {
                            currentCaseNumber = selected.indexOfFirst { it.id == firstEntry.id }
                                .let { if (it >= 0) it + 1 else 1 }
                            heartbeat("shared-reference-open-start", firstEntry.id)
                            val openedRef = markFlow.openMarkdown(sharedRefFileName)
                            refOpened = openedRef
                            markFlow.assertProductionProjectionAttached(openedRef)
                            val remoteRef = openedRef.editor
                            refRemoteEditor = remoteRef
                            val refTimings = ReadinessTimings()
                            driver.withContext(OnDispatcher.EDT) { visual.prepare(remoteRef) }
                            driver.withContext(OnDispatcher.EDT) {
                                visual.normalizeEditorChromeForCapture(remoteRef)
                            }
                            stabilizeNativeCaptureViewport(
                                remoteRef,
                                firstEntry.id,
                                "before-shared-reference",
                                refTimings,
                            )
                            lastRefStamp = driver.withContext(OnDispatcher.EDT) {
                                preview.sourceStamp(remoteRef)
                            }
                            heartbeat("case-reference-open", firstEntry.id)
                            refIdentity = driver.withContext(OnDispatcher.EDT) {
                                preview.showReferenceAtSourceLine(remoteRef, firstEntry.line)
                            }
                            previewAttached = true
                            waitFor(
                                message = "Bundled preview visible: " + firstEntry.id,
                                timeout = 30.seconds,
                                getter = { driver.withContext(OnDispatcher.EDT) {
                                    preview.referenceShowing(remoteRef)
                                } },
                                checker = { it }
                            )
                            waitFor(
                                message = "Bundled Preview panel ready: " + firstEntry.id,
                                timeout = 20.seconds,
                                getter = { driver.withContext(OnDispatcher.EDT) {
                                    preview.referencePanelShowing(remoteRef)
                                } },
                                checker = { it }
                            )
                            val initialBrowserIdentity = parseKeyValueLines(
                                driver.withContext(OnDispatcher.EDT) {
                                    preview.referenceBrowserIdentity(remoteRef)
                                }
                            )
                            baselinePanelIdentity = requireNotNull(
                                initialBrowserIdentity["panel_identity"]
                            ) { "Shared bundled Preview missing baseline panel_identity" }
                            baselineCefIdentity = requireNotNull(
                                initialBrowserIdentity["cef_identity"]
                            ) { "Shared bundled Preview missing baseline cef_identity" }
                            check(initialBrowserIdentity["cef_browser_closed"] == "false" &&
                                initialBrowserIdentity["jbcef_disposed"] == "false") {
                                "Shared bundled Preview not live after initial attach: " +
                                    initialBrowserIdentity
                            }
                            heartbeat("case-reference-panel-ready", firstEntry.id)
                            reference = driver.withContext(OnDispatcher.EDT) {
                                val xywh = preview.referenceBounds(remoteRef).split(',').map(String::toInt)
                                check(xywh.size == 4)
                                Rectangle(xywh[0], xywh[1], xywh[2], xywh[3])
                            }
                            heartbeat("case-reference-visible", firstEntry.id)
                            for (refIndex in comparableEntries.indices) {
                                val entry = comparableEntries[refIndex]
                                currentCaseNumber = selected.indexOfFirst { it.id == entry.id }
                                    .let { if (it >= 0) it + 1 else refIndex + 1 }
                                val dest = output.resolve(entry.id)
                                val nativeCapture = requireNotNull(nativeCaptures[entry.id]) {
                                    "Missing Pass 1 native capture for " + entry.id
                                }
                                val source = nativeCapture.source
                                val normalizedSource = source.replace("\r\n", "\n").replace('\r', '\n')
                                val reviewAnchorLine = nativeCapture.reviewAnchorLine
                                lastComparableEntry = entry
                                lastNormalizedSource = normalizedSource
                                var reusedFromPreviousCase = refIndex > 0
                                var referencePaintAttempts = 0
                                var referencePaintVisible = 0
                                var referencePaintPngWrites = 0
                                var referencePaintAnchorRecaptures = 0
                                var referencePaintIdleNanos = 0L
                                var referencePaintCaptureNanos = 0L
                                var referencePaintPngNanos = 0L
                                var referencePaintBlankPngNanos = 0L
                                var referencePaintPredicateNanos = 0L
                                try {
                                    if (refIndex > 0) {
                                        if (!previousBytes.contentEquals(entry.bytes)) {
                                            val previousDomFingerprint = driver.ui.jcef().callJs(
                                                referenceDomSwapFingerprintProbe()
                                            )
                                            check(hasValidReferenceDomSwapFingerprint(previousDomFingerprint)) {
                                                "Bundled Preview pre-swap DOM fingerprint invalid before " +
                                                    entry.id + ": " + previousDomFingerprint.take(300)
                                            }
                                            heartbeat("case-reference-swap-start", entry.id)
                                            lastRefStamp = driver.withContext(OnDispatcher.EDT) {
                                                preview.replaceReferenceDocumentText(
                                                    remoteRef, normalizedSource
                                                )
                                            }
                                            check(driver.withContext(OnDispatcher.EDT) {
                                                preview.sourceText(remoteRef) == normalizedSource &&
                                                    preview.sourceStamp(remoteRef) == lastRefStamp &&
                                                    !preview.sourceUnsaved(remoteRef)
                                            }) {
                                                "Bundled Preview document swap failed source check: " + entry.id
                                            }
                                            refIdentity = driver.withContext(OnDispatcher.EDT) {
                                                preview.showReferenceAtSourceLine(remoteRef, entry.line)
                                            }
                                            var lastStableFingerprint: String? = null
                                            waitFor(
                                                message = "Bundled Preview DOM swapped and stable for case: " + entry.id,
                                                timeout = 30.seconds,
                                                getter = { driver.ui.jcef().callJs(
                                                    referenceDomSwapFingerprintProbe()
                                                ) },
                                                checker = { currentDomFingerprint ->
                                                    val ready = referenceDomSwapObserved(
                                                        previousDomFingerprint, currentDomFingerprint
                                                    ) && currentDomFingerprint == lastStableFingerprint
                                                    lastStableFingerprint = currentDomFingerprint
                                                    ready
                                                }
                                            )
                                            heartbeat("case-reference-swap-dom-ready", entry.id)
                                            if (entry.id.startsWith("mermaid-")) {
                                                val offset = normalizedSource.split('\n').take(entry.line)
                                                    .sumOf { it.length + 1 }
                                                val reloadMarkerId = "mf_" + refIndex + "_" + System.nanoTime()
                                                driver.ui.jcef().callJs(
                                                    "(() => { window.__mfPreReloadMarker = '$reloadMarkerId'; return 'armed'; })()"
                                                )
                                                driver.withContext(OnDispatcher.EDT) {
                                                    preview.reloadReferencePreview(remoteRef, offset)
                                                }
                                                var lastReloadFingerprint: String? = null
                                                waitFor(
                                                    message = "Bundled Preview reloaded fresh document: " + entry.id,
                                                    timeout = 30.seconds,
                                                    getter = {
                                                        driver.ui.jcef().callJs(
                                                            "(() => (window.__mfPreReloadMarker === '$reloadMarkerId' ? 'OLD' : 'NEW') + '|' + (" +
                                                                referenceDomSwapFingerprintProbe() + "))()"
                                                        )
                                                    },
                                                    checker = { state ->
                                                        val sep = state.indexOf('|')
                                                        if (sep <= 0) {
                                                            false
                                                        } else {
                                                            val phase = state.substring(0, sep)
                                                            val fp = state.substring(sep + 1)
                                                            val ok = phase == "NEW" &&
                                                                hasValidReferenceDomSwapFingerprint(fp) &&
                                                                fp == lastReloadFingerprint
                                                            lastReloadFingerprint = fp
                                                            ok
                                                        }
                                                    },
                                                )
                                            }
                                        } else {
                                            val previousScrollY = if (entry.line != previousEntryLine &&
                                                entry.parent != "review-only-general-document"
                                            ) {
                                                driver.ui.jcef().callJs(
                                                    "(() => String(Math.round((document.scrollingElement && document.scrollingElement.scrollTop) || window.scrollY || 0)))()"
                                                ).toLongOrNull() ?: 0L
                                            } else {
                                                0L
                                            }
                                            refIdentity = driver.withContext(OnDispatcher.EDT) {
                                                preview.showReferenceAtSourceLine(remoteRef, entry.line)
                                            }
                                            if (entry.line != previousEntryLine &&
                                                entry.parent != "review-only-general-document"
                                            ) {
                                                driver.withContext(OnDispatcher.EDT) {
                                                    preview.reResolveReferenceSourceAnchor(remoteRef, entry.line)
                                                }
                                                val targetOffset = normalizedSource.split('\n').take(entry.line)
                                                    .sumOf { it.length + 1 }
                                                var lastStableScrollState: String? = null
                                                val sameSourceScrollProbe = """
                                                    (() => {
                                                      const offset = $targetOffset;
                                                      const scrollY = Math.round((document.scrollingElement && document.scrollingElement.scrollTop) || window.scrollY || 0);
                                                      const rows = Array.from(document.querySelectorAll('[md-src-pos]'))
                                                        .map(el => {
                                                          const m = /^(\d+)\.\.(\d+)$/.exec(el.getAttribute('md-src-pos') || '');
                                                          if (!m) return null;
                                                          const s = Number(m[1]), e = Number(m[2]);
                                                          return (s <= offset && offset < e) ? { el, span: e - s } : null;
                                                        })
                                                        .filter(Boolean)
                                                        .sort((a, b) => a.span - b.span);
                                                      let targetVisible = 'NO_SRC_POS';
                                                      if (rows.length > 0) {
                                                        const rect = rows[0].el.getBoundingClientRect();
                                                        if (!(rect.height > 0 && rect.bottom > 0 && rect.top < window.innerHeight)) {
                                                          rows[0].el.scrollIntoView({ block: 'center', inline: 'nearest', behavior: 'instant' });
                                                        }
                                                        const after = rows[0].el.getBoundingClientRect();
                                                        targetVisible = (after.height > 0 && after.bottom > 0 && after.top < window.innerHeight) ? 'VISIBLE' : 'OFFSCREEN';
                                                      }
                                                      return targetVisible + ':' + scrollY;
                                                    })()
                                                """.trimIndent()
                                                waitFor(
                                                    message = "Bundled Preview same-source target ready: " + entry.id,
                                                    timeout = 20.seconds,
                                                    getter = { driver.ui.jcef().callJs(sameSourceScrollProbe) },
                                                    checker = { state ->
                                                        val stable = state == lastStableScrollState
                                                        lastStableScrollState = state
                                                        if (!stable) {
                                                            false
                                                        } else {
                                                            val parts = state.split(':')
                                                            val scrollY = parts.getOrNull(1)?.toLongOrNull()
                                                            parts.size == 2 && scrollY != null && (
                                                                parts[0] == "VISIBLE" ||
                                                                    (parts[0] == "NO_SRC_POS" && scrollY != previousScrollY)
                                                            )
                                                        }
                                                    }
                                                )
                                            }
                                        }
                                        previousBytes = entry.bytes
                                        previousEntryLine = entry.line
                                        waitFor(
                                            message = "Bundled preview visible on reused instance: " +
                                                entry.id,
                                            timeout = 30.seconds,
                                            getter = { driver.withContext(OnDispatcher.EDT) {
                                                preview.referenceShowing(remoteRef)
                                            } },
                                            checker = { it }
                                        )
                                        waitFor(
                                            message = "Bundled Preview panel ready on reused instance: " +
                                                entry.id,
                                            timeout = 20.seconds,
                                            getter = { driver.withContext(OnDispatcher.EDT) {
                                                preview.referencePanelShowing(remoteRef)
                                            } },
                                            checker = { it }
                                        )
                                        val currentIdentity = parseKeyValueLines(
                                            driver.withContext(OnDispatcher.EDT) {
                                                preview.referenceBrowserIdentity(remoteRef)
                                            }
                                        )
                                        check(currentIdentity["panel_identity"] == baselinePanelIdentity &&
                                            currentIdentity["cef_identity"] == baselineCefIdentity &&
                                            currentIdentity["cef_browser_closed"] == "false" &&
                                            currentIdentity["jbcef_disposed"] == "false") {
                                            "Bundled Preview recreated or closed browser across swap at " +
                                                entry.id + ": expected panel=" + baselinePanelIdentity +
                                                " cef=" + baselineCefIdentity + " got=" + currentIdentity
                                        }
                                        reference = driver.withContext(OnDispatcher.EDT) {
                                            val xywh = preview.referenceBounds(remoteRef)
                                                .split(',').map(String::toInt)
                                            check(xywh.size == 4)
                                            Rectangle(xywh[0], xywh[1], xywh[2], xywh[3])
                                        }
                                        heartbeat("case-reference-visible", entry.id)
                                    }
                                    if (entry.parent == "review-only-general-document") {
                                        waitFor(
                                            message = "Preview shows SAME general-document section: " +
                                                entry.id,
                                            timeout = 35.seconds,
                                            getter = { driver.ui.jcef().callJs(
                                                generalDocumentPreviewScrollProbe(entry.line)
                                            ) },
                                            checker = { it.contains("target_visible=true") &&
                                                it.startsWith("schema=markflow-real-jcef-review-scroll/v1") }
                                        )
                                        Files.writeString(
                                            dest.resolve("preview-real-scroll-position.txt"),
                                            driver.ui.jcef().callJs(
                                                generalDocumentPreviewScrollProbe(entry.line)
                                            ) + "\n"
                                        )
                                    }
                                    if (entry.id.startsWith("mermaid-")) {
                                        waitForMermaidReferenceSvg(
                                            caseId = entry.id,
                                            readJs = { js -> driver.ui.jcef().callJs(js) },
                                        ) { failure, waitObservation ->
                                            captureMermaidReferenceTimeout(
                                                dest,
                                                failure,
                                                waitObservation.timeoutLedger(
                                                    failure,
                                                    "source_head=$sourceHead\ncase_id=" + entry.id +
                                                        "\nreused=$reusedFromPreviousCase\n" +
                                                        "expected_panel_identity=" + (baselinePanelIdentity ?: "NOT_AVAILABLE") + "\n" +
                                                        "expected_cef_identity=" + (baselineCefIdentity ?: "NOT_AVAILABLE") + "\n" +
                                                        "expected_stamp=" + (lastRefStamp?.toString() ?: "NOT_AVAILABLE") + "\n" +
                                                        "expected_source_sha256=" + sha(normalizedSource.toByteArray(StandardCharsets.UTF_8)) + "\n" +
                                                        "snapshot_phase=AFTER_ORIGINAL_TIMEOUT\n" +
                                                        "live_host_and_dom_snapshot=NOT_QUERIED_NO_BOUNDED_DRIVER_TRANSPORT",
                                                ),
                                                readPersistedSource = {
                                                    readMermaidTimeoutPersistedSource(sharedRefPath, normalizedSource)
                                                },
                                                captureViewport = {
                                                    captureMermaidTimeoutViewport(dest, reference) { bounds ->
                                                        robot.createScreenCapture(bounds)
                                                    }
                                                },
                                            )
                                        }
                                    }

                                    fun captureReferencePaint(): Boolean {
                                        referencePaintAttempts++
                                        val idleStart = System.nanoTime()
                                        robot.waitForIdle()
                                        val captureStart = System.nanoTime()
                                        referencePaintIdleNanos += captureStart - idleStart
                                        val image = robot.createScreenCapture(requireNotNull(reference))
                                        val pngStart = System.nanoTime()
                                        referencePaintCaptureNanos += pngStart - captureStart
                                        check(ImageIO.write(
                                            image, "png", dest.resolve("intellij-preview.png").toFile()
                                        ))
                                        val predicateStart = System.nanoTime()
                                        val pngElapsed = predicateStart - pngStart
                                        referencePaintPngNanos += pngElapsed
                                        referencePaintPngWrites++
                                        val visible = diagnostics.referenceHasVisibleContent(image)
                                        referencePaintPredicateNanos += System.nanoTime() - predicateStart
                                        if (visible) {
                                            referencePaintVisible++
                                        } else {
                                            referencePaintBlankPngNanos += pngElapsed
                                        }
                                        return visible
                                    }
                                    val firstPaintSourceProof: Pair<String, Set<String>>? =
                                        if (!requiresReferenceFirstPaintSourceProof(
                                                contract, sourceOwnershipDiagnostic
                                            )) null else {
                                            val target = entry.sourceTarget
                                            if (target != null && useSourceRangeProbeForCase(
                                                    contract, entry.id, explicitCaseIds,
                                                    sourceRangeCaptureDiagnostic
                                                )
                                            ) {
                                                controlledReferenceSourceRangeViewportProbe(
                                                    target.startOffset, target.endOffsetExclusive
                                                ) to setOf(
                                                    "schema=markflow-498-source-range-viewport/v2",
                                                    "source_start_offset=${target.startOffset}",
                                                    "source_end_offset_exclusive=${target.endOffsetExclusive}",
                                                    "ownership_status=OWNED",
                                                    "identity_owner_connected=true",
                                                    "visual_representative_status=OWNED_VISUAL_REPRESENTATIVE",
                                                    "target_connected=true",
                                                    "target_scroll_requested=false",
                                                    "negative_controls=true",
                                                )
                                            } else if (reviewAnchorLine != null) {
                                                val offset = source.split('\n').take(reviewAnchorLine)
                                                    .sumOf { it.length + 1 }
                                                controlledReferenceSourceAnchorViewportProbe(offset) to setOf(
                                                    "schema=markflow-controlled-reference-source-anchor-viewport/v1",
                                                    "source_offset=$offset",
                                                    "target_connected=true",
                                                    "target_scroll_requested=false",
                                                    "negative_controls=true",
                                                )
                                            } else null
                                        }
                                    var firstPaintRasterVisible = false
                                    fun captureReviewedReferenceFirstPaint(): Boolean {
                                        firstPaintRasterVisible = captureReferencePaint()
                                        if (!firstPaintRasterVisible) return false
                                        val proof = firstPaintSourceProof ?: return true
                                        val evidence = driver.ui.jcef().callJs(proof.first)
                                        Files.writeString(
                                            dest.resolve("reference-first-paint-dom.txt"),
                                            evidence + "\n", StandardCharsets.UTF_8
                                        )
                                        return referenceFirstPaintReady(
                                            firstPaintRasterVisible, evidence, proof.second
                                        )
                                    }
                                    if (contract == "acceptance") {
                                        when (val firstPaintFailure = runCatching {
                                            waitFor(
                                                message = "Bundled JCEF first paint: " + entry.id,
                                                timeout = 20.seconds,
                                                getter = ::captureReviewedReferenceFirstPaint,
                                                checker = { it }
                                            )
                                        }.exceptionOrNull()) {
                                            null -> Unit
                                            is WaitForException -> {
                                                val beforeRecoveryCaret = driver.withContext(OnDispatcher.EDT) {
                                                    preview.primaryCaretOffset(remoteRef)
                                                }
                                                val firstCapture = dest.resolve("intellij-preview.png")
                                                if (Files.exists(firstCapture)) {
                                                    Files.write(
                                                        dest.resolve("intellij-preview-before-recovery.png"),
                                                        Files.readAllBytes(firstCapture)
                                                    )
                                                }
                                                val firstDomProof = dest.resolve("reference-first-paint-dom.txt")
                                                if (Files.exists(firstDomProof)) {
                                                    Files.write(
                                                        dest.resolve("reference-first-paint-dom-before-recovery.txt"),
                                                        Files.readAllBytes(firstDomProof)
                                                    )
                                                }
                                                val firstFailureLifecycle =
                                                    driver.withContext(OnDispatcher.EDT) {
                                                        preview.previewLifecycleEvidence(remoteRef)
                                                    }
                                                System.err.println(
                                                    "FULL_DIFFERENTIAL_REFERENCE_FIRST_PAINT_FAILURE case=" +
                                                        entry.id + "\n" + firstFailureLifecycle
                                                )
                                                Files.writeString(
                                                    dest.resolve("reference-recovery.txt"),
                                                    "schema=markflow-reference-blank-recovery/v1\n" +
                                                        "case_id=" + entry.id + "\n" +
                                                        (if (firstPaintRasterVisible)
                                                            "initial_result=SOURCE_NOT_READY_AFTER_20S\n"
                                                        else "initial_result=BLANK_AFTER_20S\n") +
                                                        "recovery_attempts=1\n" +
                                                        "phase=first-paint-failure\n" +
                                                        firstFailureLifecycle,
                                                    StandardCharsets.UTF_8
                                                )
                                                driver.withContext(OnDispatcher.EDT) {
                                                    preview.restoreNative(remoteRef)
                                                }
                                                waitFor(
                                                    message = "Bundled Preview panel detached for recovery: " +
                                                        entry.id,
                                                    timeout = 20.seconds,
                                                    getter = { driver.withContext(OnDispatcher.EDT) {
                                                        preview.completeNativeRestore(remoteRef)
                                                    } },
                                                    checker = { it }
                                                )
                                                Files.writeString(
                                                    dest.resolve("reference-recovery.txt"),
                                                    "detached_before_retry=true\n" +
                                                        driver.withContext(OnDispatcher.EDT) {
                                                            preview.previewLifecycleEvidence(remoteRef)
                                                        } +
                                                        "phase=native-close-wait-start\n" +
                                                        driver.withContext(OnDispatcher.EDT) {
                                                            preview.detachedReferenceBrowserEvidence()
                                                        },
                                                    StandardCharsets.UTF_8,
                                                    java.nio.file.StandardOpenOption.APPEND
                                                )
                                                awaitBundledReferenceClose(
                                                    message = "Bundled Preview native browser closed for recovery: " +
                                                        entry.id,
                                                    evidence = dest.resolve("reference-recovery.txt"),
                                                    closed = { driver.withContext(OnDispatcher.EDT) {
                                                        preview.detachedReferenceBrowserClosed()
                                                    } },
                                                    snapshot = { driver.withContext(OnDispatcher.EDT) {
                                                        preview.detachedReferenceBrowserEvidence()
                                                    } },
                                                )
                                                heartbeat("case-reference-browser-closed", entry.id)
                                                Files.writeString(
                                                    dest.resolve("reference-recovery.txt"),
                                                    "phase=native-close-complete\n" +
                                                        driver.withContext(OnDispatcher.EDT) {
                                                            preview.detachedReferenceBrowserEvidence()
                                                        },
                                                    StandardCharsets.UTF_8,
                                                    java.nio.file.StandardOpenOption.APPEND
                                                )
                                                check(driver.withContext(OnDispatcher.EDT) {
                                                    preview.sourceText(remoteRef) == normalizedSource &&
                                                        (lastRefStamp == null ||
                                                            preview.sourceStamp(remoteRef) == lastRefStamp) &&
                                                        preview.primaryCaretOffset(remoteRef) ==
                                                            beforeRecoveryCaret &&
                                                        !preview.sourceUnsaved(remoteRef)
                                                }) {
                                                    "Bundled Preview recovery changed authoritative source state: " +
                                                        entry.id
                                                }
                                                refIdentity = driver.withContext(OnDispatcher.EDT) {
                                                    preview.showReferenceAtSourceLine(remoteRef, entry.line)
                                                }
                                                waitFor(
                                                    message = "Bundled preview visible after recovery: " +
                                                        entry.id,
                                                    timeout = 30.seconds,
                                                    getter = { driver.withContext(OnDispatcher.EDT) {
                                                        preview.referenceShowing(remoteRef)
                                                    } },
                                                    checker = { it }
                                                )
                                                waitFor(
                                                    message = "Bundled Preview panel ready after recovery: " +
                                                        entry.id,
                                                    timeout = 20.seconds,
                                                    getter = { driver.withContext(OnDispatcher.EDT) {
                                                        preview.referencePanelShowing(remoteRef)
                                                    } },
                                                    checker = { it }
                                                )
                                                val retryIdentity = parseKeyValueLines(
                                                    driver.withContext(OnDispatcher.EDT) {
                                                        preview.referenceBrowserIdentity(remoteRef)
                                                    }
                                                )
                                                baselinePanelIdentity = retryIdentity["panel_identity"]
                                                baselineCefIdentity = retryIdentity["cef_identity"]
                                                reusedFromPreviousCase = false
                                                val retryLifecycle = driver.withContext(OnDispatcher.EDT) {
                                                    preview.previewLifecycleEvidence(remoteRef)
                                                }
                                                System.err.println(
                                                    "FULL_DIFFERENTIAL_REFERENCE_REATTACHED case=" +
                                                        entry.id + "\n" + retryLifecycle
                                                )
                                                Files.writeString(
                                                    dest.resolve("reference-recovery.txt"),
                                                    "reattached_after_retry=true\n" +
                                                        "phase=after-reattach\n" +
                                                        retryLifecycle,
                                                    StandardCharsets.UTF_8,
                                                    java.nio.file.StandardOpenOption.APPEND
                                                )
                                                reference = driver.withContext(OnDispatcher.EDT) {
                                                    val xywh = preview.referenceBounds(remoteRef)
                                                        .split(',').map(String::toInt)
                                                    check(xywh.size == 4)
                                                    Rectangle(xywh[0], xywh[1], xywh[2], xywh[3])
                                                }
                                                try {
                                                    waitFor(
                                                        message = "Bundled JCEF paints after single recovery: " +
                                                            entry.id,
                                                        timeout = 60.seconds,
                                                        getter = ::captureReviewedReferenceFirstPaint,
                                                        checker = { it }
                                                    )
                                                } catch (cause: WaitForException) {
                                                    val failedRetryLifecycle =
                                                        driver.withContext(OnDispatcher.EDT) {
                                                            preview.previewLifecycleEvidence(remoteRef)
                                                        }
                                                    System.err.println(
                                                        "FULL_DIFFERENTIAL_REFERENCE_RECOVERY_PAINT_FAILURE case=" +
                                                            entry.id + "\n" + failedRetryLifecycle
                                                    )
                                                    Files.writeString(
                                                        dest.resolve("reference-recovery.txt"),
                                                        "phase=recovery-paint-failure\n" +
                                                            failedRetryLifecycle,
                                                        StandardCharsets.UTF_8,
                                                        java.nio.file.StandardOpenOption.APPEND
                                                    )
                                                    throw cause
                                                }
                                                check(driver.withContext(OnDispatcher.EDT) {
                                                    preview.sourceText(remoteRef) == normalizedSource &&
                                                        (lastRefStamp == null ||
                                                            preview.sourceStamp(remoteRef) == lastRefStamp) &&
                                                        preview.primaryCaretOffset(remoteRef) ==
                                                            beforeRecoveryCaret &&
                                                        !preview.sourceUnsaved(remoteRef)
                                                }) {
                                                    "Bundled Preview recovery changed authoritative source state: " +
                                                        entry.id
                                                }
                                                Files.writeString(
                                                    dest.resolve("reference-recovery.txt"),
                                                    "recovery_result=PAINTED\n",
                                                    StandardCharsets.UTF_8,
                                                    java.nio.file.StandardOpenOption.APPEND
                                                )
                                            }
                                            else -> throw firstPaintFailure
                                        }
                                    } else {
                                        waitFor(
                                            message = "Bundled JCEF paints nonblank source: " + entry.id,
                                            timeout = 60.seconds,
                                            getter = ::captureReviewedReferenceFirstPaint,
                                            checker = { it }
                                        )
                                    }
                                    if (sourceOwnershipDiagnostic && reviewAnchorLine != null) {
                                        driver.withContext(OnDispatcher.EDT) {
                                            preview.showReferenceAtSourceLine(remoteRef, reviewAnchorLine)
                                        }
                                        val coordinates = driver.withContext(OnDispatcher.EDT) {
                                            preview.referenceSourcePositionCoordinates(
                                                remoteRef, reviewAnchorLine
                                            )
                                        }
                                        Files.writeString(
                                            dest.resolve("source-position-coordinates.txt"),
                                            coordinates + "\n", StandardCharsets.UTF_8
                                        )
                                        val coordinateMap = parseKeyValueLines(coordinates)
                                        val lineStart = requireNotNull(
                                            coordinateMap["document_line_start_offset"]?.toIntOrNull()
                                        )
                                        val lineEnd = requireNotNull(
                                            coordinateMap["document_line_end_offset"]?.toIntOrNull()
                                        )
                                        val platformLineEnd = requireNotNull(
                                            coordinateMap["platform_visual_line_end_offset"]?.toIntOrNull()
                                        )
                                        val ownershipProbe = referenceSourceOwnershipDomProbe(
                                            lineStart, lineEnd, platformLineEnd
                                        )
                                        Files.writeString(
                                            dest.resolve("preview-source-ownership-platform-scroll.txt"),
                                            driver.ui.jcef().callJs(ownershipProbe) + "\n",
                                            StandardCharsets.UTF_8
                                        )
                                        val platformReResolve = driver.withContext(OnDispatcher.EDT) {
                                            preview.reResolveReferenceAtPlatformLineEnd(
                                                remoteRef, reviewAnchorLine
                                            )
                                        }
                                        Files.writeString(
                                            dest.resolve("preview-platform-target-reresolve.txt"),
                                            platformReResolve + "\n", StandardCharsets.UTF_8
                                        )
                                        Files.writeString(
                                            dest.resolve("preview-source-ownership-platform-target.txt"),
                                            driver.ui.jcef().callJs(ownershipProbe) + "\n",
                                            StandardCharsets.UTF_8
                                        )
                                        val lineStartReResolve = driver.withContext(OnDispatcher.EDT) {
                                            preview.reResolveReferenceSourceAnchor(
                                                remoteRef, reviewAnchorLine
                                            )
                                        }
                                        Files.writeString(
                                            dest.resolve("preview-line-start-reresolve.txt"),
                                            lineStartReResolve + "\n", StandardCharsets.UTF_8
                                        )
                                        Files.writeString(
                                            dest.resolve("preview-source-ownership-line-start.txt"),
                                            driver.ui.jcef().callJs(ownershipProbe) + "\n",
                                            StandardCharsets.UTF_8
                                        )
                                    } else if (entry.sourceTarget != null && useSourceRangeProbeForCase(
                                            contract, entry.id, explicitCaseIds, sourceRangeCaptureDiagnostic
                                        )
                                    ) {
                                        val target = entry.sourceTarget
                                        check(target.startOffset < target.endOffsetExclusive &&
                                            target.endOffsetExclusive <= normalizedSource.length &&
                                            normalizedSource.substring(target.startOffset, target.endOffsetExclusive) ==
                                                target.text) {
                                            "#498 exact logical source range drifted: " + entry.id
                                        }
                                        Files.writeString(
                                            dest.resolve("source-range-target.txt"),
                                            listOf(
                                                "schema=markflow-498-reviewed-source-target/v1",
                                                "case_id=" + entry.id,
                                                "fixture_path=" + entry.path,
                                                "source_sha256=" + target.sourceSha256,
                                                "source_line_zero_based=" + target.line,
                                                "source_start_offset=" + target.startOffset,
                                                "source_end_offset_exclusive=" + target.endOffsetExclusive,
                                                "target_text_sha256=" +
                                                    sha(target.text.toByteArray(StandardCharsets.UTF_8)),
                                                "coordinate_space=LOGICAL_SOURCE_OFFSET",
                                            ).joinToString("\n") + "\n",
                                            StandardCharsets.UTF_8,
                                        )
                                        val scrollProbe = controlledReferenceSourceRangeViewportProbe(
                                            target.startOffset, target.endOffsetExclusive,
                                            scrollTargetIntoView = true
                                        )
                                        val scrollRequested = driver.withContext(OnDispatcher.EDT) {
                                            preview.reResolveReferenceSourceOffset(
                                                remoteRef, target.startOffset
                                            )
                                        }
                                        Files.writeString(
                                            dest.resolve("preview-source-range-reresolve.txt"),
                                            scrollRequested + "\n",
                                            StandardCharsets.UTF_8
                                        )
                                        val scrollDomResult = driver.ui.jcef().callJs(scrollProbe)
                                        Files.writeString(
                                            dest.resolve("preview-source-range-scroll.txt"),
                                            scrollDomResult + "\n",
                                            StandardCharsets.UTF_8
                                        )
                                        check(scrollDomResult.lineSequence().any {
                                            it == "ownership_status=OWNED"
                                        } && scrollDomResult.lineSequence().any {
                                            it == "target_scroll_requested=true"
                                        }) {
                                            "#498 bundled Preview exact source range did not resolve: " +
                                                scrollDomResult.take(500)
                                        }
                                        val viewportProbe = controlledReferenceSourceRangeViewportProbe(
                                            target.startOffset, target.endOffsetExclusive
                                        )
                                        waitFor(
                                            message = "#498 bundled Preview exact source range visible: " + entry.id,
                                            timeout = 20.seconds,
                                            getter = { driver.ui.jcef().callJs(viewportProbe) },
                                            checker = { evidence ->
                                                evidence.lineSequence().any {
                                                    it == "ownership_status=OWNED"
                                                } && evidence.lineSequence().any {
                                                    it == "target_visible=true"
                                                }
                                            }
                                        )
                                        val anchored = driver.ui.jcef().callJs(viewportProbe)
                                        Files.writeString(
                                            dest.resolve("preview-source-range-viewport.txt"),
                                            anchored + "\n", StandardCharsets.UTF_8
                                        )
                                        check(anchored.lineSequence().any {
                                            it == "ownership_status=OWNED"
                                        } && anchored.lineSequence().any {
                                            it == "target_visible=true"
                                        }) { "#498 bundled Preview exact source range drifted before screenshot" }
                                        referencePaintAnchorRecaptures++
                                        check(captureReferencePaint()) {
                                            "#498 reviewed bundled Preview source-range capture is blank"
                                        }
                                        val screenshotBoundary = driver.ui.jcef().callJs(viewportProbe)
                                        Files.writeString(
                                            dest.resolve("preview-source-range-screenshot-boundary.txt"),
                                            screenshotBoundary + "\n", StandardCharsets.UTF_8
                                        )
                                        check(screenshotBoundary.lineSequence().any {
                                            it == "ownership_status=OWNED"
                                        } && screenshotBoundary.lineSequence().any {
                                            it == "target_visible=true"
                                        }) { "#498 bundled Preview source range drifted at screenshot boundary" }
                                    } else if (reviewAnchorLine != null) {
                                        driver.withContext(OnDispatcher.EDT) {
                                            preview.showReferenceAtSourceLine(remoteRef, reviewAnchorLine)
                                            preview.reResolveReferenceSourceAnchor(remoteRef, reviewAnchorLine)
                                        }
                                        val offset = source.split('\n').take(reviewAnchorLine)
                                            .sumOf { it.length + 1 }
                                        val targetScroll = driver.ui.jcef().callJs(
                                            controlledReferenceSourceAnchorViewportProbe(
                                                offset, scrollTargetIntoView = true
                                            )
                                        )
                                        Files.writeString(
                                            dest.resolve("preview-source-anchor-scroll.txt"),
                                            targetScroll + "\n", StandardCharsets.UTF_8
                                        )
                                        check(targetScroll.lineSequence().any {
                                            it == "target_scroll_requested=true"
                                        }) {
                                            "Bundled Preview exact source-target scroll was not requested: " +
                                                targetScroll.take(500)
                                        }
                                        val probe = controlledReferenceSourceAnchorViewportProbe(offset)
                                        waitFor(
                                            message = "Bundled Preview fully visible source anchor: " + entry.id,
                                            timeout = 20.seconds,
                                            getter = { driver.ui.jcef().callJs(probe) },
                                            checker = { evidence -> evidence.lineSequence().any {
                                                it == "target_visible=true"
                                            } }
                                        )
                                        val anchored = driver.ui.jcef().callJs(probe)
                                        check(anchored.lineSequence().any {
                                            it == "target_visible=true"
                                        }) { "Bundled Preview source anchor drifted before screenshot" }
                                        referencePaintAnchorRecaptures++
                                        check(captureReferencePaint()) {
                                            "Reviewed bundled Preview source-anchor capture is blank"
                                        }
                                        val screenshotAnchor = driver.ui.jcef().callJs(probe)
                                        Files.writeString(
                                            dest.resolve("preview-source-anchor-viewport.txt"),
                                            screenshotAnchor + "\n", StandardCharsets.UTF_8
                                        )
                                        check(screenshotAnchor.lineSequence().any {
                                            it == "target_visible=true"
                                        }) { "Bundled Preview source anchor drifted at screenshot boundary" }
                                    }
                                    heartbeat("case-reference-painted", entry.id)
                                    if (entry.id == "mermaid-flowchart-minimal" || entry.id == "mermaid-gantt") {
                                        val requiredLabel = if (entry.id == "mermaid-gantt") {
                                            "MarkFlow Example Schedule"
                                        } else {
                                            "Rendered correctly?"
                                        }
                                        val svgEvidence = driver.ui.jcef().callJs(
                                            mermaidReferenceSvgProbe(requiredLabel)
                                        )
                                        Files.writeString(
                                            dest.resolve("intellij-mermaid-svg-dom-geometry.txt"),
                                            svgEvidence + "\n", StandardCharsets.UTF_8
                                        )
                                        check(svgEvidence.startsWith(
                                            "schema=markflow-reference-mermaid-svg-dom-geometry/v1\n"
                                        )) {
                                            "E10 genuine bundled Mermaid SVG not source-identifiable; " +
                                                "retained reference probe: " + svgEvidence.take(500)
                                        }
                                        val nativeRow = nativeCapture.nativeRasterGeometry.lineSequence().single {
                                            it.startsWith("index=")
                                        }.split('\t').associate { property ->
                                            val fields = property.split('=', limit = 2)
                                            check(fields.size == 2) { "E10 native raster field malformed" }
                                            fields[0] to fields[1]
                                        }
                                        val svgRows = parseKeyValueLines(svgEvidence)
                                        fun nativeDimension(name: String): Int =
                                            requireNotNull(nativeRow[name]?.toIntOrNull()) {
                                                "E10 native raster missing " + name
                                            }
                                        fun svgDimension(name: String): Double =
                                            requireNotNull(svgRows[name]?.toDoubleOrNull()) {
                                                "E10 reference SVG missing " + name
                                            }
                                        val nativeDisplayedWidth = nativeDimension("displayed_width")
                                        val nativeDisplayedHeight = nativeDimension("displayed_height")
                                        val svgCssWidth = svgDimension("svg_css_width")
                                        val svgCssHeight = svgDimension("svg_css_height")
                                        check(svgCssWidth.isFinite() && svgCssWidth > 0.0 &&
                                            svgCssHeight.isFinite() && svgCssHeight > 0.0)
                                        Files.writeString(
                                            dest.resolve("mermaid-native-reference-size-diagnostic.tsv"),
                                            "schema=markflow-mermaid-native-reference-size/v1\n" +
                                                "gate=DIAGNOSTIC_ONLY_NO_REVIEWED_THRESHOLD\n" +
                                                "case_id\tartifact_width_px\tartifact_height_px\t" +
                                                "native_width_px\tnative_height_px\t" +
                                                "reference_svg_width_css_px\treference_svg_height_css_px\t" +
                                                "native_to_reference_width_ratio\tnative_to_reference_height_ratio\n" +
                                                listOf(entry.id,
                                                    nativeDimension("intrinsic_width"),
                                                    nativeDimension("intrinsic_height"),
                                                    nativeDisplayedWidth, nativeDisplayedHeight,
                                                    svgCssWidth, svgCssHeight,
                                                    nativeDisplayedWidth / svgCssWidth,
                                                    nativeDisplayedHeight / svgCssHeight
                                                ).joinToString("\t") + "\n"
                                        )
                                    }
                                    if (entry.id == "md-atx-headings-h1-h6") {
                                        val dom = driver.ui.jcef()
                                        val referenceHeadingLedger = dom.callJs(headingReferenceDomProbe)
                                        check(referenceHeadingLedger.startsWith(
                                            "schema=markflow-reference-heading-dom-geometry/v1\n"
                                        )) { "Platform JCEF DOM heading probe not authoritative" }
                                        val result = compareHeadingSourceCheckpoints(
                                            nativeCapture.nativeHeadingGeometry, referenceHeadingLedger
                                        )
                                        Files.writeString(
                                            dest.resolve("intellij-heading-dom-geometry.txt"),
                                            referenceHeadingLedger + "\n", StandardCharsets.UTF_8
                                        )
                                        Files.writeString(
                                            dest.resolve("source-heading-relative-drift.tsv"),
                                            result, StandardCharsets.UTF_8
                                        )
                                        val boxLedger = compareRenderedHeadingBoxes(
                                            nativeCapture.nativeHeadingGeometry, referenceHeadingLedger
                                        )
                                        Files.writeString(
                                            dest.resolve("source-heading-rendered-box-drift.tsv"),
                                            boxLedger, StandardCharsets.UTF_8
                                        )
                                        val sourceLines = source.split('\n')
                                        for (lineIdx in 0 until 6) {
                                            val sourceLine = 4 * lineIdx + 2
                                            check(sourceLines[sourceLine] == "Paragraph after H" + (lineIdx + 1) + ".") {
                                                "Stage E6 fixture source identity changed"
                                            }
                                        }
                                        val paragraphDom = dom.callJs(followingParagraphDomProbe)
                                        check(paragraphDom.startsWith(
                                            "schema=markflow-reference-paragraph-text-range/v1\n"
                                        )) { "Genuine platform paragraph text ranges unavailable" }
                                        val paragraphDelta = compareFollowingTextAnchors(
                                            nativeCapture.nativeHeadingGeometry, paragraphDom
                                        )
                                        Files.writeString(
                                            dest.resolve("intellij-following-paragraph-dom-geometry.txt"),
                                            paragraphDom + "\n", StandardCharsets.UTF_8
                                        )
                                        Files.writeString(
                                            dest.resolve("source-following-text-line-drift.tsv"),
                                            paragraphDelta, StandardCharsets.UTF_8
                                        )
                                        Files.writeString(
                                            dest.resolve("heading-layout-reference-policy.txt"),
                                            "schema=markflow-heading-reference-policy/v1\n" +
                                                "policy=PREVIEW_DIAGNOSTIC_ONLY_MARKFLOW_FIRST\n" +
                                                "markflow_heading_contract=OWNED_SOURCE_GEOMETRY_AND_REVIEWED_GOLDEN\n" +
                                                "preview_pixel_or_y_parity=NOT_REQUIRED\n"
                                        )
                                    }
                                    check(driver.withContext(OnDispatcher.EDT) {
                                        preview.sourceText(remoteRef) == normalizedSource &&
                                            (lastRefStamp == null ||
                                                preview.sourceStamp(remoteRef) == lastRefStamp) &&
                                            !preview.sourceUnsaved(remoteRef)
                                    }) { "Bundled Preview document drifted during capture: " + entry.id }
                                    Files.writeString(
                                        dest.resolve("identity.txt"),
                                        Files.readString(dest.resolve("identity.txt")) +
                                            "reference=" + refIdentity + "\nnative_viewport=" +
                                            nativeCapture.nativeViewport.width + "x" +
                                            nativeCapture.nativeViewport.height +
                                            "\npreview_viewport=" +
                                            (reference?.let { it.width.toString() + "x" + it.height }
                                                ?: "NOT_APPLICABLE") + "\n" +
                                            nativeCapture.nativeEnvironment
                                    )
                                    diagnostics.writeDiagnosticPair(dest, sha(entry.bytes), entry.line)
                                    Files.writeString(
                                        dest.resolve("reference-lifecycle.txt"),
                                        "schema=markflow-differential-reference-reuse/v1\n" +
                                            "case_id=" + entry.id + "\n" +
                                            "reuse_mode=single-browser-document-swap\n" +
                                            "reused_from_previous_case=" + reusedFromPreviousCase + "\n" +
                                            "panel_identity=" + baselinePanelIdentity + "\n" +
                                            "cef_identity=" + baselineCefIdentity + "\n" +
                                            driver.withContext(OnDispatcher.EDT) {
                                                preview.previewLifecycleEvidence(remoteRef)
                                            },
                                        StandardCharsets.UTF_8,
                                    )
                                    heartbeat("case-evidence-complete", entry.id)
                                    states[entry.id] = "CAPTURED_UNVERIFIED"
                                    heartbeat("case-complete", entry.id)
                                } catch (cause: Throwable) {
                                    refFailure = cause
                                    heartbeat("case-failed", entry.id)
                                    Files.writeString(dest.resolve("failure.txt"),
                                        cause.javaClass.name + ": " + cause.message + "\n")
                                    deferredDriverFailure = cause
                                    break
                                } finally {
                                    if (referencePaintAttempts > 0) {
                                        println(
                                            "MARKFLOW_REFERENCE_PAINT_TIMING schema=markflow-reference-paint-timing/v1" +
                                                " source_head=" + sourceHead + " case_id=" + entry.id +
                                                " attempts=" + referencePaintAttempts +
                                                " visible=" + referencePaintVisible +
                                                " png_writes=" + referencePaintPngWrites +
                                                " anchor_recaptures=" + referencePaintAnchorRecaptures +
                                                " idle_ns=" + referencePaintIdleNanos +
                                                " capture_ns=" + referencePaintCaptureNanos +
                                                " png_ns=" + referencePaintPngNanos +
                                                " blank_png_ns=" + referencePaintBlankPngNanos +
                                                " predicate_ns=" + referencePaintPredicateNanos
                                        )
                                    }
                                }
                            }
                        } catch (cause: Throwable) {
                            refFailure = cause
                            heartbeat("case-failed", lastComparableEntry.id)
                            Files.writeString(
                                output.resolve(lastComparableEntry.id).resolve("failure.txt"),
                                cause.javaClass.name + ": " + cause.message + "\n"
                            )
                            deferredDriverFailure = cause
                        } finally {
                            val opened = refOpened
                            val remote = refRemoteEditor
                            if (opened != null && remote != null &&
                                refFailure == null && deferredDriverFailure == null) {
                                heartbeat("shared-reference-cleanup-start", lastComparableEntry.id)
                                val sharedCloseEvidence = output.resolve("shared-reference-close-lifecycle.txt")
                                val lastCaseLifecycle = output.resolve(lastComparableEntry.id)
                                    .resolve("reference-lifecycle.txt")
                                val cleanup = runCatching {
                                    check(driver.withContext(OnDispatcher.EDT) {
                                        preview.sourceText(remote) == lastNormalizedSource &&
                                            (lastRefStamp == null ||
                                                preview.sourceStamp(remote) == lastRefStamp) &&
                                            !preview.sourceUnsaved(remote)
                                    }) {
                                        "Shared reference close observed source identity drift: " +
                                            lastComparableEntry.id
                                    }
                                    val beforeHide = "phase=before-hide\n" +
                                        driver.withContext(OnDispatcher.EDT) {
                                            preview.previewLifecycleEvidence(remote)
                                        }
                                    Files.writeString(sharedCloseEvidence, beforeHide, StandardCharsets.UTF_8)
                                    Files.writeString(
                                        lastCaseLifecycle,
                                        beforeHide,
                                        StandardCharsets.UTF_8,
                                        java.nio.file.StandardOpenOption.CREATE,
                                        java.nio.file.StandardOpenOption.APPEND,
                                    )
                                    if (previewAttached) {
                                        driver.withContext(OnDispatcher.EDT) {
                                            preview.restoreNative(remote)
                                        }
                                        waitFor(
                                            message = "Bundled Preview panel detached before close: " +
                                                lastComparableEntry.id,
                                            timeout = 20.seconds,
                                            getter = { driver.withContext(OnDispatcher.EDT) {
                                                preview.completeNativeRestore(remote)
                                            } },
                                            checker = { it }
                                        )
                                        val waitStartEvidence = "phase=after-hide\n" +
                                            driver.withContext(OnDispatcher.EDT) {
                                                preview.previewLifecycleEvidence(remote)
                                            } +
                                            "phase=native-close-wait-start\n" +
                                            driver.withContext(OnDispatcher.EDT) {
                                                preview.detachedReferenceBrowserEvidence()
                                            }
                                        Files.writeString(
                                            sharedCloseEvidence,
                                            waitStartEvidence,
                                            StandardCharsets.UTF_8,
                                            java.nio.file.StandardOpenOption.APPEND,
                                        )
                                        Files.writeString(
                                            lastCaseLifecycle,
                                            waitStartEvidence,
                                            StandardCharsets.UTF_8,
                                            java.nio.file.StandardOpenOption.APPEND,
                                        )
                                        awaitBundledReferenceClose(
                                            message = "Bundled Preview native browser closed after shared reuse: " +
                                                lastComparableEntry.id,
                                            evidence = sharedCloseEvidence,
                                            closed = { driver.withContext(OnDispatcher.EDT) {
                                                preview.detachedReferenceBrowserClosed()
                                            } },
                                            snapshot = { driver.withContext(OnDispatcher.EDT) {
                                                preview.detachedReferenceBrowserEvidence()
                                            } },
                                        )
                                        heartbeat("case-reference-native-close-complete", lastComparableEntry.id)
                                        val closeCompleteEvidence = "phase=native-close-complete\n" +
                                            driver.withContext(OnDispatcher.EDT) {
                                                preview.detachedReferenceBrowserEvidence()
                                            }
                                        Files.writeString(
                                            sharedCloseEvidence,
                                            closeCompleteEvidence,
                                            StandardCharsets.UTF_8,
                                            java.nio.file.StandardOpenOption.APPEND,
                                        )
                                        Files.writeString(
                                            lastCaseLifecycle,
                                            closeCompleteEvidence,
                                            StandardCharsets.UTF_8,
                                            java.nio.file.StandardOpenOption.APPEND,
                                        )
                                    }
                                    markFlow.closeMarkdown(remote, sharedRefFileName)
                                    waitFor(
                                        message = "MarkFlow derived JCEF runtime returns to baseline after shared reuse",
                                        timeout = 20.seconds,
                                        getter = {
                                            driver.withContext(OnDispatcher.EDT) {
                                                rendererLifecycle.liveRuntimeCount()
                                            }
                                        },
                                        checker = { live -> live == rendererBaseline },
                                    )
                                    heartbeat("shared-reference-cleanup-complete", lastComparableEntry.id)
                                }
                                val cleanupError = cleanup.exceptionOrNull()
                                if (cleanupError != null) {
                                    states[lastComparableEntry.id] = "CAPTURE_FAILED"
                                    heartbeat("case-failed", lastComparableEntry.id)
                                    val failureText = "schema=markflow-manifest-cleanup-failure/v1\n" +
                                        "case_id=" + lastComparableEntry.id + "\n" +
                                        "reason=" + cleanupError.javaClass.name + ": " +
                                            (cleanupError.message ?: "NO_MESSAGE") + "\n" +
                                        cleanupError.stackTraceToString() + "\n"
                                    Files.writeString(
                                        output.resolve("shared-reference-close-failure.txt"),
                                        failureText,
                                        StandardCharsets.UTF_8,
                                    )
                                    Files.writeString(
                                        output.resolve(lastComparableEntry.id).resolve("cleanup-failure.txt"),
                                        failureText,
                                        StandardCharsets.UTF_8,
                                    )
                                    deferredDriverFailure = cleanupError
                                }
                            } else if (opened != null && remote != null) {
                                heartbeat("shared-reference-cleanup-deferred-to-ide-close", lastComparableEntry.id)
                                Files.writeString(
                                    output.resolve("shared-reference-close-lifecycle.txt"),
                                    "phase=deferred-to-ide-close-after-fatal-case\n" +
                                        "reason=preserve-primary-failure-and-exit-driver-cleanly\n",
                                    StandardCharsets.UTF_8,
                                    java.nio.file.StandardOpenOption.CREATE,
                                    java.nio.file.StandardOpenOption.APPEND,
                                )
                            }
                            try {
                                Files.deleteIfExists(sharedRefPath)
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
                heartbeat("case-loop-complete")
            }
            val driverLaunchStart = System.nanoTime()
            context.runIdeWithDriver(
                // IDEA Starter defaults the whole IDE process to 10 minutes. That is appropriate
                // for the bounded PR capture, but the complete 89-case acceptance corpus cannot
                // finish inside that process lifetime. Keep the ordinary contract bounded while
                // leaving cleanup headroom under the workflow's 85-minute outer timeout.
                runTimeout = if (contract != "capture") 75.minutes else 12.minutes,
            ) {
                if (contract == "acceptance" || controlledFullCorpus) {
                    // Starter.calculateVmOptions() injects 10_000 before per-run patches.
                    // Override it only after Starter defaults are assembled so both the
                    // authoritative acceptance and controlled #353 diagnostic use the
                    // production registry default while bundled Markdown owns its own pool.
                    addVMOptionsPatch {
                        addSystemProperty("ide.browser.jcef.jsQueryPoolSize", 0)
                    }
                }
            }.useDriverAndCloseIde {
                captureManifestInOpenProject(driverLaunchStart)
            }
            deferredDriverFailure?.let { throw it }
        } catch (cause: Throwable) {
            failure = cause
        } finally {
            val records = inventory.joinToString(",\n") {
                "    {\"case_id\":\"" + it.id + "\",\"manifest_case_id\":\"" +
                    it.parent + "\",\"classification\":\"" + it.classification +
                    "\",\"capture_status\":\"" + states.getValue(it.id) + "\"}"
            }
            val captured = states.values.count { it == "CAPTURED_UNVERIFIED" }
            val failed = states.values.count { it == "CAPTURE_FAILED" }
            // Every retained structural finding is now a MarkFlow-owned failure.
            // Preview-only geometry differences stay diagnostic and never enter
            // this failure ledger.
            val captureFailures = structuralFailures.toList()
            Files.writeString(
                output.resolve("candidate-structural-failures.tsv"),
                "case_id\tcandidate_gate\tobserved\tlimit\n" +
                    structuralFailures.joinToString("\n", postfix = "\n")
            )
            Files.writeString(output.resolve("summary.json"),
                "{\n\"schema\":\"markflow-stage-d-capture/v1\",\n" +
                    "\"source_head\":\"" + sourceHead + "\",\n" +
                    "\"manifest_sha256\":\"" + sha(manifest) + "\",\n" +
                    "\"manifest_cases\":88,\n\"expanded_cases\":" + inventory.size + ",\n" +
                    "\"selected_cases\":" + selected.size + ",\n" +
                    "\"review_only_cases\":" + reviewCases.size + ",\n" +
                    "\"captured_unverified\":" + captured + ",\n" +
                    "\"capture_failed\":" + failed + ",\n" +
                    "\"not_executed\":" +
                        inventory.count { states[it.id] == "NOT_EXECUTED" } + ",\n" +
                    "\"geometry_gate\":\"" +
                        (if (captureFailures.isEmpty()) "PENDING_REVIEW_AND_FULL_CORPUS"
                         else "FAIL_KNOWN_DEFECT_CANDIDATE_BOUNDS") + "\",\n" +
                    "\"capture_contract\":\"" + contract + "\",\n" +
                    "\"capture_failure_count\":" + captureFailures.size + ",\n" +
                    "\"acceptance_review_required_count\":" +
                        (structuralFailures.size - captureFailures.size) + ",\n" +
                    "\"release_eligible\":false,\n" +
                    "\"candidate_structural_failure_count\":" + structuralFailures.size + ",\n" +
                    "\"full_differential_acceptance\":false,\n" +
                    "\"cases\":[\n" + records + "\n]}\n")
            sandbox.toFile().deleteRecursively()
        }
        if (failure != null) throw failure
        val incomplete = selected.filter { states[it.id] != "CAPTURED_UNVERIFIED" }
        check(incomplete.isEmpty()) {
            "Stage E9 selected-case capture remains FAIL: " +
                incomplete.joinToString { it.id + "=" + states.getValue(it.id) } +
                "; retained structural failures: " + structuralFailures.joinToString("; ")
        }
        // Capture CI remains strict about missing/invalid captures and
        // unexpected real structural defects. It must NOT claim that reviewed
        // box-model parity, or all 89 manifest cases, passed.
        val captureFailures = structuralFailures.toList()
        check(captureFailures.isEmpty()) {
            "Stage D actual structural capture failures: " +
                captureFailures.joinToString("; ")
        }
        if (contract == "acceptance") {
            check(structuralFailures.isEmpty() &&
                selected.size == inventory.size &&
                inventory.all { states[it.id] == "CAPTURED_UNVERIFIED" }) {
                "Full differential acceptance BLOCKED: " +
                    (inventory.size - states.values.count { it == "CAPTURED_UNVERIFIED" }) +
                    " source cases not captured, " + structuralFailures.size +
                    " unresolved structural/review findings. No threshold bypass permitted."
            }
            // Complete execution is only the evidence-generation milestone.
            // Bind the final verdict to an explicit repository-owned review ledger.
            // The ledger may reference an earlier evidence run, but every source,
            // manifest identity and Mermaid block must still match this exact checkout.
            val ledgerPath =
                root.resolve("fixtures/differential-acceptance/acceptance-ledger.tsv")
            val ledgerBytes = Files.readAllBytes(ledgerPath)
            val decisions = parseReviewedAcceptanceLedger(
                String(ledgerBytes, StandardCharsets.UTF_8), inventory
            )
            val rejected = decisions.values.filter { it.reviewResult != "ACCEPT" }
            check(rejected.isEmpty()) {
                "Full #353 reviewed acceptance ledger contains rejected cases: " +
                    rejected.joinToString { it.caseId + "=" + it.reviewResult }
            }
            val reviewedEvidenceHead =
                decisions.values.map { it.evidenceSourceHead }.toSet().single()
            val reviewedEvidenceRunId =
                decisions.values.map { it.evidenceRunId }.toSet().single()
            Files.writeString(
                output.resolve("acceptance.json"),
                "{\n" +
                    "\"schema\":\"markflow-full-differential-acceptance/v1\",\n" +
                    "\"source_head\":\"" + sourceHead + "\",\n" +
                    "\"manifest_sha256\":\"" + sha(manifest) + "\",\n" +
                    "\"acceptance_ledger_sha256\":\"" + sha(ledgerBytes) + "\",\n" +
                    "\"expanded_cases\":" + inventory.size + ",\n" +
                    "\"reviewed_cases\":" + decisions.size + ",\n" +
                    "\"reviewed_evidence_source_head\":\"" +
                        reviewedEvidenceHead + "\",\n" +
                    "\"reviewed_evidence_run_id\":" + reviewedEvidenceRunId + ",\n" +
                    "\"full_differential_acceptance\":true,\n" +
                    "\"release_eligible\":false,\n" +
                    "\"remaining_release_chain\":\"#348 -> #309 -> #156 -> #84 -> #52\"\n" +
                    "}\n",
                StandardCharsets.UTF_8
            )
        }
    }

    private fun writeDeterministicLocalImage(path: Path) {
        Files.createDirectories(requireNotNull(path.parent))
        val image = BufferedImage(240, 96, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            graphics.color = java.awt.Color(248, 249, 250)
            graphics.fillRect(0, 0, image.width, image.height)
            graphics.color = java.awt.Color(32, 95, 180)
            graphics.fillRect(16, 16, 64, 64)
            graphics.color = java.awt.Color(37, 150, 120)
            graphics.fillRect(88, 16, 64, 64)
            graphics.color = java.awt.Color(203, 83, 73)
            graphics.fillRect(160, 16, 64, 64)
        } finally {
            graphics.dispose()
        }
        check(ImageIO.write(image, "png", path.toFile())) { "PNG writer unavailable" }
    }

    private fun parseReviewedAcceptanceLedger(
        raw: String,
        inventory: List<Case>,
    ): Map<String, AcceptanceDecision> {
        check(raw.endsWith("\n") && !raw.contains('\r')) {
            "Reviewed acceptance ledger must use complete LF lines"
        }
        val rows = raw.trimEnd('\n').split('\n')
        check(rows.firstOrNull() == reviewedAcceptanceLedgerHeader) {
            "Reviewed acceptance ledger schema changed"
        }
        val indexed = inventory.associateBy { it.id }
        check(indexed.size == inventory.size) { "Duplicate expanded acceptance case identity" }
        val decisions = linkedMapOf<String, AcceptanceDecision>()
        val expandedId = Regex("[a-z0-9]+(?:-[a-z0-9]+)*(?:--block-[0-9]{2})?")
        val manifestId = Regex("[a-z0-9]+(?:-[a-z0-9]+)*")
        val sha256 = Regex("[0-9a-f]{64}")
        val gitSha = Regex("[0-9a-f]{40}")
        val runId = Regex("[1-9][0-9]*")
        for (row in rows.drop(1)) {
            check(row.isNotBlank()) { "Reviewed acceptance ledger contains a blank row" }
            val fields = row.split('\t', limit = 10)
            check(fields.size == 10) { "Malformed reviewed acceptance ledger row" }
            val decision = AcceptanceDecision(
                caseId = fields[0],
                manifestId = fields[1],
                sourceSha256 = fields[2],
                blockSha256 = fields[3],
                classification = fields[4],
                visualExpectation = fields[5],
                reviewResult = fields[6],
                evidenceSourceHead = fields[7],
                evidenceRunId = fields[8],
                reviewNote = fields[9],
            )
            check(expandedId.matches(decision.caseId)) {
                "Unsafe reviewed acceptance case ID: " + decision.caseId
            }
            check(manifestId.matches(decision.manifestId)) {
                "Unsafe reviewed acceptance manifest ID: " + decision.manifestId
            }
            check(sha256.matches(decision.sourceSha256)) {
                "Malformed reviewed source SHA-256: " + decision.caseId
            }
            check(decision.blockSha256 == "none" || sha256.matches(decision.blockSha256)) {
                "Malformed reviewed Mermaid block SHA-256: " + decision.caseId
            }
            check(decision.reviewResult == "ACCEPT" || decision.reviewResult == "REJECT") {
                "Unknown reviewed acceptance result: " + decision.caseId
            }
            check(gitSha.matches(decision.evidenceSourceHead)) {
                "Malformed reviewed evidence source HEAD: " + decision.caseId
            }
            check(runId.matches(decision.evidenceRunId)) {
                "Malformed reviewed evidence run ID: " + decision.caseId
            }
            check(decision.reviewNote.isNotBlank() && !decision.reviewNote.contains('\t')) {
                "Reviewed acceptance note is required and must be one TSV field: " + decision.caseId
            }
            check(decisions.put(decision.caseId, decision) == null) {
                "Duplicate reviewed acceptance case: " + decision.caseId
            }
            val entry = requireNotNull(indexed[decision.caseId]) {
                "Unknown reviewed acceptance case: " + decision.caseId
            }
            check(decision.manifestId == entry.parent) {
                "Reviewed acceptance manifest identity drifted: " + decision.caseId
            }
            check(decision.sourceSha256 == sha(entry.bytes)) {
                "Reviewed acceptance source bytes drifted: " + decision.caseId
            }
            check(decision.blockSha256 == (entry.blockHash ?: "none")) {
                "Reviewed acceptance Mermaid block drifted: " + decision.caseId
            }
            check(decision.classification == entry.classification) {
                "Reviewed acceptance classification drifted: " + decision.caseId
            }
            check(decision.visualExpectation == entry.visualExpectation) {
                "Reviewed acceptance visual contract drifted: " + decision.caseId
            }
        }
        check(decisions.keys == indexed.keys) {
            val missing = indexed.keys - decisions.keys
            val extra = decisions.keys - indexed.keys
            "Reviewed acceptance ledger coverage mismatch: reviewed=" + decisions.size +
                " expected=" + indexed.size + " missing=" + missing.joinToString(",") +
                " extra=" + extra.joinToString(",")
        }
        check(decisions.values.map { it.evidenceSourceHead }.toSet().size == 1) {
            "Reviewed acceptance ledger must bind one evidence source HEAD"
        }
        check(decisions.values.map { it.evidenceRunId }.toSet().size == 1) {
            "Reviewed acceptance ledger must bind one evidence workflow run"
        }
        return decisions
    }

    private fun requiresReferenceFirstPaintSourceProof(
        contract: String, sourceOwnershipDiagnostic: Boolean,
    ): Boolean = contract == "acceptance" ||
        (contract == "capture" && !sourceOwnershipDiagnostic)

    private fun referenceFirstPaintReady(
        rasterVisible: Boolean, evidence: String, required: Set<String>,
    ): Boolean = rasterVisible && referencePaintSourceProofMatches(evidence, required)

    // A nonblank OS raster can be a notification painted over an empty
    // bundled Preview. Source readiness is independent of pixel occupancy.
    private fun referencePaintSourceProofMatches(
        evidence: String, required: Set<String>,
    ): Boolean {
        val lines = evidence.lineSequence().toList()
        return required.all { expected ->
            expected in lines && lines.count {
                it.substringBefore('=') == expected.substringBefore('=')
            } == 1
        }
    }

    private fun referencePaintSourceProofNegativeControls(): Boolean {
        val required = setOf(
            "schema=markflow-controlled-reference-source-anchor-viewport/v1",
            "source_offset=4870",
            "target_connected=true",
            "target_scroll_requested=false",
            "negative_controls=true",
        )
        val valid = required.joinToString("\n")
        // Reproduce a nonblank raster containing only an IDE notification.
        // The pixel predicate alone admits it, but missing source DOM must not.
        val notificationOnly = BufferedImage(1000, 600, BufferedImage.TYPE_INT_RGB)
        val graphics = notificationOnly.createGraphics()
        try {
            graphics.color = java.awt.Color.WHITE
            graphics.fillRect(0, 0, notificationOnly.width, notificationOnly.height)
            graphics.color = java.awt.Color.DARK_GRAY
            graphics.fillRect(700, 30, 250, 120)
        } finally {
            graphics.dispose()
        }
        val visible = MarkFlowStarterDifferentialPreviewSmokeTest()
            .referenceHasVisibleContent(notificationOnly)
        val missing = "FAIL: no md-src-pos element contains source offset=4870"
        return requiresReferenceFirstPaintSourceProof("capture", false) &&
            requiresReferenceFirstPaintSourceProof("acceptance", false) &&
            !requiresReferenceFirstPaintSourceProof("capture", true) &&
            !requiresReferenceFirstPaintSourceProof("controlled-capture", false) &&
            visible &&
            !referenceFirstPaintReady(visible, missing, required) &&
            !referenceFirstPaintReady(false, valid, required) &&
            referenceFirstPaintReady(true, valid + "\ntarget_visible=false", required) &&
            referencePaintSourceProofMatches(valid + "\ntarget_visible=false", required) &&
            !referencePaintSourceProofMatches(
                "FAIL: no md-src-pos element contains source offset=4870", required
            ) &&
            !referencePaintSourceProofMatches(valid.replace("4870", "4869"), required) &&
            !referencePaintSourceProofMatches(valid.replace("target_connected=true", "target_connected=false"), required) &&
            !referencePaintSourceProofMatches(valid.replace("target_scroll_requested=false", "target_scroll_requested=true"), required) &&
            !referencePaintSourceProofMatches(valid + "\nsource_offset=4869", required) &&
            !referencePaintSourceProofMatches(valid.replace("negative_controls=true", "negative_controls=false"), required)
    }

    private fun acceptanceLedgerNegativeControls(): Boolean {
        val markdownBytes = "# reviewed\n".toByteArray(StandardCharsets.UTF_8)
        val mermaidBytes =
            "```mermaid\ngraph TD\nA-->B\n```\n".toByteArray(StandardCharsets.UTF_8)
        val inventory = listOf(
            Case(
                "md-reviewed", "md-reviewed", "markdown", "supported",
                "fixtures/md-reviewed.md", markdownBytes, 0, null,
                "source-anchored-geometry", true
            ),
            Case(
                "mermaid-reviewed", "mermaid-reviewed", "mermaid", "supported",
                "fixtures/mermaid-reviewed.md", mermaidBytes, 0,
                sha("graph TD\nA-->B".toByteArray(StandardCharsets.UTF_8)),
                "diagram-semantic-perceptual", true
            ),
        )
        val evidenceHead = "1".repeat(40)
        fun row(
            entry: Case,
            result: String = "ACCEPT",
            sourceHash: String = sha(entry.bytes),
            parent: String = entry.parent,
            run: String = "38599999999",
            head: String = evidenceHead,
        ): String =
            listOf(
                entry.id,
                parent,
                sourceHash,
                entry.blockHash ?: "none",
                entry.classification,
                entry.visualExpectation,
                result,
                head,
                run,
                "reviewed-source-bound-evidence",
            ).joinToString("\t")

        val valid = reviewedAcceptanceLedgerHeader + "\n" +
            inventory.joinToString("\n") { row(it) } + "\n"
        val missing = reviewedAcceptanceLedgerHeader + "\n" + row(inventory.first()) + "\n"
        val duplicate = reviewedAcceptanceLedgerHeader + "\n" +
            row(inventory.first()) + "\n" + row(inventory.first()) + "\n"
        val staleSource = reviewedAcceptanceLedgerHeader + "\n" +
            row(inventory.first(), sourceHash = "0".repeat(64)) + "\n" +
            row(inventory.last()) + "\n"
        val wrongParent = reviewedAcceptanceLedgerHeader + "\n" +
            row(inventory.first(), parent = "md-other") + "\n" +
            row(inventory.last()) + "\n"
        val malformedResult = reviewedAcceptanceLedgerHeader + "\n" +
            row(inventory.first(), result = "PASS") + "\n" +
            row(inventory.last()) + "\n"
        val malformedRun = reviewedAcceptanceLedgerHeader + "\n" +
            row(inventory.first(), run = "0") + "\n" +
            row(inventory.last()) + "\n"
        val mixedRun = reviewedAcceptanceLedgerHeader + "\n" +
            row(inventory.first(), run = "38599999999") + "\n" +
            row(inventory.last(), run = "38600000000") + "\n"
        val mixedHead = reviewedAcceptanceLedgerHeader + "\n" +
            row(inventory.first()) + "\n" +
            row(inventory.last(), head = "2".repeat(40)) + "\n"
        val explicitReject = reviewedAcceptanceLedgerHeader + "\n" +
            row(inventory.first(), result = "REJECT") + "\n" +
            row(inventory.last()) + "\n"

        return runCatching { parseReviewedAcceptanceLedger(valid, inventory) }.isSuccess &&
            runCatching { parseReviewedAcceptanceLedger(missing, inventory) }.isFailure &&
            runCatching { parseReviewedAcceptanceLedger(duplicate, inventory) }.isFailure &&
            runCatching { parseReviewedAcceptanceLedger(staleSource, inventory) }.isFailure &&
            runCatching { parseReviewedAcceptanceLedger(wrongParent, inventory) }.isFailure &&
            runCatching { parseReviewedAcceptanceLedger(malformedResult, inventory) }.isFailure &&
            runCatching { parseReviewedAcceptanceLedger(malformedRun, inventory) }.isFailure &&
            runCatching { parseReviewedAcceptanceLedger(mixedRun, inventory) }.isFailure &&
            runCatching { parseReviewedAcceptanceLedger(mixedHead, inventory) }.isFailure &&
            runCatching {
                val decisions = parseReviewedAcceptanceLedger(explicitReject, inventory)
                check(decisions.values.any { it.reviewResult == "REJECT" })
            }.isSuccess
    }

    private data class MarkdownAnchor(val line: Int, val text: String)

    private fun markdownAnchors(root: Path): Map<String, MarkdownAnchor> {
        val path = root.resolve("fixtures/differential-acceptance/markdown-anchors.tsv")
        val raw = Files.readString(path, StandardCharsets.UTF_8)
        check(raw.endsWith("\n") && !raw.contains('\r')) {
            "Markdown anchor ledger must use complete LF lines"
        }
        val rows = raw.trimEnd('\n').split('\n')
        check(rows.first() == "case_id\tsource_line_zero_based\tanchor_text") {
            "Markdown anchor ledger schema changed"
        }
        val result = linkedMapOf<String, MarkdownAnchor>()
        for (row in rows.drop(1)) {
            val fields = row.split('\t', limit = 3)
            check(fields.size == 3 && fields[2].isNotEmpty()) {
                "Malformed Markdown anchor ledger row"
            }
            val caseId = fields[0]
            check(caseId.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*"))) {
                "Unsafe Markdown anchor case ID"
            }
            val line = fields[1].toIntOrNull()
            check(line != null && line >= 0) { "Invalid Markdown anchor line: " + caseId }
            check(result.put(caseId, MarkdownAnchor(line, fields[2])) == null) {
                "Duplicate Markdown anchor: " + caseId
            }
        }
        return result
    }

    private fun inventory(root: Path, manifest: String): List<Case> {
        check(manifest.endsWith("\n") && !manifest.contains('\r'))
        val rows = manifest.trimEnd('\n').split('\n')
        check(rows.first().split('\t').size == 12)
        val anchors = markdownAnchors(root)
        val markdownIds = mutableSetOf<String>()
        val items = mutableListOf<Case>()
        val ids = mutableSetOf<String>()
        for (row in rows.drop(1)) {
            val parts = row.split('\t')
            check(parts.size == 12 && ids.add(parts[0]))
            val id = parts[0]
            check(id.matches(Regex("[a-z0-9]+(?:-[a-z0-9]+)*")))
            val domain = parts[1]
            check(domain == "markdown" || domain == "mermaid")
            val classification = parts[3]
            check(classification in setOf("supported", "degraded", "unsupported"))
            val visualExpectation = parts[7]
            check(visualExpectation in setOf(
                "source-anchored-geometry", "diagram-semantic-perceptual",
                "diagnostic-only", "no-parity-expected"
            ))
            check(parts[4] == "covered" && parts[6] == "exact-source")
            val path = parts[5]
            check(path.matches(Regex("[A-Za-z0-9._/-]+")) &&
                !path.startsWith("/") && path.split('/').none { it == "." || it == ".." })
            val file = root.resolve(path).toRealPath()
            check(file.startsWith(root.toRealPath()) && Files.isRegularFile(file))
            val bytes = Files.readAllBytes(file)
            check(bytes.isNotEmpty())
            val source = String(bytes, StandardCharsets.UTF_8)
            check(source.toByteArray(StandardCharsets.UTF_8).contentEquals(bytes))
            check(parts[8] == "yes" || parts[8] == "no")
            val comparable = parts[8] == "yes"
            if (domain == "markdown") {
                check(markdownIds.add(id))
                val anchor = requireNotNull(anchors[id]) {
                    "Missing reviewed Markdown source anchor: " + id
                }
                val sourceLines = source.split('\n')
                check(sourceLines.getOrNull(anchor.line) == anchor.text) {
                    "Reviewed Markdown source anchor drifted: " + id +
                        " line=" + anchor.line
                }
                val targetStartOffset = sourceLines.take(anchor.line).sumOf { it.length + 1 }
                val targetEndOffsetExclusive = targetStartOffset + anchor.text.length
                check(targetEndOffsetExclusive <= source.length &&
                    source.substring(targetStartOffset, targetEndOffsetExclusive) == anchor.text) {
                    "Reviewed Markdown source range drifted: " + id
                }
                val sourceTarget = ReviewedSourceTarget(
                    sourceSha256 = sha(bytes),
                    line = anchor.line,
                    startOffset = targetStartOffset,
                    endOffsetExclusive = targetEndOffsetExclusive,
                    text = anchor.text,
                )
                items += Case(
                    id, id, domain, classification, path, bytes, anchor.line, null,
                    visualExpectation, comparable, sourceTarget
                )
            } else {
                val lines = source.split('\n')
                val blocks = mutableListOf<Pair<Int, String>>()
                var pos = 0
                val opener = Regex("^ {0,3}(\u0060{3,}|~{3,})mermaid[ \\t]*$")
                while (pos < lines.size) {
                    val opening = opener.matchEntire(lines[pos])
                    if (opening == null) { pos++; continue }
                    val fence = opening.groupValues[1]
                    var end = pos + 1
                    while (end < lines.size) {
                        val closing = lines[end].trim()
                        if (closing.length >= fence.length &&
                            closing.all { it == fence[0] }) break
                        end++
                    }
                    check(end < lines.size && end > pos + 1) { "Unclosed Mermaid block: " + path }
                    val body = lines.subList(pos + 1, end).joinToString("\n")
                    check(body.isNotBlank())
                    blocks += pos to sha(body.toByteArray(StandardCharsets.UTF_8))
                    pos = end + 1
                }
                check(blocks.isNotEmpty()) { "Mermaid blocks omitted: " + path }
                blocks.forEachIndexed { index, block ->
                    val caseId = if (blocks.size == 1) id else
                        id + "--block-" + (index + 1).toString().padStart(2, '0')
                    items += Case(caseId, id, domain, classification, path,
                        bytes, block.first, block.second, visualExpectation, comparable)
                }
            }
        }
        check(anchors.keys == markdownIds) {
            "Markdown anchor ledger must cover exactly the manifest Markdown cases"
        }
        return items
    }

    /**
     * From the actual bundled Markdown preview DOM. Each heading must match the
     * review-owned H1-H6 source fixture exactly; a blank or unrelated JCEF page
     * is not an oracle. Relative bounding coordinates are invariant under a
     * shared browser scroll displacement (unlike viewport screenshot offsets).
     */

    /**
     * Browser-bound generic DOM evidence. Mermaid renderers do not all expose
     * their painted surface as a top-level <svg>. This controlled-capture probe
     * is diagnostic-first: retain the exact browser-bound surface inventory
     * across the document, same-origin frames and open shadow roots, while the
     * OS screenshot remains the independent proof that the controlled panel
     * actually painted. Full visual parity still requires independent review.
     */
    private fun controlledReferenceGenericDomProbe(expectMermaidSvg: Boolean): String = """
        (() => {
          const body = document.body;
          if (!body || !document.documentElement) return 'FAIL: missing body';
          const box = body.getBoundingClientRect();
          if (!Number.isFinite(box.width) || box.width <= 0 ||
              !Number.isFinite(box.height) || box.height <= 0 ||
              body.children.length === 0 ||
              (document.documentElement.outerHTML || '').length < 100) {
            return 'FAIL: controlled DOM empty or geometrically invalid';
          }

          const visible = element => {
            try {
              const rect = element.getBoundingClientRect();
              const view = element.ownerDocument && element.ownerDocument.defaultView;
              const style = view ? view.getComputedStyle(element) : null;
              return rect.width > 0 && rect.height > 0 &&
                (!style || (style.display !== 'none' && style.visibility !== 'hidden'));
            } catch (_) {
              return false;
            }
          };
          const topLevelVisibleSvgs = Array.from(body.querySelectorAll('svg'))
            .filter(visible).length;
          const inventory = {
            roots: 0,
            shadowRoots: 0,
            sameOriginIframes: 0,
            inaccessibleIframes: 0,
            visibleIframes: 0,
            visibleSvgs: 0,
            visibleCanvases: 0,
            visibleImages: 0,
            visibleNamedHosts: 0,
            visibleElements: 0
          };
          const candidates = [];
          const visitedRoots = new Set();
          const inspectRoot = root => {
            if (!root || visitedRoots.has(root) || !root.querySelectorAll) return;
            visitedRoots.add(root);
            inventory.roots++;
            for (const element of Array.from(root.querySelectorAll('*'))) {
              const tag = (element.tagName || '').toLowerCase();
              const isVisible = visible(element);
              if (isVisible) {
                inventory.visibleElements++;
                if (tag === 'svg') inventory.visibleSvgs++;
                if (tag === 'canvas') inventory.visibleCanvases++;
                if (tag === 'img') inventory.visibleImages++;
                if (tag === 'iframe') inventory.visibleIframes++;
                const className = typeof element.className === 'string'
                  ? element.className
                  : (element.className && element.className.baseVal) || '';
                const descriptor = ((element.id || '') + ' ' + className + ' ' +
                  (element.getAttribute && (
                    element.getAttribute('data-mermaid') ||
                    element.getAttribute('data-diagram') ||
                    ''
                  ))).toLowerCase();
                if (/(mermaid|cynefin|diagram)/.test(descriptor)) {
                  inventory.visibleNamedHosts++;
                  if (candidates.length < 12) {
                    candidates.push(
                      tag + '#' + (element.id || '-') + '.' +
                      String(className || '-').replace(/[\t\r\n|]+/g, '_').slice(0, 120)
                    );
                  }
                }
              }
              if (element.shadowRoot) {
                inventory.shadowRoots++;
                inspectRoot(element.shadowRoot);
              }
              if (tag === 'iframe') {
                try {
                  const child = element.contentDocument;
                  if (child) {
                    inventory.sameOriginIframes++;
                    inspectRoot(child);
                  } else {
                    inventory.inaccessibleIframes++;
                  }
                } catch (_) {
                  inventory.inaccessibleIframes++;
                }
              }
            }
          };
          inspectRoot(document);

          const mermaidSurface = !$expectMermaidSvg ? 'NOT_REQUIRED'
            : inventory.visibleSvgs > 0 ? 'SVG'
            : inventory.visibleCanvases > 0 ? 'CANVAS'
            : inventory.visibleImages > 0 ? 'IMG'
            : inventory.visibleIframes > 0 ? 'IFRAME_HOST'
            : inventory.visibleNamedHosts > 0 ? 'NAMED_DOM_HOST'
            : 'NOT_IDENTIFIED';

          return [
            'schema=markflow-controlled-reference-generic-dom/v2',
            'document_ready_state=' + document.readyState,
            'body_child_count=' + body.children.length,
            'body_text_characters=' + (body.textContent || '').length,
            'visible_svg_count=' + topLevelVisibleSvgs,
            'deep_visible_svg_count=' + inventory.visibleSvgs,
            'deep_visible_canvas_count=' + inventory.visibleCanvases,
            'deep_visible_image_count=' + inventory.visibleImages,
            'visible_iframe_count=' + inventory.visibleIframes,
            'same_origin_iframe_count=' + inventory.sameOriginIframes,
            'inaccessible_iframe_count=' + inventory.inaccessibleIframes,
            'shadow_root_count=' + inventory.shadowRoots,
            'inspected_root_count=' + inventory.roots,
            'visible_named_render_host_count=' + inventory.visibleNamedHosts,
            'visible_element_count=' + inventory.visibleElements,
            'mermaid_surface_gate=DIAGNOSTIC_ONLY_NO_ASSUMED_SVG',
            'mermaid_surface_observation=' + mermaidSurface,
            'render_surface_candidates=' + (candidates.length ? candidates.join('|') : 'NONE'),
            'body_css_width=' + box.width.toFixed(3),
            'body_css_height=' + box.height.toFixed(3),
            'document_scroll_height=' + document.documentElement.scrollHeight,
            'window_scroll_x=' + window.scrollX,
            'window_scroll_y=' + window.scrollY,
            'first_child_top=' + body.children[0].getBoundingClientRect().top.toFixed(3),
            'first_child_bottom=' + body.children[0].getBoundingClientRect().bottom.toFixed(3),
            'body_display=' + getComputedStyle(body).display,
            'body_visibility=' + getComputedStyle(body).visibility,
            'viewport_width=' + window.innerWidth,
            'viewport_height=' + window.innerHeight,
            'html_length=' + document.documentElement.outerHTML.length
          ].join('\n');
        })()
    """.trimIndent()

    /**
     * Full-viewport geometry is the source-anchor capture requirement, not
     * intersection: a clipped first list/table row is not a reviewed reference.
     * The DOM probe below implements this exact predicate on the real browser.
     */
    private fun controlledReferenceViewportMode(
        left: Double, top: Double, right: Double, bottom: Double,
        viewportWidth: Double, viewportHeight: Double,
    ): String? {
        if (!listOf(left, top, right, bottom, viewportWidth, viewportHeight)
                .all(Double::isFinite) ||
            viewportWidth <= 0.0 || viewportHeight <= 0.0 ||
            right <= left || bottom <= top
        ) return null
        if (left >= 0.0 && top >= 0.0 &&
            right <= viewportWidth && bottom <= viewportHeight
        ) return "FULL_TARGET"

        val targetWidth = right - left
        val targetHeight = bottom - top
        val oversizeX = targetWidth > viewportWidth
        val oversizeY = targetHeight > viewportHeight
        if (!oversizeX && !oversizeY) return null
        val centerX = viewportWidth / 2.0
        val centerY = viewportHeight / 2.0
        val xVisible = if (oversizeX) left <= centerX && right >= centerX
            else left >= 0.0 && right <= viewportWidth
        val yVisible = if (oversizeY) top <= centerY && bottom >= centerY
            else top >= 0.0 && bottom <= viewportHeight
        return if (xVisible && yVisible) "OVERSIZE_CENTERED_SLICE" else null
    }

    /** Reject ordinary clipping while explicitly distinguishing genuine oversize targets. */
    private fun controlledReferenceAnchorViewportNegativeControls(): Boolean =
        controlledReferenceViewportMode(2.0, 3.0, 98.0, 97.0, 100.0, 100.0) ==
            "FULL_TARGET" &&
            controlledReferenceViewportMode(2.0, -20.0, 98.0, 120.0, 100.0, 100.0) ==
                "OVERSIZE_CENTERED_SLICE" &&
            controlledReferenceViewportMode(-20.0, 2.0, 120.0, 98.0, 100.0, 100.0) ==
                "OVERSIZE_CENTERED_SLICE" &&
            controlledReferenceViewportMode(2.0, -120.0, 98.0, 20.0, 100.0, 100.0) == null &&
            controlledReferenceViewportMode(2.0, -0.1, 98.0, 97.0, 100.0, 100.0) == null &&
            controlledReferenceViewportMode(2.0, 3.0, 98.0, 100.1, 100.0, 100.0) == null &&
            controlledReferenceViewportMode(-0.1, 3.0, 98.0, 97.0, 100.0, 100.0) == null &&
            controlledReferenceViewportMode(2.0, 3.0, 100.1, 97.0, 100.0, 100.0) == null &&
            controlledReferenceViewportMode(2.0, 3.0, 2.0, 97.0, 100.0, 100.0) == null &&
            controlledReferenceViewportMode(2.0, 3.0, 98.0, 3.0, 100.0, 100.0) == null &&
            controlledReferenceViewportMode(2.0, 3.0, 98.0, 97.0, 0.0, 100.0) == null &&
            controlledReferenceViewportMode(2.0, 3.0, 98.0, 97.0, 100.0, 0.0) == null &&
            controlledReferenceViewportMode(
                2.0, Double.NaN, 98.0, 97.0, 100.0, 100.0
            ) == null

    /**
     * #498 source-bound capture proof for the actual bundled IntelliJ Markdown DOM.
     *
     * Source identity is the full reviewed logical range, not a line number and
     * not a single offset. The narrowest source span that contains that range
     * defines an ownership cohort. Multiple DOM wrappers are allowed only when
     * they expose the exact same minimal md-src-pos range; a unique deepest
     * connected member is the identity owner.
     *
     * Source identity and screenshot geometry are deliberately separate. If the
     * identity owner has no usable box (for example a zero-width syntax-marker
     * span), viewport control may use only the nearest connected non-empty
     * md-src-pos ancestor in that exact owner's DOM ancestry whose source span
     * still contains the owned source range. Arbitrary nearest-visible/text DOM
     * fallback is forbidden and malformed/stale ownership hierarchies fail closed.
     */
    private fun controlledReferenceSourceRangeViewportProbe(
        sourceStartOffset: Int,
        sourceEndOffsetExclusive: Int,
        scrollTargetIntoView: Boolean = false,
    ): String {
        require(sourceStartOffset >= 0)
        require(sourceEndOffsetExclusive > sourceStartOffset)
        val requestScroll = if (scrollTargetIntoView) "true" else "false"
        return """
            (() => {
              const targetStart = $sourceStartOffset;
              const targetEnd = $sourceEndOffsetExclusive;
              const requestScroll = $requestScroll;
              const rangeContains = (start, end, innerStart, innerEnd) =>
                Number.isSafeInteger(start) && Number.isSafeInteger(end) &&
                Number.isSafeInteger(innerStart) && Number.isSafeInteger(innerEnd) &&
                end > start && innerEnd > innerStart &&
                start <= innerStart && innerEnd <= end;
              const depthOf = element => {
                let depth = 0;
                for (let node = element; node && node.parentElement; node = node.parentElement) {
                  depth++;
                }
                return depth;
              };
              const parseSourceRange = element => {
                const raw = element.getAttribute && (element.getAttribute('md-src-pos') || '');
                const match = /^(\d+)\.\.(\d+)$/.exec(raw || '');
                if (!match) return null;
                const start = Number(match[1]);
                const end = Number(match[2]);
                if (!Number.isSafeInteger(start) || !Number.isSafeInteger(end) || end <= start) {
                  return null;
                }
                return {raw, start, end, span: end - start};
              };
              const usableBox = element => {
                const rect = element.getBoundingClientRect();
                const finite = [rect.left, rect.top, rect.right, rect.bottom]
                  .every(Number.isFinite);
                return {
                  rect,
                  usable: finite && rect.right > rect.left && rect.bottom > rect.top,
                };
              };
              const resolveRows = rows => {
                if (!rows.length) return {status: 'MISSING'};
                const minSpan = Math.min(...rows.map(row => row.span));
                const minimal = rows.filter(row => row.span === minSpan);
                const ranges = [...new Set(minimal.map(row => row.raw))];
                if (ranges.length !== 1) {
                  return {status: 'AMBIGUOUS_SOURCE_RANGE'};
                }
                if (minimal.some(row => !row.connected)) {
                  return {status: 'STALE_SOURCE_COHORT'};
                }
                const maxDepth = Math.max(...minimal.map(row => row.depth));
                const identityOwners = minimal.filter(row => row.depth === maxDepth);
                if (identityOwners.length !== 1) {
                  return {status: 'AMBIGUOUS_IDENTITY_OWNER'};
                }
                return {
                  status: 'OWNED',
                  range: ranges[0],
                  cohort: minimal,
                  identityOwner: identityOwners[0],
                };
              };
              const resolveVisualRepresentative = ownership => {
                const identity = ownership.identityOwner;
                const ownedStart = identity.start;
                const ownedEnd = identity.end;
                let node = identity.element;
                let hierarchyHops = 0;
                while (node) {
                  if (!node.isConnected) {
                    return {status: 'STALE_VISUAL_HIERARCHY'};
                  }
                  const parsed = parseSourceRange(node);
                  if (parsed) {
                    if (!rangeContains(parsed.start, parsed.end, ownedStart, ownedEnd)) {
                      return {status: 'BROKEN_SOURCE_HIERARCHY'};
                    }
                    const geometry = usableBox(node);
                    if (geometry.usable) {
                      return {
                        status: 'OWNED_VISUAL_REPRESENTATIVE',
                        element: node,
                        raw: parsed.raw,
                        start: parsed.start,
                        end: parsed.end,
                        depth: depthOf(node),
                        hierarchyHops,
                        rect: geometry.rect,
                      };
                    }
                  }
                  node = node.parentElement;
                  hierarchyHops++;
                }
                return {status: 'NO_VISIBLE_OWNERSHIP_REPRESENTATIVE'};
              };
              const synthetic = (raw, start, end, connected, depth) =>
                ({raw, start, end, span: end - start, connected, depth});
              const resolveSyntheticVisual = (nodes, identityKey, ownedStart, ownedEnd) => {
                const byKey = new Map(nodes.map(node => [node.key, node]));
                const visited = new Set();
                let current = byKey.get(identityKey) || null;
                while (current) {
                  if (visited.has(current.key)) return {status: 'CYCLIC_VISUAL_HIERARCHY'};
                  visited.add(current.key);
                  if (!current.connected) return {status: 'STALE_VISUAL_HIERARCHY'};
                  if (!rangeContains(
                    current.start, current.end, ownedStart, ownedEnd
                  )) {
                    return {status: 'BROKEN_SOURCE_HIERARCHY'};
                  }
                  if (current.usable) {
                    return {
                      status: 'OWNED_VISUAL_REPRESENTATIVE',
                      key: current.key,
                    };
                  }
                  current = current.parentKey ? (byKey.get(current.parentKey) || null) : null;
                }
                return {status: 'NO_VISIBLE_OWNERSHIP_REPRESENTATIVE'};
              };
              const positiveFallback = resolveSyntheticVisual([
                {
                  key: 'identity', parentKey: 'owner-parent',
                  start: 42, end: 50, connected: true, usable: false,
                },
                {
                  key: 'owner-parent', parentKey: null,
                  start: 40, end: 80, connected: true, usable: true,
                },
                {
                  key: 'unrelated-visible', parentKey: null,
                  start: 42, end: 50, connected: true, usable: true,
                },
              ], 'identity', 42, 50);
              const noArbitraryFallback = resolveSyntheticVisual([
                {
                  key: 'identity', parentKey: 'owner-parent',
                  start: 42, end: 50, connected: true, usable: false,
                },
                {
                  key: 'owner-parent', parentKey: null,
                  start: 40, end: 80, connected: true, usable: false,
                },
                {
                  key: 'unrelated-visible', parentKey: null,
                  start: 42, end: 50, connected: true, usable: true,
                },
              ], 'identity', 42, 50);
              const brokenHierarchy = resolveSyntheticVisual([
                {
                  key: 'identity', parentKey: 'bad-parent',
                  start: 42, end: 50, connected: true, usable: false,
                },
                {
                  key: 'bad-parent', parentKey: null,
                  start: 60, end: 80, connected: true, usable: true,
                },
              ], 'identity', 42, 50);
              const staleHierarchy = resolveSyntheticVisual([
                {
                  key: 'identity', parentKey: 'stale-parent',
                  start: 42, end: 50, connected: true, usable: false,
                },
                {
                  key: 'stale-parent', parentKey: null,
                  start: 40, end: 80, connected: false, usable: true,
                },
              ], 'identity', 42, 50);
              const negativeControls =
                rangeContains(10, 20, 10, 20) &&
                rangeContains(0, 30, 10, 20) &&
                !rangeContains(11, 20, 10, 20) &&
                !rangeContains(10, 19, 10, 20) &&
                resolveRows([
                  synthetic('0..10', 0, 10, true, 2),
                  synthetic('0..10', 0, 10, true, 3),
                ]).status === 'OWNED' &&
                resolveRows([
                  synthetic('0..10', 0, 10, true, 2),
                  synthetic('1..11', 1, 11, true, 3),
                ]).status === 'AMBIGUOUS_SOURCE_RANGE' &&
                resolveRows([
                  synthetic('0..10', 0, 10, false, 2),
                ]).status === 'STALE_SOURCE_COHORT' &&
                resolveRows([
                  synthetic('0..10', 0, 10, true, 3),
                  synthetic('0..10', 0, 10, true, 3),
                ]).status === 'AMBIGUOUS_IDENTITY_OWNER' &&
                resolveRows([]).status === 'MISSING' &&
                positiveFallback.status === 'OWNED_VISUAL_REPRESENTATIVE' &&
                positiveFallback.key === 'owner-parent' &&
                noArbitraryFallback.status === 'NO_VISIBLE_OWNERSHIP_REPRESENTATIVE' &&
                brokenHierarchy.status === 'BROKEN_SOURCE_HIERARCHY' &&
                staleHierarchy.status === 'STALE_VISUAL_HIERARCHY';
              if (!negativeControls) {
                return 'FAIL: #498 source-range ownership/visual-representative controls';
              }
              if (!document.documentElement || !document.body) {
                return 'FAIL: no live bundled Preview document';
              }
              const rows = Array.from(document.querySelectorAll('[md-src-pos]'))
                .map(element => {
                  const parsed = parseSourceRange(element);
                  if (!parsed) return null;
                  if (!rangeContains(
                    parsed.start, parsed.end, targetStart, targetEnd
                  )) return null;
                  return {
                    element,
                    raw: parsed.raw,
                    start: parsed.start,
                    end: parsed.end,
                    span: parsed.span,
                    connected: element.isConnected,
                    depth: depthOf(element),
                  };
                })
                .filter(Boolean);
              const resolved = resolveRows(rows);
              if (resolved.status !== 'OWNED') {
                return [
                  'schema=markflow-498-source-range-viewport/v2',
                  'source_start_offset=' + targetStart,
                  'source_end_offset_exclusive=' + targetEnd,
                  'ownership_status=' + resolved.status,
                  'candidate_count=' + rows.length,
                  'negative_controls=true',
                  'target_visible=false',
                ].join('\n');
              }
              const visual = resolveVisualRepresentative(resolved);
              if (visual.status !== 'OWNED_VISUAL_REPRESENTATIVE') {
                return [
                  'schema=markflow-498-source-range-viewport/v2',
                  'source_start_offset=' + targetStart,
                  'source_end_offset_exclusive=' + targetEnd,
                  'ownership_status=OWNED',
                  'cohort_source_range=' + resolved.range,
                  'cohort_size=' + resolved.cohort.length,
                  'identity_owner_tag=' +
                    (resolved.identityOwner.element.tagName || 'UNKNOWN').toLowerCase(),
                  'identity_owner_depth=' + resolved.identityOwner.depth,
                  'visual_representative_status=' + visual.status,
                  'negative_controls=true',
                  'target_visible=false',
                ].join('\n');
              }
              const target = visual;
              if (requestScroll) {
                target.element.scrollIntoView({
                  behavior: 'auto', block: 'center', inline: 'center'
                });
              }
              const rect = target.element.getBoundingClientRect();
              const finite = [rect.left, rect.top, rect.right, rect.bottom,
                window.innerWidth, window.innerHeight].every(Number.isFinite);
              const nonEmpty = finite && rect.right > rect.left && rect.bottom > rect.top;
              const fullyVisible = nonEmpty &&
                rect.left >= 0 && rect.top >= 0 &&
                rect.right <= window.innerWidth && rect.bottom <= window.innerHeight;
              const oversizeX = nonEmpty && (rect.right - rect.left) > window.innerWidth;
              const oversizeY = nonEmpty && (rect.bottom - rect.top) > window.innerHeight;
              const centerX = window.innerWidth / 2;
              const centerY = window.innerHeight / 2;
              const xVisible = oversizeX
                ? rect.left <= centerX && rect.right >= centerX
                : rect.left >= 0 && rect.right <= window.innerWidth;
              const yVisible = oversizeY
                ? rect.top <= centerY && rect.bottom >= centerY
                : rect.top >= 0 && rect.bottom <= window.innerHeight;
              const centeredOversize = nonEmpty && (oversizeX || oversizeY) &&
                xVisible && yVisible;
              const visibilityMode = fullyVisible
                ? 'FULL_TARGET'
                : (centeredOversize ? 'OVERSIZE_CENTERED_SLICE' : 'NONE');
              const identity = resolved.identityOwner;
              const visualMode = target.element === identity.element
                ? 'IDENTITY_OWNER'
                : 'ENCLOSING_MD_SRC_POS_ANCESTOR';
              return [
                'schema=markflow-498-source-range-viewport/v2',
                'source_start_offset=' + targetStart,
                'source_end_offset_exclusive=' + targetEnd,
                'ownership_status=OWNED',
                'cohort_source_range=' + resolved.range,
                'cohort_size=' + resolved.cohort.length,
                'identity_owner_tag=' +
                  (identity.element.tagName || 'UNKNOWN').toLowerCase(),
                'identity_owner_depth=' + identity.depth,
                'identity_owner_connected=' + identity.element.isConnected,
                'visual_representative_status=OWNED_VISUAL_REPRESENTATIVE',
                'visual_representative_mode=' + visualMode,
                'visual_representative_source_range=' + target.raw,
                'visual_representative_hierarchy_hops=' + target.hierarchyHops,
                'representative_tag=' +
                  (target.element.tagName || 'UNKNOWN').toLowerCase(),
                'representative_depth=' + target.depth,
                'target_connected=' + target.element.isConnected,
                'target_scroll_requested=' + requestScroll,
                'target_visibility_mode=' + visibilityMode,
                'target_left=' + rect.left.toFixed(3),
                'target_top=' + rect.top.toFixed(3),
                'target_right=' + rect.right.toFixed(3),
                'target_bottom=' + rect.bottom.toFixed(3),
                'viewport_width=' + window.innerWidth,
                'viewport_height=' + window.innerHeight,
                'window_scroll_y=' + window.scrollY,
                'negative_controls=true',
                'target_visible=' + (visibilityMode !== 'NONE'),
              ].join('\n');
            })()
        """.trimIndent()
    }

    /**
     * #353 reviewed-capture proof for the *actual bundled IntelliJ Markdown DOM*.
     *
     * JetBrains' Markdown HtmlGenerator emits md-src-pos="start..end". Resolve
     * the narrowest unique parser-source-backed node containing the exact target
     * offset; never accept an arbitrary visible element or nearest text match.
     *
     * A single explicit scroll request centers that real source-bound target;
     * subsequent calls are read-only so the boundary proof reflects exactly
     * what Robot captures. Targets that fit must be wholly visible. A genuinely
     * oversized target may retain only a centered slice and is explicitly marked
     * OVERSIZE_CENTERED_SLICE so it cannot be confused with full visual review.
     */
    private fun controlledReferenceSourceAnchorViewportProbe(
        sourceOffset: Int, scrollTargetIntoView: Boolean = false,
    ): String {
        require(sourceOffset >= 0)
        val requestScroll = if (scrollTargetIntoView) "true" else "false"
        return """
            (() => {
              const sourceOffset = $sourceOffset;
              const requestScroll = $requestScroll;
              const sourceContains = (start, end, offset) =>
                Number.isSafeInteger(start) && Number.isSafeInteger(end) &&
                Number.isSafeInteger(offset) && end > start &&
                start <= offset && offset < end;
              const viewportMode = (rect, width, height) => {
                const finite = [rect.left, rect.top, rect.right, rect.bottom, width, height]
                  .every(Number.isFinite);
                if (!finite || width <= 0 || height <= 0 ||
                    rect.right <= rect.left || rect.bottom <= rect.top) return 'NONE';
                if (rect.left >= 0 && rect.top >= 0 &&
                    rect.right <= width && rect.bottom <= height) return 'FULL_TARGET';
                const targetWidth = rect.right - rect.left;
                const targetHeight = rect.bottom - rect.top;
                const oversizeX = targetWidth > width;
                const oversizeY = targetHeight > height;
                if (!oversizeX && !oversizeY) return 'NONE';
                const centerX = width / 2;
                const centerY = height / 2;
                const xVisible = oversizeX
                  ? rect.left <= centerX && rect.right >= centerX
                  : rect.left >= 0 && rect.right <= width;
                const yVisible = oversizeY
                  ? rect.top <= centerY && rect.bottom >= centerY
                  : rect.top >= 0 && rect.bottom <= height;
                return xVisible && yVisible ? 'OVERSIZE_CENTERED_SLICE' : 'NONE';
              };
              const rect = (left, top, right, bottom) =>
                ({left, top, right, bottom});
              const negativeControls =
                viewportMode(rect(2, 3, 98, 97), 100, 100) === 'FULL_TARGET' &&
                viewportMode(rect(2, -20, 98, 120), 100, 100) ===
                  'OVERSIZE_CENTERED_SLICE' &&
                viewportMode(rect(-20, 2, 120, 98), 100, 100) ===
                  'OVERSIZE_CENTERED_SLICE' &&
                viewportMode(rect(2, -120, 98, 20), 100, 100) === 'NONE' &&
                viewportMode(rect(2, -0.1, 98, 97), 100, 100) === 'NONE' &&
                viewportMode(rect(2, 3, 98, 100.1), 100, 100) === 'NONE' &&
                viewportMode(rect(-0.1, 3, 98, 97), 100, 100) === 'NONE' &&
                viewportMode(rect(2, 3, 100.1, 97), 100, 100) === 'NONE' &&
                viewportMode(rect(2, 3, 2, 97), 100, 100) === 'NONE' &&
                viewportMode(rect(2, 3, 98, 3), 100, 100) === 'NONE' &&
                viewportMode(rect(2, 3, 98, 97), 0, 100) === 'NONE' &&
                viewportMode(rect(2, 3, 98, 97), 100, 0) === 'NONE' &&
                viewportMode(rect(2, NaN, 98, 97), 100, 100) === 'NONE' &&
                sourceContains(10, 20, 10) && sourceContains(10, 20, 19) &&
                !sourceContains(10, 20, 20) &&
                !sourceContains(10, 20, 9) &&
                !sourceContains(20, 20, 20);
              if (!negativeControls) {
                return 'FAIL: source/viewport visibility negative controls';
              }
              if (!document.documentElement || !document.body) {
                return 'FAIL: no live bundled Preview document';
              }
              const rows = Array.from(document.querySelectorAll('[md-src-pos]'))
                .map(element => {
                  const raw = element.getAttribute('md-src-pos') || '';
                  const match = /^(\d+)\.\.(\d+)$/.exec(raw);
                  if (!match) return null;
                  const start = Number(match[1]);
                  const end = Number(match[2]);
                  if (!sourceContains(start, end, sourceOffset)) return null;
                  return { element, raw, start, end, span: end - start };
                })
                .filter(Boolean)
                .sort((a, b) => a.span - b.span || a.start - b.start);
              if (!rows.length) {
                return 'FAIL: no md-src-pos element contains source offset=' + sourceOffset;
              }
              const target = rows[0];
              if ((rows.length > 1 && rows[1].span === target.span) ||
                  !target.element.isConnected ||
                  !sourceContains(target.start, target.end, sourceOffset)) {
                return 'FAIL: ambiguous, stale or mismatched exact source target=' + sourceOffset;
              }
              if (requestScroll) {
                target.element.scrollIntoView({
                  behavior: 'auto', block: 'center', inline: 'center'
                });
              }
              const targetRect = target.element.getBoundingClientRect();
              const visibilityMode = target.element.isConnected
                ? viewportMode(targetRect, window.innerWidth, window.innerHeight)
                : 'NONE';
              const visible = visibilityMode !== 'NONE';
              return [
                'schema=markflow-controlled-reference-source-anchor-viewport/v1',
                'source_offset=' + sourceOffset,
                'source_range=' + target.raw,
                'target_tag=' + (target.element.tagName || 'UNKNOWN').toLowerCase(),
                'target_connected=' + target.element.isConnected,
                'target_scroll_requested=' + requestScroll,
                'target_visibility_mode=' + visibilityMode,
                'target_left=' + targetRect.left.toFixed(3),
                'target_top=' + targetRect.top.toFixed(3),
                'target_right=' + targetRect.right.toFixed(3),
                'target_bottom=' + targetRect.bottom.toFixed(3),
                'viewport_width=' + window.innerWidth,
                'viewport_height=' + window.innerHeight,
                'window_scroll_y=' + window.scrollY,
                'negative_controls=true',
                'target_visible=' + visible
              ].join('\n');
            })()
        """.trimIndent()
    }

    /**
     * #497 runtime-only DOM inventory for the pinned stable IDEA 2026.3 bundled Preview.
     *
     * This records ownership; it deliberately does not select an owner or define
     * acceptance semantics. Rows are limited to source ranges intersecting the
     * reviewed physical line or containing the platform visual-line-end target.
     */
    private fun referenceSourceOwnershipDomProbe(
        lineStartOffset: Int,
        lineEndOffset: Int,
        platformLineEndOffset: Int,
    ): String {
        require(lineStartOffset >= 0)
        require(lineEndOffset >= lineStartOffset)
        require(platformLineEndOffset >= 0)
        return """
            (() => {
              const lineStart = $lineStartOffset;
              const lineEnd = $lineEndOffset;
              const platformTarget = $platformLineEndOffset;
              const parseRange = element => {
                const raw = element?.getAttribute?.('md-src-pos') || '';
                const match = /^(\d+)\.\.(\d+)$/.exec(raw);
                if (!match) return null;
                const start = Number(match[1]);
                const end = Number(match[2]);
                if (!Number.isSafeInteger(start) || !Number.isSafeInteger(end)) return null;
                return { raw, start, end };
              };
              const intersectsReviewedLine = range =>
                range && range.end >= lineStart && range.start <= lineEnd;
              const containsInclusive = (range, offset) =>
                range && range.start <= offset && offset <= range.end;
              const depthOf = element => {
                let depth = 0;
                for (let parent = element.parentElement; parent; parent = parent.parentElement) {
                  if (parseRange(parent)) depth += 1;
                }
                return depth;
              };
              const rows = Array.from(document.querySelectorAll('[md-src-pos]'))
                .map(element => {
                  const range = parseRange(element);
                  if (!range) return null;
                  if (!intersectsReviewedLine(range) &&
                      !containsInclusive(range, platformTarget)) return null;
                  const parent = element.parentElement?.closest?.('[md-src-pos]') || null;
                  const parentRange = parseRange(parent);
                  const rect = element.getBoundingClientRect();
                  const visible = element.isConnected &&
                    rect.right > 0 && rect.bottom > 0 &&
                    rect.left < window.innerWidth && rect.top < window.innerHeight;
                  return {
                    element,
                    range,
                    parentRange,
                    rect,
                    visible,
                    depth: depthOf(element),
                    tag: (element.tagName || 'UNKNOWN').toLowerCase(),
                    display: getComputedStyle(element).display || 'unknown'
                  };
                })
                .filter(Boolean)
                .sort((a, b) =>
                  a.range.start - b.range.start ||
                  a.range.end - b.range.end ||
                  a.depth - b.depth ||
                  a.tag.localeCompare(b.tag)
                );
              const current = window.scrollController?.currentScrollElement || null;
              const currentRange = parseRange(current);
              const result = [
                'schema=markflow-preview-source-ownership/v1',
                'platform_release=2026.3',
                'platform_build=263.7307.200',
                'intellij_source_commit=c91871ae2864649d952825cff72569e3db0e7ac6',
                'document_ready_state=' + document.readyState,
                'line_start_offset=' + lineStart,
                'line_end_offset=' + lineEnd,
                'platform_visual_line_end_offset=' + platformTarget,
                'window_scroll_y=' + window.scrollY,
                'viewport_width=' + window.innerWidth,
                'viewport_height=' + window.innerHeight,
                'current_scroll_tag=' +
                  (current ? (current.tagName || 'UNKNOWN').toLowerCase() : 'NONE'),
                'current_scroll_range=' + (currentRange ? currentRange.raw : 'NONE'),
                'relevant_row_count=' + rows.length
              ];
              rows.forEach((row, index) => {
                const parentRange = row.parentRange ? row.parentRange.raw : 'NONE';
                result.push(
                  'row_' + String(index).padStart(2, '0') + '=' +
                  'tag:' + row.tag +
                  ';range:' + row.range.raw +
                  ';parent:' + parentRange +
                  ';depth:' + row.depth +
                  ';display:' + row.display +
                  ';connected:' + row.element.isConnected +
                  ';visible:' + row.visible +
                  ';contains_line_start:' + containsInclusive(row.range, lineStart) +
                  ';contains_line_end:' + containsInclusive(row.range, lineEnd) +
                  ';contains_platform_target:' +
                    containsInclusive(row.range, platformTarget) +
                  ';rect:' +
                    [row.rect.left, row.rect.top, row.rect.right, row.rect.bottom]
                      .map(value => Number(value).toFixed(3)).join(',')
                );
              });
              return result.join('\n');
            })()
        """.trimIndent()
    }

    /** Source-backed visual oracle: real Mermaid SVG, not generated fallback HTML. */
    private fun mermaidReferenceSvgProbe(sourceLabel: String): String {
        require(sourceLabel == "Rendered correctly?" ||
            sourceLabel == "MarkFlow Example Schedule")
        val label = sourceLabel // fixed in-repository fixture labels; no arbitrary JS input
        return """
            (() => {
              const expected = '${label}';
              const candidates = Array.from(document.querySelectorAll('svg')).filter(svg => {
                const text = (svg.textContent || '').replace(/\s+/g, ' ').trim();
                const rect = svg.getBoundingClientRect();
                return text.includes(expected) && rect.width > 40 && rect.height > 40;
              });
              if (candidates.length !== 1) {
                return 'FAIL: source-identifiable Mermaid SVG count=' + candidates.length +
                    ';expected=' + expected + ';allSvg=' + document.querySelectorAll('svg').length;
              }
              const svg = candidates[0];
              const bounds = svg.getBoundingClientRect();
              const viewport = { width: window.innerWidth, height: window.innerHeight };
              if (!Number.isFinite(bounds.width) || !Number.isFinite(bounds.height)) {
                return 'FAIL: Mermaid SVG bounds nonfinite';
              }
              const fmt = n => Number(n).toFixed(3);
              return [
                'schema=markflow-reference-mermaid-svg-dom-geometry/v1',
                'source_label=' + expected,
                'svg_css_width=' + fmt(bounds.width),
                'svg_css_height=' + fmt(bounds.height),
                'svg_css_left=' + fmt(bounds.left),
                'svg_css_top=' + fmt(bounds.top),
                'preview_window_inner_width_css=' + viewport.width,
                'preview_window_inner_height_css=' + viewport.height,
                'browser_device_pixel_ratio=' + fmt(window.devicePixelRatio),
                'svg_viewbox=' + (svg.getAttribute('viewBox') || 'UNAVAILABLE')
              ].join('\n');
            })()
        """.trimIndent()
    }


    /**
     * Stage E16: actual screenshot-ink left edge for each source-identified
     * heading, not Editor Insets or an inferred drawString paint origin.
     *
     * The screenshot origins are the individual content-area captures, so
     * positions are reported within their respective crop coordinate spaces.
     * A small 400px left strip and the *real* fold/DOM text vertical boxes
     * limit unrelated UI pixels. Pinned Islands Light only; a threshold of
     * 205 is a raster feature detector, NEVER a visual parity tolerance.
     *
     * Fail closed on a missing source row or an unidentifiable ink box. No
     * pixel match or geometry threshold is accepted as release parity here.
     */
    private fun firstHeadingInkPixelX(
        image: BufferedImage,
        top: Int,
        bottomExclusive: Int,
    ): Int? {
        require(top >= 0 && bottomExclusive > top && bottomExclusive <= image.height) {
            "Heading raster vertical bounds outside actual screenshot"
        }
        val xLimit = minOf(image.width, 400)
        require(xLimit > 0) { "Empty heading raster scan" }
        for (x in 0 until xLimit) {
            for (y in top until bottomExclusive) {
                val color = image.getRGB(x, y)
                val red = (color ushr 16) and 255
                val green = (color ushr 8) and 255
                val blue = color and 255
                if (red < 205 && green < 205 && blue < 205) return x
            }
        }
        return null
    }

    private fun headingInkRasterNegativeControls(): Boolean {
        val image = BufferedImage(80, 24, BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            graphics.color = java.awt.Color.WHITE
            graphics.fillRect(0, 0, image.width, image.height)
            graphics.color = java.awt.Color(235, 235, 235)
            graphics.fillRect(1, 2, 2, 6)
            graphics.color = java.awt.Color(115, 118, 124)
            graphics.fillRect(7, 2, 3, 6)
            graphics.color = java.awt.Color.BLACK
            graphics.fillRect(15, 14, 4, 4)
        } finally {
            graphics.dispose()
        }
        return firstHeadingInkPixelX(image, 0, 10) == 7 &&
            firstHeadingInkPixelX(image, 13, 20) == 15 &&
            firstHeadingInkPixelX(image, 19, 23) == null &&
            runCatching { firstHeadingInkPixelX(image, -1, 10) }.isFailure &&
            runCatching { firstHeadingInkPixelX(image, 10, 25) }.isFailure
    }

    /**
     * Actual screenshot vertical ink pixels. Restrict the scan to columns
     * eight pixels right of the previously detected heading leftmost ink so
     * thin gutter/caret artifacts cannot masquerade as the heading glyph.
     * RGB<205 is a pinned light-theme feature detector, NOT a parity tolerance.
     */
    private fun headingPaintedInkY(
        image: BufferedImage, leftInkX: Int, top: Int, bottomExclusive: Int
    ): IntRange? {
        require(top >= 0 && bottomExclusive > top && bottomExclusive <= image.height)
        val fromX = leftInkX + 8
        val toX = minOf(image.width, leftInkX + 300)
        require(leftInkX >= 0 && fromX < toX)
        var first = -1
        var last = -1
        for (y in top until bottomExclusive) {
            for (x in fromX until toX) {
                val color = image.getRGB(x, y)
                if (((color ushr 16) and 255) < 205 &&
                    ((color ushr 8) and 255) < 205 &&
                    (color and 255) < 205) {
                    if (first < 0) first = y
                    last = y
                    break
                }
            }
        }
        return if (first < 0) null else first..last
    }

    private fun headingInkVerticalNegativeControls(): Boolean {
        val image = BufferedImage(80, 30, BufferedImage.TYPE_INT_RGB)
        val g = image.createGraphics()
        try {
            g.color = java.awt.Color.WHITE
            g.fillRect(0, 0, 80, 30)
            g.color = java.awt.Color.BLACK
            g.fillRect(1, 2, 2, 24) // gutter-only ink
            g.fillRect(15, 8, 10, 4) // actual heading text
        } finally {
            g.dispose()
        }
        return headingPaintedInkY(image, 1, 0, 25) == (8..11) &&
            headingPaintedInkY(image, 1, 14, 26) == null &&
            runCatching { headingPaintedInkY(image, 1, -1, 20) }.isFailure &&
            runCatching { headingPaintedInkY(image, 1, 2, 31) }.isFailure &&
            runCatching { headingPaintedInkY(image, 78, 0, 20) }.isFailure
    }

    /**
     * Product-default H1 has two legitimate native topologies. A platform-owned
     * expanded fold overlapping H1 may prevent installing its CustomFold, in
     * which case the owned inline/ordinary-fold fallback is required. Without
     * that conflict all six headings must be real CustomFolds. The observed
     * ledger, rather than a pinned count from a previous IDE run, is authority.
     */
    private fun assertProductDefaultHeadingTopology(ledger: String) {
        check(ledger.startsWith("schema=markflow-native-heading-customfold-geometry/v2\n")) {
            "Product Heading geometry schema is not the reviewed native ledger"
        }
        fun summary(key: String): String = ledger.lineSequence()
            .single { it.startsWith("$key=") }.substringAfter('=')
        val headingRows = ledger.lineSequence().filter { it.startsWith("level=") }.toList()
        check(headingRows.size == 6) { "Product Heading must report exactly six ATX rows" }
        fun heading(level: Int): Map<String, String> =
            headingRows.single { it.startsWith("level=$level\t") }
                .split('\t').associate { token ->
                    val pair = token.split('=', limit = 2)
                    check(pair.size == 2) { "Malformed product heading geometry token" }
                    pair[0] to pair[1]
                }
        val h1 = heading(1)
        check((2..6).all { level ->
            val row = heading(level)
            row["fold_status"] == "INSTALLED" &&
                row["inline_fallback_status"] == "ABSENT" &&
                row["inline_fallback_source_fold"] == "ABSENT"
        }) { "Product Heading H2-H6 must remain real CustomFolds" }
        val h1Start = h1.getValue("source_start_offset").toInt()
        val h1End = h1.getValue("source_end_offset").toInt()
        check(h1Start >= 0 && h1End > h1Start)
        val expandedOverlap = h1.getValue("foreign_fold_overlaps").split(',')
            .any { record ->
                val match = Regex("""^[^:,]+:(\d+)-(\d+):expanded=true$""").matchEntire(record)
                match != null &&
                    match.groupValues[1].toInt() < h1End &&
                    match.groupValues[2].toInt() > h1Start
            }
        val customCount = summary("measured_atx_heading_count").toInt()
        val inlineCount = summary("co_start_inline_fallback_count").toInt()
        val missing = summary("missing_heading_levels")
        val allCustomFolds =
            h1["fold_status"] == "INSTALLED" &&
                h1["inline_fallback_status"] == "ABSENT" &&
                h1["inline_fallback_source_fold"] == "ABSENT" &&
                !expandedOverlap &&
                customCount == 6 && inlineCount == 0 && missing.isEmpty()
        val ownedH1Fallback =
            h1["fold_status"] == "MISSING" && expandedOverlap &&
                h1["inline_fallback_status"] == "INSTALLED" &&
                h1["inline_fallback_source_fold"] == "COLLAPSED_OWN_SOURCE" &&
                customCount == 5 && inlineCount == 1 && missing == "1"
        check(allCustomFolds || ownedH1Fallback) {
            "Product H1 topology unsupported: CustomFolds=$customCount, " +
                "inlineFallbacks=$inlineCount, missing=$missing, " +
                "H1Fold=" + h1["fold_status"] + ", expandedH1Overlap=$expandedOverlap"
        }
    }

    private data class NativeHeadingPaintAllocation(
        val documentTop: Int,
        val height: Int,
        val inlineFallback: Boolean,
    )

    /**
     * Production can install a real H1 CustomFold when no platform-owned
     * 0..EOF fold conflicts with offset zero. Only fall back to the explicit
     * owned H1 inline + ordinary-fold topology when the H1 CustomFold is
     * actually missing. H2-H6 must remain real CustomFolds.
     */
    private fun nativeHeadingPaintAllocation(
        row: Map<String, String>,
        level: Int,
    ): NativeHeadingPaintAllocation {
        require(level in 1..6)
        if (row.getValue("fold_status") == "INSTALLED") {
            val top = row.getValue("fold_origin_y_document_px").toInt()
            val height = row.getValue("fold_height_px").toInt()
            check(top >= 0 && height > 0) {
                "Installed H$level CustomFold has invalid paint allocation"
            }
            return NativeHeadingPaintAllocation(top, height, inlineFallback = false)
        }
        check(
            level == 1 &&
                row.getValue("fold_status") == "MISSING" &&
                row.getValue("inline_fallback_status") == "INSTALLED" &&
                row.getValue("inline_fallback_source_fold") == "COLLAPSED_OWN_SOURCE"
        ) {
            "Production H$level has neither an installed CustomFold nor the owned H1 fallback"
        }
        val top = row.getValue("inline_fallback_bounds_y_px").toInt()
        val height = row.getValue("inline_fallback_height_px").toInt()
        check(top >= 0 && height > 0) { "Production H1 fallback has invalid paint allocation" }
        return NativeHeadingPaintAllocation(top, height, inlineFallback = true)
    }

    private fun nativeHeadingPaintAllocationNegativeControls(): Boolean {
        val customFold = nativeHeadingPaintAllocation(
            mapOf(
                "fold_status" to "INSTALLED",
                "fold_origin_y_document_px" to "12",
                "fold_height_px" to "31",
            ),
            level = 1,
        )
        val inlineFallback = nativeHeadingPaintAllocation(
            mapOf(
                "fold_status" to "MISSING",
                "inline_fallback_status" to "INSTALLED",
                "inline_fallback_source_fold" to "COLLAPSED_OWN_SOURCE",
                "inline_fallback_bounds_y_px" to "7",
                "inline_fallback_height_px" to "22",
            ),
            level = 1,
        )
        val missingH2Rejected = runCatching {
            nativeHeadingPaintAllocation(mapOf("fold_status" to "MISSING"), level = 2)
        }.isFailure
        return customFold == NativeHeadingPaintAllocation(12, 31, inlineFallback = false) &&
            inlineFallback == NativeHeadingPaintAllocation(7, 22, inlineFallback = true) &&
            missingH2Rejected
    }

    private fun generalDocumentPreviewScrollProbe(sourceLine: Int): String {
        val tagAndMarker = when (sourceLine) {
            0 -> "h1" to "Reliable Release Checklist"
            30 -> "pre" to "./gradlew buildPlugin"
            60 -> "h2" to "4. Publish and monitor"
            else -> error("Unsupported full-document review anchor: $sourceLine")
        }
        val tag = tagAndMarker.first
        val marker = tagAndMarker.second
        return """
            (() => {
              const matched = Array.from(document.querySelectorAll('$tag'))
                .filter(el => (el.textContent || '').includes('$marker'));
              if (matched.length !== 1) return 'FAIL: expected one $tag containing $marker, found ' + matched.length;
              const target = matched[0];
              target.scrollIntoView({block: 'start', inline: 'nearest', behavior: 'instant'});
              const box = target.getBoundingClientRect();
              const visible = box.height > 0 && box.bottom > 0 &&
                box.top < window.innerHeight;
              const origin = document.scrollingElement;
              return [
                'schema=markflow-real-jcef-review-scroll/v1',
                'source_line_zero_based=$sourceLine',
                'tag=' + target.tagName,
                'target_visible=' + visible,
                'target_top_css_px=' + box.top.toFixed(2),
                'viewport_height_css_px=' + window.innerHeight,
                'document_scroll_top=' + (origin ? origin.scrollTop : -1),
              ].join('\\n');
            })()
        """.trimIndent()
    }

    private val headingReferenceDomProbe = """
        (() => {
          const rows = Array.from(document.querySelectorAll('h1,h2,h3,h4,h5,h6'))
            .filter(h => /^Heading level [1-6]$/.test(h.textContent.trim()));
          if (rows.length !== 6) return 'FAIL: DOM heading count=' + rows.length;
          const firstY = rows[0].getBoundingClientRect().top;
          const lines = [
            'schema=markflow-reference-heading-dom-geometry/v1',
            'geometry_scope=PLATFORM_PREVIEW_JCEF_DOM',
            'heading_count=6',
            'device_pixel_ratio=' + window.devicePixelRatio,
          ];
          for (let index = 0; index < 6; index++) {
            const el = rows[index];
            const level = index + 1;
            if (el.tagName.toLowerCase() !== 'h' + level ||
                el.textContent.trim() !== 'Heading level ' + level)
              return 'FAIL: DOM/source heading mismatch at ' + level;
            const rect = el.getBoundingClientRect();
            const range = document.createRange();
            range.selectNodeContents(el);
            const textRect = range.getBoundingClientRect();
            const css = getComputedStyle(el);
            // Read the real JCEF inline baseline with a zero-sized marker.
            // It is removed immediately; any layout shift fails closed.
            const marker = document.createElement('span');
            marker.style.cssText =
              'display:inline-block;width:0;height:0;padding:0;margin:0;border:0;line-height:0;vertical-align:baseline';
            el.appendChild(marker);
            const baseline = marker.getBoundingClientRect().top;
            marker.remove();
            const restored = el.getBoundingClientRect();
            if (!Number.isFinite(baseline) ||
                Math.abs(restored.top - rect.top) > 0.05 ||
                Math.abs(restored.height - rect.height) > 0.05)
              return 'FAIL: JCEF baseline marker disturbed heading layout ' + level;
            if (!(rect.height > 0) || !(rect.width > 0) ||
                !(textRect.width > 0) || !(textRect.height > 0))
              return 'FAIL: DOM collapsed heading or text range ' + level;
            lines.push('level=' + level +
              '\tsource_line_zero_based=' + (index * 4) +
              '\treference_y_relative_css_px=' + (rect.top - firstY).toFixed(3) +
              '\treference_height_css_px=' + rect.height.toFixed(3) +
              '\tcomputed_margin_top_css_px=' + parseFloat(css.marginTop).toFixed(3) +
              '\tcomputed_margin_bottom_css_px=' + parseFloat(css.marginBottom).toFixed(3) +
              '\tcomputed_font_family=' + css.fontFamily.replace(/[\t\r\n]/g, ' ') +
              '\tcomputed_font_size_css_px=' + css.fontSize +
              '\tcomputed_font_weight=' + css.fontWeight +
              '\tcomputed_line_height_css_px=' + css.lineHeight +
              '\tcomputed_color=' + css.color +
              '\tcomputed_letter_spacing=' + css.letterSpacing +
              '\theading_box_left_css_px=' + rect.left.toFixed(3) +
              '\theading_text_range_left_css_px=' + textRect.left.toFixed(3) +
              '\theading_text_range_top_css_px=' + textRect.top.toFixed(3) +
              '\theading_text_range_height_css_px=' + textRect.height.toFixed(3) +
              '\treference_baseline_marker_css_px=' + baseline.toFixed(3));
          }
          return lines.join('\n');
        })()
    """.trimIndent()

    /**
     * E6: inspect real source-identical <p> text Range rectangles. The range
     * top is a browser inline-layout observation, NOT guaranteed font ink top.
     */
    private val followingParagraphDomProbe = """
        (() => {
          const paragraphs = Array.from(document.querySelectorAll('p'))
            .filter(p => /^Paragraph after H[1-6]\.$/.test(p.textContent.trim()));
          if (paragraphs.length !== 6)
            return 'FAIL: paragraph count ' + paragraphs.length;
          const lines = [
            'schema=markflow-reference-paragraph-text-range/v1',
            'geometry_scope=PLATFORM_PREVIEW_JCEF_TEXT_RANGE',
            'paragraph_count=6',
            'device_pixel_ratio=' + window.devicePixelRatio,
          ];
          let originY = null;
          let previousY = null;
          for (let i = 0; i < 6; i++) {
            const p = paragraphs[i];
            if (p.textContent.trim() !== 'Paragraph after H' + (i + 1) + '.')
              return 'FAIL: paragraph text/source mismatch ' + (i + 1);
            const range = document.createRange();
            range.selectNodeContents(p);
            const rect = range.getBoundingClientRect();
            const box = p.getBoundingClientRect();
            const css = getComputedStyle(p);
            if (!(rect.height > 0 && rect.width > 0 &&
                  box.height > 0 && box.width > 0))
              return 'FAIL: collapsed paragraph range ' + (i + 1);
            if (originY === null) originY = rect.top;
            if (previousY !== null && !(rect.top > previousY))
              return 'FAIL: unordered paragraph text ranges';
            previousY = rect.top;
            lines.push('paragraph_index=' + (i + 1) +
              '\tsource_line_zero_based=' + (4 * i + 2) +
              '\tpreview_text_range_top_relative_css_px=' + (rect.top - originY).toFixed(3) +
              '\tpreview_text_range_height_css_px=' + rect.height.toFixed(3) +
              '\tpreview_p_box_top_relative_css_px=' + (box.top - originY).toFixed(3) +
              '\tpreview_text_range_left_css_px=' + rect.left.toFixed(3) +
              '\tcomputed_font_family=' + css.fontFamily.replace(/[\t\r\n]/g, ' ') +
              '\tcomputed_font_size_css_px=' + css.fontSize +
              '\tcomputed_font_weight=' + css.fontWeight +
              '\tcomputed_line_height_css_px=' + css.lineHeight +
              '\tcomputed_color=' + css.color);
          }
          return lines.join('\n');
        })()
    """.trimIndent()

    /**
     * Same-source paragraph position deltas, NOT DOM-vs-native baseline parity.
     * Native logical line top and DOM text Range top can differ by font metrics.
     */
    private fun compareFollowingTextAnchors(native: String, preview: String): String {
        check(native.lineSequence().any { it == "geometry_scope=NATIVE_ONLY_NO_PLATFORM_PARITY" })
        check(preview.lineSequence().any { it == "geometry_scope=PLATFORM_PREVIEW_JCEF_TEXT_RANGE" })
        fun rows(ledger: String, prefix: String): List<Map<String, String>> =
            ledger.lineSequence().filter { it.startsWith(prefix) }.map { line ->
                line.split('\t').associate { field ->
                    val pair = field.split('=', limit = 2)
                    require(pair.size == 2) { "Malformed paragraph geometry" }
                    pair[0] to pair[1]
                }
            }.toList()
        val nativeRows = rows(native, "level=")
        val previewRows = rows(preview, "paragraph_index=")
        check(nativeRows.size == 6 && previewRows.size == 6) {
            "Stage E6 needs all six source-identical following text lines"
        }
        val nativeOrigin = nativeRows.first().getValue("following_y_document_px").toInt()
        var previousNative = -1
        var previousPreview = -1.0
        val lines = mutableListOf(
            "schema=markflow-following-text-line-drift/v1",
            "comparison_scope=DIAGNOSTIC_NATIVE_LOGICAL_LINE_VS_JCEF_TEXT_RANGE",
            "level\tsource_line_zero_based\tnative_text_line_relative_px\tpreview_text_range_relative_css_px\trelative_delta_px"
        )
        nativeRows.zip(previewRows).forEachIndexed { i, nAndP ->
            val n = nAndP.first
            val p = nAndP.second
            val level = i + 1
            val sourceLine = 4 * i + 2
            check(n.getValue("level") == level.toString() &&
                p.getValue("paragraph_index") == level.toString() &&
                n.getValue("following_line_zero_based") == sourceLine.toString() &&
                p.getValue("source_line_zero_based") == sourceLine.toString()) {
                "Stage E6 unmatched paragraph source identity"
            }
            val nativeY = n.getValue("following_y_document_px").toInt() - nativeOrigin
            val previewY = p.getValue("preview_text_range_top_relative_css_px").toDouble()
            val previewHeight = p.getValue("preview_text_range_height_css_px").toDouble()
            check(previewY.isFinite() && previewHeight.isFinite() && previewHeight > 0)
            check(if (i == 0) nativeY == 0 && previewY == 0.0
                else nativeY > previousNative && previewY > previousPreview) {
                "Stage E6 collapsed/unsorted paragraph text"
            }
            lines += listOf(
                level.toString(), sourceLine.toString(), nativeY.toString(),
                "%.3f".format(java.util.Locale.ROOT, previewY),
                "%.3f".format(java.util.Locale.ROOT, nativeY - previewY),
            ).joinToString("\t")
            previousNative = nativeY
            previousPreview = previewY
        }
        return lines.joinToString("\n", postfix = "\n")
    }

    private fun followingTextAnchorNegativeControls(): Boolean {
        fun native() = "geometry_scope=NATIVE_ONLY_NO_PLATFORM_PARITY\n" +
            (0..5).joinToString("\n") { i ->
                "level=" + (i + 1) + "\tfollowing_line_zero_based=" + (4 * i + 2) +
                    "\tfollowing_y_document_px=" + (i * 120 + 50)
            }
        fun preview() = "geometry_scope=PLATFORM_PREVIEW_JCEF_TEXT_RANGE\n" +
            (0..5).joinToString("\n") { i ->
                "paragraph_index=" + (i + 1) + "\tsource_line_zero_based=" + (4 * i + 2) +
                    "\tpreview_text_range_top_relative_css_px=" + (i * 90) + ".0" +
                    "\tpreview_text_range_height_css_px=16.0"
            }
        val valid = compareFollowingTextAnchors(native(), preview())
        check(valid.lineSequence().any { it == "6\t22\t600\t450.000\t150.000" })
        val wrongSource = preview().replace(
            "paragraph_index=3\tsource_line_zero_based=10",
            "paragraph_index=3\tsource_line_zero_based=11"
        )
        val collapsed = preview().replace(
            "paragraph_index=3\tsource_line_zero_based=10\tpreview_text_range_top_relative_css_px=180.0",
            "paragraph_index=3\tsource_line_zero_based=10\tpreview_text_range_top_relative_css_px=90.0"
        )
        val zeroHeight = preview().replace(
            "preview_text_range_height_css_px=16.0", "preview_text_range_height_css_px=0.0"
        )
        return runCatching { compareFollowingTextAnchors(native(), wrongSource) }.isFailure &&
            runCatching { compareFollowingTextAnchors(native(), collapsed) }.isFailure &&
            runCatching { compareFollowingTextAnchors(native(), zeroHeight) }.isFailure &&
            runCatching { compareFollowingTextAnchors(native(), "NOT_A_PREVIEW") }.isFailure
    }

    /**
     * Compare source-identical heading anchors in their OWN coordinate systems:
     * relative to H1, so absolute scroll positioning is irrelevant.
     * Deliberately diagnostic-only until a reviewed cross-layout threshold
     * exists. No arbitrary tolerance can silently turn this into PASS.
     */
    private fun compareHeadingSourceCheckpoints(native: String, reference: String): String {
        fun rows(value: String): List<Map<String, String>> =
            value.lineSequence().filter { it.startsWith("level=") }.map { line ->
                line.split('\t').associate { token ->
                    val parts = token.split('=', limit = 2)
                    require(parts.size == 2) { "Malformed geometry row" }
                    parts[0] to parts[1]
                }
            }.toList()
        val nativeRows = rows(native)
        val referenceRows = rows(reference)
        check(nativeRows.size == 6 && referenceRows.size == 6) {
            "Six genuine source-aligned heading checkpoints required"
        }
        val nativeOrigin = nativeRows.first().getValue("heading_y_document_px").toInt()
        val result = mutableListOf(
            "schema=markflow-heading-relative-drift/v1",
            "gate=DIAGNOSTIC_ONLY_NO_REVIEWED_THRESHOLD",
            "level\tsource_line_zero_based\tnative_relative_px\treference_relative_css_px\tdelta_px"
        )
        var previousNative = -1
        var previousReference = -1.0
        nativeRows.zip(referenceRows).forEachIndexed { index, nativeRowAndReferenceRow ->
            val nativeRow = nativeRowAndReferenceRow.first
            val referenceRow = nativeRowAndReferenceRow.second
            val level = index + 1
            val line = (index * 4).toString()
            check(nativeRow.getValue("level") == level.toString() &&
                referenceRow.getValue("level") == level.toString() &&
                nativeRow.getValue("source_line_zero_based") == line &&
                referenceRow.getValue("source_line_zero_based") == line) {
                "Native/reference source heading identity mismatch"
            }
            val nativeY = nativeRow.getValue("heading_y_document_px").toInt() - nativeOrigin
            val referenceY = referenceRow.getValue("reference_y_relative_css_px").toDouble()
            check(nativeY >= 0 && nativeY > previousNative &&
                referenceY >= 0 && referenceY > previousReference || index == 0 &&
                    nativeY == 0 && referenceY == 0.0) {
                "Native/reference heading anchors are collapsed, unordered, or unaligned"
            }
            result += listOf(level, index * 4, nativeY,
                "%.3f".format(java.util.Locale.ROOT, referenceY),
                "%.3f".format(java.util.Locale.ROOT, nativeY - referenceY)
            ).joinToString("\t")
            previousNative = nativeY
            previousReference = referenceY
        }
        return result.joinToString("\n", postfix = "\n")
    }

    /**
     * Stage E5: measured installed native Heading presentation rectangle versus
     * measured bundled Preview *heading element rectangle*. This is a
     * substantially closer pair of geometric objects than source-line Y
     * versus DOM top, but these still have DIFFERENT box models, font metrics
     * and CSS margins. Do not interpret their difference as text-baseline
     * parity or as an approved acceptance tolerance.
     */
    private fun compareRenderedHeadingBoxes(native: String, reference: String): String {
        check(native.lineSequence().any {
            it == "geometry_scope=NATIVE_ONLY_NO_PLATFORM_PARITY"
        })
        check(reference.lineSequence().any {
            it == "geometry_scope=PLATFORM_PREVIEW_JCEF_DOM"
        })
        fun parseRows(content: String): List<Map<String, String>> =
            content.lineSequence().filter { it.startsWith("level=") }.map { line ->
                line.split('\t').associate { token ->
                    val pair = token.split('=', limit = 2)
                    require(pair.size == 2) { "Malformed installed heading geometry" }
                    pair[0] to pair[1]
                }
            }.toList()
        val nativeRows = parseRows(native)
        val referenceRows = parseRows(reference)
        check(nativeRows.size == 6 && referenceRows.size == 6) {
            "Stage E5 needs all six source-identical heading block boxes"
        }
        val firstNativeTop = nativeRows.first().getValue("presentation_bounds_y").toInt()
        val result = mutableListOf(
            "schema=markflow-heading-rendered-box-drift/v1",
            "comparison_scope=DIAGNOSTIC_BOX_VS_BOX_NOT_APPROVED_BASELINE",
            "level\tsource_line_zero_based\tnative_presentation_top_relative_px\tpreview_heading_box_top_relative_css_px\tbox_top_delta_px\tnative_presentation_height_px\tpreview_heading_height_css_px",
        )
        var previousNativeTop = -1
        var previousReferenceTop = -1.0
        nativeRows.zip(referenceRows).forEachIndexed { index, nAndRef ->
            val n = nAndRef.first
            val ref = nAndRef.second
            val level = index + 1
            val line = index * 4
            check(n.getValue("level") == "$level" &&
                ref.getValue("level") == "$level" &&
                n.getValue("source_line_zero_based") == "$line" &&
                ref.getValue("source_line_zero_based") == "$line") {
                "Stage E5 box/source identity mismatch"
            }
            val absoluteNativeTop = n.getValue("presentation_bounds_y").toInt()
            val nativeHeight = n.getValue("presentation_bounds_height").toInt()
            val reportedHeight = n.getValue("presentation_height_px").toInt()
            val referenceTop = ref.getValue("reference_y_relative_css_px").toDouble()
            val referenceHeight = ref.getValue("reference_height_css_px").toDouble()
            val nativeTop = absoluteNativeTop - firstNativeTop
            check(nativeHeight == reportedHeight && nativeHeight > 0 &&
                referenceHeight > 0 && referenceTop.isFinite())
            check(if (index == 0) nativeTop == 0 && referenceTop == 0.0
                else nativeTop > previousNativeTop && referenceTop > previousReferenceTop) {
                "Stage E5 collapsed or unordered visible heading rectangles"
            }
            result += listOf(
                level.toString(), line.toString(), nativeTop.toString(),
                "%.3f".format(java.util.Locale.ROOT, referenceTop),
                "%.3f".format(java.util.Locale.ROOT, nativeTop - referenceTop),
                nativeHeight.toString(),
                "%.3f".format(java.util.Locale.ROOT, referenceHeight),
            ).joinToString("\t")
            previousNativeTop = nativeTop
            previousReferenceTop = referenceTop
        }
        return result.joinToString("\n", postfix = "\n")
    }

    private fun renderedHeadingBoxNegativeControls(): Boolean {
        fun native() = "geometry_scope=NATIVE_ONLY_NO_PLATFORM_PARITY\n" +
            (0..5).joinToString("\n") { i ->
                "level=${i + 1}\tsource_line_zero_based=${i * 4}\t" +
                    "presentation_bounds_y=${i * 110}\tpresentation_bounds_height=30\tpresentation_height_px=30"
            }
        fun reference() = "geometry_scope=PLATFORM_PREVIEW_JCEF_DOM\n" +
            (0..5).joinToString("\n") { i ->
                "level=${i + 1}\tsource_line_zero_based=${i * 4}\t" +
                    "reference_y_relative_css_px=${i * 100}.0\treference_height_css_px=22.0"
            }
        val result = compareRenderedHeadingBoxes(native(), reference())
        check(result.lineSequence().any {
            it == "6\t20\t550\t500.000\t50.000\t30\t22.000"
        })
        return runCatching {
            compareRenderedHeadingBoxes(
                native().replace("presentation_bounds_height=30", "presentation_bounds_height=31"), reference()
            )
        }.isFailure && runCatching {
            compareRenderedHeadingBoxes(
                native().replace("level=4\tsource_line_zero_based=12",
                    "level=4\tsource_line_zero_based=13"), reference()
            )
        }.isFailure && runCatching {
            compareRenderedHeadingBoxes(
                native(), reference().replace(
                    "level=3\tsource_line_zero_based=8\treference_y_relative_css_px=200.0",
                    "level=3\tsource_line_zero_based=8\treference_y_relative_css_px=100.0"
                )
            )
        }.isFailure && runCatching {
            compareRenderedHeadingBoxes(native(), "NOT_A_REAL_PREVIEW")
        }.isFailure
    }

    /**
     * Real comparator adversarial fixtures: a changed source-line identity, a
     * collapsed preview anchor, or an unrelated page must never look aligned.
     * No threshold or golden update is inferred from the positive fixture.
     */
    private fun headingSourceIdentityNegativeControls(): Boolean {
        val native = (0..5).joinToString("\n") { i ->
            "level=" + (i + 1) + "\tsource_line_zero_based=" + (4 * i) +
                "\theading_y_document_px=" + (40 + 100 * i)
        }
        val reference = (0..5).joinToString("\n") { i ->
            "level=" + (i + 1) + "\tsource_line_zero_based=" + (4 * i) +
                "\treference_y_relative_css_px=" + (90.0 * i)
        }
        val valid = compareHeadingSourceCheckpoints(native, reference)
        val terminal = valid.lineSequence().firstOrNull { it.startsWith("6\t20\t") }
        if (terminal != "6\t20\t500\t450.000\t50.000") return false
        val wrongSource = reference.replace(
            "level=3\tsource_line_zero_based=8",
            "level=3\tsource_line_zero_based=7"
        )
        val collapsed = reference.replace(
            "level=3\tsource_line_zero_based=8\treference_y_relative_css_px=180.0",
            "level=3\tsource_line_zero_based=8\treference_y_relative_css_px=90.0"
        )
        return runCatching { compareHeadingSourceCheckpoints(native, wrongSource) }.isFailure &&
            runCatching { compareHeadingSourceCheckpoints(native, collapsed) }.isFailure &&
            runCatching { compareHeadingSourceCheckpoints(native, "NOT_READY") }.isFailure
    }

    /**
     * Conservative CI repro guard for the known #352 Gantt pixelation defect.
     * x2 is a CANDIDATE engineering ceiling at UI scale 1, NOT a reviewed
     * renderer parity or a substitute for semantic text-overlap checks.
     */
    private fun ganttRasterExceededCandidateScale(
        intrinsicWidth: Int, intrinsicHeight: Int, displayedWidth: Int, displayedHeight: Int
    ): Boolean {
        require(intrinsicWidth > 0 && intrinsicHeight > 0)
        require(displayedWidth > 0 && displayedHeight > 0)
        return displayedWidth.toLong() > intrinsicWidth.toLong() * 2L ||
            displayedHeight.toLong() > intrinsicHeight.toLong() * 2L
    }

    private fun candidateRasterScaleNegativeControls(): Boolean =
        !ganttRasterExceededCandidateScale(320, 180, 640, 360) &&
            ganttRasterExceededCandidateScale(320, 180, 641, 360) &&
            ganttRasterExceededCandidateScale(320, 180, 640, 361) &&
            !ganttRasterExceededCandidateScale(320, 180, 320, 180)

    private fun sha(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") {
            "%02x".format(it.toInt() and 0xff)
        }
    /**
     * Research-only real packaged #716 same-document split capture.
     * Retained PNGs require separate inspection of date-label pixels.
     */
    @Test
    fun gantt716NarrowWideNarrowActualSplitCapture() {
        val pluginPath = Path.of(requireNotNull(System.getProperty("path.to.build.plugin")))
        val platformVersion = requireNotNull(System.getProperty("markflow.test.platformVersion"))
        check(platformVersion == "2026.3")
        val fixtureProject = Path.of("src/integrationTest/resources/projects/markdown-smoke")
            .toAbsolutePath().normalize()
        val tempRoot = Files.createTempDirectory("markflow-gantt716-research-")
        val projectPath = tempRoot.resolve("project")
        check(fixtureProject.toFile().copyRecursively(projectPath.toFile(), overwrite = true))
        val output = Path.of("build/e2e-evidence/derived-content/gantt716-native-split").toAbsolutePath().normalize()
        Files.createDirectories(output)
        val anchor = "Visual acceptance anchor."
        val defaultSource = "$anchor\n\n" + Files.readString(Path.of("examples/mermaid-gantt.md"))
        val customSource = """
            $anchor

            ```mermaid
            ---
            config:
              gantt:
                topAxis: true
            ---
            gantt
                title Narrow dates
                dateFormat YYYY-MM-DD
                axisFormat %Y/%m/%d
                tickInterval 1day
                section Editor
                A :a, 2026-04-04, 10d
                B :b, 2026-04-08, 4d
            ```
        """.trimIndent() + "\n"
        val fixtures = linkedMapOf("gantt716-default.md" to defaultSource, "gantt716-custom.md" to customSource)
        fixtures.forEach { (name, source) -> Files.writeString(projectPath.resolve(name), source) }

        try {
            prepareMarkdownFixtureProject(projectPath)
            Starter.newContext(
                testName = "markflow-gantt716-research-split",
                testCase = TestCase(IdeInfo.IdeaUltimate, LocalProjectInfo(projectPath)).useRelease(platformVersion),
            ).apply {
                PluginConfigurator(this).installPluginFromPath(pluginPath)
            }.applyVMOptionsPatch {
                addSystemProperty("ide.browser.jcef.enabled", true)
                addSystemProperty("ide.browser.jcef.testMode.enabled", true)
                addSystemProperty("ide.integration.test.disable.got.it.tooltips", true)
                addSystemProperty("idea.trust.all.projects", true)
                addSystemProperty("jb.consents.confirmation.enabled", false)
                addSystemProperty("ide.enable.notification.trace.data.sharing", false)
                addSystemProperty("sun.java2d.uiScale", "1.0")
                addSystemProperty("ide.ui.scale", "1.0")
            }.runIdeWithDriver().useDriverAndCloseIde {
                waitForIndicators(5.minutes)
                verifyMarkdownFixtureProject(this, projectPath)
                val markFlow = MarkFlowIdeDriver(this)
                val split = Gantt716SplitDriver(this)
                val probe = Gantt716ResearchDriver(this, Robot())

                for ((name, source) in fixtures) {
                    val fixturePath = projectPath.resolve(name)
                    probe.prepareChrome()
                    val original = markFlow.openMarkdown(name)
                    markFlow.assertProductionProjectionAttached(original)
                    probe.prepare(original)
                    markFlow.resetToSingleCaret(original, 3)
                    check(markFlow.source(original) == source && !markFlow.isDirty(original))
                    val stamp = markFlow.modificationStamp(original)
                    val sourceHash = MessageDigest.getInstance("SHA-256")
                        .digest(source.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }
                    Files.writeString(output.resolve(name.removeSuffix(".md") + ".source-sha256.txt"), sourceHash)
                    probe.awaitGeometry(original)

                    split.splitVertically(original)
                    val peers = waitFor(
                        message = "actual visible MarkFlow split for $name",
                        timeout = 15.seconds,
                        getter = { split.visibleEditorsForFile(name) },
                        checker = { it.size == 2 },
                    )
                    val left = peers[0]
                    val right = peers[1]
                    check(split.sameDocument(left, right))
                    markFlow.assertProductionProjectionAttached(left)
                    markFlow.assertProductionProjectionAttached(right)
                    markFlow.resetToSingleCaret(left, 3)
                    markFlow.resetToSingleCaret(right, 3)

                    for ((state, width) in listOf("narrow" to 350, "wide" to 1000, "renarrow" to 350)) {
                        probe.resizeLeftPane(left, right, width)
                        markFlow.resetToSingleCaret(left, 3)
                        markFlow.resetToSingleCaret(right, 3)
                        check(markFlow.source(left) == source && markFlow.source(right) == source)
                        check(markFlow.modificationStamp(left) == stamp && markFlow.modificationStamp(right) == stamp)
                        check(!markFlow.isDirty(left) && !markFlow.isDirty(right))
                        val prefix = name.removeSuffix(".md") + "-" + state
                        probe.capture(left, width, output, prefix)
                        val peer = probe.awaitGeometry(right)
                        Files.writeString(output.resolve("$prefix.peer-geometry.txt"), peer.raw)
                    }

                    split.unsplit(left)
                    val remaining = waitFor(
                        message = "normal Unsplit restores one visible owned editor",
                        timeout = 15.seconds,
                        getter = { split.visibleEditorsForFile(name) },
                        checker = { it.size == 1 },
                    ).single()
                    markFlow.save(remaining, fixturePath, source)
                    markFlow.closeMarkdown(remaining.editor, name)
                    val reopened = markFlow.openMarkdown(name)
                    markFlow.resetToSingleCaret(reopened, 3)
                    check(markFlow.source(reopened) == source && !markFlow.isDirty(reopened))
                    check(Files.readString(fixturePath) == source)
                    probe.capture(reopened, null, output, name.removeSuffix(".md") + "-reopened")
                    markFlow.closeMarkdown(reopened.editor, name)
                }
                Files.writeString(output.resolve("status.txt"), "ACTUAL_SPLIT_CAPTURED_UNVERIFIED_PIXELS\n")
            }
        } finally {
            tempRoot.toFile().deleteRecursively()
        }
    }

}

@Remote(value = "com.algorist.markflow.editor.native.NativeVisualAcceptanceE2EBridge",
    plugin = "com.algorist.markflow")
private interface DifferentialManifestVisualRemote {
    fun prepareEditorChromeBeforeOpen()
    fun prepare(editor: Editor): String
    fun setMermaidSizeModeForDifferential(editor: Editor, mode: String): String
    fun normalizeEditorChromeForCapture(editor: Editor): Int
    fun normalizeViewportForCapture(editor: Editor)
    fun environmentIdentity(editor: Editor): String
    fun contentScreenX(editor: Editor): Int
    fun contentScreenY(editor: Editor): Int
    fun contentWidth(editor: Editor): Int
    fun contentHeight(editor: Editor): Int
    fun visualEvidence(editor: Editor): String
}

@Remote(value = "com.algorist.markflow.renderer.jcef.JcefDerivedRendererLifecycleE2EBridge",
    plugin = "com.algorist.markflow")
private interface DifferentialRendererLifecycleRemote {
    fun liveRuntimeCount(): Int
}

@Remote(
    value = "com.algorist.markflow.editor.native.NativeControlledReferencePreviewE2EBridge",
    plugin = "com.algorist.markflow",
)
private interface DifferentialOwnedReferenceRemote {
    fun openCorpusReference(
        editor: Editor, caseId: String, expectedSourceSha256: String, sourceLine: Int,
        journalPath: String, closeMarkerPath: String,
    ): String
    fun snapshot(): String
    fun bounds(): String
    fun scrollToSourceAnchor(): String
    fun requestRenderedText(probePath: String)
    fun requestDomProbe(probeName: String, script: String, outputPath: String)
    fun close(): String
    fun finish(): String
}

@Remote(value = "com.algorist.markflow.editor.native.NativeDifferentialPreviewE2EBridge",
    plugin = "com.algorist.markflow")
private interface DifferentialManifestPreviewRemote {
    fun showNativeAtSourceLine(editor: Editor, line: Int): String
    fun nativeSourceAnchorViewport(editor: Editor, line: Int): String
    fun sourceAnchorViewportNegativeControls(): Boolean
    fun showReferenceAtSourceLine(editor: Editor, line: Int): String
    fun reResolveReferenceSourceAnchor(editor: Editor, line: Int): String
    fun reResolveReferenceSourceOffset(editor: Editor, sourceOffset: Int): String
    fun referenceSourcePositionCoordinates(editor: Editor, line: Int): String
    fun reResolveReferenceAtPlatformLineEnd(editor: Editor, line: Int): String
    fun referenceShowing(editor: Editor): Boolean
    fun referenceBounds(editor: Editor): String
    fun referencePanelShowing(editor: Editor): Boolean
    fun previewLifecycleEvidence(editor: Editor): String
    fun jcefRuntimeEvidence(): String
    fun nativeRasterGeometry(editor: Editor): String
    fun rasterGeometryNegativeControls(): Boolean
    fun nativeRasterScrollProbe(editor: Editor, index: Int, edge: String): String
    fun nativeRasterHorizontalScrollProbe(editor: Editor, index: Int, edge: String): String
    fun nativeVerticalScrollOffset(editor: Editor): Int
    fun nativeHorizontalScrollOffset(editor: Editor): Int
    fun restoreNativeVerticalScroll(editor: Editor, offset: Int)
    fun restoreNativeHorizontalScroll(editor: Editor, offset: Int)
    fun rasterScrollNegativeControls(): Boolean
    fun nativeHeadingSourceGeometry(editor: Editor): String
    fun nativeHeadingReplacementGeometry(editor: Editor): String
    fun setNativeEditorFontSize(editor: Editor, fontPx: Int): String
    fun restoreNativeEditorFontSize(editor: Editor): String
    fun nativeHeadingGeometryNegativeControls(): Boolean
    fun sourceText(editor: Editor): String
    fun replaceReferenceDocumentText(editor: Editor, text: String): Long
    fun reloadReferencePreview(editor: Editor, offset: Int)
    fun referenceBrowserIdentity(editor: Editor): String
    fun sourceStamp(editor: Editor): Long
    fun primaryCaretOffset(editor: Editor): Int
    fun sourceUnsaved(editor: Editor): Boolean
    fun restoreNative(editor: Editor)
    fun completeNativeRestore(editor: Editor): Boolean
    fun detachedReferenceBrowserClosed(): Boolean
    fun detachedReferenceBrowserEvidence(): String
    fun nativeShowing(editor: Editor): Boolean
}


private data class Gantt716Geometry(
    val raw: String,
    val presentationWidth: Int,
    val visibleWidth: Int,
    val visibleHeight: Int,
    val visibleY: Int,
    val intrinsicWidth: Int,
    val displayedWidth: Int,
    val boundsY: Int,
    val boundsHeight: Int,
)

private fun parseGantt716Geometry(raw: String): Gantt716Geometry? {
    val header = raw.lineSequence().filterNot { it.startsWith("index=") }.associate {
        it.substringBefore('=') to it.substringAfter('=')
    }
    if (header["raster_count"] != "1") return null
    val row = raw.lineSequence().singleOrNull { it.startsWith("index=") } ?: return null
    val fields = row.split('\t').associate { it.substringBefore('=') to it.substringAfter('=') }
    val presentation = header["mermaid_presentation_width"]?.toIntOrNull() ?: return null
    val visibleWidth = header["visible_width"]?.toIntOrNull() ?: return null
    val visibleHeight = header["visible_height"]?.toIntOrNull() ?: return null
    val visibleY = header["visible_y"]?.toIntOrNull() ?: return null
    val intrinsic = fields["intrinsic_width"]?.toIntOrNull() ?: return null
    val displayed = fields["displayed_width"]?.toIntOrNull() ?: return null
    val boundsY = fields["bounds_y"]?.toIntOrNull() ?: return null
    val boundsHeight = fields["bounds_height"]?.toIntOrNull() ?: return null
    if (listOf(presentation, visibleWidth, visibleHeight, intrinsic, displayed, boundsHeight).any { it <= 0 }) return null
    return Gantt716Geometry(raw, presentation, visibleWidth, visibleHeight, visibleY, intrinsic, displayed, boundsY, boundsHeight)
}

private class Gantt716ResearchDriver(private val driver: Driver, private val robot: Robot) {
    private val visual = driver.utility(DifferentialManifestVisualRemote::class)
    private val native = driver.utility(DifferentialManifestPreviewRemote::class)
    private val swing = driver.utility(Gantt716SwingRemote::class)

    fun prepareChrome() = driver.withContext(OnDispatcher.EDT) { visual.prepareEditorChromeBeforeOpen() }

    fun prepare(editor: JEditorUiComponent) {
        val screen = Toolkit.getDefaultToolkit().screenSize
        check(screen.width >= 1900) { "#716 requires the pinned 1920-wide virtual display" }
        driver.withContext(OnDispatcher.EDT) {
            visual.prepare(editor.editor)
            // The existing visual bridge normalizes the single editor to 1200px,
            // which left insufficient room for the wide pane plus the peer's
            // minimum size. Expand only the actual disposable IDE window.
            val window = requireNotNull(swing.getWindowAncestor(editor.component))
            val bounds = window.getBounds()
            window.setBounds(0, 0, minOf(1900, screen.width), bounds.height)
        }
        robot.waitForIdle()
    }

    private fun viewport(editor: JEditorUiComponent): Rectangle = driver.withContext(OnDispatcher.EDT) {
        Rectangle(
            visual.contentScreenX(editor.editor), visual.contentScreenY(editor.editor),
            visual.contentWidth(editor.editor), visual.contentHeight(editor.editor),
        )
    }

    private fun currentGeometry(editor: JEditorUiComponent): Gantt716Geometry? =
        runCatching {
            driver.withContext(OnDispatcher.EDT) {
                parseGantt716Geometry(native.nativeRasterGeometry(editor.editor))
            }
        }.getOrNull()

    fun awaitGeometry(editor: JEditorUiComponent, desired: Int? = null): Gantt716Geometry =
        checkNotNull(waitFor(
            message = "exact Gantt native raster at live presentation width " + desired,
            timeout = 45.seconds,
            getter = { currentGeometry(editor) },
            checker = { geometry ->
                geometry != null && geometry.intrinsicWidth == geometry.presentationWidth &&
                    (desired == null || kotlin.math.abs(geometry.presentationWidth - desired) <= 8)
            },
        ))

    private fun locateEditorSplitter(left: JEditorUiComponent, right: JEditorUiComponent): Pair<Gantt716SplitterRemote, Boolean> {
        // IDEA 263.7307.200 EditorWindow.split constructs exactly this
        // platform-owned Splitter. Verify both actual editor components lie
        // in distinct child panels before adjusting that existing split.
        var ancestor = left.component.getParent()
        repeat(32) {
            if (ancestor.getClass().getName() == "com.intellij.openapi.fileEditor.impl.EditorsSplittersKt\$createSplitter\$1" &&
                swing.isDescendingFrom(right.component, ancestor)
            ) {
                val splitter = driver.cast(ancestor, Gantt716SplitterRemote::class)
                val first = requireNotNull(splitter.getFirstComponent())
                val second = requireNotNull(splitter.getSecondComponent())
                check(!splitter.isVertical()) { "#716 requires side-by-side split" }
                if (swing.isDescendingFrom(left.component, first) && swing.isDescendingFrom(right.component, second)) {
                    return splitter to true
                }
                if (swing.isDescendingFrom(left.component, second) && swing.isDescendingFrom(right.component, first)) {
                    return splitter to false
                }
            }
            ancestor = ancestor.getParent()
        }
        error("#716 could not find an exact common first/second-child editor Splitter")
    }

    fun resizeLeftPane(left: JEditorUiComponent, right: JEditorUiComponent, desired: Int): Gantt716Geometry {
        // Drive the real platform split proportion rather than guessing divider
        // pixel coordinates; do not set any native renderer or raster size.
        repeat(5) {
            val geometry = awaitGeometry(left)
            val delta = desired - geometry.presentationWidth
            if (kotlin.math.abs(delta) <= 8) return geometry
            val before = viewport(left)
            driver.withContext(OnDispatcher.EDT) {
                val (splitter, leftIsFirst) = locateEditorSplitter(left, right)
                check(splitter.width > 0)
                val previous = splitter.getProportion()
                val direction = if (leftIsFirst) 1 else -1
                val requested = (previous + direction * delta.toFloat() / splitter.width)
                    .coerceIn(splitter.getMinimumProportion(), splitter.getMaximumProportion())
                check(kotlin.math.abs(requested - previous) > 0.0001f) {
                    "Splitter proportion clamped: previous=$previous requested=$requested target=$desired"
                }
                println("GANTT716 split proportion $previous -> $requested target=$desired current=" + geometry.presentationWidth)
                splitter.setProportion(requested)
                splitter.doLayout()
            }
            robot.waitForIdle()
            val after: Rectangle = waitFor(
                message = "exact common platform Splitter changed actual viewport",
                timeout = 10.seconds,
                getter = { viewport(left) },
                checker = { it.width != before.width },
            )
            check(after.width != before.width)
        }
        return awaitGeometry(left, desired)
    }

    fun capture(editor: JEditorUiComponent, desired: Int?, output: Path, prefix: String) {
        val geometry = awaitGeometry(editor, desired)
        robot.waitForIdle()
        val bounds = viewport(editor)
        check(geometry.visibleWidth == bounds.width && geometry.visibleHeight == bounds.height)
        check(geometry.boundsY >= geometry.visibleY &&
            geometry.boundsY + geometry.boundsHeight <= geometry.visibleY + geometry.visibleHeight) {
            "Actual Gantt slot is not fully visible in screenshot viewport: $geometry"
        }
        check(geometry.displayedWidth in 1..bounds.width)
        check(ImageIO.write(robot.createScreenCapture(bounds), "png", output.resolve("$prefix.png").toFile()))
        Files.writeString(output.resolve("$prefix.geometry.txt"), geometry.raw)
    }
}

private class Gantt716SplitDriver(private val driver: Driver) {
    fun visibleEditorsForFile(fileName: String): List<JEditorUiComponent> {
        val bridge = driver.utility(Gantt716SplitProjectionRemote::class)
        return driver.ideFrame()
            .xx("//div[@class='EditorComponentImpl']", JEditorUiComponent::class.java)
            .list()
            .filter { editor ->
                editor.isEditable() &&
                    driver.withContext(OnDispatcher.EDT) {
                        editor.component.isShowing() &&
                            bridge.fileName(editor.editor) == fileName &&
                            bridge.isAttached(editor.editor)
                    }
            }
            .sortedBy { editor ->
                driver.withContext(OnDispatcher.EDT) { editor.component.getLocationOnScreen().x }
            }
    }

    fun splitVertically(editor: JEditorUiComponent) {
        editor.setFocus()
        driver.invokeAction("SplitVertically", component = editor.component)
    }

    fun unsplit(editor: JEditorUiComponent) {
        editor.setFocus()
        driver.invokeAction("Unsplit", component = editor.component)
    }

    fun sameDocument(left: JEditorUiComponent, right: JEditorUiComponent): Boolean {
        val bridge = driver.utility(Gantt716SplitProjectionRemote::class)
        return driver.withContext(OnDispatcher.EDT) {
            bridge.sameDocument(left.editor, right.editor)
        }
    }
}

@Remote(value = "com.algorist.markflow.editor.native.NativeProjectionE2EBridge", plugin = "com.algorist.markflow")
private interface Gantt716SplitProjectionRemote {
    fun fileName(editor: Editor): String?
    fun isAttached(editor: Editor): Boolean
    fun sameDocument(first: Editor, second: Editor): Boolean
}

@Remote("javax.swing.SwingUtilities")
private interface Gantt716SwingRemote {
    fun getWindowAncestor(component: Component): Window?
    fun isDescendingFrom(child: Component, parent: Component): Boolean
}

@Remote("com.intellij.openapi.ui.Splitter")
private interface Gantt716SplitterRemote : Component {
    fun getProportion(): Float
    fun getMinimumProportion(): Float
    fun getMaximumProportion(): Float
    fun setProportion(proportion: Float)
    fun isVertical(): Boolean
    fun getFirstComponent(): Component?
    fun getSecondComponent(): Component?
    fun doLayout()
}
