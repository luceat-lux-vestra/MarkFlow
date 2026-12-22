import org.jetbrains.changelog.Changelog
import org.jetbrains.changelog.markdownToHTML
import org.jetbrains.intellij.platform.gradle.IntelliJPlatformType
import org.jetbrains.intellij.platform.gradle.TestFrameworkType
import org.jetbrains.intellij.platform.gradle.tasks.PrepareSandboxTask
import org.jetbrains.intellij.platform.gradle.tasks.InitializeIntelliJPlatformPluginTask
import org.jetbrains.intellij.platform.gradle.tasks.PatchPluginXmlTask
import java.util.zip.ZipFile
import java.io.InputStream
import org.gradle.api.tasks.Sync
import org.gradle.api.tasks.compile.JavaCompile
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.DataInputStream
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.bundling.Zip
import org.gradle.language.jvm.tasks.ProcessResources
import org.gradle.process.JavaForkOptions
import java.security.MessageDigest
import groovy.json.JsonSlurper
import java.net.URI

import org.apache.tools.ant.taskdefs.condition.Os
import java.io.File

plugins {
    id("java") // Java support.
    alias(libs.plugins.kotlin) // Kotlin support.
    alias(libs.plugins.intelliJPlatform) // IntelliJ Platform plugin support.
    alias(libs.plugins.changelog) // Changelog automation.
    alias(libs.plugins.kover) // Code coverage reporting.
}

group = providers.gradleProperty("pluginGroup").get()

val resolvedPluginVersion = providers.gradleProperty("buildVersion").orElse("0.0.0-dev")
version = resolvedPluginVersion.get()

// Shared PR packaging must use the same effective Gradle platform as
// canonical Build. Check Gradle's resolved property, including its normal
// precedence rules, before any packaging work; never override it for PRs.
val resolvedPlatformVersion = providers.gradleProperty("platformVersion")
providers.environmentVariable("MARKFLOW_EXPECTED_CANONICAL_PLATFORM").orNull?.let { expected ->
    val actual = resolvedPlatformVersion.orNull
    check(expected.isNotBlank() && actual == expected) {
        "Shared package platform differs from canonical Build default: expected=$expected actual=$actual"
    }
    logger.lifecycle("Verified canonical package platform: $actual")
}

// .nvmrc is the standard nvm newest-LTS selector. Resolve the official release
// index once per Gradle invocation, then provision only that immutable version.
// Explicit offline reproduction may select an exact previously resolved LTS.
val rendererNodeSelector = providers.fileContents(layout.projectDirectory.file(".nvmrc")).asText.get().trim()
check(rendererNodeSelector == "lts/*") { "Renderer Node must follow newest LTS" }
val rendererNodeVersion = providers.gradleProperty("rendererNodeVersion").orNull?.also {
    check(gradle.startParameter.isOffline && Regex("""\d+\.\d+\.\d+""").matches(it)) {
        "Explicit rendererNodeVersion is reserved for exact offline reproduction"
    }
} ?: run {
    check(!gradle.startParameter.isOffline) { "Offline renderer build requires -PrendererNodeVersion=<previously resolved version>" }
    val connection = URI("https://nodejs.org/dist/index.json").toURL().openConnection().apply {
        connectTimeout = 15000
        readTimeout = 15000
    }
    val releases = connection.getInputStream().use { JsonSlurper().parse(it) as List<*> }
    releases.asSequence().filterIsInstance<Map<*, *>>()
        .filter { it["lts"] is String && (it["lts"] as String).isNotBlank() }
        .mapNotNull { (it["version"] as? String)?.removePrefix("v") }
        .filter { Regex("""\d+\.\d+\.\d+""").matches(it) }
        .maxWithOrNull(compareBy<String>({ it.substringBefore('.').toInt() },
            { it.substringAfter('.').substringBefore('.').toInt() }, { it.substringAfterLast('.').toInt() }))
        ?: throw GradleException("Official Node release index contains no LTS release")
}
logger.lifecycle("Renderer Node resolved: $rendererNodeVersion ($rendererNodeSelector)")
val rendererNodeOs = when {
    Os.isFamily(Os.FAMILY_MAC) -> "darwin"
    Os.isFamily(Os.FAMILY_WINDOWS) -> "win"
    Os.isFamily(Os.FAMILY_UNIX) -> "linux"
    else -> throw GradleException("Unsupported OS for renderer Node provisioning: ${System.getProperty("os.name")}")
}
val rendererNodeArch = when (System.getProperty("os.arch").lowercase()) {
    "aarch64", "arm64" -> "arm64"
    "amd64", "x86_64" -> "x64"
    else -> throw GradleException("Unsupported architecture for renderer Node provisioning: ${System.getProperty("os.arch")}")
}
val rendererNodeClassifier = "$rendererNodeOs-$rendererNodeArch"
val rendererNodeArchiveExtension = if (Os.isFamily(Os.FAMILY_WINDOWS)) "zip" else "tar.gz"
val rendererNodeArchiveRoot = "node-v$rendererNodeVersion-$rendererNodeClassifier"
val rendererNodeDistribution = configurations.create("rendererNodeDistribution") {
    isCanBeConsumed = false
    isCanBeResolved = true
}

// The build JDK follows the selected CI LTS (the Gradle daemon runs on it).
// The plugin bytecode/API target is independently constrained by the oldest
// supported IntelliJ Platform, not by the newest JDK installed on a runner.
val pluginJavaRelease = providers.gradleProperty("pluginJavaRelease").map(String::toInt).get()
val actualBuildJava = JavaVersion.current().majorVersion.toInt()
val resolvedBuildJava = providers.environmentVariable("JAVA_LTS_MAJOR").orNull?.toInt() ?: actualBuildJava
check(actualBuildJava == resolvedBuildJava && resolvedBuildJava >= pluginJavaRelease) {
    "Gradle JVM $actualBuildJava does not satisfy selected build JDK $resolvedBuildJava and plugin target $pluginJavaRelease"
}
logger.lifecycle("Java build JDK: $resolvedBuildJava; IntelliJ plugin target: $pluginJavaRelease")
kotlin {
    jvmToolchain(resolvedBuildJava)
    compilerOptions {
        jvmTarget.set(JvmTarget.fromTarget(pluginJavaRelease.toString()))
        freeCompilerArgs.add("-Xjdk-release=$pluginJavaRelease")
    }
}
tasks.withType<JavaCompile>().configureEach {
    sourceCompatibility = pluginJavaRelease.toString()
    targetCompatibility = pluginJavaRelease.toString()
    options.release.set(pluginJavaRelease)
}

