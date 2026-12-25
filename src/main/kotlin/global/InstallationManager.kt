package global

import file.CompilerRelease
import file.Download
import file.ZipArchiveExtractor
import file.clearFolder
import logging.KotlinLogging
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.jar.JarFile


/**
 * Manages the global Wurst installation located inside the ~/.wurst directory
 */
object InstallationManager {
    private val log = KotlinLogging.logger {}
    private const val FOLDER_PATH = ".wurst"
    private const val COMPILER_FILE_NAME = "wurstscript.jar"
    private const val LANGUAGE_AGENT_DOC_ENTRY = "agent-docs/WURST_LANGUAGE.md"
    private const val GRILL_JAR_NAME = "grill.jar"
    private const val LEGACY_GRILL_JAR_NAME = "WurstSetup.jar"

    val installDir: Path get() = configuredInstallDir()
    val compilerDir: Path get() = installDir.resolve("wurst-compiler")
    val runtimeDir: Path get() = installDir.resolve("wurst-runtime")
    val grillDir: Path get() = installDir.resolve("grill-cli")
    val compilerJar: Path get() = compilerDir.resolve(COMPILER_FILE_NAME)
    val legacyCompilerJar: Path get() = installDir.resolve(COMPILER_FILE_NAME)
    val grillJar: Path get() = grillDir.resolve(GRILL_JAR_NAME)
    val legacyGrillJar: Path get() = installDir.resolve(LEGACY_GRILL_JAR_NAME)
    val wurstscriptLauncher: Path get() = installDir.resolve(if (isWindows()) "wurstscript.cmd" else "wurstscript")
    val grillLauncher: Path get() = installDir.resolve(if (isWindows()) "grill.cmd" else "grill")
    val bundledJava: Path get() = runtimeDir.resolve("bin").resolve(if (isWindows()) "java.exe" else "java")

    var wurstConfig: WurstConfigData? = null

    var status = InstallationStatus.NOT_INSTALLED

    fun verifyInstallation(target: CompilerRelease? = null): InstallationStatus {
        val jar = detectCompilerJar()
        status = if (jar == null) {
            InstallationStatus.NOT_INSTALLED
        } else {
            ensureCompilerAgentDocs(jar)
            when {
                target == null -> InstallationStatus.INSTALLED_UNKNOWN
                target.isCurrent(compilerVersion(Paths.get(bundledJavaCommand()), jar)) -> InstallationStatus.INSTALLED_UPTODATE
                else -> InstallationStatus.INSTALLED_OUTDATED
            }
        }
        return status
    }

    private fun compilerVersion(java: Path, jar: Path): String {
        val process = ProcessBuilder(java.toString(), "-jar", jar.toString(), "-version")
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val output = process.inputStream.bufferedReader().use { it.readText().trim() }
        return if (process.waitFor() == 0) output else ""
    }

    fun handleUpdate(release: CompilerRelease) {
        log.info("⏬ Downloading WurstScript ${release.version}")
        Download.downloadCompiler(release) { archive ->
            Files.createDirectories(installDir)
            val stage = Files.createTempDirectory(installDir, ".compiler-")
            try {
                if (!ZipArchiveExtractor.extractArchive(archive, stage, skipLockedFiles = false)) {
                    throw IOException("Could not extract WurstScript ${release.version}")
                }
                installPackage(stage, release)
            } finally {
                clearFolder(stage)
                Files.deleteIfExists(stage)
            }
        }
        ensureCompilerAgentDocs(compilerJar)
        ensureGrillJarInstalled()
        if (status == InstallationStatus.NOT_INSTALLED) wurstConfig = WurstConfigData()
        status = InstallationStatus.INSTALLED_UPTODATE
        log.info("✔ Installed WurstScript ${release.version} to $installDir")
    }

    private fun installPackage(stage: Path, release: CompilerRelease) {
        val runtime = stage.resolve("wurst-runtime")
        val java = runtime.resolve("bin").resolve(bundledJava.fileName)
        val jar = stage.resolve("wurst-compiler").resolve(COMPILER_FILE_NAME)
        if (!Files.isRegularFile(jar) || !Files.isRegularFile(java)) {
            throw IOException("Incomplete WurstScript ${release.version} package")
        }
        // The launcher runs Grill on this JVM. Overwriting mapped modules can leave a mixed runtime.
        val inUse = Files.exists(bundledJava) && Files.isSameFile(bundledJava,
            Paths.get(System.getProperty("java.home"), "bin", bundledJava.fileName.toString()))
        if (!isWindows()) {
            makeExecutable(stage.resolve("grill"))
            makeExecutable(stage.resolve("wurstscript"))
            makeExecutable(java)
            val helper = runtime.resolve("lib/jspawnhelper")
            if (Files.exists(helper)) makeExecutable(helper)
        }
        if (compilerVersion(if (inUse) bundledJava else java, jar) != release.version) {
            throw IOException("Cannot run WurstScript ${release.version}. Update the bundled Java runtime through the VS Code extension.")
        }
        if (inUse) log.info("Keeping the compatible Java runtime that is running Grill.")
        val files = Files.list(stage).use { paths ->
            paths.filter { !inUse || it != runtime }.toList()
        }
        installFiles(files, installDir)
    }

