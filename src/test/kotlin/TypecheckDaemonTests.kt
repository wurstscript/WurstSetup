import file.SetupMain
import file.TypecheckDaemon
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import org.testng.Assert.*
import org.testng.annotations.Test

class TypecheckDaemonTests {
    @Test
    fun reuseRestartFailureAndFallback() {
        val project = Files.createTempDirectory("Grill daemon ü ")
        val install = project.resolve("install")
        val jar = Files.createDirectories(install.resolve("wurst-compiler")).resolve("wurstscript.jar")
        val previous = System.getProperty("wurst.install.dir")
        System.setProperty("wurst.install.dir", install.toString())
        val builder = ProcessBuilder()
        val daemon = TypecheckDaemon(project.resolve("."), builder)
        try {
            val java = Path.of(System.getProperty("java.home"), "bin",
                if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")
            fun run(arg: String) = daemon.run(listOf(java.toString(), "-jar", jar.toString(), arg), project) {}
            JarOutputStream(Files.newOutputStream(jar)).close()
            assertNull(run("old"), "an older compiler needs the ordinary CLI")
            JarOutputStream(Files.newOutputStream(jar)).use { output ->
                val entry = "de/peeeq/wurstio/TypecheckDaemon.class"
                output.putNextEntry(JarEntry(entry))
                javaClass.getResourceAsStream("/$entry")!!.use { it.copyTo(output) }
            }
            Files.writeString(project.resolve("source"), "before")
            builder.environment()["CODEX_TOOL_CALL_ID"] = "first"
            assertEquals(run("jass")!!.output, listOf("jass:1 ü", "before"))
            assertFalse(builder.environment().containsKey("CODEX_TOOL_CALL_ID"))
            builder.environment()["CODEX_TOOL_CALL_ID"] = "second"
            Files.writeString(project.resolve("source"), "after")
            val second = run("jass")!!
            assertEquals(second.exitCode, 1)
            assertEquals(second.output, listOf("jass:2 ü", "after"))
            assertEquals(run("jass")!!.exitCode, 0)
            builder.environment()["WURST_DEBUG_LUA_LOCALS"] = "changed"
            assertEquals(run("jass")!!.output.first(), "jass:1 ü")
            assertEquals(run("lua")!!.output.first(), "lua:1 ü")
            TypecheckDaemon(project).stop()
            assertEquals(run("lua")!!.output.first(), "lua:1 ü")
            assertEquals(run("crash")!!.exitCode, 1, "EOF after submission must not permit a retry")
        } finally {
            try {
                daemon.stop()
            } finally {
                if (previous == null) System.clearProperty("wurst.install.dir")
                else System.setProperty("wurst.install.dir", previous)
            }
        }
    }

    @Test
    fun typecheckUsesDaemonUnlessDisabled() {
        assertTrue(SetupMain().apply { parseArgs(listOf("typecheck")) }.daemon)
        assertFalse(SetupMain().apply { parseArgs(listOf("typecheck", "--no-daemon")) }.daemon)
        assertTrue(SetupMain().apply { parseArgs(listOf("typecheck", "--daemon", "--quiet")) }.daemon)
        assertTrue(SetupMain().apply { parseArgs(listOf("typecheck", "--stop-daemon")) }.stopDaemon)
    }
}
