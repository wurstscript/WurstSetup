import global.installFiles
import org.testng.Assert
import org.testng.annotations.Test
import java.io.IOException
import java.nio.file.Files

class CompilerFilesTests {
    @Test
    fun failedInstallRestoresPreviousFilesAndLeavesOtherFilesAlone() {
        val root = Files.createTempDirectory("grill-rollback")
        try {
            val stage = Files.createDirectory(root.resolve("stage"))
            val current = Files.writeString(root.resolve("compiler"), "old")
            val local = Files.writeString(root.resolve("local"), "mine")
            val changed = Files.writeString(stage.resolve("compiler"), "new")
            val added = Files.writeString(stage.resolve("launcher"), "new")
            val blocked = Files.writeString(stage.resolve("blocked"), "new")
            Files.createDirectory(root.resolve("blocked"))
            Assert.expectThrows(IOException::class.java) {
                installFiles(listOf(changed, added, blocked), root)
            }
            Assert.assertEquals(Files.readString(current), "old")
            Assert.assertEquals(Files.readString(local), "mine")
            Assert.assertFalse(Files.exists(root.resolve("launcher")))
            Assert.assertTrue(Files.isDirectory(root.resolve("blocked")))
        } finally {
            root.toFile().deleteRecursively()
        }
    }
}