// Check real compiler output independently of compiler configuration.
val verifyPluginBytecodeTarget = tasks.register("verifyPluginBytecodeTarget") {
    group = "verification"
    description = "Reject main plugin class files newer than the supported IDE JVM"
    dependsOn(tasks.named("classes"))
    val classes = sourceSets.named("main").map { it.output.classesDirs }
    inputs.files(classes)
    inputs.property("pluginJavaRelease", pluginJavaRelease)
    doLast {
        val classFiles = classes.get().asFileTree.matching { include("**/*.class") }.files
        check(classFiles.isNotEmpty()) { "No main plugin class files to verify" }
        val maximumMajor = pluginJavaRelease + 44
        classFiles.forEach { file ->
            DataInputStream(file.inputStream().buffered()).use { input ->
                check(input.readInt() == 0xCAFEBABE.toInt()) { "Invalid JVM class file: $file" }
                val minor = input.readUnsignedShort()
                val major = input.readUnsignedShort()
                check(major <= maximumMajor && minor != 65535) {
                    "Class $file requires unsupported JVM class version $major.$minor (max $maximumMajor)"
                }
            }
        }
        logger.lifecycle("Verified ${classFiles.size} main plugin classes for JVM target $pluginJavaRelease")
    }
}
tasks.named("buildPlugin").configure { dependsOn(verifyPluginBytecodeTarget) }

// Research #375: in the exact-archive Starter CI consumer only, compile E2E tests
// against the installed plugin binary, not a second build of the product source.
// Default local/ordinary Gradle builds retain their original source-set graph.
val starterPackagedPlugin = providers.gradleProperty("starterPackagedPlugin").orNull == "true"
val nativePackagedPlugin = providers.gradleProperty("nativePackagedPlugin").orNull == "true"
check(!(starterPackagedPlugin && nativePackagedPlugin)) { "Packaged Starter and Native modes are exclusive" }
val starterPackageZip = layout.buildDirectory.file("e2e-package/plugin.zip")
val starterExtractDir = layout.buildDirectory.dir("e2e-package/compiled-plugin")
val starterCompiledJar = starterExtractDir.map { it.file("MarkFlow/lib/MarkFlow-0.0.0-dev.jar") }
val verifyAndExtractStarterJar = tasks.register<Sync>("verifyAndExtractStarterJar") {
    group = "verification"
    description = "Verifies and extracts only the main jar from the exact Starter package"
    from({ zipTree(starterPackageZip.get().asFile) }) {
        include("MarkFlow/lib/MarkFlow-0.0.0-dev.jar")
    }
    into(starterExtractDir)
    doFirst {
        // Workflow independently verifies exact source, IDE version, archive SHA and
        // distribution identity before entering Gradle. Re-check inside the consumer.
        val archive = starterPackageZip.get().asFile
        check(archive.isFile) { "Missing exact Starter package ZIP: $archive" }
        val expected = providers.environmentVariable("E2E_PLUGIN_SHA256").orNull
            ?: error("Missing pinned E2E_PLUGIN_SHA256 in Starter archive consumer")
        check(Regex("[0-9a-f]{64}").matches(expected)) { "Invalid Starter package digest" }
        val hasher = MessageDigest.getInstance("SHA-256")
        archive.inputStream().use { input ->
            val bytes = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(bytes)
                if (n < 0) break
                hasher.update(bytes, 0, n)
            }
        }
        val actual = hasher.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
        check(actual == expected) { "Exact Starter plugin ZIP digest changed" }
        check(version == "0.0.0-dev") { "Unexpected release-version Starter archive consumer" }
    }
    doLast {
        check(starterCompiledJar.get().asFile.isFile) {
            "Exact Starter package lacks the expected compiled MarkFlow plugin jar"
        }
    }
}
val packagedStarterJarClasspath = files(starterCompiledJar).builtBy(verifyAndExtractStarterJar)

sourceSets {
    create("integrationTest") {
        if (starterPackagedPlugin) {
            // All production E2E bridges run INSIDE the real IDEA process and are
            // reached through @Remote. The test worker sees exact packaged classes.
            compileClasspath += packagedStarterJarClasspath
            runtimeClasspath += packagedStarterJarClasspath
        } else {
            compileClasspath += sourceSets.main.get().output
            runtimeClasspath += sourceSets.main.get().output
        }
    }
}

val integrationTestImplementation by configurations.getting {
    extendsFrom(configurations.testImplementation.get())
}

// Declare repositories used to resolve project dependencies.
repositories {
    mavenCentral()

    // Resolve the exact Node distribution as a normal Gradle dependency so IDE-launched
    // builds do not depend on the process PATH exposing a system node/npm installation.
    ivy {
        name = "NodeDistributions"
        url = uri("https://nodejs.org/dist/")
        patternLayout {
            artifact("v[revision]/[artifact]-v[revision]-[classifier].[ext]")
        }
        metadataSources {
            artifact()
        }
        content {
            includeGroup("org.nodejs")
        }
    }

    // Add IntelliJ Platform repositories.
    intellijPlatform {
        defaultRepositories()
    }
}

