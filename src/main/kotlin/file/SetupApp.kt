package file

import config.CONFIG_FILE_NAME
import config.ScriptMode
import config.WurstProjectConfig
import config.WurstProjectBuildMapData
import config.WurstProjectConfigData
import config.newProjectConfig
import config.withAddedDependency
import config.withDependencies
import config.withRemovedDependency
import config.withWc3Patch
import global.InstallationManager
import global.Log
import logging.KotlinLogging
import net.ConnectionManager
import org.slf4j.LoggerFactory
import org.eclipse.jgit.api.Git
import java.awt.GraphicsEnvironment
import java.io.IOException
import java.net.URL
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.*
import java.util.concurrent.TimeUnit
import javax.swing.JOptionPane


internal data class WurstProcessResult(val exitCode: Int, val output: List<String>)

object SetupApp {
	val DEFAULT_DIR: Path = Paths.get(".")
    private val log = KotlinLogging.logger {}
    lateinit var setup: SetupMain

    internal data class WurstTestSummary(val passed: Int, val total: Int) {
        val condensed: String
            get() = "Tests: $passed/$total passed"
    }

    internal const val AGENTS_TEMPLATE_VERSION = "2026-11-17"
    private const val AGENTS_TEMPLATE_MARKER_PREFIX = "<!-- WURST_AGENTS_TEMPLATE_VERSION:"
    private const val AGENTS_TEMPLATE_MARKER = "<!-- WURST_AGENTS_TEMPLATE_VERSION: $AGENTS_TEMPLATE_VERSION -->"
    private const val AGENTS_TEMPLATE_SOURCE_HINT = "WurstScript Warcraft III map project notes"

    fun handleArgs(setup: SetupMain) {
        this.setup = setup
        DependencyManager.debug = setup.debug
        configureQuietLogging()
        updateGrillJar()
        if (setup.isGUILaunch) {
            val helpText = """
                Grill is now CLI-first. Use the command line to interact with Grill.

                Example commands:
                  grill generate MyProject              Generate a new Wurst project
                  grill generate MyProject --with-ci    Include GitHub Actions workflow
                  grill generate MyProject --script-mode jass --wc3-patch pre1.29
                  grill install                         Install/update project dependencies
                  grill install wurstscript             Install the WurstScript compiler
                  grill build ExampleMap.w3x            Build your project map
                  grill test                            Run project unit tests
                  grill help                            Show all available commands
            """.trimIndent()
            if (GraphicsEnvironment.isHeadless()) {
                log.info(helpText)
            } else {
                JOptionPane.showMessageDialog(null, helpText, "Grill — CLI First", JOptionPane.INFORMATION_MESSAGE)
            }
            ExitHandler.exit(0)
        } else {
            progress("🔥 Grill ${CompileTimeInfo.version}")
            handleCMD()
        }
    }

