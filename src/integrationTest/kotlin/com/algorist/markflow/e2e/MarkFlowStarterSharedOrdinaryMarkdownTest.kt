package com.algorist.markflow.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.client.service
import com.intellij.driver.sdk.Project
import com.intellij.driver.sdk.ProjectManager
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForIndicators
import com.intellij.ide.starter.driver.engine.runIdeWithDriver
import com.intellij.ide.starter.plugins.PluginConfigurator
import com.intellij.ide.starter.runner.Starter
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/**
 * #669: share only the compatible no-JCEF ordinary Markdown IDE lifecycle.
 * Each proof owns its original fixture copy, source bytes and Editor lifecycle.
 * Individual test classes remain available for explicit targeted diagnostics.
 */
class MarkFlowStarterSharedOrdinaryMarkdownTest {
    private data class Claim(
        val id: String,
        val fileName: String,
        val prove: (Driver, Path, String) -> Unit,
    )

    @Test
    fun fourOrdinaryMarkdownProofsShareOneIdeAcrossDistinctProjects() {
        val claims = listOf(
            Claim("hard-line-break", "HARD-LINE-BREAK.md", MarkFlowStarterHardLineBreakTest()::proveInOpenProject),
            Claim("list-indent", "LIST-INDENT.md", MarkFlowStarterListIndentTest()::proveInOpenProject),
            Claim("table", "README.md", MarkFlowStarterTableTest()::proveInOpenProject),
            Claim("task-list", "TASKS.md", MarkFlowStarterTaskListTest()::proveInOpenProject),
        )
        val sandbox = Files.createTempDirectory("markflow-shared-ordinary-").toRealPath()
        val evidence = Path.of("build/e2e-evidence/ordinary-markdown").toAbsolutePath().normalize()
        val timer = StarterLifecycleTimingProbe("shared-ordinary-markdown", evidence)
        val completed = mutableListOf<Pair<String, Long>>()
        var switches = 0
        var launches = 0
        var primary: Throwable? = null
        try {
            Files.createDirectories(evidence)
            Files.deleteIfExists(evidence.resolve("shared-result.txt"))
            val projects = claims.associateWith { claim ->
                copyOrdinaryFixture(sandbox.resolve(claim.id))
            }
            check(projects.values.toSet().size == claims.size)
            val sources = claims.associateWith { claim ->
                Files.readString(projects.getValue(claim).resolve(claim.fileName))
            }
            timer.begin()
            launches++
            // The four proofs now share one process deadline. Use the existing bounded
            // Manifest's 12-minute budget, leaving headroom under the unchanged 24-minute
            // Gradle command limit. Isolated diagnostics retain Starter's 10-minute default.
            runOrdinarySession(
                "markflow-shared-ordinary-markdown",
                projects.getValue(claims.first()),
                runTimeout = 12.minutes,
            ) {
                waitForIndicators(5.minutes)
                timer.ideReady()
                val baselineTheme = MarkFlowIdeDriver(this).isIdeThemeDark()
                var previous = singleProject()
                for (index in claims.indices) {
                    val claim = claims[index]
                    val project = projects.getValue(claim)
                    if (index > 0) {
                        val switchStart = System.nanoTime()
                        service<OrdinaryGeneralSettingsRemote>().setConfirmOpenNewProject(OPEN_PROJECT_SAME_WINDOW)
                        val opened = utility(OrdinaryProjectUtilRemote::class).openOrImport(
                            project.toString(), previous, false,
                        )
                        checkNotNull(opened) { "Cannot open ordinary fixture: " + claim.id }
                        waitFor(
                            message = "previous ordinary project closes and next fixture becomes sole open project",
                            timeout = 2.minutes,
                            getter = {
                                service<ProjectManager>().getOpenProjects().map {
                                    Path.of(it.getBasePath()).toAbsolutePath().normalize()
                                }
                            },
                            checker = { it == listOf(project) },
                        )
                        previous = singleProject()
                        switches++
                        waitForIndicators(5.minutes)
                        println("MARKFLOW_ORDINARY_SWITCH claim=${claim.id} elapsed_ms=${(System.nanoTime() - switchStart) / 1_000_000}")
                    }
                    verifyMarkdownFixtureProject(this, project)
                    check(Path.of(previous.getBasePath()).toAbsolutePath().normalize() == project) {
                        "Wrong project for ordinary proof: " + claim.id
                    }
                    val markFlow = MarkFlowIdeDriver(this)
                    check(markFlow.isIdeThemeDark() == baselineTheme) {
                        "Ordinary proof inherited a changed IDE theme: " + claim.id
                    }
                    val file = project.resolve(claim.fileName)
                    val start = System.nanoTime()
                    println("MARKFLOW_ORDINARY_CLAIM claim=${claim.id} phase=begin")
                    // The original body proves exact source, actual native actions and file reopen.
                    // It closes its retained Editor and proves disposal before returning.
                    claim.prove(this, file, sources.getValue(claim))
                    check(markFlow.isIdeThemeDark() == baselineTheme) {
                        "Ordinary proof did not restore the IDE theme: " + claim.id
                    }
                    val elapsed = (System.nanoTime() - start) / 1_000_000
                    completed.add(claim.id to elapsed)
                    println("MARKFLOW_ORDINARY_CLAIM claim=${claim.id} phase=body-complete elapsed_ms=$elapsed")
                }
                check(completed.map { it.first } == claims.map { it.id })
                check(switches == claims.size - 1)
                timer.scenarioComplete()
            }
            timer.success()
            // Do not publish a complete cohort result before the session owner returns.
            val fields = listOf(
                "schema=markflow-starter-shared-ordinary/v1",
                "source_head=${System.getenv("STARTER_SOURCE_SHA") ?: "UNKNOWN"}",
                "plugin_sha256=${System.getenv("E2E_PLUGIN_SHA256") ?: "UNKNOWN"}",
                "ide_launch_requests=$launches",
                "project_switches=$switches",
                "session_returned=true",
            ) + completed.map { "claim=${it.first} elapsed_ms=${it.second}" }
            Files.writeString(evidence.resolve("shared-result.txt"), fields.joinToString("\n", postfix = "\n"))
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            timer.report()
            if (!sandbox.toFile().deleteRecursively()) {
                val cleanup = IllegalStateException("Cannot clean disposable ordinary fixture projects")
                primary?.addSuppressed(cleanup) ?: throw cleanup
            }
        }
    }
}

