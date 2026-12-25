package file

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat

/** Resolve once per install so the version probe, archive and checksum refer to the same release. */
class CompilerRelease private constructor(val version: String) {
    companion object {
        const val RELEASES = "https://github.com/wurstscript/WurstScript/releases"
        private val stable = Regex("""(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)\.(?:0|[1-9]\d*)""")

        fun fromLocation(location: String?): CompilerRelease {
            val prefix = "$RELEASES/tag/v"
            if (location == null || !location.startsWith(prefix) || !stable.matches(location.removePrefix(prefix))) {
                throw IOException("Expected a stable WurstScript release tag, got $location")
            }
            return CompilerRelease(location.removePrefix(prefix))
        }
    }

    fun isCurrent(installed: String): Boolean {
        if (!stable.matches(installed)) return false
        val current = installed.split('.')
        val target = version.split('.')
        for (i in current.indices) {
            val comparison = current[i].toBigInteger().compareTo(target[i].toBigInteger())
            if (comparison != 0) return comparison > 0
        }
        return true
    }

    fun archiveUrl(os: String = System.getProperty("os.name"), arch: String = System.getProperty("os.arch")): String {
        val x64 = arch.lowercase() in setOf("amd64", "x86_64", "x64")
        val arm64 = arch.lowercase() in setOf("aarch64", "arm64")
        val platform = when {
            os.startsWith("Windows", true) && (x64 || arm64) -> "win-x64"
            os.startsWith("Mac", true) && arm64 -> "macos-arm64"
            os.startsWith("Mac", true) && x64 -> "macos-x64"
            os.equals("Linux", true) && x64 -> "linux-x64"
            else -> throw IOException("No WurstScript compiler package for $os ($arch)")
        }
        return "$RELEASES/download/v$version/wurst-compiler-$version-$platform.zip"
    }

    fun verifyArchive(archive: Path, checksum: String) {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(archive).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val actual = HexFormat.of().formatHex(digest.digest())
        if (!actual.equals(checksum.trim().substringBefore(' '), ignoreCase = true)) {
            throw IOException("SHA-256 mismatch for WurstScript $version. The downloaded archive was not installed.")
        }
    }
}