// Configure dependency coordinates.
dependencies {
    add(
        rendererNodeDistribution.name,
        "org.nodejs:node:$rendererNodeVersion:$rendererNodeClassifier@$rendererNodeArchiveExtension",
    )

    testImplementation(libs.junit)

    integrationTestImplementation(libs.junitJupiter)
    add("integrationTestRuntimeOnly", "org.junit.platform:junit-platform-launcher")
    integrationTestImplementation(libs.coroutines)
    // Plugin packaging deliberately disables the implicit Kotlin stdlib dependency, but Starter runs in a
    // standalone test worker and must align its kotlin-reflect runtime with the Kotlin plugin version.
    integrationTestImplementation(kotlin("stdlib"))
    add("integrationTestRuntimeOnly", "org.jetbrains.teamcity:serviceMessages:2024.07")

    // Configure IntelliJ platform and plugin dependencies.
    intellijPlatform {
        intellijIdea(resolvedPlatformVersion)

        // Bundled IntelliJ plugins from `gradle.properties`.
        bundledPlugins(providers.gradleProperty("platformBundledPlugins").map { it.split(',') })

        // Marketplace plugins from `gradle.properties`.
        plugins(providers.gradleProperty("platformPlugins").map { it.split(',') })

        // Bundled IntelliJ modules from `gradle.properties`.
        bundledModules(providers.gradleProperty("platformBundledModules").map { it.split(',') })

        testFramework(TestFrameworkType.Platform)
        testFramework(TestFrameworkType.Starter, configurationName = "integrationTestImplementation")
    }
}

// Warm the external Starter classpaths without compiling tests or launching an IDE.
// Resolve the actual artifacts (not just a dependency graph report) in the execution phase.
val resolveStarterDependencies = tasks.register("resolveStarterDependencies") {
    group = "verification"
    description = "Resolve external Starter compile and runtime dependency artifacts"
    val integrationTest = sourceSets.getByName("integrationTest")
    val classpaths = listOf(
        configurations.named(integrationTest.compileClasspathConfigurationName),
        configurations.named(integrationTest.runtimeClasspathConfigurationName),
    )
    doLast {
        classpaths.forEach { provider ->
            val configuration = provider.get()
            val start = System.nanoTime()
            val artifacts = configuration.files
            check(artifacts.isNotEmpty() && artifacts.all { it.exists() }) {
                "Incomplete Starter dependency artifacts: ${configuration.name}"
            }
            logger.lifecycle(
                "MARKFLOW_STARTER_DEPENDENCIES configuration=${configuration.name} " +
                    "artifacts=${artifacts.size} elapsed_ms=${(System.nanoTime() - start) / 1_000_000}",
            )
        }
    }
}

val starterWorkerJvmArgs = listOf("--add-exports=java.base/sun.nio.fs=ALL-UNNAMED")
val starterIdeMetadata = layout.buildDirectory.file("starter-ide/installed-ide.properties")

// Research #669 only; the experiment does not register this graph in ordinary builds.
// It uses precisely the same vendor dependency configurations as the ordinary
// provisioner, but never adds the packaged plugin jar or main/source-set output.
if (providers.gradleProperty("researchStarterOverlap").orNull == "true") {
    check(starterPackagedPlugin) { "Research provisioner requires packaged-Starter mode" }
    val integrationSource = sourceSets.getByName("integrationTest")
    val provision = sourceSets.create("researchStarterProvision")
    val externalCompile = configurations.named(integrationSource.compileClasspathConfigurationName)
    val externalRuntime = configurations.named(integrationSource.runtimeClasspathConfigurationName)
    provision.compileClasspath += files(externalCompile)
    provision.runtimeClasspath += files(externalRuntime)
    kotlin.sourceSets.named(provision.name) {
        kotlin.srcDir("src/integrationTest/kotlin")
        kotlin.include(
            "com/algorist/markflow/e2e/StarterIdeProvisioner.kt",
            "com/algorist/markflow/e2e/StarterIdeVersion.kt",
        )
    }
    // The pinned platform plugin configures every ProcessResources task with
    // patched plugin.xml. Keep the observed class-production lifecycle, but do
    // not put that descriptor (or any other resources) on the vendor-only
    // provisioner JVM's classpath.
    val independentClasspath = files(provision.output.classesDirs, externalRuntime)
    val independentTask = tasks.register<JavaExec>("researchProvisionStarterIde") {
        group = "verification"
        description = "Research-only: provision vendor IDE independently of candidate plugin ZIP"
        dependsOn(provision.classesTaskName)
        classpath = independentClasspath
        jvmArgs(starterWorkerJvmArgs)
        mainClass.set("com.algorist.markflow.e2e.StarterIdeProvisionerKt")
        args(
            providers.gradleProperty("platformVersion").get(),
            starterIdeMetadata.get().asFile.absolutePath,
        )
        outputs.upToDateWhen { false }
    }
    // Reject product and integration test compilation *before* any selected task runs.
    // Also reject any new or unanticipated graph task rather than trusting names
    // that merely happen not to include "buildPlugin".
    gradle.taskGraph.whenReady {
        if (allTasks.any { it.path == independentTask.get().path }) {
            val allowed = setOf(
                ":checkKotlinGradlePluginConfigurationErrors",
                ":compileResearchStarterProvisionKotlin",
                ":compileResearchStarterProvisionJava",
                // Observed in hosted run 51061199968. Pinned 2.20.1's
                // ProcessResourcesCompanion applies PatchPluginXml to every
                // resource task; preconfigureTask adds the initializer.
                ":initializeIntellijPlatformPlugin",
                ":patchPluginXml",
                ":processResearchStarterProvisionResources",
                ":researchStarterProvisionClasses",
                ":researchProvisionStarterIde",
            )
            val actual = allTasks.map { it.path }.toSet()
            check(actual == allowed) {
                "RESEARCH_PROVISION_GRAPH_MISMATCH actual=$actual expected=$allowed"
            }
            check(!starterPackageZip.get().asFile.exists()) {
                "Research preprovision must run before any candidate package arrives"
            }
            // Both accepted metadata tasks are the typed vendor tasks, not
            // aliases or a source compiler. PatchPluginXml reads checked-in
            // metadata and writes only its task-local descriptor in build/tmp.
            val initializer = allTasks.single { it.path == ":initializeIntellijPlatformPlugin" }
            check(initializer is InitializeIntelliJPlatformPluginTask) {
                "Research metadata initializer type changed"
            }
            val patch = allTasks.single { it.path == ":patchPluginXml" }
            check(patch is PatchPluginXmlTask) { "Research plugin XML patch task type changed" }
            check(patch.inputFile.get().asFile.canonicalFile ==
                layout.projectDirectory.file("src/main/resources/META-INF/plugin.xml").asFile.canonicalFile &&
                patch.outputFile.get().asFile.canonicalFile ==
                layout.buildDirectory.file("tmp/patchPluginXml/plugin.xml").get().asFile.canonicalFile
            ) { "Research metadata task input/output identity changed" }
            val expectedSources = setOf("StarterIdeProvisioner.kt", "StarterIdeVersion.kt").map {
                layout.projectDirectory.file("src/integrationTest/kotlin/com/algorist/markflow/e2e/$it").asFile.canonicalFile
            }.toSet()
            val actualSources = kotlin.sourceSets.getByName(provision.name).kotlin.files.map { it.canonicalFile }.toSet()
            check(expectedSources == actualSources) { "Research source boundary mismatch: $actualSources" }
            val productOutput = layout.buildDirectory.get().asFile.canonicalFile.toPath()
            val root = layout.projectDirectory.asFile.canonicalFile.toPath()
            val forbiddenRoot = productOutput.resolve("e2e-package")
            val externalFiles = (externalCompile.get().files + externalRuntime.get().files)
            check(externalFiles.isNotEmpty() && externalFiles.none { file ->
                val location = file.canonicalFile.toPath()
                location.startsWith(forbiddenRoot) ||
                    location.startsWith(root.resolve("src")) ||
                    location.startsWith(productOutput)
            }) { "Research provisioner external classpath contains product output" }
            val classDirs = provision.output.classesDirs.files.map { it.canonicalFile }.toSet()
            val kotlinClassDir = layout.buildDirectory.dir("classes/kotlin/researchStarterProvision").get().asFile.canonicalFile
            val allowedClassDirs = setOf(
                kotlinClassDir,
                layout.buildDirectory.dir("classes/java/researchStarterProvision").get().asFile.canonicalFile,
            )
            // Java has no source; only Kotlin output is required. Any
            // production or integration-test output remains forbidden.
            check(kotlinClassDir in classDirs && allowedClassDirs.containsAll(classDirs)) {
                "Research compiled output is not isolated: $classDirs"
            }
            val actualRuntimeClasspath = independentTask.get().classpath.files.map { it.canonicalFile }.toSet()
            val expectedRuntimeClasspath = classDirs + externalRuntime.get().files.map { it.canonicalFile }.toSet()
            check(actualRuntimeClasspath == expectedRuntimeClasspath) {
                "Research runtime classpath is not the exact isolated classes plus vendor dependencies"
            }
            logger.lifecycle("RESEARCH_PROVISION_GRAPH_PASS tasks=${actual.size} external_files=${externalFiles.size} metadata=typed-and-isolated")
        }
    }
}

