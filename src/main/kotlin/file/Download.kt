package file

import global.Log
import logging.KotlinLogging
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path

object Download {
    private val log = KotlinLogging.logger {}

	private const val bareboneBaseUrl = "github.com/wurstscript/wurst-project-template/archive"

    @Throws(IOException::class)
    fun downloadSetup(callback: (Path) -> Unit) {
        throw UnsupportedOperationException("Standalone grill updates are not currently published via GitHub releases.")
    }

    fun latestCompiler(): CompilerRelease {
        // GitHub redirects latest to the published stable tag, without an API token or date heuristics.
        val connection = getHttpURLConnection("${CompilerRelease.RELEASES}/latest")
        try {
            connection.requestMethod = "HEAD"
            connection.instanceFollowRedirects = false
            if (connection.responseCode !in 300..399) {
                throw IOException("Could not resolve the latest WurstScript release (HTTP ${connection.responseCode})")
            }
            return CompilerRelease.fromLocation(connection.getHeaderField("Location"))
        } finally {
            connection.disconnect()
        }
    }

    fun downloadCompiler(release: CompilerRelease, callback: (Path) -> Unit) {
        val url = release.archiveUrl()
        val checksum = getHttpURLConnection("$url.sha256").inputStream.bufferedReader().use { it.readText() }
        downloadDirect(url) { file ->
            release.verifyArchive(file, checksum)
            callback(file)
        }
    }

    @Throws(IOException::class)
    fun downloadBareboneProject(templateBranch: String = "master", callback: (Path) -> Unit) {
        try {
            downloadDirect("https://${bareboneBaseUrl}/${templateBranch}.zip", callback)
        } catch (e: Exception) {
            log.warn("downloadBareboneProject Exception caught", e)
            Log.println("Https error, falling back to unsafe http.")
            downloadDirect("http://${bareboneBaseUrl}/${templateBranch}.zip", callback)
        }
    }

	fun getHttpURLConnection(filePath: String): HttpURLConnection {
		val url = URI(filePath).toURL()
		val httpConnection = url.openConnection() as HttpURLConnection
		httpConnection.connectTimeout = 14000
		httpConnection.readTimeout = 20000
		httpConnection.addRequestProperty("User-Agent", "Chrome")
		return httpConnection
	}

	private fun downloadDirect(filePath: String, callback: (Path) -> Unit) {
		val httpConnection = getHttpURLConnection(filePath)
		val size = httpConnection.contentLength / 1024 / 1024
		log.info("\t📥 (" + (if (size == 0) "<1" else size) + "MB)")
        val downloadedFile = createDownloadTempFile(filePath)
        httpConnection.inputStream.use { input ->
            Files.newOutputStream(downloadedFile).use { output -> input.copyTo(output) }
        }
        callback(downloadedFile)
    }

    private fun createDownloadTempFile(filePath: String): Path {
        val fileName = filePath.substring(filePath.lastIndexOf("/") + 1)
        val suffix = when {
            fileName.endsWith(".zip", true) -> ".zip"
            fileName.endsWith(".jar", true) -> ".jar"
            else -> ".tmp"
        }
        val tempFile = Files.createTempFile("wurstsetup-", suffix)
        tempFile.toFile().deleteOnExit()
        return tempFile
    }
}
