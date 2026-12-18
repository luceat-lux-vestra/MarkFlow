package com.algorist.markflow.e2e

import com.intellij.driver.client.Driver
import com.intellij.driver.client.Remote
import com.intellij.driver.model.LockSemantics
import com.intellij.driver.model.OnDispatcher
import com.intellij.driver.sdk.Module
import com.intellij.driver.sdk.OrderEntry
import com.intellij.driver.sdk.Project
import com.intellij.driver.sdk.VirtualFile
import com.intellij.driver.sdk.getModules
import com.intellij.driver.sdk.getOpenProjects
import com.intellij.driver.client.service
import com.intellij.driver.sdk.DumbService
import java.nio.file.Path

/** Validate the actual project model after the existing readiness barrier, not just the fixture XML. */
internal fun verifyMarkdownFixtureProject(driver: Driver, expectedProject: Path) {
    val mode = markdownFixtureSdkMode()
    val root = expectedProject.toRealPath()
    val model = driver.withContext(OnDispatcher.EDT, semantics = LockSemantics.READ_ACTION) {
        val project = driver.getOpenProjects().single()
        check(project.isOpen() && project.isInitialized() &&
            Path.of(project.getBasePath()).toRealPath() == root) { "Wrong Markdown fixture project" }
        val roots = driver.utility(MarkdownFixtureProjectRootManager::class).getInstance(project)
        val module = driver.getModules(project).single()
        val moduleRoots = driver.utility(MarkdownFixtureModuleRootManager::class).getInstance(module)
        val exactContent = roots.getContentRoots().map { Path.of(it.getPath()).toRealPath() } == listOf(root) &&
            moduleRoots.getContentRoots().map { Path.of(it.getPath()).toRealPath() } == listOf(root)
        val projectSdkName = roots.getProjectSdk()?.getName()
        val projectSdk = projectSdkName != null
        val namedSdk = roots.getProjectSdkName() != null
        val moduleSdkName = moduleRoots.getSdk()?.getName()
        val moduleSdk = moduleSdkName != null
        val inherited = moduleRoots.isSdkInherited()
        val entries = moduleRoots.getOrderEntries().size
        val general = driver.utility(MarkdownFixtureModuleType::class).get(module).getId() == "GENERAL_MODULE"
        val expectedModule = module.getName() == MARKDOWN_FIXTURE_MODULE_NAME
        val smart = !driver.service<DumbService>(project).isDumb()
        check(smart) { "Markdown fixture did not reach Smart Mode after existing readiness" }
        check(exactContent) { "Unexpected Markdown fixture content roots" }
        if (mode == "sdk-free") {
            check(!projectSdk && !namedSdk && !moduleSdk && !inherited &&
                entries == 1 && general && expectedModule) { "SDK-free Markdown fixture model drifted" }
        }
        "smart=true project_sdk=$projectSdk named_sdk=$namedSdk module_sdk=$moduleSdk inherited_sdk=$inherited " +
            "project_sdk_name=${projectSdkName ?: "none"} module_sdk_name=${moduleSdkName ?: "none"} " +
            "order_entries=$entries general_module=$general expected_module=$expectedModule"
    }
    println("MARKFLOW_MARKDOWN_FIXTURE_SDK mode=$mode project=${root.fileName} $model result=PASS")
}

@Remote("com.intellij.openapi.projectRoots.Sdk")
internal interface MarkdownFixtureSdk {
    fun getName(): String
}

@Remote("com.intellij.openapi.roots.ProjectRootManager")
internal interface MarkdownFixtureProjectRootManager {
    fun getInstance(project: Project): MarkdownFixtureProjectRootManager
    fun getProjectSdk(): MarkdownFixtureSdk?
    fun getProjectSdkName(): String?
    fun getContentRoots(): Array<VirtualFile>
}

@Remote("com.intellij.openapi.roots.ModuleRootManager")
internal interface MarkdownFixtureModuleRootManager {
    fun getInstance(module: Module): MarkdownFixtureModuleRootManager
    fun getSdk(): MarkdownFixtureSdk?
    fun isSdkInherited(): Boolean
    fun getContentRoots(): Array<VirtualFile>
    fun getOrderEntries(): Array<OrderEntry>
}

@Remote("com.intellij.openapi.module.ModuleType")
internal interface MarkdownFixtureModuleType {
    fun get(module: Module): MarkdownFixtureModuleType
    fun getId(): String
}