    private fun makeExecutable(path: Path) {
        if (!Files.isExecutable(path) && !path.toFile().setExecutable(true)) {
            throw IOException("Could not make $path executable")
        }
    }

    fun ensureGrillJarInstalled() {
        val ownJar = resolveOwnJar() ?: return
        Files.createDirectories(grillDir)
        if (ownJar != grillJar) {
            Files.copy(ownJar, grillJar, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        try {
            Files.deleteIfExists(legacyGrillJar)
        } catch (_: Exception) {
        }
    }

	fun handleRemove(): Boolean {
		val jarInUse = detectCompilerJar()?.let { !Files.isWritable(it) } ?: false
		if (jarInUse) {
			log.error("❌ Cannot remove WurstScript: compiler jar is in use. Close VSCode and any running Wurst instances first.")
			return false
		}
		removeCompilerInstall()
		verifyInstallation()
		if (status != InstallationStatus.NOT_INSTALLED) {
			log.error("❌ WurstScript could not be completely removed.")
			return false
		}
		log.info("WurstScript has been removed.")
		return true
	}

    private fun removeCompilerInstall() {
        clearFolder(compilerDir)
        tryDelete(compilerDir)
        tryDelete(legacyCompilerJar)
        tryDelete(wurstscriptLauncher)
    }

    private fun tryDelete(path: Path) {
        try {
            Files.deleteIfExists(path)
        } catch (e: Exception) {
            log.warn("Could not remove $path: ${e.message}")
        }
    }


		fun getCompilerPath(): String {
			return (detectCompilerJar() ?: compilerJar).toAbsolutePath().toString()
		}

    fun compilerLaunchCommand(vararg extraArgs: String): Array<String> {
        val compiler = detectCompilerJar() ?: compilerJar
        val java = bundledJavaCommand()
        return arrayOf(java, "-jar", compiler.toAbsolutePath().toString(), *extraArgs)
    }

    /** Runs [mainClass] from the installed compiler jar, for its entry points other than the compiler's main. */
    fun compilerClassCommand(mainClass: String, vararg extraArgs: String): List<String> {
        val compiler = detectCompilerJar() ?: compilerJar
        return listOf(bundledJavaCommand(), "-cp", compiler.toAbsolutePath().toString(), mainClass, *extraArgs)
    }

    private fun bundledJavaCommand(): String {
        return if (Files.exists(bundledJava) && Files.isExecutable(bundledJava)) {
            bundledJava.toAbsolutePath().toString()
        } else {
            "java"
        }
    }

    private fun detectCompilerJar(): Path? {
        return when {
            Files.exists(compilerJar) -> compilerJar
            Files.exists(legacyCompilerJar) -> legacyCompilerJar
            else -> null
        }
    }

    private fun ensureCompilerAgentDocs(compilerJar: Path) {
        try {
            JarFile(compilerJar.toFile()).use { jar ->
                val docsDir = compilerDir.resolve("agent-docs")
                val docsFile = docsDir.resolve("WURST_LANGUAGE.md")
                val entry = jar.getJarEntry(LANGUAGE_AGENT_DOC_ENTRY)
                if (entry == null) {
                    // A compiler downgrade may remove the resource. Do not leave docs from the old compiler
                    // in place, or generated projects could use language guidance for the wrong version.
                    Files.deleteIfExists(docsFile)
                    return
                }
                Files.createDirectories(docsDir)
                jar.getInputStream(entry).use { input ->
                    Files.copy(
                        input,
                        docsFile,
                        StandardCopyOption.REPLACE_EXISTING
                    )
                }
            }
        } catch (e: Exception) {
            log.warn("Could not extract compiler agent docs: ${e.message}")
        }
    }

    private fun resolveOwnJar(): Path? {
        return try {
            val url = InstallationManager::class.java.protectionDomain.codeSource.location
            val ownFile = Paths.get(url.toURI())
            if (Files.exists(ownFile) && ownFile.toString().endsWith(".jar")) ownFile else null
        } catch (_: Exception) {
            null
        }
    }

    private fun configuredInstallDir(): Path {
        val override = System.getProperty("wurst.install.dir").orEmpty().trim()
        if (override.isNotEmpty()) {
            return Paths.get(override)
        }
        return Paths.get(System.getProperty("user.home"), FOLDER_PATH)
    }

    private fun isWindows(): Boolean = System.getProperty("os.name").contains("windows", true)

		enum class InstallationStatus {
        NOT_INSTALLED,
        INSTALLED_UNKNOWN,
        INSTALLED_OUTDATED,
        INSTALLED_UPTODATE
    }

}
