package com.algorist.markflow.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.client.service
import com.intellij.driver.model.LockSemantics
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.DumbService
import com.intellij.driver.sdk.Module
import com.intellij.driver.sdk.OrderEntry
import com.intellij.driver.sdk.Project
import com.intellij.driver.sdk.VirtualFile
import com.intellij.driver.sdk.getModules
import com.intellij.driver.sdk.getOpenProjects
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/**
 * #669 evidence-only comparison. Change only the fresh fixture's project
 * metadata, not IDE indexing switches, production code, or wait policy.
 * Compare separate targeted runs with identical source, package and payload.
 */
internal class SdkFixtureDiagnostic private constructor(
    private val mode: String,
    private val root: Path,
    private val output: Path,
    private val sourceHead: String,
    private val pluginSha: String,
    private val caseIds: List<String>,
    private val payload: Map<String, String>,
) {
    companion object {
        private val requiredCases = listOf(
            "md-atx-headings-h1-h6", "md-local-image", "mermaid-flowchart-minimal",
        )
        private const val moduleName = "markflow-sdk-free"
        private const val schema = "markflow-sdk-fixture-diagnostic/v1"

        private fun validScope(mode: String, contract: String, explicitIds: String?, ids: List<String>,
                               conflicting: Boolean): Boolean =
            mode in setOf("baseline", "sdk-free") && contract == "capture" &&
                explicitIds != null && !conflicting && ids == requiredCases

        fun mode(contract: String, explicitIds: String?, ids: List<String>, conflicting: Boolean): String? {
            val mode = System.getProperty("markflow.differential.sdkFixture") ?: return null
            require(validScope(mode, contract, explicitIds, ids, conflicting)) {
                "SDK fixture diagnostic requires the exact ordered heading/local-image/Mermaid cohort"
            }
            return mode
        }

        private fun requiredFiles(ids: List<String>): List<String> =
            ids.map { "$it.md" } + listOf("visual-proof.png", "images/example.png")

        fun prepare(
            mode: String, project: Path, output: Path, plugin: Path, sourceHead: String, ids: List<String>,
        ): SdkFixtureDiagnostic {
            val root = project.toRealPath()
            // Never overwrite imported or committed project state.
            check(Files.notExists(root.resolve(".idea")) &&
                Files.notExists(root.resolve("$moduleName.iml"))) {
                "SDK fixture experiment requires an unconfigured fresh Markdown directory"
            }
            val payload = Files.walk(root).use { paths ->
                paths.sorted().toList().onEach { path ->
                    check(!Files.isSymbolicLink(path) && path.toRealPath().startsWith(root))
                }.filter { Files.isRegularFile(it) }.associate { path ->
                    root.relativize(path).toString() to sha(path)
                }
            }
            check(requiredFiles(ids).all(payload::containsKey)) { "Fixture payload is incomplete" }
            val pluginSha = sha(plugin)
            if (mode == "sdk-free") {
                // Existing .idea project rather than Java source auto-import.
                val idea = Files.createDirectory(root.resolve(".idea"))
                val dollar = '$'
                Files.writeString(idea.resolve("modules.xml"), """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <project version="4">
                      <component name="ProjectModuleManager">
                        <modules>
                          <module fileurl="file://${dollar}PROJECT_DIR${dollar}/$moduleName.iml"
                                  filepath="${dollar}PROJECT_DIR${dollar}/$moduleName.iml" />
                        </modules>
                      </component>
                    </project>
                """.trimIndent() + "\n", StandardCharsets.UTF_8)
                Files.writeString(idea.resolve("misc.xml"), """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <project version="4">
                      <component name="ProjectRootManager" version="2" />
                    </project>
                """.trimIndent() + "\n", StandardCharsets.UTF_8)
                Files.writeString(root.resolve("$moduleName.iml"), """
                    <?xml version="1.0" encoding="UTF-8"?>
                    <module type="GENERAL_MODULE" version="4">
                      <component name="NewModuleRootManager">
                        <content url="file://${dollar}MODULE_DIR${dollar}" />
                        <orderEntry type="sourceFolder" forTests="false" />
                      </component>
                    </module>
                """.trimIndent() + "\n", StandardCharsets.UTF_8)
            }
            verifyNegativeControls()
            return SdkFixtureDiagnostic(mode, root, output, sourceHead, pluginSha, ids, payload)
        }

        private fun sha(path: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count == -1) break
                    digest.update(buffer, 0, count)
                }
            }
            return HexFormat.of().formatHex(digest.digest())
        }

        private data class Model(
            val exactProject: Boolean,
            val smart: Boolean,
            val exactRoot: Boolean,
            val requiredFilesInContent: Boolean,
            val projectSdk: Boolean,
            val projectSdkNamed: Boolean,
            val moduleSdk: Boolean,
            val moduleInheritsSdk: Boolean,
            val orderEntries: Int,
            val expectedModule: Boolean,
            val generalModule: Boolean,
        )

        private fun accepts(mode: String, model: Model): Boolean =
            model.exactProject && model.smart && model.exactRoot && model.requiredFilesInContent &&
                when (mode) {
                    "baseline" -> model.projectSdk && model.projectSdkNamed && model.moduleSdk
                    "sdk-free" -> !model.projectSdk && !model.projectSdkNamed && !model.moduleSdk &&
                        !model.moduleInheritsSdk && model.orderEntries == 1 &&
                        model.expectedModule && model.generalModule
                    else -> false
                }

        private fun verifyNegativeControls() {
            val explicitIds = requiredCases.joinToString(",")
            check(validScope("baseline", "capture", explicitIds, requiredCases, false))
            check(validScope("sdk-free", "capture", explicitIds, requiredCases, false))
            check(!validScope("off", "capture", explicitIds, requiredCases, false))
            check(!validScope("sdk-free", "acceptance", explicitIds, requiredCases, false))
            check(!validScope("sdk-free", "controlled-capture", explicitIds, requiredCases, false))
            check(!validScope("sdk-free", "capture", null, requiredCases, false))
            check(!validScope("sdk-free", "capture", explicitIds, requiredCases.reversed(), false))
            check(!validScope("sdk-free", "capture", explicitIds, requiredCases, true))
            val valid = Model(true, true, true, true, false, false, false, false, 1, true, true)
            check(accepts("sdk-free", valid))
            check(!accepts("baseline", valid))
            val baseline = valid.copy(projectSdk = true, projectSdkNamed = true, moduleSdk = true,
                moduleInheritsSdk = true, orderEntries = 2, expectedModule = false, generalModule = false)
            check(accepts("baseline", baseline))
            check(!accepts("sdk-free", baseline))
            for (invalid in listOf(
                valid.copy(exactProject = false), valid.copy(smart = false),
                valid.copy(exactRoot = false), valid.copy(requiredFilesInContent = false),
                valid.copy(projectSdk = true), valid.copy(projectSdkNamed = true),
                valid.copy(moduleSdk = true), valid.copy(moduleInheritsSdk = true),
                valid.copy(orderEntries = 2), valid.copy(expectedModule = false),
                valid.copy(generalModule = false),
            )) check(!accepts("sdk-free", invalid))
        }
    }

    fun verify(driver: Driver, phase: String) {
        require(phase == "ready" || phase == "complete")
        val unchanged = payload.all { (relative, digest) ->
            val file = root.resolve(relative)
            Files.isRegularFile(file) && !Files.isSymbolicLink(file) &&
                file.toRealPath().startsWith(root) && sha(file) == digest
        }
        val model = driver.withContext(OnDispatcher.EDT, semantics = LockSemantics.READ_ACTION) {
            val project = driver.getOpenProjects().single()
            val roots = driver.utility(SdkFixtureProjectRootManager::class).getInstance(project)
            val module = driver.getModules(project).single()
            val moduleRoots = driver.utility(SdkFixtureModuleRootManager::class).getInstance(module)
            val content = moduleRoots.getContentRoots().single()
            val index = driver.utility(SdkFixtureFileIndex::class).getInstance(project)
            Model(
                exactProject = project.isOpen() && project.isInitialized() &&
                    Path.of(project.getBasePath()).toRealPath() == root,
                smart = !driver.service<DumbService>(project).isDumb(),
                exactRoot = Path.of(content.getPath()).toRealPath() == root &&
                    roots.getContentRoots().map { Path.of(it.getPath()).toRealPath() } == listOf(root),
                requiredFilesInContent = requiredFiles(caseIds).all { relative ->
                    content.findFileByRelativePath(relative)?.let(index::isInContent) == true
                },
                projectSdk = roots.getProjectSdk() != null,
                projectSdkNamed = roots.getProjectSdkName() != null,
                moduleSdk = moduleRoots.getSdk() != null,
                moduleInheritsSdk = moduleRoots.isSdkInherited(),
                orderEntries = moduleRoots.getOrderEntries().size,
                expectedModule = module.getName() == moduleName,
                generalModule = driver.utility(SdkFixtureModuleType::class).get(module).getId() == "GENERAL_MODULE",
            )
        }
        val accepted = unchanged && accepts(mode, model)
        val payloadDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
            payload.entries.joinToString("\n") { (relative, digest) -> "$relative\t$digest" }
                .toByteArray(StandardCharsets.UTF_8)
        ))
        Files.writeString(output.resolve("sdk-fixture-$phase.txt"), listOf(
            "schema=$schema", "mode=$mode", "phase=$phase",
            "source_head=$sourceHead", "plugin_sha256=$pluginSha",
            "case_ids=" + caseIds.joinToString(","), "payload_sha256=$payloadDigest",
            "payload_files=${payload.size}", "payload_unchanged=$unchanged",
            "exact_project=${model.exactProject}", "smart=${model.smart}",
            "exact_content_root=${model.exactRoot}", "required_files_in_content=${model.requiredFilesInContent}",
            "project_sdk=${model.projectSdk}", "project_sdk_named=${model.projectSdkNamed}",
            "module_sdk=${model.moduleSdk}", "module_inherits_sdk=${model.moduleInheritsSdk}",
            "order_entries=${model.orderEntries}", "expected_module=${model.expectedModule}",
            "general_module=${model.generalModule}", "negative_controls=PASS",
            "result=" + if (accepted) "PASS" else "FAIL",
        ).joinToString("\n", postfix = "\n"), StandardCharsets.UTF_8)
        check(accepted) { "SDK fixture $mode $phase project-model or payload proof failed: $model unchanged=$unchanged" }
    }
}

