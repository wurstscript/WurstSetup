import file.CompilerRelease
import org.testng.Assert
import org.testng.annotations.Test
import java.io.IOException
import java.nio.file.Files

class CompilerReleaseTests {
    private val releases = "https://github.com/wurstscript/WurstScript/releases"
    private val release = CompilerRelease.fromLocation("$releases/tag/v2.10.0")

    @Test
    fun stablePackagesMatchAllPublishedPlatforms() {
        for ((os, arch, platform) in listOf(
            Triple("Windows 11", "amd64", "win-x64"),
            Triple("Linux", "amd64", "linux-x64"),
            Triple("Mac OS X", "x86_64", "macos-x64"),
            Triple("Mac OS X", "aarch64", "macos-arm64"),
            Triple("Mac OS X", "arm64", "macos-arm64")
        )) {
            Assert.assertEquals(release.archiveUrl(os, arch),
                "$releases/download/v2.10.0/wurst-compiler-2.10.0-$platform.zip")
        }
        Assert.expectThrows(IOException::class.java) { release.archiveUrl("Linux", "aarch64") }
    }

    @Test
    fun onlyAStableCompilerAtLeastAsNewSkipsTheInstall() {
        for (old in listOf("1.9.0.0-nightly-1-g1310878c7", "1.7.0.0-jenkins-Wurst-531",
            "2.9.99", "2.10.0-dev+abcd", "")) {
            Assert.assertFalse(release.isCurrent(old), old)
        }
        for (current in listOf("2.10.0", "2.10.1", "3.0.0")) {
            Assert.assertTrue(release.isCurrent(current), current)
        }
    }

    @Test
    fun invalidReleaseNeverSelectsNightly() {
        for (tag in listOf("nightly", "nightly-master", "v2.0.0-rc1", "v2.0", "v02.0.0", "2.0.0")) {
            Assert.expectThrows(IOException::class.java) { CompilerRelease.fromLocation("$releases/tag/$tag") }
        }
        Assert.expectThrows(IOException::class.java) { CompilerRelease.fromLocation(null) }
    }

    @Test
    fun verifiesPublishedChecksumBeforeExtracting() {
        val file = Files.createTempFile("grill-checksum", ".zip")
        try {
            Files.writeString(file, "abc")
            val checksum = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad  archive.zip\n"
            release.verifyArchive(file, checksum)
            Files.writeString(file, "incomplete")
            Assert.expectThrows(IOException::class.java) { release.verifyArchive(file, checksum) }
            Assert.expectThrows(IOException::class.java) { release.verifyArchive(file, "") }
        } finally {
            Files.deleteIfExists(file)
        }
    }
}
