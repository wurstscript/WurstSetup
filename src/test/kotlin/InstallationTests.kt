import global.InstallationManager
import org.testng.annotations.Test
import org.testng.Assert
import java.nio.file.Files
import java.util.jar.JarOutputStream

class InstallationTests {
	@Test(priority = 8)
	fun testCompilerWithoutAgentDocsRemovesStaleLanguageDoc() {
		val previousInstallDir = System.getProperty("wurst.install.dir")
		val previousStatus = InstallationManager.status
		val installDir = Files.createTempDirectory("wurst-setup-agent-docs")
		val compilerDir = installDir.resolve("wurst-compiler")
		val docsFile = compilerDir.resolve("agent-docs/WURST_LANGUAGE.md")
		try {
			System.setProperty("wurst.install.dir", installDir.toString())
			Files.createDirectories(docsFile.parent)
			Files.writeString(docsFile, "stale compiler guidance")
			Files.createDirectories(compilerDir)
			JarOutputStream(Files.newOutputStream(compilerDir.resolve("wurstscript.jar"))).use { }

			InstallationManager.verifyInstallation()

			Assert.assertFalse(Files.exists(docsFile))
		} finally {
			if (previousInstallDir == null) {
				System.clearProperty("wurst.install.dir")
			} else {
				System.setProperty("wurst.install.dir", previousInstallDir)
			}
			InstallationManager.status = previousStatus
		}
	}
}

