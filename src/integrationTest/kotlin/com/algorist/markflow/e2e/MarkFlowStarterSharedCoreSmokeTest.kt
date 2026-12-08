package com.algorist.markflow.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.client.service
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.Project
import com.intellij.driver.sdk.ProjectManager
import com.intellij.driver.sdk.singleProject
import com.intellij.driver.sdk.waitFor
import com.intellij.driver.sdk.waitForIndicators
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.minutes

/**
 * #669: share only the compatible no-JCEF Core Smoke lifecycle; Heading Robot is independent.
 * Each proof owns its original fixture copy, source bytes and Editor lifecycle.
 * The original three JUnit methods remain available for explicit targeted diagnostics.
 */
class MarkFlowStarterSharedCoreSmokeTest {
    private data class Claim(
        val id: String,
        val fileName: String,
        val prove: (Driver, Path, String) -> Unit,
    )

    @Test
    fun threeCoreSmokeProofsShareOneIdeAcrossDistinctProjects() {
        val claims = listOf(
            Claim("thematic-break", "THEMATIC-BREAKS.md", MarkFlowStarterSmokeTest()::proveThematicBreakInOpenProject),
            Claim("production-persistence", "README.md", MarkFlowStarterSmokeTest()::provePersistenceInOpenProject),
            Claim("reference-definition", "REFERENCE_DEFINITION.md", MarkFlowStarterSmokeTest()::proveReferenceDefinitionInOpenProject),
        )
        val sandbox = Files.createTempDirectory("markflow-shared-core-smoke-").toRealPath()
        val evidence = Path.of("build/e2e-evidence/core-editing").toAbsolutePath().normalize()
        val timer = StarterLifecycleTimingProbe("shared-core-smoke", evidence)
        val completed = mutableListOf<Pair<String, Long>>()
        var switches = 0
        var launches = 0
        var primary: Throwable? = null
        try {
            Files.createDirectories(evidence)
            Files.deleteIfExists(evidence.resolve("shared-core-result.txt"))
            val projects = claims.associateWith { claim ->
                copyOrdinaryFixture(sandbox.resolve(claim.id))
            }
            check(projects.values.toSet().size == claims.size)
            prepareThematicFixture(projects.getValue(claims.first()))
            val sources = claims.associateWith { claim ->
                Files.readString(projects.getValue(claim).resolve(claim.fileName))
            }
            timer.begin()
            launches++
            // The three proofs now share one process deadline. Use the existing bounded
            // Manifest's 12-minute budget, leaving headroom under the unchanged 24-minute
            // Gradle command limit. Isolated diagnostics retain Starter's 10-minute default.
            runOrdinarySession(
                "markflow-shared-core-smoke",
                projects.getValue(claims.first()),
                runTimeout = 12.minutes,
            ) {
                waitForIndicators(5.minutes)
                timer.ideReady()
                val baselineTheme = MarkFlowIdeDriver(this).ideThemeId()
                var previous = singleProject()
                for ((index, claim) in claims.withIndex()) {
                    val project = projects.getValue(claim)
                    if (index > 0) {
                        val switchStart = System.nanoTime()
                        // Never mutate the application-wide project-opening preference:
                        // its effective value cannot distinguish unset from explicit Ask.
                        // Open the next fixture in this IDE, then close the old project.
                        // On open failure, preserve that failure and let the owner tear down.
                        val opened = checkNotNull(
                            utility(CoreProjectUtilRemote::class).openOrImport(project.toString(), null, true),
                        ) { "Cannot open Core Smoke fixture in current IDE: " + claim.id }
                        check(Path.of(opened.getBasePath()).toAbsolutePath().normalize() == project) {
                            "Unexpected newly opened Core Smoke fixture: " + claim.id
                        }
                        val manager = service<CoreProjectManagerRemote>()
                        val previousProject = previous
                        val previousState = cast(previousProject, CoreProjectStateRemote::class)
                        check(withContext(OnDispatcher.EDT) { manager.closeAndDispose(previousProject) }) {
                            "Cannot close and dispose previous Core Smoke project: " + claim.id
                        }
                        check(withContext(OnDispatcher.EDT) { previousState.isDisposed() }) {
                            "Previous Core Smoke project was not disposed: " + claim.id
                        }
                        waitFor(
                            message = "previous Core Smoke project closes and next fixture becomes sole open project",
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
                        println("MARKFLOW_CORE_SWITCH claim=${claim.id} elapsed_ms=${(System.nanoTime() - switchStart) / 1_000_000}")
                    }
                    check(Path.of(previous.getBasePath()).toAbsolutePath().normalize() == project) {
                        "Wrong project for Core Smoke proof: " + claim.id
                    }
                    val markFlow = MarkFlowIdeDriver(this)
                    check(markFlow.ideThemeId() == baselineTheme) {
                        "Core Smoke proof inherited a changed IDE theme: " + claim.id
                    }
                    val file = project.resolve(claim.fileName)
                    val start = System.nanoTime()
                    println("MARKFLOW_CORE_CLAIM claim=${claim.id} phase=begin")
                    // The original body proves exact source, actual native actions and file reopen.
                    // It closes its retained Editor and proves disposal before returning.
                    claim.prove(this, file, sources.getValue(claim))
                    check(markFlow.ideThemeId() == baselineTheme) {
                        "Core Smoke proof did not restore the IDE theme: " + claim.id
                    }
                    val elapsed = (System.nanoTime() - start) / 1_000_000
                    completed.add(claim.id to elapsed)
                    println("MARKFLOW_CORE_CLAIM claim=${claim.id} phase=body-complete elapsed_ms=$elapsed")
                }
                check(completed.map { it.first } == claims.map { it.id })
                check(switches == claims.size - 1)
                timer.scenarioComplete()
            }
            timer.success()
            // Do not publish a complete cohort result before the session owner returns.
            val fields = listOf(
                "schema=markflow-starter-shared-core/v1",
                "source_head=${System.getenv("STARTER_SOURCE_SHA") ?: "UNKNOWN"}",
                "plugin_sha256=${System.getenv("E2E_PLUGIN_SHA256") ?: "UNKNOWN"}",
                "ide_launch_requests=$launches",
                "project_switches=$switches",
                "session_returned=true",
            ) + completed.map { (id, elapsed) -> "claim=$id elapsed_ms=$elapsed" }
            Files.writeString(evidence.resolve("shared-core-result.txt"), fields.joinToString("\n", postfix = "\n"))
        } catch (failure: Throwable) {
            primary = failure
            throw failure
        } finally {
            timer.report()
            if (!sandbox.toFile().deleteRecursively()) {
                val cleanup = IllegalStateException("Cannot clean disposable Core Smoke fixture projects")
                primary?.addSuppressed(cleanup) ?: throw cleanup
            }
        }
    }
}

@Remote("com.intellij.ide.impl.ProjectUtil")
private interface CoreProjectUtilRemote {
    fun openOrImport(path: String, projectToClose: Project?, forceOpenInNewFrame: Boolean): Project?
}

@Remote("com.intellij.openapi.project.ProjectManager")
private interface CoreProjectManagerRemote {
    fun closeAndDispose(project: Project): Boolean
}

@Remote("com.intellij.openapi.project.Project")
private interface CoreProjectStateRemote {
    fun isDisposed(): Boolean
}
