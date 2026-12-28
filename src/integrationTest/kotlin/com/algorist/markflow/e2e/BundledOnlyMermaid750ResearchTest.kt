package com.algorist.markflow.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.client.impl.RefWrapper
import com.intellij.driver.client.service
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.Document
import com.intellij.driver.sdk.VirtualFile
import com.intellij.driver.sdk.WaitForException
import com.intellij.driver.sdk.findOpenFile
import com.intellij.driver.sdk.getEnabledPlugins
import com.intellij.driver.sdk.getInstalledPlugins
import com.intellij.driver.sdk.getPlugin
import com.intellij.driver.sdk.isPluginLoaded
import com.intellij.driver.sdk.invokeAction
import com.intellij.driver.sdk.openFile
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.ui.components.common.JCefUI
import com.intellij.driver.sdk.ui.components.common.JEditorUiComponent
import com.intellij.driver.sdk.ui.components.common.ideFrame
import com.intellij.driver.sdk.ui.xQuery
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForIndicators
import com.intellij.ide.starter.driver.engine.runIdeWithDriver
import com.intellij.ide.starter.runner.Starter
import org.junit.jupiter.api.Test
import java.awt.AWTException
import java.awt.Rectangle
import java.awt.Robot
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.StandardCopyOption
import java.nio.channels.ClosedByInterruptException
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import javax.imageio.ImageIO
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private const val JCEF_UI_MODULE = "com.intellij.modules.jcef/intellij.platform.ui.jcef"
private const val JCEF_LIBRARIES_MODULE = "com.intellij.modules.jcef/intellij.libraries.jcef"

/** #750 research only. A successful diagnostic is not a product/CI acceptance result. */
class BundledOnlyMermaid750ResearchTest {
    private data class Case(val id: String, val example: String, val sha: String, val heading: String, val labels: String)

    private val minimal = Case("mermaid-flowchart-minimal", "mermaid-minimal.md", "d0fec9d1d915bc1b11909a764f31cc3ed1085c099ae49d87bee7141fc471837b", "Mermaid Minimal Example", "minimal_labels_exact")
    private val sequence = Case("mermaid-sequence", "mermaid-sequence.md", "f0872639cae554fa8f5ec4a43d43caac9a56ec85de332c4885711ccb7bcd8390", "Mermaid Sequence Diagram Example", "sequence_labels_exact")
    private val clazz = Case("mermaid-class", "mermaid-class.md", "0188a24765505a12c043806f106f3c561469bb9c0bd0f38f39f56b24864d3c3d", "Mermaid Class Diagram Example", "class_labels_exact")
    private val state = Case("mermaid-state", "mermaid-state.md", "55c3c88a9f979f932c521893b2f510fd07e7febad1c61352babfede6afc4665f", "Mermaid State Diagram Example", "state_labels_exact")
    private val sourceFile = "__markflow_bundled_reference__.md"
    private val bundledEditorClass = "org.intellij.plugins.markdown.ui.preview.MarkdownEditorWithPreview"
    private val panelClass = "com.intellij.ui.jcef.JBCefBrowser\$MyPanel"

    private data class BrowserIdentity(val panel: String, val jbcef: String, val cef: String, val nativeId: Int)

    @Test
    fun observesBundledOnlyFirstAttachAndReuse() {
        // Explicit research-only test entry; no MarkFlow plugin is installed in either Starter IDE.
        check(System.getenv("MARKFLOW_RESEARCH_750_BUNDLED_ONLY") == "1")
        check(System.getProperty("markflow.test.platformVersion") == "2026.3")
        val output = Path.of("build/e2e-evidence/research-750-bundled-only").toAbsolutePath().normalize()
        check(Files.notExists(output)) { "Research output must be fresh" }
        Files.createDirectories(output)
        val valid = mapOf(
            "schema" to "markflow-reference-750-dom/v1", "heading" to minimal.heading, "heading_count" to "1",
            "sized_svg_count" to "1", "document_ready_state" to "complete", "error_count" to "0", minimal.labels to "true",
        )
        check(strongProofMatches(minimal, valid))
        check(!strongProofMatches(minimal, valid + ("heading" to state.heading)))
        check(!strongProofMatches(minimal, valid + (minimal.labels to "false")))
        check(!strongProofMatches(minimal, valid + ("error_count" to "1")))
        check(!strongProofMatches(minimal, valid - "schema"))
        val a = runArm("fresh-minimal", listOf(minimal), output)
        check(!Thread.currentThread().isInterrupted) { "Research interrupted after first arm" }
        val b = runArm("fresh-sequence-class-state", listOf(sequence, clazz, state), output)
        val summary = "schema=reference750-bundled-only/v1\narm_a=$a\narm_b=$b\nscope=RESEARCH_NOT_PRODUCT_GATE\n"
        Files.writeString(output.resolve("summary.txt"), summary, StandardCharsets.UTF_8)
        println("REFERENCE750_BUNDLED_ONLY_DIAGNOSTIC_COMPLETE arm_a=$a arm_b=$b scope=RESEARCH_NOT_PRODUCT_GATE")
    }