tasks.register<JavaExec>("provisionStarterIde") {
    group = "verification"
    description = "Resolve the exact Starter IDE and record its canonical executable before launch"

    val integrationTestSourceSet = sourceSets.getByName("integrationTest")
    // Exercise the same artifact-resolution task in the existing read-only PR provisioning path.
    dependsOn(resolveStarterDependencies, integrationTestSourceSet.classesTaskName)
    classpath = integrationTestSourceSet.runtimeClasspath
    jvmArgs(starterWorkerJvmArgs)
    mainClass.set("com.algorist.markflow.e2e.StarterIdeProvisionerKt")
    args(
        providers.gradleProperty("platformVersion").get(),
        starterIdeMetadata.get().asFile.absolutePath,
    )

    // The metadata is a security handoff, not a build cache artifact. Resolve Starter on every
    // invocation so a stale file can never outlive the actual installed IDE cache.
    outputs.upToDateWhen { false }
}

// Configure IntelliJ Platform plugin metadata and publishing settings.
intellijPlatform {
    pluginConfiguration {
        name = providers.gradleProperty("pluginName")
        version = resolvedPluginVersion

        // Load plugin description from README markers.
        description = providers.fileContents(layout.projectDirectory.file("README.md")).asText.map {
            val start = "<!-- Plugin description -->"
            val end = "<!-- Plugin description end -->"

            with(it.lines()) {
                if (!containsAll(listOf(start, end))) {
                    throw GradleException("Plugin description section not found in README.md:\n$start ... $end")
                }
                subList(indexOf(start) + 1, indexOf(end)).joinToString("\n").let(::markdownToHTML)
            }
        }

        val changelog = project.changelog // Keep a local reference for configuration cache compatibility.
        // Render release notes from the versioned changelog entry or Unreleased fallback.
        changeNotes = resolvedPluginVersion.map { pluginVersion ->
            with(changelog) {
                renderItem(
                    (getOrNull(pluginVersion) ?: getUnreleased())
                        .withHeader(false)
                        .withEmptySections(false),
                    Changelog.OutputType.HTML,
                )
            }
        }

        ideaVersion {
            sinceBuild = providers.gradleProperty("pluginSinceBuild")
        }
    }

    signing {
        certificateChain = providers.environmentVariable("CERTIFICATE_CHAIN")
        privateKey = providers.environmentVariable("PRIVATE_KEY")
        password = providers.environmentVariable("PRIVATE_KEY_PASSWORD")
    }

    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
        channels = listOf("default")
    }

    pluginVerification {
        ides {
            create(IntelliJPlatformType.IntellijIdeaUltimate, "2026.2.3")
            // Replace the historical 263 EAP probe with the stable released 263 host.
            create(IntelliJPlatformType.IntellijIdeaUltimate, "2026.3")
        }
    }
}

// Configure changelog generation.
changelog {
    groups.empty()
    repositoryUrl = providers.gradleProperty("pluginRepositoryUrl")
    versionPrefix = ""
}

// BasePlatformTestCase native editor/projection unit tests must not start an unrelated
// JCEF/Chromium server. On Linux ARM64 the platform's incidental cef_server can
// survive IDE test teardown and block the Gradle :test worker (issue #384).
// Scope this switch ONLY to the ordinary unit-test JVM. The isolated JCEF
// renderer and real-IDE Starter/Driver evidence jobs keep JCEF enabled and
// continue to validate production behavior independently.
tasks.named<Test>("test") {
    systemProperty("ide.browser.jcef.enabled", "false")
    systemProperty("ide.browser.jcef.testMode.enabled", "true")
}