@Remote("com.intellij.openapi.projectRoots.Sdk")
internal interface SdkFixtureSdk {
    fun getName(): String
}

@Remote("com.intellij.openapi.roots.ProjectRootManager")
internal interface SdkFixtureProjectRootManager {
    fun getInstance(project: Project): SdkFixtureProjectRootManager
    fun getProjectSdk(): SdkFixtureSdk?
    fun getProjectSdkName(): String?
    fun getContentRoots(): Array<VirtualFile>
}

@Remote("com.intellij.openapi.roots.ModuleRootManager")
internal interface SdkFixtureModuleRootManager {
    fun getInstance(module: Module): SdkFixtureModuleRootManager
    fun getSdk(): SdkFixtureSdk?
    fun isSdkInherited(): Boolean
    fun getContentRoots(): Array<VirtualFile>
    fun getOrderEntries(): Array<OrderEntry>
}

@Remote("com.intellij.openapi.roots.ProjectFileIndex")
internal interface SdkFixtureFileIndex {
    fun getInstance(project: Project): SdkFixtureFileIndex
    fun isInContent(file: VirtualFile): Boolean
}

@Remote("com.intellij.openapi.module.ModuleType")
internal interface SdkFixtureModuleType {
    fun get(module: Module): SdkFixtureModuleType
    fun getId(): String
}
