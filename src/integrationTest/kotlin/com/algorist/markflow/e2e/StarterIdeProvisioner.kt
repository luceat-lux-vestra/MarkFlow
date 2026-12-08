package com.algorist.markflow.e2e

import com.intellij.ide.starter.community.JetBrainsDataServiceClient
import com.intellij.ide.starter.community.ProductInfoRequestParameters
import com.intellij.ide.starter.ide.IdeDownloader
import com.intellij.ide.starter.ide.installer.IdeInstallerFile
import com.intellij.ide.starter.ide.installer.StandardInstaller
import com.intellij.ide.starter.models.IdeInfo
import com.intellij.ide.starter.runner.TestContainer
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat

/**
 * Pre-launch Starter IDE provisioning used by CI security policy.
 *
 * This deliberately calls the same pinned Starter resolution path as the E2E tests and records the
 * InstalledIde result. AppArmor must consume this output instead of reconstructing Starter cache,
 * build or workspace paths.
 */
fun main(args: Array<String>) {
    require(args.size in 2..3) {
        "usage: <platform-version> <metadata-output> [resolved-platform-archive]"
    }
    val platformVersion = args[0].trim()
    require(platformVersion.isNotEmpty()) { "platform version must not be blank" }

    val output = Path.of(args[1]).toAbsolutePath().normalize()
    val projectRoot = Path.of("").toAbsolutePath().normalize()
    val target = starterTestCase(platformVersion, projectRoot)

    val (resolvedBuild, installedIde) = if (args.size == 3 && !isStarterEapBuildNumber(platformVersion)) {
        val archive = Path.of(args[2]).toRealPath()
        verifyArchiveStagingNegativeControls()
        TestContainer.resolveIDE(target.ideInfo.copy(
            getInstaller = { StandardInstaller(VerifiedPlatformArchiveDownloader(archive)) },
        ))
    } else {
        TestContainer.resolveIDE(target.ideInfo)
    }
    require(installedIde.productCode == target.ideInfo.productCode) {
        "Starter installer product identity mismatch"
    }
    require(resolvedBuild == installedIde.build) {
        "Starter installer build identity mismatch: resolved=" + resolvedBuild +
            " installed=" + installedIde.build
    }
    val installationPath = installedIde.installationPath.toRealPath()
    val executablePath = starterIdeExecutable(
        installationPath = installationPath,
        executableFileName = target.ideInfo.executableFileName,
    )

    output.parent?.let(Files::createDirectories)
    Files.writeString(
        output,
        listOf(
            "platform_version=$platformVersion",
            "resolved_build=$resolvedBuild",
            "installation_path=$installationPath",
            "executable_path=$executablePath",
        ).joinToString(separator = "\n", postfix = "\n"),
        StandardCharsets.UTF_8,
    )
}

/**
 * Only the installer archive input changes. Starter still owns extraction,
 * InstalledIde construction, and the canonical executable used by AppArmor.
 * The Gradle artifact is never launched, hard-linked, or modified.
 */