val isFastCi = providers.gradleProperty("fastCi").orNull == "true"

// Configure Kover coverage reporting.
kover {
    if (isFastCi) {
        disable()
    }
    currentProject {
        instrumentation {
            // Starter/Driver is an explicit real-IDE acceptance gate. Keep Kover's onCheck report
            // from pulling the expensive integrationTest task into ordinary check/build execution.
            disabledForTestTasks.add("integrationTest")
        }
    }
    reports {
        total {
            xml {
                onCheck = !isFastCi
            }
        }
    }
}

// Build pipeline for the retained renderer frontend.
val isCi = providers.environmentVariable("CI").orNull == "true"
val webviewDir = file("webview")
val webviewOutputDir = file("build/webview")
val npmInstallSubcommand = if (isCi) "ci" else "install"
val rendererNodeInstallDir = layout.buildDirectory.dir("renderer-node")
val rendererNodeHome = rendererNodeInstallDir.map { it.dir(rendererNodeArchiveRoot) }
val rendererNodeExecutable = rendererNodeHome.map {
    if (Os.isFamily(Os.FAMILY_WINDOWS)) it.file("node.exe") else it.file("bin/node")
}
val rendererNpmCli = rendererNodeHome.map {
    if (Os.isFamily(Os.FAMILY_WINDOWS)) {
        it.file("node_modules/npm/bin/npm-cli.js")
    } else {
        it.file("lib/node_modules/npm/bin/npm-cli.js")
    }
}
val rendererNodeArchive = rendererNodeDistribution.elements.map { files ->
    val resolved = files.map { it.asFile }
    if (resolved.size != 1) {
        throw GradleException("Expected exactly one renderer Node distribution, found $resolved")
    }
    resolved.single()
}
val rendererNodePath = rendererNodeExecutable.map { executable ->
    val inheritedPath = providers.environmentVariable("PATH").orNull.orEmpty()
    listOf(executable.asFile.parentFile.absolutePath, inheritedPath)
        .filter { it.isNotBlank() }
        .joinToString(File.pathSeparator)
}
val diagnosticsJvmProperty = "markflow.diagnostics"
val ownedNativeFileEditorRuntimeProbeOutput = layout.buildDirectory.file("owned-native-file-editor-runtime/evidence-jcef.json")
val ownedNativeFileEditorRuntimeNoJcefProbeOutput = layout.buildDirectory.file("owned-native-file-editor-runtime/evidence-no-jcef.json")
val ownedNativeFileEditorRuntimeProbeProjectDir = layout.buildDirectory.dir("owned-native-file-editor-runtime/project-jcef")
val ownedNativeFileEditorRuntimeNoJcefProbeProjectDir = layout.buildDirectory.dir("owned-native-file-editor-runtime/project-no-jcef")
val nativeProjectionProbeOutput = layout.buildDirectory.file("native-projection-probe/evidence.json")
val nativeProjectionProbeProjectDir = layout.buildDirectory.dir("native-projection-probe/project")
val nativeEditingProbeOutput = layout.buildDirectory.file("native-editing-probe/evidence.json")
val nativeEditingProbeProjectDir = layout.buildDirectory.dir("native-editing-probe/project")
val noJcefNativeEditingProbeOutput = layout.buildDirectory.file("no-jcef-native-editing-probe/evidence.json")
val noJcefNativeEditingProbeProjectDir = layout.buildDirectory.dir("no-jcef-native-editing-probe/project")
val nativeHostResourcesProbeOutput = layout.buildDirectory.file("native-host-resources-probe/evidence.json")
val nativeHostResourcesProbeProjectDir = layout.buildDirectory.dir("native-host-resources-probe/project")

val provisionRendererNode = tasks.register<Sync>("provisionRendererNode") {
    group = "build setup"
    description = "Provisions the exact official distribution resolved from the .nvmrc LTS channel"
    from(
        rendererNodeArchive.map { archive ->
            if (Os.isFamily(Os.FAMILY_WINDOWS)) {
                zipTree(archive)
            } else {
                tarTree(resources.gzip(archive))
            }
        },
    )
    into(rendererNodeInstallDir)

    doLast {
        val executable = rendererNodeExecutable.get().asFile
        val npmCli = rendererNpmCli.get().asFile
        if (!executable.isFile) {
            throw GradleException("Provisioned renderer Node executable is missing: $executable")
        }
        if (!npmCli.isFile) {
            throw GradleException("Provisioned renderer npm CLI is missing: $npmCli")
        }
        if (!Os.isFamily(Os.FAMILY_WINDOWS) && !executable.canExecute()) {
            executable.setExecutable(true, false)
        }
        if (!Os.isFamily(Os.FAMILY_WINDOWS) && !executable.canExecute()) {
            throw GradleException("Provisioned renderer Node executable is not executable: $executable")
        }
    }
}

val verifyRendererNode = tasks.register<Exec>("verifyRendererNode") {
    group = "verification"
    description = "Verifies the Gradle-provisioned renderer Node version"
    dependsOn(provisionRendererNode)
    doFirst {
        commandLine(
            rendererNodeExecutable.get().asFile.absolutePath,
            "-e",
            "const expected='$rendererNodeVersion'; const actual=process.versions.node; if(actual!==expected){console.error('MarkFlow renderer requires Node '+expected+'; found '+actual); process.exit(1);} console.log('Renderer Node '+actual);",
        )
    }
}

val npmInstallWebview = tasks.register<Exec>("npmInstallWebview") {
    group = "build"
    description = "Installs webview dependencies with the Gradle-provisioned Node/npm toolchain"
    dependsOn(verifyRendererNode)
    inputs.property("rendererNodeVersion", rendererNodeVersion)
    workingDir = webviewDir
    inputs.files(file(".nvmrc"), file("webview/package.json"), file("webview/package-lock.json"))
    outputs.dir(file("webview/node_modules"))
    doFirst {
        environment("PATH", rendererNodePath.get())
        commandLine(
            rendererNodeExecutable.get().asFile.absolutePath,
            rendererNpmCli.get().asFile.absolutePath,
            npmInstallSubcommand,
            "--no-audit",
            "--no-fund",
        )
    }
}

