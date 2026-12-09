package com.algorist.markflow.e2e

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

internal const val MARKDOWN_FIXTURE_MODULE_NAME = "markflow-sdk-free"

internal fun markdownFixtureSdkMode(value: String? = System.getProperty("markflow.starter.fixtureSdkMode")): String =
    (value ?: "sdk-free").also {
        require(it in setOf("baseline", "sdk-free")) { "Unknown Markdown fixture SDK mode: $it" }
    }

/**
 * Disposable Markdown projects do not need a Java SDK. Supply the legitimate
 * directory-based project model instead of auto-importing a Java source project.
 * Do not disable IDEA indexing, change the installed IDE, or alter production code.
 * Baseline mode preserves the original unconfigured directory for comparison.
 */
internal fun prepareMarkdownFixtureProject(project: Path, mode: String = markdownFixtureSdkMode()) {
    val validatedMode = markdownFixtureSdkMode(mode)
    check(!Files.isSymbolicLink(project) && Files.isDirectory(project)) { "Expected a real fixture directory" }
    val root = project.toRealPath()
    check(Files.notExists(root.resolve(".idea"), LinkOption.NOFOLLOW_LINKS) &&
        Files.notExists(root.resolve("$MARKDOWN_FIXTURE_MODULE_NAME.iml"), LinkOption.NOFOLLOW_LINKS)) {
        "Expected a fresh unconfigured Markdown fixture: $root"
    }
    if (validatedMode == "baseline") return
    // Restrict this utility to the disposable Markdown/resource fixtures.
    Files.walk(root).use { paths ->
        paths.forEach { file ->
            check(!Files.isSymbolicLink(file) && file.toRealPath().startsWith(root))
            if (Files.isRegularFile(file)) {
                check(file.fileName.toString().substringAfterLast('.', "").lowercase() in
                    setOf("md", "png", "jpg", "jpeg", "gif", "svg", "webp")) {
                    "Unexpected non-Markdown fixture payload: $file"
                }
            }
        }
    }
    val idea = Files.createDirectory(root.resolve(".idea"))
    val dollar = '$'
    Files.writeString(idea.resolve("modules.xml"), """
        <?xml version="1.0" encoding="UTF-8"?>
        <project version="4">
          <component name="ProjectModuleManager">
            <modules>
              <module fileurl="file://${dollar}PROJECT_DIR${dollar}/$MARKDOWN_FIXTURE_MODULE_NAME.iml"
                      filepath="${dollar}PROJECT_DIR${dollar}/$MARKDOWN_FIXTURE_MODULE_NAME.iml" />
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
    Files.writeString(root.resolve("$MARKDOWN_FIXTURE_MODULE_NAME.iml"), """
        <?xml version="1.0" encoding="UTF-8"?>
        <module type="GENERAL_MODULE" version="4">
          <component name="NewModuleRootManager">
            <content url="file://${dollar}MODULE_DIR${dollar}" />
            <orderEntry type="sourceFolder" forTests="false" />
          </component>
        </module>
    """.trimIndent() + "\n", StandardCharsets.UTF_8)
}

/** Cheap filesystem controls; run inside the existing canonical journey, not a new CI job. */
internal fun checkMarkdownFixtureProjectControls() {
    val sandbox = Files.createTempDirectory("markflow-fixture-controls-")
    try {
        fun fixture(name: String): Path {
            val root = Files.createDirectory(sandbox.resolve(name))
            Files.writeString(root.resolve("README.md"), "# Exact Markdown\n")
            return root
        }
        fun rejects(root: Path, mode: String = "sdk-free") {
            check(runCatching { prepareMarkdownFixtureProject(root, mode) }.isFailure) {
                "Invalid fixture accepted: $root / $mode"
            }
        }
        val sdkFree = fixture("sdk-free")
        val source = Files.readAllBytes(sdkFree.resolve("README.md"))
        val image = Files.createDirectories(sdkFree.resolve("images")).resolve("local.png")
        val imageBytes = byteArrayOf(1, 2, 3)
        Files.write(image, imageBytes)
        prepareMarkdownFixtureProject(sdkFree, "sdk-free")
        check(Files.readAllBytes(sdkFree.resolve("README.md")).contentEquals(source))
        check(Files.readAllBytes(image).contentEquals(imageBytes))
        val module = sdkFree.resolve("$MARKDOWN_FIXTURE_MODULE_NAME.iml")
        val moduleText = Files.readString(module)
        check(moduleText.contains("type=\"GENERAL_MODULE\"") &&
            moduleText.contains("type=\"sourceFolder\"") && !moduleText.contains("inheritedJdk"))
        check(Files.readString(sdkFree.resolve(".idea/modules.xml")).contains(module.fileName.toString()))
        check(!Files.readString(sdkFree.resolve(".idea/misc.xml")).contains("project-jdk"))
        rejects(sdkFree)
        val baseline = fixture("baseline")
        prepareMarkdownFixtureProject(baseline, "baseline")
        check(Files.notExists(baseline.resolve(".idea")) &&
            Files.notExists(baseline.resolve("$MARKDOWN_FIXTURE_MODULE_NAME.iml")))
        check(Files.readAllBytes(baseline.resolve("README.md")).contentEquals(source))
        val badMode = fixture("bad-mode")
        rejects(badMode, "unknown")
        check(Files.notExists(badMode.resolve(".idea")))
        val java = fixture("java")
        Files.writeString(java.resolve("Example.java"), "class Example {}")
        rejects(java)
        check(Files.notExists(java.resolve(".idea")))
        val existing = fixture("existing")
        val metadata = Files.createDirectory(existing.resolve(".idea")).resolve("misc.xml")
        Files.writeString(metadata, "original")
        rejects(existing)
        check(Files.readString(metadata) == "original")
        val linked = fixture("linked")
        // Windows may require privileges for symlink creation; Linux CI must run this control.
        if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            Files.createSymbolicLink(linked.resolve("linked.md"), sdkFree.resolve("README.md"))
            rejects(linked)
            check(Files.notExists(linked.resolve(".idea")))
            val alias = Files.createSymbolicLink(sandbox.resolve("alias"), baseline)
            rejects(alias)
        }
        println("MARKFLOW_MARKDOWN_FIXTURE_CONTROLS result=PASS")
    } finally {
        check(sandbox.toFile().deleteRecursively()) { "Cannot remove fixture controls" }
    }
}