    private fun configureQuietLogging() {
        val rootLogger = LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME)
        if (rootLogger is ch.qos.logback.classic.Logger) {
            rootLogger.level = if (setup.quiet) ch.qos.logback.classic.Level.ERROR else ch.qos.logback.classic.Level.INFO
        }
    }

    private fun progress(message: String) {
        if (!setup.quiet) {
            log.info(message)
        }
    }

    private fun pass(message: String) {
        if (setup.quiet) {
            println(message)
        } else {
            log.info(message)
        }
    }

    private fun fail(message: String) {
        if (setup.quiet) {
            System.err.println(message)
        } else {
            log.error(message)
        }
    }

    private fun detail(message: String) {
        if (setup.quiet) {
            System.err.println(message)
        } else {
            log.info(message)
        }
    }

	    private fun handleCMD() {
            if (setup.command == CLICommand.TYPECHECK && setup.stopDaemon) {
                TypecheckDaemon(setup.projectRoot).stop()
                pass("Typecheck daemon stopped.")
                ExitHandler.exit(0)
                return
            }
	        // Cold-start lever: only spend network round-trips and a compiler subprocess on commands
	        // that actually consult the installation. help/generate avoid installation checks and stay fast.
	        when {
	            setup.command == CLICommand.INSTALL && setup.commandArg.equals("wurstscript", ignoreCase = true) -> {
	                // Needs to know whether a newer compiler is available online.
	                ConnectionManager.checkWurstBuild()
	                InstallationManager.verifyInstallation()
	            }
	            setup.command == CLICommand.TEST ||
	                setup.command == CLICommand.TYPECHECK ||
	                setup.command == CLICommand.BUILD ||
                    setup.command == CLICommand.RUN ||
                    setup.command == CLICommand.RELOAD ||
                    setup.command == CLICommand.EXPORTOBJECTS -> {
	                // Only needs to know a compiler is present; skip the version subprocess and update check.
	                InstallationManager.verifyInstallation(probeVersion = false)
	            }
	        }
		handleRunArgs()
    }

	private fun handleRunArgs() {
		log.debug("handle runargs")
		val configFile = setup.projectRoot.resolve(CONFIG_FILE_NAME)
		var configData: WurstProjectConfigData? = null
		if (Files.exists(configFile)) {
			configData = WurstProjectConfig.loadProject(
                configFile,
                persistRecovery = setup.command != CLICommand.PATCH
            )!!
		}

		when {
            setup.command == CLICommand.HELP -> {
                log.info("""
                    |Common:
                    |  grill generate MyProject
                    |  grill install
                    |  grill test
                    |  grill build ExampleMap.w3x
                    |  grill run ExampleMap.w3x
                    |  grill run --hot ExampleMap.w3x, then grill reload after each edit (Lua)
                    |
                    |Project commands:
                    |  install [dep|wurstscript|grill]  Install/update dependencies, WurstScript compiler, or Grill itself
                    |  remove  [dep|wurstscript]        Remove a dependency or uninstall WurstScript
                    |  generate <name>                  Generate a new Wurst project in a subfolder
                    |  test [filter]                    Run unit tests, optionally filtered by package/function name
                    |  typecheck                        Check the project using a reusable compiler JVM
                    |  typecheck --no-daemon            Check once in a fresh compiler JVM
                    |  typecheck --stop-daemon          Stop this project's compiler JVM
                    |  outdated                         Check whether project dependencies are up to date
                    |  patch [align]                    Compare project/client patches; align config and stdlib on request
                    |  build <mapfile|map-folder>        Build the project using the given map archive or folder
                    |  run [mapfile|map-folder]          Build and launch the map in Warcraft III
                    |  reload [mapfile|map-folder]       Rebuild and send the edit to the map started by `run --hot` (Lua)
                    |  exportobjects <mapfile|folder>   Export object editor data to Wurst source
                    |
                    |Global options:
                    |  --quiet                          Suppress wurst output; only print errors and final result
                    |  --debug                          Print full stack traces for troubleshooting
                    |
                    |Build options:
                    |  --dev                            Build with compiletime isProductionBuild() = false
                    |
                    |Run options (also accepts build options):
                    |  --wc3-path <dir>                 Override the configured/detected Warcraft III installation
                    |  --hot                            Build for Lua hot reload and start a session for `grill reload`
                    |
                    |Run --hot and reload options:
                    |  --custom-map-data <dir>          Warcraft III CustomMapData folder that payloads are written to
                    |
                    |Generate options:
                    |  --script-mode lua|jass           Script mode (default: lua)
                    |  --wc3-patch <patch>              WC3 patch target: reforged, pre1.29, or jass-history version
                    |  --map-format archive|folder     Starter map storage (default: folder for Reforged)
                    |  --wc3-path <dir>                 Warcraft III install folder for VS Code/run
                    |  --with-agents / --no-agents      Include AGENTS.md (default: no)
                    |  --with-ci / --no-ci              Include GitHub Actions workflow (default: no)
                    |  --with-dep <id>                  Add a curated dependency (repeatable; ids: ${CuratedDependencies.ids.joinToString(", ")})
                    |
                    |Patch options:
                    |  --wc3-path <dir>                 Warcraft III install folder to inspect
                """.trimMargin())
            }
			setup.command == CLICommand.INSTALL -> {
                if (setup.commandArg.isBlank()) {
                    if (configData != null) {
                        configData = ensureProjectPatchRecorded(configData)
                        suggestPatchAlignment(configData)
                        handleUpdateProject(configData)
                    } else {
                        missingProject()
                    }
                } else if (setup.commandArg.lowercase() == "wurstscript") {
					handleInstallWurst()
				} else if (setup.commandArg.lowercase() == "grill") {
                    handleUpdateGrill()
				} else {
					if (configData != null) {
						configData = handleInstallDep(configData)
						configData = ensureProjectPatchRecorded(configData)
						suggestPatchAlignment(configData)
						WurstProjectConfig.saveProjectConfig(setup.projectRoot, configData)
						handleUpdateProject(
                            configData,
                            localDependenciesOnly = DependencyManager.isLocalDependency(
                                DependencyManager.resolveName(setup.commandArg).first
                            )
                        )
					} else {
                        missingProject()
					}
				}
			}
			setup.command == CLICommand.REMOVE -> {
				if (setup.commandArg.lowercase() == "wurstscript") {
					handleRemoveWurst()
				} else {
					if (configData != null) {
						configData = handleRemoveDep(configData)
						WurstProjectConfig.saveProjectConfig(setup.projectRoot, configData)
					} else {
                        missingProject()
					}
				}
			}
			setup.command == CLICommand.GENERATE -> {
                if (!prepareGenerate(setup)) {
                    return
                }
                log.info("✈ Generating project...")
                val projectDir = DEFAULT_DIR.resolve(setup.commandArg)
                val projectName = projectDir.fileName?.toString() ?: setup.commandArg
                val stdlibUrl = stdlibDependencyForPatch(setup.wc3Patch)
                val curatedUrls = setup.curatedDependencyIds.mapNotNull { CuratedDependencies.findById(it)?.url }
                val projectConfig = newProjectConfig(
                    projectName = projectName,
                    dependencies = (listOf(stdlibUrl) + curatedUrls).distinct(),
                    buildMapData = generatedBuildMapData(projectName),
                    scriptMode = setup.scriptMode,
                    wc3Patch = setup.wc3Patch
                )
                val gameRoot = resolveGenerateGamePath(setup, projectConfig.wc3Patch)
                WurstProjectConfig.handleCreate(projectDir, gameRoot, projectConfig, setup.mapFormat.templateBranch)
                ensureCoreJassFiles(projectDir, projectConfig.wc3Patch)
                if (Files.exists(projectDir)) {
                    if (setup.addAgents) downloadAgentsMd(projectDir)
                    if (setup.addGithubWorkflow) writeCiWorkflow(projectDir)
                    printGenerateNextSteps(projectDir, projectConfig, setup.mapFormat, setup.addAgents, setup.addGithubWorkflow, gameRoot)
                }
			}
            setup.command == CLICommand.TEST -> {
                progress("⚗️ Running tests...")
                if (configData == null) {
                    missingProject()
                } else if (InstallationManager.status == InstallationManager.InstallationStatus.NOT_INSTALLED) {
                    missingCompiler()
                } else {
                    testProject(configData)
                }
            }
            setup.command == CLICommand.TYPECHECK -> {
                progress("🔍 Typechecking project...")
                if (configData == null) {
                    missingProject()
                } else if (InstallationManager.status == InstallationManager.InstallationStatus.NOT_INSTALLED) {
                    missingCompiler()
                } else {
                    typecheckProject(configData)
                }
            }
            setup.command == CLICommand.OUTDATED -> {
                if (configData == null) {
                    missingProject()
                }
                checkProjectOutdated(configData)
            }
            setup.command == CLICommand.PATCH -> {
                if (configData == null) {
                    missingProject()
                } else {
                    handlePatchAlignment(configData)
                }
            }
            setup.command == CLICommand.BUILD || setup.command == CLICommand.RUN || setup.command == CLICommand.RELOAD -> {
                val hot = setup.command == CLICommand.RELOAD || (setup.command == CLICommand.RUN && setup.hotReload)
                if (hot && configData != null && configData.scriptMode != ScriptMode.LUA) {
                    fail("❌ Hot reload needs a Lua project (`scriptMode: lua` in wurst.build). " +
                        "For Jass maps use Jass Hot Code Reload (JHCR), a separate tool.")
                    ExitHandler.exit(1)
                }
                if (setup.command == CLICommand.RELOAD) {
                    applyHotRunBuildArgs()
                }
                progress("🔨 Building project...")
                val mapArg = if (setup.commandArg.isBlank()) {
                    val maps = Files.list(setup.projectRoot).use { stream ->
                        stream.filter { p -> p.fileName.toString().let { it.endsWith(".w3x") || it.endsWith(".w3m") } }.toList()
                    }
                    when (maps.size) {
                        0 -> { missingMap(); null }
                        1 -> { log.info("📦 Auto-detected map: ${maps[0].fileName}"); maps[0].fileName.toString() }
                        else -> { multipleMaps(maps); null }
                    }
                } else setup.commandArg
                if (mapArg != null) {
                    if (!Files.exists(setup.projectRoot.resolve(mapArg))) {
                        missingMap(mapArg)
                    } else if (configData == null) {
                        missingProject()
                    } else if (InstallationManager.status == InstallationManager.InstallationStatus.NOT_INSTALLED) {
                        missingCompiler()
                    } else {
                        setup.commandArg = mapArg
                        val client = if (setup.command == CLICommand.RUN) resolveRunClient(configData) else null
                        buildProject(configData, client, hot)
                    }
                }
            }
            setup.command == CLICommand.EXPORTOBJECTS -> {
                progress("Exporting object editor data...")
                val mapArg = if (setup.commandArg.isBlank()) {
                    val maps = findMaps()
                    when (maps.size) {
                        0 -> { missingMap(); null }
                        1 -> { log.info("Auto-detected map: ${maps[0].fileName}"); maps[0].fileName.toString() }
                        else -> { multipleMaps(maps); null }
                    }
                } else setup.commandArg
                if (mapArg != null) {
                    val mapPath = setup.projectRoot.resolve(mapArg)
                    if (!Files.exists(mapPath)) {
                        missingMap(mapArg)
                    } else if (InstallationManager.status == InstallationManager.InstallationStatus.NOT_INSTALLED) {
                        missingCompiler()
                    } else {
                        exportObjects(mapPath)
                    }
                }
            }
            setup.command == CLICommand.SELF_UPDATE -> {
                log.info("🔄 Updating...")
                try {
                    log.info("✅ Update succeeded.")
	                    InstallationManager.ensureGrillJarInstalled()
                    ExitHandler.exit(0)
                } catch(e: Exception) {
                    fail("❌ Grill update failed. Original files might still be in use.")
                    if (setup.debug) {
                        e.printStackTrace()
                    }
                    ExitHandler.exit(1)
                }
			}
		}

	}

    private fun missingProject(): Nothing {
        log.error("❌ This folder is not a Grill project.")
        log.info("Expected: ${setup.projectRoot.resolve(CONFIG_FILE_NAME).toAbsolutePath()}")
        log.info("Try: run `grill generate MyProject` to create a new project, or pass `-projectDir <path>`.")
        ExitHandler.exit(1)
    }

    private fun missingMap(requestedMap: String? = null): Nothing {
        if (requestedMap == null) {
            log.error("❌ No input map specified and no .w3x/.w3m archive or map folder was found in the project root.")
            log.info("Try: put a map in the project root, or run `grill build YourMap.w3x`.")
        } else {
            log.error("❌ Map not found: $requestedMap")
            log.info("Expected: ${setup.projectRoot.resolve(requestedMap).toAbsolutePath()}")
            val maps = findMaps()
            if (maps.isNotEmpty()) {
                log.info("Available maps: ${maps.joinToString { it.fileName.toString() }}")
            }
        }
        ExitHandler.exit(1)
    }

    private fun missingCompiler(): Nothing {
        fail("❌ WurstScript compiler is not installed.")
        detail("Try: grill install wurstscript")
        ExitHandler.exit(1)
    }

    private fun multipleMaps(maps: List<Path>): Nothing {
        log.error("❌ Multiple maps found: ${maps.joinToString { it.fileName.toString() }}")
        log.info("Try: grill build ${maps.first().fileName}")
        ExitHandler.exit(1)
    }

    private fun findMaps(): List<Path> {
        return Files.list(setup.projectRoot).use { stream ->
            stream.filter { p -> p.fileName.toString().let { it.endsWith(".w3x") || it.endsWith(".w3m") } }.toList()
        }
    }

    private fun printGenerateNextSteps(
        projectDir: Path,
        projectConfig: WurstProjectConfigData,
        mapFormat: MapFormat,
        addAgents: Boolean,
        addGithubWorkflow: Boolean,
        gameRoot: Path?
    ) {
        val curated = CuratedDependencies.matching(projectConfig.dependencies)
        val curatedSummary = if (curated.isEmpty()) "none" else curated.joinToString(", ") { it.label }
        log.info("""
            |✅ Created ${projectDir.fileName}
            |
            |Choices:
            |  Script mode: ${(projectConfig.scriptMode ?: ScriptMode.LUA).name.lowercase()}
            |  WC3 patch: ${CoreJassProvider.describePatch(projectConfig.wc3Patch ?: CoreJassProvider.DEFAULT_PATCH)}
            |  Map storage: ${if (mapFormat == MapFormat.FOLDER) "folder (.w3x directory)" else "archive (.w3x file)"}
            |  Warcraft III: ${gameRoot?.toAbsolutePath()?.normalize() ?: "not configured"}
            |  Stdlib: ${if (projectConfig.dependencies.any { it.endsWith(":pre1.29") }) "pre1.29" else "current"}
            |  Curated dependencies: $curatedSummary
            |  AGENTS.md: ${yesNo(addAgents)}
            |  GitHub Actions CI: ${yesNo(addGithubWorkflow)}
            |
            |Next:
            |  code ./${projectDir.fileName}
        """.trimMargin())
    }


    private fun resolveGenerateGamePath(setup: SetupMain, wc3Patch: String?): Path? {
        if (setup.gamePathOptedOut) {
            log.info("Warcraft III path: not configured by choice.")
            return null
        }
        val gameRoot = setup.gamePath ?: Wc3ClientDetector.detectGameRoot()
        val clientInfo = Wc3ClientDetector.inspectGameRoot(gameRoot)
        if (clientInfo == null) {
            if (setup.gamePathExplicit) {
                log.warn("Warcraft III path was set to ${setup.gamePath}, but no supported executable was found there.")
            } else {
                log.info("Warcraft III path: not detected. Set it later in VS Code or rerun generate with --wc3-path <dir>.")
            }
            return null
        }
        // The success path is reported once in the final generate summary, so only surface
        // a client/patch mismatch here (an actionable issue) rather than re-logging the path.
        Wc3ClientDetector.mismatchMessage(wc3Patch, clientInfo)?.let { log.warn(it) }
        return clientInfo.root
    }

    private fun yesNo(value: Boolean): String {
        return if (value) "yes" else "no"
    }

    private fun printCompilerFailure(commandName: String, result: WurstProcessResult) {
        if (printPjassFailure(result.output)) {
            return
        }
        if (setup.quiet) {
            val diagnostics = quietCompilerFailureOutput(result.output, setup.debug)
            diagnostics.forEach { System.err.println(it) }
            fail("❌ Wurst $commandName failed. (Errors: ${quietCompilerErrorCount(result.output, diagnostics)})")
            return
        }
        fail("❌ Wurst $commandName failed.")
        detail("Exit code: ${result.exitCode}")
        detail("Try: rerun with `--quiet` for a shorter error log, or `--debug` for troubleshooting details.")
    }

    private fun printPjassFailure(output: List<String>): Boolean {
        val text = output.joinToString("\n")
        val isPjassFailure = text.contains("Pjass execution error", true) ||
            (text.contains("Cannot run program", true) && text.contains("pjass", true))
        if (!isPjassFailure) {
            return false
        }

        val tried = Regex("Cannot run program \"([^\"]+)\"").find(text)?.groupValues?.get(1)
        val reason = output.firstOrNull {
            it.contains("Permission denied", true) ||
                it.contains("posix_spawn failed", true) ||
                it.contains("Cannot run program", true)
        }?.trim()

        fail("❌ PJass failed to run.")
        if (tried != null) {
            detail("Tried: $tried")
        }
        if (reason != null) {
            detail("Reason: $reason")
        }
        detail("Try: check that the bundled pjass binary is executable and that its temp directory allows execution.")
        detail("Tip: rerun with `--debug` if you need the full Java error.")
        return true
    }

    internal fun quietCompilerFailureOutput(output: List<String>, debug: Boolean): List<String> {
        return if (debug) output else quietCompilerDiagnostics(output)
    }

    internal fun quietCompilerDiagnostics(output: List<String>): List<String> {
        val diagnostics = ArrayList<String>()
        var pendingVerboseError: MatchResult? = null
        var preservingTestFailureDetails = false

        for (rawLine in output) {
            val line = rawLine.trimEnd()
            if (line.isBlank() || isNoisyCompilerVersionLine(line) || isQuietCompilerNoiseLine(line)) {
                continue
            }

            val verboseError = Regex("""^Error in File (.+):(\d+):\s*$""").find(line.trim())
            if (verboseError != null) {
                pendingVerboseError = verboseError
                continue
            }

            if (pendingVerboseError != null) {
                diagnostics.add(
                    "Error ${pendingVerboseError.groupValues[1]}:${pendingVerboseError.groupValues[2]}: ${line.trim()}"
                )
                pendingVerboseError = null
                continue
            }

            if (preservingTestFailureDetails && isQuietTestFailureDetailLine(line)) {
                diagnostics.add(line)
                continue
            }

            if (isQuietCompilerDiagnosticLine(line)) {
                diagnostics.add(line)
                if (isQuietTestFailureHeader(line)) {
                    preservingTestFailureDetails = true
                }
            }
        }

        return diagnostics.distinct()
    }

    internal fun quietCompilerErrorCount(
        output: List<String>,
        diagnostics: List<String> = quietCompilerDiagnostics(output)
    ): Int {
        output.asSequence()
            .map { Regex("""^Errors:\s*(\d+)\s*$""").find(it.trim()) }
            .filterNotNull()
            .firstOrNull()
            ?.let { return it.groupValues[1].toIntOrNull() ?: diagnostics.size.coerceAtLeast(1) }

        return diagnostics.count {
            it.startsWith("Error ", ignoreCase = true) ||
                it.startsWith("FAILED ", ignoreCase = true) ||
                it.contains(" exception", ignoreCase = true) ||
                it.contains("Pjass", ignoreCase = true)
        }.coerceAtLeast(1)
    }

    internal fun wurstTestSummary(output: List<String>): WurstTestSummary? {
        val patterns = listOf(
            Regex("""^Tests:\s*(\d+)/(\d+)\s+passed\s*$""", RegexOption.IGNORE_CASE),
            Regex("""^Tests succeeded:\s*(\d+)/(\d+)\s*$""", RegexOption.IGNORE_CASE)
        )
        return output.asReversed().asSequence()
            .map { it.trim() }
            .mapNotNull { line -> patterns.firstNotNullOfOrNull { it.matchEntire(line) } }
            .mapNotNull { match ->
                val passed = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                val total = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
                WurstTestSummary(passed, total)
            }
            .firstOrNull()
    }

    internal fun isSuccessfulTestRun(exitCode: Int, output: List<String>): Boolean {
        val summary = wurstTestSummary(output) ?: return false
        return exitCode == 0 && summary.total > 0 && summary.passed == summary.total
    }

    private fun isQuietCompilerDiagnosticLine(line: String): Boolean {
        return line.startsWith("Error ", ignoreCase = true) ||
            line.startsWith("FAILED ", ignoreCase = true) ||
            line.contains(" assertion", ignoreCase = true) ||
            line.contains("Exception", ignoreCase = true) ||
            line.contains("Pjass", ignoreCase = true)
    }

    private fun isQuietTestFailureHeader(line: String): Boolean {
        return line.trim().equals("FAILED assertion:", ignoreCase = true)
    }

    private fun isQuietTestFailureDetailLine(line: String): Boolean {
        val trimmed = line.trim()
        return trimmed.startsWith("Test failed:", ignoreCase = true) ||
            trimmed.contains(" inside call ", ignoreCase = true) ||
            trimmed.contains(" when calling ", ignoreCase = true)
    }

    private fun isQuietCompilerNoiseLine(line: String): Boolean {
        val trimmed = line.trim()
        return trimmed.startsWith("Warning", ignoreCase = true) ||
            trimmed.matches(Regex("""^Errors:\s*\d+\s*$""")) ||
            trimmed.matches(Regex("""^Warnings:\s*\d+\s*$""")) ||
            trimmed.matches(Regex("""^Tests:\s*\d+/\d+\s+passed\s*$""", RegexOption.IGNORE_CASE)) ||
            trimmed.startsWith("compilation finished", ignoreCase = true) ||
            trimmed.startsWith("Running tests", ignoreCase = true) ||
            trimmed.startsWith("Finished running tests", ignoreCase = true)
    }

    private fun isNoisyCompilerVersionLine(line: String): Boolean {
        val trimmed = line.trim()
        return trimmed == "Warning: Ignoring unknown wc3Patch in wurst.build: ${CoreJassProvider.DEFAULT_PATCH}" ||
            trimmed.startsWith("Warning: Ignoring unknown wc3Patch in wurst.build:") ||
            trimmed.startsWith("Warning: Wurst compiler failed to determine game version") ||
            trimmed.contains("VersionExtractionException: Failed to extract executable version data") ||
            trimmed.startsWith("at net.moonlightflower.wc3libs.misc.exeversion.") ||
            trimmed.startsWith("at net.moonlightflower.wc3libs.bin.GameExe.") ||
            trimmed.startsWith("at net.moonlightflower.wc3libs.port.") ||
            trimmed.startsWith("at de.peeeq.wurstio.utils.W3InstallationData.discoverVersion") ||
            trimmed.startsWith("at de.peeeq.wurstio.utils.W3InstallationData.<init>") ||
            trimmed.startsWith("at de.peeeq.wurstio.languageserver.requests.MapRequest.getBestW3InstallationData") ||
            trimmed.startsWith("at de.peeeq.wurstio.languageserver.requests.MapRequest.<init>") ||
            trimmed.startsWith("at de.peeeq.wurstio.languageserver.requests.CliBuildMap.<init>") ||
            trimmed.startsWith("at de.peeeq.wurstio.Main.main") ||
            trimmed.startsWith("at dorkbox.peParser.PE") ||
            trimmed.startsWith("Caused by: java.lang.NullPointerException") ||
            trimmed.matches(Regex("""\.\.\. \d+ more"""))
    }

    internal var generatePrompt: ((String, String?) -> String?)? = null
    internal var installPatchPrompt: ((String, String?) -> String?)? = null

    internal fun prepareGenerate(setup: SetupMain): Boolean {
        val prompt = generatePrompt ?: terminalPrompt()

        while (setup.commandArg.isBlank()) {
            val projectName = prompt("Project name", null)?.trim() ?: return false
            if (projectName.isBlank()) {
                log.error("Project name cannot be empty.")
            } else {
                setup.commandArg = projectName
            }
        }

        runWizard(setup, prompt, useInteractiveMenus = generatePrompt == null && TerminalMenu.canUseInteractive())
        return true
    }

    private fun terminalPrompt(): (String, String?) -> String? {
        val console = System.console()
        if (console == null) {
            // Non-console stdin is script input; keep EOF/default generation quiet.
            return prompt@ { _, default ->
                val input = readlnOrNull()?.trim() ?: return@prompt default
                input.ifEmpty { default }
            }
        }

        return { message, default ->
            if (default == null) {
                console.writer().print("$message: ")
            } else {
                console.writer().print("$message [$default]: ")
            }
            console.writer().flush()
            val input = console.readLine()?.trim() ?: ""
            input.ifEmpty { default }
        }
    }

    private fun runWizard(setup: SetupMain, prompt: (String, String?) -> String?, useInteractiveMenus: Boolean) {
        setup.scriptMode = selectScriptMode(prompt, setup.scriptMode, useInteractiveMenus)
        setup.wc3Patch = selectPatchVersion(
            prompt,
            intro = "WC3 patch choices:",
            useInteractiveMenus = useInteractiveMenus,
            currentPatch = setup.wc3Patch
        )
        if (!setup.mapFormatExplicit) {
            setup.mapFormat = recommendedMapFormat(setup.wc3Patch)
        }
        setup.mapFormat = selectMapFormat(prompt, setup.mapFormat, useInteractiveMenus)
        setup.gamePathOptedOut = false
        setup.gamePath = selectGamePath(setup, prompt, setup.wc3Patch, setup.gamePath)

        val agentsDefault = if (setup.addAgents) "Y" else "N"
        val agentsInput = prompt("Add AGENTS.md?", agentsDefault) ?: agentsDefault
        setup.addAgents = agentsInput.lowercase() == "y"

        val ciDefault = if (setup.addGithubWorkflow) "Y" else "N"
        val ciInput = prompt("Add GitHub Actions CI?", ciDefault) ?: ciDefault
        setup.addGithubWorkflow = ciInput.lowercase() == "y"

        setup.curatedDependencyIds = selectCuratedDependencies(prompt, setup.curatedDependencyIds).toMutableList()
    }
    internal fun recommendedMapFormat(wc3Patch: String?): MapFormat =
        if (CoreJassProvider.isReforgedPatch(wc3Patch)) MapFormat.FOLDER else MapFormat.ARCHIVE

    private fun selectMapFormat(
        prompt: (String, String?) -> String?,
        current: MapFormat,
        useInteractiveMenus: Boolean,
    ): MapFormat {
        val choices = listOf(
            TerminalMenu.Choice(MapFormat.FOLDER, "${MapFormat.FOLDER.label} (recommended for Reforged)"),
            TerminalMenu.Choice(MapFormat.ARCHIVE, "${MapFormat.ARCHIVE.label} (recommended for classic/legacy)"),
        )
        if (useInteractiveMenus) {
            TerminalMenu.choose("Map storage format:", choices, choices.indexOfFirst { it.value == current })?.let { return it }
        }
        val answer = prompt("Map storage (archive/folder)", current.cliName)?.lowercase()
        return MapFormat.parse(answer.orEmpty()) ?: current
    }

    private fun selectCuratedDependencies(
        prompt: (String, String?) -> String?,
        preselectedIds: List<String>
    ): List<String> {
        val catalog = CuratedDependencies.all
        if (catalog.isEmpty()) {
            return preselectedIds
        }

        log.info("Curated dependencies (optional extras beyond the standard library):")
        val selected = LinkedHashSet(preselectedIds)
        for (dependency in catalog) {
            val default = if (selected.contains(dependency.id)) "Y" else "N"
            val answer = prompt("Add ${dependency.summary}?", default) ?: default
            if (answer.trim().lowercase() == "y") {
                selected.add(dependency.id)
            } else {
                selected.remove(dependency.id)
            }
        }
        return selected.toList()
    }

    private fun selectGamePath(
        setup: SetupMain,
        prompt: (String, String?) -> String?,
        wc3Patch: String?,
        currentPath: Path?
    ): Path? {
        val detected = currentPath ?: Wc3ClientDetector.detectGameRoot()
        val detectedInfo = Wc3ClientDetector.inspectGameRoot(detected)
        if (detectedInfo != null) {
            log.info("Detected Warcraft III: ${Wc3ClientDetector.describe(detectedInfo)}")
            Wc3ClientDetector.mismatchMessage(wc3Patch, detectedInfo)?.let { log.warn(it) }
        } else {
            log.info("No Warcraft III installation was detected automatically.")
        }

        val default = detected?.toAbsolutePath()?.normalize()?.toString() ?: "none"
        val answer = prompt("Warcraft III directory (or none)", default)?.trim() ?: return detected
        if (answer.equals("none", ignoreCase = true) || answer.equals("skip", ignoreCase = true)) {
            setup.gamePathOptedOut = true
            return null
        }
        val selected = Paths.get(answer).toAbsolutePath().normalize()
        val selectedInfo = Wc3ClientDetector.inspectGameRoot(selected)
        if (selectedInfo == null) {
            log.warn("No supported Warcraft III executable found in $selected. You can fix wurst.wc3path later in .vscode/settings.json.")
            setup.gamePathOptedOut = true
            return null
        }
        Wc3ClientDetector.mismatchMessage(wc3Patch, selectedInfo)?.let { log.warn(it) }
        return selectedInfo.root
    }

    internal fun stdlibDependencyForPatch(wc3Patch: String?): String {
        // wurstStdlib2 keeps era-specific branches. pre-1.24 must come first: it is a subset of pre-1.29,
        // and those oldest patches need the further-reduced pre1.24 stdlib (no APIs added in 1.24+).
        return when {
            CoreJassProvider.isPre124(wc3Patch) -> "https://github.com/wurstscript/wurstStdlib2:pre1.24"
            // Classic 1.29–1.31 lacks Reforged natives used by the v2.0 library.
            CoreJassProvider.isPre129Patch(wc3Patch) || CoreJassProvider.isClassicPatch(wc3Patch) ->
                "https://github.com/wurstscript/wurstStdlib2:pre1.29"
            CoreJassProvider.isV3OrLaterPatch(wc3Patch) -> "https://github.com/wurstscript/wurstStdlib2"
            else -> "https://github.com/wurstscript/wurstStdlib2:v2.0"
        }
    }

    internal fun alignedProjectConfig(configData: WurstProjectConfigData, patchTarget: String): WurstProjectConfigData {
        return alignOfficialStdlibDependency(configData.withWc3Patch(patchTarget), patchTarget)
    }

    internal fun alignOfficialStdlibDependency(configData: WurstProjectConfigData, patchTarget: String): WurstProjectConfigData {
        val expectedStdlib = stdlibDependencyForPatch(patchTarget)
        val dependencies = configData.dependencies.map { dependency ->
            if (isOfficialStdlibDependency(dependency)) expectedStdlib else dependency
        }.distinct()
        return configData.withDependencies(dependencies)
    }

    private fun isOfficialStdlibDependency(dependency: String): Boolean {
        val prefix = "https://github.com/wurstscript/wurstStdlib2"
        if (!dependency.startsWith(prefix, ignoreCase = true)) {
            return false
        }
        val suffix = dependency.substring(prefix.length)
        val normalizedSuffix = if (suffix.startsWith(".git", ignoreCase = true)) suffix.substring(4) else suffix
        return normalizedSuffix.isBlank() || normalizedSuffix.startsWith(":")
    }

    private fun handlePatchAlignment(configData: WurstProjectConfigData) {
        val action = setup.commandArg.trim().lowercase()
        if (action.isNotBlank() && action != "align") {
            fail("Unknown patch action: ${setup.commandArg}. Use `grill patch` or `grill patch align`.")
            ExitHandler.exit(1)
            return
        }

        val configuredPath = WurstProjectConfig.configuredGamePath(setup.projectRoot)
        val gameRoot = setup.gamePath ?: configuredPath ?: Wc3ClientDetector.detectGameRoot()
        val clientInfo = Wc3ClientDetector.inspectGameRoot(gameRoot)
        if (clientInfo == null) {
            fail("No Warcraft III installation was found. Use `grill patch --wc3-path <dir>`.")
            ExitHandler.exit(1)
            return
        }

        val detectedPatch = clientInfo.patchTarget
        val currentPatch = CoreJassProvider.patchLine(configData.wc3Patch)
        log.info("Project patch: ${currentPatch ?: configData.wc3Patch ?: "not configured"}")
        log.info("Detected client: ${Wc3ClientDetector.describe(clientInfo)}")
        if (detectedPatch == null) {
            fail("The exact Warcraft III patch could not be mapped to a supported target. No files were changed.")
            ExitHandler.exit(1)
            return
        }

        val alignedConfig = alignedProjectConfig(configData, detectedPatch)
        val configNeedsAlignment = alignedConfig != configData
        val coreJassNeedsRefresh = CoreJassProvider.managedFilesNeedRefresh(setup.projectRoot, detectedPatch)
        if (!configNeedsAlignment && !coreJassNeedsRefresh) {
            pass("Project is already aligned with Warcraft III $detectedPatch.")
            return
        }
        if (action != "align") {
            if (configNeedsAlignment) {
                log.info("Alignment available: ${currentPatch ?: "unconfigured"} -> $detectedPatch")
            }
            if (coreJassNeedsRefresh) {
                log.info("Managed core JASS needs to be refreshed for $detectedPatch.")
            }
            log.info("Run `grill patch align` to update wurst.build, stdlib, and core JASS.")
            return
        }

        ensureCoreJassFiles(setup.projectRoot, detectedPatch)
        if (configNeedsAlignment) {
            val buildFile = setup.projectRoot.resolve(CONFIG_FILE_NAME)
            Files.copy(buildFile, buildFile.resolveSibling("$CONFIG_FILE_NAME.bak"), StandardCopyOption.REPLACE_EXISTING)
            WurstProjectConfig.handleUpdate(setup.projectRoot, clientInfo.root, alignedConfig)
            pass("Aligned project with Warcraft III $detectedPatch. Previous config: $CONFIG_FILE_NAME.bak")
        } else {
            pass("Refreshed managed core JASS for Warcraft III $detectedPatch.")
        }
    }

    private fun suggestPatchAlignment(configData: WurstProjectConfigData) {
        val configuredPath = WurstProjectConfig.configuredGamePath(setup.projectRoot)
        val gameRoot = setup.gamePath ?: configuredPath ?: Wc3ClientDetector.detectGameRoot()
        val clientInfo = Wc3ClientDetector.inspectGameRoot(gameRoot) ?: return
        Wc3ClientDetector.mismatchMessage(configData.wc3Patch, clientInfo)?.let(log::warn)
    }

    internal fun generatedBuildMapData(projectName: String): WurstProjectBuildMapData {
        val mapName = projectName.trim().ifBlank { "Unnamed" }
        return WurstProjectBuildMapData(
            mapName,
            "$mapName.w3x",
            defaultAuthorName(),
            null,
            null,
            emptyList(),
            emptyList()
        )
    }

    private fun defaultAuthorName(): String {
        val systemUser = System.getProperty("user.name").orEmpty().trim()
        if (systemUser.isNotBlank()) {
            return systemUser
        }
        return Paths.get(System.getProperty("user.home").orEmpty()).fileName?.toString()?.ifBlank { "Unknown" } ?: "Unknown"
    }

    private fun selectScriptMode(
        prompt: (String, String?) -> String?,
        defaultMode: ScriptMode,
        useInteractiveMenus: Boolean
    ): ScriptMode {
        if (useInteractiveMenus) {
            TerminalMenu.choose(
                title = "Script mode",
                choices = listOf(
                    TerminalMenu.Choice(ScriptMode.LUA, "lua"),
                    TerminalMenu.Choice(ScriptMode.JASS, "jass")
                ),
                defaultIndex = if (defaultMode == ScriptMode.JASS) 1 else 0
            )?.let { return it }
        }

        log.info("Script mode choices:")
        log.info("  1. lua")
        log.info("  2. jass")

        while (true) {
            val defaultValue = defaultMode.name.lowercase()
            val answer = prompt("Script mode (number/name)", defaultValue)?.trim()
            if (answer.isNullOrBlank()) {
                return defaultMode
            }
            when (answer.lowercase()) {
                "1", "lua" -> return ScriptMode.LUA
                "2", "jass" -> return ScriptMode.JASS
                else -> log.error("Unsupported script mode: $answer. Choose 1/lua or 2/jass.")
            }
        }
    }

    private fun ensureProjectPatchRecorded(configData: WurstProjectConfigData): WurstProjectConfigData {
        val currentPatch = configData.wc3Patch
        if (currentPatch.isNullOrBlank()) {
            val selectedPatch = selectPatchVersionForInstall()
            log.info("WC3 patch recorded in wurst.build: $selectedPatch")
            return alignOfficialStdlibDependency(configData.withWc3Patch(selectedPatch), selectedPatch)
        }

        val normalizedPatch = CoreJassProvider.normalizePatchInput(currentPatch)
        val normalizedConfig = if (normalizedPatch != currentPatch) {
            configData.withWc3Patch(normalizedPatch)
        } else {
            configData
        }
        return alignOfficialStdlibDependency(normalizedConfig, normalizedPatch)
    }

    internal fun selectPatchVersionForInstall(): String {
        return selectPatchVersion(
            installPatchPrompt ?: terminalPrompt(),
            intro = "No WC3 patch is recorded in wurst.build yet.",
            useInteractiveMenus = installPatchPrompt == null,
            currentPatch = null
        )
    }

    private fun selectPatchVersion(
        prompt: (String, String?) -> String?,
        intro: String,
        useInteractiveMenus: Boolean,
        currentPatch: String?
    ): String {
        val bundledVersions = CoreJassProvider.supportedPatches
        val recommended = CoreJassProvider.recommendedPatchOptions(bundledVersions)
        val patchTargets = CoreJassProvider.supportedPatches
        val exactVersions by lazy { CoreJassProvider.fetchJassHistoryVersions() }
        val normalizedCurrentPatch = currentPatch?.let(CoreJassProvider::normalizePatchInput)
        val defaultPatch = when {
            normalizedCurrentPatch != null && CoreJassProvider.isSupportedPatch(normalizedCurrentPatch) -> normalizedCurrentPatch
            else -> recommended.firstOrNull() ?: CoreJassProvider.DEFAULT_PATCH
        }
        val browseAll = "__browse_all__"
        val visibleRecommended = (listOf(defaultPatch) + recommended).distinct()

        if (useInteractiveMenus) {
            while (true) {
                val choices = visibleRecommended.map { TerminalMenu.Choice(it, CoreJassProvider.describePatch(it)) } +
                    TerminalMenu.Choice(browseAll, "Browse all supported patch targets...") +
                    TerminalMenu.Choice("__browse_exact__", "Advanced: browse exact jass-history dumps...")
                val selection = TerminalMenu.choose(
                    title = intro,
                    choices = choices,
                    defaultIndex = visibleRecommended.indexOf(defaultPatch).takeIf { it >= 0 } ?: 0
                )
                when {
                    selection == null -> return defaultPatch
                    selection == browseAll -> browsePatchVersionsInteractive("WC3 patch targets", patchTargets)?.let { return it }
                    selection == "__browse_exact__" -> browsePatchVersionsInteractive("Exact jass-history dumps", exactVersions)?.let { return it }
                    else -> return selection
                }
            }
        }

        log.info(intro)
        log.info("Recommended patch choices:")
        visibleRecommended.forEachIndexed { index, patch ->
            log.info("  ${index + 1}. ${CoreJassProvider.describePatch(patch)}")
        }
        if (patchTargets.isNotEmpty()) {
            log.info("Type `more` to browse supported patch targets.")
        }
        log.info("Type `exact` to browse raw jass-history dump folders.")
        log.info("Enter a listed number, press Enter for the default, or type `more`.")

        while (true) {
            val answer = prompt("WC3 patch version (number/version/more)", defaultPatch)?.trim()
            if (answer.isNullOrBlank()) {
                return defaultPatch
            }
            val topIndex = answer.toIntOrNull()
            if (topIndex != null && topIndex in 1..visibleRecommended.size) {
                return visibleRecommended[topIndex - 1]
            }
            when (answer.lowercase()) {
                "more", "list", "all" -> browsePatchVersions(
                    title = "WC3 patch targets",
                    versions = patchTargets,
                    prompt = prompt,
                    exactVersions = exactVersions
                )?.let { return it }
                "exact", "raw", "dumps" -> browsePatchVersions(
                    title = "Exact jass-history dumps",
                    versions = exactVersions,
                    prompt = prompt,
                    exactVersions = emptyList()
                )?.let { return it }
                "q", "quit", "cancel" -> return defaultPatch
                else -> {
                    val normalized = CoreJassProvider.normalizePatchInput(answer)
                    val directSelection = visibleRecommended.firstOrNull {
                        it.equals(normalized, ignoreCase = true) ||
                            CoreJassProvider.normalizePatchInput(it).equals(normalized, ignoreCase = true)
                    }
                    if (directSelection != null) {
                        return directSelection
                    }
                    log.error("Unsupported patch selection: $answer")
                    log.info("Choose one of the listed numbers, type `more`, or type `exact` for raw dump folders.")
                }
            }
        }
    }

    private fun browsePatchVersions(
        title: String,
        versions: List<String>,
        prompt: (String, String?) -> String?,
        exactVersions: List<String>
    ): String? {
        if (versions.isEmpty()) {
            log.info("Could not load jass-history versions right now. You can still type a version folder manually.")
            return null
        }

        val pageSize = 20
        var page = 0
        while (true) {
            val start = page * pageSize
            val visibleVersions = versions.drop(start).take(pageSize)
            if (visibleVersions.isEmpty()) {
                page = 0
                continue
            }

            log.info("$title ${start + 1}-${start + visibleVersions.size} of ${versions.size}:")
            visibleVersions.forEachIndexed { index, version ->
                log.info("  ${index + 1}. ${CoreJassProvider.describePatch(version)}")
            }
            if (exactVersions.isNotEmpty()) {
                log.info("Type `exact` for raw jass-history dump folders.")
            }
            val answer = prompt("Select version (number/version, n next, p previous, q back)", null)?.trim()
            if (answer.isNullOrBlank()) {
                return null
            }
            val pageIndex = answer.toIntOrNull()
            if (pageIndex != null && pageIndex in 1..visibleVersions.size) {
                return visibleVersions[pageIndex - 1]
            }
            when (answer.lowercase()) {
                "n", "next" -> page = if (start + pageSize >= versions.size) 0 else page + 1
                "p", "prev", "previous" -> page = if (page == 0) (versions.size - 1) / pageSize else page - 1
                "q", "back", "cancel" -> return null
                "exact", "raw", "dumps" -> browsePatchVersions(
                    title = "Exact jass-history dumps",
                    versions = exactVersions,
                    prompt = prompt,
                    exactVersions = emptyList()
                )?.let { return it }
                else -> {
                    val normalized = CoreJassProvider.normalizePatchInput(answer)
                    val directSelection = versions.firstOrNull {
                        it.equals(normalized, ignoreCase = true) ||
                            CoreJassProvider.normalizePatchInput(it).equals(normalized, ignoreCase = true)
                    }
                    if (directSelection != null) {
                        return directSelection
                    }
                    log.error("Unsupported patch selection: $answer")
                    log.info("Choose a number from the current page, use `n`/`p`, type `exact`, or type `q` to go back.")
                }
            }
        }
    }

    private fun browsePatchVersionsInteractive(title: String, versions: List<String>): String? {
        if (versions.isEmpty()) {
            return null
        }
        return TerminalMenu.choose(
            title = title,
            choices = versions.map { TerminalMenu.Choice(it, CoreJassProvider.describePatch(it)) },
            defaultIndex = 0
        )
    }

    private fun downloadAgentsMd(projectDir: Path) {
        try {
            val content = withAgentsTemplateMarker(URL("https://raw.githubusercontent.com/wurstscript/WurstSetup/master/templates/AGENTS.md").readText())
            Files.writeString(projectDir.resolve("AGENTS.md"), content, StandardCharsets.UTF_8)
            log.info("✔ AGENTS.md written.")
        } catch (e: Exception) {
            log.warn("⚠️ Could not download AGENTS.md: ${e.message}. Continuing without it.")
        }
    }
    internal fun withAgentsTemplateMarker(content: String): String {
        return if (content.contains(AGENTS_TEMPLATE_MARKER_PREFIX)) {
            content
        } else {
            "$AGENTS_TEMPLATE_MARKER\n$content"
        }
    }

    internal fun agentsTemplateWarning(content: String): String? {
        val markerLine = content.lineSequence().firstOrNull { it.startsWith(AGENTS_TEMPLATE_MARKER_PREFIX) }
        if (markerLine == AGENTS_TEMPLATE_MARKER) {
            return null
        }
        if (markerLine != null) {
            val markerVersion = markerLine
                .removePrefix(AGENTS_TEMPLATE_MARKER_PREFIX)
                .removeSuffix("-->")
                .trim()
            // Template versions are ISO dates, so lexical ordering is chronological. A newer
            // downloaded template is valid even when this older Grill binary cannot recognize it.
            if (markerVersion > AGENTS_TEMPLATE_VERSION) {
                return null
            }
        }
        if (markerLine != null) {
            return "AGENTS.md was generated from an older WurstSetup template ($markerLine). Consider refreshing it from templates/AGENTS.md and re-applying project-local notes."
        }
        if (content.contains(AGENTS_TEMPLATE_SOURCE_HINT)) {
            return "AGENTS.md looks like an older WurstSetup template without a version marker. Consider refreshing it from templates/AGENTS.md and re-applying project-local notes."
        }
        return null
    }

    private fun warnIfAgentsTemplateStale(projectDir: Path) {
        val agents = projectDir.resolve("AGENTS.md")
        if (!Files.exists(agents)) {
            return
        }
        try {
            agentsTemplateWarning(Files.readString(agents, StandardCharsets.UTF_8))?.let { log.warn("⚠️ $it") }
        } catch (e: Exception) {
            log.warn("⚠️ Could not inspect AGENTS.md template marker: ${e.message}")
        }
    }

    fun writeCiWorkflow(projectDir: Path) {
        val workflowDir = projectDir.resolve(".github/workflows")
        Files.createDirectories(workflowDir)
        Files.write(workflowDir.resolve("grill.yml"), CI_WORKFLOW.toByteArray())
        log.info("✔ GitHub Actions workflow written.")
    }

	    private fun handleUpdateGrill() {
	        InstallationManager.ensureGrillJarInstalled()
	        log.info("Grill was refreshed from the running binary.")
	    }

    private fun resolveRunClient(configData: WurstProjectConfigData): Wc3ClientDetector.ClientInfo {
        val client = Wc3MapRunner.resolveClient(setup)
        if (client == null) {
            fail("No supported Warcraft III executable found. Use `grill run --wc3-path <dir>` to select an installation.")
            ExitHandler.exit(1)
        }
        progress("Warcraft III: ${Wc3ClientDetector.describe(client)}")
        Wc3ClientDetector.mismatchMessage(configData.wc3Patch, client)?.let {
            log.warn("$it Choose another client with --wc3-path <dir>.")
        }
        return client
    }

    /** The compiler's command line entry point for hot reload sessions and staged launches. */
    private const val HOT_RELOAD_SESSION_CLASS = "de.peeeq.wurstio.languageserver.requests.LuaHotReloadSession"

    /** Starts Warcraft III with a built map; replaced in tests, which must never launch the game. */
    internal var launchMap: (Wc3ClientDetector.ClientInfo, Path) -> Unit = { client, map ->
        Wc3MapRunner.launch(client, map, WurstProjectConfig.configuredLaunchMode(setup.projectRoot), ::detail)
    }

    /** What `run --hot` built with, so that `reload` builds the same script. */
    private fun hotRunRecord(): Path = compilerOutputDir().resolve("hot-run.properties")

    private fun recordHotRunBuildArgs() {
        val properties = Properties()
        properties.setProperty("map", setup.commandArg)
        properties.setProperty("dev", setup.devBuild.toString())
        Files.createDirectories(compilerOutputDir())
        val target = hotRunRecord()
        val partial = target.resolveSibling(target.fileName.toString() + ".tmp")
        Files.newBufferedWriter(partial, StandardCharsets.UTF_8).use { properties.store(it, "Written by grill run --hot") }
        Files.move(partial, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }

    /** `reload` builds with the map and `--dev` of the hot run, unless the command names another map. */
    private fun applyHotRunBuildArgs() {
        val record = hotRunRecord()
        if (!Files.isRegularFile(record)) return
        val properties = Properties()
        Files.newBufferedReader(record).use { properties.load(it) }
        val map = properties.getProperty("map").orEmpty()
        if (setup.commandArg.isBlank() && map.isNotBlank()) {
            setup.commandArg = map
        }
        if (properties.getProperty("dev").toBoolean() && setup.commandArg == map) {
            setup.devBuild = true
        }
    }

    private fun runHotReloadSession(action: String): WurstProcessResult {
        val command = InstallationManager.compilerClassCommand(HOT_RELOAD_SESSION_CLASS, action,
            setup.projectRoot.resolve("_build").toAbsolutePath().toString(),
            Wc3MapRunner.customMapDataPath(setup).toAbsolutePath().toString())
        val result = runWurstProcess(ArrayList(command), compactFallback = false)
        if (setup.quiet) {
            // The session prints only what the user needs: the payload and its warnings, or why it was refused.
            val stream = if (result.exitCode == 0) System.out else System.err
            result.output.forEach(stream::println)
        }
        if (result.exitCode != 0 && result.output.any { it.contains("Could not find or load main class") }) {
            detail("The installed compiler has no Lua hot reload. Try: grill install wurstscript")
        }
        return result
    }

    private fun prepareHotReloadSession(): Boolean {
        val result = runHotReloadSession("prepare")
        if (result.exitCode != 0) {
            fail("❌ Could not prepare the hot reload session; Warcraft III was not launched.")
            return false
        }
        return true
    }

    private fun activateHotReloadSession() {
        val result = runHotReloadSession("activate")
        if (result.exitCode != 0) {
            fail("Warcraft III launched, but the hot reload session could not be activated.")
            ExitHandler.exit(1)
        }
        try {
            recordHotRunBuildArgs()
        } catch (e: IOException) {
            fail("Warcraft III launched, but its hot-run settings could not be saved: ${e.message}")
            if (setup.debug) e.printStackTrace()
            ExitHandler.exit(1)
        }
        progress("Hot reload session started. After an edit, run `grill reload`.")
    }

    private fun abortHotReloadLaunch() {
        val result = runHotReloadSession("abort")
        if (result.exitCode != 0) {
            fail("Could not restore the previous hot reload session (rollback exited ${result.exitCode}).")
        }
    }

    private fun sendHotReloadPayload(): Nothing {
        val result = runHotReloadSession("send")
        if (result.exitCode == 0) {
            pass("✅ Hot reload payload written.")
            ExitHandler.exit(0)
        }
        fail("❌ Hot reload refused; no payload was written.")
        if (result.output.any { it.contains("no map was started with hot run") }) {
            detail("Try: start the map with `grill run --hot` first.")
        } else if (result.output.any { it.startsWith("The edit cannot be hot reloaded") }) {
            detail("Try: undo the incompatible part and run `grill reload` again, or keep the edit and restart with `grill run --hot`.")
        } else {
            detail("Try: rebuild and restart the map with `grill run --hot`.")
        }
        ExitHandler.exit(1)
    }

    private fun buildProject(configData: WurstProjectConfigData, client: Wc3ClientDetector.ClientInfo? = null,
                             hot: Boolean = false) {
        val args = commonArgs(configData)

        args.add("-build")

        if (hot) {
            args.add("-luaHotReload")
        }

        if (setup.devBuild) {
            args.add("-dev")
        }

        if (setup.measure) {
            args.add("-measure")
        }

        args.add("-workspaceroot")
        args.add(setup.projectRoot.toAbsolutePath().toString())

        args.add("-inputmap")
        args.add(setup.projectRoot.resolve(setup.commandArg).toAbsolutePath().toString())

        val result = startWurstProcess(args)
        when (result.exitCode) {
            0 -> {
                pass("✅ Map built.")
                if (setup.command == CLICommand.RELOAD) {
                    sendHotReloadPayload()
                }
                if (client != null) {
                    val built = try {
                        Wc3MapRunner.builtMap(setup.projectRoot, configData, result.output)
                    } catch (e: Exception) {
                        launchFailed(e)
                    }
                    val map = if (hot) hotRunMap(built) else built
                    // Hide old payloads before polling starts, but keep the active baseline until launch succeeds.
                    if (hot && !prepareHotReloadSession()) {
                        ExitHandler.exit(1)
                    }
                    try {
                        launchMap(client, map)
                    } catch (e: Exception) {
                        if (hot) {
                            try {
                                abortHotReloadLaunch()
                            } catch (cleanup: Exception) {
                                fail("Could not restore the previous hot reload session: ${cleanup.message}")
                                if (setup.debug) cleanup.printStackTrace()
                            }
                        }
                        launchFailed(e)
                    }
                    // A failure here is after the new map launched: never restore obsolete payloads into it.
                    if (hot) activateHotReloadSession()
                    pass("Warcraft III launched.")
                }
                ExitHandler.exit(0)
            }
            else -> {
                printCompilerFailure("build", result)
                ExitHandler.exit(1)
            }
        }
    }

    /**
     * The map a hot run launches: a copy of the built map, because the game keeps the map it runs open and each
     * `reload` builds the map again.
     */
    private fun hotRunMap(built: Path): Path {
        val target = compilerOutputDir().resolve("hot-run").resolve(built.fileName)
        try {
            Files.createDirectories(target.parent)
            Files.copy(built, target, StandardCopyOption.REPLACE_EXISTING)
        } catch (e: IOException) {
            fail("❌ Could not copy the map for the hot run: ${e.message}. Close Warcraft III if it still runs an earlier hot run.")
            if (setup.debug) e.printStackTrace()
            ExitHandler.exit(1)
        }
        return target.toAbsolutePath().normalize()
    }

    private fun launchFailed(e: Exception): Nothing {
        fail("Could not launch Warcraft III: ${e.message}. Select another installation with --wc3-path <dir>.")
        if (setup.debug) e.printStackTrace()
        ExitHandler.exit(1)
    }

    private fun exportObjects(mapPath: Path) {
        val args = ArrayList(InstallationManager.compilerLaunchCommand().toList())
        args.add("-exportobjects")
        args.add(mapPath.toAbsolutePath().toString())

        val result = startWurstProcess(args)
        when (result.exitCode) {
            0 -> { pass("Object editor data exported."); ExitHandler.exit(0) }
            else -> {
                printCompilerFailure("exportobjects", result)
                ExitHandler.exit(1)
            }
        }
    }

    private fun testProject(configData: WurstProjectConfigData) {
        val args = commonArgs(configData)

        args.add("-runtests")
        if (setup.commandArg.isNotBlank()) {
            args.add("-testFilter")
            args.add(setup.commandArg.removeSuffix(".wurst"))
        }

        val result = startWurstProcess(args)
        val summary = wurstTestSummary(result.output)
        if (setup.quiet && summary != null) {
            println(summary.condensed)
        }

        if (isSuccessfulTestRun(result.exitCode, result.output)) {
            if (!setup.quiet) {
                pass("✅ All tests succeeded.")
            }
            ExitHandler.exit(0)
        }

        when {
            result.exitCode != 0 -> printCompilerFailure("test", result)
            summary == null -> fail("❌ Wurst test failed: the compiler did not report any test results.")
            summary.total == 0 -> fail("❌ Wurst test failed: no tests were found.")
            else -> printCompilerFailure("test", result)
        }
        ExitHandler.exit(1)
    }

    private fun typecheckProject(configData: WurstProjectConfigData) {
        val args = commonArgs(configData)

        if (setup.measure) {
            args.add("-measure")
        }

        val result = if (setup.daemon) {
            TypecheckDaemon(setup.projectRoot).run(args, compilerOutputDir(), ::showCompilerLine)
                ?: startWurstProcess(args)
        } else startWurstProcess(args)
        when (result.exitCode) {
            0 -> { pass("✅ Typecheck succeeded."); ExitHandler.exit(0) }
            else -> {
                printCompilerFailure("typecheck", result)
                ExitHandler.exit(1)
            }
        }
    }

    private fun checkProjectOutdated(configData: WurstProjectConfigData) {
        val outdated = DependencyManager.hasOutdatedDependencies(setup.projectRoot, configData)
        if (outdated) {
            log.info("Project dependencies are outdated. Run `grill install`.")
            ExitHandler.exit(1)
        }
        log.info("✅ Project dependencies are up to date.")
    }

    private fun startWurstProcess(args: ArrayList<String>): WurstProcessResult {
        val result = runWurstProcess(args, compactFallback = false)
        if (setup.quiet && result.output.any { it.contains("Unknown option: -compactOutput") }) {
            val fallbackArgs = ArrayList(args)
            fallbackArgs.remove("-compactOutput")
            return runWurstProcess(fallbackArgs, compactFallback = true)
        }
        return result
    }

    private fun showCompilerLine(line: String) {
        if (!setup.quiet && (setup.debug || !isNoisyCompilerVersionLine(line))) {
            println(line)
        }
    }

    private fun runWurstProcess(args: ArrayList<String>, compactFallback: Boolean): WurstProcessResult {
        var process: Process? = null
        return try {
            val pb = ProcessBuilder(args)
            val outputDir = compilerOutputDir()
            Files.createDirectories(outputDir)
            pb.directory(outputDir.toFile())
            pb.redirectErrorStream(true)
            val startedProcess = pb.start()
            process = startedProcess
            val output = ArrayList<String>()
            startedProcess.inputStream.bufferedReader().forEachLine { line ->
                output.add(line)
                showCompilerLine(line)
            }
            val exitCode = startedProcess.waitFor()
            WurstProcessResult(exitCode, output)
        } catch (e: Exception) {
            process?.let(::terminateWurstProcess)
            if (e is InterruptedException) {
                Thread.currentThread().interrupt()
            }
            WurstProcessResult(
                1,
                listOf("Could not start Wurst compiler: ${e.message ?: e.javaClass.simpleName}")
            )
        }
    }

    private fun terminateWurstProcess(process: Process) {
        if (!process.isAlive) {
            return
        }
        process.destroy()
        try {
            if (process.isAlive && !process.waitFor(1, TimeUnit.SECONDS)) {
                process.destroyForcibly()
            }
        } catch (_: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
        }
    }

	    private fun commonArgs(configData: WurstProjectConfigData): ArrayList<String> {
	        val args = ArrayList(InstallationManager.compilerLaunchCommand().toList())

        if (configData.scriptMode == ScriptMode.LUA) {
            args.add("-lua")
        }
        if (setup.quiet) {
            args.add("-compactOutput")
        }

        val buildFolder = setup.projectRoot.resolve("_build")
        val outputDir = compilerOutputDir()
        Files.createDirectories(outputDir)
        args.add("-out")
        args.add(outputDir.resolve(outputFileName(configData)).toAbsolutePath().toString())

        val jassdoc = buildFolder.resolve("dependencies").resolve("jassdoc")
        if (Files.exists(jassdoc)) {
            for (f in jassdoc.toFile().listFiles()!!) {
                if (f.name.endsWith(".j") && !f.name.startsWith("builtin-types")) {
                    args.add(f.absolutePath.toString())
                }
            }
	        } else {
                ensureCoreJassFiles(setup.projectRoot, configData.wc3Patch)
                    .filter { Files.exists(it) }
                    .forEach { args.add(it.toAbsolutePath().toString()) }
	        }

        args.add(setup.projectRoot.resolve("wurst").toAbsolutePath().toString())
        args.add("-runcompiletimefunctions")
        if (setup.noPJass) {
            args.add("-noPJass")
        }
        // Pre-1.24 targets ship Blizzard common.j/blizzard.j with return-type mismatches
        // the Jass VM tolerates. Tell the compiler to relax Jass type checks and skip PJass.
        if (CoreJassProvider.isPre124(configData.wc3Patch)) {
            args.add("-legacyJassChecks")
        }

        configData.dependencies.stream().forEach {
            args.add("-lib")
            val (_, dependencyName, _) = DependencyManager.resolveName(it)
            args.add(buildFolder.resolve("dependencies").resolve(dependencyName).toAbsolutePath().toString())
        }
        return args
    }

    private fun compilerOutputDir(): Path {
        return setup.projectRoot.resolve("_build").resolve("grill")
    }

    private fun outputFileName(configData: WurstProjectConfigData): String {
        return if (configData.scriptMode == ScriptMode.LUA) "output.lua" else "output.j"
    }

    internal fun ensureCoreJassFiles(projectRoot: Path, wc3Patch: String?): List<Path> {
        return CoreJassProvider.ensureFiles(projectRoot, wc3Patch)
    }

	private fun handleRemoveDep(configData: WurstProjectConfigData): WurstProjectConfigData {
		log.info("🧹 Removing ${setup.commandArg}")
		if (configData.dependencies.contains(setup.commandArg)) {
            log.info("✅ Dependency removed.")
            return configData.withRemovedDependency(setup.commandArg)
		} else {
			log.error("❌ Dependency is not listed in wurst.build: ${setup.commandArg}")
			ExitHandler.exit(1)
		}
        return configData
	}

	private fun handleRemoveWurst() {
		if (!setup.requireConfirmation) {
			if (!InstallationManager.handleRemove()) {
                ExitHandler.exit(1)
            }
		}
	}

	private fun handleUpdateProject(configData: WurstProjectConfigData, localDependenciesOnly: Boolean = false) {
		WurstProjectConfig.handleUpdate(setup.projectRoot, null, configData, localDependenciesOnly)
        if (!localDependenciesOnly) {
            ensureCoreJassFiles(setup.projectRoot, configData.wc3Patch)
        }
        warnIfAgentsTemplateStale(setup.projectRoot)
	}

    val REPO_REGEX = Regex("(https?://)([\\w.@-]+)(/)([\\w,-_]+)/([\\w,-_]+)(.git)?((/)?)")

	private fun handleInstallDep(configData: WurstProjectConfigData): WurstProjectConfigData {
        val resolvedName = DependencyManager.resolveName(setup.commandArg)
        if (DependencyManager.isLocalDependency(resolvedName.first)) {
            val source = runCatching { java.nio.file.Path.of(java.net.URI(resolvedName.first)) }.getOrNull()
            if (source == null || !java.nio.file.Files.isDirectory(source) || resolvedName.second.isBlank()) {
                log.error("❌ Local dependency directory does not exist: ${resolvedName.first}")
                ExitHandler.exit(1)
            }
            if (configData.dependencies.contains(setup.commandArg)) {
                log.info("✅ Dependency is already listed.")
                return configData
            }
            log.info("🔹 Adding local dependency ${resolvedName.second}")
            return configData.withAddedDependency(setup.commandArg)
        }
        if (!REPO_REGEX.matches(resolvedName.first)) {
            log.error("❌ Unsupported dependency URL: ${setup.commandArg}")
            log.info("Accepted forms:")
			log.info("  https://github.com/user/repo")
			log.info("  https://github.com/user/repo:branch")
			log.info("  file:///absolute/path/to/local-repo")
            ExitHandler.exit(1)
        }
		log.info("🔹 Installing ${resolvedName.second}")
		if (configData.dependencies.contains(setup.commandArg)) {
			log.info("✅ Dependency is already listed.")
			return configData
		}
		try {
			val result = Git.lsRemoteRepository()
				.setRemote(resolvedName.first)
				.setCredentialsProvider(GitCredentialProvider)
				.call()
			if (!result.isEmpty()) {
				Log.print("valid!\n")
                return configData.withAddedDependency(setup.commandArg)
			} else {
				log.error("❌ Could not find repository: ${resolvedName.first}")
                ExitHandler.exit(1)
			}
		} catch (e: Exception) {
			log.error("❌ Could not read repository: ${resolvedName.first}")
            log.info("Reason: ${e.message ?: e.javaClass.simpleName}")
            if (setup.debug) {
                e.printStackTrace()
            } else {
                log.info("Try: check the URL, branch, and your git credentials. Rerun with --debug for details.")
            }
            ExitHandler.exit(1)
		}
        return configData
	}

	private fun handleInstallWurst() {
		log.info("🌭 Installing WurstScript...")
		if (InstallationManager.status != InstallationManager.InstallationStatus.INSTALLED_UPTODATE) {
			log.info("\tUpdate available!")
			if (setup.requireConfirmation) {
                log.info("Do you want to update your wurst installation? (y/n)")
                val sc = Scanner(System.`in`)
                val line = sc.nextLine()
                if (line == "y") {
                    if (!InstallationManager.handleUpdate()) {
                        fail("❌ WurstScript installation failed.")
                        detail("Try again, or rerun with --debug for more details.")
                        ExitHandler.exit(1)
                    }
                }
			} else {
				if (!InstallationManager.handleUpdate()) {
                    fail("❌ WurstScript installation failed.")
                    detail("Try again, or rerun with --debug for more details.")
                    ExitHandler.exit(1)
                }
			}
		} else {
			log.info("✅ Already up to date.")
		}
	}

	    private fun updateGrillJar() {
	        val url = InstallationManager::class.java.protectionDomain.codeSource.location
	        val ownFile = Paths.get(url.toURI())
	        log.debug("path: $url")
	        log.debug("file: " + ownFile.toAbsolutePath())
	        if (Files.exists(ownFile) && ownFile.toString().endsWith(".jar")) {
	            InstallationManager.ensureGrillJarInstalled()
	        }
	    }

    private val CI_WORKFLOW = """
        name: Grill CI

        on:
          push:
            branches:
              - master
              - main
          pull_request:

        jobs:
          grill:
            runs-on: ubuntu-latest
            container:
              image: frotty/wurstscript

            steps:
              - name: Check out repository
                uses: actions/checkout@v4

              - name: Install project dependencies
                run: grill install

              - name: Build map
                run: grill build ExampleMap.w3x
    """.trimIndent()
}