private class VerifiedPlatformArchiveDownloader(private val archive: Path) : IdeDownloader {
    override fun downloadIdeInstaller(ideInfo: IdeInfo, installerDirectory: Path): IdeInstallerFile {
        require(ideInfo.buildType == "release" && ideInfo.version.isNotBlank())
        require(System.getProperty("os.name").startsWith("Linux") &&
            System.getProperty("os.arch") in setOf("aarch64", "arm64")) {
            "Verified archive reuse is restricted to Linux ARM64"
        }
        val start = System.nanoTime()
        val releases = JetBrainsDataServiceClient.getReleases(
            ProductInfoRequestParameters(
                type = ideInfo.productCode,
                snapshot = ideInfo.buildType,
                versionNumber = ideInfo.version,
            )
        )
        require(releases.keys == setOf(ideInfo.productCode))
        val release = releases.getValue(ideInfo.productCode).single {
            it.type == ideInfo.buildType && it.version.substringBefore('-') == ideInfo.version
        }
        require(release.build.matches(Regex("""\d+\.\d+\.\d+""")))
        val download = requireNotNull(release.downloads.linuxArm)
        val downloadUri = URI(download.link)
        val checksumUri = URI(download.checksumLink)
        require(downloadUri.scheme == "https" && checksumUri.scheme == "https")
        val vendorFileName = downloadUri.path.substringAfterLast('/')
        require(archive.fileName.toString() == vendorFileName && vendorFileName.endsWith(".tar.gz")) {
            "Gradle platform archive does not match Starter's resolved vendor distribution"
        }
        val request = HttpRequest.newBuilder(checksumUri)
            .timeout(Duration.ofSeconds(20)).GET().build()
        val response = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build().send(request, HttpResponse.BodyHandlers.ofInputStream())
        val checksumText = response.body().use { body ->
            check(response.statusCode() == 200) { "Vendor installer checksum is unavailable" }
            val bytes = body.readNBytes(4097)
            require(bytes.size <= 4096) { "Unexpected vendor checksum response size" }
            String(bytes, StandardCharsets.UTF_8).trim()
        }
        val fields = checksumText.split(Regex("""\s+"""), limit = 2)
        val expectedSha = fields.first().lowercase()
        require(expectedSha.matches(Regex("[0-9a-f]{64}"))) { "Invalid vendor SHA-256" }
        if (fields.size == 2) {
            require(fields[1].removePrefix("*") == vendorFileName) {
                "Vendor checksum identifies a different installer"
            }
        }
        val destination = installerDirectory.resolve(
            "${ideInfo.installerFilePrefix}-${release.build}${ideInfo.installerFileExt}"
        )
        stageVerifiedArchive(archive, destination, download.size, expectedSha)
        println(
            "MARKFLOW_STARTER_ARCHIVE_REUSE schema=markflow-starter-archive-reuse/v1" +
                " product=${ideInfo.productCode} build=${release.build}" +
                " bytes=${download.size} sha256=$expectedSha" +
                " elapsed_ms=${(System.nanoTime() - start) / 1_000_000}"
        )
        return IdeInstallerFile(destination, release.build)
    }
}

// Copy and hash in one pass. Publish only complete, vendor-verified bytes in
// Starter's own installer directory. A failed verification leaves no archive
// for the normal downloader to mistake for a cache hit.
private fun stageVerifiedArchive(source: Path, destination: Path, bytes: Long, sha256: String) {
    require(Files.isRegularFile(source) && bytes > 0 && Files.size(source) == bytes)
    require(!Files.exists(destination)) { "Starter installer destination already exists" }
    val temporary = Files.createTempFile(destination.parent, ".verified-archive-", ".tmp")
    try {
        val digest = MessageDigest.getInstance("SHA-256")
        DigestInputStream(Files.newInputStream(source), digest).use { input ->
            Files.copy(input, temporary, StandardCopyOption.REPLACE_EXISTING)
        }
        check(Files.size(temporary) == bytes &&
            HexFormat.of().formatHex(digest.digest()) == sha256) {
            "Gradle installer archive does not match official vendor checksum/size"
        }
        Files.move(temporary, destination, StandardCopyOption.ATOMIC_MOVE)
    } finally {
        Files.deleteIfExists(temporary)
    }
}

private fun verifyArchiveStagingNegativeControls() {
    val root = Files.createTempDirectory("markflow-starter-archive-control-")
    val source = root.resolve("source.tar.gz")
    val destination = root.resolve("destination.tar.gz")
    try {
        val data = "archive-proof".toByteArray(StandardCharsets.UTF_8)
        Files.write(source, data)
        val bytes = data.size.toLong()
        val sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data))
        check(runCatching { stageVerifiedArchive(source, destination, bytes + 1, sha) }.isFailure)
        check(Files.notExists(destination))
        check(runCatching { stageVerifiedArchive(source, destination, bytes, "0".repeat(64)) }.isFailure)
        check(Files.notExists(destination))
        stageVerifiedArchive(source, destination, bytes, sha)
        check(Files.readAllBytes(destination).contentEquals(data))
        check(!Files.isSameFile(source, destination))
        check(runCatching { stageVerifiedArchive(source, destination, bytes, sha) }.isFailure)
        check(Files.readAllBytes(source).contentEquals(data) && Files.readAllBytes(destination).contentEquals(data))
        println("MARKFLOW_STARTER_ARCHIVE_NEGATIVE_CONTROLS PASS")
    } finally {
        Files.deleteIfExists(destination)
        Files.deleteIfExists(source)
        Files.delete(root)
    }
}