val buildWebview = tasks.register<Exec>("buildWebview") {
    group = "build"
    description = "Builds the renderer-only Vite frontend"
    workingDir = webviewDir
    dependsOn(npmInstallWebview)
    inputs.property("rendererNodeVersion", rendererNodeVersion)
    inputs.files(
        file(".nvmrc"),
        fileTree("webview/src"),
        file("webview/derived-renderer.html"),
        file("webview/vite.derived-renderer.config.ts"),
        file("webview/tsconfig.json"),
        file("webview/package.json"),
        file("webview/package-lock.json"),
    )
    outputs.dir(webviewOutputDir)
    doFirst {
        environment("PATH", rendererNodePath.get())
        commandLine(
            rendererNodeExecutable.get().asFile.absolutePath,
            rendererNpmCli.get().asFile.absolutePath,
            "run",
            "build",
        )
    }
}

val testWebviewSource = tasks.register<Exec>("testWebviewSource") {
    group = "verification"
    description = "Runs renderer source tests with the Gradle-provisioned Node/npm toolchain"
    workingDir = webviewDir
    dependsOn(npmInstallWebview)
    inputs.property("rendererNodeVersion", rendererNodeVersion)
    inputs.files(
        file(".nvmrc"),
        fileTree("webview/tests"),
        fileTree("webview/src"),
        file("webview/package.json"),
        file("webview/package-lock.json"),
    )
    doFirst {
        environment("PATH", rendererNodePath.get())
        commandLine(
            rendererNodeExecutable.get().asFile.absolutePath,
            rendererNpmCli.get().asFile.absolutePath,
            "run",
            "test:source",
        )
    }
}

val testWebviewDependencyContract = tasks.register<Exec>("testWebviewDependencyContract") {
    group = "verification"
    description = "Runs cheap deterministic dependency contracts without Chromium/full-product acceptance"
    workingDir = webviewDir
    dependsOn(npmInstallWebview)
    inputs.property("rendererNodeVersion", rendererNodeVersion)
    inputs.files(
        file(".nvmrc"),
        file("webview/tests/renderer-dependency-contract.test.mjs"),
        file("webview/tests/mermaid-acceptance-fixtures.mjs"),
        file("webview/src/app/browser-derived-renderer-backends.ts"),
        file("webview/package.json"),
        file("webview/package-lock.json"),
        file("fixtures/differential-acceptance/corpus.tsv"),
        fileTree("examples") {
            include("mermaid-*.md")
        },
    )
    doFirst {
        environment("PATH", rendererNodePath.get())
        commandLine(
            rendererNodeExecutable.get().asFile.absolutePath,
            rendererNpmCli.get().asFile.absolutePath,
            "run",
            "test:dependency-contract",
        )
    }
}

tasks.named<ProcessResources>("processResources") {
    dependsOn(buildWebview)
    from(webviewOutputDir) {
        into("webview")
    }
}

tasks.named("runIde") {
    if (!nativePackagedPlugin) dependsOn(buildWebview)
    if (this is JavaForkOptions) {
        jvmArgs("-D$diagnosticsJvmProperty=true")
    }
}

tasks.named("buildPlugin") {
    dependsOn(buildWebview)
}

// The vendor's testIdeUi.archiveFile defaults to buildPlugin.archiveFile.
// Redirect that *standard Gradle Zip* output provider only in the CI
// consumer; do not call the vendor's @Incubating TestIdeUiTask archiveFile
// API (Qodana UnstableApiUsage High). Real buildPlugin execution is prohibited
// in consumer mode so it cannot overwrite the exact trusted package.
if (starterPackagedPlugin) {
    tasks.named<Zip>("buildPlugin") {
        destinationDirectory.set(layout.buildDirectory.dir("e2e-package"))
        archiveFileName.set("plugin.zip")
        doFirst {
            throw GradleException(
                "Starter packaged-plugin consumer must not rebuild/overwrite the verified plugin ZIP"
            )
        }
    }
}

// Native PR probes retain the vendor RunIde/PrepareSandbox tasks and independent
// sandboxes, while installing every JAR of the exact SDK-specific distribution.
if (nativePackagedPlugin) {
    val archive = layout.buildDirectory.file("runtime-package/plugin.zip")
    val extracted = layout.buildDirectory.dir("runtime-package/extracted/MarkFlow/lib")
    val expectedDigest = providers.environmentVariable("NATIVE_PACKAGE_SHA256").get()
    val mainJarName = providers.environmentVariable("NATIVE_PACKAGE_MAIN_JAR").get()
    check(Regex("[0-9a-f]{64}").matches(expectedDigest))
    check(Regex("[A-Za-z0-9_.+-]+\\.jar").matches(mainJarName))
    check(resolvedPluginVersion.get() == "0.0.0-dev")
    check(providers.environmentVariable("MARKFLOW_EXPECTED_CANONICAL_PLATFORM").isPresent)
    fun digest(stream: InputStream): String = stream.use { input ->
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            hash.update(buffer, 0, count)
        }
        hash.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    tasks.withType<PrepareSandboxTask>().configureEach {
        pluginJar.set(extracted.map { it.file(mainJarName) })
        runtimeClasspath.setFrom(fileTree(extracted.get().asFile) { exclude(mainJarName) })
        outputs.upToDateWhen { false }
        doLast {
            val zip = archive.get().asFile
            check(digest(zip.inputStream()) == expectedDigest) { "Native package ZIP digest changed" }
            val expected = ZipFile(zip).use { source ->
                source.entries().asSequence().filterNot { it.isDirectory }.associate { entry ->
                    check(entry.name.startsWith("MarkFlow/lib/"))
                    entry.name.removePrefix("MarkFlow/") to digest(source.getInputStream(entry))
                }
            }
            val root = pluginDirectory.get().asFile
            val installed = root.walkTopDown().filter { it.isFile }.associate {
                it.relativeTo(root).invariantSeparatorsPath to digest(it.inputStream())
            }
            check(expected.isNotEmpty() && installed == expected) {
                "Native sandbox does not contain the exact complete package: expected=" +
                    expected.keys + " installed=" + installed.keys
            }
            layout.buildDirectory.file("runtime-package/installed-manifest.txt").get().asFile.writeText(
                "plugin_sha256=" + expectedDigest + "\n" + installed.toSortedMap().entries.joinToString("\n", postfix = "\n") {
                    it.key + "=" + it.value
                }
            )
            logger.lifecycle("MARKFLOW_NATIVE_PACKAGE verified_sha256=" + expectedDigest + " files=" + installed.size)
        }
    }
    // Fail even if an accidental producer task would be cached or skipped.
    gradle.taskGraph.whenReady {
        val forbidden = allTasks.filter {
            it.name in setOf("classes", "jar", "instrumentCode", "instrumentedJar", "composedJar",
                "buildPlugin", "buildWebview", "npmInstallWebview", "processResources",
                "verifyPluginBytecodeTarget", "buildSearchableOptions", "jarSearchableOptions") ||
                it.name.startsWith("compile") || it.name.startsWith("preparePluginVariant")
        }
        check(forbidden.isEmpty()) { "PACKAGED_NATIVE_REBUILD_FORBIDDEN: " + forbidden.map { it.path } }
        check(allTasks.count { it is PrepareSandboxTask } == 1) {
            "Packaged Native requires exactly one independent sandbox producer"
        }
    }
}