internal fun copyOrdinaryFixture(destination: Path): Path {
    val fixture = Path.of("src/integrationTest/resources/projects/markdown-smoke").toAbsolutePath().normalize()
    check(fixture.toFile().copyRecursively(destination.toFile(), overwrite = false)) {
        "Cannot copy ordinary Markdown fixture: $destination"
    }
    prepareMarkdownFixtureProject(destination)
    return destination.toRealPath()
}

internal fun runIsolatedOrdinaryProof(
    name: String,
    fileName: String,
    proof: (Driver, Path, String) -> Unit,
) {
    val sandbox = Files.createTempDirectory("markflow-ordinary-diagnostic-")
    try {
        val project = copyOrdinaryFixture(sandbox.resolve("project"))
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

/** One launch owner for both canonical and deliberately isolated diagnostic proofs. */
internal fun runOrdinarySession(
    name: String,
    project: Path,
    runTimeout: Duration = 10.minutes,
    body: Driver.() -> Unit,
) {
    val plugin = System.getProperty("path.to.build.plugin")
        ?.takeIf(String::isNotBlank)?.let(Path::of)
        ?: error("path.to.build.plugin is required by the Starter/Driver integration-test task")
    val version = System.getProperty("markflow.test.platformVersion")
        ?.trim()?.takeIf(String::isNotEmpty)
        ?: error("markflow.test.platformVersion must be supplied by the Gradle integrationTest task")
    Starter.newContext(
        testName = name,
        testCase = starterTestCase(version, project),
    ).apply {
        PluginConfigurator(this).installPluginFromPath(plugin)
    }.applyVMOptionsPatch {
        addSystemProperty("ide.browser.jcef.enabled", false)
        addSystemProperty("ide.browser.jcef.testMode.enabled", true)
        addSystemProperty("idea.trust.all.projects", true)
        addSystemProperty("jb.consents.confirmation.enabled", false)
    }.runIdeWithDriver(runTimeout = runTimeout).useDriverAndCloseIde {
        body(this)
    }
}

@Remote("com.intellij.ide.impl.ProjectUtil")
private interface OrdinaryProjectUtilRemote {
    fun openOrImport(path: String, projectToClose: Project?, forceOpenInNewFrame: Boolean): Project?
}

@Remote("com.intellij.ide.GeneralSettings")
private interface OrdinaryGeneralSettingsRemote {
    fun setConfirmOpenNewProject(mode: Int)
}

private const val OPEN_PROJECT_SAME_WINDOW = 1
