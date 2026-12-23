package file

import config.ScriptMode
import logging.KotlinLogging
import java.nio.file.Files
import java.nio.file.Path


class SetupMain {
    private val log = KotlinLogging.logger {}
    var isGUILaunch = false
	var command = CLICommand.HELP

	var commandArg = ""

    var measure = false
    var daemon = false
    var stopDaemon = false

    var devBuild = false

    /** `run --hot`: build for Lua hot reload and start a hot reload session before launching. */
    var hotReload = false

    /** Overrides the Warcraft III CustomMapData folder that hot reload payloads are written to. */
    var customMapDataPath: Path? = null

	var projectRoot: Path = SetupApp.DEFAULT_DIR

    var gamePath: Path? = null

    var gamePathOptedOut: Boolean = false

    var requireConfirmation = false

    var noPJass = false

    var quiet = false

    var debug = false

    // Generate wizard options (defaults: non-interactive, Lua, Reforged, Reforged folder, no extras)
    var addAgents: Boolean = false
    var addGithubWorkflow: Boolean = false
    var scriptMode: ScriptMode = ScriptMode.LUA
    var wc3Patch: String = CoreJassProvider.DEFAULT_PATCH
    var mapFormat: MapFormat = MapFormat.FOLDER
    var mapFormatExplicit: Boolean = false

    /** Ids of curated dependencies (see [CuratedDependencies]) to seed into the generated project. */
    var curatedDependencyIds: MutableList<String> = mutableListOf()

    var gamePathExplicit: Boolean = false

	fun setProjectDir(dir: Path) {
		Files.createDirectories(dir)
		if (Files.exists(dir)) {
			projectRoot = dir
		}
	}

    fun doMain(args: Array<String>) {
        ExceptionHandler.setupExceptionHandler()
        parseArgs(args.asList())
        SetupApp.handleArgs(this)
    }

    /** Parse args without executing — use in unit tests to inspect field values. */
    fun parseArgs(argsList: List<String>) {
        if (argsList.isEmpty()) {
            isGUILaunch = true
        } else {
            parseCLIArgs(argsList)
        }
    }

	@Throws(IllegalArgumentException::class)
	private fun parseCLIArgs(argsList: List<String>) {
		val first = argsList[0]
		try {
			command = CLICommand.valueOf(first.uppercase())
			log.debug("found $command")
			if (argsList.size > 1) {
				if (!argsList[1].startsWith("-")) {
					commandArg = argsList[1]
					parseGlobalArgs(argsList, 2)
				} else {
					parseGlobalArgs(argsList, 1)
				}
			}
		} catch(e: IllegalArgumentException) {
			log.error("❌ Unknown command <$first>.")
            log.info("Try: grill help")
            ExitHandler.exit(1)
		}
	}

	private fun parseGlobalArgs(argsList: List<String>, start: Int) {
		var i = start
		while (i < argsList.size) {
			val opt = GlobalOptions.values().firstOrNull { it.optionName == argsList[i] }
			if (opt != null) {
				val argEnd = i + 1 + opt.argCount
				if (argEnd > argsList.size) {
					log.error("🔥 Option ${opt.optionName} requires ${opt.argCount} argument(s).")
					ExitHandler.exit(1)
					return
				}
				opt.runOption(this, argsList.subList(i + 1, argEnd))
				i += 1 + opt.argCount
			} else {
				// A map may follow the flags (`grill run --hot Map.w3x`).
				if (commandArg.isEmpty() && command in MAP_COMMANDS && !argsList[i].startsWith("-")) {
					commandArg = argsList[i]
				}
				i++
			}
		}
	}

	companion object {
		private val MAP_COMMANDS = setOf(CLICommand.BUILD, CLICommand.RUN, CLICommand.RELOAD)

        @JvmStatic
        fun main(args: Array<String>) {
            SetupMain().doMain(args)
        }
    }
}