    private fun bytes(case: Case): ByteArray = Files.readAllBytes(Path.of("examples", case.example)).also {
        check(sha(it) == case.sha) { "Public fixture drifted: ${case.id}" }
    }
    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }
    private fun ref(value: Any): String = (value as RefWrapper).getRef().let { "${it.className()}:${it.identityHashCode()}" }

    private fun runArm(name: String, cases: List<Case>, root: Path): String {
        val output = Files.createDirectory(root.resolve(name))
        val sandbox = Files.createTempDirectory("reference750-bundled-only-")
        val project = Files.createDirectory(sandbox.resolve("project"))
        val source = project.resolve(sourceFile)
        Files.write(source, bytes(cases.first()))
        prepareMarkdownFixtureProject(project)
        val ledger = output.resolve("ledger.txt")
        fun event(value: String) = Files.writeString(ledger, "$value\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND)
        var result = "NOT_REACHED"
        try {
            // Starter framework installs its own Driver support only. Do not invoke PluginConfigurator.
            val context = Starter.newContext(
                testName = "reference750-bundled-only-$name",
                testCase = starterTestCase("2026.3", project),
            ).applyVMOptionsPatch {
                addSystemProperty("ide.browser.jcef.enabled", true)
                addSystemProperty("ide.browser.jcef.testMode.enabled", true)
                addSystemProperty("idea.trust.all.projects", true)
                addSystemProperty("jb.consents.confirmation.enabled", false)
                addSystemProperty("sun.java2d.uiScale", "1.0")
                addSystemProperty("ide.ui.scale", "1.0")
            }
            val expectedExecutable = starterIdeExecutable(context)
            context.runIdeWithDriver(runTimeout = 6.minutes).useDriverAndCloseIde {
                waitForIndicators(5.minutes)
                verifyMarkdownFixtureProject(this, project)
                check(!isRemDevMode)
                check(getProductVersion().productCode == "IU" && getProductVersion().asString.removePrefix("IU-") == "263.7307.200")
                check(getPlugin("com.algorist.markflow") == null && !isPluginLoaded("com.algorist.markflow") &&
                    getInstalledPlugins().none { it.getPluginId().getIdString() == "com.algorist.markflow" } &&
                    getEnabledPlugins().none { it.getPluginId().getIdString() == "com.algorist.markflow" }) { "MarkFlow must not be installed or loaded in the IDE under test" }
                for (id in listOf("org.intellij.plugins.markdown", "com.intellij.mermaid", "com.intellij.modules.jcef")) {
                    check(getPlugin(id)?.isBundled() == true && isPluginLoaded(id)) { "Missing loaded bundled plugin $id" }
                }
                val pid = utility(ResearchProcessHandle::class).current().pid()
                check(pid > 0)
                val appArmor = Files.readString(Path.of("/proc/$pid/attr/current")).trim()
                check(starterAppArmorProfileMatches("idea_apparmor_current=$appArmor", expectedExecutable))
                event("setup=QUALIFIED build=${getProductVersion().asString} markflow_installed=false markflow_loaded=false markdown_mermaid_jcef_bundled=true pid=$pid apparmor_exact=true")
                openFile(sourceFile, waitForCodeAnalysis = false, isTextEditor = false)
                val file = checkNotNull(findOpenFile(sourceFile, isTextEditor = false))
                check(Path.of(file.getPath()).toRealPath() == source.toRealPath())
                val manager = service<ResearchFileEditorManager>(singleProject())
                val selected = checkNotNull(withContext(OnDispatcher.EDT) { manager.getSelectedEditor(file) })
                val selectedId = ref(selected)
                check(selectedId.startsWith("$bundledEditorClass:")) { "Actual selected FileEditor is not bundled Markdown $selectedId" }
                val editorUi = ideFrame().xx("//div[@class='EditorComponentImpl']", JEditorUiComponent::class.java).list().single {
                    withContext(OnDispatcher.EDT) { it.component.isShowing() && it.editor.getVirtualFile().getPath() == file.getPath() }
                }
                val document = editorUi.document
                val docId = ref(document)
                val docManager = service<ResearchFileDocumentManager>()
                val psi = utility(ResearchPsiDocumentManager::class).getInstance(singleProject())
                // This helper is evaluated on the EDT; resolve the current selected editor's
                // maintained TextEditor Document, not just the retained original proxy.
                fun selectedDocument(): Document {
                    val current = checkNotNull(manager.getSelectedEditor(file))
                    check(ref(current) == selectedId)
                    val currentEditor = cast(current, ResearchTextEditor::class).getEditor()
                    check(currentEditor.getVirtualFile().getPath() == file.getPath())
                    return currentEditor.getDocument().also { check(ref(it) == docId) }
                }
                fun stamp() = withContext(OnDispatcher.EDT) { cast(selectedDocument(), ResearchDocumentStamp::class).getModificationStamp() }
                fun assertSource(case: Case) = withContext(OnDispatcher.EDT) {
                    val current = selectedDocument()
                    check(sha(current.getText().toByteArray(StandardCharsets.UTF_8)) == case.sha)
                    check(!docManager.isDocumentUnsaved(current))
                    check(Files.readAllBytes(source).contentEquals(bytes(case)))
                }
                assertSource(cases.first())
                var currentStamp = stamp()
                event("initial_open=ACTUAL_BUNDLED_FILEEDITOR source_sha=${cases.first().sha} editor=$selectedId document=$docId stamp=$currentStamp")
                // Public toolbar action on the selected real bundled editor. Fresh default split layout may already have started rendering.
                invokeAction("TextEditorWithPreview.Layout.PreviewOnly", component = editorUi.component)
                val browserUi = waitFor(
                    message = "unique showing bundled preview JCEF panel",
                    timeout = 20.seconds,
                    getter = { ideFrame().xx(xQuery { byType(panelClass) }, JCefUI::class.java).list().filter { withContext(OnDispatcher.EDT) { it.component.isShowing() } } },
                    checker = { it.size == 1 },
                ).single()
                val browserId = waitFor(
                    message = "actual remote OSR bundled browser is created",
                    timeout = 20.seconds,
                    getter = { browserIdentity(this, browserUi) },
                    checker = { it != null },
                ) ?: error("Missing exact browser identity")
                event("browser=QUALIFIED remote=true osr=true panel=${browserId.panel} jbcef=${browserId.jbcef} cef=${browserId.cef} native_id=${browserId.nativeId} jbcef_module=$JCEF_UI_MODULE cef_module=$JCEF_LIBRARIES_MODULE")
                var finished = 0
                for ((index, case) in cases.withIndex()) {
                    if (index > 0) {
                        val previousStamp = currentStamp
                        // Maintained Driver write action, then commit/save. No preview reload, no forced renderer or DOM mutation.
                        val nextSource = String(bytes(case), StandardCharsets.UTF_8)
                        withWriteAction { document.setText(nextSource) }
                        withContext(OnDispatcher.EDT) {
                            psi.commitDocument(document)
                            docManager.saveDocument(document)
                        }
                        currentStamp = stamp()
                        check(currentStamp != previousStamp)
                    }
                    assertSource(case)
                    check(browserIdentity(this, browserUi) == browserId) { "Bundle browser changed; reuse not established" }
                    val bounds = withContext(OnDispatcher.EDT) {
                        Rectangle(browserUi.component.getLocationOnScreen(), browserUi.component.getBounds().size)
                    }
                    check(bounds.width > 0 && bounds.height > 0)
                    val caseDir = Files.createDirectory(output.resolve(case.id))
                    Files.writeString(caseDir.resolve("preflight.txt"), "source_sha=${case.sha}\nstamp=$currentStamp\nsource_exact=true\nsaved_exact=true\nsame_bundled_editor=true\nsame_browser=true\neditor=$selectedId\ndocument=$docId\npanel=${browserId.panel}\njbcef=${browserId.jbcef}\ncef=${browserId.cef}\nnative_id=${browserId.nativeId}\nbounds=$bounds\n", StandardCharsets.UTF_8)
                    var count = 0
                    var first = "NOT_OBSERVED"
                    var last = "NOT_OBSERVED"
                    val originalStart = System.nanoTime()
                    event("case=${case.id} original_wait=STARTED")
                    try {
                        waitFor(
                            message = "Bundled Preview Mermaid SVG rendered for: " + case.id,
                            timeout = 25.seconds,
                            getter = {
                                browserUi.callJs(if (case.id == minimal.id) minimalProbe() else sizedProbe()).also {
                                    if (count == 0) first = it
                                    last = it
                                    count++
                                }
                            },
                            checker = { if (case.id == minimal.id) it.startsWith("schema=markflow-reference-mermaid-svg-dom-geometry/v1\n") else it.startsWith("MERMAID_SVG_READY:") },
                        )
                    } catch (failure: WaitForException) {
                        // Do not confuse a nested Driver document-loaded timeout with the original SVG readiness test.
                        if (failure.timeout != 25.seconds || !failure.errorMessage.startsWith("Failed: Bundled Preview Mermaid SVG rendered for: ${case.id}. Actual: ")) throw failure
                        Files.writeString(caseDir.resolve("original-timeout.txt"), "original_wait=FAIL\n${failure.errorMessage}\npoll_count=$count\nelapsed_ns=${System.nanoTime()-originalStart}\nfirst=$first\nlast=$last\n", StandardCharsets.UTF_8)
                        event("case=${case.id} original_wait=FAIL_OUTER_TIMEOUT poll_count=$count")
                        captureLocalViewport(caseDir, bounds, failure)
                        result = "OUTER_TIMEOUT:${case.id}"
                        break
                    }
                    Files.writeString(caseDir.resolve("original-pass.txt"), "original_wait=PASS\npoll_count=$count\nelapsed_ns=${System.nanoTime()-originalStart}\nfirst=$first\nlast=$last\n", StandardCharsets.UTF_8)
                    event("case=${case.id} original_wait=PASS poll_count=$count")
                    // One supplemental actual DOM read after original success only; cannot redefine the original oracle.
                    val proof = browserUi.callJs(strongDomProbe())
                    Files.writeString(caseDir.resolve("post-pass-dom.txt"), proof + "\n", StandardCharsets.UTF_8)
                    assertSource(case)
                    check(stamp() == currentStamp && browserIdentity(this, browserUi) == browserId)
                    val fields = strictFields(proof)
                    if (!strongProofMatches(case, fields)) {
                        event("case=${case.id} supplemental_source_proof=DISAGREEMENT original_wait=PASS")
                        result = "SOURCE_PROOF_DISAGREEMENT:${case.id}"
                        break
                    }
                    event("case=${case.id} supplemental_source_proof=PASS same_browser=true same_document=true")
                    finished++
                }
                if (finished == cases.size) result = "ALL_OBSERVED_PASS"
                check(result != "NOT_REACHED")
                event("arm_observation=$result finished_cases=$finished expected_cases=${cases.size}")
            }
            event("ide_close=RETURNED")
        } finally {
            sandbox.toFile().deleteRecursively()
        }
        return result
    }

    private fun browserIdentity(driver: Driver, ui: JCefUI): BrowserIdentity? = driver.withContext(OnDispatcher.EDT) {
        val panel = ui.component
        if (!panel.isShowing()) return@withContext null
        check(ref(panel).startsWith("$panelClass:"))
        val rawBrowser = cast(panel, ResearchJComponent::class).getClientProperty("JBCefBrowser.instance") ?: return@withContext null
        // Pinned DriverImpl propagates the calling Ref's pluginId to returned proxies.
        // Rebind the same Ref through public Driver.cast at each real module boundary.
        val browser = cast(rawBrowser, ResearchJbcefBrowser::class)
        check((browser as RefWrapper).getRefPluginId() == JCEF_UI_MODULE && browser.getRef() == (rawBrowser as RefWrapper).getRef())
        if (!browser.isCefBrowserCreated() || browser.isDisposed()) return@withContext null
        val rawCef = browser.getCefBrowser()
        val cef = cast(rawCef, ResearchCefBrowser::class)
        check((cef as RefWrapper).getRefPluginId() == JCEF_LIBRARIES_MODULE && cef.getRef() == (rawCef as RefWrapper).getRef())
        if (cef.isClosed() || cef.isClosing() || cef.getIdentifier() <= 0) return@withContext null
        check(browser.isOffScreenRendering() && utility(ResearchCefApp::class).isRemoteEnabled())
        BrowserIdentity(ref(panel), ref(browser), ref(cef), cef.getIdentifier())
    }

    private fun captureLocalViewport(dir: Path, bounds: Rectangle, original: Throwable) {
        // No Driver/EDT/JMX/DOM access after the original deadline; local optional pixel evidence only.
        if (Thread.currentThread().isInterrupted) return
        fun unavailable(failure: Exception) {
            if (failure is ClosedByInterruptException || failure is CancellationException || Thread.currentThread().isInterrupted) {
                if (failure !== original) failure.addSuppressed(original)
                throw failure
            }
            if (failure !== original) original.addSuppressed(failure)
            Files.writeString(dir.resolve("viewport-unavailable.txt"), failure.toString())
        }
        try {
            require(bounds.width in 1..4096 && bounds.height in 1..4096 && bounds.width.toLong() * bounds.height <= 4_194_304L)
            val image = Robot().createScreenCapture(bounds)
            check(image.width == bounds.width && image.height == bounds.height)
            val pending = dir.resolve("last-known-viewport.pending.png")
            check(ImageIO.write(image, "png", pending.toFile()))
            Files.move(pending, dir.resolve("last-known-viewport.png"), StandardCopyOption.ATOMIC_MOVE)
        } catch (failure: IOException) {
            unavailable(failure)
        } catch (failure: AWTException) {
            unavailable(failure)
        } catch (failure: RuntimeException) {
            unavailable(failure)
        }
    }

    private fun strictFields(raw: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        for (line in raw.lineSequence().filter { it.isNotEmpty() }) {
            val first = line.indexOf('=')
            check(first > 0 && result.put(line.substring(0, first), line.substring(first + 1)) == null)
        }
        return result
    }
    private fun strongProofMatches(case: Case, fields: Map<String, String>): Boolean =
        fields["schema"] == "markflow-reference-750-dom/v1" &&
            fields["heading"] == case.heading && fields["heading_count"] == "1" &&
            fields["sized_svg_count"] == "1" && fields["document_ready_state"] == "complete" &&
            fields["error_count"] == "0" && fields[case.labels] == "true"

    private fun minimalProbe(): String {
        val sourceLabel = "Rendered correctly?"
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


    private fun sizedProbe(): String = """
        (() => {
          const svgs = Array.from(document.querySelectorAll('svg'));
          const sized = svgs.filter(svg => {
            const r = svg.getBoundingClientRect();
            return r.width > 40 && r.height > 40;
          });
          return sized.length > 0 ? 'MERMAID_SVG_READY:' + sized.length : 'WAITING:' + svgs.length;
        })()
    """.trimIndent()

    private fun strongDomProbe(): String = """
        (() => {
          const excluded = 'style,script,defs,metadata,title,desc,symbol,clipPath,mask,pattern,marker';
          function rendered(element) {
            if (!element || !element.isConnected || element.closest(excluded)) return false;
            for (let current = element; current; current = current.parentElement) {
              const css = getComputedStyle(current);
              if (css.display === 'none' || css.visibility === 'hidden' ||
                  css.visibility === 'collapse' || Number(css.opacity) === 0) return false;
            }
            const r = element.getBoundingClientRect();
            return Number.isFinite(r.width) && Number.isFinite(r.height) && r.width > 0 && r.height > 0;
          }
          function visibleLabels(element) {
            const labels = new Set();
            if (!rendered(element)) return [];
            const walker = document.createTreeWalker(element, NodeFilter.SHOW_TEXT);
            for (let node = walker.nextNode(); node; node = walker.nextNode()) {
              if (!rendered(node.parentElement)) continue;
              const value = (node.nodeValue || '').trim().replace(/\s+/g, ' ');
              if (value && value.length <= 256) labels.add(value);
            }
            return Array.from(labels);
          }
          const svgs = Array.from(document.querySelectorAll('svg'));
          const sized = svgs.filter(svg => {
            const r = svg.getBoundingClientRect();
            return rendered(svg) && r.width > 40 && r.height > 40;
          });
          const labels = sized.map(svg => Array.from(new Set(
            Array.from(svg.querySelectorAll('text,foreignObject,foreignobject')).flatMap(visibleLabels))));
          const hasLabels = required => labels.some(values => required.every(value => values.includes(value)));
          const headings = Array.from(document.querySelectorAll('h1')).filter(rendered);
          // These are observations only, not a claim of extension readiness.
          // Mermaid may replace a source container with SVG; report what exists.
          const sourceHosts = Array.from(document.querySelectorAll('[md-src-pos]')).slice(0, 50);
          const diagramHosts = Array.from(document.querySelectorAll(
            'pre,code,[class*=mermaid],[id*=mermaid],[data-mermaid],[data-diagram]')).slice(0, 30);
          const describe = element => ({tag: element.tagName, source:element.getAttribute('md-src-pos'),
            class:String(element.getAttribute('class')||'').slice(0,120), visible:rendered(element),
            text:visibleLabels(element).slice(0,25)});
          return [
            'schema=markflow-reference-750-dom/v1',
            'document_ready_state=' + document.readyState,
            'heading_count=' + headings.length,
            'heading=' + (headings.length === 1 ? visibleLabels(headings[0]).join(' ') : 'NOT_UNIQUE'),
            'heading_source_pos=' + (headings.length === 1 ? headings[0].getAttribute('md-src-pos') : 'NONE'),
            'svg_count=' + svgs.length,
            'sized_svg_count=' + sized.length,
            'svg_labels=' + JSON.stringify(labels),
            'minimal_labels_exact=' + hasLabels(['Rendered correctly?','Mermaid is working']),
            'sequence_labels_exact=' + hasLabels(['User','Editor','Parser','IntelliJ Backend']),
            'error_count=' + Array.from(document.querySelectorAll('.error-text')).filter(rendered).length,
            'class_labels_exact=' + hasLabels(['MarkFlowEditor','WebviewBridge','MarkdownParser']),
            'state_labels_exact=' + hasLabels(['Booting','Ready','Editing','Syncing','Disposed']),
            'svg_bounds=' + JSON.stringify(sized.map(svg => {
              const r = svg.getBoundingClientRect(); return [r.width,r.height];
            })),
            'source_hosts=' + JSON.stringify(sourceHosts.map(describe)),
            'diagram_hosts=' + JSON.stringify(diagramHosts.map(describe)),
            'mermaid_global_type=' + typeof window.mermaid,
            'script_src_count=' + document.querySelectorAll('script[src]').length
          ].join('\n');
        })()
    """.trimIndent()

}

@Remote("com.intellij.openapi.fileEditor.FileEditorManager")
private interface ResearchFileEditorManager { fun getSelectedEditor(file: VirtualFile): ResearchFileEditor? }
@Remote("com.intellij.openapi.fileEditor.FileEditor")
private interface ResearchFileEditor
@Remote("com.intellij.openapi.fileEditor.TextEditor")
private interface ResearchTextEditor { fun getEditor(): com.intellij.driver.sdk.Editor }
@Remote("com.intellij.openapi.editor.Document")
private interface ResearchDocumentStamp { fun getModificationStamp(): Long }
@Remote("com.intellij.openapi.fileEditor.FileDocumentManager")
private interface ResearchFileDocumentManager {
    fun saveDocument(document: Document)
    fun isDocumentUnsaved(document: Document): Boolean
}
@Remote("com.intellij.psi.PsiDocumentManager")
private interface ResearchPsiDocumentManager {
    fun getInstance(project: com.intellij.driver.sdk.Project): ResearchPsiDocumentManager
    fun commitDocument(document: Document)
}
@Remote("java.lang.ProcessHandle")
private interface ResearchProcessHandle {
    fun current(): ResearchProcessHandle
    fun pid(): Long
}
@Remote("javax.swing.JComponent")
private interface ResearchJComponent { fun getClientProperty(key: String): ResearchJbcefBrowser? }
@Remote(value = "com.intellij.ui.jcef.JBCefBrowserBase", plugin = JCEF_UI_MODULE)
private interface ResearchJbcefBrowser {
    fun getCefBrowser(): ResearchCefBrowser
    fun isCefBrowserCreated(): Boolean
    fun isDisposed(): Boolean
    fun isOffScreenRendering(): Boolean
}
@Remote(value = "org.cef.browser.CefBrowser", plugin = JCEF_LIBRARIES_MODULE)
private interface ResearchCefBrowser {
    fun getIdentifier(): Int
    fun isClosed(): Boolean
    fun isClosing(): Boolean
}
@Remote(value = "org.cef.CefApp", plugin = JCEF_LIBRARIES_MODULE)
private interface ResearchCefApp { fun isRemoteEnabled(): Boolean }