tasks {
    publishPlugin {
        dependsOn(patchChangelog)
    }
}

intellijPlatformTesting {
    val integrationTest by testIdeUi.registering {
        if (starterPackagedPlugin) {
            // The vendor's companion sandbox normally reads composedJar
            // (and recompiles production). Supply the verified plugin's own jar.
            prepareSandboxTask {
                pluginJar.set(starterCompiledJar)
                dependsOn(verifyAndExtractStarterJar)
            }
        }
        task {
            if (starterPackagedPlugin) {
                // testIdeUi uses the standard buildPlugin.archiveFile provider above.
                // ZIP identity is verified again by our explicit prerequisite.
                dependsOn(verifyAndExtractStarterJar)
            }
            val integrationTestSourceSet = sourceSets.getByName("integrationTest")
            testClassesDirs = integrationTestSourceSet.output.classesDirs
            classpath = integrationTestSourceSet.runtimeClasspath
            useJUnitPlatform()
            // Starter 263 resolves IntelliJ's MultiRoutingFsPath inside the Gradle test worker.
            // That class implements a JDK-internal sun.nio.fs interface, so the worker needs the
            // same explicit export expected by the IntelliJ platform runtime/tooling.
            jvmArgs(starterWorkerJvmArgs)
            systemProperty("markflow.test.platformVersion", providers.gradleProperty("platformVersion").get())
            systemProperty("markflow.starter.fixtureSdkMode",
                providers.gradleProperty("starterFixtureSdkMode").orNull ?: "sdk-free")
            providers.gradleProperty("differentialCaseIds").orNull?.let { ids ->
                systemProperty("markflow.differential.caseIds", ids)
            }
            providers.gradleProperty("differentialSourceOwnershipDiagnostic").orNull?.let { enabled ->
                systemProperty("markflow.differential.sourceOwnershipDiagnostic", enabled)
            }
            providers.gradleProperty("differentialSourceRangeCaptureDiagnostic").orNull?.let { enabled ->
                systemProperty("markflow.differential.sourceRangeCaptureDiagnostic", enabled)
            }
            // #353 controlled-provider diagnostic: source-bound reference path only.
            providers.gradleProperty("differentialControlledCaseId").orNull?.let { id ->
                systemProperty("markflow.differential.controlledCaseId", id)
            }
            // Explicitly distinguish bounded Stage D capture from the opt-in
            // full-corpus #353 evidence contract. The latter still fails closed
            // until exact retained artifacts receive an explicit reviewed ledger.
            systemProperty(
                "markflow.differential.contract",
                providers.gradleProperty("differentialContract").orNull ?: "capture",
            )
        }
    }

    runIde {
        register("runIdeForOwnedNativeFileEditorRuntimeProbe") {
            task {
                doFirst {
                    ownedNativeFileEditorRuntimeProbeProjectDir.get().asFile.mkdirs()
                }
                jvmArgumentProviders += CommandLineArgumentProvider {
                    listOf(
                        "-Dmarkflow.ownedNativeFileEditorRuntimeProbe.output=${ownedNativeFileEditorRuntimeProbeOutput.get().asFile.absolutePath}",
                        "-Dmarkflow.ownedNativeFileEditorRuntimeProbe.expectJcef=true",
                        "-Didea.trust.all.projects=true",
                        "-Dide.mac.message.dialogs.as.sheets=false",
                        "-Djb.privacy.policy.text=<!--999.999-->",
                        "-Djb.consents.confirmation.enabled=false",
                    )
                }
                argumentProviders += CommandLineArgumentProvider {
                    listOf(ownedNativeFileEditorRuntimeProbeProjectDir.get().asFile.absolutePath)
                }
            }
        }

        register("runIdeForOwnedNativeFileEditorRuntimeNoJcefProbe") {
            plugins {
                disablePlugin("com.intellij.modules.jcef")
            }
            task {
                doFirst {
                    ownedNativeFileEditorRuntimeNoJcefProbeProjectDir.get().asFile.mkdirs()
                }
                jvmArgumentProviders += CommandLineArgumentProvider {
                    listOf(
                        "-Dmarkflow.ownedNativeFileEditorRuntimeProbe.output=${ownedNativeFileEditorRuntimeNoJcefProbeOutput.get().asFile.absolutePath}",
                        "-Dmarkflow.ownedNativeFileEditorRuntimeProbe.expectJcef=false",
                        "-Didea.trust.all.projects=true",
                        "-Didea.java.project.setup.disabled=true",
                        "-Didea.is.integration.test=true",
                        "-Didea.local.statistics.without.report=true",
                        "-Dfeature.usage.event.log.send.on.ide.close=false",
                        "-Didea.updates.url=http://127.0.0.1",
                        "-Didea.fatal.error.notification=disabled",
                        "-Dide.no.platform.update=true",
                        "-Dide.enable.notification.trace.data.sharing=false",
                        "-Dide.mac.message.dialogs.as.sheets=false",
                        "-Djb.consents.confirmation.enabled=false",
                        "-Djb.privacy.policy.text=<!--999.999-->",
                        "-Djb.privacy.policy.ai.assistant.text=<!--999.999-->",
                        "-Dmarketplace.eula.reviewed.and.accepted=true",
                        "-Dwriterside.eula.reviewed.and.accepted=true",
                        "-Dide.newUsersOnboarding=false",
                    )
                }
                argumentProviders += CommandLineArgumentProvider {
                    listOf(ownedNativeFileEditorRuntimeNoJcefProbeProjectDir.get().asFile.absolutePath)
                }
            }
        }

        register("runIdeForNativeProjectionProbe") {
            task {
                doFirst {
                    nativeProjectionProbeProjectDir.get().asFile.mkdirs()
                }
                jvmArgumentProviders += CommandLineArgumentProvider {
                    listOf(
                        "-Dmarkflow.nativeProjectionProbe.output=${nativeProjectionProbeOutput.get().asFile.absolutePath}",
                        "-Dide.browser.jcef.enabled=false",
                        "-Dide.browser.jcef.testMode.enabled=true",
                        "-Didea.trust.all.projects=true",
                        "-Dide.mac.message.dialogs.as.sheets=false",
                        "-Djb.privacy.policy.text=<!--999.999-->",
                        "-Djb.consents.confirmation.enabled=false",
                    )
                }
                argumentProviders += CommandLineArgumentProvider {
                    listOf(nativeProjectionProbeProjectDir.get().asFile.absolutePath)
                }
            }
        }

        register("runIdeForNativeEditingProbe") {
            task {
                doFirst {
                    nativeEditingProbeProjectDir.get().asFile.mkdirs()
                }
                jvmArgumentProviders += CommandLineArgumentProvider {
                    listOf(
                        "-Dmarkflow.nativeEditingProbe.output=${nativeEditingProbeOutput.get().asFile.absolutePath}",
                        "-Dide.browser.jcef.enabled=false",
                        "-Dide.browser.jcef.testMode.enabled=true",
                        "-Didea.trust.all.projects=true",
                        "-Dide.mac.message.dialogs.as.sheets=false",
                        "-Djb.privacy.policy.text=<!--999.999-->",
                        "-Djb.consents.confirmation.enabled=false",
                    )
                }
                argumentProviders += CommandLineArgumentProvider {
                    listOf(nativeEditingProbeProjectDir.get().asFile.absolutePath)
                }
            }
        }

        register("runIdeForNativeHostResourcesProbe") {
            plugins {
                disablePlugin("com.intellij.modules.jcef")
            }
            task {
                doFirst {
                    nativeHostResourcesProbeProjectDir.get().asFile.mkdirs()
                }
                jvmArgumentProviders += CommandLineArgumentProvider {
                    listOf(
                        "-Dmarkflow.nativeHostResourcesProbe.output=${nativeHostResourcesProbeOutput.get().asFile.absolutePath}",
                        "-Didea.trust.all.projects=true",
                        "-Dide.mac.message.dialogs.as.sheets=false",
                        "-Djb.privacy.policy.text=<!--999.999-->",
                        "-Djb.consents.confirmation.enabled=false",
                    )
                }
                argumentProviders += CommandLineArgumentProvider {
                    listOf(nativeHostResourcesProbeProjectDir.get().asFile.absolutePath)
                }
            }
        }

        register("runIdeForNoJcefNativeEditingProbe") {
            plugins {
                disablePlugin("com.intellij.modules.jcef")
            }
            task {
                doFirst {
                    noJcefNativeEditingProbeProjectDir.get().asFile.mkdirs()
                }
                jvmArgumentProviders += CommandLineArgumentProvider {
                    listOf(
                        "-Dmarkflow.noJcefNativeEditingProbe.output=${noJcefNativeEditingProbeOutput.get().asFile.absolutePath}",
                        "-Didea.trust.all.projects=true",
                        "-Didea.java.project.setup.disabled=true",
                        // This raw runIde task is an integration-test runtime. Match the maintained
                        // Starter 263 contract so proprietary first-run/agreement services do not
                        // treat the disposable sandbox as an interactive production installation.
                        "-Didea.is.integration.test=true",
                        "-Didea.local.statistics.without.report=true",
                        "-Dfeature.usage.event.log.send.on.ide.close=false",
                        "-Didea.updates.url=http://127.0.0.1",
                        // Keep platform errors in idea.log, but prevent EAP diagnostic/update dialogs
                        // from monopolizing the EDT before the dedicated MarkFlow proof executes.
                        "-Didea.fatal.error.notification=disabled",
                        "-Dide.no.platform.update=true",
                        // IntelliJ Starter disables the 263 EAP trace-data-sharing notification in
                        // integration runs. Without this, TraceDataSharingActivity can open a modal
                        // consent surface before the dedicated MarkFlow no-JCEF probe reaches EDT.
                        "-Dide.enable.notification.trace.data.sharing=false",
                        "-Dide.mac.message.dialogs.as.sheets=false",
                        // Keep this probe aligned with IntelliJ Starter's disableStartupDialogs()
                        // contract for maintained EAP builds. 263 EAP can otherwise surface
                        // additional AI/Marketplace/Writerside consent dialogs after project open.
                        "-Djb.consents.confirmation.enabled=false",
                        "-Djb.privacy.policy.text=<!--999.999-->",
                        "-Djb.privacy.policy.ai.assistant.text=<!--999.999-->",
                        "-Dmarketplace.eula.reviewed.and.accepted=true",
                        "-Dwriterside.eula.reviewed.and.accepted=true",
                        "-Dide.newUsersOnboarding=false",
                    )
                }
                argumentProviders += CommandLineArgumentProvider {
                    listOf(noJcefNativeEditingProbeProjectDir.get().asFile.absolutePath)
                }
            }
        }
    }
}
